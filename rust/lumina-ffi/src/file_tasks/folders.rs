//! One genuine directory job uses the existing viewer's task/callback owner.
//! Private children never enter the public64task or64receipt stores. The
//! captured sender cannot reconnect into a replacement transport.
use super::*;
use crate::errors::LuminaFfiError;
use crate::file_api::FileControlSender;
use lumina_core::control::{
    ControlMessage, FileTransferFailure, FolderConfirmation, FolderFailure, FolderHeader,
    FolderOperation, FolderOutcome, FolderRequest, MSG_FILE_ACK, MSG_FILE_CANCEL, MSG_FILE_CHUNK,
    MSG_FILE_START, MSG_FOLDER_RESPONSE,
};
use lumina_core::file_browser::FolderTransferCapability;
use lumina_core::file_transfer::{FileChunker, PrivateReceiveDirectory};
use lumina_core::folder_transfer::{
    Admission, CommittedReceivedFolder, FolderDownloadPlan, FolderEntry, FolderEntryKind,
    FolderManifest, FolderSourceFile, ReceivedFolderBuilder,
};
use std::path::{Path, PathBuf};
use tokio::sync::mpsc;

const QUEUED_RECORDS: usize = 16;
const FOLDER_WAIT: Duration = Duration::from_secs(30);
const RETIRE_WAIT: Duration = Duration::from_secs(3);

#[derive(Default)]
pub(super) struct FolderJobs {
    jobs: Mutex<Vec<Arc<FolderJob>>>,
    capability: Mutex<Option<(u64, FolderTransferCapability)>>,
    #[cfg(test)]
    held_finish_reply: Mutex<Option<Arc<HeldFolderFinishReply>>>,
}

/// Instance-local fault boundary after genuine encrypted control decoding. It
/// retains one actual Finish record unchanged, without stopping the shared pump
/// or fabricating any FolderOutcome. The real request clock remains 30 seconds.
#[cfg(test)]
#[derive(Default)]
pub(crate) struct HeldFolderFinishReply {
    state: Mutex<HeldFolderFinishObservation>,
    entered: tokio::sync::Notify,
}
#[cfg(test)]
#[derive(Default)]
pub(crate) struct HeldFolderFinishObservation {
    pub(crate) finish: Option<ControlMessage>,
    pub(crate) finish_request: Option<String>,
    pub(crate) finish_deadline: Option<(String, tokio::time::Instant)>,
    pub(crate) cancel_request: Option<(String, String, tokio::time::Instant)>,
    pub(crate) recovery: Option<ControlMessage>,
}
#[cfg(test)]
impl HeldFolderFinishReply {
    fn observe_reply(&self, message: &ControlMessage) -> bool {
        let Ok(response) = message.parse_folder_response() else {
            return false;
        };
        if !matches!(&response.outcome, FolderOutcome::Completed { .. }) {
            return false;
        }
        let mut state = self.state.lock();
        if state.finish.is_none()
            && state.finish_request.as_deref() == Some(response.request_id.as_str())
        {
            state.finish = Some(message.clone());
            drop(state);
            self.entered.notify_one();
            return true;
        }
        if state
            .cancel_request
            .as_ref()
            .is_some_and(|(id, _, _)| id == &response.request_id)
        {
            state.recovery = Some(message.clone());
        }
        false
    }
    fn observe_request(&self, id: &str, operation: &FolderOperation) {
        let mut state = self.state.lock();
        match operation {
            FolderOperation::Finish { .. } => state.finish_request = Some(id.to_owned()),
            FolderOperation::Cancel { group_id } => {
                state.cancel_request =
                    Some((id.to_owned(), group_id.clone(), tokio::time::Instant::now()))
            }
            _ => {}
        }
    }
    fn observe_deadline(&self, id: &str, deadline: tokio::time::Instant) {
        self.state.lock().finish_deadline = Some((id.to_owned(), deadline));
    }
    pub(crate) async fn wait_until_held(&self) {
        self.entered.notified().await;
    }
    pub(crate) fn take_observation(&self) -> HeldFolderFinishObservation {
        std::mem::take(&mut *self.state.lock())
    }
}

struct FolderJob {
    task: Arc<FileTask>,
    files: std::sync::Weak<FileTasks>,
    expected_child: Mutex<Option<String>>,
    pending_request: Mutex<Option<String>>,
    remote_group: Mutex<Option<String>>,
    preparation_request: Mutex<Option<String>>,
    queue: mpsc::Sender<ControlMessage>,
    finished: AtomicBool,
    joined: AtomicBool,
    supervisor: Mutex<Option<tokio::task::JoinHandle<()>>>,
}
#[derive(Clone, Copy)]
enum JobError {
    Cancelled,
    Disconnected,
    Failed(Failure),
}
enum Completion {
    Download(Arc<CommittedReceivedFolder>),
    Upload(FolderConfirmation),
}
impl FolderJob {
    fn error(&self) -> Option<JobError> {
        if !self.task.transport.is_active() || !*self.task.received_owner_active.lock() {
            Some(JobError::Disconnected)
        } else if self.task.cancelled() {
            Some(JobError::Cancelled)
        } else {
            None
        }
    }
    fn admission(self: &Arc<Self>) -> Admission {
        let job = self.clone();
        Arc::new(move || job.error().is_none())
    }
}
/// Borrowed joining never detaches the durable worker when its waiter is cancelled.
struct PendingFolderJoin<'a> {
    slot: &'a Mutex<Option<tokio::task::JoinHandle<()>>>,
    handle: Option<tokio::task::JoinHandle<()>>,
}
impl<'a> PendingFolderJoin<'a> {
    fn take(slot: &'a Mutex<Option<tokio::task::JoinHandle<()>>>) -> Option<Self> {
        let handle = slot.lock().take()?;
        Some(Self {
            slot,
            handle: Some(handle),
        })
    }
}
impl Drop for PendingFolderJoin<'_> {
    fn drop(&mut self) {
        if let Some(handle) = self.handle.take() {
            // Only the waiter that removed this exact handle can return it.
            let mut slot = self.slot.lock();
            debug_assert!(slot.is_none());
            *slot = Some(handle);
        }
    }
}

impl FolderJobs {
    fn observe(&self, transport: &TransportLease, capability: Option<FolderTransferCapability>) {
        if !transport.is_active() {
            return;
        }
        *self.capability.lock() = capability
            .filter(|value| value.version == 1)
            .map(|value| (transport.generation(), value));
    }
    fn supported(&self, transport: &TransportLease, upload: bool) -> bool {
        self.capability
            .lock()
            .as_ref()
            .is_some_and(|(generation, value)| {
                *generation == transport.generation()
                    && value.version == 1
                    && if upload { value.upload } else { value.download }
            })
    }
    fn admit(
        &self,
        files: &Arc<FileTasks>,
        task: Arc<FileTask>,
    ) -> Result<(Arc<FolderJob>, mpsc::Receiver<ControlMessage>), LuminaFfiError> {
        let mut jobs = self.jobs.lock();
        // Polling the real JoinHandle to Ready observes actual owned termination.
        // A finished flag alone never retires an unjoined supervisor.
        jobs.retain(|job| {
            if job.joined.load(Ordering::Acquire) {
                return false;
            }
            let mut supervisor = job.supervisor.lock();
            let Some(handle) = supervisor.as_mut() else {
                return true;
            };
            let mut context = std::task::Context::from_waker(std::task::Waker::noop());
            match std::future::Future::poll(std::pin::Pin::new(handle), &mut context) {
                std::task::Poll::Ready(_) => {
                    *supervisor = None;
                    job.joined.store(true, Ordering::Release);
                    false
                }
                std::task::Poll::Pending => true,
            }
        });
        if jobs.len() >= RETAINED {
            return Err(LuminaFfiError::FileTransfer);
        }
        if jobs.iter().any(|job| {
            !job.finished.load(Ordering::Acquire)
                && job.task.transport.generation() == task.transport.generation()
        }) {
            return Err(LuminaFfiError::FileTransfer);
        }
        let (queue, receiver) = mpsc::channel(QUEUED_RECORDS);
        let job = Arc::new(FolderJob {
            task,
            files: Arc::downgrade(files),
            expected_child: Mutex::new(None),
            pending_request: Mutex::new(None),
            remote_group: Mutex::new(None),
            preparation_request: Mutex::new(None),
            queue,
            finished: AtomicBool::new(false),
            joined: AtomicBool::new(false),
            supervisor: Mutex::new(None),
        });
        jobs.push(job.clone());
        Ok((job, receiver))
    }
    async fn route(
        &self,
        transport: &TransportLease,
        message: &ControlMessage,
    ) -> Option<Result<(), LuminaFfiError>> {
        let identity = match message.kind {
            MSG_FOLDER_RESPONSE => message
                .parse_folder_response()
                .ok()
                .map(|response| (true, response.request_id)),
            MSG_FILE_START => message
                .parse_file_start()
                .ok()
                .map(|start| (false, start.transfer_id)),
            MSG_FILE_CHUNK => message
                .parse_file_chunk()
                .ok()
                .map(|chunk| (false, chunk.0)),
            MSG_FILE_ACK => message
                .parse_file_transfer_response()
                .ok()
                .map(|response| (false, response.transfer_id)),
            MSG_FILE_CANCEL => message
                .parse_file_transfer_cancel()
                .ok()
                .map(|cancel| (false, cancel.transfer_id)),
            _ => return None,
        };
        let Some((request, id)) = identity else {
            return (message.kind == MSG_FOLDER_RESPONSE)
                .then_some(Err(LuminaFfiError::FileTransfer));
        };
        let job = self
            .jobs
            .lock()
            .iter()
            .find(|job| {
                !job.finished.load(Ordering::Acquire)
                    && job.task.transport.generation() == transport.generation()
                    && if request {
                        job.pending_request.lock().as_deref() == Some(id.as_str())
                    } else {
                        job.expected_child.lock().as_deref() == Some(id.as_str())
                    }
            })
            .cloned();
        let Some(job) = job else {
            return (message.kind == MSG_FOLDER_RESPONSE).then_some(Ok(()));
        };
        if !transport.is_active() {
            return Some(Err(LuminaFfiError::NotInitialized));
        }
        #[cfg(test)]
        if request && job.task.record.lock().direction == Direction::Upload {
            let held = self.held_finish_reply.lock().clone();
            if held
                .as_ref()
                .is_some_and(|held| held.observe_reply(message))
            {
                return Some(Ok(()));
            }
        }
        // Never make the shared video/control pump wait for a folder disk worker.
        // An overflowing exact job fails closed and wakes its durable cleanup owner.
        Some(job.queue.try_send(message.clone()).map_err(|_| {
            job.task.cancel();
            LuminaFfiError::FileTransfer
        }))
    }
    async fn retire(&self, generation: u64) -> Result<(), LuminaFfiError> {
        let jobs: Vec<_> = self
            .jobs
            .lock()
            .iter()
            .filter(|job| job.task.transport.generation() == generation)
            .cloned()
            .collect();
        for job in &jobs {
            job.task.cancel();
        }
        let mut result = Ok(());
        for job in jobs {
            let Some(mut supervisor) = PendingFolderJoin::take(&job.supervisor) else {
                if !job.joined.load(Ordering::Acquire) {
                    result = Err(LuminaFfiError::Timeout(
                        "Folder cleanup is still finishing.".into(),
                    ));
                }
                continue;
            };
            match tokio::time::timeout(
                RETIRE_WAIT,
                supervisor.handle.as_mut().expect("owned supervisor"),
            )
            .await
            {
                Ok(joined) => {
                    supervisor.handle.take();
                    job.joined.store(true, Ordering::Release);
                    if joined.is_err() {
                        result = Err(LuminaFfiError::FileTransfer);
                    }
                }
                Err(_) => {
                    result = Err(LuminaFfiError::Timeout(
                        "Folder cleanup is still finishing.".into(),
                    ));
                }
            }
            // Drop returns a still-pending supervisor to the exact job even if
            // this retirement future is itself cancelled while awaiting it.
        }
        let mut capability = self.capability.lock();
        if capability
            .as_ref()
            .is_some_and(|(current, _)| *current == generation)
        {
            *capability = None;
        }
        result
    }
}

impl FileTasks {
    #[cfg(test)]
    pub(crate) fn hold_next_folder_finish_reply(&self) -> Arc<HeldFolderFinishReply> {
        let held = Arc::new(HeldFolderFinishReply::default());
        *self.folders.held_finish_reply.lock() = Some(held.clone());
        held
    }
    /// Actual join ownership, including a supervisor returned after a bounded
    /// retirement waiter timed out. A flag alone never substitutes for the join.
    #[cfg(test)]
    pub(crate) async fn join_folder_supervisors_for_test(
        &self,
        generation: u64,
    ) -> Result<usize, &'static str> {
        let jobs: Vec<_> = self
            .folders
            .jobs
            .lock()
            .iter()
            .filter(|job| job.task.transport.generation() == generation)
            .cloned()
            .collect();
        let mut result = Ok(jobs.len());
        for job in jobs {
            if let Some(mut owned) = PendingFolderJoin::take(&job.supervisor) {
                let joined = owned.handle.as_mut().expect("exact owned supervisor").await;
                owned.handle.take();
                job.joined.store(true, Ordering::Release);
                if joined.is_err() {
                    result = Err("actual supervisor panicked");
                }
            } else if !job.joined.load(Ordering::Acquire) {
                result = Err("actual supervisor remains owned by another join waiter");
            }
        }
        result
    }
    pub(crate) fn observe_folder_capability(
        &self,
        transport: &TransportLease,
        capability: Option<FolderTransferCapability>,
    ) {
        self.folders.observe(transport, capability);
    }
    pub(crate) fn supports_folder_download(&self, transport: &TransportLease) -> bool {
        self.folders.supported(transport, false)
    }
    pub(crate) fn supports_folder_upload(&self, transport: &TransportLease) -> bool {
        self.folders.supported(transport, true)
    }
    pub(crate) async fn route_folder_message(
        &self,
        transport: &TransportLease,
        message: &ControlMessage,
    ) -> Option<Result<(), LuminaFfiError>> {
        self.folders.route(transport, message).await
    }
    pub(crate) async fn retire_folder_transport(
        &self,
        generation: u64,
    ) -> Result<(), LuminaFfiError> {
        self.folders.retire(generation).await
    }
    pub(crate) fn start_folder_download(
        self: &Arc<Self>,
        task: Arc<FileTask>,
        sender: Arc<FileControlSender>,
        path: String,
        cache: PathBuf,
    ) -> Result<(), LuminaFfiError> {
        let (job, receiver) = self.folders.admit(self, task)?;
        let worker_job = job.clone();
        let worker_sender = sender.clone();
        let worker = sender.runtime.spawn(async move {
            run_download(worker_job, receiver, worker_sender, path, cache).await
        });
        let files = self.clone();
        let supervised = job.clone();
        let supervisor = sender.runtime.spawn(async move {
            let result = worker
                .await
                .unwrap_or(Err(JobError::Failed(Failure::WriteFailed)));
            // Actual actor+blocking children have completed and relinquished IO
            // before this single terminal is offered to the existing callback.
            let settlement_files = files.clone();
            let task = supervised.task.clone();
            if tokio::task::spawn_blocking(move || settlement_files.folder_settled(&task, result))
                .await
                .is_err()
            {
                files.failed(&supervised.task, State::Failed, Failure::WriteFailed);
                files.worker_finished(&supervised.task);
            }
            supervised.finished.store(true, Ordering::Release);
        });
        *job.supervisor.lock() = Some(supervisor);
        Ok(())
    }
    pub(crate) fn start_folder_upload(
        self: &Arc<Self>,
        task: Arc<FileTask>,
        sender: Arc<FileControlSender>,
        path: String,
        destination: String,
    ) -> Result<(), LuminaFfiError> {
        let (job, receiver) = self.folders.admit(self, task)?;
        let worker_job = job.clone();
        let worker_sender = sender.clone();
        let worker = sender.runtime.spawn(async move {
            run_upload(worker_job, receiver, worker_sender, path, destination).await
        });
        let files = self.clone();
        let supervised = job.clone();
        let supervisor = sender.runtime.spawn(async move {
            let result = worker
                .await
                .unwrap_or(Err(JobError::Failed(Failure::WriteFailed)));
            let settlement_files = files.clone();
            let task = supervised.task.clone();
            if tokio::task::spawn_blocking(move || settlement_files.folder_settled(&task, result))
                .await
                .is_err()
            {
                files.failed(&supervised.task, State::Failed, Failure::WriteFailed);
                files.worker_finished(&supervised.task);
            }
            supervised.finished.store(true, Ordering::Release);
        });
        *job.supervisor.lock() = Some(supervisor);
        Ok(())
    }
    fn folder_progress(&self, task: &FileTask, name: &str, bytes: u64, total: u64) {
        let mut record = task.record.lock();
        if record.state.is_terminal()
            || task.cancelled()
            || bytes < record.bytes_transferred
            || bytes > total
        {
            return;
        }
        record.file_name = name.to_owned();
        record.bytes_transferred = bytes;
        record.total_bytes = total;
        task.total_known.store(true, Ordering::Release);
        record.state = State::Transferring;
        *task.last_progress.lock() = Instant::now();
        drop(record);
        self.notify();
    }
    fn folder_settled(&self, task: &FileTask, result: Result<Completion, JobError>) {
        // Descriptor validation and randomness occur before taking the task record.
        let mut prepared = match &result {
            Ok(Completion::Download(receipt)) => {
                crate::received_folder::prepare_local_received_folder(
                    receipt.manifest().root_name.clone(),
                    receipt.clone(),
                )
                .ok()
            }
            _ => None,
        };
        let mut retirement = None;
        let mut unused = None;
        let mut record = task.record.lock();
        let result = match result {
            Ok(Completion::Download(receipt)) if prepared.is_none() => {
                unused = Some(receipt);
                Err(JobError::Failed(Failure::WriteFailed))
            }
            Ok(Completion::Download(_))
                if !task.transport.is_active() || !*task.received_owner_active.lock() =>
            {
                Err(JobError::Disconnected)
            }
            Ok(Completion::Download(_)) if task.cancelled() => Err(JobError::Cancelled),
            other => other,
        };
        let mut terminal = record.clone();
        terminal.can_cancel = false;
        match result {
            Ok(Completion::Download(_)) => {
                let publication = prepared
                    .take()
                    .expect("validated actual folder publication")
                    .publish(
                        &task.transport,
                        &task.received_owner_active,
                        &task.received_task_active,
                    );
                terminal.received_folder_token = publication.token.clone();
                terminal.folder_confirmation = publication
                    .token
                    .as_ref()
                    .map(|_| crate::types::LuminaFolderConfirmation::Confirmed);
                terminal.state = if publication.token.is_some() {
                    State::Completed
                } else {
                    State::Interrupted
                };
                terminal.error = publication.token.is_none().then_some(Failure::Disconnected);
                retirement = Some(publication);
            }
            Ok(Completion::Upload(confirmation)) => {
                terminal.state = State::Completed;
                terminal.bytes_transferred = terminal.total_bytes;
                terminal.error = None;
                terminal.folder_confirmation = Some(match confirmation {
                    FolderConfirmation::Confirmed => {
                        crate::types::LuminaFolderConfirmation::Confirmed
                    }
                    FolderConfirmation::PublishedUnconfirmed => {
                        crate::types::LuminaFolderConfirmation::PublishedUnconfirmed
                    }
                });
            }
            Err(JobError::Cancelled) => {
                terminal.state = State::Cancelled;
                terminal.error = None;
            }
            Err(JobError::Disconnected) => {
                terminal.state = State::Interrupted;
                terminal.error = Some(Failure::Disconnected);
            }
            Err(JobError::Failed(error)) => {
                terminal.state = State::Failed;
                terminal.error = Some(error);
            }
        }
        // Publication/cancellation owns this bounded memory point. A racing
        // cancel cannot erase an already published genuine completion, while
        // snapshots still show finishing until owned cleanup actually completes.
        *task.deferred_terminal.lock() = Some(terminal);
        record.can_cancel = false;
        drop(record);
        let mut cleanup = Ok(());
        if let Some(prepared) = prepared {
            cleanup = prepared.discard();
        }
        if let Some(receipt) = unused {
            let retired = receipt.revoke().map_err(|_| LuminaFfiError::FileTransfer);
            if cleanup.is_ok() {
                cleanup = retired;
            }
        }
        if let Some(retirement) = retirement {
            // A published new receipt survives a previous eviction cleanup
            // failure. An unpublished current receipt must confirm its cleanup.
            let published = retirement.token.is_some();
            if let Err(error) = retirement.retire() {
                if published {
                    tracing::warn!("Evicted received folder cleanup could not be confirmed");
                } else if cleanup.is_ok() {
                    cleanup = Err(error);
                }
            }
        }
        let mut record = task.record.lock();
        let mut terminal = task
            .deferred_terminal
            .lock()
            .take()
            .expect("owned folder settlement");
        if cleanup.is_err() {
            terminal.state = State::Failed;
            terminal.error = Some(Failure::WriteFailed);
            terminal.received_folder_token = None;
        }
        *record = terminal;
        task.worker_active.store(false, Ordering::Release);
        task.cancel();
        drop(record);
        self.notify();
    }
}

async fn next(
    job: &FolderJob,
    queue: &mut mpsc::Receiver<ControlMessage>,
    allow_cancel: bool,
    wait: Duration,
) -> Result<ControlMessage, JobError> {
    if !allow_cancel {
        if let Some(error) = job.error() {
            return Err(error);
        }
    }
    let end = tokio::time::Instant::now() + wait;
    loop {
        let changed = job.task.folder_changed.notified();
        tokio::pin!(changed);
        changed.as_mut().enable();
        if !allow_cancel {
            if let Some(error) = job.error() {
                return Err(error);
            }
        }
        tokio::select! {
            biased;
            _ = job.task.transport.cancelled() => return Err(JobError::Disconnected),
            _ = &mut changed => { if !allow_cancel { if let Some(error) = job.error() { return Err(error); } } },
            result = tokio::time::timeout_at(end, queue.recv()) => return match result {
                Ok(Some(message)) => Ok(message), Ok(None) => Err(JobError::Disconnected),
                Err(_) => Err(JobError::Failed(Failure::TimedOut)),
            },
        }
    }
}
fn folder_error(error: FolderFailure) -> JobError {
    JobError::Failed(match error {
        FolderFailure::PermissionDenied => Failure::PermissionDenied,
        FolderFailure::DestinationExists => Failure::DestinationExists,
        FolderFailure::SourceUnavailable => Failure::SourceReadFailed,
        FolderFailure::TimedOut => Failure::TimedOut,
        FolderFailure::Incomplete => Failure::Incomplete,
        FolderFailure::WriteFailed => Failure::WriteFailed,
        FolderFailure::DestinationUnavailable => Failure::DestinationUnavailable,
        _ => Failure::InvalidResponse,
    })
}
async fn begin_request(
    job: &FolderJob,
    sender: &FileControlSender,
    operation: FolderOperation,
) -> Result<String, JobError> {
    let request_id = crate::file_api::next_id(&job.task.transport.session())
        .map_err(|_| JobError::Disconnected)?;
    *job.pending_request.lock() = Some(request_id.clone());
    #[cfg(test)]
    if let Some(files) = job.files.upgrade() {
        let held = files.folders.held_finish_reply.lock().clone();
        if let Some(held) = held {
            held.observe_request(&request_id, &operation);
        }
    }
    if matches!(
        &operation,
        FolderOperation::PrepareDownload { .. } | FolderOperation::BeginUpload { .. }
    ) {
        *job.preparation_request.lock() = Some(request_id.clone());
    }
    let request = ControlMessage::folder_request(&FolderRequest {
        version: 1,
        request_id: request_id.clone(),
        operation,
    })
    .map_err(|_| JobError::Failed(Failure::InvalidResponse))?;
    sender
        .send_async(request)
        .await
        .map_err(|_| JobError::Disconnected)?;
    Ok(request_id)
}
async fn request(
    job: &FolderJob,
    queue: &mut mpsc::Receiver<ControlMessage>,
    sender: &FileControlSender,
    operation: FolderOperation,
    allow_cancel: bool,
) -> Result<FolderOutcome, JobError> {
    #[cfg(test)]
    let is_finish = matches!(&operation, FolderOperation::Finish { .. });
    let id = begin_request(job, sender, operation).await?;
    let end = tokio::time::Instant::now()
        + if allow_cancel {
            RETIRE_WAIT
        } else {
            FOLDER_WAIT
        };
    #[cfg(test)]
    if is_finish && !allow_cancel {
        if let Some(files) = job.files.upgrade() {
            let held = files.folders.held_finish_reply.lock().clone();
            if let Some(held) = held {
                held.observe_deadline(&id, end);
            }
        }
    }
    loop {
        let remaining = end
            .checked_duration_since(tokio::time::Instant::now())
            .ok_or(JobError::Failed(Failure::TimedOut))?;
        let message = next(job, queue, allow_cancel, remaining).await?;
        // Earlier genuine child/preparation replies may already be queued when
        // cancel wakes the worker. They cannot settle the new correlated cancel.
        if allow_cancel && message.kind != MSG_FOLDER_RESPONSE {
            continue;
        }
        if message.kind != MSG_FOLDER_RESPONSE {
            return Err(JobError::Failed(Failure::InvalidResponse));
        }
        let response = message
            .parse_folder_response()
            .map_err(|_| JobError::Failed(Failure::InvalidResponse))?;
        if response.request_id != id {
            if allow_cancel {
                continue;
            }
            return Err(JobError::Failed(Failure::InvalidResponse));
        }
        *job.pending_request.lock() = None;
        return match response.outcome {
            FolderOutcome::Failed { error } => Err(folder_error(error)),
            other => Ok(other),
        };
    }
}

struct DownloadIo {
    namespace: Arc<PrivateReceiveDirectory>,
    builder: Option<ReceivedFolderBuilder>,
    receiver: FileTransferReceiver,
    child: Option<String>,
    started: bool,
    name: String,
    total: u64,
    settled: bool,
}
impl DownloadIo {
    fn create(
        manifest: FolderManifest,
        admission: Admission,
        cache: PathBuf,
    ) -> Result<Self, JobError> {
        let cache = PrivateReceiveDirectory::open(&cache)
            .map_err(|_| JobError::Failed(Failure::DestinationUnavailable))?;
        let namespace = Arc::new(
            PrivateReceiveDirectory::create_under(&cache)
                .map_err(|_| JobError::Failed(Failure::DestinationUnavailable))?,
        );
        let name = manifest.root_name.clone();
        let total = manifest.total_bytes;
        let builder = ReceivedFolderBuilder::create_private(
            namespace.clone(),
            "folder-spool",
            manifest,
            admission,
        )
        .map_err(|_| JobError::Failed(Failure::WriteFailed))?;
        Ok(Self {
            namespace,
            builder: Some(builder),
            receiver: FileTransferReceiver::default(),
            child: None,
            started: false,
            name,
            total,
            settled: false,
        })
    }
    fn message(
        &mut self,
        message: &ControlMessage,
        id: &str,
        size: u64,
    ) -> Result<FileTransferResponse, JobError> {
        let response = match message.kind {
            MSG_FILE_START => {
                let start = message
                    .parse_file_start()
                    .map_err(|_| JobError::Failed(Failure::InvalidResponse))?;
                if self.started
                    || start.transfer_id != id
                    || start.total_bytes != size
                    || start.remote_path.is_some()
                    || !start.direction.eq_ignore_ascii_case("download")
                {
                    return Err(JobError::Failed(Failure::InvalidResponse));
                }
                self.started = true;
                self.receiver.start_private(&start, self.namespace.clone())
            }
            MSG_FILE_CHUNK => {
                let (received_id, offset, eof, bytes) = message
                    .parse_file_chunk()
                    .map_err(|_| JobError::Failed(Failure::InvalidResponse))?;
                if !self.started || received_id != id {
                    return Err(JobError::Failed(Failure::InvalidResponse));
                }
                self.receiver.chunk(id, offset, eof, &bytes)
            }
            MSG_FILE_CANCEL => self.receiver.cancel(id),
            MSG_FILE_ACK => {
                let response = message
                    .parse_file_transfer_response()
                    .map_err(|_| JobError::Failed(Failure::InvalidResponse))?;
                if response.transfer_id != id
                    || !matches!(response.state, WireState::Failed | WireState::Cancelled)
                {
                    return Err(JobError::Failed(Failure::InvalidResponse));
                }
                self.receiver.remote_terminal(response)
            }
            _ => return Err(JobError::Failed(Failure::InvalidResponse)),
        };
        if response.total_bytes != size {
            return Err(JobError::Failed(Failure::InvalidResponse));
        }
        Ok(response)
    }
    fn cleanup(&mut self) -> Result<(), JobError> {
        let failed = self.child.as_ref().is_some_and(|id| {
            self.receiver.cancel(id).error == Some(FileTransferFailure::WriteFailed)
        });
        let builder = self
            .builder
            .take()
            .map_or(Ok(()), ReceivedFolderBuilder::abort);
        let namespace = self.namespace.retire();
        if failed || builder.is_err() || namespace.is_err() {
            Err(JobError::Failed(Failure::WriteFailed))
        } else {
            Ok(())
        }
    }
    fn abort(mut self) -> Result<(), JobError> {
        let result = self.cleanup();
        self.settled = true;
        result
    }
}
impl Drop for DownloadIo {
    fn drop(&mut self) {
        if !self.settled && self.cleanup().is_err() {
            tracing::warn!("Owned folder receive cleanup could not be confirmed");
        }
    }
}

async fn download_child(
    job: &Arc<FolderJob>,
    queue: &mut mpsc::Receiver<ControlMessage>,
    sender: &FileControlSender,
    mut io: DownloadIo,
    group_id: &str,
    entry: &FolderEntry,
    completed: u64,
) -> (Option<DownloadIo>, Result<(), JobError>) {
    let id = match crate::file_api::next_id(&job.task.transport.session()) {
        Ok(id) => id,
        Err(_) => return (Some(io), Err(JobError::Disconnected)),
    };
    *job.expected_child.lock() = Some(id.clone());
    io.child = Some(id.clone());
    io.started = false;
    let pending = match begin_request(
        job,
        sender,
        FolderOperation::DownloadEntry {
            group_id: group_id.into(),
            entry_id: entry.id,
            transfer_id: id.clone(),
        },
    )
    .await
    {
        Ok(id) => id,
        Err(error) => return (Some(io), Err(error)),
    };
    let mut bound = false;
    let mut received = false;
    while !bound || !received {
        let message = match next(job, queue, false, FOLDER_WAIT).await {
            Ok(message) => message,
            Err(error) => return (Some(io), Err(error)),
        };
        if message.kind == MSG_FOLDER_RESPONSE {
            let response = match message.parse_folder_response() {
                Ok(response) => response,
                Err(_) => return (Some(io), Err(JobError::Failed(Failure::InvalidResponse))),
            };
            if response.request_id != pending {
                return (Some(io), Err(JobError::Failed(Failure::InvalidResponse)));
            }
            match response.outcome {
                FolderOutcome::Bound {
                    group_id: group,
                    entry_id,
                    transfer_id,
                } if group == group_id && entry_id == entry.id && transfer_id == id => {
                    bound = true;
                    *job.pending_request.lock() = None;
                }
                FolderOutcome::Failed { error } => return (Some(io), Err(folder_error(error))),
                _ => return (Some(io), Err(JobError::Failed(Failure::InvalidResponse))),
            }
            continue;
        }
        if received {
            return (Some(io), Err(JobError::Failed(Failure::InvalidResponse)));
        }
        let work_id = id.clone();
        let entry_id = entry.id;
        let size = entry.size;
        let work = tokio::task::spawn_blocking(move || {
            let response = io.message(&message, &work_id, size);
            let response = response.and_then(|response| {
                if response.state == WireState::Completed {
                    let receipt = io
                        .receiver
                        .take_committed_file(&work_id)
                        .ok_or(JobError::Failed(Failure::Incomplete))?;
                    io.builder
                        .as_mut()
                        .ok_or(JobError::Failed(Failure::Incomplete))?
                        .import(entry_id, receipt)
                        .map_err(|_| JobError::Failed(Failure::WriteFailed))?;
                }
                Ok(response)
            });
            (io, response)
        })
        .await;
        let (returned, response) = match work {
            Ok(work) => work,
            Err(_) => return (None, Err(JobError::Failed(Failure::WriteFailed))),
        };
        io = returned;
        let response = match response {
            Ok(response) => response,
            Err(error) => return (Some(io), Err(error)),
        };
        match response.state {
            WireState::Failed => {
                return (
                    Some(io),
                    Err(JobError::Failed(
                        response
                            .error
                            .map(Failure::from)
                            .unwrap_or(Failure::InvalidResponse),
                    )),
                )
            }
            WireState::Cancelled => return (Some(io), Err(JobError::Failed(Failure::Incomplete))),
            _ => {}
        }
        if sender
            .send_async(ControlMessage::file_transfer_response(&response))
            .await
            .is_err()
        {
            return (Some(io), Err(JobError::Disconnected));
        }
        // The real ACK byte count drives progress on this captured owner.
        // Never reacquire whichever session happens to be globally active.
        if let Some(files) = job.files.upgrade() {
            files.folder_progress(
                &job.task,
                &io.name,
                completed + response.bytes_received,
                io.total,
            );
        }
        received = response.state == WireState::Completed;
    }
    *job.expected_child.lock() = None;
    io.child = None;
    (Some(io), Ok(()))
}
async fn run_download_body(
    job: Arc<FolderJob>,
    queue: &mut mpsc::Receiver<ControlMessage>,
    sender: &FileControlSender,
    path: String,
    cache: PathBuf,
) -> Result<Completion, JobError> {
    let prepared = request(
        &job,
        queue,
        sender,
        FolderOperation::PrepareDownload { path },
        false,
    )
    .await?;
    let FolderOutcome::Prepared { group_id, header } = prepared else {
        return Err(JobError::Failed(Failure::InvalidResponse));
    };
    *job.remote_group.lock() = Some(group_id.clone());
    header
        .validate()
        .map_err(|_| JobError::Failed(Failure::InvalidResponse))?;
    let empty_manifest = FolderManifest {
        version: 1,
        root_name: header.root_name.clone(),
        total_bytes: header.total_bytes,
        entries: vec![],
    };
    let mut manifest_bytes = serde_json::to_vec(&empty_manifest)
        .map_err(|_| JobError::Failed(Failure::InvalidResponse))?
        .len();
    let mut entries = Vec::new();
    let mut cursor = 0u32;
    loop {
        let page = request(
            &job,
            queue,
            sender,
            FolderOperation::Page {
                group_id: group_id.clone(),
                cursor,
            },
            false,
        )
        .await?;
        let FolderOutcome::Manifest {
            group_id: group,
            cursor: received_cursor,
            entries: part,
            next_cursor,
        } = page
        else {
            return Err(JobError::Failed(Failure::InvalidResponse));
        };
        if group != group_id
            || received_cursor != cursor
            || entries.len() + part.len() > header.total_entries as usize
        {
            return Err(JobError::Failed(Failure::InvalidResponse));
        }
        let next = entries
            .len()
            .checked_add(part.len())
            .ok_or(JobError::Failed(Failure::InvalidResponse))?;
        for entry in &part {
            let bytes = serde_json::to_vec(entry)
                .map_err(|_| JobError::Failed(Failure::InvalidResponse))?
                .len();
            manifest_bytes = manifest_bytes
                .checked_add(bytes)
                .and_then(|value| value.checked_add(usize::from(!entries.is_empty())))
                .ok_or(JobError::Failed(Failure::InvalidResponse))?;
            if manifest_bytes > lumina_core::folder_transfer::MAX_FOLDER_MANIFEST_BYTES {
                return Err(JobError::Failed(Failure::InvalidResponse));
            }
            entries.push(entry.clone());
        }
        match next_cursor {
            Some(value) if value as usize == next && value > cursor => cursor = value,
            Some(_) => return Err(JobError::Failed(Failure::InvalidResponse)),
            None => break,
        }
    }
    if entries.len() != header.total_entries as usize {
        return Err(JobError::Failed(Failure::Incomplete));
    }
    let manifest = FolderManifest {
        version: 1,
        root_name: header.root_name,
        total_bytes: header.total_bytes,
        entries,
    };
    manifest
        .validate()
        .map_err(|_| JobError::Failed(Failure::InvalidResponse))?;
    if let Some(files) = job.files.upgrade() {
        files.folder_progress(&job.task, &manifest.root_name, 0, manifest.total_bytes);
    }
    let active = job.admission();
    let io_manifest = manifest.clone();
    let mut io =
        tokio::task::spawn_blocking(move || DownloadIo::create(io_manifest, active, cache))
            .await
            .map_err(|_| JobError::Failed(Failure::WriteFailed))??;
    let mut completed = 0u64;
    let mut result = Ok(());
    for entry in manifest
        .entries
        .iter()
        .filter(|entry| entry.kind == FolderEntryKind::File)
    {
        let (returned, step) =
            download_child(&job, queue, sender, io, &group_id, entry, completed).await;
        let Some(returned) = returned else {
            return Err(step.err().unwrap_or(JobError::Failed(Failure::WriteFailed)));
        };
        io = returned;
        if let Err(error) = step {
            result = Err(error);
            break;
        }
        completed += entry.size;
    }
    if result.is_ok() {
        result = match request(
            &job,
            queue,
            sender,
            FolderOperation::Finish {
                group_id: group_id.clone(),
            },
            false,
        )
        .await
        {
            Ok(FolderOutcome::Completed {
                group_id: group,
                total_bytes,
                ..
            }) if group == group_id && total_bytes == manifest.total_bytes => Ok(()),
            Ok(_) => Err(JobError::Failed(Failure::InvalidResponse)),
            Err(error) => Err(error),
        };
    }
    if let Err(error) = result {
        *job.expected_child.lock() = None;
        let cleanup = tokio::task::spawn_blocking(move || io.abort())
            .await
            .map_err(|_| JobError::Failed(Failure::WriteFailed))?;
        cleanup?;
        return Err(error);
    }
    let receipt = tokio::task::spawn_blocking(move || {
        let builder = io
            .builder
            .take()
            .ok_or(JobError::Failed(Failure::Incomplete))?;
        let receipt = builder
            .finish()
            .map_err(|_| JobError::Failed(Failure::WriteFailed))?;
        io.settled = true;
        drop(io);
        // Namespace lifetime moves with the authentic spool. It is retired on
        // unpublished failure or explicit forget, not while valid data exists.
        Ok(Completion::Download(receipt))
    })
    .await
    .map_err(|_| JobError::Failed(Failure::WriteFailed))??;
    Ok(receipt)
}

async fn run_download(
    job: Arc<FolderJob>,
    mut queue: mpsc::Receiver<ControlMessage>,
    sender: Arc<FileControlSender>,
    path: String,
    cache: PathBuf,
) -> Result<Completion, JobError> {
    let result = run_download_body(job.clone(), &mut queue, &sender, path, cache).await;
    if result.is_err() {
        *job.expected_child.lock() = None;
        let group_id = job.remote_group.lock().clone();
        if let Some(group_id) = group_id.filter(|_| job.task.transport.is_active()) {
            let outcome = request(
                &job,
                &mut queue,
                &sender,
                FolderOperation::Cancel {
                    group_id: group_id.clone(),
                },
                true,
            )
            .await;
            if matches!(&result, Err(JobError::Cancelled))
                && !matches!(outcome, Ok(FolderOutcome::Cancelled { group_id: ref actual }) if actual == &group_id)
            {
                return Err(JobError::Failed(Failure::TimedOut));
            }
        } else if job.task.transport.is_active() {
            let preparation = { job.preparation_request.lock().clone() };
            if let Some(original) = preparation {
                let outcome = request(
                    &job,
                    &mut queue,
                    &sender,
                    FolderOperation::CancelPending {
                        request_id: original.clone(),
                    },
                    true,
                )
                .await;
                if matches!(&result, Err(JobError::Cancelled))
                    && !matches!(outcome, Ok(FolderOutcome::CancelledPending { request_id }) if request_id == original)
                {
                    return Err(JobError::Failed(Failure::TimedOut));
                }
            }
        }
    }
    result
}

struct UploadSource {
    reader: FolderSourceFile,
    chunks: FileChunker,
}
async fn receive_credit(
    job: &FolderJob,
    queue: &mut mpsc::Receiver<ControlMessage>,
    id: &str,
    credit: &mut FileTransferCredit,
    completed: u64,
    name: &str,
    total: u64,
) -> Result<FileTransferResponse, JobError> {
    loop {
        let end = credit.last_progress() + FOLDER_WAIT;
        let remaining = end
            .checked_duration_since(Instant::now())
            .ok_or(JobError::Failed(Failure::TimedOut))?;
        let message = next(job, queue, false, remaining).await?;
        if message.kind != MSG_FILE_ACK {
            return Err(JobError::Failed(Failure::InvalidResponse));
        }
        let response = message
            .parse_file_transfer_response()
            .map_err(|_| JobError::Failed(Failure::InvalidResponse))?;
        if response.transfer_id != id {
            return Err(JobError::Failed(Failure::InvalidResponse));
        }
        if !credit.acknowledge(&response) {
            continue;
        }
        if let Some(files) = job.files.upgrade() {
            files.folder_progress(&job.task, name, completed + response.bytes_received, total);
        }
        return match response.state {
            WireState::Failed => Err(JobError::Failed(
                response
                    .error
                    .map(Failure::from)
                    .unwrap_or(Failure::InvalidResponse),
            )),
            WireState::Cancelled => Err(JobError::Failed(Failure::Incomplete)),
            _ => Ok(response),
        };
    }
}
async fn upload_child(
    job: &Arc<FolderJob>,
    queue: &mut mpsc::Receiver<ControlMessage>,
    sender: &FileControlSender,
    plan: Arc<FolderDownloadPlan>,
    group_id: &str,
    entry: &FolderEntry,
    completed: u64,
) -> Result<(), JobError> {
    let id = crate::file_api::next_id(&job.task.transport.session())
        .map_err(|_| JobError::Disconnected)?;
    *job.expected_child.lock() = Some(id.clone());
    let bound = request(
        job,
        queue,
        sender,
        FolderOperation::UploadEntry {
            group_id: group_id.into(),
            entry_id: entry.id,
            transfer_id: id.clone(),
        },
        false,
    )
    .await?;
    if !matches!(bound, FolderOutcome::Bound { group_id: ref group, entry_id, transfer_id: ref child }
        if group == group_id && entry_id == entry.id && child == &id)
    {
        return Err(JobError::Failed(Failure::InvalidResponse));
    }
    let entry_id = entry.id;
    let source_plan = plan.clone();
    let chunk_size = sender.chunk_size();
    let mut source = tokio::task::spawn_blocking(move || {
        source_plan
            .open_file(entry_id)
            .map(|(reader, _, _)| UploadSource {
                reader,
                chunks: FileChunker::new(chunk_size),
            })
    })
    .await
    .map_err(|_| JobError::Failed(Failure::SourceReadFailed))?
    .map_err(|_| JobError::Failed(Failure::SourceReadFailed))?;
    if let Some(error) = job.error() {
        drop(source);
        return Err(error);
    }
    let start = FileStartPayload {
        transfer_id: id.clone(),
        file_name: entry
            .components
            .last()
            .cloned()
            .ok_or(JobError::Failed(Failure::InvalidResponse))?,
        total_bytes: entry.size,
        direction: "upload".into(),
        remote_path: None,
    };
    sender
        .send_async(ControlMessage::file_start(&start))
        .await
        .map_err(|_| JobError::Disconnected)?;
    let mut credit = FileTransferCredit::new(entry.size);
    let accepted = receive_credit(
        job,
        queue,
        &id,
        &mut credit,
        completed,
        &plan.manifest().root_name,
        plan.manifest().total_bytes,
    )
    .await?;
    if accepted.state != WireState::Accepted {
        return Err(JobError::Failed(Failure::InvalidResponse));
    }
    loop {
        if let Some(error) = job.error() {
            return Err(error);
        }
        let result = tokio::task::spawn_blocking(move || {
            let chunk = source
                .chunks
                .next_chunk(&mut source.reader)
                .map(|chunk| chunk.map(|(offset, eof, data)| (offset, eof, data.to_vec())));
            (source, chunk)
        })
        .await
        .map_err(|_| JobError::Failed(Failure::SourceReadFailed))?;
        source = result.0;
        if let Some(error) = job.error() {
            drop(source);
            return Err(error);
        }
        let chunk = result
            .1
            .map_err(|_| JobError::Failed(Failure::SourceReadFailed))?;
        let Some((offset, eof, bytes)) = chunk else {
            return Err(JobError::Failed(Failure::Incomplete));
        };
        if !credit
            .reserve(offset, bytes.len(), eof)
            .map_err(|_| JobError::Failed(Failure::InvalidResponse))?
        {
            return Err(JobError::Failed(Failure::InvalidResponse));
        }
        sender
            .send_async(ControlMessage::file_chunk(&id, offset, &bytes, eof))
            .await
            .map_err(|_| JobError::Disconnected)?;
        let response = receive_credit(
            job,
            queue,
            &id,
            &mut credit,
            completed,
            &plan.manifest().root_name,
            plan.manifest().total_bytes,
        )
        .await?;
        if eof {
            if response.state != WireState::Completed {
                return Err(JobError::Failed(Failure::Incomplete));
            }
            break;
        }
        if response.state != WireState::Progress
            || response.bytes_received != offset + bytes.len() as u64
        {
            return Err(JobError::Failed(Failure::InvalidResponse));
        }
    }
    // The held real source is released before group terminal and staging reuse.
    drop(source);
    *job.expected_child.lock() = None;
    Ok(())
}
async fn run_upload_body(
    job: Arc<FolderJob>,
    queue: &mut mpsc::Receiver<ControlMessage>,
    sender: &FileControlSender,
    path: String,
    destination: String,
) -> Result<Completion, JobError> {
    if let Some(error) = job.error() {
        return Err(error);
    }
    let selected = PathBuf::from(path);
    if !selected.is_absolute() {
        return Err(JobError::Failed(Failure::SourceReadFailed));
    }
    let anchor = selected
        .parent()
        .ok_or(JobError::Failed(Failure::SourceReadFailed))?
        .to_owned();
    let leaf = selected
        .file_name()
        .and_then(|leaf| leaf.to_str())
        .ok_or(JobError::Failed(Failure::SourceReadFailed))?
        .to_owned();
    let admission = job.admission();
    let plan = Arc::new(
        tokio::task::spawn_blocking(move || {
            FolderDownloadPlan::prepare(&anchor, Path::new(&leaf), admission)
        })
        .await
        .map_err(|_| JobError::Failed(Failure::SourceReadFailed))?
        .map_err(|_| {
            job.error()
                .unwrap_or(JobError::Failed(Failure::SourceReadFailed))
        })?,
    );
    let manifest = plan.manifest();
    if let Some(files) = job.files.upgrade() {
        files.folder_progress(&job.task, &manifest.root_name, 0, manifest.total_bytes);
    }
    let header = FolderHeader {
        root_name: manifest.root_name.clone(),
        total_entries: manifest.entries.len() as u32,
        total_bytes: manifest.total_bytes,
    };
    let prepared = request(
        &job,
        queue,
        sender,
        FolderOperation::BeginUpload {
            destination,
            header: header.clone(),
        },
        false,
    )
    .await?;
    let FolderOutcome::Prepared {
        group_id,
        header: actual_header,
    } = prepared
    else {
        return Err(JobError::Failed(Failure::InvalidResponse));
    };
    if actual_header != header {
        return Err(JobError::Failed(Failure::InvalidResponse));
    }
    *job.remote_group.lock() = Some(group_id.clone());
    let mut cursor = 0;
    while cursor < manifest.entries.len() {
        let page = manifest
            .page(cursor)
            .map_err(|_| JobError::Failed(Failure::InvalidResponse))?;
        let result = request(
            &job,
            queue,
            sender,
            FolderOperation::UploadPage {
                group_id: group_id.clone(),
                cursor: cursor as u32,
                entries: page.entries.to_vec(),
            },
            false,
        )
        .await?;
        if !matches!(result, FolderOutcome::Ready { group_id: ref actual } if actual == &group_id) {
            return Err(JobError::Failed(Failure::InvalidResponse));
        }
        cursor += page.entries.len();
    }
    let sealed = request(
        &job,
        queue,
        sender,
        FolderOperation::SealUpload {
            group_id: group_id.clone(),
        },
        false,
    )
    .await?;
    if !matches!(sealed, FolderOutcome::Ready { group_id: ref actual } if actual == &group_id) {
        return Err(JobError::Failed(Failure::InvalidResponse));
    }
    let mut completed = 0u64;
    for entry in manifest
        .entries
        .iter()
        .filter(|entry| entry.kind == FolderEntryKind::File)
    {
        upload_child(
            &job,
            queue,
            sender,
            plan.clone(),
            &group_id,
            entry,
            completed,
        )
        .await?;
        completed += entry.size;
    }
    let response = request(
        &job,
        queue,
        sender,
        FolderOperation::Finish {
            group_id: group_id.clone(),
        },
        false,
    )
    .await?;
    let FolderOutcome::Completed {
        group_id: actual,
        total_bytes,
        confirmation,
    } = response
    else {
        return Err(JobError::Failed(Failure::InvalidResponse));
    };
    if actual != group_id || total_bytes != manifest.total_bytes {
        return Err(JobError::Failed(Failure::InvalidResponse));
    }
    drop(plan);
    Ok(Completion::Upload(confirmation))
}
async fn run_upload(
    job: Arc<FolderJob>,
    mut queue: mpsc::Receiver<ControlMessage>,
    sender: Arc<FileControlSender>,
    path: String,
    destination: String,
) -> Result<Completion, JobError> {
    let result = run_upload_body(job.clone(), &mut queue, &sender, path, destination).await;
    if result.is_err() {
        *job.expected_child.lock() = None;
        let group_id = job.remote_group.lock().clone();
        if let Some(group_id) = group_id.filter(|_| job.task.transport.is_active()) {
            let outcome = request(
                &job,
                &mut queue,
                &sender,
                FolderOperation::Cancel {
                    group_id: group_id.clone(),
                },
                true,
            )
            .await;
            match outcome {
                // A correlated remote reply proves publication independently of
                // why the preceding request failed. A lost Finish response or
                // local timeout cannot erase this authentic saved result.
                Ok(FolderOutcome::Completed {
                    group_id: actual,
                    total_bytes,
                    confirmation,
                }) if actual == group_id && total_bytes == job.task.record.lock().total_bytes => {
                    return Ok(Completion::Upload(confirmation))
                }
                Ok(FolderOutcome::Cancelled { group_id: actual }) if actual == group_id => {}
                _ if matches!(&result, Err(JobError::Cancelled)) => {
                    return Err(JobError::Failed(Failure::TimedOut))
                }
                _ => {}
            }
        } else if job.task.transport.is_active() {
            let preparation = { job.preparation_request.lock().clone() };
            if let Some(original) = preparation {
                let outcome = request(
                    &job,
                    &mut queue,
                    &sender,
                    FolderOperation::CancelPending {
                        request_id: original.clone(),
                    },
                    true,
                )
                .await;
                match outcome {
                    Ok(FolderOutcome::Completed {
                        total_bytes,
                        confirmation,
                        ..
                    }) if job.task.total_known.load(Ordering::Acquire)
                        && total_bytes == job.task.record.lock().total_bytes =>
                    {
                        return Ok(Completion::Upload(confirmation))
                    }
                    Ok(FolderOutcome::CancelledPending { request_id })
                        if request_id == original => {}
                    _ if matches!(&result, Err(JobError::Cancelled)) => {
                        return Err(JobError::Failed(Failure::TimedOut))
                    }
                    _ => {}
                }
            }
        }
    }
    result
}

#[cfg(test)]
mod ownership_tests {
    use super::*;

    #[tokio::test]
    async fn cancelling_actual_join_waiter_returns_pending_worker_for_a_later_join() {
        let release = Arc::new(tokio::sync::Notify::new());
        let witness = Arc::new(AtomicBool::new(false));
        let worker_release = release.clone();
        let worker_witness = witness.clone();
        let slot = Arc::new(Mutex::new(Some(tokio::spawn(async move {
            worker_release.notified().await;
            worker_witness.store(true, Ordering::Release);
        }))));
        let borrowed = Arc::new(tokio::sync::Notify::new());
        let waiter_slot = slot.clone();
        let waiter_borrowed = borrowed.clone();
        let mut waiter = tokio::spawn(async move {
            let mut owned = PendingFolderJoin::take(&waiter_slot).unwrap();
            waiter_borrowed.notify_one();
            owned.handle.as_mut().unwrap().await.unwrap();
            owned.handle.take();
        });
        tokio::time::timeout(Duration::from_secs(2), borrowed.notified())
            .await
            .unwrap();
        waiter.abort();
        assert!(tokio::time::timeout(Duration::from_secs(2), &mut waiter)
            .await
            .unwrap()
            .unwrap_err()
            .is_cancelled());
        assert!(!witness.load(Ordering::Acquire));
        let mut returned = PendingFolderJoin::take(&slot)
            .expect("cancelling a waiter must retain the actual owned worker");
        release.notify_one();
        tokio::time::timeout(Duration::from_secs(2), returned.handle.as_mut().unwrap())
            .await
            .unwrap()
            .unwrap();
        returned.handle.take();
        assert!(witness.load(Ordering::Acquire));
        assert!(slot.lock().is_none());
    }
}
