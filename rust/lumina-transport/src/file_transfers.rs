//! Authenticated connection-owned file control. Receiver completion is never inferred from sends.
use crate::quic::SharedControlSender;
use lumina_core::control::{
    ControlMessage, FileStartPayload, FileTransferFailure as Failure,
    FileTransferResponse as Response, FileTransferState as State, FILE_CHUNK_SIZE, MSG_FILE_ACK,
    MSG_FILE_CANCEL, MSG_FILE_CHUNK, MSG_FILE_DOWNLOAD_REQUEST, MSG_FILE_START,
};
use lumina_core::error::{LuminaError, Result};
use lumina_core::file_browser::{open_download_file, resolve_upload_directory};
use lumina_core::file_transfer::{FileChunker, FileTransferReceiver};
use parking_lot::Mutex;
use std::collections::HashMap;
use std::sync::{
    atomic::{AtomicU64, Ordering},
    Arc,
};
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
            Self::WebRtc(connection) => connection.send_control(&message.encode()).await,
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

struct Download {
    file_name: String,
    abort: tokio::task::AbortHandle,
    total: Arc<AtomicU64>,
    received: u64,
}

pub struct FileTransferSession {
    sender: FileTransferSender,
    supported: bool,
    incoming: FileTransferReceiver,
    downloads: Arc<Mutex<HashMap<String, Download>>>,
    admission: Arc<dyn Fn() -> bool + Send + Sync>,
    completion: Option<FileTransferCompletionCallback>,
    upload_names: HashMap<String, String>,
}
impl Drop for FileTransferSession {
    fn drop(&mut self) {
        for (_, task) in self.downloads.lock().drain() {
            task.abort.abort();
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
            admission: Arc::new(|| true),
            completion: None,
            upload_names: HashMap::new(),
        }
    }
    pub fn with_admission_guard(mut self, admission: Arc<dyn Fn() -> bool + Send + Sync>) -> Self {
        self.admission = admission;
        self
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
                } else if let Some(path) = start.remote_path.as_deref() {
                    match resolve_upload_directory(Some(path)) {
                        Ok(destination) => self.incoming.start(&start, Some(&destination)),
                        Err(_) => self.incoming.reject(
                            &start.transfer_id,
                            start.total_bytes,
                            Failure::DestinationUnavailable,
                        ),
                    }
                } else {
                    self.incoming.start(&start, None)
                };
                if response.state == State::Accepted {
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
                self.incoming_outcome(&response);
                self.sender
                    .send(ControlMessage::file_transfer_response(&response))
                    .await?;
            }
            MSG_FILE_CANCEL => {
                let cancel = message.parse_file_transfer_cancel()?;
                let task = self.downloads.lock().remove(&cancel.transfer_id);
                let response = if let Some(task) = task {
                    task.abort.abort();
                    Response {
                        transfer_id: cancel.transfer_id,
                        bytes_received: task.received,
                        total_bytes: task.total.load(Ordering::Acquire),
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
                let terminal = {
                    let mut tasks = self.downloads.lock();
                    if let Some(task) = tasks.get_mut(&response.transfer_id) {
                        if response.total_bytes == task.total.load(Ordering::Acquire) {
                            task.received = response.bytes_received;
                            if response.is_terminal() {
                                tasks.remove(&response.transfer_id)
                            } else {
                                None
                            }
                        } else {
                            None
                        }
                    } else {
                        None
                    }
                };
                if let Some(task) = terminal {
                    task.abort.abort();
                    if response.state == State::Completed {
                        self.completed("download", &task.file_name, response.bytes_received);
                    }
                }
            }
            MSG_FILE_DOWNLOAD_REQUEST => {
                let request = message.parse_file_download_request()?;
                let previous = self.downloads.lock().remove(&request.transfer_id);
                let duplicate = previous.is_some();
                if let Some(previous) = previous {
                    previous.abort.abort();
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
                let file_name = opened.1.clone();
                let total = Arc::new(AtomicU64::new(opened.2));
                let sender = self.sender.clone();
                let id = request.transfer_id.clone();
                let tasks = self.downloads.clone();
                let admission = self.admission.clone();
                let (published, admission_ready) = tokio::sync::oneshot::channel();
                let worker = tokio::spawn(async move {
                    if admission_ready.await.is_err() {
                        return;
                    }
                    let result = send_download(&sender, &id, opened, admission.as_ref()).await;
                    if result.is_err() {
                        if !admission() {
                            tasks.lock().remove(&id);
                            return;
                        }
                        let (received, total) = tasks
                            .lock()
                            .get(&id)
                            .map(|task| (task.received, task.total.load(Ordering::Acquire)))
                            .unwrap_or((0, 0));
                        let _ = sender
                            .send(ControlMessage::file_transfer_response(&failed(
                                &id,
                                received,
                                total,
                                Failure::ReadFailed,
                            )))
                            .await;
                        tasks.lock().remove(&id);
                        return;
                    }
                    // All bytes sent is only WaitingForReceiver. An ACK must finish the task.
                    tokio::time::sleep(Duration::from_secs(30)).await;
                    let counts = tasks
                        .lock()
                        .remove(&id)
                        .map(|task| (task.received, task.total.load(Ordering::Acquire)));
                    if let Some((received, total)) = counts {
                        let _ = sender
                            .send(ControlMessage::file_transfer_response(&failed(
                                &id,
                                received,
                                total,
                                Failure::TimedOut,
                            )))
                            .await;
                    }
                });
                self.downloads.lock().insert(
                    request.transfer_id,
                    Download {
                        file_name,
                        abort: worker.abort_handle(),
                        total,
                        received: 0,
                    },
                );
                let _ = published.send(());
            }
            _ => unreachable!(),
        }
        Ok(true)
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
async fn send_download(
    sender: &FileTransferSender,
    id: &str,
    (mut file, name, total): (std::fs::File, String, u64),
    admission: &(dyn Fn() -> bool + Send + Sync),
) -> Result<()> {
    if !admission() {
        return Err(LuminaError::Auth("file permission retired".into()));
    }
    sender
        .send(ControlMessage::file_start(&FileStartPayload {
            transfer_id: id.into(),
            file_name: name,
            total_bytes: total,
            direction: "DOWNLOAD".into(),
            remote_path: None,
        }))
        .await?;
    let mut chunks = FileChunker::new(sender.chunk_size());
    while let Some((offset, eof, bytes)) = chunks.next_chunk(&mut file).map_err(LuminaError::Io)? {
        if !admission() {
            return Err(LuminaError::Auth("file permission retired".into()));
        }
        sender
            .send(ControlMessage::file_chunk(id, offset, bytes, eof))
            .await?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::quic::{ControlStream, QuicClient, QuicConfig, QuicConnection, QuicServer};
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
    static NEXT: AtomicU64 = AtomicU64::new(0);
    const DEADLINE: Duration = Duration::from_secs(3);
    struct Directory(PathBuf);
    impl Directory {
        fn new() -> Self {
            let path = PathBuf::from(std::env::var_os("HOME").expect("real home directory")).join(
                format!(
                    ".lumina-file-session-test-{}-{}",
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
        receiver.start(&start, Some(&destination.0));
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
            if calls_in.fetch_add(1, Ordering::AcqRel) == 0 {
                return true;
            }
            seen_in.store(tasks.lock().contains_key("published"), Ordering::Release);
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
}
