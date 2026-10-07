//! Actual file/read ownership and real authenticated QUIC controls; no OS input/capture.
use super::*;
use crate::quic::{ControlStream, QuicClient, QuicConfig, QuicServer};
use std::io::Read;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Condvar, Mutex as StdMutex};

const WIRE_BOUND: Duration = Duration::from_secs(3);
const HELD_OBSERVATION: Duration = Duration::from_millis(200);
static NEXT_READ_FIXTURE: AtomicU64 = AtomicU64::new(0);

struct Directory(PathBuf);
impl Directory {
    fn new() -> Self {
        let path =
            PathBuf::from(std::env::var_os("HOME").expect("owned home fixture")).join(format!(
                ".lumina-download-read-{}-{}",
                std::process::id(),
                NEXT_READ_FIXTURE.fetch_add(1, Ordering::Relaxed)
            ));
        std::fs::create_dir(&path).unwrap();
        Self(path)
    }
}
impl Drop for Directory {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}
#[derive(Default)]
struct ReadState {
    entered: bool,
    released: bool,
    timed_out: bool,
    dropped: bool,
    actual_bytes: Vec<u8>,
}
#[derive(Default)]
struct ReadGate {
    state: StdMutex<ReadState>,
    changed: Condvar,
}
impl ReadGate {
    fn release(&self) {
        self.state.lock().unwrap().released = true;
        self.changed.notify_all();
    }
    fn wait_entered(&self) {
        let state = self.state.lock().unwrap();
        let (state, timeout) = self
            .changed
            .wait_timeout_while(state, Duration::from_secs(2), |state| !state.entered)
            .unwrap();
        assert!(
            !timeout.timed_out() && state.entered,
            "actual file Read boundary must enter"
        );
    }
    fn held(&self) -> bool {
        let state = self.state.lock().unwrap();
        state.entered && !state.released
    }
    fn dropped(&self) -> bool {
        self.state.lock().unwrap().dropped
    }
}
struct HeldRealFile {
    file: std::fs::File,
    gate: Arc<ReadGate>,
    first: bool,
}
impl Read for HeldRealFile {
    fn read(&mut self, bytes: &mut [u8]) -> std::io::Result<usize> {
        // The bytes and descriptor are real. Hold completion inside this Read
        // invocation, after the actual OS read; this is not a fake data source.
        let count = self.file.read(bytes)?;
        if self.first {
            self.first = false;
            let mut state = self.gate.state.lock().unwrap();
            state.actual_bytes = bytes[..count].to_vec();
            state.entered = true;
            self.gate.changed.notify_all();
            let (mut state, timeout) = self
                .gate
                .changed
                .wait_timeout_while(state, Duration::from_secs(2), |state| !state.released)
                .unwrap();
            if timeout.timed_out() && !state.released {
                state.timed_out = true;
                state.released = true;
                self.gate.changed.notify_all();
            }
        }
        Ok(count)
    }
}
impl Drop for HeldRealFile {
    fn drop(&mut self) {
        self.gate.state.lock().unwrap().dropped = true;
        self.gate.changed.notify_all();
    }
}
#[derive(Debug)]
struct Outcome {
    accepted_while_held: bool,
    empty_upload_completed: bool,
    cancelled_while_held: bool,
    source_dropped_at_cancel: bool,
    cancel_state: State,
}
async fn response(control: &mut ControlStream, id: &str) -> Response {
    tokio::time::timeout(WIRE_BOUND, async {
        loop {
            let record = control.recv_message().await.unwrap();
            if let Ok(response) = record.parse_file_transfer_response() {
                if response.transfer_id == id {
                    break response;
                }
            } else {
                // A real FILE_START may already be on the same writer. The
                // download never receives Accepted, so no data may follow it.
                assert!(
                    record.parse_file_start().is_ok(),
                    "unexpected real control record"
                );
            }
        }
    })
    .await
    .expect("actual authenticated file response")
}
async fn peer_case(
    mut control: ControlStream,
    gate: Arc<ReadGate>,
    destination: PathBuf,
    check_responsiveness: bool,
) -> Outcome {
    gate.wait_entered();
    let mut accepted_while_held = false;
    let mut empty_upload_completed = false;
    if check_responsiveness {
        control
            .send_message(&ControlMessage::file_start(&FileStartPayload {
                transfer_id: "independent-empty-upload".into(),
                file_name: "control-empty.bin".into(),
                total_bytes: 0,
                direction: "UPLOAD".into(),
                remote_path: Some(destination.to_string_lossy().into_owned()),
            }))
            .await
            .unwrap();
        let accepted = match tokio::time::timeout(
            HELD_OBSERVATION,
            response(&mut control, "independent-empty-upload"),
        )
        .await
        {
            Ok(accepted) => {
                accepted_while_held = gate.held();
                accepted
            }
            Err(_) => {
                gate.release();
                response(&mut control, "independent-empty-upload").await
            }
        };
        assert_eq!(
            accepted.state,
            State::Accepted,
            "actual receiver admission prerequisite"
        );
        control
            .send_message(&ControlMessage::file_chunk(
                "independent-empty-upload",
                0,
                &[],
                true,
            ))
            .await
            .unwrap();
        let completed = response(&mut control, "independent-empty-upload").await;
        assert_eq!(
            completed.state,
            State::Completed,
            "real empty receiver must commit"
        );
        empty_upload_completed = true;
    }
    control
        .send_message(&ControlMessage::file_transfer_cancel(
            "held-download".into(),
        ))
        .await
        .unwrap();
    let early = tokio::time::timeout(HELD_OBSERVATION, response(&mut control, "held-download"))
        .await
        .ok();
    let cancelled_while_held = early.is_some() && gate.held();
    let early_source_dropped = early.as_ref().map(|_| gate.dropped());
    gate.release();
    let cancelled = match early {
        Some(response) => response,
        None => response(&mut control, "held-download").await,
    };
    Outcome {
        accepted_while_held,
        empty_upload_completed,
        cancelled_while_held,
        source_dropped_at_cancel: early_source_dropped.unwrap_or_else(|| gate.dropped()),
        cancel_state: cancelled.state,
    }
}
async fn held_read_case(check_responsiveness: bool) -> Outcome {
    let source = Directory::new();
    let destination = Directory::new();
    let bytes = vec![0x53; FILE_CHUNK_SIZE * 2 + 13];
    let path = source.0.join("actual-source.bin");
    std::fs::write(&path, &bytes).unwrap();
    let gate = Arc::new(ReadGate::default());
    let server = QuicServer::new(QuicConfig {
        bind_addr: "127.0.0.1:0".parse().unwrap(),
        ..QuicConfig::default()
    })
    .unwrap();
    let address = server.local_addr().unwrap();
    let identity = server.identity().clone();
    let peer_gate = gate.clone();
    let peer_destination = destination.0.clone();
    let (done_tx, mut done) = tokio::sync::oneshot::channel();
    // Quinn's peer driver is independent of the single host Tokio thread. The
    // old synchronous read cannot stall the observer's wire deadline/release.
    let peer = std::thread::spawn(move || {
        let observed = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            tokio::runtime::Builder::new_current_thread()
                .enable_all()
                .build()
                .unwrap()
                .block_on(async {
                    let client =
                        QuicClient::new(QuicConfig::client_for(address), &identity).unwrap();
                    let connection = client.connect(address).await.unwrap();
                    let mut control = connection.open_control_stream().await.unwrap();
                    crate::client_handshake(&mut control, b"download-read-fixture")
                        .await
                        .unwrap();
                    crate::session_intent::client_versioned(&mut control, false)
                        .await
                        .unwrap();
                    let outcome = peer_case(
                        control,
                        peer_gate.clone(),
                        peer_destination,
                        check_responsiveness,
                    )
                    .await;
                    connection.close(0, b"owned download fixture done");
                    outcome
                })
        }));
        peer_gate.release();
        let _ = done_tx.send(observed);
    });
    let connection = tokio::time::timeout(WIRE_BOUND, server.accept())
        .await
        .unwrap()
        .unwrap();
    let mut control = tokio::time::timeout(WIRE_BOUND, connection.accept_control_stream())
        .await
        .unwrap()
        .unwrap();
    crate::server_handshake(&mut control, b"download-read-fixture")
        .await
        .unwrap();
    crate::session_intent::server_with_media_policy(&mut control, false)
        .await
        .unwrap();
    assert!(connection.file_transfer_status_enabled());
    let active = Arc::new(AtomicBool::new(true));
    let admitted = active.clone();
    let mut files =
        FileTransferSession::new(FileTransferSender::Quic(control.split_sender()), true)
            .with_admission_guard(Arc::new(move || admitted.load(Ordering::Acquire)));
    let completed = Arc::new(Mutex::new(Vec::new()));
    let audited = completed.clone();
    files = files.with_completion_callback(Arc::new(move |direction, name, total| {
        audited
            .lock()
            .push((direction.to_owned(), name.to_owned(), total));
    }));
    files.spawn_download(
        "held-download".into(),
        (
            Box::new(HeldRealFile {
                file: std::fs::File::open(&path).unwrap(),
                gate: gate.clone(),
                first: true,
            }),
            "actual-source.bin".into(),
            bytes.len() as u64,
        ),
        None,
    );
    let mut actor = FileTransferActor::new(files);
    let observed = loop {
        tokio::select! {
            observed = &mut done => break observed,
            record = control.recv_message() => {
                match record {
                    Ok(record) => { assert!(actor.try_submit(&record, true).unwrap()); }
                    Err(_) => break done.await,
                }
            }
        }
    };
    // All actual read, source ownership, file actors and peer threads retire
    // before any product assertion. Missing wire/gate/setup is not a RED.
    gate.release();
    active.store(false, Ordering::Release);
    actor.shutdown().await.unwrap();
    connection.close(0, b"owned download fixture retired");
    drop(control);
    drop(connection);
    drop(server);
    peer.join().unwrap();
    let outcome = observed
        .expect("owned peer returned")
        .expect("actual peer fixture succeeded");
    let state = gate.state.lock().unwrap();
    assert!(
        !state.timed_out,
        "independent read gate must be released by actual peer"
    );
    assert!(state.dropped, "real source descriptor owner must retire");
    assert_eq!(
        state.actual_bytes,
        bytes[..FILE_CHUNK_SIZE],
        "underlying file produced real bytes"
    );
    drop(state);
    assert_eq!(std::fs::read(&path).unwrap(), bytes);
    let audits = completed.lock().clone();
    assert!(
        !audits
            .iter()
            .any(|(direction, _, _)| direction == "download"),
        "a cancelled/unaccepted download must not publish completion audit"
    );
    if check_responsiveness {
        assert!(destination.0.join("control-empty.bin").is_file());
        assert_eq!(
            std::fs::metadata(destination.0.join("control-empty.bin"))
                .unwrap()
                .len(),
            0
        );
    }
    drop(actor);
    drop(source);
    drop(destination);
    eprintln!("held_real_download outcome={outcome:?}");
    outcome
}
#[tokio::test(flavor = "current_thread")]
async fn actual_held_download_read_allows_authenticated_receiver_ack_on_single_runtime() {
    let outcome = held_read_case(true).await;
    assert!(
        outcome.accepted_while_held,
        "actual authenticated receiver ACK must arrive before the real source Read returns"
    );
    assert!(outcome.empty_upload_completed);
    assert!(!outcome.cancelled_while_held);
    assert!(outcome.source_dropped_at_cancel);
    assert_eq!(outcome.cancel_state, State::Cancelled);
}
#[tokio::test(flavor = "current_thread")]
async fn actual_download_cancel_ack_follows_real_read_join_and_source_close() {
    let outcome = held_read_case(false).await;
    assert!(
        !outcome.cancelled_while_held,
        "spawn_blocking abort is not read retirement: Cancelled must wait for actual source join"
    );
    assert!(outcome.source_dropped_at_cancel);
    assert_eq!(outcome.cancel_state, State::Cancelled);
}

include!("download_identity_tests.rs");
