//! Authenticated connection-owned file control. Receiver completion is never inferred from sends.
mod actor;
pub use actor::FileTransferActor;
#[cfg(unix)]
mod folders;
use crate::quic::SharedControlSender;
use lumina_core::control::{
    ControlMessage, FileStartPayload, FileTransferFailure as Failure,
    FileTransferResponse as Response, FileTransferState as State, FILE_CHUNK_SIZE, MSG_FILE_ACK,
    MSG_FILE_CANCEL, MSG_FILE_CHUNK, MSG_FILE_DOWNLOAD_REQUEST, MSG_FILE_START,
};
use lumina_core::error::{LuminaError, Result};
use lumina_core::file_browser::{
    open_download_file, resolve_upload_directory, validate_upload_destination,
};
use lumina_core::file_transfer::{FileChunker, FileTransferReceiver};
use parking_lot::Mutex;
use std::collections::HashMap;
use std::sync::Arc;
use std::time::Duration;

#[derive(Clone)]
pub enum FileTransferSender {
    Quic(SharedControlSender),
    #[cfg(feature = "webrtc")]
    WebRtc(Arc<crate::webrtc::WebRtcConnection>),
}
impl FileTransferSender {
    async fn send(&self, message: ControlMessage) -> Result<()> {
        match self {
            Self::Quic(writer) => writer.send_message(&message).await,
            #[cfg(feature = "webrtc")]
            Self::WebRtc(connection) => tokio::time::timeout(
                Duration::from_secs(3),
                connection.send_control(&message.encode()),
            )
            .await
            .map_err(|_| {
                LuminaError::Io(std::io::Error::new(
                    std::io::ErrorKind::TimedOut,
                    "file control send timed out",
                ))
            })?,
        }
    }
    fn chunk_size(&self) -> usize {
        match self {
            Self::Quic(_) => FILE_CHUNK_SIZE,
            #[cfg(feature = "webrtc")]
            Self::WebRtc(_) => FILE_CHUNK_SIZE / 2,
        }
    }
}
/// Reports a receiver-confirmed completion; filenames contain no directory path.
pub type FileTransferCompletionCallback = Arc<dyn Fn(&str, &str, u64) + Send + Sync>;

/// Receiver credit for one file sender. Callers bind identity and serialize this
/// state with their own task lock; no registry/writer lock is held while waiting.
/// One data chunk may be admitted only after acceptance and ACK of its predecessor.
pub struct FileTransferCredit {
    total: u64,
    accepted: bool,
    admitted_end: u64,
    received: u64,
    eof_admitted: bool,
    terminal: bool,
    last_progress: std::time::Instant,
}
impl FileTransferCredit {
    pub fn new(total: u64) -> Self {
        Self {
            total,
            accepted: false,
            admitted_end: 0,
            received: 0,
            eof_admitted: false,
            terminal: false,
            last_progress: std::time::Instant::now(),
        }
    }
    pub fn counts(&self) -> (u64, u64) {
        (self.received, self.total)
    }
    pub fn last_progress(&self) -> std::time::Instant {
        self.last_progress
    }
    pub fn is_terminal(&self) -> bool {
        self.terminal
    }
    /// Reserve one current chunk before its actual send, so an immediately
    /// arriving real ACK cannot race publication. Future offsets cannot grant credit.
    pub fn reserve(&mut self, offset: u64, length: usize, eof: bool) -> Result<bool> {
        let length = u64::try_from(length)
            .map_err(|_| LuminaError::Transport("file chunk length overflow".into()))?;
        let end = offset
            .checked_add(length)
            .ok_or_else(|| LuminaError::Transport("file chunk offset overflow".into()))?;
        if self.terminal || self.eof_admitted || offset != self.admitted_end || end > self.total {
            return Err(LuminaError::Transport("invalid file sender offset".into()));
        }
        if !self.accepted || self.received < offset {
            return Ok(false);
        }
        self.admitted_end = end;
        self.eof_admitted = eof;
        Ok(true)
    }
    /// Only authenticated, task-matching callers feed this method. A replay,
    /// backwards count, foreign total or ACK for unsent bytes cannot renew activity.
    pub fn acknowledge(&mut self, response: &Response) -> bool {
        if response.validate().is_err()
            || self.terminal
            || response.total_bytes != self.total
            || response.bytes_received < self.received
            || response.bytes_received > self.admitted_end
        {
            return false;
        }
        match response.state {
            State::Accepted => {
                if self.accepted {
                    return false;
                }
                self.accepted = true;
                self.last_progress = std::time::Instant::now();
            }
            State::Progress => {
                if !self.accepted || response.bytes_received == self.received {
                    return false;
                }
                self.received = response.bytes_received;
                self.last_progress = std::time::Instant::now();
            }
            State::Completed => {
                if !self.accepted || !self.eof_admitted || self.admitted_end != self.total {
                    return false;
                }
                self.received = response.bytes_received;
                self.terminal = true;
            }
            State::Failed | State::Cancelled => {
                self.received = response.bytes_received;
                self.terminal = true;
            }
        }
        true
    }
}

struct Download {
    file_name: String,
    #[cfg(test)]
    abort: tokio::task::AbortHandle,
    credit: Arc<Mutex<FileTransferCredit>>,
    changed: Arc<tokio::sync::Notify>,
    worker: DownloadWorker,
    #[cfg(unix)]
    folder_entry: Option<(String, u32)>,
}

// A started blocking task cannot be interrupted by AbortHandle. Keep its actual
// completion owner even when a caller cancels a join or its bounded wait expires.
struct DownloadWorker {
    join: Option<tokio::task::JoinHandle<()>>,
    active: Arc<std::sync::atomic::AtomicBool>,
    changed: Arc<tokio::sync::Notify>,
}
impl DownloadWorker {
    fn stop(&self) {
        self.active
            .store(false, std::sync::atomic::Ordering::Release);
        self.changed.notify_waiters();
    }
}
impl std::future::Future for DownloadWorker {
    type Output = std::result::Result<(), tokio::task::JoinError>;
    fn poll(
        self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
    ) -> std::task::Poll<Self::Output> {
        let this = self.get_mut();
        let result = std::future::Future::poll(
            std::pin::Pin::new(this.join.as_mut().expect("owned download join")),
            cx,
        );
        if result.is_ready() {
            this.join.take();
        }
        result
    }
}
impl Drop for DownloadWorker {
    fn drop(&mut self) {
        self.stop();
        let Some(join) = self.join.take() else {
            return;
        };
        if let Ok(runtime) = tokio::runtime::Handle::try_current() {
            // This preserves ownership; it does not certify cleanup to a caller
            // whose wait was cancelled or timed out.
            runtime.spawn(async move {
                if join.await.is_err() {
                    tracing::warn!("Owned download source cleanup could not be confirmed");
                }
            });
        } else {
            // The blocking closure still owns its real file until it returns.
            tracing::warn!("Owned download source join owner unavailable; cleanup unconfirmed");
        }
    }
}

pub struct FileTransferSession {
    sender: FileTransferSender,
    supported: bool,
    incoming: FileTransferReceiver,
    downloads: Arc<Mutex<HashMap<String, Download>>>,
    source_slots: Arc<tokio::sync::Semaphore>,
    admission: Arc<dyn Fn() -> bool + Send + Sync>,
    completion: Option<FileTransferCompletionCallback>,
    upload_names: HashMap<String, String>,
    #[cfg(unix)]
    folders: Option<folders::FolderSession>,
    #[cfg(unix)]
    preparations: Arc<Mutex<actor::Preparations>>,
}
impl Drop for FileTransferSession {
    fn drop(&mut self) {
        let tasks: Vec<_> = self
            .downloads
            .lock()
            .drain()
            .map(|(_, task)| task)
            .collect();
        for task in tasks {
            task.worker.stop();
        }
    }
}
impl FileTransferSession {
    pub fn new(sender: FileTransferSender, supported: bool) -> Self {
        Self {
            sender,
            supported,
            incoming: FileTransferReceiver::default(),
            downloads: Arc::new(Mutex::new(HashMap::new())),
            source_slots: Arc::new(tokio::sync::Semaphore::new(8)),
            admission: Arc::new(|| true),
            completion: None,
            upload_names: HashMap::new(),
            #[cfg(unix)]
            folders: Some(folders::FolderSession::new()),
            #[cfg(unix)]
            preparations: Arc::new(Mutex::new(actor::Preparations::default())),
        }
    }
    pub fn with_admission_guard(mut self, admission: Arc<dyn Fn() -> bool + Send + Sync>) -> Self {
        self.admission = admission;
        self
    }
    /// Only the application may provide this authentic prevalidated private cache.
    #[cfg(unix)]
    pub fn with_private_folder_cache(
        mut self,
        cache: Arc<lumina_core::file_transfer::PrivateReceiveDirectory>,
    ) -> Self {
        self.folders
            .as_mut()
            .expect("folder session")
            .set_private_cache(cache);
        self
    }
    /// Admission must already be retired. No map/registry lock spans these joins.
    async fn retire_joined(&mut self) -> Result<()> {
        let tasks: Vec<_> = self
            .downloads
            .lock()
            .drain()
            .map(|(_, task)| task)
            .collect();
        for task in &tasks {
            task.worker.stop();
            task.changed.notify_waiters();
        }
        let mut source_failed = false;
        for mut task in tasks {
            // One worker panic must not skip other source joins, folder cleanup
            // or the actual incoming receiver's partial-file retirement.
            source_failed |= (&mut task.worker).await.is_err();
        }
        #[cfg(unix)]
        let cleanup = if let Some(mut folders) = self.folders.take() {
            let result = folders.retire_joined(self).await.map_err(|_| {
                LuminaError::Io(std::io::Error::other("Owned folder cleanup unconfirmed"))
            });
            self.folders = Some(folders);
            result
        } else {
            Ok(())
        };
        #[cfg(not(unix))]
        let cleanup: Result<()> = Ok(());
        let incoming = self.incoming.retire();
        self.upload_names.clear();
        let sources = if source_failed {
            Err(LuminaError::Transport(
                "file source worker did not retire".into(),
            ))
        } else {
            Ok(())
        };
        sources.and(cleanup).and(incoming)
    }
    #[cfg(all(test, unix))]
    fn with_folder_cache(mut self, path: &std::path::Path) -> Self {
        self.folders
            .as_mut()
            .expect("folder session")
            .set_cache(path);
        self
    }
    #[cfg(all(test, unix))]
    fn with_folder_import_gate(mut self, gate: Arc<folders::ImportGate>) -> Self {
        self.folders
            .as_mut()
            .expect("folder session")
            .set_import_gate(gate);
        self
    }
    #[cfg(all(test, unix))]
    fn folder_private_path(&self) -> Option<std::path::PathBuf> {
        self.folders.as_ref()?.private_path()
    }
    pub fn with_completion_callback(mut self, completion: FileTransferCompletionCallback) -> Self {
        self.completion = Some(completion);
        self
    }
    fn incoming_outcome(&mut self, response: &Response) {
        if !response.is_terminal() {
            return;
        }
        let Some(name) = self.upload_names.remove(&response.transfer_id) else {
            return;
        };
        if response.state == State::Completed {
            self.completed("upload", &name, response.bytes_received);
        }
    }
    fn completed(&self, direction: &str, name: &str, size: u64) {
        if let Some(completion) = &self.completion {
            completion(direction, name, size);
        }
    }
    /// Returns false for non-file control. All task state belongs to this one connection.
    pub async fn handle(&mut self, message: &ControlMessage, permitted: bool) -> Result<bool> {
        if message.kind == lumina_core::control::MSG_LIST_DIR {
            if !(self.admission)() {
                return Err(LuminaError::Auth(
                    "file connection permission retired".into(),
                ));
            }
            if permitted {
                let request = message.parse_list_dir()?;
                let listing = lumina_core::file_browser::list_directory(&request.path);
                self.sender.send(ControlMessage::dir_list(&listing)).await?;
            }
            return Ok(true);
        }
        #[cfg(unix)]
        if message.kind == lumina_core::control::MSG_FOLDER_REQUEST {
            if !(self.admission)() {
                return Err(LuminaError::Auth(
                    "file connection permission retired".into(),
                ));
            }
            if !self.supported {
                return Err(LuminaError::NegotiationFailed(
                    "Authenticated file completion is required".into(),
                ));
            }
            let request = message.parse_folder_request()?;
            let mut folders = self.folders.take().expect("one synchronous folder handler");
            let result = folders.handle(self, request, permitted).await;
            self.folders = Some(folders);
            result?;
            return Ok(true);
        }
        if !matches!(
            message.kind,
            MSG_FILE_START
                | MSG_FILE_CHUNK
                | MSG_FILE_ACK
                | MSG_FILE_CANCEL
                | MSG_FILE_DOWNLOAD_REQUEST
        ) {
            return Ok(false);
        }
        if !(self.admission)() {
            return Err(LuminaError::Auth(
                "file connection permission retired".into(),
            ));
        }
        if !self.supported {
            return Err(LuminaError::NegotiationFailed(
                "Peer must update to confirm file completion".into(),
            ));
        }
        match message.kind {
            MSG_FILE_START => {
                let start = message.parse_file_start()?;
                let response = if !permitted {
                    self.incoming.reject(
                        &start.transfer_id,
                        start.total_bytes,
                        Failure::PermissionDenied,
                    )
                } else {
                    self.start_upload(&start)
                };
                let ordinary_upload = {
                    #[cfg(unix)]
                    {
                        !self
                            .folders
                            .as_ref()
                            .is_some_and(|folders| folders.is_upload_child(&start.transfer_id))
                    }
                    #[cfg(not(unix))]
                    {
                        true
                    }
                };
                if response.state == State::Accepted && ordinary_upload {
                    let name = start
                        .file_name
                        .rsplit(['/', '\\'])
                        .next()
                        .filter(|name| !name.is_empty())
                        .unwrap_or("received.bin")
                        .to_owned();
                    self.upload_names.insert(start.transfer_id, name);
                }
                self.incoming_outcome(&response);
                self.sender
                    .send(ControlMessage::file_transfer_response(&response))
                    .await?;
            }
            MSG_FILE_CHUNK => {
                let (id, offset, eof, bytes) = message.parse_file_chunk()?;
                let response = if permitted {
                    self.incoming.chunk(&id, offset, eof, &bytes)
                } else {
                    self.incoming.reject(&id, 0, Failure::PermissionDenied)
                };
                #[cfg(unix)]
                if self.folders.as_mut().is_some_and(|folders| {
                    folders.import_eof(
                        &mut self.incoming,
                        &response,
                        self.sender.clone(),
                        self.admission.clone(),
                    )
                }) {
                    return Ok(true);
                }
                #[cfg(unix)]
                if let Some(child) = self
                    .folders
                    .as_ref()
                    .and_then(|folders| folders.child_reply(&response))
                {
                    if let Some(reply) = child {
                        self.sender
                            .send(ControlMessage::file_transfer_response(&reply))
                            .await?;
                    }
                    return Ok(true);
                }
                self.incoming_outcome(&response);
                self.sender
                    .send(ControlMessage::file_transfer_response(&response))
                    .await?;
            }
            MSG_FILE_CANCEL => {
                let cancel = message.parse_file_transfer_cancel()?;
                #[cfg(unix)]
                {
                    let upload_child = self
                        .folders
                        .as_ref()
                        .is_some_and(|folders| folders.is_upload_child(&cancel.transfer_id));
                    let download_counts = self
                        .downloads
                        .lock()
                        .get(&cancel.transfer_id)
                        .filter(|task| task.folder_entry.is_some())
                        .map(|task| task.credit.lock().counts());
                    if upload_child || download_counts.is_some() {
                        let before = if upload_child {
                            self.incoming.cancel(&cancel.transfer_id)
                        } else {
                            let (received, total) = download_counts.expect("owned folder source");
                            Response {
                                transfer_id: cancel.transfer_id.clone(),
                                bytes_received: received,
                                total_bytes: total,
                                state: State::Cancelled,
                                error: None,
                            }
                        };
                        let mut folders = self.folders.take().expect("one folder handler");
                        let result = folders.cancel(self).await;
                        self.folders = Some(folders);
                        let response = match result {
                            Ok(()) => Response {
                                state: State::Cancelled,
                                error: None,
                                ..before
                            },
                            Err(_) => failed(
                                &before.transfer_id,
                                before.bytes_received,
                                before.total_bytes,
                                Failure::WriteFailed,
                            ),
                        };
                        self.sender
                            .send(ControlMessage::file_transfer_response(&response))
                            .await?;
                        return Ok(true);
                    }
                }
                let task = self.downloads.lock().remove(&cancel.transfer_id);
                let response = if let Some(task) = task {
                    let (_, (received, total)) = retire_download(task).await?;
                    Response {
                        transfer_id: cancel.transfer_id,
                        bytes_received: received,
                        total_bytes: total,
                        state: State::Cancelled,
                        error: None,
                    }
                } else {
                    self.incoming.cancel(&cancel.transfer_id)
                };
                self.incoming_outcome(&response);
                self.sender
                    .send(ControlMessage::file_transfer_response(&response))
                    .await?;
            }
            MSG_FILE_ACK => {
                let response = message.parse_file_transfer_response()?;
                let (terminal, changed) = {
                    let mut tasks = self.downloads.lock();
                    if let Some(task) = tasks.get_mut(&response.transfer_id) {
                        let valid = task.credit.lock().acknowledge(&response);
                        let changed = valid.then(|| task.changed.clone());
                        let terminal = if valid && response.is_terminal() {
                            tasks.remove(&response.transfer_id)
                        } else {
                            None
                        };
                        (terminal, changed)
                    } else {
                        (None, None)
                    }
                };
                if let Some(changed) = changed {
                    changed.notify_waiters();
                }
                if let Some(task) = terminal {
                    #[cfg(unix)]
                    let folder_entry = task.folder_entry.clone();
                    let (file_name, _) = retire_download(task).await?;
                    #[cfg(unix)]
                    if response.state == State::Completed {
                        if let Some((group, entry)) = folder_entry {
                            self.folders
                                .as_mut()
                                .expect("folder session")
                                .download_completed(&group, entry);
                        }
                    }
                    if response.state == State::Completed {
                        self.completed("download", &file_name, response.bytes_received);
                    }
                }
            }
            MSG_FILE_DOWNLOAD_REQUEST => {
                let request = message.parse_file_download_request()?;
                let previous = self.downloads.lock().remove(&request.transfer_id);
                let duplicate = previous.is_some();
                if let Some(previous) = previous {
                    retire_download(previous).await?;
                }
                let failure = if !permitted {
                    Some(Failure::PermissionDenied)
                } else if duplicate {
                    Some(Failure::InvalidTransfer)
                } else if self.downloads.lock().len() >= 8 {
                    Some(Failure::TooManyTransfers)
                } else {
                    None
                };
                if let Some(error) = failure {
                    self.sender
                        .send(ControlMessage::file_transfer_response(&failed(
                            &request.transfer_id,
                            0,
                            0,
                            error,
                        )))
                        .await?;
                    return Ok(true);
                }
                // Open and validate the chosen source BEFORE publishing FILE_START.
                let opened = match open_download_file(&request.path) {
                    Ok(opened) => opened,
                    Err(_) => {
                        self.sender
                            .send(ControlMessage::file_transfer_response(&failed(
                                &request.transfer_id,
                                0,
                                0,
                                Failure::SourceUnavailable,
                            )))
                            .await?;
                        return Ok(true);
                    }
                };
                if !self.spawn_download(
                    request.transfer_id.clone(),
                    (Box::new(opened.0), opened.1, opened.2),
                    None,
                ) {
                    self.sender
                        .send(ControlMessage::file_transfer_response(&failed(
                            &request.transfer_id,
                            0,
                            0,
                            Failure::TooManyTransfers,
                        )))
                        .await?;
                }
            }
            _ => unreachable!(),
        }
        Ok(true)
    }
    fn start_upload(&mut self, start: &FileStartPayload) -> Response {
        #[cfg(unix)]
        if let Some(private) = self
            .folders
            .as_mut()
            .and_then(|folders| folders.private_start(start))
        {
            return match private {
                Ok(namespace) => self.incoming.start_private(start, namespace),
                Err(_) => self.incoming.reject(
                    &start.transfer_id,
                    start.total_bytes,
                    Failure::InvalidTransfer,
                ),
            };
        }
        if let Some(path) = start.remote_path.as_deref() {
            match resolve_upload_directory(Some(path)).and_then(|destination| {
                validate_upload_destination(&destination, &start.file_name)?;
                Ok(destination)
            }) {
                Ok(destination) => self.incoming.start(start, Some(&destination)),
                Err(_) => self.incoming.reject(
                    &start.transfer_id,
                    start.total_bytes,
                    Failure::DestinationUnavailable,
                ),
            }
        } else {
            self.incoming.start(start, None)
        }
    }
    fn spawn_download(
        &mut self,
        transfer_id: String,
        opened: (Box<dyn std::io::Read + Send>, String, u64),
        folder_entry: Option<(String, u32)>,
    ) -> bool {
        // Retained joins still hold a source slot after map removal/caller
        // cancellation. Never queue another physical worker beyond the same 8.
        let Ok(source_slot) = self.source_slots.clone().try_acquire_owned() else {
            return false;
        };
        #[cfg(not(unix))]
        let _ = folder_entry;
        let file_name = opened.1.clone();
        let credit = Arc::new(Mutex::new(FileTransferCredit::new(opened.2)));
        let changed = Arc::new(tokio::sync::Notify::new());
        let worker_credit = credit.clone();
        let worker_changed = changed.clone();
        let sender = self.sender.clone();
        let id = transfer_id.clone();
        let tasks = self.downloads.clone();
        let admitted = self.admission.clone();
        let active = Arc::new(std::sync::atomic::AtomicBool::new(true));
        let worker_active = active.clone();
        let admission: Arc<dyn Fn() -> bool + Send + Sync> = Arc::new(move || {
            worker_active.load(std::sync::atomic::Ordering::Acquire) && admitted()
        });
        let runtime = tokio::runtime::Handle::current();
        let (published, admission_ready) = tokio::sync::oneshot::channel();
        // Existing admission caps downloads at eight per owned connection.
        // The same sender/credit future runs on a captured blocking worker, so
        // FileChunker's real Read calls never occupy a Tokio scheduler thread.
        let worker = tokio::task::spawn_blocking(move || {
            runtime.block_on(async move {
                let _source_slot = source_slot;
                if admission_ready.await.is_err() {
                    return;
                }
                let result = send_download(
                    &sender,
                    &id,
                    opened,
                    admission.as_ref(),
                    &worker_credit,
                    &worker_changed,
                )
                .await;
                // send_download owns and drops the real source before waiting
                // for remote commit or publishing any terminal failure.
                let result = match result {
                    Ok(()) => {
                        wait_download_credit(
                            &worker_credit,
                            &worker_changed,
                            None,
                            admission.as_ref(),
                            Duration::from_secs(30),
                        )
                        .await
                    }
                    Err(error) => Err(error),
                };
                if let Err(failure) = result {
                    let retained = {
                        let mut tasks = tasks.lock();
                        if tasks
                            .get(&id)
                            .is_some_and(|task| Arc::ptr_eq(&task.credit, &worker_credit))
                        {
                            tasks.remove(&id)
                        } else {
                            None
                        }
                    };
                    if retained.is_none() || !admission() {
                        return;
                    }
                    let (received, total) = worker_credit.lock().counts();
                    let _ = sender
                        .send(ControlMessage::file_transfer_response(&failed(
                            &id, received, total, failure,
                        )))
                        .await;
                }
            })
        });
        self.downloads.lock().insert(
            transfer_id,
            Download {
                file_name,
                #[cfg(test)]
                abort: worker.abort_handle(),
                credit,
                changed: changed.clone(),
                worker: DownloadWorker {
                    join: Some(worker),
                    active,
                    changed,
                },
                #[cfg(unix)]
                folder_entry,
            },
        );
        let _ = published.send(());
        true
    }
}
fn failed(id: &str, received: u64, total: u64, error: Failure) -> Response {
    Response {
        transfer_id: id.into(),
        bytes_received: received,
        total_bytes: total,
        state: State::Failed,
        error: Some(error),
    }
}
async fn retire_download(mut task: Download) -> Result<(String, (u64, u64))> {
    let counts = task.credit.lock().counts();
    task.worker.stop();
    // Join the actual blocking source owner before terminal ACK/audit. Timeout
    // is cleanup-unconfirmed, not Cancelled; Drop preserves the outstanding join.
    tokio::time::timeout(Duration::from_secs(3), &mut task.worker)
        .await
        .map_err(|_| LuminaError::Transport("file source worker did not retire".into()))?
        .map_err(|_| LuminaError::Transport("file source worker did not retire".into()))?;
    Ok((task.file_name, counts))
}
async fn wait_download_credit(
    credit: &Mutex<FileTransferCredit>,
    changed: &tokio::sync::Notify,
    chunk: Option<(u64, usize, bool)>,
    admission: &(dyn Fn() -> bool + Send + Sync),
    inactivity: Duration,
) -> std::result::Result<(), Failure> {
    loop {
        // Register before inspecting state so a matching ACK cannot be lost.
        let notified = changed.notified();
        tokio::pin!(notified);
        notified.as_mut().enable();
        if !admission() {
            return Err(Failure::PermissionDenied);
        }
        let end = {
            let mut credit = credit.lock();
            if let Some((offset, length, eof)) = chunk {
                if credit
                    .reserve(offset, length, eof)
                    .map_err(|_| Failure::ReadFailed)?
                {
                    return Ok(());
                }
            } else if credit.is_terminal() {
                return Ok(());
            }
            let end = credit.last_progress() + inactivity;
            if std::time::Instant::now() >= end {
                credit.terminal = true;
                return Err(Failure::TimedOut);
            }
            end
        };
        // Accepted/increasing Progress wakes immediately. The existing bounded
        // permission recheck also retires a guard without a transport notification.
        let next = tokio::time::Instant::from_std(end)
            .min(tokio::time::Instant::now() + Duration::from_millis(100));
        tokio::select! {
            _ = notified => {},
            _ = tokio::time::sleep_until(next) => {},
        }
    }
}
fn send_failure(error: LuminaError) -> Failure {
    if matches!(error, LuminaError::Io(ref io) if io.kind() == std::io::ErrorKind::TimedOut) {
        Failure::TimedOut
    } else {
        Failure::ReadFailed
    }
}
async fn send_download(
    sender: &FileTransferSender,
    id: &str,
    (mut file, name, total): (Box<dyn std::io::Read + Send>, String, u64),
    admission: &(dyn Fn() -> bool + Send + Sync),
    credit: &Mutex<FileTransferCredit>,
    changed: &tokio::sync::Notify,
) -> std::result::Result<(), Failure> {
    if !admission() {
        return Err(Failure::PermissionDenied);
    }
    sender
        .send(ControlMessage::file_start(&FileStartPayload {
            transfer_id: id.into(),
            file_name: name,
            total_bytes: total,
            direction: "DOWNLOAD".into(),
            remote_path: None,
        }))
        .await
        .map_err(send_failure)?;
    let mut chunks = FileChunker::new(sender.chunk_size());
    loop {
        // Do not start another real read after exact-owner cancellation.
        if !admission() {
            return Err(Failure::PermissionDenied);
        }
        let Some((offset, eof, bytes)) = chunks
            .next_chunk(&mut file)
            .map_err(|_| Failure::ReadFailed)?
        else {
            break;
        };
        wait_download_credit(
            credit,
            changed,
            Some((offset, bytes.len(), eof)),
            admission,
            Duration::from_secs(30),
        )
        .await?;
        if !admission() {
            return Err(Failure::PermissionDenied);
        }
        sender
            .send(ControlMessage::file_chunk(id, offset, bytes, eof))
            .await
            .map_err(send_failure)?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    include!("file_transfers/folder_tests.rs");
    use super::*;
    use crate::quic::{ControlStream, QuicClient, QuicConfig, QuicConnection, QuicServer};
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
    static NEXT: AtomicU64 = AtomicU64::new(0);
    const DEADLINE: Duration = Duration::from_secs(3);
    struct Directory(PathBuf);
    impl Directory {
        fn new() -> Self {
            let path = PathBuf::from(std::env::var_os("HOME").expect("real home directory")).join(
                format!(
                    "Lumina-file-session-test-{}-{}",
                    std::process::id(),
                    NEXT.fetch_add(1, Ordering::Relaxed)
                ),
            );
            std::fs::create_dir_all(&path).unwrap();
            Self(path)
        }
    }
    impl Drop for Directory {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }
    struct Pair {
        _server: QuicServer,
        _host: QuicConnection,
        _viewer: QuicConnection,
        host: ControlStream,
        viewer: ControlStream,
    }
    impl Pair {
        async fn new() -> Self {
            let server = QuicServer::new(QuicConfig {
                bind_addr: "127.0.0.1:0".parse().unwrap(),
                ..QuicConfig::default()
            })
            .unwrap();
            let address = server.local_addr().unwrap();
            let client =
                QuicClient::new(QuicConfig::client_for(address), server.identity()).unwrap();
            let (host, viewer) = tokio::join!(server.accept(), client.connect(address));
            let (host, viewer) = (host.unwrap(), viewer.unwrap());
            let mut viewer_control = viewer.open_control_stream().await.unwrap();
            let (mut control, viewer_auth) = tokio::time::timeout(DEADLINE, async {
                tokio::join!(
                    async {
                        let mut control = host.accept_control_stream().await.unwrap();
                        crate::server_handshake(&mut control, b"file-session-fixture")
                            .await
                            .unwrap();
                        control
                    },
                    crate::client_handshake(&mut viewer_control, b"file-session-fixture")
                )
            })
            .await
            .expect("real control handshake timed out");
            viewer_auth.unwrap();
            let (host_intent, viewer_intent) = tokio::join!(
                crate::session_intent::server_with_media_policy(&mut control, false),
                crate::session_intent::client_versioned(&mut viewer_control, false)
            );
            host_intent.unwrap();
            viewer_intent.unwrap();
            assert!(host.file_transfer_status_enabled());
            assert!(viewer.file_transfer_status_enabled());
            Self {
                _server: server,
                _host: host,
                _viewer: viewer,
                host: control,
                viewer: viewer_control,
            }
        }
        fn files(&mut self) -> FileTransferSession {
            FileTransferSession::new(FileTransferSender::Quic(self.host.split_sender()), true)
        }
        async fn request(
            &mut self,
            files: &mut FileTransferSession,
            message: ControlMessage,
            permitted: bool,
        ) -> Response {
            self.viewer.send_message(&message).await.unwrap();
            let message = tokio::time::timeout(DEADLINE, self.host.recv_message())
                .await
                .unwrap()
                .unwrap();
            assert!(files.handle(&message, permitted).await.unwrap());
            tokio::time::timeout(DEADLINE, self.viewer.recv_message())
                .await
                .unwrap()
                .unwrap()
                .parse_file_transfer_response()
                .unwrap()
        }
    }
    type Completions = Arc<Mutex<Vec<(String, String, u64)>>>;
    fn audited(files: FileTransferSession) -> (FileTransferSession, Completions) {
        let completed = Arc::new(Mutex::new(Vec::new()));
        let records = completed.clone();
        let files = files.with_completion_callback(Arc::new(move |direction, name, size| {
            records.lock().push((direction.into(), name.into(), size));
        }));
        (files, completed)
    }
    fn start(dir: &Directory, id: &str) -> FileStartPayload {
        FileStartPayload {
            transfer_id: id.into(),
            file_name: "incoming.txt".into(),
            total_bytes: 4,
            direction: "upload".into(),
            remote_path: Some(dir.0.to_string_lossy().into_owned()),
        }
    }
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn authenticated_upload_rejects_protected_final_names_before_creation() {
        let mut pair = Pair::new().await;
        let mut files = pair.files();
        let dir = Directory::new();
        for (index, name) in [".profile", ".bashrc", "../.config", "Startup", "Library"]
            .iter()
            .enumerate()
        {
            let mut request = start(&dir, &format!("protected-{index}"));
            request.file_name = (*name).into();
            let response = pair
                .request(&mut files, ControlMessage::file_start(&request), true)
                .await;
            assert_eq!(response.state, State::Failed, "{name}");
            assert!(std::fs::read_dir(&dir.0).unwrap().next().is_none());
        }
        let valid = start(&dir, "ordinary-document");
        assert_eq!(
            pair.request(&mut files, ControlMessage::file_start(&valid), true)
                .await
                .state,
            State::Accepted
        );
    }
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn real_receiver_permission_failure_and_cancel_remove_actual_partials() {
        let mut pair = Pair::new().await;
        let (mut files, completed) = audited(pair.files());
        let dir = Directory::new();
        assert_eq!(
            pair.request(
                &mut files,
                ControlMessage::file_start(&start(&dir, "denied")),
                true
            )
            .await
            .state,
            State::Accepted
        );
        assert_eq!(
            pair.request(
                &mut files,
                ControlMessage::file_chunk("denied", 0, b"ab", false),
                true
            )
            .await
            .state,
            State::Progress
        );
        let rejected = pair
            .request(
                &mut files,
                ControlMessage::file_chunk("denied", 2, b"cd", true),
                false,
            )
            .await;
        assert_eq!(rejected.error, Some(Failure::PermissionDenied));
        assert!(!dir.0.join("incoming.txt").exists());
        assert_eq!(
            pair.request(
                &mut files,
                ControlMessage::file_start(&start(&dir, "cancel")),
                true
            )
            .await
            .state,
            State::Accepted
        );
        pair.request(
            &mut files,
            ControlMessage::file_chunk("cancel", 0, b"ab", false),
            true,
        )
        .await;
        assert_eq!(
            pair.request(
                &mut files,
                ControlMessage::file_transfer_cancel("cancel".into()),
                true
            )
            .await
            .state,
            State::Cancelled
        );
        assert!(!dir.0.join("incoming.txt").exists());
        let mut outside = start(&dir, "outside");
        outside.remote_path = Some("/".into());
        assert_eq!(
            pair.request(&mut files, ControlMessage::file_start(&outside), true)
                .await
                .error,
            Some(Failure::DestinationUnavailable)
        );
        assert!(
            completed.lock().is_empty(),
            "Failed and cancelled receivers are not completed transfers"
        );
    }
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn real_download_waits_for_committed_receiver_ack() {
        let mut pair = Pair::new().await;
        let (mut files, completed) = audited(pair.files());
        let source = Directory::new();
        let destination = Directory::new();
        let bytes = vec![0x5a; FILE_CHUNK_SIZE + 1];
        let source_path = source.0.join("download.bin");
        std::fs::write(&source_path, &bytes).unwrap();
        pair.viewer
            .send_message(&ControlMessage::file_download_request(
                source_path.to_string_lossy().into_owned(),
                "download",
            ))
            .await
            .unwrap();
        let message = pair.host.recv_message().await.unwrap();
        files.handle(&message, true).await.unwrap();
        let start = tokio::time::timeout(DEADLINE, pair.viewer.recv_message())
            .await
            .unwrap()
            .unwrap()
            .parse_file_start()
            .unwrap();
        let mut receiver = FileTransferReceiver::default();
        let accepted = receiver.start(&start, Some(&destination.0));
        send_actual_download_response(&mut pair, &mut files, &accepted).await;
        let terminal = loop {
            let message = tokio::time::timeout(DEADLINE, pair.viewer.recv_message())
                .await
                .unwrap()
                .unwrap();
            let (id, offset, eof, bytes) = message.parse_file_chunk().unwrap();
            let response = receiver.chunk(&id, offset, eof, &bytes);
            if response.is_terminal() {
                break response;
            }
            send_actual_download_response(&mut pair, &mut files, &response).await;
        };
        assert_eq!(terminal.state, State::Completed);
        assert_eq!(
            std::fs::read(destination.0.join("download.bin")).unwrap(),
            bytes
        );
        assert!(
            files.downloads.lock().contains_key("download"),
            "send EOF is still waiting for receiver commit ACK"
        );
        assert!(
            completed.lock().is_empty(),
            "Sending EOF cannot certify remote commit"
        );
        let mut wrong_total = terminal.clone();
        wrong_total.total_bytes += 1;
        wrong_total.bytes_received += 1;
        files
            .handle(&ControlMessage::file_transfer_response(&wrong_total), true)
            .await
            .unwrap();
        assert!(
            completed.lock().is_empty(),
            "A foreign-sized completion cannot audit this task"
        );
        pair.viewer
            .send_message(&ControlMessage::file_transfer_response(&terminal))
            .await
            .unwrap();
        let message = pair.host.recv_message().await.unwrap();
        files.handle(&message, true).await.unwrap();
        assert!(files.downloads.lock().is_empty());
        assert_eq!(
            *completed.lock(),
            vec![("download".into(), "download.bin".into(), bytes.len() as u64)]
        );
        files
            .handle(&ControlMessage::file_transfer_response(&terminal), true)
            .await
            .unwrap();
        assert_eq!(
            completed.lock().len(),
            1,
            "A repeated terminal ACK must not duplicate the audit"
        );
    }
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn upload_completion_is_audited_once_after_actual_commit() {
        let mut pair = Pair::new().await;
        let (mut files, completed) = audited(pair.files());
        let dir = Directory::new();
        let mut start = start(&dir, "audited-upload");
        start.file_name = "private/source/incoming.txt".into();
        assert_eq!(
            pair.request(&mut files, ControlMessage::file_start(&start), true)
                .await
                .state,
            State::Accepted
        );
        assert!(completed.lock().is_empty());
        pair.request(
            &mut files,
            ControlMessage::file_chunk("audited-upload", 0, b"ab", false),
            true,
        )
        .await;
        assert!(
            completed.lock().is_empty(),
            "Durable partial bytes are not completion"
        );
        let final_chunk = ControlMessage::file_chunk("audited-upload", 2, b"cd", true);
        assert_eq!(
            pair.request(&mut files, final_chunk.clone(), true)
                .await
                .state,
            State::Completed
        );
        assert_eq!(std::fs::read(dir.0.join("incoming.txt")).unwrap(), b"abcd");
        assert_eq!(
            *completed.lock(),
            vec![("upload".into(), "incoming.txt".into(), 4)]
        );
        assert_eq!(
            pair.request(&mut files, final_chunk, true).await.state,
            State::Completed
        );
        assert_eq!(
            pair.request(&mut files, ControlMessage::file_start(&start), true)
                .await
                .state,
            State::Completed
        );
        assert_eq!(
            completed.lock().len(),
            1,
            "Replayed receiver outcomes cannot repeat an audit"
        );
    }
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn download_task_is_published_before_worker_admission_and_retired_on_guard_failure() {
        let mut pair = Pair::new().await;
        let mut files = pair.files();
        let source = Directory::new();
        let source_path = source.0.join("source.bin");
        std::fs::write(&source_path, b"actual source").unwrap();
        let tasks = files.downloads.clone();
        let calls = Arc::new(AtomicUsize::new(0));
        let seen = Arc::new(AtomicBool::new(false));
        let (calls_in, seen_in) = (calls.clone(), seen.clone());
        files = files.with_admission_guard(Arc::new(move || {
            let call = calls_in.fetch_add(1, Ordering::AcqRel);
            if call == 0 {
                return true;
            }
            if call == 1 {
                seen_in.store(tasks.lock().contains_key("published"), Ordering::Release);
            }
            false
        }));
        pair.viewer
            .send_message(&ControlMessage::file_download_request(
                source_path.to_string_lossy().into_owned(),
                "published",
            ))
            .await
            .unwrap();
        let message = pair.host.recv_message().await.unwrap();
        files.handle(&message, true).await.unwrap();
        tokio::time::timeout(DEADLINE, async {
            while calls.load(Ordering::Acquire) < 2 || !files.downloads.lock().is_empty() {
                tokio::task::yield_now().await;
            }
        })
        .await
        .unwrap();
        assert!(
            seen.load(Ordering::Acquire),
            "actual worker must observe its published owning task before permission recheck"
        );
    }

    // Actual encrypted peer observations; the 200 ms absence window is not
    // a physical input-latency or bandwidth acceptance criterion.
    async fn observe_download_credit_wait(
        pair: &mut Pair,
        id: &str,
        marker: &str,
    ) -> (bool, Vec<ControlMessage>) {
        let mut chunks = Vec::new();
        let mut control_seen = false;
        let end = tokio::time::Instant::now() + DEADLINE;
        loop {
            let Ok(Ok(message)) = tokio::time::timeout_at(end, pair.viewer.recv_message()).await
            else {
                break;
            };
            if message.kind == MSG_FILE_CHUNK {
                if message.parse_file_chunk().unwrap().0 == id {
                    chunks.push(message);
                }
            } else if message.parse_chat().is_ok_and(|chat| chat.text == marker) {
                control_seen = true;
                break;
            }
        }
        if control_seen {
            let end = tokio::time::Instant::now() + Duration::from_millis(200);
            loop {
                let Ok(Ok(message)) =
                    tokio::time::timeout_at(end, pair.viewer.recv_message()).await
                else {
                    break;
                };
                if message.kind == MSG_FILE_CHUNK && message.parse_file_chunk().unwrap().0 == id {
                    chunks.push(message);
                }
            }
        }
        (control_seen, chunks)
    }
    async fn send_actual_download_response(
        pair: &mut Pair,
        files: &mut FileTransferSession,
        response: &Response,
    ) {
        pair.viewer
            .send_message(&ControlMessage::file_transfer_response(response))
            .await
            .unwrap();
        let message = tokio::time::timeout(DEADLINE, pair.host.recv_message())
            .await
            .unwrap()
            .unwrap();
        assert_eq!(message.parse_file_transfer_response().unwrap(), *response);
        assert!(files.handle(&message, true).await.unwrap());
    }
    async fn finish_credit_download(
        pair: &mut Pair,
        files: &mut FileTransferSession,
        receiver: &mut FileTransferReceiver,
        pending: Vec<ControlMessage>,
    ) -> Response {
        let mut pending = std::collections::VecDeque::from(pending);
        loop {
            let message = match pending.pop_front() {
                Some(message) => message,
                None => tokio::time::timeout(DEADLINE, pair.viewer.recv_message())
                    .await
                    .unwrap()
                    .unwrap(),
            };
            let (id, offset, eof, bytes) = message.parse_file_chunk().unwrap();
            let response = receiver.chunk(&id, offset, eof, &bytes);
            send_actual_download_response(pair, files, &response).await;
            if response.is_terminal() {
                return response;
            }
        }
    }
    async fn retired_download_worker(worker: tokio::task::AbortHandle) {
        tokio::time::timeout(DEADLINE, async {
            while !worker.is_finished() {
                tokio::task::yield_now().await;
            }
        })
        .await
        .expect("owned file worker must release its source before the causal assertion");
    }
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn real_download_waits_for_receiver_acceptance_before_file_data() {
        let mut pair = Pair::new().await;
        let (mut files, completed) = audited(pair.files());
        let source = Directory::new();
        let destination = Directory::new();
        let bytes: Vec<u8> = (0..FILE_CHUNK_SIZE * 8 + 13)
            .map(|n| (n % 251) as u8)
            .collect();
        let source_path = source.0.join("credit-accepted.bin");
        std::fs::write(&source_path, &bytes).unwrap();
        let id = "download-credit-accepted";
        pair.viewer
            .send_message(&ControlMessage::file_download_request(
                source_path.to_string_lossy().into_owned(),
                id,
            ))
            .await
            .unwrap();
        let message = tokio::time::timeout(DEADLINE, pair.host.recv_message())
            .await
            .unwrap()
            .unwrap();
        assert!(files.handle(&message, true).await.unwrap());
        let start = tokio::time::timeout(DEADLINE, pair.viewer.recv_message())
            .await
            .unwrap()
            .unwrap()
            .parse_file_start()
            .unwrap();
        assert_eq!(start.transfer_id, id);
        assert_eq!(start.total_bytes, bytes.len() as u64);
        let worker = files.downloads.lock().get(id).unwrap().abort.clone();
        let mut receiver = FileTransferReceiver::default();
        let accepted = receiver.start(&start, Some(&destination.0));
        assert_eq!(accepted.state, State::Accepted);
        // This regular control record uses the exact same authenticated writer.
        let marker = "host-download-acceptance-control";
        tokio::time::timeout(
            DEADLINE,
            pair.host.send_message(&ControlMessage::chat(marker, true)),
        )
        .await
        .unwrap()
        .unwrap();
        let (control_seen, premature) = observe_download_credit_wait(&mut pair, id, marker).await;
        let premature_bytes: usize = premature
            .iter()
            .map(|message| message.parse_file_chunk().unwrap().3.len())
            .sum();
        let premature_chunks = premature.len();
        // A real receiver acceptance releases the worker. Finish the receiver,
        // audit and source-worker retirement before asserting the original bug.
        send_actual_download_response(&mut pair, &mut files, &accepted).await;
        let terminal =
            finish_credit_download(&mut pair, &mut files, &mut receiver, premature).await;
        retired_download_worker(worker).await;
        let committed = std::fs::read(destination.0.join("credit-accepted.bin")).unwrap();
        let records = completed.lock().clone();
        let retired = files.downloads.lock().is_empty();
        drop(receiver);
        drop(files);
        drop(pair);
        drop(source);
        drop(destination);
        eprintln!("credit_download_acceptance control_seen={control_seen} premature_chunks={premature_chunks} premature_bytes={premature_bytes}");
        assert!(
            control_seen,
            "ordinary control must pass while receiver acceptance is withheld"
        );
        assert_eq!(
            premature_chunks, 0,
            "FILE_START is not receiver acceptance: file bytes must wait"
        );
        assert_eq!(terminal.state, State::Completed);
        assert_eq!(committed, bytes);
        assert!(retired);
        assert_eq!(
            records,
            vec![(
                "download".into(),
                "credit-accepted.bin".into(),
                bytes.len() as u64
            )]
        );
    }
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn real_download_bounds_unacknowledged_data_and_allows_control_then_cancel() {
        let mut pair = Pair::new().await;
        let (mut files, completed) = audited(pair.files());
        let source = Directory::new();
        let destination = Directory::new();
        let bytes = vec![0x63; FILE_CHUNK_SIZE * 8 + 13];
        let source_path = source.0.join("credit-progress.bin");
        std::fs::write(&source_path, &bytes).unwrap();
        let id = "download-credit-progress";
        pair.viewer
            .send_message(&ControlMessage::file_download_request(
                source_path.to_string_lossy().into_owned(),
                id,
            ))
            .await
            .unwrap();
        let message = tokio::time::timeout(DEADLINE, pair.host.recv_message())
            .await
            .unwrap()
            .unwrap();
        assert!(files.handle(&message, true).await.unwrap());
        let start = tokio::time::timeout(DEADLINE, pair.viewer.recv_message())
            .await
            .unwrap()
            .unwrap()
            .parse_file_start()
            .unwrap();
        let worker = files.downloads.lock().get(id).unwrap().abort.clone();
        let mut receiver = FileTransferReceiver::default();
        let accepted = receiver.start(&start, Some(&destination.0));
        assert_eq!(accepted.state, State::Accepted);
        send_actual_download_response(&mut pair, &mut files, &accepted).await;
        let first = tokio::time::timeout(DEADLINE, pair.viewer.recv_message())
            .await
            .unwrap()
            .unwrap()
            .parse_file_chunk()
            .unwrap();
        assert_eq!(
            (&first.0[..], first.1, first.2, first.3.len()),
            (id, 0, false, FILE_CHUNK_SIZE)
        );
        let first_progress = receiver.chunk(id, first.1, first.2, &first.3);
        let partial_after_first = std::fs::read_dir(&destination.0).unwrap().count();
        assert_eq!(first_progress.state, State::Progress);
        let marker = "host-download-progress-control";
        tokio::time::timeout(
            DEADLINE,
            pair.host.send_message(&ControlMessage::chat(marker, true)),
        )
        .await
        .unwrap()
        .unwrap();
        let (control_seen, mut premature) =
            observe_download_credit_wait(&mut pair, id, marker).await;
        let premature_bytes: usize = premature
            .iter()
            .map(|message| message.parse_file_chunk().unwrap().3.len())
            .sum();
        let premature_chunks = premature.len();
        send_actual_download_response(&mut pair, &mut files, &first_progress).await;
        let second = match premature.is_empty() {
            false => premature.remove(0),
            true => tokio::time::timeout(DEADLINE, pair.viewer.recv_message())
                .await
                .unwrap()
                .unwrap(),
        };
        let second = second.parse_file_chunk().unwrap();
        let second_progress = receiver.chunk(id, second.1, second.2, &second.3);
        let partial_before_cancel: Vec<_> = std::fs::read_dir(&destination.0)
            .unwrap()
            .map(|entry| entry.unwrap().metadata().unwrap())
            .collect();
        let partial_bytes_before_cancel: u64 =
            partial_before_cancel.iter().map(|entry| entry.len()).sum();
        let local_cancel = receiver.cancel(id);
        let partial_removed = std::fs::read_dir(&destination.0).unwrap().next().is_none();
        pair.viewer
            .send_message(&ControlMessage::file_transfer_cancel(id.into()))
            .await
            .unwrap();
        let message = tokio::time::timeout(DEADLINE, pair.host.recv_message())
            .await
            .unwrap()
            .unwrap();
        assert!(files.handle(&message, true).await.unwrap());
        let end = tokio::time::Instant::now() + DEADLINE;
        let terminal = loop {
            let message = tokio::time::timeout_at(end, pair.viewer.recv_message())
                .await
                .unwrap()
                .unwrap();
            if let Ok(response) = message.parse_file_transfer_response() {
                if response.transfer_id == id {
                    break response;
                }
            }
        };
        retired_download_worker(worker).await;
        let retired = files.downloads.lock().is_empty();
        let audited_completion = !completed.lock().is_empty();
        drop(receiver);
        drop(files);
        drop(pair);
        drop(source);
        drop(destination);
        eprintln!("credit_download_progress control_seen={control_seen} premature_chunks={premature_chunks} premature_bytes={premature_bytes}");
        assert!(
            control_seen,
            "ordinary control must pass during withheld progress credit"
        );
        assert_eq!(
            premature_chunks, 0,
            "only the acknowledged chunk may precede other control"
        );
        assert_eq!(
            (&second.0[..], second.1, second.2, second.3.len()),
            (id, FILE_CHUNK_SIZE as u64, false, FILE_CHUNK_SIZE)
        );
        assert_eq!(second_progress.state, State::Progress);
        assert_eq!(local_cancel.state, State::Cancelled);
        assert_eq!(terminal.state, State::Cancelled);
        assert_eq!(
            partial_after_first, 1,
            "a real partial must exist before withholding progress"
        );
        assert_eq!(partial_before_cancel.len(), 1);
        assert!(partial_before_cancel.iter().all(|entry| entry.is_file()));
        assert_eq!(partial_bytes_before_cancel, (FILE_CHUNK_SIZE * 2) as u64);
        assert!(
            partial_removed,
            "cancel must empty the exact newly owned destination"
        );
        assert!(retired);
        assert!(
            !audited_completion,
            "receiver cancellation cannot certify committed download"
        );
    }

    async fn reject_download_ack_batch(
        pair: &mut Pair,
        files: &mut FileTransferSession,
        completed: &Mutex<Vec<(String, String, u64)>>,
        id: &str,
        responses: &[Response],
        expected_bytes: u64,
        marker: &str,
    ) -> std::result::Result<(), String> {
        for response in responses {
            response.validate().unwrap();
            send_actual_download_response(pair, files, response).await;
        }
        tokio::time::timeout(
            DEADLINE,
            pair.host.send_message(&ControlMessage::chat(marker, true)),
        )
        .await
        .unwrap()
        .unwrap();
        let (control_seen, premature) = observe_download_credit_wait(pair, id, marker).await;
        // This is the actual host task's acknowledged count, alongside its wire
        // observations and completion audit; no synthetic transfer callback.
        let counts = files
            .downloads
            .lock()
            .get(id)
            .map(|task| task.credit.lock().counts());
        if !control_seen
            || !premature.is_empty()
            || counts.map(|count| count.0) != Some(expected_bytes)
            || !completed.lock().is_empty()
        {
            return Err(format!(
                "invalid ACK changed download: control={control_seen}, chunks={}, counts={counts:?}, completed={}",
                premature.len(),
                completed.lock().len()
            ));
        }
        Ok(())
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn real_download_rejects_invalid_and_replayed_receiver_credit_then_commits() {
        let mut pair = Pair::new().await;
        let (mut files, completed) = audited(pair.files());
        let source = Directory::new();
        let destination = Directory::new();
        let bytes: Vec<u8> = (0..FILE_CHUNK_SIZE * 8 + 13)
            .map(|n| (n % 239) as u8)
            .collect();
        let source_path = source.0.join("invalid-acks.bin");
        std::fs::write(&source_path, &bytes).unwrap();
        let id = "download-invalid-acks";
        pair.viewer
            .send_message(&ControlMessage::file_download_request(
                source_path.to_string_lossy().into_owned(),
                id,
            ))
            .await
            .unwrap();
        let request = tokio::time::timeout(DEADLINE, pair.host.recv_message())
            .await
            .unwrap()
            .unwrap();
        assert!(files.handle(&request, true).await.unwrap());
        let start = tokio::time::timeout(DEADLINE, pair.viewer.recv_message())
            .await
            .unwrap()
            .unwrap()
            .parse_file_start()
            .unwrap();
        let worker = files.downloads.lock().get(id).unwrap().abort.clone();
        let mut receiver = FileTransferReceiver::default();
        let accepted = receiver.start(&start, Some(&destination.0));
        assert_eq!(accepted.state, State::Accepted);
        let total = bytes.len() as u64;
        let response = |state, count, declared_total| Response {
            transfer_id: id.into(),
            bytes_received: count,
            total_bytes: declared_total,
            state,
            error: None,
        };
        let result: std::result::Result<_, String> = async {
            reject_download_ack_batch(
                &mut pair,
                &mut files,
                &completed,
                id,
                &[
                    response(State::Accepted, 0, total + 1),
                    response(State::Progress, 1, total),
                    response(State::Completed, total, total),
                ],
                0,
                "invalid-download-before-accepted",
            )
            .await?;
            send_actual_download_response(&mut pair, &mut files, &accepted).await;
            let first = tokio::time::timeout(DEADLINE, pair.viewer.recv_message())
                .await
                .unwrap()
                .unwrap()
                .parse_file_chunk()
                .unwrap();
            if first.0 != id || first.1 != 0 || first.2 || first.3.len() != FILE_CHUNK_SIZE {
                return Err("first real download chunk did not match acceptance".into());
            }
            let first_progress = receiver.chunk(id, first.1, first.2, &first.3);
            if first_progress.state != State::Progress {
                return Err("first receiver write failed".into());
            }
            reject_download_ack_batch(
                &mut pair,
                &mut files,
                &completed,
                id,
                &[
                    accepted.clone(),
                    response(State::Progress, FILE_CHUNK_SIZE as u64 + 1, total),
                    response(State::Completed, total, total),
                ],
                0,
                "invalid-download-oversent",
            )
            .await?;
            send_actual_download_response(&mut pair, &mut files, &first_progress).await;
            let second = tokio::time::timeout(DEADLINE, pair.viewer.recv_message())
                .await
                .unwrap()
                .unwrap()
                .parse_file_chunk()
                .unwrap();
            if second.0 != id
                || second.1 != FILE_CHUNK_SIZE as u64
                || second.2
                || second.3.len() != FILE_CHUNK_SIZE
            {
                return Err("second real download chunk did not match progress".into());
            }
            let second_progress = receiver.chunk(id, second.1, second.2, &second.3);
            if second_progress.state != State::Progress {
                return Err("second receiver write failed".into());
            }
            reject_download_ack_batch(
                &mut pair,
                &mut files,
                &completed,
                id,
                &[
                    first_progress.clone(),
                    response(State::Progress, 1, total),
                    response(State::Progress, (FILE_CHUNK_SIZE * 2) as u64, total + 1),
                ],
                FILE_CHUNK_SIZE as u64,
                "invalid-download-replay-backwards",
            )
            .await?;
            send_actual_download_response(&mut pair, &mut files, &second_progress).await;
            let terminal =
                finish_credit_download(&mut pair, &mut files, &mut receiver, Vec::new()).await;
            retired_download_worker(worker.clone()).await;
            let committed = std::fs::read(destination.0.join("invalid-acks.bin")).unwrap();
            Ok((terminal, committed))
        }
        .await;
        let _ = receiver.cancel(id);
        // Drop aborts the exact source worker even if a semantic observation
        // failed before valid ACK release; wait for its retirement before asserting.
        drop(files);
        retired_download_worker(worker).await;
        let records = completed.lock().clone();
        drop(receiver);
        drop(pair);
        drop(source);
        drop(destination);
        let (terminal, committed) =
            result.expect("authenticated invalid ACKs must not grant credit or completion");
        assert_eq!(terminal.state, State::Completed);
        assert_eq!(committed, bytes);
        assert_eq!(
            records,
            vec![("download".into(), "invalid-acks.bin".into(), total)]
        );
    }

    #[cfg(target_os = "linux")]
    fn exact_source_fd_count(path: &std::path::Path) -> usize {
        std::fs::read_dir("/proc/self/fd")
            .unwrap()
            .filter_map(|entry| std::fs::read_link(entry.ok()?.path()).ok())
            .filter(|target| target == path)
            .count()
    }

    #[cfg(target_os = "linux")]
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn real_download_credit_inactivity_times_out_and_releases_two_sources() {
        let mut pair = Pair::new().await;
        let (mut files, completed) = audited(pair.files());
        let source = Directory::new();
        let destination = Directory::new();
        let bytes = vec![0x37; FILE_CHUNK_SIZE * 2 + 1];
        let sources = [
            source.0.join("acceptance-timeout.bin"),
            source.0.join("progress-timeout.bin"),
        ];
        for path in &sources {
            std::fs::write(path, &bytes).unwrap();
        }
        let ids = ["download-acceptance-timeout", "download-progress-timeout"];
        let started = std::time::Instant::now();
        let mut receiver = FileTransferReceiver::default();
        let mut accepted = std::collections::HashMap::new();
        let mut workers = Vec::new();
        for (id, path) in ids.iter().zip(&sources) {
            pair.viewer
                .send_message(&ControlMessage::file_download_request(
                    path.to_string_lossy().into_owned(),
                    *id,
                ))
                .await
                .unwrap();
            let request = tokio::time::timeout(DEADLINE, pair.host.recv_message())
                .await
                .unwrap()
                .unwrap();
            files.handle(&request, true).await.unwrap();
            let start = tokio::time::timeout(DEADLINE, pair.viewer.recv_message())
                .await
                .unwrap()
                .unwrap()
                .parse_file_start()
                .unwrap();
            assert_eq!(start.transfer_id, *id);
            let response = receiver.start(&start, Some(&destination.0));
            assert_eq!(response.state, State::Accepted);
            accepted.insert(*id, response);
            workers.push(files.downloads.lock().get(*id).unwrap().abort.clone());
        }
        let open_before = sources.each_ref().map(|path| exact_source_fd_count(path));
        send_actual_download_response(&mut pair, &mut files, accepted.get(ids[1]).unwrap()).await;
        let first = tokio::time::timeout(DEADLINE, pair.viewer.recv_message())
            .await
            .unwrap()
            .unwrap()
            .parse_file_chunk()
            .unwrap();
        assert_eq!(
            (&first.0[..], first.1, first.2, first.3.len()),
            (ids[1], 0, false, FILE_CHUNK_SIZE)
        );
        let progress = receiver.chunk(ids[1], first.1, first.2, &first.3);
        assert_eq!(progress.state, State::Progress);
        let partial_bytes_before: u64 = std::fs::read_dir(&destination.0)
            .unwrap()
            .map(|entry| entry.unwrap().metadata().unwrap().len())
            .sum();
        let before_marker = "download-credit-timeout-control-before";
        pair.host
            .send_message(&ControlMessage::chat(before_marker, true))
            .await
            .unwrap();
        let (control_before, mut extra_chunks) =
            observe_download_credit_wait(&mut pair, ids[1], before_marker).await;
        let end = tokio::time::Instant::now() + Duration::from_secs(35);
        let mut failures = std::collections::HashMap::new();
        while failures.len() < 2 {
            let Ok(Ok(message)) = tokio::time::timeout_at(end, pair.viewer.recv_message()).await
            else {
                break;
            };
            if let Ok(response) = message.parse_file_transfer_response() {
                if ids.contains(&response.transfer_id.as_str()) {
                    let local = receiver.remote_terminal(response.clone());
                    failures.insert(response.transfer_id.clone(), (response, local));
                }
            } else if message.kind == MSG_FILE_CHUNK {
                extra_chunks.push(message);
            }
        }
        let elapsed = started.elapsed();
        // The actual worker failure comes after send_download dropped the file;
        // finish the retained source JoinHandles before checking terminal proof.
        drop(files);
        for worker in workers {
            retired_download_worker(worker).await;
        }
        let open_after = sources.each_ref().map(|path| exact_source_fd_count(path));
        let removed_at_terminal = std::fs::read_dir(&destination.0).unwrap().next().is_none();
        let records = completed.lock().clone();
        let after_marker = "download-credit-timeout-control-after";
        pair.host
            .send_message(&ControlMessage::chat(after_marker, true))
            .await
            .unwrap();
        let (control_after, after_chunks) =
            observe_download_credit_wait(&mut pair, ids[1], after_marker).await;
        extra_chunks.extend(after_chunks);
        for id in ids {
            let _ = receiver.cancel(id);
        }
        drop(receiver);
        drop(pair);
        drop(source);
        drop(destination);
        eprintln!(
            "download_credit_expiry elapsed_ms={} failures={} fd_before={open_before:?} fd_after={open_after:?} extra_chunks={} control_before={control_before} control_after={control_after}",
            elapsed.as_millis(),
            failures.len(),
            extra_chunks.len()
        );
        assert_eq!(open_before, [1, 1]);
        assert_eq!(partial_bytes_before, FILE_CHUNK_SIZE as u64);
        assert_eq!(
            failures.len(),
            2,
            "both production credit waits must expire without receiver ACK"
        );
        assert!(
            elapsed >= Duration::from_secs(29),
            "must exercise the real 30s deadline"
        );
        for (remote, local) in failures.into_values() {
            assert_eq!(remote.state, State::Failed);
            assert_eq!(remote.error, Some(Failure::TimedOut));
            assert_eq!(remote.bytes_received, 0);
            assert_eq!(local.state, State::Failed);
            assert_eq!(local.error, Some(Failure::TimedOut));
        }
        assert_eq!(open_after, [0, 0]);
        assert!(
            removed_at_terminal,
            "actual Failed/TimedOut must remove both receiver files"
        );
        assert!(
            records.is_empty(),
            "timeouts cannot certify a committed download"
        );
        assert!(extra_chunks.is_empty());
        assert!(control_before && control_after);
    }
}

#[cfg(test)]
#[path = "file_transfers/download_read_tests.rs"]
mod download_read_tests;
