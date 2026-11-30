//! Actual authenticated QUIC records exercise the unchanged five-second FFI
//! deadline. No native callbacks, input injection, or shortened product timers.
use super::{CONTROL_SEND_TIMEOUT, send_control_message};
use crate::errors::LuminaFfiError;
use lumina_core::control::{ControlMessage, MSG_CHAT, MSG_INPUT};
use lumina_core::error::{LuminaError, Result};
use lumina_crypto::{Decryptor, Encryptor, MIN_RECORD_LEN};
use lumina_transport::handshake::HandshakeIo;
use lumina_transport::quic::{ControlSendHalf, QuicClient, QuicConfig, QuicConnection, QuicServer};
use std::future::Future;
use std::pin::Pin;
use std::sync::{Arc, mpsc};
use std::time::{Duration, Instant};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::sync::oneshot;

const PAYLOAD_BYTES: usize = 1536 * 1024;
const MAX_RECORD_BYTES: usize = lumina_core::control::MAX_CONTROL_PAYLOAD_BYTES + MIN_RECORD_LEN;
const ADMISSION_WAIT: Duration = Duration::from_millis(2400);

struct Peer {
    send: Box<dyn AsyncWrite + Unpin + Send>,
    receive: Box<dyn AsyncRead + Unpin + Send>,
    seal: Option<Encryptor>,
    open: Option<Decryptor>,
}

impl Peer {
    async fn encrypted_length(&mut self) -> Result<usize> {
        if self.open.is_none() {
            return Err(LuminaError::Auth("fixture did not authenticate".into()));
        }
        let mut prefix = [0; 4];
        self.receive.read_exact(&mut prefix).await?;
        let length = u32::from_le_bytes(prefix) as usize;
        if length > MAX_RECORD_BYTES {
            return Err(LuminaError::Transport("fixture record bound".into()));
        }
        Ok(length)
    }

    async fn encrypted_body(&mut self, length: usize) -> Result<ControlMessage> {
        let mut body = vec![0; length];
        self.receive.read_exact(&mut body).await?;
        let open = self
            .open
            .as_mut()
            .ok_or_else(|| LuminaError::Auth("fixture did not authenticate".into()))?;
        ControlMessage::decode(&open.decrypt_packet(&body)?)
    }
}

impl HandshakeIo for Peer {
    fn send_msg<'a>(
        &'a mut self,
        message: &'a ControlMessage,
    ) -> Pin<Box<dyn Future<Output = Result<()>> + Send + 'a>> {
        Box::pin(async move {
            let encoded = message.encode();
            if let Some(seal) = &mut self.seal {
                let ciphertext = seal.encrypt(&encoded)?;
                self.send
                    .write_all(&(ciphertext.len() as u32).to_le_bytes())
                    .await?;
                self.send.write_all(&ciphertext).await?;
            } else {
                self.send.write_all(&encoded).await?;
            }
            Ok(())
        })
    }

    fn recv_msg<'a>(
        &'a mut self,
    ) -> Pin<Box<dyn Future<Output = Result<ControlMessage>> + Send + 'a>> {
        Box::pin(async move {
            if self.open.is_some() {
                let length = self.encrypted_length().await?;
                return self.encrypted_body(length).await;
            }
            let mut header = [0; 9];
            self.receive.read_exact(&mut header).await?;
            let length = u32::from_le_bytes(header[5..9].try_into().unwrap()) as usize;
            if length > lumina_core::control::MAX_CONTROL_PAYLOAD_BYTES {
                return Err(LuminaError::Transport(
                    "fixture handshake record bound".into(),
                ));
            }
            let mut encoded = vec![0; 9 + length];
            encoded[..9].copy_from_slice(&header);
            self.receive.read_exact(&mut encoded[9..]).await?;
            ControlMessage::decode(&encoded)
        })
    }

    fn enable_control_crypto(&mut self, send: &[u8; 32], receive: &[u8; 32]) -> Result<()> {
        self.seal = Some(Encryptor::new(send));
        self.open = Some(Decryptor::new(receive));
        Ok(())
    }
}

#[derive(Debug)]
enum Observation {
    Partial {
        first_committed: bool,
        second_length: usize,
        read_error: Option<std::io::ErrorKind>,
        trailing_bytes: usize,
    },
    Messages(Vec<ControlMessage>),
}

struct Fixture {
    runtime: Arc<tokio::runtime::Runtime>,
    connection: QuicConnection,
    writer: Option<Arc<tokio::sync::Mutex<ControlSendHalf>>>,
    peer: Option<tokio::task::JoinHandle<()>>,
    retired: Option<oneshot::Sender<()>>,
    result: mpsc::Receiver<(Result<Observation>, bool)>,
    workers: Vec<std::thread::JoinHandle<()>>,
}

impl Fixture {
    fn new<F, Fut>(script: F) -> Self
    where
        F: FnOnce(Peer) -> Fut + Send + 'static,
        Fut: Future<Output = Result<Observation>> + Send + 'static,
    {
        let runtime = Arc::new(
            tokio::runtime::Builder::new_multi_thread()
                .worker_threads(2)
                .enable_all()
                .build()
                .unwrap(),
        );
        let server = {
            let _entered = runtime.enter();
            QuicServer::new(QuicConfig {
                bind_addr: "127.0.0.1:0".parse().unwrap(),
                ..QuicConfig::default()
            })
            .unwrap()
        };
        let address = server.local_addr().unwrap();
        let identity = server.identity().clone();
        let (result_tx, result) = mpsc::channel();
        let (retired, retired_rx) = oneshot::channel();
        let peer = runtime.spawn(async move {
            let run = async {
                let connection = server.accept().await?;
                let (send, receive) = connection.accept_bi_stream().await?;
                let mut peer = Peer {
                    send: Box::new(send),
                    receive: Box::new(receive),
                    seal: None,
                    open: None,
                };
                lumina_transport::handshake::server_handshake_io(
                    &mut peer,
                    b"outer-deadline-fixture-credential",
                )
                .await?;
                let observed = script(peer).await;
                let _ = result_tx.send((observed, connection.is_closed()));
                let _ = retired_rx.await;
                Ok::<_, LuminaError>(())
            };
            if let Err(error) = run.await {
                let _ = result_tx.send((Err(error), false));
            }
            drop(server);
        });
        let (connection, writer) = runtime.block_on(async {
            let client = QuicClient::new(QuicConfig::client_for(address), &identity).unwrap();
            let connection = client.connect(address).await.unwrap();
            let mut stream = connection.open_control_stream().await.unwrap();
            lumina_transport::client_handshake(&mut stream, b"outer-deadline-fixture-credential")
                .await
                .unwrap();
            // Default peer credit is1.25MiB in the pinned Quinn0.11.19. The
            // 1.5MiB record exceeds it, while this send buffer also stays bounded.
            // Keep wire backpressure while leaving enough drain capacity for
            // the first record to finish after its peer is released. A 32 KiB
            // buffer makes that setup race the product's 3-second inner send
            // deadline on busy CI machines, before the deadline under test.
            connection.set_send_buffer_limit(128 * 1024);
            let (writer, _) = stream.into_split().unwrap();
            (connection, Arc::new(tokio::sync::Mutex::new(writer)))
        });
        Self {
            runtime,
            connection,
            writer: Some(writer),
            peer: Some(peer),
            retired: Some(retired),
            result,
            workers: Vec::new(),
        }
    }

    fn send(
        &mut self,
        message: ControlMessage,
    ) -> (
        mpsc::Receiver<Instant>,
        mpsc::Receiver<Result<(), LuminaFfiError>>,
    ) {
        let runtime = self.runtime.clone();
        let writer = self.writer.as_ref().unwrap().clone();
        let (start_tx, start) = mpsc::channel();
        let (result_tx, result) = mpsc::channel();
        self.workers.push(std::thread::spawn(move || {
            let _ = start_tx.send(Instant::now());
            let _ = result_tx.send(send_control_message(&runtime, &writer, message));
        }));
        (start, result)
    }
}

impl Drop for Fixture {
    fn drop(&mut self) {
        // Also covers setup/assertion unwinding. Close only this fixture;
        // production bounded sends then settle before each thread is joined.
        self.writer.take();
        self.connection.close(0, b"owned deadline fixture retired");
        self.retired.take();
        if let Some(peer) = self.peer.take() {
            peer.abort();
            let _ = self
                .runtime
                .block_on(async { tokio::time::timeout(Duration::from_secs(2), peer).await });
        }
        for worker in self.workers.drain(..) {
            let _ = worker.join();
        }
    }
}

fn bulk() -> ControlMessage {
    ControlMessage {
        kind: MSG_CHAT,
        payload: vec![0x5a; PAYLOAD_BYTES],
    }
}

#[test]
fn control_deadline_after_real_admission_resets_actual_partial_record() {
    let (first_prefix_tx, first_prefix_rx) = mpsc::channel();
    let (second_prefix_tx, second_prefix_rx) = mpsc::channel();
    let (release_first, release_first_rx) = oneshot::channel();
    let (release_second, release_second_rx) = oneshot::channel();
    let mut fixture = Fixture::new(move |mut peer| async move {
        let first_length = peer.encrypted_length().await?;
        let _ = first_prefix_tx.send(first_length);
        release_first_rx
            .await
            .map_err(|_| LuminaError::Other("fixture first release".into()))?;
        let first = peer.encrypted_body(first_length).await?;
        let first_committed = first.kind == MSG_CHAT && first.payload == vec![0x5a; PAYLOAD_BYTES];
        let second_length = peer.encrypted_length().await?;
        let _ = second_prefix_tx.send(second_length);
        release_second_rx
            .await
            .map_err(|_| LuminaError::Other("fixture second release".into()))?;
        let mut trailing = Vec::new();
        let read = (&mut peer.receive)
            .take((MAX_RECORD_BYTES + 1) as u64)
            .read_to_end(&mut trailing)
            .await;
        Ok(Observation::Partial {
            first_committed,
            second_length,
            read_error: read.err().map(|error| error.kind()),
            trailing_bytes: trailing.len(),
        })
    });
    let (_, first_send) = fixture.send(bulk());
    let first_length = first_prefix_rx
        .recv_timeout(Duration::from_secs(2))
        .expect("setup: actual first encrypted record prefix");
    let (second_start, second_send) = fixture.send(bulk());
    let second_started = second_start
        .recv_timeout(Duration::from_secs(1))
        .expect("setup: second production sender started");
    fixture
        .runtime
        .block_on(async { tokio::time::sleep(ADMISSION_WAIT).await });
    let _ = release_first.send(());
    let first_result = first_send
        .recv_timeout(Duration::from_secs(2))
        .expect("setup: first actual bulk send completion");
    assert!(
        first_result.is_ok(),
        "First wire record failed before second admission: {first_result:?}"
    );
    let second_length = second_prefix_rx
        .recv_timeout(Duration::from_secs(2))
        .expect("setup: second actual encrypted record prefix after admission");
    let second_result = second_send
        .recv_timeout(Duration::from_secs(5))
        .expect("setup: unchanged outer deadline must settle");
    let second_elapsed = second_started.elapsed();
    let (_, third_send) = fixture.send(ControlMessage::input("{\"type\":\"key\",\"down\":false}"));
    let _ = release_second.send(());
    let third_result = third_send
        .recv_timeout(Duration::from_secs(4))
        .expect("setup: actual next record write must settle after peer resumes");
    for worker in fixture.workers.drain(..) {
        worker
            .join()
            .expect("setup: every observed sender must retire");
    }
    // A normal dropped SendStream produces FIN on old code; a corrected
    // deadline produces RESET. Keep connection/reactors alive for this read.
    fixture.writer.take();
    let (observed, connection_closed) = fixture
        .result
        .recv_timeout(Duration::from_secs(3))
        .expect("setup: actual peer end-of-stream observation");
    drop(fixture);
    let observed = observed.expect("setup: actual authentication/record peer");
    let Observation::Partial {
        first_committed,
        second_length: observed_length,
        read_error,
        trailing_bytes,
    } = observed
    else {
        panic!("setup: wrong peer script")
    };
    println!(
        "deadline_wire first_committed={first_committed} first_bytes={first_length} second_bytes={second_length} elapsed_ms={} trailing_bytes={trailing_bytes} connection_closed={connection_closed} next_write_ok={}",
        second_elapsed.as_millis(),
        third_result.is_ok()
    );
    // These are setup/causal witnesses, not substitutes for the reset assertion.
    assert!(
        first_result.is_ok() && first_committed,
        "setup: earlier real record must complete before its own3s deadline"
    );
    assert!(
        first_length > 1_250_000 && second_length > 1_250_000,
        "setup: records must exceed actual pinned peer per-stream credit"
    );
    assert_eq!(observed_length, second_length);
    assert!(
        matches!(second_result, Err(LuminaFfiError::Timeout(_))),
        "setup: original absolute5s outer timeout must interrupt this record"
    );
    assert!(
        second_elapsed >= CONTROL_SEND_TIMEOUT,
        "setup: no shortened product deadline"
    );
    assert!(
        !connection_closed,
        "setup: only stream reset is admissible, not a fabricated connection close"
    );
    assert!(
        third_result.is_err(),
        "a control record cancelled after admission must never accept another envelope"
    );
    assert_eq!(
        read_error,
        Some(std::io::ErrorKind::ConnectionReset),
        "actual peer must observe RESET after cancelled partial record, not a truncated FIN"
    );
}

#[test]
fn control_admission_timeout_preserves_the_unrelated_live_writer() {
    let mut fixture = Fixture::new(move |mut peer| async move {
        Ok(Observation::Messages(vec![peer.recv_msg().await?]))
    });
    let writer = fixture.writer.as_ref().unwrap().clone();
    let mut held = fixture.runtime.block_on(writer.lock());
    let (_, blocked) = fixture.send(ControlMessage::input("held-behind-another-writer"));
    let blocked_result = blocked
        .recv_timeout(Duration::from_secs(7))
        .expect("setup: original admission-only deadline must settle");
    let expected = ControlMessage::input("existing-owner-key-release");
    let successful = fixture.runtime.block_on(held.send_message(&expected));
    drop(held);
    drop(writer);
    let (observed, connection_closed) = fixture
        .result
        .recv_timeout(Duration::from_secs(2))
        .expect("setup: same authenticated live writer delivers its next complete record");
    drop(fixture);
    assert!(matches!(blocked_result, Err(LuminaFfiError::Timeout(_))));
    assert!(
        successful.is_ok(),
        "admission-only timeout must not reset someone else's live record writer"
    );
    assert!(!connection_closed);
    let Observation::Messages(messages) = observed.unwrap() else {
        panic!("wrong peer script")
    };
    assert_eq!(messages.len(), 1);
    assert_eq!(messages[0].kind, expected.kind);
    assert_eq!(messages[0].payload, expected.payload);
}

#[test]
fn complete_control_records_keep_reliable_transition_order() {
    let mut fixture = Fixture::new(move |mut peer| async move {
        let mut messages = Vec::new();
        for _ in 0..3 {
            messages.push(peer.recv_msg().await?);
        }
        Ok(Observation::Messages(messages))
    });
    let messages = [
        ControlMessage::input("key-down"),
        ControlMessage::input("key-up"),
        ControlMessage::input("button-up"),
    ];
    let mut sent = Vec::new();
    for message in &messages {
        let (_, result) = fixture.send(message.clone());
        sent.push(
            result
                .recv_timeout(Duration::from_secs(2))
                .expect("ordinary complete send"),
        );
    }
    let (observed, connection_closed) = fixture
        .result
        .recv_timeout(Duration::from_secs(2))
        .expect("actual authenticated complete records");
    drop(fixture);
    assert!(sent.into_iter().all(|result| result.is_ok()));
    assert!(!connection_closed);
    let Observation::Messages(observed) = observed.unwrap() else {
        panic!("wrong peer script")
    };
    assert_eq!(observed.len(), messages.len());
    for (observed, expected) in observed.iter().zip(&messages) {
        assert_eq!(observed.kind, MSG_INPUT);
        assert_eq!(observed.payload, expected.payload);
    }
}
