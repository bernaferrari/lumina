//! Isolated process gates: enabling a OnceLock recorder must not contaminate
//! unrelated transport tests. No physical-network or performance assertions.

use super::*;
use parking_lot::Mutex;
use std::io::IoSliceMut;
use std::process::Command;
use std::sync::atomic::{AtomicBool, AtomicUsize};
use std::task::{Wake, Waker};

#[derive(Default)]
struct OriginalLoggingState {
    registrations: AtomicUsize,
    events: AtomicUsize,
    checks: AtomicUsize,
    metadata: Mutex<Option<&'static tracing::Metadata<'static>>>,
}

struct OriginalLogger(Arc<OriginalLoggingState>);
impl tracing::Subscriber for OriginalLogger {
    fn register_callsite(
        &self,
        metadata: &'static tracing::Metadata<'static>,
    ) -> tracing::subscriber::Interest {
        if metadata.target() == "lumina_registration_gate" {
            self.0.registrations.fetch_add(1, Ordering::SeqCst);
            *self.0.metadata.lock() = Some(metadata);
            tracing::subscriber::Interest::sometimes()
        } else {
            tracing::subscriber::Interest::never()
        }
    }
    fn enabled(&self, metadata: &tracing::Metadata<'_>) -> bool {
        self.0.registrations.load(Ordering::SeqCst) != 0
            && metadata.target() == "lumina_registration_gate"
            && metadata.level() <= &tracing::Level::INFO
    }
    fn new_span(&self, _: &tracing::span::Attributes<'_>) -> tracing::span::Id {
        tracing::span::Id::from_u64(1)
    }
    fn record(&self, _: &tracing::span::Id, _: &tracing::span::Record<'_>) {}
    fn record_follows_from(&self, _: &tracing::span::Id, _: &tracing::span::Id) {}
    fn event_enabled(&self, event: &tracing::Event<'_>) -> bool {
        self.0.checks.fetch_add(1, Ordering::SeqCst);
        struct Allow(bool);
        impl tracing::field::Visit for Allow {
            fn record_bool(&mut self, field: &tracing::field::Field, value: bool) {
                if field.name() == "allow" {
                    self.0 = value;
                }
            }
            fn record_debug(&mut self, _: &tracing::field::Field, _: &dyn fmt::Debug) {}
        }
        let mut allow = Allow(true);
        event.record(&mut allow);
        allow.0
    }
    fn event(&self, _: &tracing::Event<'_>) {
        self.0.events.fetch_add(1, Ordering::SeqCst);
    }
    fn enter(&self, _: &tracing::span::Id) {}
    fn exit(&self, _: &tracing::span::Id) {}
}

#[test]
fn scoped_probe_delegates_registration_and_original_event_enabled() {
    let state = Arc::new(OriginalLoggingState::default());
    let original = tracing::Dispatch::new(OriginalLogger(state.clone()));
    let probe = tracing::Dispatch::new(StreamSubscriber::new(original));
    tracing::dispatcher::with_default(&probe, || {
        tracing::info!(target: "lumina_registration_gate", allow = true, "allowed marker");
        tracing::info!(target: "lumina_registration_gate", allow = false, "filtered marker");
        tracing::debug!(target: "lumina_registration_gate", allow = true, "disabled marker");
    });
    assert_eq!(state.events.load(Ordering::SeqCst), 1);
    assert_eq!(state.checks.load(Ordering::SeqCst), 2);
    // Prove the proxy itself delegates registration, independently of the
    // tracing registry also discovering the original Dispatch.
    let metadata = state.metadata.lock().unwrap();
    let before = state.registrations.load(Ordering::SeqCst);
    assert!(probe.register_callsite(metadata).is_sometimes());
    assert_eq!(state.registrations.load(Ordering::SeqCst), before + 1);
}

#[derive(Clone)]
struct LogBytes(Arc<Mutex<Vec<u8>>>);
impl std::io::Write for LogBytes {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        self.0.lock().extend_from_slice(bytes);
        Ok(bytes.len())
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

#[test]
fn scoped_probe_preserves_actual_env_filter_and_fmt_span_lifecycle() {
    let bytes = Arc::new(Mutex::new(Vec::new()));
    let sink = bytes.clone();
    let original = tracing_subscriber::fmt()
        .with_env_filter(tracing_subscriber::EnvFilter::new(
            "info,[original_span{slot=2}]=debug",
        ))
        .with_ansi(false)
        .without_time()
        .with_writer(move || LogBytes(sink.clone()))
        .finish();
    let probe = tracing::Dispatch::new(StreamSubscriber::new(tracing::Dispatch::new(original)));
    tracing::dispatcher::with_default(&probe, || {
        let span = tracing::info_span!("original_span", slot = 1u64);
        let cloned = span.clone();
        {
            let _guard = cloned.enter();
            assert_eq!(tracing::Span::current().id(), span.id());
            tracing::info!("inside-info-marker");
            tracing::debug!("before-field-match-marker");
        }
        span.record("slot", 2u64);
        {
            // EnvFilter captures the matching level on enter. Re-enter after
            // recording the field, as its existing lifecycle requires.
            let _guard = cloned.enter();
            tracing::debug!("matched-field-marker");
        }
        drop(cloned);
        drop(span);
        tracing::info!("outside-info-marker");
        tracing::debug!("outside-disabled-marker");
    });
    let bytes = bytes.lock();
    let text = std::str::from_utf8(&bytes).unwrap();
    for marker in [
        "inside-info-marker",
        "matched-field-marker",
        "outside-info-marker",
        "slot=2",
    ] {
        assert!(text.contains(marker), "original logger lost {marker}");
    }
    for marker in ["before-field-match-marker", "outside-disabled-marker"] {
        assert!(!text.contains(marker), "original logger enabled {marker}");
    }
}

#[derive(Default)]
struct CountWake(AtomicUsize);
impl Wake for CountWake {
    fn wake(self: Arc<Self>) {
        self.0.fetch_add(1, Ordering::SeqCst);
    }
    fn wake_by_ref(self: &Arc<Self>) {
        self.0.fetch_add(1, Ordering::SeqCst);
    }
}

#[test]
fn forwarding_waker_uses_the_latest_parent() {
    let tap = Arc::new(WakeTap::default());
    let first = Arc::new(CountWake::default());
    let second = Arc::new(CountWake::default());
    let wrapped = tap.context_waker(&Waker::from(first.clone()));
    wrapped.wake_by_ref();
    assert_eq!(first.0.load(Ordering::SeqCst), 1);
    let _ = tap.context_waker(&Waker::from(second.clone()));
    // A previously retained wrapped waker must still wake the new parent.
    wrapped.wake_by_ref();
    assert_eq!(first.0.load(Ordering::SeqCst), 1);
    assert_eq!(second.0.load(Ordering::SeqCst), 1);
}

#[test]
fn quinn_id_conversion_rejects_other_debug_fields() {
    use super::stream_subscriber::parse_stream_id;
    assert_eq!(parse_stream_id("client bidirectional stream 0"), Some(0));
    assert_eq!(parse_stream_id("server unidirectional stream 7"), Some(31));
    for text in [
        "0",
        "127.0.0.1:4433",
        "opaque debug text",
        "server bidirectional stream -1",
        "client bidirectional stream 18446744073709551615",
    ] {
        assert_eq!(parse_stream_id(text), None);
    }
}

#[derive(Debug, Default)]
struct HeldSocket {
    ready: AtomicBool,
    sends: AtomicUsize,
    writable_waker: Mutex<Option<Waker>>,
}

struct HeldPoller(Arc<HeldSocket>);
impl fmt::Debug for HeldPoller {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("HeldPoller")
    }
}
impl quinn::UdpPoller for HeldPoller {
    fn poll_writable(self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        if self.0.ready.load(Ordering::SeqCst) {
            Poll::Ready(Ok(()))
        } else {
            *self.0.writable_waker.lock() = Some(cx.waker().clone());
            Poll::Pending
        }
    }
}
impl AsyncUdpSocket for HeldSocket {
    fn create_io_poller(self: Arc<Self>) -> Pin<Box<dyn quinn::UdpPoller>> {
        Box::pin(HeldPoller(self))
    }
    fn try_send(&self, transmit: &quinn::udp::Transmit<'_>) -> io::Result<()> {
        assert_eq!(transmit.contents, b"diagnostic-payload-sentinel");
        self.sends.fetch_add(1, Ordering::SeqCst);
        if self.ready.load(Ordering::SeqCst) {
            Ok(())
        } else {
            Err(io::Error::from(io::ErrorKind::WouldBlock))
        }
    }
    fn poll_recv(
        &self,
        _: &mut Context<'_>,
        bufs: &mut [IoSliceMut<'_>],
        meta: &mut [quinn::udp::RecvMeta],
    ) -> Poll<io::Result<usize>> {
        bufs[0][..4].copy_from_slice(b"data");
        meta[0] = quinn::udp::RecvMeta {
            len: 4,
            stride: 0,
            ..Default::default()
        };
        Poll::Ready(Ok(1))
    }
    fn local_addr(&self) -> io::Result<SocketAddr> {
        Ok("127.0.0.1:4242".parse().unwrap())
    }
    fn max_transmit_segments(&self) -> usize {
        8
    }
    fn max_receive_segments(&self) -> usize {
        4
    }
    fn may_fragment(&self) -> bool {
        false
    }
}

fn exercise_held_boundary() {
    let inner = Arc::new(HeldSocket::default());
    let socket = Arc::new(ProbeSocket {
        inner: inner.clone(),
        owner: stage_trace::owner_id(),
        receives: AtomicU64::new(0),
    });
    assert_eq!(socket.max_transmit_segments(), 8);
    assert_eq!(socket.max_receive_segments(), 4);
    assert!(!socket.may_fragment());
    assert_eq!(socket.local_addr().unwrap(), inner.local_addr().unwrap());
    let transmit = quinn::udp::Transmit {
        destination: "127.0.0.1:4242".parse().unwrap(),
        ecn: None,
        contents: b"diagnostic-payload-sentinel",
        segment_size: None,
        src_ip: None,
    };
    assert_eq!(
        socket.try_send(&transmit).unwrap_err().kind(),
        io::ErrorKind::WouldBlock
    );
    assert_eq!(inner.sends.load(Ordering::SeqCst), 1);
    let wake = Arc::new(CountWake::default());
    let waker = Waker::from(wake.clone());
    let mut cx = Context::from_waker(&waker);
    let mut poller = socket.clone().create_io_poller();
    assert!(poller.as_mut().poll_writable(&mut cx).is_pending());
    inner.ready.store(true, Ordering::SeqCst);
    inner.writable_waker.lock().take().unwrap().wake();
    assert_eq!(wake.0.load(Ordering::SeqCst), 1);
    assert!(matches!(
        poller.as_mut().poll_writable(&mut cx),
        Poll::Ready(Ok(()))
    ));
    socket.try_send(&transmit).unwrap();
    assert_eq!(inner.sends.load(Ordering::SeqCst), 2);
    let mut data = [0; 4];
    let mut bufs = [IoSliceMut::new(&mut data)];
    let mut meta = [quinn::udp::RecvMeta::default()];
    assert!(matches!(
        socket.poll_recv(&mut cx, &mut bufs, &mut meta),
        Poll::Ready(Ok(1))
    ));
    assert_eq!(data, *b"data");
}

async fn exercise_production_negotiated_pair() {
    use crate::{
        QuicClient, QuicConfig, QuicServer, VideoPacket, client_handshake, server_handshake,
        session_intent,
    };
    use lumina_core::control::{ControlMessage, SessionOpenPayload};
    use lumina_crypto::{Decryptor, Encryptor, LABEL_VIDEO_S2C};
    let _ = rustls::crypto::ring::default_provider().install_default();
    let config = QuicConfig {
        bind_addr: "127.0.0.1:0".parse().unwrap(),
        ..Default::default()
    };
    let server = QuicServer::new(config.clone()).unwrap();
    let address = server.local_addr().unwrap();
    let certificate = server.identity().cert();
    let (ready_tx, ready_rx) = tokio::sync::oneshot::channel();
    let host = tokio::spawn(async move {
        let connection = server.accept().await.unwrap();
        let mut control = connection.accept_control_stream().await.unwrap();
        let secret = server_handshake(&mut control, b"public-diagnostic-fixture-code")
            .await
            .unwrap();
        assert!(session_intent::server(&mut control).await.unwrap());
        let mut video = connection.open_video_stream().await.unwrap();
        video.set_frame_rate(1);
        let writer = tokio::spawn(async move {
            let mut seal = Encryptor::new(&secret.key(LABEL_VIDEO_S2C));
            let mut ready = Some(ready_tx);
            for index in 1..=3 {
                let mut packet = VideoPacket {
                    timestamp_us: index,
                    width: 16,
                    height: 16,
                    keyframe: index == 1,
                    encrypted: false,
                    payload: vec![index as u8; 128],
                };
                lumina_crypto::encrypt_video_packet(&mut seal, &mut packet, &[]).unwrap();
                video.send_packet(&packet).await.unwrap();
                if index == 2 {
                    ready.take().unwrap().send(()).unwrap();
                }
            }
            video
        });
        assert_eq!(
            control
                .recv_message()
                .await
                .unwrap()
                .parse_chat()
                .unwrap()
                .text,
            "held-before-receipt"
        );
        control
            .send_message(&ControlMessage::chat("control-responsive", true))
            .await
            .unwrap();
        assert_eq!(
            control
                .recv_message()
                .await
                .unwrap()
                .parse_chat()
                .unwrap()
                .text,
            "fixture-consumed"
        );
        drop(writer.await.unwrap());
    });
    let client = QuicClient::with_trusted_cert(config, &certificate).unwrap();
    let connection = client.connect(address).await.unwrap();
    let mut control = connection.open_control_stream().await.unwrap();
    let secret = client_handshake(&mut control, b"public-diagnostic-fixture-code")
        .await
        .unwrap();
    let mut intent = SessionOpenPayload::versioned(true);
    intent.features.push("video_receipts_v1".into());
    session_intent::client_with_payload(&mut control, intent)
        .await
        .unwrap();
    let mut video = connection.accept_video_stream().await.unwrap();
    ready_rx.await.unwrap();
    tokio::time::sleep(Duration::from_millis(60)).await;
    control
        .send_message(&ControlMessage::chat("held-before-receipt", false))
        .await
        .unwrap();
    assert_eq!(
        control
            .recv_message()
            .await
            .unwrap()
            .parse_chat()
            .unwrap()
            .text,
        "control-responsive"
    );
    let mut open = Decryptor::new(&secret.key(LABEL_VIDEO_S2C));
    for index in 1..=3 {
        let packet = video.recv_packet().await.unwrap();
        assert!(packet.encrypted);
        assert_eq!(
            lumina_crypto::decrypt_video_packet(&mut open, &packet).unwrap(),
            vec![index as u8; 128]
        );
    }
    // Keep both actual endpoints alive while the final receipt reaches ingress.
    // This is fixture settling, not an assertion about transport latency.
    tokio::time::sleep(Duration::from_millis(120)).await;
    control
        .send_message(&ControlMessage::chat("fixture-consumed", false))
        .await
        .unwrap();
    host.await.unwrap();
}

#[test]
fn diagnostic_child() {
    if std::env::var_os("LUMINA_DIAGNOSTIC_TEST_CHILD").is_none() {
        return;
    }
    // Production recording is best effort: a writer or another producer may
    // cause a try_lock drop. This exact-coverage fixture runs every producer
    // on one thread and lets the real writer drain only after they retire.
    let writer_start = stage_trace::defer_writer_for_test();
    exercise_held_boundary();
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap();
    runtime.block_on(async {
        tokio::time::timeout(
            Duration::from_secs(3),
            exercise_production_negotiated_pair(),
        )
        .await
        .unwrap();
        // Allow weak heartbeat retirement without closing the runtime first.
        tokio::time::sleep(Duration::from_millis(60)).await;
    });
    drop(runtime);
    let path = std::env::var_os("LUMINA_STAGE_TRACE_PATH").unwrap();
    assert_eq!(
        std::fs::metadata(&path).unwrap().len(),
        0,
        "writer must remain deferred throughout the exact-coverage window"
    );
    drop(writer_start);
    let deadline = std::time::Instant::now() + Duration::from_secs(3);
    loop {
        if std::fs::read_to_string(&path)
            .unwrap()
            .lines()
            .filter_map(|line| serde_json::from_str::<serde_json::Value>(line).ok())
            .any(|row| row["kind"] == "checkpoint")
        {
            break;
        }
        assert!(
            std::time::Instant::now() < deadline,
            "real diagnostic writer did not flush its checkpoint"
        );
        std::thread::sleep(Duration::from_millis(10));
    }
}

#[test]
fn actual_probe_isolated_enabled_and_disabled() {
    for active in [false, true] {
        let path = std::env::temp_dir().join(format!(
            "lumina-private-diag-{}-{}-{}.jsonl",
            std::process::id(),
            active,
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        let output = Command::new(std::env::current_exe().unwrap())
            .args([
                "--exact",
                "quic_diagnostics::tests::diagnostic_child",
                "--nocapture",
                "--test-threads=1",
            ])
            .env("LUMINA_DIAGNOSTIC_TEST_CHILD", "1")
            .env("LUMINA_STAGE_TRACE_PATH", &path)
            .env("LUMINA_QUIC_DIAGNOSTICS", if active { "1" } else { "0" })
            .output()
            .unwrap();
        assert!(
            output.status.success(),
            "child failed: {}",
            String::from_utf8_lossy(&output.stderr)
        );
        let text = std::fs::read_to_string(&path).unwrap();
        assert!(!text.contains("127.0.0.1"));
        assert!(!text.contains("diagnostic-payload-sentinel"));
        assert!(!text.contains("public-diagnostic-fixture-code"));
        let rows = text
            .lines()
            .map(|row| serde_json::from_str::<serde_json::Value>(row).unwrap())
            .collect::<Vec<_>>();
        let checkpoint = rows
            .iter()
            .rev()
            .find(|row| row["kind"] == "checkpoint")
            .expect("actual recorder checkpoint");
        assert_eq!(
            checkpoint["dropped"], 0,
            "exact range coverage requires a lossless observation window"
        );
        assert_eq!(
            checkpoint["written"], checkpoint["completed_attempts"],
            "all completed observations must reach the final checkpoint"
        );
        assert_eq!(
            checkpoint["written"].as_u64().unwrap(),
            rows.iter().filter(|row| row["stage"].is_string()).count() as u64,
            "checkpoint must account for the actual recorded events"
        );
        let stage = |name: &str| {
            rows.iter()
                .filter(|row| row["stage"] == name)
                .collect::<Vec<_>>()
        };
        let mut covered_receipts = 0usize;
        assert!(!stage("ReceiptWrite").is_empty());
        if active {
            for name in [
                "QuicEndpoint",
                "QuicConnection",
                "QuicStream",
                "QuicStreamPrepared",
                "QuicStreamIngress",
                "QuicHeartbeat",
                "QuicPath",
                "QuicLoss",
                "QuicUdpCounters",
                "QuicStreamCounters",
                "QuicCreditCounters",
                "QuicSocketSend",
                "QuicSocketWritable",
                "QuicSocketRecv",
                "ReceiptPoll",
                "ReceiptReadRange",
            ] {
                assert!(!stage(name).is_empty(), "missing causal boundary {name}");
            }
            let ranges = stage("ReceiptRange");
            assert_eq!(ranges.len(), 3);
            let bindings = stage("QuicStream");
            let host = bindings.iter().find(|row| row["detail"][3] == 1).unwrap();
            let viewer = bindings.iter().find(|row| row["detail"][3] == 0).unwrap();
            let stream = viewer["detail"][2].as_u64().unwrap();
            let viewer_driver = viewer["detail"][1].as_u64().unwrap();
            let host_driver = host["detail"][1].as_u64().unwrap();
            assert_eq!(host["detail"][2].as_u64().unwrap(), stream);
            assert!(stage("ReceiptReadRange").iter().any(|row| {
                row["owner"] == host["owner"]
                    && row["detail"][0].as_u64() == Some(stream)
                    && row["detail"][1].as_u64() == Some(0)
                    && row["detail"][2].as_u64().is_some_and(|end| end > 0)
            }));
            for range in ranges {
                let seq = range["detail"][0].as_u64().unwrap();
                let start = range["detail"][2].as_u64().unwrap();
                let end = range["detail"][3].as_u64().unwrap();
                assert_eq!((start, end), ((seq - 1) * 12, seq * 12));
                for (name, owner) in [
                    ("QuicStreamPrepared", viewer_driver),
                    ("QuicStreamIngress", host_driver),
                ] {
                    // Quinn can split or coalesce one application receipt.
                    // Require coverage of its exact byte range, not one frame.
                    let mut intervals = stage(name)
                        .into_iter()
                        .filter_map(|row| {
                            if row["owner"].as_u64() != Some(owner)
                                || row["detail"][0].as_u64() != Some(stream)
                            {
                                return None;
                            }
                            let offset = row["detail"][1].as_u64()?;
                            let length = row["detail"][2].as_u64()?;
                            Some((offset, offset.checked_add(length)?))
                        })
                        .collect::<Vec<_>>();
                    intervals.sort_unstable();
                    let mut covered = start;
                    for (offset, edge) in intervals {
                        if offset > covered || covered >= end {
                            break;
                        }
                        covered = covered.max(edge);
                    }
                    assert!(covered >= end, "receipt range missing at {name}");
                }
                covered_receipts += 1;
            }
            assert!(
                stage("QuicSocketSend")
                    .iter()
                    .any(|row| row["outcome"] == "Rejected")
            );
            assert!(
                stage("QuicSocketWritable")
                    .iter()
                    .any(|row| row["outcome"] == "NoOutput")
            );
        } else {
            assert!(
                !rows
                    .iter()
                    .any(|row| row["stage"]
                        .as_str()
                        .is_some_and(|name| name.starts_with("Quic")
                            || name == "ReceiptRange"
                            || name == "ReceiptReadRange"
                            || name == "ReceiptPoll"))
            );
        }
        println!(
            "diagnostic_active={} checkpoint=true final_footer=false completed_attempts={} written={} dropped={} prepared_ingress_covered_receipts={}",
            u8::from(active),
            checkpoint["completed_attempts"],
            checkpoint["written"],
            checkpoint["dropped"],
            covered_receipts
        );
        std::fs::remove_file(path).unwrap();
    }
}
