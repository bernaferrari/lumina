//! Public owned upload and control-pump callers over a real pinned loopback QUIC socket.
//! This fixture does not establish physical remote filesystem or resumable-transfer support.

use crate::engine::{lock_engine_tests, ENGINE};
use crate::session_api::NativeViewerSession;
use crate::transport_registry::NativeTransportKind;
use crate::types::{
    AudioCallback, ChatCallback, ClipboardCallback, CollabCallback, FileTransferCallback,
};
use lumina_core::control::{ControlMessage, MSG_FILE_CHUNK, MSG_FILE_START};
use lumina_core::file_transfer::{
    finish_transfer, register_incoming_transfer_to, write_incoming_chunk,
};
use lumina_core::viewer_lifecycle::ConnectionPhase;
use lumina_transport::quic::{QuicClient, QuicConfig, QuicServer};
use std::path::PathBuf;
use std::sync::{mpsc, Arc};
use std::time::Duration;

const DEADLINE: Duration = Duration::from_secs(2);

type TerminalWatch = Arc<parking_lot::Mutex<Option<(String, PathBuf, mpsc::Sender<bool>)>>>;
// Optional test-only exact-ID observer; existing fixture callbacks remain unchanged.
type SnapshotWatch =
    Arc<parking_lot::Mutex<Option<(String, mpsc::Sender<crate::types::LuminaFileTransfer>)>>>;
struct Progress {
    sender: mpsc::Sender<(String, u64, u64)>,
    terminal_watch: TerminalWatch,
    snapshot_watch: SnapshotWatch,
}

impl FileTransferCallback for Progress {
    fn on_transfers_changed(&self, transfers: Vec<crate::types::LuminaFileTransfer>) {
        for transfer in transfers {
            let watched = self.snapshot_watch.lock().clone();
            if let Some((_, sender)) = watched.filter(|(id, _)| id == &transfer.transfer_id) {
                let _ = sender.send(transfer.clone());
            }
            if transfer.state == crate::types::LuminaFileTransferState::Failed
                && transfer.error == Some(crate::types::LuminaFileTransferFailure::TimedOut)
            {
                let witness = {
                    let mut watch = self.terminal_watch.lock();
                    if watch
                        .as_ref()
                        .is_some_and(|(id, _, _)| id == &transfer.transfer_id)
                    {
                        watch.take()
                    } else {
                        None
                    }
                };
                if let Some((_, path, sender)) = witness {
                    let _ = sender.send(path.exists());
                }
            }
            if matches!(
                transfer.state,
                crate::types::LuminaFileTransferState::Transferring
                    | crate::types::LuminaFileTransferState::Completed
            ) {
                let _ = self.sender.send((
                    transfer.transfer_id,
                    transfer.bytes_transferred,
                    transfer.total_bytes,
                ));
            }
        }
    }
}

struct Noop;

impl ClipboardCallback for Noop {
    fn on_clipboard(&self, _text: String) {}
    fn on_clipboard_image(&self, _mime_type: String, _data: Vec<u8>) {}
}

impl CollabCallback for Noop {
    fn on_cursor(&self, _participant_id: String, _name: String, _x: f32, _y: f32, _active: bool) {}
    fn on_participant(&self, _participant_id: String, _name: String, _joined: bool) {}
}

impl AudioCallback for Noop {
    fn on_audio_frame(
        &self,
        _timestamp_us: u64,
        _sample_rate: u32,
        _channels: u8,
        _samples: Vec<u8>,
    ) {
    }
}

impl ChatCallback for Noop {
    fn on_chat(&self, _text: String, _from_host: bool, _timestamp_us: u64) {}
}

struct ChatReceipt(mpsc::Sender<String>);
impl ChatCallback for ChatReceipt {
    fn on_chat(&self, text: String, _from_host: bool, _timestamp_us: u64) {
        let _ = self.0.send(text);
    }
}

#[derive(Default)]
struct UploadNotificationJoins {
    pump: Arc<parking_lot::Mutex<Option<std::thread::JoinHandle<()>>>>,
    endpoint_drain: Arc<parking_lot::Mutex<Option<std::thread::JoinHandle<()>>>>,
    uploads: Arc<parking_lot::Mutex<Vec<std::thread::JoinHandle<()>>>>,
}

struct UploadPeer {
    owner: Arc<NativeViewerSession>,
    _runtime: Arc<tokio::runtime::Runtime>,
    received: mpsc::Receiver<ControlMessage>,
    replies: tokio::sync::mpsc::UnboundedSender<ControlMessage>,
    progress: mpsc::Receiver<(String, u64, u64)>,
    received_chats: mpsc::Receiver<String>,
    terminal_watch: TerminalWatch,
    snapshot_watch: SnapshotWatch,
    peer: tokio::task::JoinHandle<()>,
    close_control: tokio::sync::mpsc::UnboundedSender<()>,
    closed_control: mpsc::Receiver<bool>,
    scratch: PathBuf,
    notification_joins: Option<UploadNotificationJoins>,
}

impl UploadPeer {
    fn new() -> Self {
        Self::new_with_notification_joins(false)
    }

    fn new_with_notification_joins(capture: bool) -> Self {
        let notification_joins = capture.then(UploadNotificationJoins::default);
        let owner =
            NativeViewerSession::open("file-upload-fixture".into(), None, "{}".into()).unwrap();
        let scratch = std::env::temp_dir().join(format!(
            "lumina-owned-file-upload-{}-{}",
            std::process::id(),
            owner.generation(),
        ));
        std::fs::create_dir_all(&scratch).unwrap();
        let runtime = Arc::new(
            tokio::runtime::Builder::new_multi_thread()
                .worker_threads(2)
                .enable_all()
                .build()
                .unwrap(),
        );
        let (received_tx, received) = mpsc::channel();
        let (close_control, mut close_control_rx) = tokio::sync::mpsc::unbounded_channel::<()>();
        let (closed_control_tx, closed_control) = mpsc::channel();
        let (replies, mut reply_rx) = tokio::sync::mpsc::unbounded_channel::<ControlMessage>();
        let (connection, control, peer) = runtime.block_on(async {
            let server = QuicServer::new(QuicConfig {
                bind_addr: "127.0.0.1:0".parse().unwrap(),
                ..QuicConfig::default()
            })
            .unwrap();
            let address = server.local_addr().unwrap();
            let client =
                QuicClient::new(QuicConfig::client_for(address), server.identity()).unwrap();
            let peer = tokio::spawn(async move {
                let Ok(connection) = server.accept().await else {
                    return;
                };
                let Ok(mut control) = connection.accept_control_stream().await else {
                    return;
                };
                lumina_transport::server_handshake(
                    &mut control,
                    b"owned-upload-fixture-credential",
                )
                .await
                .unwrap();
                lumina_transport::session_intent::server_with_media_policy(&mut control, false)
                    .await
                    .unwrap();
                assert!(
                    connection.file_transfer_status_enabled(),
                    "fixture negotiated typed file status"
                );
                let (send, mut receive) = control.into_split();
                let mut send = Some(send);
                loop {
                    tokio::select! {
                        message = receive.recv_message() => {
                            match message {
                                Ok(message) => {
                                    if received_tx.send(message).is_err() { break }
                                }
                                Err(_) => break,
                            }
                        }
                        reply = reply_rx.recv() => {
                            let Some(reply) = reply else { break };
                            if let Some(send) = send.as_mut() {
                                if send.send_message(&reply).await.is_err() { break }
                            }
                        }
                        request = close_control_rx.recv() => {
                            if request.is_none() { break; }
                            drop(send.take());
                            let _ = closed_control_tx.send(!connection.is_closed());
                        }
                    }
                }
            });
            let connection = client.connect(address).await.unwrap();
            let mut control = connection.open_control_stream().await.unwrap();
            lumina_transport::client_handshake(&mut control, b"owned-upload-fixture-credential")
                .await
                .unwrap();
            lumina_transport::session_intent::client_versioned(&mut control, false)
                .await
                .unwrap();
            assert!(
                connection.file_transfer_status_enabled(),
                "fixture negotiated typed file status"
            );
            (connection, control, peer)
        });
        let (send, receive) = control.into_split();
        {
            let mut registry = ENGINE.lock();
            let lease = registry.session_by_generation(owner.generation()).unwrap();
            let transport = registry
                .install_transport(&lease, NativeTransportKind::Quic)
                .unwrap();
            registry
                .with_session_mut(&lease, |state| {
                    state.connection = ConnectionPhase::Connected;
                    state.runtime = Some(runtime.clone());
                    state.quic_connection = Some(connection);
                    state.control_stream = Some(Arc::new(tokio::sync::Mutex::new(send)));
                    state.control_receiver = Some(receive);
                    state.control_transport = Some(transport);
                    if let Some(joins) = notification_joins.as_ref() {
                        state.test_control_pump_join = Some(joins.pump.clone());
                        state.test_endpoint_drain_join = Some(joins.endpoint_drain.clone());
                        state.test_upload_worker_joins = Some(joins.uploads.clone());
                    }
                })
                .unwrap();
        }
        let (progress_tx, progress) = mpsc::channel();
        let (chat_tx, received_chats) = mpsc::channel();
        let terminal_watch: TerminalWatch = Arc::new(parking_lot::Mutex::new(None));
        let snapshot_watch: SnapshotWatch = Arc::new(parking_lot::Mutex::new(None));
        owner
            .start_control_pump(
                Box::new(Noop),
                Box::new(Progress {
                    sender: progress_tx,
                    terminal_watch: terminal_watch.clone(),
                    snapshot_watch: snapshot_watch.clone(),
                }),
                Box::new(Noop),
                Box::new(Noop),
                Box::new(ChatReceipt(chat_tx)),
            )
            .unwrap();
        Self {
            owner,
            _runtime: runtime,
            received,
            replies,
            progress,
            received_chats,
            terminal_watch,
            snapshot_watch,
            peer,
            close_control,
            closed_control,
            scratch,
            notification_joins,
        }
    }

    fn source(&self, name: &str, bytes: &[u8]) -> PathBuf {
        let path = self.scratch.join(name);
        std::fs::write(&path, bytes).unwrap();
        path
    }

    fn upload(&self, path: PathBuf) -> String {
        self.owner
            .start_file_transfer(path.to_string_lossy().into_owned(), "UPLOAD".into(), None)
            .unwrap()
    }

    fn next_message(&self) -> ControlMessage {
        self.received
            .recv_timeout(DEADLINE)
            .expect("owned upload must deliver its next framed control message")
    }
}

impl Drop for UploadPeer {
    fn drop(&mut self) {
        let _ = self.owner.disconnect();
        self.peer.abort();
        // The endpoint runtime remains retained through owner retirement.
        let _ = std::fs::remove_dir_all(&self.scratch);
    }
}

#[test]
fn owned_empty_upload_delivers_eof_and_finishes_an_empty_receiver_file() {
    let _serial = lock_engine_tests();
    let peer = UploadPeer::new();
    let id = peer.upload(peer.source("empty.txt", &[]));
    let start = peer.next_message();
    assert_eq!(start.kind, MSG_FILE_START);
    let start = start.parse_file_start().unwrap();
    assert_eq!(start.transfer_id, id);
    assert_eq!(start.total_bytes, 0);
    let destination = peer.scratch.join("received");
    let mut receiver = lumina_core::file_transfer::FileTransferReceiver::default();
    let accepted = receiver.start(&start, Some(&destination));
    assert_eq!(
        accepted.state,
        lumina_core::control::FileTransferState::Accepted
    );
    peer.replies
        .send(ControlMessage::file_transfer_response(&accepted))
        .unwrap();
    // Actual receiver acceptance acknowledges zero bytes; drain that legitimate
    // callback so the original final-byte callback observation remains exact.
    assert_eq!(
        peer.progress.recv_timeout(DEADLINE).unwrap(),
        (id.clone(), 0, 0)
    );
    let path = destination.join("empty.txt");

    let chunk = peer.next_message();
    assert_eq!(chunk.kind, MSG_FILE_CHUNK);
    let (chunk_id, offset, eof, data) = chunk.parse_file_chunk().unwrap();
    assert_eq!(chunk_id, id);
    assert_eq!(offset, 0);
    assert!(eof, "Even an empty upload needs a terminal EOF record");
    assert!(data.is_empty());
    let completed = receiver.chunk(&id, offset, eof, &data);
    assert_eq!(completed.bytes_received, 0);
    assert_eq!(
        completed.state,
        lumina_core::control::FileTransferState::Completed
    );
    assert_eq!(std::fs::read(path).unwrap(), Vec::<u8>::new());
    peer.replies
        .send(ControlMessage::file_transfer_response(&completed))
        .unwrap();
    assert_eq!(peer.progress.recv_timeout(DEADLINE).unwrap(), (id, 0, 0));
}

#[test]
fn owned_upload_progress_waits_for_receiver_ack_and_stays_on_its_owner() {
    let _serial = lock_engine_tests();
    let peer = UploadPeer::new();
    let other =
        NativeViewerSession::open("unrelated-file-owner".into(), None, "{}".into()).unwrap();
    other.activate().unwrap();
    let bytes = b"receiver-acknowledged contents";
    let id = peer.upload(peer.source("notes.txt", bytes));
    let start = peer.next_message();
    assert_eq!(start.kind, MSG_FILE_START);
    let start = start.parse_file_start().unwrap();
    assert_eq!(start.transfer_id, id);
    let mut receiver = lumina_core::file_transfer::FileTransferReceiver::default();
    let destination = peer.scratch.join("notes-destination");
    let accepted = receiver.start(&start, Some(&destination));
    assert_eq!(
        accepted.state,
        lumina_core::control::FileTransferState::Accepted
    );
    peer.replies
        .send(ControlMessage::file_transfer_response(&accepted))
        .unwrap();
    assert_eq!(
        peer.progress.recv_timeout(DEADLINE).unwrap(),
        (id.clone(), 0, bytes.len() as u64)
    );
    let chunk = peer.next_message();
    let (chunk_id, offset, eof, contents) = chunk.parse_file_chunk().unwrap();
    assert_eq!(chunk.kind, MSG_FILE_CHUNK);
    assert_eq!(
        (chunk_id, offset, eof, contents),
        (id.clone(), 0, true, bytes.to_vec())
    );
    assert!(
        peer.progress
            .recv_timeout(Duration::from_millis(100))
            .is_err(),
        "Local writer admission must not be presented as receiver-acknowledged progress",
    );
    // Persist the actual chunk without EOF to observe byte progress independently
    // from commit; this preserves the original pre-ACK/local-progress assertion.
    let progress = receiver.chunk(&id, 0, false, bytes);
    assert_eq!(
        progress.state,
        lumina_core::control::FileTransferState::Progress
    );
    peer.replies
        .send(ControlMessage::file_transfer_response(&progress))
        .unwrap();
    assert_eq!(
        peer.progress.recv_timeout(DEADLINE).unwrap(),
        (id, bytes.len() as u64, bytes.len() as u64)
    );
    assert!(
        !other.is_connected(),
        "Activating a different owner must not route this upload into it"
    );
    other.disconnect().unwrap();
}

#[test]
fn shrunk_source_sends_eof_and_receiver_rejects_incomplete_file() {
    let _serial = lock_engine_tests();
    let peer = UploadPeer::new();
    let source = peer.source("shrunk.txt", b"original bytes");
    let id = format!(
        "xfer_shrink_{}_{}",
        std::process::id(),
        peer.owner.generation()
    );
    struct ReceiverCleanup(String);
    impl Drop for ReceiverCleanup {
        fn drop(&mut self) {
            let _ = finish_transfer(&self.0);
        }
    }
    let _receiver_cleanup = ReceiverCleanup(id.clone());
    let start = lumina_core::control::FileStartPayload {
        transfer_id: id.clone(),
        file_name: "shrunk.txt".into(),
        total_bytes: std::fs::metadata(&source).unwrap().len(),
        direction: "UPLOAD".into(),
        remote_path: None,
    };
    let destination = peer.scratch.join("shrunk-received");
    let mut target = None;
    let mut eof_count = 0;
    super::send_upload_file(source.to_str().unwrap(), &start, 4, |message| {
        if message.kind == MSG_FILE_START {
            target = Some(
                register_incoming_transfer_to(
                    &message.parse_file_start().unwrap(),
                    Some(&destination),
                )
                .unwrap(),
            );
            // The sender opened the genuine file before announcing its size.
            // Truncate that same file deterministically before its first read.
            std::fs::OpenOptions::new()
                .write(true)
                .open(&source)
                .unwrap()
                .set_len(0)
                .unwrap();
        } else if message.kind == MSG_FILE_CHUNK {
            let (transfer, offset, eof, bytes) = message.parse_file_chunk().unwrap();
            assert_eq!(transfer, id);
            write_incoming_chunk(&transfer, offset, &bytes).unwrap();
            eof_count += usize::from(eof);
        } else {
            panic!("unexpected upload message kind {}", message.kind);
        }
        Ok(())
    })
    .unwrap();
    assert_eq!(
        eof_count, 1,
        "An early source EOF must reach the receiver, even after the advertised size shrinks"
    );
    assert_eq!(
        finish_transfer(&id),
        None,
        "A truncated source is not a complete receiver file"
    );
    assert!(
        !target.unwrap().exists(),
        "Incomplete receiver file must be removed"
    );
}

#[test]
fn queued_upload_never_continues_on_same_owner_replacement_transport() {
    let _serial = lock_engine_tests();
    let peer = UploadPeer::new();
    let replacement = UploadPeer::new();
    let (old_control, _old_connection, old_transport) = {
        let registry = ENGINE.lock();
        let lease = registry
            .session_by_generation(peer.owner.generation())
            .unwrap();
        registry
            .with_session(&lease, |state| {
                (
                    state.control_stream.clone().unwrap(),
                    state.quic_connection.clone().unwrap(),
                    state.control_transport.clone().unwrap(),
                )
            })
            .unwrap()
    };
    let held = peer._runtime.block_on(old_control.clone().lock_owned());
    let baseline_references = Arc::strong_count(&old_control);
    let id = peer.upload(peer.source("queued.txt", b"keep this upload on the original transport"));
    let deadline = std::time::Instant::now() + DEADLINE;
    while Arc::strong_count(&old_control) <= baseline_references
        && std::time::Instant::now() < deadline
    {
        std::thread::yield_now();
    }
    assert!(
        Arc::strong_count(&old_control) > baseline_references,
        "fixture setup: upload must capture the held old writer before replacement",
    );
    let (new_runtime, new_control, new_connection) = {
        let registry = ENGINE.lock();
        let lease = registry
            .session_by_generation(replacement.owner.generation())
            .unwrap();
        registry
            .with_session(&lease, |state| {
                (
                    state.runtime.clone().unwrap(),
                    state.control_stream.clone().unwrap(),
                    state.quic_connection.clone().unwrap(),
                )
            })
            .unwrap()
    };
    {
        let mut registry = ENGINE.lock();
        let lease = registry
            .session_by_generation(peer.owner.generation())
            .unwrap();
        let transport = registry
            .install_transport(&lease, NativeTransportKind::Quic)
            .unwrap();
        registry
            .with_session_mut(&lease, |state| {
                state.runtime = Some(new_runtime);
                state.control_stream = Some(new_control);
                state.control_transport = Some(transport);
                state.quic_connection = Some(new_connection);
            })
            .unwrap();
    }
    assert!(
        !old_transport.is_active(),
        "the captured old transport really retired"
    );
    drop(held);
    let deadline = std::time::Instant::now() + DEADLINE;
    // Publication replaced one ENGINE Arc and releasing the owned mutex guard
    // dropped one more. Observe the old send's actual reference retirement;
    // this synchronization does not assume any scheduler sleep duration.
    let retired_references = baseline_references.checked_sub(2).unwrap();
    while Arc::strong_count(&old_control) > retired_references
        && std::time::Instant::now() < deadline
    {
        std::thread::yield_now();
    }
    assert!(
        Arc::strong_count(&old_control) <= retired_references,
        "fixture setup: old writer reference must retire within the queue deadline",
    );
    match replacement.received.recv_timeout(DEADLINE) {
        Err(mpsc::RecvTimeoutError::Timeout) => {}
        Err(mpsc::RecvTimeoutError::Disconnected) => {
            panic!("fixture setup: replacement peer unexpectedly closed")
        }
        Ok(message) => {
            let received_id = if message.kind == MSG_FILE_START {
                message.parse_file_start().unwrap().transfer_id
            } else if message.kind == MSG_FILE_CHUNK {
                message.parse_file_chunk().unwrap().0
            } else {
                panic!(
                    "unexpected replacement control message kind {}",
                    message.kind
                );
            };
            assert_ne!(
                received_id, id,
                "An old admitted upload must not continue on the replacement stream"
            );
        }
    }
}

fn status(
    peer: &UploadPeer,
    id: &str,
    expected: crate::types::LuminaFileTransferState,
) -> crate::types::LuminaFileTransfer {
    let end = std::time::Instant::now() + DEADLINE;
    loop {
        if let Some(record) = peer
            .owner
            .file_transfers()
            .unwrap()
            .into_iter()
            .find(|record| record.transfer_id == id)
        {
            if record.state == expected {
                return record;
            }
            assert!(
                std::time::Instant::now() < end,
                "expected {expected:?}, actual {:?}",
                record.state
            );
        } else {
            assert!(std::time::Instant::now() < end, "transfer not retained");
        }
        std::thread::yield_now();
    }
}

#[test]
fn owned_cancel_is_terminal_only_after_receiver_removes_actual_partial() {
    use crate::types::LuminaFileTransferState as State;
    let _serial = lock_engine_tests();
    let peer = UploadPeer::new();
    let id = peer.upload(peer.source("cancel.txt", b"partial source contents"));
    let start = peer.next_message().parse_file_start().unwrap();
    let mut receiver = lumina_core::file_transfer::FileTransferReceiver::default();
    let destination = peer.scratch.join("cancel-destination");
    let accepted = receiver.start(&start, Some(&destination));
    assert_eq!(
        accepted.state,
        lumina_core::control::FileTransferState::Accepted
    );
    peer.replies
        .send(ControlMessage::file_transfer_response(&accepted))
        .unwrap();
    let chunk = peer.next_message();
    let (_, offset, _eof, data) = chunk.parse_file_chunk().unwrap();
    // A real saved prefix without EOF is not committed, even if the source fit in one chunk.
    let progress = receiver.chunk(&id, offset, false, &data);
    peer.replies
        .send(ControlMessage::file_transfer_response(&progress))
        .unwrap();
    status(&peer, &id, State::Transferring);
    peer.owner.cancel_file_transfer(id.clone()).unwrap();
    status(&peer, &id, State::Cancelling);
    let cancel = peer.next_message().parse_file_transfer_cancel().unwrap();
    assert_eq!(cancel.transfer_id, id);
    let terminal = receiver.cancel(&id);
    assert_eq!(
        terminal.state,
        lumina_core::control::FileTransferState::Cancelled
    );
    assert!(!destination.join("cancel.txt").exists());
    peer.replies
        .send(ControlMessage::file_transfer_response(&terminal))
        .unwrap();
    let final_record = status(&peer, &id, State::Cancelled);
    assert!(!final_record.can_cancel);
    // A delayed progress ACK from this same real receiver cannot revive the task.
    peer.replies
        .send(ControlMessage::file_transfer_response(&progress))
        .unwrap();
    peer.replies
        .send(ControlMessage::display_list(&[]))
        .unwrap();
    assert_eq!(
        peer.owner
            .file_transfers()
            .unwrap()
            .into_iter()
            .find(|record| record.transfer_id == id)
            .unwrap()
            .state,
        State::Cancelled
    );
}

#[test]
fn mandatory_control_eof_retires_current_owner_and_pending_transfer_only() {
    use crate::types::LuminaFileTransferState as State;
    let _serial = lock_engine_tests();
    let peer = UploadPeer::new();
    let other = UploadPeer::new();
    let id = peer.upload(peer.source("interrupted.txt", b"unacknowledged contents"));
    let start = peer.next_message().parse_file_start().unwrap();
    let mut receiver = lumina_core::file_transfer::FileTransferReceiver::default();
    let accepted = receiver.start(&start, Some(&peer.scratch.join("interrupted-destination")));
    peer.replies
        .send(ControlMessage::file_transfer_response(&accepted))
        .unwrap();
    peer.next_message();
    assert!(peer.owner.is_connected());
    peer.close_control.send(()).unwrap();
    assert!(
        peer.closed_control.recv_timeout(DEADLINE).unwrap(),
        "peer QUIC connection was alive when mandatory sender finished"
    );
    status(&peer, &id, State::Interrupted);
    assert!(!peer.owner.is_connected());
    assert_eq!(peer.owner.connected_endpoint(), None);
    assert!(other.owner.is_connected());
    let other_id = other.upload(other.source("still-owned.txt", b"safe"));
    assert_eq!(
        other.next_message().parse_file_start().unwrap().transfer_id,
        other_id
    );
}

#[cfg(target_os = "linux")]
#[test]
fn actual_unreadable_open_source_reports_failure_and_cleans_receiver() {
    use crate::types::{LuminaFileTransferFailure as Failure, LuminaFileTransferState as State};
    let _serial = lock_engine_tests();
    let peer = UploadPeer::new();
    // This is a genuine regular proc file: open succeeds, offset-zero read fails EIO.
    // No fabricated Read adapter or injected task terminal outcome is involved.
    let id = peer.upload(PathBuf::from("/proc/self/mem"));
    let start = peer.next_message().parse_file_start().unwrap();
    let mut receiver = lumina_core::file_transfer::FileTransferReceiver::default();
    let destination = peer.scratch.join("unreadable-destination");
    receiver.start(&start, Some(&destination));
    assert_eq!(
        peer.next_message()
            .parse_file_transfer_cancel()
            .unwrap()
            .transfer_id,
        id
    );
    let response = receiver.cancel(&id);
    assert!(!destination.join("mem").exists());
    peer.replies
        .send(ControlMessage::file_transfer_response(&response))
        .unwrap();
    assert_eq!(
        status(&peer, &id, State::Failed).error,
        Some(Failure::SourceReadFailed)
    );
}

#[test]
fn owned_download_rejects_sender_completion_and_cancellation_removes_local_partial() {
    use crate::types::LuminaFileTransferState as State;
    let _serial = lock_engine_tests();
    let peer = UploadPeer::new();
    struct IncomingDirectory(PathBuf);
    impl Drop for IncomingDirectory {
        fn drop(&mut self) {
            let _ = lumina_core::file_transfer::set_incoming_directory(&self.0);
        }
    }
    let previous = IncomingDirectory(lumina_core::file_transfer::incoming_directory().unwrap());
    let destination = peer.scratch.join("local-download");
    std::fs::create_dir_all(&destination).unwrap();
    let destination = destination.canonicalize().unwrap();
    lumina_core::file_transfer::set_incoming_directory(&destination).unwrap();
    let _catalog = crate::received_catalog::TemporaryCatalog::at_incoming(&destination);
    let id = peer
        .owner
        .request_remote_file_download("remote.txt".into())
        .unwrap();
    assert_eq!(
        peer.next_message()
            .parse_file_download_request()
            .unwrap()
            .transfer_id,
        id
    );
    peer.replies
        .send(ControlMessage::file_start(
            &lumina_core::control::FileStartPayload {
                transfer_id: id.clone(),
                file_name: "remote.txt".into(),
                total_bytes: 4,
                direction: "download".into(),
                remote_path: None,
            },
        ))
        .unwrap();
    assert_eq!(
        peer.next_message()
            .parse_file_transfer_response()
            .unwrap()
            .state,
        lumina_core::control::FileTransferState::Accepted
    );
    peer.replies
        .send(ControlMessage::file_chunk(&id, 0, b"ab", false))
        .unwrap();
    assert_eq!(
        peer.next_message()
            .parse_file_transfer_response()
            .unwrap()
            .bytes_received,
        2
    );
    let premature = lumina_core::control::FileTransferResponse {
        transfer_id: id.clone(),
        bytes_received: 4,
        total_bytes: 4,
        state: lumina_core::control::FileTransferState::Completed,
        error: None,
    };
    peer.replies
        .send(ControlMessage::file_transfer_response(&premature))
        .unwrap();
    // The next actual receiver response is an ordered control barrier after the premature ACK.
    peer.replies
        .send(ControlMessage::file_chunk(&id, 2, &[], false))
        .unwrap();
    assert_eq!(
        peer.next_message()
            .parse_file_transfer_response()
            .unwrap()
            .bytes_received,
        2
    );
    assert_eq!(status(&peer, &id, State::Transferring).bytes_transferred, 2);
    let path = destination.join(format!("{id}_remote.txt"));
    assert_eq!(std::fs::read(&path).unwrap(), b"ab");
    peer.owner.cancel_file_transfer(id.clone()).unwrap();
    assert_eq!(
        peer.next_message()
            .parse_file_transfer_cancel()
            .unwrap()
            .transfer_id,
        id
    );
    // Local download cancellation is authoritative after the local receiver removes its partial.
    // The peer remains silent until this terminal/file observation completes.
    assert_eq!(status(&peer, &id, State::Cancelled).bytes_transferred, 2);
    assert!(!path.exists());
    peer.replies
        .send(ControlMessage::file_transfer_response(
            &lumina_core::control::FileTransferResponse {
                transfer_id: id.clone(),
                bytes_received: 0,
                total_bytes: 4,
                state: lumina_core::control::FileTransferState::Cancelled,
                error: None,
            },
        ))
        .unwrap();
    assert_eq!(status(&peer, &id, State::Cancelled).bytes_transferred, 2);
    assert!(
        !path.exists(),
        "local receiver partial must be removed before terminal callback"
    );
    drop(previous);
}

struct DownloadDestination {
    previous: PathBuf,
    path: PathBuf,
}
impl DownloadDestination {
    fn new(peer: &UploadPeer, name: &str) -> Self {
        let previous = lumina_core::file_transfer::incoming_directory().unwrap();
        let path = peer.scratch.join(name);
        std::fs::create_dir_all(&path).unwrap();
        let path = path.canonicalize().unwrap();
        lumina_core::file_transfer::set_incoming_directory(&path).unwrap();
        Self { previous, path }
    }
}
impl Drop for DownloadDestination {
    fn drop(&mut self) {
        let _ = lumina_core::file_transfer::set_incoming_directory(&self.previous);
    }
}
fn start_download(peer: &UploadPeer, name: &str, total: u64) -> String {
    let id = peer
        .owner
        .request_remote_file_download(name.into())
        .unwrap();
    assert_eq!(
        peer.next_message()
            .parse_file_download_request()
            .unwrap()
            .transfer_id,
        id
    );
    peer.replies
        .send(ControlMessage::file_start(
            &lumina_core::control::FileStartPayload {
                transfer_id: id.clone(),
                file_name: name.into(),
                total_bytes: total,
                direction: "download".into(),
                remote_path: None,
            },
        ))
        .unwrap();
    assert_eq!(
        peer.next_message()
            .parse_file_transfer_response()
            .unwrap()
            .state,
        lumina_core::control::FileTransferState::Accepted
    );
    id
}
fn short_download_wait(peer: &UploadPeer, id: &str) -> std::thread::JoinHandle<()> {
    let tasks = {
        let registry = ENGINE.lock();
        let lease = registry
            .session_by_generation(peer.owner.generation())
            .unwrap();
        registry
            .with_session(&lease, |state| state.file_tasks.clone())
            .unwrap()
    };
    let task = tasks.find(id).unwrap();
    std::thread::spawn(move || tasks.wait_terminal_for(&task, Duration::from_millis(200)))
}

#[test]
fn stalled_owned_download_removes_partial_before_timeout_and_rejects_late_eof() {
    use crate::types::{LuminaFileTransferFailure as Failure, LuminaFileTransferState as State};
    let _serial = lock_engine_tests();
    let peer = UploadPeer::new();
    let destination = DownloadDestination::new(&peer, "timeout-destination");
    let _catalog = crate::received_catalog::TemporaryCatalog::at_incoming(&destination.path);
    let id = start_download(&peer, "timed-out.txt", 4);
    peer.replies
        .send(ControlMessage::file_chunk(&id, 0, b"ab", false))
        .unwrap();
    assert_eq!(
        peer.next_message()
            .parse_file_transfer_response()
            .unwrap()
            .bytes_received,
        2
    );
    let path = destination.path.join(format!("{id}_timed-out.txt"));
    assert_eq!(std::fs::read(&path).unwrap(), b"ab");
    let (witness_tx, witness) = mpsc::channel();
    *peer.terminal_watch.lock() = Some((id.clone(), path.clone(), witness_tx));
    let waiter = short_download_wait(&peer, &id);
    let terminal = status(&peer, &id, State::Failed);
    let existed_at_public_failure = witness.recv_timeout(DEADLINE).unwrap();
    assert_eq!(terminal.error, Some(Failure::TimedOut));
    waiter.join().unwrap();
    assert_eq!(
        peer.next_message()
            .parse_file_transfer_cancel()
            .unwrap()
            .transfer_id,
        id
    );
    let removed_at_terminal = !path.exists();
    // Actual same-peer late EOF traverses the production receiver; it cannot revive a failed task.
    peer.replies
        .send(ControlMessage::file_chunk(&id, 2, b"cd", true))
        .unwrap();
    let late = peer.next_message().parse_file_transfer_response().unwrap();
    let exists_after_late_eof = path.exists();
    assert!(
        !existed_at_public_failure,
        "partial existed at actual first Failed/TimedOut callback; late receiver state={:?}, file exists after EOF={exists_after_late_eof}",
        late.state
    );
    assert!(
        removed_at_terminal,
        "actual timeout retained partial; late receiver state={:?}, file exists after EOF={exists_after_late_eof}",
        late.state
    );
    assert!(!exists_after_late_eof);
    assert!(late.is_terminal());
    assert_ne!(
        late.state,
        lumina_core::control::FileTransferState::Completed
    );
    assert_eq!(
        status(&peer, &id, State::Failed).error,
        Some(Failure::TimedOut)
    );
}

#[test]
fn valid_owned_download_progress_renews_inactivity_until_real_commit() {
    use crate::types::LuminaFileTransferState as State;
    let _serial = lock_engine_tests();
    let peer = UploadPeer::new();
    let destination = DownloadDestination::new(&peer, "healthy-destination");
    let _catalog = crate::received_catalog::TemporaryCatalog::at_incoming(&destination.path);
    let contents = b"abcdefghij";
    let id = start_download(&peer, "healthy.txt", contents.len() as u64);
    let waiter = short_download_wait(&peer, &id);
    let started = std::time::Instant::now();
    for (index, byte) in contents.iter().enumerate() {
        std::thread::sleep(Duration::from_millis(50));
        let eof = index + 1 == contents.len();
        peer.replies
            .send(ControlMessage::file_chunk(&id, index as u64, &[*byte], eof))
            .unwrap();
        let message = peer.next_message();
        let actual = peer
            .owner
            .file_transfers()
            .unwrap()
            .into_iter()
            .find(|record| record.transfer_id == id)
            .unwrap();
        assert_ne!(
            actual.state,
            State::Failed,
            "valid owned receiver progress failed at byte {}, elapsed {:?}, error {:?}, actual control kind {}",
            index + 1,
            started.elapsed(),
            actual.error,
            message.kind
        );
        let response = message.parse_file_transfer_response().unwrap();
        assert_eq!(response.bytes_received, (index + 1) as u64);
        assert_eq!(
            response.state,
            if eof {
                lumina_core::control::FileTransferState::Completed
            } else {
                lumina_core::control::FileTransferState::Progress
            }
        );
    }
    assert!(
        started.elapsed() > Duration::from_millis(400),
        "actual progress must span more than two inactivity deadlines"
    );
    waiter.join().unwrap();
    assert_eq!(
        status(&peer, &id, State::Completed).bytes_transferred,
        contents.len() as u64
    );
    assert_eq!(
        std::fs::read(destination.path.join(format!("{id}_healthy.txt"))).unwrap(),
        contents
    );
}

#[test]
fn pending_owned_download_cancel_is_local_and_rejects_late_start_and_eof() {
    use crate::types::LuminaFileTransferState as State;
    use lumina_core::control::FileTransferState as WireState;
    let _serial = lock_engine_tests();
    let peer = UploadPeer::new();
    let destination = DownloadDestination::new(&peer, "cancel-before-start");
    let _catalog = crate::received_catalog::TemporaryCatalog::at_incoming(&destination.path);
    let id = peer
        .owner
        .request_remote_file_download("late.txt".into())
        .unwrap();
    assert_eq!(
        peer.next_message()
            .parse_file_download_request()
            .unwrap()
            .transfer_id,
        id
    );
    peer.owner.cancel_file_transfer(id.clone()).unwrap();
    assert_eq!(
        peer.next_message()
            .parse_file_transfer_cancel()
            .unwrap()
            .transfer_id,
        id
    );
    // No peer response has arrived. Capture the actual local state before sending a late START.
    let before_start = peer
        .owner
        .file_transfers()
        .unwrap()
        .into_iter()
        .find(|record| record.transfer_id == id)
        .unwrap();
    peer.replies
        .send(ControlMessage::file_start(
            &lumina_core::control::FileStartPayload {
                transfer_id: id.clone(),
                file_name: "late.txt".into(),
                total_bytes: 2,
                direction: "download".into(),
                remote_path: None,
            },
        ))
        .unwrap();
    let late_start = peer.next_message().parse_file_transfer_response().unwrap();
    peer.replies
        .send(ControlMessage::file_chunk(&id, 0, b"ab", true))
        .unwrap();
    let late_eof = peer.next_message().parse_file_transfer_response().unwrap();
    let after_eof = peer
        .owner
        .file_transfers()
        .unwrap()
        .into_iter()
        .find(|record| record.transfer_id == id)
        .unwrap();
    assert_eq!(
        before_start.state,
        State::Cancelled,
        "silent peer must not delay local cancellation; late START={:?}, EOF={:?}, final state={:?}",
        late_start.state,
        late_eof.state,
        after_eof.state
    );
    assert!(!before_start.can_cancel);
    assert!(late_start.is_terminal());
    assert_ne!(late_start.state, WireState::Completed);
    assert!(late_eof.is_terminal());
    assert_ne!(late_eof.state, WireState::Completed);
    assert_eq!(after_eof.state, State::Cancelled);
    assert!(!destination.path.join(format!("{id}_late.txt")).exists());
}

// Real receiver-credit observations on the public owned upload caller.
// A 200 ms absence window is a fixture bound, not an interactive latency claim.
fn observe_upload_credit_wait(
    peer: &UploadPeer,
    id: &str,
    marker: &str,
) -> (bool, Vec<ControlMessage>) {
    let mut chunks = Vec::new();
    let mut control_seen = false;
    let end = std::time::Instant::now() + DEADLINE;
    while let Some(remaining) = end.checked_duration_since(std::time::Instant::now()) {
        let Ok(message) = peer.received.recv_timeout(remaining) else {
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
    // Catch a sender that resumes immediately after the ordinary control record.
    // Keep every actual premature chunk for the positive release/cleanup phase.
    if control_seen {
        let end = std::time::Instant::now() + Duration::from_millis(200);
        while let Some(remaining) = end.checked_duration_since(std::time::Instant::now()) {
            let Ok(message) = peer.received.recv_timeout(remaining) else {
                break;
            };
            if message.kind == MSG_FILE_CHUNK && message.parse_file_chunk().unwrap().0 == id {
                chunks.push(message);
            }
        }
    }
    (control_seen, chunks)
}

fn finish_credit_upload(
    peer: &UploadPeer,
    receiver: &mut lumina_core::file_transfer::FileTransferReceiver,
    pending: Vec<ControlMessage>,
) -> lumina_core::control::FileTransferResponse {
    let mut pending = std::collections::VecDeque::from(pending);
    loop {
        let message = pending.pop_front().unwrap_or_else(|| peer.next_message());
        let (id, offset, eof, bytes) = message.parse_file_chunk().unwrap();
        let response = receiver.chunk(&id, offset, eof, &bytes);
        peer.replies
            .send(ControlMessage::file_transfer_response(&response))
            .unwrap();
        if response.is_terminal() {
            return response;
        }
    }
}

#[test]
fn owned_upload_waits_for_receiver_acceptance_before_file_data() {
    use lumina_core::control::{FileTransferState as State, FILE_CHUNK_SIZE};
    let _serial = lock_engine_tests();
    let peer = UploadPeer::new();
    let bytes: Vec<u8> = (0..FILE_CHUNK_SIZE * 8 + 13)
        .map(|n| (n % 251) as u8)
        .collect();
    let id = peer.upload(peer.source("credit-accepted.bin", &bytes));
    let start = peer.next_message().parse_file_start().unwrap();
    assert_eq!(start.transfer_id, id);
    assert_eq!(start.total_bytes, bytes.len() as u64);
    let destination = peer.scratch.join("credit-accepted-destination");
    let mut receiver = lumina_core::file_transfer::FileTransferReceiver::default();
    let accepted = receiver.start(&start, Some(&destination));
    assert_eq!(accepted.state, State::Accepted);
    // Withhold the real receiver's acceptance, not a fabricated failure/status.
    let marker = "owned-upload-acceptance-control";
    peer.owner.send_chat(marker.into()).unwrap();
    let (control_seen, premature) = observe_upload_credit_wait(&peer, &id, marker);
    let premature_bytes: usize = premature
        .iter()
        .map(|message| message.parse_file_chunk().unwrap().3.len())
        .sum();
    let premature_chunks = premature.len();

    // Release/commit and retire the actual owner BEFORE the causal assertions.
    peer.replies
        .send(ControlMessage::file_transfer_response(&accepted))
        .unwrap();
    let terminal = finish_credit_upload(&peer, &mut receiver, premature);
    let snapshot = status(&peer, &id, crate::types::LuminaFileTransferState::Completed);
    let committed = std::fs::read(destination.join("credit-accepted.bin")).unwrap();
    drop(receiver);
    drop(peer);
    eprintln!(
        "credit_upload_acceptance control_seen={control_seen} premature_chunks={premature_chunks} premature_bytes={premature_bytes}"
    );
    assert!(
        control_seen,
        "ordinary owned control must pass while acceptance is withheld"
    );
    assert_eq!(
        premature_chunks, 0,
        "FILE_START is not receiver acceptance: file bytes must wait"
    );
    assert_eq!(terminal.state, State::Completed);
    assert_eq!(committed, bytes);
    assert_eq!(snapshot.bytes_transferred, bytes.len() as u64);
    assert!(!snapshot.can_cancel);
}

#[test]
fn owned_upload_bounds_unacknowledged_data_and_allows_control_then_cancel() {
    use lumina_core::control::{FileTransferState as State, FILE_CHUNK_SIZE};
    let _serial = lock_engine_tests();
    let peer = UploadPeer::new();
    let bytes = vec![0x63; FILE_CHUNK_SIZE * 8 + 13];
    let id = peer.upload(peer.source("credit-progress.bin", &bytes));
    let start = peer.next_message().parse_file_start().unwrap();
    let destination = peer.scratch.join("credit-progress-destination");
    let mut receiver = lumina_core::file_transfer::FileTransferReceiver::default();
    let accepted = receiver.start(&start, Some(&destination));
    assert_eq!(accepted.state, State::Accepted);
    peer.replies
        .send(ControlMessage::file_transfer_response(&accepted))
        .unwrap();
    let first = peer.next_message().parse_file_chunk().unwrap();
    assert_eq!(
        (&first.0, first.1, first.2, first.3.len()),
        (&id, 0, false, FILE_CHUNK_SIZE)
    );
    let first_progress = receiver.chunk(&id, first.1, first.2, &first.3);
    let partial_after_first = std::fs::read_dir(&destination).unwrap().count();
    assert_eq!(first_progress.state, State::Progress);
    let marker = "owned-upload-progress-control";
    peer.owner.send_chat(marker.into()).unwrap();
    let (control_seen, mut premature) = observe_upload_credit_wait(&peer, &id, marker);
    let premature_bytes: usize = premature
        .iter()
        .map(|message| message.parse_file_chunk().unwrap().3.len())
        .sum();
    let premature_chunks = premature.len();

    // A real progress ACK releases the next chunk; then cancellation retires a
    // worker with another real outstanding chunk and removes the owned partial.
    peer.replies
        .send(ControlMessage::file_transfer_response(&first_progress))
        .unwrap();
    let second = if premature.is_empty() {
        peer.next_message()
    } else {
        premature.remove(0)
    };
    let second = second.parse_file_chunk().unwrap();
    let second_progress = receiver.chunk(&id, second.1, second.2, &second.3);
    let partial_before_cancel: Vec<_> = std::fs::read_dir(&destination)
        .unwrap()
        .map(|entry| entry.unwrap().metadata().unwrap())
        .collect();
    let partial_bytes_before_cancel: u64 =
        partial_before_cancel.iter().map(|entry| entry.len()).sum();
    peer.owner.cancel_file_transfer(id.clone()).unwrap();
    let end = std::time::Instant::now() + DEADLINE;
    let cancel_seen = loop {
        let Some(remaining) = end.checked_duration_since(std::time::Instant::now()) else {
            break false;
        };
        let Ok(message) = peer.received.recv_timeout(remaining) else {
            break false;
        };
        if message
            .parse_file_transfer_cancel()
            .is_ok_and(|cancel| cancel.transfer_id == id)
        {
            break true;
        }
    };
    let terminal = receiver.cancel(&id);
    let partial_removed = std::fs::read_dir(&destination).unwrap().next().is_none();
    peer.replies
        .send(ControlMessage::file_transfer_response(&terminal))
        .unwrap();
    let snapshot = status(&peer, &id, crate::types::LuminaFileTransferState::Cancelled);
    drop(receiver);
    drop(peer);
    eprintln!(
        "credit_upload_progress control_seen={control_seen} premature_chunks={premature_chunks} premature_bytes={premature_bytes} cancel_seen={cancel_seen}"
    );
    assert!(
        control_seen,
        "ordinary owned control must pass during withheld progress credit"
    );
    assert_eq!(
        premature_chunks, 0,
        "only the acknowledged chunk may precede other control"
    );
    assert_eq!(
        (&second.0, second.1, second.2, second.3.len()),
        (&id, FILE_CHUNK_SIZE as u64, false, FILE_CHUNK_SIZE)
    );
    assert_eq!(second_progress.state, State::Progress);
    assert!(cancel_seen);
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
    assert_eq!(snapshot.bytes_transferred, (FILE_CHUNK_SIZE * 2) as u64);
    assert!(!snapshot.can_cancel);
}

// The incoming chat is processed by the real native control pump after every
// preceding ACK. The outgoing chat then proves the same writer remains usable.
fn reject_upload_ack_batch(
    peer: &UploadPeer,
    id: &str,
    responses: &[lumina_core::control::FileTransferResponse],
    expected_bytes: u64,
    marker: &str,
) -> Result<(), String> {
    let before = peer
        .owner
        .file_transfers()
        .unwrap()
        .into_iter()
        .find(|record| record.transfer_id == id)
        .unwrap();
    for response in responses {
        response.validate().unwrap();
        peer.replies
            .send(ControlMessage::file_transfer_response(response))
            .unwrap();
    }
    peer.replies
        .send(ControlMessage::chat(marker, true))
        .unwrap();
    let received = peer
        .received_chats
        .recv_timeout(DEADLINE)
        .map_err(|error| format!("incoming ACK-processing barrier failed: {error}"))?;
    if received != marker {
        return Err("unexpected incoming chat barrier".into());
    }
    peer.owner.send_chat(marker.into()).unwrap();
    let (control_seen, premature) = observe_upload_credit_wait(peer, id, marker);
    let after = peer
        .owner
        .file_transfers()
        .unwrap()
        .into_iter()
        .find(|record| record.transfer_id == id)
        .unwrap();
    if !control_seen
        || !premature.is_empty()
        || after.bytes_transferred != expected_bytes
        || after.bytes_transferred != before.bytes_transferred
        || after.state != before.state
        || after.state.is_terminal()
    {
        return Err(format!(
            "invalid ACK changed transfer: control={control_seen}, chunks={}, bytes={}→{}, state={:?}→{:?}",
            premature.len(),
            before.bytes_transferred,
            after.bytes_transferred,
            before.state,
            after.state
        ));
    }
    Ok(())
}

#[test]
fn owned_upload_rejects_invalid_and_replayed_receiver_credit_then_commits() {
    use lumina_core::control::{
        FileTransferResponse as Response, FileTransferState as State, FILE_CHUNK_SIZE,
    };
    let _serial = lock_engine_tests();
    let peer = UploadPeer::new();
    let bytes: Vec<u8> = (0..FILE_CHUNK_SIZE * 8 + 13)
        .map(|n| (n % 239) as u8)
        .collect();
    let id = peer.upload(peer.source("invalid-acks.bin", &bytes));
    let start = peer.next_message().parse_file_start().unwrap();
    let destination = peer.scratch.join("invalid-acks-destination");
    let mut receiver = lumina_core::file_transfer::FileTransferReceiver::default();
    let accepted = receiver.start(&start, Some(&destination));
    assert_eq!(accepted.state, State::Accepted);
    let total = bytes.len() as u64;
    let response = |state, count, declared_total| Response {
        transfer_id: id.clone(),
        bytes_received: count,
        total_bytes: declared_total,
        state,
        error: None,
    };
    let result: Result<_, String> = (|| {
        reject_upload_ack_batch(
            &peer,
            &id,
            &[
                response(State::Accepted, 0, total + 1),
                response(State::Progress, 1, total),
                response(State::Completed, total, total),
            ],
            0,
            "invalid-upload-before-accepted",
        )?;
        peer.replies
            .send(ControlMessage::file_transfer_response(&accepted))
            .unwrap();
        let first = peer.next_message().parse_file_chunk().unwrap();
        if first.0 != id || first.1 != 0 || first.2 || first.3.len() != FILE_CHUNK_SIZE {
            return Err("first real upload chunk did not match acceptance".into());
        }
        let first_progress = receiver.chunk(&id, first.1, first.2, &first.3);
        if first_progress.state != State::Progress {
            return Err("first receiver write failed".into());
        }
        reject_upload_ack_batch(
            &peer,
            &id,
            &[
                accepted.clone(),
                response(State::Progress, FILE_CHUNK_SIZE as u64 + 1, total),
                response(State::Completed, total, total),
            ],
            0,
            "invalid-upload-oversent",
        )?;
        peer.replies
            .send(ControlMessage::file_transfer_response(&first_progress))
            .unwrap();
        let second = peer.next_message().parse_file_chunk().unwrap();
        if second.0 != id
            || second.1 != FILE_CHUNK_SIZE as u64
            || second.2
            || second.3.len() != FILE_CHUNK_SIZE
        {
            return Err("second real upload chunk did not match progress".into());
        }
        let second_progress = receiver.chunk(&id, second.1, second.2, &second.3);
        if second_progress.state != State::Progress {
            return Err("second receiver write failed".into());
        }
        reject_upload_ack_batch(
            &peer,
            &id,
            &[
                first_progress.clone(),
                response(State::Progress, 1, total),
                response(State::Progress, (FILE_CHUNK_SIZE * 2) as u64, total + 1),
            ],
            FILE_CHUNK_SIZE as u64,
            "invalid-upload-replay-backwards",
        )?;
        peer.replies
            .send(ControlMessage::file_transfer_response(&second_progress))
            .unwrap();
        let terminal = finish_credit_upload(&peer, &mut receiver, Vec::new());
        let snapshot = status(&peer, &id, crate::types::LuminaFileTransferState::Completed);
        let committed = std::fs::read(destination.join("invalid-acks.bin")).unwrap();
        Ok((terminal, snapshot, committed))
    })();
    // A failing semantic observation cannot leave a credit-blocked source or
    // receiver open; retire the exact owner and owned destination before asserting.
    let _ = receiver.cancel(&id);
    drop(receiver);
    drop(peer);
    let (terminal, snapshot, committed) =
        result.expect("authenticated invalid ACKs must not grant credit or completion");
    assert_eq!(terminal.state, State::Completed);
    assert_eq!(snapshot.bytes_transferred, total);
    assert!(!snapshot.can_cancel);
    assert_eq!(committed, bytes);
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
#[test]
fn owned_upload_credit_inactivity_times_out_and_releases_two_sources() {
    use crate::types::{
        LuminaFileTransferFailure as Failure, LuminaFileTransferState as NativeState,
    };
    use lumina_core::control::{FileTransferState as State, FILE_CHUNK_SIZE};
    let _serial = lock_engine_tests();
    let peer = UploadPeer::new();
    let bytes = vec![0x37; FILE_CHUNK_SIZE * 2 + 1];
    let sources = [
        peer.source("acceptance-timeout.bin", &bytes),
        peer.source("progress-timeout.bin", &bytes),
    ];
    let started = std::time::Instant::now();
    let ids = [
        peer.upload(sources[0].clone()),
        peer.upload(sources[1].clone()),
    ];
    let destination = peer.scratch.join("expiry-destination");
    let mut receiver = lumina_core::file_transfer::FileTransferReceiver::default();
    let mut accepted = std::collections::HashMap::new();
    for _ in 0..2 {
        let start = peer.next_message().parse_file_start().unwrap();
        assert!(ids.contains(&start.transfer_id));
        let response = receiver.start(&start, Some(&destination));
        assert_eq!(response.state, State::Accepted);
        accepted.insert(start.transfer_id, response);
    }
    assert_eq!(accepted.len(), 2);
    let open_before = sources.each_ref().map(|path| exact_source_fd_count(path));
    peer.replies
        .send(ControlMessage::file_transfer_response(
            accepted.get(&ids[1]).unwrap(),
        ))
        .unwrap();
    let first = peer.next_message().parse_file_chunk().unwrap();
    assert_eq!(
        (&first.0, first.1, first.2, first.3.len()),
        (&ids[1], 0, false, FILE_CHUNK_SIZE)
    );
    let progress = receiver.chunk(&ids[1], first.1, first.2, &first.3);
    assert_eq!(progress.state, State::Progress);
    let partial_bytes_before: u64 = std::fs::read_dir(&destination)
        .unwrap()
        .map(|entry| entry.unwrap().metadata().unwrap().len())
        .sum();
    // The normal production deadline is unchanged: neither pending acceptance
    // nor this real increasing progress response is sent to the sender.
    let before_marker = "upload-credit-timeout-control-before";
    peer.owner.send_chat(before_marker.into()).unwrap();
    let (control_before, mut extra_chunks) =
        observe_upload_credit_wait(&peer, &ids[1], before_marker);
    let end = started + Duration::from_secs(35);
    let mut cancelled = std::collections::HashSet::new();
    while cancelled.len() < 2 {
        let Some(remaining) = end.checked_duration_since(std::time::Instant::now()) else {
            break;
        };
        let Ok(message) = peer.received.recv_timeout(remaining) else {
            break;
        };
        if let Ok(cancel) = message.parse_file_transfer_cancel() {
            if ids.contains(&cancel.transfer_id) && cancelled.insert(cancel.transfer_id.clone()) {
                let response = receiver.cancel(&cancel.transfer_id);
                peer.replies
                    .send(ControlMessage::file_transfer_response(&response))
                    .unwrap();
            }
        } else if message.kind == MSG_FILE_CHUNK {
            extra_chunks.push(message);
        }
    }
    let elapsed = started.elapsed();
    let snapshots = peer.owner.file_transfers().unwrap();
    let terminal: Vec<_> = snapshots
        .into_iter()
        .filter(|record| ids.contains(&record.transfer_id))
        .collect();
    let open_after = sources.each_ref().map(|path| exact_source_fd_count(path));
    let removed_at_terminal = std::fs::read_dir(&destination).unwrap().next().is_none();
    let complete_callback = peer
        .progress
        .try_iter()
        .any(|(id, count, total)| ids.contains(&id) && count == total);
    let after_marker = "upload-credit-timeout-control-after";
    peer.owner.send_chat(after_marker.into()).unwrap();
    let (control_after, after_chunks) = observe_upload_credit_wait(&peer, &ids[1], after_marker);
    extra_chunks.extend(after_chunks);
    // Retire exact tasks/receiver/owner even if a timeout observation failed.
    for id in &ids {
        let _ = receiver.cancel(id);
    }
    drop(receiver);
    drop(peer);
    eprintln!(
        "upload_credit_expiry elapsed_ms={} cancelled={} fd_before={open_before:?} fd_after={open_after:?} extra_chunks={} control_before={control_before} control_after={control_after}",
        elapsed.as_millis(),
        cancelled.len(),
        extra_chunks.len()
    );
    assert_eq!(
        open_before,
        [1, 1],
        "each actual source worker must hold its source during credit wait"
    );
    assert_eq!(partial_bytes_before, FILE_CHUNK_SIZE as u64);
    assert_eq!(
        cancelled.len(),
        2,
        "both production credit waits must expire without receiver ACK"
    );
    assert!(
        elapsed >= Duration::from_secs(29),
        "must exercise the real 30s deadline rather than a shortened test wait"
    );
    assert_eq!(terminal.len(), 2);
    for record in terminal {
        assert_eq!(record.state, NativeState::Failed);
        assert_eq!(record.error, Some(Failure::TimedOut));
        assert_eq!(record.bytes_transferred, 0);
        assert!(!record.can_cancel);
    }
    assert_eq!(
        open_after,
        [0, 0],
        "source FD must close before terminal observation allows staging retirement"
    );
    assert!(
        removed_at_terminal,
        "actual FILE_CANCEL must remove both receiver files"
    );
    assert!(!complete_callback);
    assert!(extra_chunks.is_empty());
    assert!(control_before && control_after);
}

// The callback is a full table snapshot, so an unchanged terminal row may be
// reported again when another owned transfer changes. Assert one stable outcome,
// never pretend that a snapshot API promises one callback invocation per row.
fn watched_upload_terminal(
    updates: &mpsc::Receiver<crate::types::LuminaFileTransfer>,
) -> (
    crate::types::LuminaFileTransfer,
    Vec<crate::types::LuminaFileTransfer>,
) {
    let end = std::time::Instant::now() + DEADLINE;
    let mut observed = Vec::new();
    loop {
        let remaining = end
            .checked_duration_since(std::time::Instant::now())
            .expect("owned receiver denial must publish a terminal callback within 2s");
        let update = updates
            .recv_timeout(remaining)
            .expect("owned receiver denial must reach the real file callback");
        let terminal = update.state.is_terminal();
        observed.push(update.clone());
        if terminal {
            return (update, observed);
        }
    }
}

fn assert_stable_upload_denial(
    observed: &[crate::types::LuminaFileTransfer],
    id: &str,
    failure: crate::types::LuminaFileTransferFailure,
    received: u64,
    total: u64,
) {
    use crate::types::LuminaFileTransferState as State;
    let mut saw_terminal = false;
    for update in observed {
        assert_eq!(update.transfer_id, id);
        assert!(update.received_file_token.is_none());
        if update.state.is_terminal() {
            assert_eq!(update.state, State::Failed);
            assert_eq!(update.error, Some(failure));
            assert_eq!(
                (update.bytes_transferred, update.total_bytes),
                (received, total)
            );
            assert!(!update.can_cancel);
            saw_terminal = true;
        } else {
            assert!(
                !saw_terminal,
                "a denied terminal outcome must never become active again"
            );
        }
    }
    assert!(
        saw_terminal,
        "the real callback must contain the denied outcome"
    );
}

// Observe owned peer cancellation by joining it on both success and ordinary
// assertion failure. Original assertion payloads are resumed after exact cleanup.
fn with_owned_upload_denial_peer(exercise: impl FnOnce(&UploadPeer)) {
    let mut peer = UploadPeer::new();
    let outcome = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| exercise(&peer)));
    let retired = peer.owner.disconnect().is_ok();
    peer.peer.abort();
    let joined = peer._runtime.block_on(async {
        match tokio::time::timeout(DEADLINE, &mut peer.peer).await {
            Ok(Ok(())) => true,
            Ok(Err(error)) => error.is_cancelled(),
            Err(_) => false,
        }
    });
    drop(peer);
    if let Err(original) = outcome {
        std::panic::resume_unwind(original);
    }
    assert!(
        retired && joined,
        "owned denial fixture must retire and join its exact peer"
    );
}

#[test]
fn owned_upload_destination_refusal_publishes_failed_without_payload_or_receipt() {
    use crate::types::{LuminaFileTransferFailure as Failure, LuminaFileTransferState as State};
    use lumina_core::control::{
        FileTransferFailure as WireFailure, FileTransferState as WireState,
    };
    let _serial = lock_engine_tests();
    with_owned_upload_denial_peer(|peer| {
        let bytes = b"private owned source remains untouched";
        let source = peer.source("destination-refused.bin", bytes);
        let id = peer.upload(source.clone());
        let start = peer.next_message().parse_file_start().unwrap();
        assert_eq!(start.transfer_id, id);
        let (update_tx, updates) = mpsc::channel();
        *peer.snapshot_watch.lock() = Some((id.clone(), update_tx));
        #[cfg(target_os = "linux")]
        assert_eq!(
            exact_source_fd_count(&source),
            1,
            "credit wait must retain this source"
        );
        let destination = peer.scratch.join("refused-destination");
        std::fs::create_dir(&destination).unwrap();
        let prior = destination.join(&start.file_name);
        let preserved = b"pre-existing destination must remain unchanged";
        std::fs::write(&prior, preserved).unwrap();
        let mut receiver = lumina_core::file_transfer::FileTransferReceiver::default();
        // This is real exclusive filesystem admission failure, not an injected
        // response or mocked terminal state. The path is inside this own fixture.
        let refused = receiver.start(&start, Some(&destination));
        assert_eq!(refused.state, WireState::Failed);
        assert_eq!(refused.error, Some(WireFailure::DestinationExists));
        assert_eq!(
            (refused.bytes_received, refused.total_bytes),
            (0, bytes.len() as u64)
        );
        assert!(receiver.committed_file(&id).is_none());
        peer.replies
            .send(ControlMessage::file_transfer_response(&refused))
            .unwrap();
        let (terminal, mut observed) = watched_upload_terminal(&updates);
        assert_eq!(terminal.state, State::Failed);
        assert_eq!(terminal.error, Some(Failure::DestinationExists));
        #[cfg(target_os = "linux")]
        assert_eq!(
            exact_source_fd_count(&source),
            0,
            "source must close before Failed callback"
        );
        assert_eq!(std::fs::read(&source).unwrap(), bytes);
        assert_eq!(std::fs::read(&prior).unwrap(), preserved);
        assert_eq!(std::fs::read_dir(&destination).unwrap().count(), 1);
        // A replayed START and late EOF remain the same genuine receiver denial;
        // neither may reopen the prior file or commit a completion capability.
        assert_eq!(receiver.start(&start, Some(&destination)), refused);
        assert_eq!(receiver.chunk(&id, 0, true, bytes), refused);
        assert!(receiver.take_committed_file(&id).is_none());
        peer.replies
            .send(ControlMessage::file_transfer_response(&refused))
            .unwrap();
        let marker = "private-destination-denial-ordered-barrier";
        peer.replies
            .send(ControlMessage::chat(marker, true))
            .unwrap();
        assert_eq!(peer.received_chats.recv_timeout(DEADLINE).unwrap(), marker);
        observed.extend(updates.try_iter());
        assert_stable_upload_denial(
            &observed,
            &id,
            Failure::DestinationExists,
            0,
            bytes.len() as u64,
        );
        let rows: Vec<_> = peer
            .owner
            .file_transfers()
            .unwrap()
            .into_iter()
            .filter(|row| row.transfer_id == id)
            .collect();
        assert_eq!(rows.len(), 1, "one retained owned terminal row");
        assert_eq!(rows[0].state, State::Failed);
        assert_eq!(rows[0].error, Some(Failure::DestinationExists));
        assert!(rows[0].received_file_token.is_none());
        // Actual ordinary control proves the writer survives denial and serves
        // as an ordered witness that no data/EOF escaped without acceptance.
        peer.owner.send_chat(marker.into()).unwrap();
        let (control_seen, chunks) = observe_upload_credit_wait(peer, &id, marker);
        assert!(control_seen);
        assert!(
            chunks.is_empty(),
            "refused upload must send no payload or EOF"
        );
    });
}

#[test]
fn owned_upload_permission_refusal_removes_only_its_partial_and_keeps_other_upload_live() {
    use crate::types::{LuminaFileTransferFailure as Failure, LuminaFileTransferState as State};
    use lumina_core::control::{
        FileTransferFailure as WireFailure, FileTransferState as WireState, FILE_CHUNK_SIZE,
    };
    let _serial = lock_engine_tests();
    with_owned_upload_denial_peer(|peer| {
        let bytes = vec![0x49; FILE_CHUNK_SIZE * 2 + 1];
        let source = peer.source("permission-refused.bin", &bytes);
        let id = peer.upload(source.clone());
        let start = peer.next_message().parse_file_start().unwrap();
        assert_eq!(start.transfer_id, id);
        let (update_tx, updates) = mpsc::channel();
        *peer.snapshot_watch.lock() = Some((id.clone(), update_tx));
        let destination = peer.scratch.join("permission-destination");
        let mut receiver = lumina_core::file_transfer::FileTransferReceiver::default();
        let accepted = receiver.start(&start, Some(&destination));
        assert_eq!(accepted.state, WireState::Accepted);
        peer.replies
            .send(ControlMessage::file_transfer_response(&accepted))
            .unwrap();
        let first = peer.next_message().parse_file_chunk().unwrap();
        assert_eq!(
            (&first.0, first.1, first.2, first.3.len()),
            (&id, 0, false, FILE_CHUNK_SIZE)
        );
        let progress = receiver.chunk(&id, first.1, first.2, &first.3);
        assert_eq!(progress.state, WireState::Progress);
        let partial = destination.join(&start.file_name);
        assert_eq!(std::fs::read(&partial).unwrap(), bytes[..FILE_CHUNK_SIZE]);
        // Do not ACK the prefix: keep the source genuinely blocked on its actual
        // credit wait until the real receiver denial wakes this exact task.
        #[cfg(target_os = "linux")]
        assert_eq!(exact_source_fd_count(&source), 1);
        let other_bytes = b"independent upload survives first receiver refusal";
        let other_source = peer.source("other-upload.bin", other_bytes);
        let other_id = peer.upload(other_source.clone());
        let other_start = peer.next_message().parse_file_start().unwrap();
        assert_eq!(other_start.transfer_id, other_id);
        let other_destination = peer.scratch.join("other-upload-destination");
        let mut other_receiver = lumina_core::file_transfer::FileTransferReceiver::default();
        let other_accepted = other_receiver.start(&other_start, Some(&other_destination));
        assert_eq!(other_accepted.state, WireState::Accepted);
        // Authority rejection uses the same actual receiver cleanup seam as the
        // host's file-permission guard. No task or callback state is manufactured.
        let refused = receiver.reject(&id, start.total_bytes, WireFailure::PermissionDenied);
        assert_eq!(refused.state, WireState::Failed);
        assert_eq!(refused.error, Some(WireFailure::PermissionDenied));
        assert_eq!(
            (refused.bytes_received, refused.total_bytes),
            (FILE_CHUNK_SIZE as u64, bytes.len() as u64)
        );
        assert!(
            !partial.exists(),
            "receiver must remove its prefix before sending denial"
        );
        assert!(receiver.committed_file(&id).is_none());
        peer.replies
            .send(ControlMessage::file_transfer_response(&refused))
            .unwrap();
        let (terminal, mut observed) = watched_upload_terminal(&updates);
        assert_eq!(terminal.state, State::Failed);
        assert_eq!(terminal.error, Some(Failure::PermissionDenied));
        #[cfg(target_os = "linux")]
        {
            assert_eq!(exact_source_fd_count(&source), 0);
            assert_eq!(exact_source_fd_count(&other_source), 1);
        }
        assert!(!partial.exists());
        assert!(receiver.take_committed_file(&id).is_none());
        assert_eq!(
            std::fs::read(other_destination.join(&other_start.file_name)).unwrap(),
            Vec::<u8>::new(),
            "rejecting A must preserve B's already-admitted file"
        );
        assert_eq!(
            receiver.chunk(&id, FILE_CHUNK_SIZE as u64, true, &bytes[FILE_CHUNK_SIZE..]),
            refused
        );
        assert!(
            !partial.exists(),
            "late EOF must not recreate a denied prefix"
        );
        let pending_other = peer
            .owner
            .file_transfers()
            .unwrap()
            .into_iter()
            .find(|row| row.transfer_id == other_id)
            .unwrap();
        assert!(
            !pending_other.state.is_terminal(),
            "denying A must not retire B"
        );
        peer.replies
            .send(ControlMessage::file_transfer_response(&refused))
            .unwrap();
        let marker = "private-permission-denial-ordered-barrier";
        peer.replies
            .send(ControlMessage::chat(marker, true))
            .unwrap();
        assert_eq!(peer.received_chats.recv_timeout(DEADLINE).unwrap(), marker);
        peer.owner.send_chat(marker.into()).unwrap();
        let (control_seen, denied_chunks) = observe_upload_credit_wait(peer, &id, marker);
        assert!(control_seen);
        assert!(
            denied_chunks.is_empty(),
            "denied source must not resume credit or send EOF"
        );
        peer.replies
            .send(ControlMessage::file_transfer_response(&other_accepted))
            .unwrap();
        let completed = finish_credit_upload(peer, &mut other_receiver, Vec::new());
        assert_eq!(completed.transfer_id, other_id);
        assert_eq!(completed.state, WireState::Completed);
        let other = status(peer, &other_id, State::Completed);
        assert_eq!(other.bytes_transferred, other_bytes.len() as u64);
        assert_eq!(
            std::fs::read(other_destination.join(&other_start.file_name)).unwrap(),
            other_bytes
        );
        assert_eq!(std::fs::read(&source).unwrap(), bytes);
        let completed_marker = "private-other-upload-completed-barrier";
        peer.replies
            .send(ControlMessage::chat(completed_marker, true))
            .unwrap();
        assert_eq!(
            peer.received_chats.recv_timeout(DEADLINE).unwrap(),
            completed_marker
        );
        observed.extend(updates.try_iter());
        assert_stable_upload_denial(
            &observed,
            &id,
            Failure::PermissionDenied,
            FILE_CHUNK_SIZE as u64,
            bytes.len() as u64,
        );
        let rows = peer.owner.file_transfers().unwrap();
        assert_eq!(rows.iter().filter(|row| row.transfer_id == id).count(), 1);
        assert_eq!(
            rows.iter().find(|row| row.transfer_id == id).unwrap().state,
            State::Failed
        );
        assert!(!partial.exists());
        assert!(receiver.committed_file(&id).is_none());
    });
}

#[cfg(unix)]
mod folders;

// Actual ownership acceptance: no terminal result is asserted until the held
// snapshot, source worker, real encrypted peer, pump and endpoint drain are joined.
struct HeldUploadNotification {
    hold: Arc<crate::file_tasks::NotificationSnapshotHold>,
    producer: Option<std::thread::JoinHandle<()>>,
}
impl HeldUploadNotification {
    fn release_and_join(&mut self) -> bool {
        self.hold.release();
        self.producer
            .take()
            .is_some_and(|producer| producer.join().is_ok())
    }
}
impl Drop for HeldUploadNotification {
    fn drop(&mut self) {
        self.hold.release();
        if let Some(producer) = self.producer.take() {
            let _ = producer.join();
        }
    }
}
struct NotificationRetirement {
    disconnected: bool,
    peer_within_deadline: bool,
    peer_joined: bool,
    source_workers: usize,
    sources_joined: bool,
    pump_joined: bool,
    endpoint_drain_joined: bool,
    fixture_removed: bool,
}
fn with_joined_notification_peer<T>(
    exercise: impl FnOnce(&UploadPeer) -> T,
) -> (T, NotificationRetirement) {
    let mut peer = UploadPeer::new_with_notification_joins(true);
    let outcome = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| exercise(&peer)));
    let disconnected = peer.owner.disconnect().is_ok();
    peer.peer.abort();
    let (peer_within_deadline, peer_joined) = peer._runtime.block_on(async {
        let (within, joined) = match tokio::time::timeout(DEADLINE, &mut peer.peer).await {
            Ok(joined) => (true, joined),
            // Preserve the original 2s diagnostic gate, then still join the
            // exact owned task; expiration is never substituted for retirement.
            Err(_) => (false, (&mut peer.peer).await),
        };
        (
            within,
            joined.is_ok() || joined.is_err_and(|error| error.is_cancelled()),
        )
    });
    let joins = peer
        .notification_joins
        .as_ref()
        .expect("opt-in actual joins");
    let uploads: Vec<_> = joins.uploads.lock().drain(..).collect();
    let source_workers = uploads.len();
    let source_results: Vec<_> = uploads.into_iter().map(|worker| worker.join()).collect();
    let sources_joined = source_results.iter().all(Result::is_ok);
    let actual_pump = joins.pump.lock().take();
    let pump_joined = actual_pump.is_some_and(|pump| pump.join().is_ok());
    let actual_drain = joins.endpoint_drain.lock().take();
    let endpoint_drain_joined = actual_drain.is_some_and(|drain| drain.join().is_ok());
    let scratch = peer.scratch.clone();
    drop(peer);
    let retirement = NotificationRetirement {
        disconnected,
        peer_within_deadline,
        peer_joined,
        source_workers,
        sources_joined,
        pump_joined,
        endpoint_drain_joined,
        fixture_removed: !scratch.exists(),
    };
    match outcome {
        Ok(value) => (value, retirement),
        Err(original) => std::panic::resume_unwind(original),
    }
}

#[test]
fn held_actual_upload_snapshot_cannot_follow_genuine_receiver_denial() {
    use crate::types::{LuminaFileTransferFailure as Failure, LuminaFileTransferState as State};
    use lumina_core::control::{
        FileTransferFailure as WireFailure, FileTransferState as WireState,
    };
    struct Observations {
        id: String,
        start_id: String,
        total: u64,
        denial: lumina_core::control::FileTransferResponse,
        replay: lumina_core::control::FileTransferResponse,
        late_eof: lumina_core::control::FileTransferResponse,
        receiver_has_receipt: bool,
        producer_joined: bool,
        failed_attempt_returned: Option<crate::types::LuminaFileTransfer>,
        terminal: crate::types::LuminaFileTransfer,
        rows: Vec<crate::types::LuminaFileTransfer>,
        observed: Vec<crate::types::LuminaFileTransfer>,
        source_bytes: Vec<u8>,
        prior_bytes: Vec<u8>,
        destination_entries: usize,
        control_seen: bool,
        chunks: Vec<ControlMessage>,
        live_control_while_held: bool,
        #[cfg(target_os = "linux")]
        source_fds_at_terminal: usize,
    }
    let _serial = lock_engine_tests();
    let bytes = b"genuine encrypted denial preserves the owned source";
    let prior_bytes = b"already-owned destination bytes are never replaced";
    let (seen, retirement) = with_joined_notification_peer(|peer| {
        let source = peer.source("held-snapshot-refusal.bin", bytes);
        let id = peer.upload(source.clone());
        let start = peer.next_message().parse_file_start().unwrap();
        let (update_tx, updates) = mpsc::channel();
        *peer.snapshot_watch.lock() = Some((id.clone(), update_tx));
        let tasks = {
            let registry = ENGINE.lock();
            let lease = registry
                .session_by_generation(peer.owner.generation())
                .unwrap();
            registry
                .with_session(&lease, |state| state.file_tasks.clone())
                .unwrap()
        };
        let failed_return = tasks.watch_failed_notification_return_for_test(&id);
        let hold = tasks.hold_next_notification_snapshot_for_test(&id);
        let producer_tasks = tasks.clone();
        let mut held = HeldUploadNotification {
            hold,
            producer: Some(std::thread::spawn(move || producer_tasks.notify())),
        };
        if !held.hold.wait_until_entered(DEADLINE) {
            panic!("actual nonterminal snapshot was not captured within original 2s gate");
        }
        let destination = peer.scratch.join("held-denied-destination");
        std::fs::create_dir(&destination).unwrap();
        let prior = destination.join(&start.file_name);
        std::fs::write(&prior, prior_bytes).unwrap();
        let mut receiver = lumina_core::file_transfer::FileTransferReceiver::default();
        // Authentic exclusive creation denial, sent over the fixture's real
        // authenticated QUIC stream. No record, callback or enum is injected.
        let denial = receiver.start(&start, Some(&destination));
        let denial_started = std::time::Instant::now();
        peer.replies
            .send(ControlMessage::file_transfer_response(&denial))
            .unwrap();
        // Inspect the actual task while the older snapshot is held; callback
        // delivery is intentionally allowed to coalesce behind that one owner.
        let terminal = status(peer, &id, State::Failed);
        // The same original 2s denial budget ends at send time + DEADLINE.
        // Original delivery must return from its genuine Failed callback; the
        // successor returns from the coalesced attempt behind the held lane.
        let remaining = DEADLINE.saturating_sub(denial_started.elapsed());
        let failed_attempt_returned = failed_return.recv_timeout(remaining).ok();
        #[cfg(target_os = "linux")]
        let source_fds_at_terminal = exact_source_fd_count(&source);
        let live_marker = "private-held-denial-live-control";
        peer.replies
            .send(ControlMessage::chat(live_marker, true))
            .unwrap();
        let live_control_while_held = peer
            .received_chats
            .recv_timeout(DEADLINE)
            .is_ok_and(|text| text == live_marker);
        let mut observed: Vec<_> = updates.try_iter().collect();
        // Original concurrent implementation now releases Pending *after* the
        // authentic Failed callback. The serialized successor releases Pending
        // only if changed, then drains the authentic Failed snapshot.
        let producer_joined = held.release_and_join();
        observed.extend(updates.try_iter());
        if !observed.iter().any(|row| row.state.is_terminal()) {
            let (_, tail) = watched_upload_terminal(&updates);
            observed.extend(tail);
        }
        let replay = receiver.start(&start, Some(&destination));
        let late_eof = receiver.chunk(&id, 0, true, bytes);
        let receiver_has_receipt = receiver.take_committed_file(&id).is_some();
        peer.replies
            .send(ControlMessage::file_transfer_response(&denial))
            .unwrap();
        let barrier = "private-held-denial-final-barrier";
        peer.replies
            .send(ControlMessage::chat(barrier, true))
            .unwrap();
        let barrier_seen = peer
            .received_chats
            .recv_timeout(DEADLINE)
            .is_ok_and(|text| text == barrier);
        observed.extend(updates.try_iter());
        let rows = peer
            .owner
            .file_transfers()
            .unwrap()
            .into_iter()
            .filter(|row| row.transfer_id == id)
            .collect();
        peer.owner.send_chat(barrier.into()).unwrap();
        let (control_seen, chunks) = observe_upload_credit_wait(peer, &id, barrier);
        let seen = Observations {
            id,
            start_id: start.transfer_id,
            total: start.total_bytes,
            denial,
            replay,
            late_eof,
            receiver_has_receipt,
            producer_joined,
            failed_attempt_returned,
            terminal,
            rows,
            observed,
            source_bytes: std::fs::read(&source).unwrap(),
            prior_bytes: std::fs::read(&prior).unwrap(),
            destination_entries: std::fs::read_dir(&destination).unwrap().count(),
            control_seen: control_seen && barrier_seen,
            chunks,
            live_control_while_held,
            #[cfg(target_os = "linux")]
            source_fds_at_terminal,
        };
        drop(receiver);
        drop(tasks);
        seen
    });
    // All genuine resource owners, including the source, are retired above.
    assert!(retirement.disconnected && retirement.peer_within_deadline && retirement.peer_joined);
    assert_eq!(retirement.source_workers, 1);
    assert!(
        retirement.sources_joined && retirement.pump_joined && retirement.endpoint_drain_joined
    );
    assert!(retirement.fixture_removed);
    assert!(seen.producer_joined);
    let returned = seen.failed_attempt_returned.as_ref().expect(
        "genuine Failed notification attempt must return before releasing old snapshot, within original 2s",
    );
    assert_eq!(returned.transfer_id, seen.id);
    assert_eq!(returned.state, State::Failed);
    assert_eq!(returned.error, Some(Failure::DestinationExists));
    assert_eq!(
        (returned.bytes_transferred, returned.total_bytes),
        (0, bytes.len() as u64)
    );
    assert!(returned.received_file_token.is_none());
    assert!(!returned.can_cancel);
    assert_eq!(seen.start_id, seen.id);
    assert_eq!(seen.total, bytes.len() as u64);
    assert_eq!(seen.denial.state, WireState::Failed);
    assert_eq!(seen.denial.error, Some(WireFailure::DestinationExists));
    assert_eq!(
        (seen.denial.bytes_received, seen.denial.total_bytes),
        (0, bytes.len() as u64)
    );
    assert_eq!(seen.replay, seen.denial);
    assert_eq!(seen.late_eof, seen.denial);
    assert!(!seen.receiver_has_receipt);
    assert_eq!(seen.source_bytes, bytes);
    assert_eq!(seen.prior_bytes, prior_bytes);
    assert_eq!(seen.destination_entries, 1);
    assert!(seen.live_control_while_held && seen.control_seen);
    assert!(
        seen.chunks.is_empty(),
        "real denied upload must send no payload or EOF"
    );
    assert_eq!(seen.terminal.state, State::Failed);
    assert_eq!(seen.terminal.error, Some(Failure::DestinationExists));
    #[cfg(target_os = "linux")]
    assert_eq!(
        seen.source_fds_at_terminal, 0,
        "source closes before the actual terminal record"
    );
    assert_eq!(seen.rows.len(), 1);
    assert_eq!(seen.rows[0].state, State::Failed);
    assert_eq!(seen.rows[0].error, Some(Failure::DestinationExists));
    assert!(seen.rows[0].received_file_token.is_none());
    // Keep the original assertion unchanged: repeated terminal snapshots are
    // permitted, but no active snapshot may follow the genuine denied outcome.
    assert_stable_upload_denial(
        &seen.observed,
        &seen.id,
        Failure::DestinationExists,
        0,
        bytes.len() as u64,
    );
}
