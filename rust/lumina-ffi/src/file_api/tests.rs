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
struct Progress {
    sender: mpsc::Sender<(String, u64, u64)>,
    terminal_watch: TerminalWatch,
}

impl FileTransferCallback for Progress {
    fn on_transfers_changed(&self, transfers: Vec<crate::types::LuminaFileTransfer>) {
        for transfer in transfers {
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

struct UploadPeer {
    owner: Arc<NativeViewerSession>,
    _runtime: Arc<tokio::runtime::Runtime>,
    received: mpsc::Receiver<ControlMessage>,
    replies: tokio::sync::mpsc::UnboundedSender<ControlMessage>,
    progress: mpsc::Receiver<(String, u64, u64)>,
    terminal_watch: TerminalWatch,
    peer: tokio::task::JoinHandle<()>,
    close_control: tokio::sync::mpsc::UnboundedSender<()>,
    closed_control: mpsc::Receiver<bool>,
    scratch: PathBuf,
}

impl UploadPeer {
    fn new() -> Self {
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
                })
                .unwrap();
        }
        let (progress_tx, progress) = mpsc::channel();
        let terminal_watch: TerminalWatch = Arc::new(parking_lot::Mutex::new(None));
        owner
            .start_control_pump(
                Box::new(Noop),
                Box::new(Progress {
                    sender: progress_tx,
                    terminal_watch: terminal_watch.clone(),
                }),
                Box::new(Noop),
                Box::new(Noop),
                Box::new(Noop),
            )
            .unwrap();
        Self {
            owner,
            _runtime: runtime,
            received,
            replies,
            progress,
            terminal_watch,
            peer,
            close_control,
            closed_control,
            scratch,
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
    let path = register_incoming_transfer_to(&start, Some(&destination)).unwrap();

    let chunk = peer.next_message();
    assert_eq!(chunk.kind, MSG_FILE_CHUNK);
    let (chunk_id, offset, eof, data) = chunk.parse_file_chunk().unwrap();
    assert_eq!(chunk_id, id);
    assert_eq!(offset, 0);
    assert!(eof, "Even an empty upload needs a terminal EOF record");
    assert!(data.is_empty());
    assert_eq!(write_incoming_chunk(&id, offset, &data).unwrap(), 0);
    assert_eq!(finish_transfer(&id), Some(path.clone()));
    assert_eq!(std::fs::read(path).unwrap(), Vec::<u8>::new());
    peer.replies
        .send(ControlMessage::file_transfer_response(
            &lumina_core::control::FileTransferResponse {
                transfer_id: id.clone(),
                bytes_received: 0,
                total_bytes: 0,
                state: lumina_core::control::FileTransferState::Completed,
                error: None,
            },
        ))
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
    assert_eq!(start.parse_file_start().unwrap().transfer_id, id);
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
    peer.replies
        .send(ControlMessage::file_transfer_response(
            &lumina_core::control::FileTransferResponse {
                transfer_id: id.clone(),
                bytes_received: bytes.len() as u64,
                total_bytes: bytes.len() as u64,
                state: lumina_core::control::FileTransferState::Progress,
                error: None,
            },
        ))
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
    assert_eq!(
        receiver.start(&start, Some(&destination)).state,
        lumina_core::control::FileTransferState::Accepted
    );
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
    peer.next_message();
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
    lumina_core::file_transfer::set_incoming_directory(&destination).unwrap();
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
    assert!(!existed_at_public_failure,
        "partial existed at actual first Failed/TimedOut callback; late receiver state={:?}, file exists after EOF={exists_after_late_eof}", late.state);
    assert!(removed_at_terminal,
        "actual timeout retained partial; late receiver state={:?}, file exists after EOF={exists_after_late_eof}", late.state);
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
        assert_ne!(actual.state, State::Failed,
            "valid owned receiver progress failed at byte {}, elapsed {:?}, error {:?}, actual control kind {}",
            index + 1, started.elapsed(), actual.error, message.kind);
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
    assert_eq!(before_start.state, State::Cancelled,
        "silent peer must not delay local cancellation; late START={:?}, EOF={:?}, final state={:?}",
        late_start.state, late_eof.state, after_eof.state);
    assert!(!before_start.can_cancel);
    assert!(late_start.is_terminal());
    assert_ne!(late_start.state, WireState::Completed);
    assert!(late_eof.is_terminal());
    assert_ne!(late_eof.state, WireState::Completed);
    assert_eq!(after_eof.state, State::Cancelled);
    assert!(!destination.path.join(format!("{id}_late.txt")).exists());
}
