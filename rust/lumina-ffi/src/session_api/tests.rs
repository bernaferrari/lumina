#[tokio::test]
async fn host_resolution_accepts_dns_and_literals_but_never_invalid_fallback() {
    let literal = super::resolve_host_endpoints(Some("[::1]:4433"))
        .await
        .unwrap();
    assert_eq!(literal, vec!["[::1]:4433".parse::<SocketAddr>().unwrap()]);

    let dns = super::resolve_host_endpoints(Some("localhost:4433"))
        .await
        .unwrap();
    assert!(dns.iter().all(|address| address.ip().is_loopback()));
    assert!(dns.len() <= super::MAX_ENDPOINT_CANDIDATES);
    assert!(
        super::resolve_host_endpoints(Some("not a host:4433"))
            .await
            .is_err()
    );
    assert!(super::resolve_host_endpoints(Some("")).await.is_err());
}

#[test]
fn actual_quic_candidates_keep_certificate_pin_and_skip_silent_route() {
    use lumina_transport::quic::QuicServer;
    let _serial = crate::engine::lock_engine_tests();
    let runtime = tokio::runtime::Runtime::new().unwrap();
    runtime.block_on(async {
        let config = QuicConfig {
            bind_addr: "127.0.0.1:0".parse().unwrap(),
            ..QuicConfig::default()
        };
        let identity = tls::generate_self_signed().unwrap();
        let pinned_der = identity.cert().as_ref().to_vec();
        let trusted = Arc::new(QuicServer::new_with_identity(config.clone(), identity).unwrap());
        let rogue = Arc::new(QuicServer::new(config).unwrap());
        let trusted_address = trusted.local_addr().unwrap();
        let rogue_address = rogue.local_addr().unwrap();
        let silent = std::net::UdpSocket::bind("127.0.0.1:0").unwrap();
        let rogue_server = rogue.clone();
        let reject = tokio::spawn(async move { rogue_server.accept().await });
        let mismatched = super::connect_quic_candidates(
            &runtime,
            &[rogue_address],
            &pinned_der,
            tokio::time::Instant::now() + std::time::Duration::from_secs(2),
            || false,
        )
        .await;
        assert!(
            mismatched.is_err(),
            "a responding QUIC listener with another certificate is never selected"
        );
        assert!(reject.await.unwrap().is_err());
        let trusted_server = trusted.clone();
        let accept = tokio::spawn(async move { trusted_server.accept().await });
        let rogue_server = rogue.clone();
        let reject = tokio::spawn(async move { rogue_server.accept().await });
        let result = tokio::time::timeout(
            std::time::Duration::from_millis(500),
            super::connect_quic_candidates(
                &runtime,
                &[silent.local_addr().unwrap(), rogue_address, trusted_address],
                &pinned_der,
                tokio::time::Instant::now() + std::time::Duration::from_secs(2),
                || false,
            ),
        )
        .await
        .expect("silent UDP route must not delay the real trusted listener")
        .unwrap();
        assert_eq!(result.0, trusted_address);
        assert_eq!(result.1.remote_address(), trusted_address);
        let mut state = crate::engine::EngineState::default();
        state.host_addr = Some(silent.local_addr().unwrap());
        state.quic_connection = Some(result.1);
        state.negotiated_caps.transport = TransportKind::Quic;
        state.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Connecting;
        assert_eq!(super::authenticated_quic_endpoint(&state), None);
        state.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Connected;
        assert_eq!(
            super::authenticated_quic_endpoint(&state),
            Some(trusted_address.to_string())
        );
        state.negotiated_caps.transport = TransportKind::Moq;
        assert_eq!(super::authenticated_quic_endpoint(&state), None);
        state.negotiated_caps.transport = TransportKind::Quic;
        state.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Disconnected;
        assert_eq!(super::authenticated_quic_endpoint(&state), None);
        let accepted_peer = accept.await.unwrap().unwrap();
        reject.abort();
        let first = NativeViewerSession::open("connected-route".into(), None, "{}".into()).unwrap();
        let other = NativeViewerSession::open("other-route".into(), None, "{}".into()).unwrap();
        ENGINE
            .lock()
            .with_session_mut(&first.lease, |session| {
                session.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Connected;
                session.negotiated_caps.transport = TransportKind::Quic;
                session.quic_connection = state.quic_connection.clone();
            })
            .unwrap();
        other.activate().unwrap();
        assert_eq!(
            first.connected_endpoint(),
            Some(trusted_address.to_string())
        );
        assert_eq!(other.connected_endpoint(), None);
        assert_eq!(
            super::connected_endpoint(),
            None,
            "the facade must not borrow another viewer's endpoint"
        );
        first.disconnect().unwrap();
        assert_eq!(first.connected_endpoint(), None);
        other.disconnect().unwrap();
        drop(accepted_peer);
    });
}

#[tokio::test]
async fn native_route_hints_are_bounded_deduplicated_and_keep_saved_fallback() {
    let hints = vec![
        "127.0.0.1:4434".into(),
        "invalid host".into(),
        "127.0.0.1:4434".into(),
        "127.0.0.2:4434".into(),
    ];
    let addresses = super::resolve_host_route_candidates(Some("100.64.0.42:4434"), &hints)
        .await
        .unwrap();
    assert_eq!(
        addresses,
        vec![
            "127.0.0.1:4434".parse::<SocketAddr>().unwrap(),
            "127.0.0.2:4434".parse().unwrap(),
            "100.64.0.42:4434".parse().unwrap()
        ]
    );
    let (_, parsed) = super::parse_capabilities(
        r#"{"host_addr":"100.64.0.42:4434","host_candidates":["127.0.0.1:4434"]}"#,
    );
    assert_eq!(parsed.host_candidates, vec!["127.0.0.1:4434"]);
}

#[tokio::test]
async fn repeated_dns_hint_keeps_alternate_addresses_and_saved_route() {
    let endpoint = "localhost:4433";
    let resolved = super::resolve_host_endpoints(Some(endpoint)).await.unwrap();
    let routes = super::resolve_host_route_candidates(
        Some("100.64.0.42:4434"),
        &[endpoint.into(), endpoint.into()],
    )
    .await
    .unwrap();
    assert_eq!(routes[0], resolved[0]);
    assert_eq!(routes[1], "100.64.0.42:4434".parse::<SocketAddr>().unwrap());
    assert!(routes.len() <= super::MAX_ENDPOINT_CANDIDATES);
    assert!(
        resolved
            .iter()
            .take(super::MAX_ENDPOINT_CANDIDATES - 1)
            .all(|address| routes.contains(address))
    );
}

#[tokio::test]
async fn endpoint_candidates_fall_back_after_unreachable_first_route() {
    let unreachable = "127.0.0.1:1".parse().unwrap();
    let reachable = "100.64.0.42:4433".parse().unwrap();
    let attempted = Arc::new(Mutex::new(Vec::new()));
    let observed = attempted.clone();

    let result = super::connect_endpoint_candidates(
        vec![(unreachable, ()), (reachable, ())],
        tokio::time::Instant::now() + std::time::Duration::from_secs(1),
        || false,
        move |address, ()| {
            observed.lock().push(address);
            async move {
                if address == unreachable {
                    Err(LuminaFfiError::ConnectionFailed)
                } else {
                    Ok(address)
                }
            }
        },
    )
    .await
    .unwrap();

    assert_eq!(result, (reachable, reachable));
    assert_eq!(*attempted.lock(), vec![unreachable, reachable]);
}

#[tokio::test]
async fn endpoint_candidates_preserve_verified_pairing_rejection() {
    let rejected: SocketAddr = "127.0.0.1:4433".parse().unwrap();
    let result = super::connect_endpoint_candidates(
        vec![(rejected, ())],
        tokio::time::Instant::now() + std::time::Duration::from_secs(1),
        || false,
        |_, ()| async { Err::<(), _>(LuminaFfiError::AuthFailed) },
    )
    .await;
    assert!(matches!(result, Err(LuminaFfiError::AuthFailed)));
}

#[tokio::test]
async fn endpoint_candidates_fast_route_does_not_wait_for_blackhole() {
    let unreachable: SocketAddr = "127.0.0.1:1".parse().unwrap();
    let reachable: SocketAddr = "100.64.0.42:4433".parse().unwrap();
    let result = tokio::time::timeout(
        std::time::Duration::from_millis(250),
        super::connect_endpoint_candidates(
            vec![(unreachable, ()), (reachable, ())],
            tokio::time::Instant::now() + std::time::Duration::from_secs(1),
            || false,
            move |address, ()| async move {
                if address == unreachable {
                    std::future::pending::<Result<SocketAddr, LuminaFfiError>>().await
                } else {
                    Ok(address)
                }
            },
        ),
    )
    .await
    .expect("a verified fast route must not wait for a blackholed route")
    .unwrap();
    assert_eq!(result, (reachable, reachable));
}

#[tokio::test]
async fn endpoint_candidate_fallback_cancels_a_pending_route() {
    use std::sync::atomic::{AtomicBool, Ordering};

    let cancelled = Arc::new(AtomicBool::new(false));
    let trigger = cancelled.clone();
    tokio::spawn(async move {
        tokio::time::sleep(std::time::Duration::from_millis(5)).await;
        trigger.store(true, Ordering::SeqCst);
    });
    let attempted = Arc::new(Mutex::new(Vec::new()));
    let observed = attempted.clone();
    let result = tokio::time::timeout(
        std::time::Duration::from_secs(1),
        super::connect_endpoint_candidates(
            vec![
                ("127.0.0.1:1".parse().unwrap(), ()),
                ("[::1]:4433".parse().unwrap(), ()),
            ],
            tokio::time::Instant::now() + CONNECT_TIMEOUT,
            || cancelled.load(Ordering::SeqCst),
            move |address, ()| {
                observed.lock().push(address);
                std::future::pending::<Result<SocketAddr, LuminaFfiError>>()
            },
        ),
    )
    .await
    .expect("cancellation must interrupt candidate fallback");

    assert!(result.is_err());
    assert_eq!(attempted.lock().len(), 2);
}

#[test]
fn explicit_viewer_handles_keep_state_and_teardown_scoped() {
    let _test_guard = crate::engine::lock_engine_tests();
    let first = NativeViewerSession::open("first".into(), None, "{}".into()).unwrap();
    let second = NativeViewerSession::open("second".into(), None, "{}".into()).unwrap();

    assert_ne!(first.generation(), second.generation());
    assert_eq!(first.connected_endpoint(), None);
    assert_eq!(second.connected_endpoint(), None);
    first.set_credential(Some("first-secret".into())).unwrap();
    second.set_credential(Some("second-secret".into())).unwrap();

    first.disconnect().unwrap();
    assert_eq!(first.connected_endpoint(), None);
    assert!(!first.is_active());
    assert!(second.is_active());
    assert!(second.set_credential(None).is_ok());
    assert!(matches!(
        first.set_credential(None),
        Err(LuminaFfiError::NotInitialized)
    ));

    second.disconnect().unwrap();
}

#[test]
fn legacy_initialize_replaces_only_the_active_explicit_session() {
    let _test_guard = crate::engine::lock_engine_tests();
    let active = NativeViewerSession::open("active".into(), None, "{}".into()).unwrap();
    let survivor = NativeViewerSession::open("survivor".into(), None, "{}".into()).unwrap();
    active.activate().unwrap();

    initialize("replacement".into(), None, "{}".into());

    assert!(!active.is_active());
    assert!(survivor.is_active());
    survivor.disconnect().unwrap();
    disconnect().unwrap();
}

use super::*;
use crate::engine::lock_engine_tests;
use crate::types::{LuminaEncodedPacket, LuminaStreamMetrics, LuminaVideoFrame};
use std::sync::atomic::{AtomicUsize, Ordering};

struct RecordingMetricsCallback(Arc<AtomicUsize>);

impl MetricsCallback for RecordingMetricsCallback {
    fn on_metrics(&self, _metrics: LuminaStreamMetrics) {
        self.0.fetch_add(1, Ordering::SeqCst);
    }
}

struct NoopFrameCallback;

impl FrameCallback for NoopFrameCallback {
    fn on_frame(&self, _frame: LuminaVideoFrame) {}
}

struct NoopEncodedPacketCallback;

impl EncodedPacketCallback for NoopEncodedPacketCallback {
    fn on_packet(&self, _packet: LuminaEncodedPacket) {}
}

struct NoopClipboardCallback;

impl ClipboardCallback for NoopClipboardCallback {
    fn on_clipboard(&self, _text: String) {}
    fn on_clipboard_image(&self, _mime_type: String, _data: Vec<u8>) {}
}

struct NoopFileTransferCallback;

impl FileTransferCallback for NoopFileTransferCallback {
    fn on_transfers_changed(&self, _transfers: Vec<crate::types::LuminaFileTransfer>) {}
}

struct NoopCollabCallback;

impl CollabCallback for NoopCollabCallback {
    fn on_cursor(&self, _participant_id: String, _name: String, _x: f32, _y: f32, _active: bool) {}

    fn on_participant(&self, _participant_id: String, _name: String, _joined: bool) {}
}

struct NoopAudioCallback;

impl AudioCallback for NoopAudioCallback {
    fn on_audio_frame(
        &self,
        _timestamp_us: u64,
        _sample_rate: u32,
        _channels: u8,
        _samples: Vec<u8>,
    ) {
    }
}

struct NoopChatCallback;

impl ChatCallback for NoopChatCallback {
    fn on_chat(&self, _text: String, _from_host: bool, _timestamp_us: u64) {}
}

fn empty_metrics() -> LuminaStreamMetrics {
    LuminaStreamMetrics {
        latency_ms: 0.0,
        fps: 0.0,
        bitrate_kbps: 0.0,
        packet_loss: 0.0,
        jitter_ms: 0.0,
        delivered_frames: 0,
        delivered_fps: 0.0,
        decoded_frames: 0,
        decoded_fps: 0.0,
        presented_frames: 0,
        presented_fps: 0.0,
        frame_age_ms: 0.0,
        queue_depth: 0,
        queue_capacity: 0,
        backpressure_ms: 0.0,
        backpressure_events: 0,
        desktop_idle_healthy: false,
    }
}

#[test]
fn screenshots_return_raw_pixels_from_exact_owner_and_reject_closed_sessions() {
    let _guard = lock_engine_tests();
    let first = NativeViewerSession::open("screenshot-first".into(), None, "{}".into()).unwrap();
    let second = NativeViewerSession::open("screenshot-second".into(), None, "{}".into()).unwrap();
    assert!(matches!(
        first.capture_screenshot(),
        Err(LuminaFfiError::NotInitialized)
    ));
    for (session, color) in [(&first, 17), (&second, 29)] {
        ENGINE
            .lock()
            .with_session_mut(&session.lease, |state| {
                state.last_frame = Some(Arc::new(crate::types::LuminaVideoFrame {
                    width: 2,
                    height: 2,
                    timestamp_us: 42,
                    stride: 8,
                    data: vec![color; 16],
                }));
            })
            .unwrap();
    }
    second.activate().unwrap();
    assert_eq!(first.capture_screenshot().unwrap().data, vec![17; 16]);
    assert_eq!(second.capture_screenshot().unwrap().stride, 8);
    first.disconnect().unwrap();
    assert!(matches!(
        first.capture_screenshot(),
        Err(LuminaFfiError::NotInitialized)
    ));
    assert_eq!(second.capture_screenshot().unwrap().data, vec![29; 16]);
    second.disconnect().unwrap();
}

#[test]
fn explicit_pump_registration_is_lease_scoped_and_rejects_closed_sessions() {
    let _test_guard = lock_engine_tests();
    let first = NativeViewerSession::open("pump-first".into(), None, "{}".into()).unwrap();
    let second = NativeViewerSession::open("pump-second".into(), None, "{}".into()).unwrap();
    let first_hits = Arc::new(AtomicUsize::new(0));
    let second_hits = Arc::new(AtomicUsize::new(0));

    first
        .start_metrics_pump(Box::new(RecordingMetricsCallback(first_hits.clone())))
        .unwrap();
    second
        .start_metrics_pump(Box::new(RecordingMetricsCallback(second_hits.clone())))
        .unwrap();

    let callbacks = ENGINE.lock();
    callbacks
        .with_session(&first.lease, |state| {
            state
                .metrics_callback
                .as_ref()
                .unwrap()
                .on_metrics(empty_metrics());
        })
        .unwrap();
    callbacks
        .with_session(&second.lease, |state| {
            state
                .metrics_callback
                .as_ref()
                .unwrap()
                .on_metrics(empty_metrics());
        })
        .unwrap();
    drop(callbacks);

    assert_eq!(first_hits.load(Ordering::SeqCst), 1);
    assert_eq!(second_hits.load(Ordering::SeqCst), 1);

    first.disconnect().unwrap();
    assert!(matches!(
        first.start_frame_pump(Box::new(NoopFrameCallback)),
        Err(LuminaFfiError::NotInitialized)
    ));
    assert!(matches!(
        first.start_encoded_frame_pump(Box::new(NoopEncodedPacketCallback)),
        Err(LuminaFfiError::NotInitialized)
    ));
    assert!(matches!(
        first.start_metrics_pump(Box::new(RecordingMetricsCallback(first_hits.clone()))),
        Err(LuminaFfiError::NotInitialized)
    ));
    assert!(matches!(
        first.start_control_pump(
            Box::new(NoopClipboardCallback),
            Box::new(NoopFileTransferCallback),
            Box::new(NoopCollabCallback),
            Box::new(NoopAudioCallback),
            Box::new(NoopChatCallback),
        ),
        Err(LuminaFfiError::NotInitialized)
    ));

    assert!(second.is_active());
    second.disconnect().unwrap();
}

#[test]
fn owned_audio_state_does_not_cross_session_boundaries() {
    let _test_guard = lock_engine_tests();
    let first = NativeViewerSession::open("audio-first".into(), None, "{}".into()).unwrap();
    let second = NativeViewerSession::open("audio-second".into(), None, "{}".into()).unwrap();

    first.start_audio().unwrap();
    assert_eq!(
        ENGINE
            .lock()
            .with_session(&first.lease, |state| state.audio_enabled),
        Some(true)
    );
    assert_eq!(
        ENGINE
            .lock()
            .with_session(&second.lease, |state| state.audio_enabled),
        Some(false)
    );

    second.stop_audio().unwrap();
    first.disconnect().unwrap();
    second.disconnect().unwrap();
}

#[test]
fn failed_attempt_does_not_wait_for_blocking_dns_worker() {
    let runtime = ConnectRuntime(Some(Arc::new(tokio::runtime::Runtime::new().unwrap())));
    let (started_tx, started_rx) = std::sync::mpsc::channel();
    let (release_tx, release_rx) = std::sync::mpsc::channel();
    runtime.spawn_blocking(move || {
        started_tx.send(()).unwrap();
        let _ = release_rx.recv_timeout(std::time::Duration::from_secs(2));
    });
    started_rx
        .recv_timeout(std::time::Duration::from_secs(1))
        .unwrap();
    let (dropped_tx, dropped_rx) = std::sync::mpsc::channel();
    let join = std::thread::spawn(move || {
        drop(runtime);
        dropped_tx.send(()).unwrap();
    });
    let result = dropped_rx.recv_timeout(std::time::Duration::from_secs(1));
    let _ = release_tx.send(());
    join.join().unwrap();
    assert!(
        result.is_ok(),
        "a stuck resolver must not hold the connection caller"
    );
}

#[tokio::test]
async fn silent_peer_exhausts_connection_budget() {
    let deadline = tokio::time::Instant::now() + std::time::Duration::from_millis(20);
    let result = connection_step(
        deadline,
        || false,
        std::future::pending::<Result<(), LuminaFfiError>>(),
    )
    .await;
    assert!(matches!(result, Err(LuminaFfiError::ConnectionFailed)));
}

#[tokio::test]
async fn later_handshake_stage_cannot_reset_expired_budget() {
    let deadline = tokio::time::Instant::now();
    let mut polled = false;
    let result = connection_step(deadline, || false, async {
        polled = true;
        Ok::<_, LuminaFfiError>(())
    })
    .await;
    assert!(result.is_err());
    assert!(!polled, "an exhausted attempt must not begin another stage");
}

#[tokio::test]
async fn disconnect_interrupts_a_silent_handshake() {
    use std::sync::atomic::{AtomicBool, Ordering};
    let cancelled = Arc::new(AtomicBool::new(false));
    let trigger = cancelled.clone();
    tokio::spawn(async move {
        tokio::time::sleep(std::time::Duration::from_millis(5)).await;
        trigger.store(true, Ordering::SeqCst);
    });
    let result = tokio::time::timeout(
        std::time::Duration::from_secs(1),
        connection_step(
            tokio::time::Instant::now() + CONNECT_TIMEOUT,
            || cancelled.load(Ordering::SeqCst),
            std::future::pending::<Result<(), LuminaFfiError>>(),
        ),
    )
    .await
    .expect("disconnect must not wait for the full handshake budget");
    assert!(result.is_err());
}

#[test]
fn completed_guard_releases_ownership_without_reentering_the_held_registry_lock() {
    let _serial = lock_engine_tests();
    let session = ENGINE.lock().create_session();
    let guard = begin_connect_for(session.clone()).unwrap();
    let mut registry = ENGINE.lock();
    registry
        .with_session_mut(&session, |state| {
            state.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Connected;
        })
        .unwrap();
    // Publication holds this lock. Completing must only disarm cleanup and
    // release the guard's lease, rather than lock the registry again or leak it.
    guard.complete();
    assert!(
        registry
            .with_session(&session, |state| state.connection.is_connected())
            .unwrap()
    );
    assert!(registry.close_session(&session));
    assert!(!session.is_active());
}

#[test]
fn old_attempt_cannot_release_new_attempt_gate() {
    let _serial = lock_engine_tests();
    let epoch = ENGINE.lock().disconnect_epoch;
    let old = begin_connect().unwrap();
    {
        let mut state = ENGINE.lock();
        state.disconnect_epoch += 1;
        state.connection.cancel_connect();
    }
    let new = begin_connect().unwrap();
    drop(old);
    assert!(ENGINE.lock().connection.is_connecting());
    assert!(matches!(
        begin_connect(),
        Err(LuminaFfiError::AlreadyConnected)
    ));
    drop(new);
    let mut state = ENGINE.lock();
    assert!(!state.connection.is_connecting());
    state.disconnect_epoch = epoch;
}

#[test]
fn connect_guard_drop_targets_its_captured_session_after_active_switch() {
    let _serial = lock_engine_tests();
    let first = {
        let mut registry = ENGINE.lock();
        registry.invalidate_session();
        registry.replace_session()
    };
    let guard = begin_connect().expect("first session should arm");
    let second = {
        let mut registry = ENGINE.lock();
        let second = registry.create_session();
        assert!(registry.activate_session(&second));
        assert_eq!(
            registry.with_session(&first, |session| session.connection.is_connecting()),
            Some(true)
        );
        assert_eq!(
            registry.with_session(&second, |session| session.connection.is_connecting()),
            Some(false)
        );

        second
    };
    drop(guard);
    {
        let mut registry = ENGINE.lock();
        assert_eq!(
            registry.with_session(&first, |session| session.connection.is_connecting()),
            Some(false)
        );
        assert!(registry.close_session(&first));
        assert!(registry.close_session(&second));
    }
    assert!(ENGINE.lock().current_session().is_none());
}

#[test]
fn viewer_endpoint_can_be_created_from_a_foreign_thread() {
    // Mirrors JNI/Swift entry: no Tokio context is current on this thread.
    assert!(tokio::runtime::Handle::try_current().is_err());
    let runtime = tokio::runtime::Runtime::new().unwrap();
    let identity = tls::generate_self_signed().unwrap();
    let client = create_viewer_client(
        &runtime,
        "127.0.0.1:4433".parse().unwrap(),
        identity.cert().as_ref(),
    );
    assert!(
        client.is_ok(),
        "FFI endpoint construction must enter its reactor"
    );
}

#[test]
fn initialize_parses_capabilities_json_and_ignores_unknown_fields() {
    let _guard = lock_engine_tests();
    initialize(
        "test-session-parse".into(),
        None,
        r#"{"transport":"QUIC","video_codec":"H264","audio_codec":"OPUS","bidirectional_audio":false,"bidirectional_video":false,"file_transfer":true,"clipboard_files":false,"collaboration":false,"recording":false,"max_fps":60,"max_width":1920,"max_height":1080,"e2ee":true,"unknown_field":1}"#
            .into(),
    );
    {
        let state = ENGINE.lock();
        assert_eq!(state.session_id.as_deref(), Some("test-session-parse"));
        assert_eq!(state.negotiated_caps.transport, TransportKind::Quic);
        assert_eq!(state.negotiated_caps.max_fps, 60);
        assert_eq!(state.negotiated_caps.max_width, 1920);
        assert_eq!(state.negotiated_caps.bitrate_kbps, 12_000); // serde default
    }
}

#[test]
fn initializing_dns_endpoint_discards_previous_resolved_address() {
    let _guard = lock_engine_tests();
    initialize(
        "literal-host".into(),
        None,
        r#"{"host_addr":"127.0.0.1:4444"}"#.into(),
    );
    assert!(ENGINE.lock().host_addr.is_some());
    initialize(
        "dns-host".into(),
        None,
        r#"{"host_addr":"omarchy.example.ts.net:4444"}"#.into(),
    );
    {
        let state = ENGINE.lock();
        assert_eq!(
            state.host_endpoint.as_deref(),
            Some("omarchy.example.ts.net:4444")
        );
        assert!(state.host_addr.is_none());
    }
    initialize("reset-host".into(), None, "{}".into());
}

#[test]
fn initialize_falls_back_to_default_caps_on_garbage() {
    let _guard = lock_engine_tests();
    let before = ENGINE.lock().negotiated_caps.clone();
    initialize("test-session-garbage".into(), None, "not json".into());
    {
        let state = ENGINE.lock();
        assert_eq!(state.session_id.as_deref(), Some("test-session-garbage"));
        assert_eq!(
            state.negotiated_caps.transport,
            CapabilitySet::default().transport
        );
    }
    // Restore shared engine state so other tests start clean.
    let mut state = ENGINE.lock();
    state.negotiated_caps = before;
    state.session_id = None;
}

#[test]
fn begin_connect_rejects_while_connected_or_connecting() {
    let _guard = lock_engine_tests();
    // Pre-set the in-flight flag exactly as a concurrent connect would.
    {
        let mut state = ENGINE.lock();
        state.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Connecting;
    }
    assert!(matches!(
        begin_connect(),
        Err(LuminaFfiError::AlreadyConnected)
    ));
    {
        let mut state = ENGINE.lock();
        state.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Connected;
    }
    assert!(matches!(
        begin_connect(),
        Err(LuminaFfiError::AlreadyConnected)
    ));
    // Restore shared engine state so other tests start clean.
    let mut state = ENGINE.lock();
    state.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Disconnected;
}

#[test]
fn connect_guard_drop_clears_in_flight_flag() {
    let _guard = lock_engine_tests();
    let guard = begin_connect().expect("gate should arm on a fresh engine");
    assert!(ENGINE.lock().connection.is_connecting());
    drop(guard);
    assert!(!ENGINE.lock().connection.is_connecting());
    // A failed connect must not brick future connects with AlreadyConnected.
    let _guard = begin_connect().expect("re-arm after drop");
    assert!(ENGINE.lock().connection.is_connecting());
    // Restore shared engine state so other tests start clean.
    ENGINE.lock().connection.cancel_connect();
}

#[test]
fn disconnect_epoch_bump_refuses_stale_publish() {
    let _guard = lock_engine_tests();
    let epoch_before = ENGINE.lock().disconnect_epoch;
    let guard = begin_connect().expect("gate should arm");
    assert_eq!(guard.disconnect_epoch, epoch_before);
    // Simulate a disconnect racing an in-flight handshake: it bumps the
    // epoch under the same lock, so the publish-time comparison in
    // connect() (`state.disconnect_epoch != guard.disconnect_epoch`)
    // must fail and refuse to publish stale state.
    {
        let mut state = ENGINE.lock();
        state.disconnect_epoch += 1;
        state.connection.cancel_connect();
    }
    assert_ne!(ENGINE.lock().disconnect_epoch, guard.disconnect_epoch);
    drop(guard);
    assert!(!ENGINE.lock().connection.is_connecting());
    // Restore shared engine state so other tests start clean.
    let mut state = ENGINE.lock();
    state.disconnect_epoch = epoch_before;
    state.connection.cancel_connect();
}

#[tokio::test]
async fn paired_route_contract() {
    let cases =
        include_str!("../../../../shared/connectivity/src/desktopTest/resources/paired-routes.txt");
    for line in cases
        .lines()
        .filter(|line| !line.starts_with('#') && !line.is_empty())
    {
        let fields: Vec<_> = line.split('|').collect();
        let primary = fields[0].split(',').next();
        let hints: Vec<_> = fields[2]
            .split(',')
            .filter(|s| !s.is_empty())
            .map(String::from)
            .collect();
        let expected: Vec<SocketAddr> = fields[3].split(',').map(|s| s.parse().unwrap()).collect();
        let routes = super::resolve_host_route_candidates(primary, &hints)
            .await
            .unwrap();
        assert_eq!(routes, expected, "{line}");
    }
}
