include!("folder_tests.rs");
use super::*;
use crate::quic::{ControlStream, QuicClient, QuicConfig, QuicConnection, QuicServer};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
static NEXT: AtomicU64 = AtomicU64::new(0);
const DEADLINE: Duration = Duration::from_secs(3);
struct Directory(PathBuf);
impl Directory {
    fn new() -> Self {
        let path =
            PathBuf::from(std::env::var_os("HOME").expect("real home directory")).join(format!(
                "Lumina-file-session-test-{}-{}",
                std::process::id(),
                NEXT.fetch_add(1, Ordering::Relaxed)
            ));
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
        let client = QuicClient::new(QuicConfig::client_for(address), server.identity()).unwrap();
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
async fn upload_over_the_host_limits_reaches_the_viewer_as_write_failed() {
    let mut pair = Pair::new().await;
    let limits = UploadLimits::unlimited()
        .with_max_file_bytes(4)
        .with_max_session_bytes(6);
    let mut files = pair.files().with_upload_limits(limits);
    let dir = Directory::new();
    let mut large = start(&dir, "too-large");
    large.total_bytes = 5;
    let refused = pair
        .request(&mut files, ControlMessage::file_start(&large), true)
        .await;
    assert_eq!(
        (refused.state, refused.error),
        (State::Failed, Some(Failure::WriteFailed))
    );
    assert!(std::fs::read_dir(&dir.0).unwrap().next().is_none());
    let accepted = start(&dir, "fits");
    assert_eq!(
        pair.request(&mut files, ControlMessage::file_start(&accepted), true)
            .await
            .state,
        State::Accepted
    );
    assert_eq!(
        pair.request(
            &mut files,
            ControlMessage::file_chunk("fits", 0, b"data", true),
            true
        )
        .await
        .state,
        State::Completed
    );
    // Four of the six session bytes are used; a second 4-byte file no longer fits.
    let mut second = start(&dir, "second");
    second.file_name = "second.txt".into();
    assert_eq!(
        pair.request(&mut files, ControlMessage::file_start(&second), true)
            .await
            .error,
        Some(Failure::WriteFailed)
    );
    assert!(!dir.0.join("second.txt").exists());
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
        let Ok(Ok(message)) = tokio::time::timeout_at(end, pair.viewer.recv_message()).await else {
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
            let Ok(Ok(message)) = tokio::time::timeout_at(end, pair.viewer.recv_message()).await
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
    let terminal = finish_credit_download(&mut pair, &mut files, &mut receiver, premature).await;
    retired_download_worker(worker).await;
    let committed = std::fs::read(destination.0.join("credit-accepted.bin")).unwrap();
    let records = completed.lock().clone();
    let retired = files.downloads.lock().is_empty();
    drop(receiver);
    drop(files);
    drop(pair);
    drop(source);
    drop(destination);
    eprintln!(
        "credit_download_acceptance control_seen={control_seen} premature_chunks={premature_chunks} premature_bytes={premature_bytes}"
    );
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
    let (control_seen, mut premature) = observe_download_credit_wait(&mut pair, id, marker).await;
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
        if let Ok(response) = message.parse_file_transfer_response()
            && response.transfer_id == id
        {
            break response;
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
    eprintln!(
        "credit_download_progress control_seen={control_seen} premature_chunks={premature_chunks} premature_bytes={premature_bytes}"
    );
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
        let Ok(Ok(message)) = tokio::time::timeout_at(end, pair.viewer.recv_message()).await else {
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
