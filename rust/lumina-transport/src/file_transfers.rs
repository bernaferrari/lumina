//! Authenticated connection-owned file control. Receiver completion is never inferred from sends.
mod actor;
pub use actor::FileTransferActor;
#[cfg(unix)]
mod folders;
use crate::quic::SharedControlSender;
use lumina_core::control::{
    ControlMessage, FILE_CHUNK_SIZE, FileStartPayload, FileTransferFailure as Failure,
    FileTransferResponse as Response, FileTransferState as State, MSG_FILE_ACK, MSG_FILE_CANCEL,
    MSG_FILE_CHUNK, MSG_FILE_DOWNLOAD_REQUEST, MSG_FILE_START,
};
use lumina_core::error::{LuminaError, Result};
use lumina_core::file_browser::{
    open_download_file, resolve_upload_directory, validate_upload_destination,
};
use lumina_core::file_transfer::{
    FileChunker, FileTransferReceiver, UploadLimits, host_upload_limits,
};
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
            Self::WebRtc(connection) if message.kind == lumina_core::control::MSG_DIR_LIST => {
                connection.send_directory(&message).await
            }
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
        match tokio::runtime::Handle::try_current() {
            Ok(runtime) => {
                // This preserves ownership; it does not certify cleanup to a caller
                // whose wait was cancelled or timed out.
                runtime.spawn(async move {
                    if join.await.is_err() {
                        tracing::warn!("Owned download source cleanup could not be confirmed");
                    }
                });
            }
            _ => {
                // The blocking closure still owns its real file until it returns.
                tracing::warn!("Owned download source join owner unavailable; cleanup unconfirmed");
            }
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
            incoming: FileTransferReceiver::with_limits(host_upload_limits()),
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
    /// Upload budgets for this connection; [`FileTransferSession::new`] uses the
    /// process-wide host limits (`lumina_core::file_transfer::host_upload_limits`).
    pub fn with_upload_limits(mut self, limits: UploadLimits) -> Self {
        self.incoming = FileTransferReceiver::with_limits(limits);
        self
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
        let cleanup = match self.folders.take() {
            Some(mut folders) => {
                let result = folders.retire_joined(self).await.map_err(|_| {
                    LuminaError::Io(std::io::Error::other("Owned folder cleanup unconfirmed"))
                });
                self.folders = Some(folders);
                result
            }
            _ => Ok(()),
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
    // Only the serial actor may drive this future: once polled it must run to completion.
    async fn handle(&mut self, message: &ControlMessage, permitted: bool) -> Result<bool> {
        if message.kind == lumina_core::control::MSG_LIST_DIR {
            if !(self.admission)() {
                return Err(LuminaError::Auth(
                    "file connection permission retired".into(),
                ));
            }
            if permitted {
                let request = message.parse_list_dir()?;
                let mut listing = lumina_core::file_browser::list_directory(&request.path);
                listing.request_id = request.request_id;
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
                    if response.state == State::Completed
                        && let Some((group, entry)) = folder_entry
                    {
                        self.folders
                            .as_mut()
                            .expect("folder session")
                            .download_completed(&group, entry);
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
mod tests;

#[cfg(test)]
#[path = "file_transfers/download_read_tests.rs"]
mod download_read_tests;
