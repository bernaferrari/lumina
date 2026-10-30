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

mod download;
mod upload;
use download::*;
use upload::*;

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
            match PendingFolderJoin::take(&job.supervisor) {
                Some(mut owned) => {
                    let joined = owned.handle.as_mut().expect("exact owned supervisor").await;
                    owned.handle.take();
                    job.joined.store(true, Ordering::Release);
                    if joined.is_err() {
                        result = Err("actual supervisor panicked");
                    }
                }
                _ => {
                    if !job.joined.load(Ordering::Acquire) {
                        result = Err("actual supervisor remains owned by another join waiter");
                    }
                }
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
    if !allow_cancel && let Some(error) = job.error() {
        return Err(error);
    }
    let end = tokio::time::Instant::now() + wait;
    loop {
        let changed = job.task.folder_changed.notified();
        tokio::pin!(changed);
        changed.as_mut().enable();
        if !allow_cancel && let Some(error) = job.error() {
            return Err(error);
        }
        tokio::select! {
            biased;
            _ = job.task.transport.cancelled() => return Err(JobError::Disconnected),
            _ = &mut changed => { if !allow_cancel && let Some(error) = job.error() { return Err(error); } },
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
    if is_finish
        && !allow_cancel
        && let Some(files) = job.files.upgrade()
    {
        let held = files.folders.held_finish_reply.lock().clone();
        if let Some(held) = held {
            held.observe_deadline(&id, end);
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

#[cfg(test)]
mod ownership_tests;
