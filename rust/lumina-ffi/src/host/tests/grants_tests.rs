use super::*;
use lumina_core::control::{
    MSG_DISPLAY_LIST, MSG_FILE_ACK, MSG_REQUEST_KEYFRAME, MSG_SWITCH_SIDES,
};
use lumina_transport::quic::{QuicClient, QuicConnection};
use std::time::Duration;

struct HostFixture {
    address: SocketAddr,
    certificate: PathBuf,
    #[cfg(feature = "software-decode")]
    encoder: Mutex<lumina_encode::vpx::VpxEncoder>,
}
impl HostFixture {
    fn start() -> Self {
        let socket = std::net::UdpSocket::bind("127.0.0.1:0").unwrap();
        let address = socket.local_addr().unwrap();
        drop(socket);
        let certificate = std::env::temp_dir().join(format!(
            "lumina-owned-host-{}-{}.der",
            std::process::id(),
            address.port()
        ));
        // This exported call must work from an ordinary FFI caller, outside Tokio.
        start_host(
            address.to_string(),
            certificate.to_string_lossy().into_owned(),
            60,
        )
        .unwrap();
        #[cfg(feature = "software-decode")]
        let encoder = lumina_encode::vpx::VpxEncoder::new(lumina_encode::VideoEncoderConfig {
            codec: lumina_core::capabilities::VideoCodec::Vp8,
            encode_width: 640,
            encode_height: 480,
            ..Default::default()
        })
        .unwrap();
        configure_host_video("VP8".into(), 640, 480, 4_000, 30).unwrap();
        Self {
            address,
            certificate,
            #[cfg(feature = "software-decode")]
            encoder: Mutex::new(encoder),
        }
    }
    fn invitation(&self, lifetime: u32, scopes: &[&str]) -> String {
        let json: serde_json::Value = serde_json::from_str(
            &create_host_invitation(
                lifetime,
                scopes.iter().map(|scope| (*scope).to_owned()).collect(),
            )
            .unwrap(),
        )
        .unwrap();
        assert_eq!(json["deviceId"], "owner-invitation");
        json["credential"].as_str().unwrap().to_owned()
    }
}
impl Drop for HostFixture {
    fn drop(&mut self) {
        let _ = stop_host();
        let _ = std::fs::remove_file(&self.certificate);
    }
}
async fn handshake(host: &HostFixture, credential: &str) -> (QuicConnection, ControlStream) {
    let client = QuicClient::with_trusted_cert(
        QuicConfig {
            bind_addr: "127.0.0.1:0".parse().unwrap(),
            ..Default::default()
        },
        &tls::load_certificate(&host.certificate).unwrap(),
    )
    .unwrap();
    let connection = client.connect(host.address).await.unwrap();
    let mut control = connection.open_control_stream().await.unwrap();
    lumina_transport::client_handshake(&mut control, credential.as_bytes())
        .await
        .unwrap();
    (connection, control)
}
async fn connected(host: &HostFixture, credential: &str) -> (QuicConnection, ControlStream) {
    let (connection, mut control) = handshake(host, credential).await;
    let (codec, _, profile) =
        lumina_transport::session_intent::client_with_cursor_codec_and_profile(
            &mut control,
            lumina_core::control::StreamConfigPayload {
                max_width: 640,
                max_height: 480,
                bitrate_kbps: 4_000,
                max_fps: 30,
                color_space: "SRGB".into(),
            },
        )
        .await
        .unwrap();
    assert_eq!(codec, lumina_core::capabilities::VideoCodec::Vp8);
    assert_eq!((profile.max_width, profile.max_height), (640, 480));
    assert_eq!(control.recv_message().await.unwrap().kind, MSG_DISPLAY_LIST);
    assert!(host_is_viewer_connected());
    (connection, control)
}
fn deadline() -> Duration {
    Duration::from_secs(3)
}

#[test]
fn authenticated_control_only_viewer_gets_capability_guidance_not_pairing_denial() {
    let _serial = crate::engine::lock_engine_tests();
    let host = HostFixture::start();
    let credential = host.invitation(30, &["view"]);
    let viewer = crate::NativeViewerSession::open(
        "unsupported-control-only-viewer".into(),
        None,
        serde_json::json!({
            "host_addr": host.address.to_string(),
            "cert_path": host.certificate,
            "companion_mode": true,
        })
        .to_string(),
    )
    .unwrap();
    viewer.set_credential(Some(credential)).unwrap();
    let result = viewer.connect();
    assert!(!viewer.is_connected());
    assert!(!host_is_viewer_connected());
    viewer.disconnect().unwrap();
    assert!(
        matches!(result, Err(LuminaFfiError::NegotiationFailed(ref detail))
            if detail == "Turn on video to connect to this computer."),
        "successful authentication must not turn an unsupported mode into pairing denial: {result:?}"
    );
}

#[test]
fn owner_invitation_permissions_and_expiry_close_actual_direct_sessions() {
    let _serial = crate::engine::lock_engine_tests();
    let host = HostFixture::start();
    let runtime = tokio::runtime::Runtime::new().unwrap();
    let view_only = host.invitation(10, &["view"]);
    runtime.block_on(async {
        let (_connection, mut control) = connected(&host, &view_only).await;
        control
            .send_message(&ControlMessage::input(r#"{"type":"key","key":"A"}"#))
            .await
            .unwrap();
        assert!(
            tokio::time::timeout(deadline(), control.recv_message())
                .await
                .unwrap()
                .is_err(),
            "VIEW-only invitation accepted input"
        );
    });
    let expiring = host.invitation(1, &["view", "input"]);
    runtime.block_on(async {
        let (_connection, mut control) = connected(&host, &expiring).await;
        // No further viewer traffic is needed to enforce monotonic expiry.
        assert!(
            tokio::time::timeout(deadline(), control.recv_message())
                .await
                .unwrap()
                .is_err(),
            "Idle peer survived invitation expiry"
        );
        assert!(!host_is_viewer_connected());
    });
}

struct BlockedInput {
    delivered: std::sync::mpsc::Sender<String>,
    release: Mutex<std::sync::mpsc::Receiver<()>>,
}
impl HostInputCallback for BlockedInput {
    fn on_input_json(&self, json: String, _admission: Arc<NativeHostInputAdmission>) {
        self.delivered.send(json.clone()).unwrap();
        if json.contains("blocked-first") {
            self.release.lock().recv_timeout(deadline()).unwrap();
        }
    }
}
#[test]
fn invitation_rotation_discards_queued_input_from_the_revoked_actual_peer() {
    let _serial = crate::engine::lock_engine_tests();
    let host = HostFixture::start();
    let runtime = tokio::runtime::Runtime::new().unwrap();
    let (delivered, received) = std::sync::mpsc::channel();
    let (release, blocked) = std::sync::mpsc::channel();
    set_host_input_callback(Box::new(BlockedInput {
        delivered,
        release: Mutex::new(blocked),
    }));
    let first = host.invitation(30, &["view", "input"]);
    runtime.block_on(async {
        let (_connection, mut old_control) = connected(&host, &first).await;
        old_control
            .send_message(&ControlMessage::input(
                r#"{"type":"key","code":65,"pressed":true,"marker":"blocked-first"}"#,
            ))
            .await
            .unwrap();
        assert!(
            received
                .recv_timeout(deadline())
                .unwrap()
                .contains("blocked-first")
        );
        old_control
            .send_message(&ControlMessage::input(
                r#"{"type":"key","code":65,"pressed":true,"marker":"revoked-queued"}"#,
            ))
            .await
            .unwrap();
        tokio::time::timeout(deadline(), async {
            loop {
                if HOST_INPUT_QUEUE
                    .events
                    .lock()
                    .iter()
                    .any(|event| event.json.contains("revoked-queued"))
                {
                    break;
                }
                tokio::time::sleep(Duration::from_millis(1)).await;
            }
        })
        .await
        .unwrap();
        let second = host.invitation(30, &["view", "input"]);
        assert_ne!(first, second);
        let (_new_connection, mut new_control) = connected(&host, &second).await;
        new_control
            .send_message(&ControlMessage::input(
                r#"{"type":"key","code":65,"pressed":true,"marker":"fresh-peer"}"#,
            ))
            .await
            .unwrap();
        release.send(()).unwrap();
        let next = received.recv_timeout(deadline()).unwrap();
        assert!(
            next.contains("fresh-peer"),
            "Revoked queued input reached the injector: {next}"
        );
    });
    *HOST_INPUT_CALLBACK.lock() = None;
}

#[test]
fn stopping_during_actual_negotiation_cannot_install_over_a_restarted_host() {
    let _serial = crate::engine::lock_engine_tests();
    for _attempt in 0..8 {
        let old_host = HostFixture::start();
        let runtime = tokio::runtime::Runtime::new().unwrap();
        let old_credential = old_host.invitation(30, &["view", "input"]);
        let (_old_connection, mut old_control) =
            runtime.block_on(handshake(&old_host, &old_credential));
        let old_lifetime = HOST.lock().listener_lifetime.clone().unwrap();
        stop_host().unwrap();
        let fresh_host = HostFixture::start();
        let fresh_credential = fresh_host.invitation(30, &["view", "input"]);
        runtime.block_on(async {
            let (_fresh_connection, mut fresh_control) =
                connected(&fresh_host, &fresh_credential).await;
            let closed = tokio::time::timeout(deadline(), old_control.recv_message()).await;
            assert!(closed.is_ok_and(|message| message.is_err()),
                "old peer did not close on attempt {_attempt}: accepted={}, setup_closed={}, accept_cancelled={}, listener_ended={}, runtime_owners={}",
                old_lifetime.accepted.load(Ordering::SeqCst),
                old_lifetime.setup_closed.load(Ordering::SeqCst),
                old_lifetime.accept_cancelled.load(Ordering::SeqCst),
                old_lifetime.listener_ended.load(Ordering::SeqCst),
                old_lifetime.listener_runtime.get().unwrap().strong_count());
            fresh_control
                .send_message(&ControlMessage::list_displays())
                .await
                .unwrap();
            assert_eq!(
                tokio::time::timeout(deadline(), fresh_control.recv_message())
                    .await
                    .unwrap()
                    .unwrap()
                    .kind,
                MSG_DISPLAY_LIST
            );
            assert!(
                host_is_viewer_connected(),
                "Old listener cleanup removed the restarted host's peer"
            );
        });
        drop(fresh_host);
        drop(old_host);
    }
}

fn hold_listener_workers(lifetime: &HostLifetime) -> Vec<std::sync::mpsc::Sender<()>> {
    let runtime = lifetime.listener_runtime.get().unwrap().upgrade().unwrap();
    let (entered, waiting) = std::sync::mpsc::channel();
    let mut releases = Vec::new();
    for _ in 0..runtime.metrics().num_workers() {
        let entered = entered.clone();
        let (release, held) = std::sync::mpsc::channel();
        releases.push(release);
        runtime.spawn(async move {
            entered.send(()).unwrap();
            // Test scheduling seam on actual reactor workers. The controller
            // drops every sender after 200 ms; disconnected cleanup also releases.
            let _ = held.recv_timeout(std::time::Duration::from_secs(1));
        });
    }
    for _ in 0..releases.len() {
        waiting
            .recv_timeout(std::time::Duration::from_secs(1))
            .unwrap();
    }
    // Never retain the reactor through a fixture Arc: production ownership must
    // decide whether it survives while its close packet is waiting to run.
    drop(runtime);
    releases
}

#[test]
fn stopped_unpublished_peer_receives_close_after_bounded_listener_worker_delay() {
    let _serial = crate::engine::lock_engine_tests();
    let old_host = HostFixture::start();
    let runtime = tokio::runtime::Runtime::new().unwrap();
    let credential = old_host.invitation(30, &["view", "input"]);
    let (_old_connection, mut old_control) = runtime.block_on(handshake(&old_host, &credential));
    let lifetime = HOST.lock().listener_lifetime.clone().unwrap();
    let held = hold_listener_workers(&lifetime);
    stop_host().unwrap();
    let old_runtime = lifetime.listener_runtime.get().unwrap().clone();
    let release = std::thread::spawn(move || {
        std::thread::sleep(Duration::from_millis(200));
        drop(held);
    });
    let fresh_host = HostFixture::start();
    let credential = fresh_host.invitation(30, &["view", "input"]);
    let observed = runtime.block_on(async {
        let (_fresh_connection, mut fresh_control) = connected(&fresh_host, &credential).await;
        let observed =
            tokio::time::timeout(Duration::from_secs(2), old_control.recv_message()).await;
        fresh_control
            .send_message(&ControlMessage::list_displays())
            .await
            .unwrap();
        assert_eq!(
            tokio::time::timeout(deadline(), fresh_control.recv_message())
                .await
                .unwrap()
                .unwrap()
                .kind,
            MSG_DISPLAY_LIST
        );
        assert!(host_is_viewer_connected());
        observed
    });
    release.join().unwrap();
    let retirement_deadline = std::time::Instant::now() + Duration::from_millis(1_500);
    while old_runtime.strong_count() > 0 && std::time::Instant::now() < retirement_deadline {
        std::thread::sleep(Duration::from_millis(1));
    }
    assert_eq!(
        old_runtime.strong_count(),
        0,
        "retired listener retained its reactor"
    );
    assert!(
        observed.is_ok_and(|message| message.is_err()),
        "the retired listener dropped its queued close before reactor workers resumed"
    );
}

#[test]
fn relay_envelopes_only_select_a_current_owner_created_grant() {
    let _serial = crate::engine::lock_engine_tests();
    let host = HostFixture::start();
    assert!(matches!(
        host_relay_authorization("routing-only".into()),
        Err(LuminaFfiError::AuthFailed)
    ));
    let first_credential = host.invitation(30, &["view"]);
    let first: serde_json::Value =
        serde_json::from_str(&host_relay_authorization("routing-only".into()).unwrap()).unwrap();
    assert_eq!(first["luminaHostAuth"], 2);
    assert!(first.get("credential").is_none());
    assert!(first.get("permissions").is_none());
    let first_id = first["grantId"].as_str().unwrap();
    let grant = resolve_host_grant(first_id).unwrap();
    assert_eq!(grant.credential, first_credential.as_bytes());
    assert!(grant.allows("view"));
    assert!(!grant.allows("input"));
    let second_credential = host.invitation(30, &["view", "input"]);
    assert_ne!(first_credential, second_credential);
    assert!(resolve_host_grant(first_id).is_err());
    assert!(!host_grant_is_current(&grant));
    let second: serde_json::Value =
        serde_json::from_str(&host_relay_authorization("routing-only".into()).unwrap()).unwrap();
    let second_id = second["grantId"].as_str().unwrap();
    assert!(resolve_host_grant(second_id).unwrap().allows("input"));
    revoke_host_invitation().unwrap();
    assert!(resolve_host_grant(second_id).is_err());
    assert!(host_relay_authorization("routing-only".into()).is_err());
}

#[test]
fn input_only_actual_peer_cannot_dispatch_clipboard_json_to_host_callback() {
    let _serial = crate::engine::lock_engine_tests();
    let host = HostFixture::start();
    let runtime = tokio::runtime::Runtime::new().unwrap();
    let credential = host.invitation(30, &["view", "input"]);
    let (delivered, received) = std::sync::mpsc::channel();
    let (_release, blocked) = std::sync::mpsc::channel();
    set_host_input_callback(Box::new(BlockedInput {
        delivered,
        release: Mutex::new(blocked),
    }));
    runtime.block_on(async {
        let (_connection, mut control) = connected(&host, &credential).await;
        control
            .send_message(&ControlMessage::input(
                r#"{"type":"clipboard","text":"permission-bypass"}"#,
            ))
            .await
            .unwrap();
        control
            .send_message(&ControlMessage::input(
                r#"{"type":"text","text":"input-proof"}"#,
            ))
            .await
            .unwrap();
        let next = received.recv_timeout(deadline()).unwrap();
        assert!(
            next.contains("input-proof"),
            "MSG_INPUT bypassed clipboard permission at actual callback: {next}"
        );
    });
    *HOST_INPUT_CALLBACK.lock() = None;
}

#[test]
fn switching_direction_suppresses_queued_input_but_preserves_clipboard() {
    let _serial = crate::engine::lock_engine_tests();
    let host = HostFixture::start();
    let runtime = tokio::runtime::Runtime::new().unwrap();
    let credential = host.invitation(30, &["view", "input", "clipboard"]);
    let (delivered, received) = std::sync::mpsc::channel();
    let (release, blocked) = std::sync::mpsc::channel();
    set_host_input_callback(Box::new(BlockedInput {
        delivered,
        release: Mutex::new(blocked),
    }));
    let next = runtime.block_on(async {
        let (_connection, mut control) = connected(&host, &credential).await;
        control
            .send_message(&ControlMessage::input(
                r#"{"type":"text","text":"blocked-first"}"#,
            ))
            .await
            .unwrap();
        assert!(
            received
                .recv_timeout(deadline())
                .unwrap()
                .contains("blocked-first")
        );
        control
            .send_message(&ControlMessage::input(
                r#"{"type":"text","text":"queued-before-switch"}"#,
            ))
            .await
            .unwrap();
        control
            .send_message(&ControlMessage::clipboard("clipboard-after-switch"))
            .await
            .unwrap();
        control
            .send_message(&ControlMessage::switch_sides())
            .await
            .unwrap();
        control
            .send_message(&ControlMessage::list_displays())
            .await
            .unwrap();
        assert_eq!(
            tokio::time::timeout(deadline(), control.recv_message())
                .await
                .unwrap()
                .unwrap()
                .kind,
            MSG_DISPLAY_LIST
        );
        assert!(host_switched_sides());
        release.send(()).unwrap();
        let next = received.recv_timeout(deadline()).unwrap();
        control
            .send_message(&ControlMessage::switch_sides())
            .await
            .unwrap();
        control
            .send_message(&ControlMessage::list_displays())
            .await
            .unwrap();
        assert_eq!(
            tokio::time::timeout(deadline(), control.recv_message())
                .await
                .unwrap()
                .unwrap()
                .kind,
            MSG_DISPLAY_LIST
        );
        assert!(!host_switched_sides());
        control
            .send_message(&ControlMessage::input(
                r#"{"type":"text","text":"input-after-switch-back"}"#,
            ))
            .await
            .unwrap();
        let until = std::time::Instant::now() + deadline();
        loop {
            let delivered = received
                .recv_timeout(until.saturating_duration_since(std::time::Instant::now()))
                .unwrap();
            if delivered.contains("input-after-switch-back") {
                break;
            }
        }
        next
    });
    *HOST_INPUT_CALLBACK.lock() = None;
    assert!(
        next.contains("clipboard-after-switch"),
        "queued input was applied after direct control reversed: {next}"
    );
}

#[test]
fn sharing_direction_belongs_to_the_admitted_peer_across_replacement_and_restart() {
    let _serial = crate::engine::lock_engine_tests();
    let runtime = tokio::runtime::Runtime::new().unwrap();
    for boundary in ["replace-peer", "rotate-invitation", "restart-host"] {
        let mut host = HostFixture::start();
        let mut credential = host.invitation(30, &["view", "input"]);
        let (old_connection, mut old_control) = runtime.block_on(connected(&host, &credential));
        runtime.block_on(async {
            old_control
                .send_message(&ControlMessage::switch_sides())
                .await
                .unwrap();
            old_control
                .send_message(&ControlMessage::list_displays())
                .await
                .unwrap();
            assert_eq!(
                old_control.recv_message().await.unwrap().kind,
                MSG_DISPLAY_LIST
            );
        });
        assert!(host_switched_sides());
        match boundary {
            // A live viewer is never taken over, so the old one leaves first.
            "replace-peer" => old_connection.close(0, b"viewer moved to another device"),
            "rotate-invitation" => credential = host.invitation(30, &["view", "input"]),
            "restart-host" => {
                drop(host);
                host = HostFixture::start();
                credential = host.invitation(30, &["view", "input"]);
            }
            _ => {}
        }
        let (delivered, received) = std::sync::mpsc::channel();
        let (_release, blocked) = std::sync::mpsc::channel();
        set_host_input_callback(Box::new(BlockedInput {
            delivered,
            release: Mutex::new(blocked),
        }));
        runtime.block_on(async {
            let (_fresh_connection, mut fresh_control) = connected(&host, &credential).await;
            fresh_control
                .send_message(&ControlMessage::input(
                    r#"{"type":"text","text":"fresh-direction-owner"}"#,
                ))
                .await
                .unwrap();
            let delivered = received.recv_timeout(deadline()).expect(
                "a previous peer's reversed direction suppressed the new admitted owner's input",
            );
            assert!(
                delivered.contains("fresh-direction-owner"),
                "wrong peer callback after {boundary}"
            );
            assert!(
                !host_switched_sides(),
                "new direction inherited after {boundary}"
            );
            fresh_control
                .send_message(&ControlMessage::switch_sides())
                .await
                .unwrap();
            fresh_control
                .send_message(&ControlMessage::list_displays())
                .await
                .unwrap();
            assert_eq!(
                fresh_control.recv_message().await.unwrap().kind,
                MSG_DISPLAY_LIST
            );
            if boundary != "restart-host" {
                tokio::time::timeout(deadline(), old_control.recv_message())
                    .await
                    .unwrap()
                    .unwrap_err();
            }
            assert!(
                host_switched_sides(),
                "retired peer cleared the current owner's direction after {boundary}"
            );
        });
        *HOST_INPUT_CALLBACK.lock() = None;
    }
}

#[cfg(feature = "software-decode")]
struct DecodedPicture(std::sync::mpsc::Sender<crate::LuminaVideoFrame>);
#[cfg(feature = "software-decode")]
impl crate::FrameCallback for DecodedPicture {
    fn on_frame(&self, frame: crate::LuminaVideoFrame) {
        let _ = self.0.send(frame);
    }
}
#[cfg(feature = "software-decode")]
#[test]
fn public_owned_viewer_receives_the_embedded_hosts_actual_codec_and_picture() {
    let _serial = crate::engine::lock_engine_tests();
    let host = HostFixture::start();
    let credential = host.invitation(30, &["view", "input"]);
    let caps = lumina_core::capabilities::CapabilitySet {
        video_codec: lumina_core::capabilities::VideoCodec::Vp8,
        ..Default::default()
    };
    let mut json = serde_json::to_value(caps).unwrap();
    json["host_addr"] = host.address.to_string().into();
    json["cert_path"] = host.certificate.to_string_lossy().into_owned().into();
    let viewer = crate::NativeViewerSession::open(
        "real-public-embedded-viewer".into(),
        None,
        json.to_string(),
    )
    .unwrap();
    viewer.set_credential(Some(credential)).unwrap();
    // Production capture starts publishing once the host owns an authenticated
    // session. QUIC exposes the media stream to the viewer on its first write,
    // so the actual capture publisher must run while public connect is waiting.
    let source = lumina_capture::CapturedFrame::from_cpu_pixels(
        640,
        480,
        640 * 4,
        1_234_567,
        [120, 120, 120, 255].repeat(640 * 480),
        lumina_capture::PixelFormat::Rgba,
    );
    let packets = host
        .encoder
        .lock()
        .encode(
            &source,
            true,
            &lumina_encode::MotionMetrics {
                change_percentage: 0.0,
                luma_change_percentage: 0.0,
                motion_score: 0.0,
            },
        )
        .unwrap();
    std::thread::scope(|scope| {
        let capture = scope.spawn(move || {
            let deadline = Instant::now() + deadline();
            while !host_is_viewer_connected() {
                assert!(
                    Instant::now() < deadline,
                    "The host never admitted the real viewer"
                );
                std::thread::sleep(Duration::from_millis(5));
            }
            for packet in packets {
                host_send_video_packet(LuminaEncodedPacket {
                    width: packet.width,
                    height: packet.height,
                    timestamp_us: source.timestamp_us,
                    keyframe: packet.is_keyframe,
                    payload: packet.data,
                })
                .unwrap();
            }
        });
        let connection = viewer.connect();
        capture.join().unwrap();
        assert!(
            connection.is_ok(),
            "The real public owned viewer rejected the embedded host codec/profile: {connection:?}"
        );
    });
    assert_eq!(viewer.negotiated_video_codec().as_deref(), Some("VP8"));
    let (pictures, received) = std::sync::mpsc::channel();
    viewer
        .start_frame_pump(Box::new(DecodedPicture(pictures)))
        .unwrap();
    let picture = received
        .recv_timeout(deadline())
        .expect("The actual public viewer produced no decoded picture from the advertised encoder");
    assert_eq!(
        (picture.width, picture.height, picture.timestamp_us),
        (640, 480, 1_234_567)
    );
    assert_eq!(picture.data.len(), 640 * 480 * 4);
    viewer.disconnect().unwrap();
}

#[test]
fn owner_cannot_invite_a_viewer_until_actual_encoder_readiness_is_published() {
    let _serial = crate::engine::lock_engine_tests();
    let host = HostFixture::start();
    // Stop/restart removes readiness even though the old fixture's encoder still exists.
    stop_host().unwrap();
    start_host(
        "127.0.0.1:0".into(),
        host.certificate.to_string_lossy().into_owned(),
        30,
    )
    .unwrap();
    assert!(matches!(
        create_host_invitation(30, vec!["view".into()]),
        Err(LuminaFfiError::NegotiationFailed(_))
    ));
    assert!(host_relay_authorization("routing-only".into()).is_err());
    assert!(configure_host_video("unknown".into(), 640, 480, 4_000, 30).is_err());
    assert!(configure_host_video("VP8".into(), 8192, 8192, 4_000, 30).is_err());
    configure_host_video("VP8".into(), 640, 480, 4_000, 30).unwrap();
    assert!(create_host_invitation(30, vec!["view".into()]).is_ok());
}

#[test]
fn capture_publication_is_idle_without_an_admitted_owner_and_stops_with_host() {
    let _serial = crate::engine::lock_engine_tests();
    let host = HostFixture::start();
    let frame = || LuminaEncodedPacket {
        width: 640,
        height: 480,
        timestamp_us: 42,
        keyframe: true,
        payload: vec![1, 2, 3],
    };
    let result = host_send_video_packet(frame());
    assert!(
        result.is_ok(),
        "Running idle capture failed before any invitation: {result:?}"
    );
    let result = host_send_audio(vec![0; 960]);
    assert!(
        result.is_ok(),
        "Running idle audio failed before any invitation: {result:?}"
    );
    host.invitation(30, &["view"]);
    assert!(host_send_video_packet(frame()).is_ok());
    revoke_host_invitation().unwrap();
    assert!(host_send_video_packet(frame()).is_ok());
    assert!(host_send_audio(vec![0; 960]).is_ok());
    stop_host().unwrap();
    assert!(matches!(
        host_send_video_packet(frame()),
        Err(LuminaFfiError::NotInitialized)
    ));
    assert!(matches!(
        host_send_audio(vec![0; 960]),
        Err(LuminaFfiError::NotInitialized)
    ));
}

#[test]
fn actual_accepted_profile_is_applied_before_host_capture_admission() {
    let _serial = crate::engine::lock_engine_tests();
    let host = HostFixture::start();
    let credential = host.invitation(30, &["view"]);
    let runtime = tokio::runtime::Runtime::new().unwrap();
    runtime.block_on(async {
        let (_connection, mut control) = handshake(&host, &credential).await;
        let (_, _, accepted) =
            lumina_transport::session_intent::client_with_cursor_codec_and_profile(
                &mut control,
                lumina_core::control::StreamConfigPayload {
                    max_width: 320,
                    max_height: 240,
                    bitrate_kbps: 1_000,
                    max_fps: 15,
                    color_space: "SRGB".into(),
                },
            )
            .await
            .unwrap();
        assert_eq!((accepted.max_width, accepted.max_height), (320, 240));
        assert_eq!(control.recv_message().await.unwrap().kind, MSG_DISPLAY_LIST);
        let capture = host_stream_config();
        assert_eq!(
            (
                capture.max_width,
                capture.max_height,
                capture.bitrate_kbps,
                capture.max_fps
            ),
            (
                accepted.max_width,
                accepted.max_height,
                accepted.bitrate_kbps,
                accepted.max_fps
            ),
            "Host acknowledged a profile it never applied to actual capture"
        );
    });
}

struct DeferredPlatformInput {
    actions: std::sync::mpsc::Sender<Box<dyn FnOnce() + Send>>,
    applied: Arc<AtomicUsize>,
}
impl HostInputCallback for DeferredPlatformInput {
    fn on_input_json(&self, _json: String, admission: Arc<NativeHostInputAdmission>) {
        let applied = self.applied.clone();
        let _ = self.actions.send(Box::new(move || {
            if admission.is_current() {
                applied.fetch_add(1, Ordering::SeqCst);
            }
        }));
    }
}

#[test]
fn platform_handoff_cannot_apply_an_admitted_clipboard_after_grant_rotation() {
    let _serial = crate::engine::lock_engine_tests();
    let host = HostFixture::start();
    let runtime = tokio::runtime::Runtime::new().unwrap();
    let credential = host.invitation(30, &["view", "clipboard"]);
    let (actions, received) = std::sync::mpsc::channel();
    let applied = Arc::new(AtomicUsize::new(0));
    set_host_input_callback(Box::new(DeferredPlatformInput {
        actions,
        applied: applied.clone(),
    }));
    runtime.block_on(async {
        let (_connection, mut control) = connected(&host, &credential).await;
        control
            .send_message(&ControlMessage::clipboard("retired-platform-write"))
            .await
            .unwrap();
        let deferred = received.recv_timeout(deadline()).unwrap();
        let fresh_credential = host.invitation(30, &["view", "clipboard"]);
        deferred();
        assert_eq!(
            applied.load(Ordering::SeqCst),
            0,
            "A deferred platform callback applied revoked clipboard authority"
        );
        let (_fresh, mut fresh_control) = connected(&host, &fresh_credential).await;
        fresh_control
            .send_message(&ControlMessage::clipboard("current-platform-write"))
            .await
            .unwrap();
        received.recv_timeout(deadline()).unwrap()();
        assert_eq!(applied.load(Ordering::SeqCst), 1);
    });
    *HOST_INPUT_CALLBACK.lock() = None;
}

#[test]
fn admitted_viewer_keyframe_recovery_keeps_the_host_connection_open() {
    let _serial = crate::engine::lock_engine_tests();
    let host = HostFixture::start();
    let runtime = tokio::runtime::Runtime::new().unwrap();
    let credential = host.invitation(30, &["view"]);
    runtime.block_on(async {
        let (_connection, mut control) = connected(&host, &credential).await;
        assert!(
            host_take_keyframe_request(),
            "Newly admitted viewer received no initial keyframe request"
        );
        assert!(!host_take_keyframe_request());
        control
            .send_message(&ControlMessage {
                kind: lumina_core::control::MSG_REQUEST_KEYFRAME,
                payload: Vec::new(),
            })
            .await
            .unwrap();
        control
            .send_message(&ControlMessage::list_displays())
            .await
            .unwrap();
        let response = tokio::time::timeout(deadline(), control.recv_message())
            .await
            .unwrap();
        assert!(
            response.is_ok(),
            "Legitimate authenticated video recovery closed the host: {response:?}"
        );
        assert_eq!(response.unwrap().kind, MSG_DISPLAY_LIST);
        assert!(
            host_take_keyframe_request(),
            "Authenticated recovery was not forwarded to actual capture"
        );
        assert!(!host_take_keyframe_request());
    });
}

#[test]
fn admitted_old_control_cannot_mutate_the_replacement_direct_session() {
    let _serial = crate::engine::lock_engine_tests();
    let host = HostFixture::start();
    let runtime = tokio::runtime::Runtime::new().unwrap();
    let credential = host.invitation(30, &["view", "input"]);
    runtime.block_on(async {
        let (old_connection, mut old_control) = connected(&host, &credential).await;
        let pause = Arc::new(ControlDispatchPause {
            entered: tokio::sync::Semaphore::new(0),
            resume: tokio::sync::Semaphore::new(0),
            finished: tokio::sync::Semaphore::new(0),
        });
        *CONTROL_DISPATCH_PAUSE.lock() = Some((MSG_SWITCH_SIDES, pause.clone()));
        old_control
            .send_message(&ControlMessage::switch_sides())
            .await
            .unwrap();
        tokio::time::timeout(deadline(), pause.entered.acquire())
            .await
            .unwrap()
            .unwrap()
            .forget();
        // Keep the same invitation to exercise session replacement, independently
        // of grant revocation. The old action already passed its initial guard.
        // A live viewer is never taken over, so the old one leaves first.
        old_connection.close(0, b"viewer moved to another device");
        let (_replacement, mut fresh_control) = connected(&host, &credential).await;
        assert!(!host_switched_sides());
        pause.resume.add_permits(1);
        tokio::time::timeout(deadline(), pause.finished.acquire())
            .await
            .unwrap()
            .unwrap()
            .forget();
        tokio::time::timeout(deadline(), old_control.recv_message())
            .await
            .unwrap()
            .unwrap_err();
        assert!(
            !host_switched_sides(),
            "An admitted old peer changed replacement control ownership"
        );
        fresh_control
            .send_message(&ControlMessage::switch_sides())
            .await
            .unwrap();
        fresh_control
            .send_message(&ControlMessage::list_displays())
            .await
            .unwrap();
        assert_eq!(
            tokio::time::timeout(deadline(), fresh_control.recv_message())
                .await
                .unwrap()
                .unwrap()
                .kind,
            MSG_DISPLAY_LIST
        );
        assert!(
            host_switched_sides(),
            "The current admitted peer could not change control ownership"
        );
    });
    *CONTROL_DISPATCH_PAUSE.lock() = None;
}

#[test]
fn admitted_old_recovery_cannot_request_a_replacement_session_keyframe() {
    let _serial = crate::engine::lock_engine_tests();
    let host = HostFixture::start();
    let runtime = tokio::runtime::Runtime::new().unwrap();
    let credential = host.invitation(30, &["view"]);
    runtime.block_on(async {
        let (old_connection, mut old_control) = connected(&host, &credential).await;
        assert!(host_take_keyframe_request());
        let pause = Arc::new(ControlDispatchPause {
            entered: tokio::sync::Semaphore::new(0),
            resume: tokio::sync::Semaphore::new(0),
            finished: tokio::sync::Semaphore::new(0),
        });
        *CONTROL_DISPATCH_PAUSE.lock() = Some((MSG_REQUEST_KEYFRAME, pause.clone()));
        old_control
            .send_message(&ControlMessage {
                kind: MSG_REQUEST_KEYFRAME,
                payload: Vec::new(),
            })
            .await
            .unwrap();
        tokio::time::timeout(deadline(), pause.entered.acquire())
            .await
            .unwrap()
            .unwrap()
            .forget();
        // A live viewer is never taken over, so the old one leaves first.
        old_connection.close(0, b"viewer moved to another device");
        let (_replacement, mut fresh_control) = connected(&host, &credential).await;
        assert!(host_take_keyframe_request());
        assert!(!host_take_keyframe_request());
        pause.resume.add_permits(1);
        tokio::time::timeout(deadline(), pause.finished.acquire())
            .await
            .unwrap()
            .unwrap()
            .forget();
        assert!(
            !host_take_keyframe_request(),
            "An admitted old peer changed replacement encoder recovery"
        );
        fresh_control
            .send_message(&ControlMessage {
                kind: MSG_REQUEST_KEYFRAME,
                payload: Vec::new(),
            })
            .await
            .unwrap();
        fresh_control
            .send_message(&ControlMessage::list_displays())
            .await
            .unwrap();
        assert_eq!(
            tokio::time::timeout(deadline(), fresh_control.recv_message())
                .await
                .unwrap()
                .unwrap()
                .kind,
            MSG_DISPLAY_LIST
        );
        assert!(host_take_keyframe_request());
    });
    *CONTROL_DISPATCH_PAUSE.lock() = None;
}

// Real embedded receiver/wire contract: a byte count, including zero, is not a terminal result.
#[test]
fn actual_host_empty_upload_acknowledges_committed_completion() {
    let _serial = crate::engine::lock_engine_tests();
    let host = HostFixture::start();
    let runtime = tokio::runtime::Runtime::new().unwrap();
    let credential = host.invitation(30, &["view", "file_transfer"]);
    let directory = FileStatusDirectory::new(host.address.port());
    let id = format!("empty_status_{}", host.address.port());
    runtime.block_on(async {
        let (_connection, mut control) = connected(&host, &credential).await;
        let start = lumina_core::control::FileStartPayload {
            transfer_id: id.clone(),
            file_name: "empty.txt".into(),
            total_bytes: 0,
            direction: "upload".into(),
            remote_path: None,
        };
        control
            .send_message(&ControlMessage::file_start(&start))
            .await
            .unwrap();
        control
            .send_message(&ControlMessage::file_chunk(&id, 0, &[], true))
            .await
            .unwrap();
        let response = read_terminal_file_response(&mut control, &id).await;
        assert_eq!(
            response["state"], "completed",
            "receiver must confirm successful EOF, not only ACK zero bytes"
        );
        assert_eq!(response["total_bytes"], 0);
        let path = directory.path.join(format!("{id}_empty.txt"));
        assert!(
            path.is_file(),
            "completion must follow actual committed file creation"
        );
        assert_eq!(std::fs::metadata(path).unwrap().len(), 0);
    });
}

#[test]
fn actual_host_incomplete_upload_and_unknown_chunk_return_terminal_failure() {
    let _serial = crate::engine::lock_engine_tests();
    let host = HostFixture::start();
    let runtime = tokio::runtime::Runtime::new().unwrap();
    let credential = host.invitation(30, &["view", "file_transfer"]);
    let directory = FileStatusDirectory::new(host.address.port());
    let id = format!("short_status_{}", host.address.port());
    runtime.block_on(async {
        let (_connection, mut control) = connected(&host, &credential).await;
        let start = lumina_core::control::FileStartPayload {
            transfer_id: id.clone(),
            file_name: "short.txt".into(),
            total_bytes: 4,
            direction: "upload".into(),
            remote_path: None,
        };
        control
            .send_message(&ControlMessage::file_start(&start))
            .await
            .unwrap();
        control
            .send_message(&ControlMessage::file_chunk(&id, 0, b"ab", true))
            .await
            .unwrap();
        let response = read_terminal_file_response(&mut control, &id).await;
        assert_eq!(
            response["state"], "failed",
            "incomplete EOF must never be reported as completion or progress only"
        );
        assert_eq!(response["error"], "incomplete");
        assert!(!directory.path.join(format!("{id}_short.txt")).exists());
        let unknown = format!("unknown_status_{}", host.address.port());
        control
            .send_message(&ControlMessage::file_chunk(&unknown, 0, &[], true))
            .await
            .unwrap();
        let response = read_terminal_file_response(&mut control, &unknown).await;
        assert_eq!(
            response["state"], "failed",
            "unknown zero-byte transfer cannot complete"
        );
        assert_eq!(response["error"], "unknown_transfer");
    });
}

async fn read_terminal_file_response(control: &mut ControlStream, id: &str) -> serde_json::Value {
    loop {
        let message = tokio::time::timeout(deadline(), control.recv_message())
            .await
            .expect("real receiver did not return a file response")
            .unwrap();
        if message.kind != MSG_FILE_ACK {
            continue;
        }
        let response: serde_json::Value = serde_json::from_slice(&message.payload).unwrap();
        if response["transfer_id"] != id {
            continue;
        }
        assert!(
            response.get("state").is_some(),
            "actual FILE_ACK has no typed completion/failure state: byte count is insufficient"
        );
        if matches!(
            response["state"].as_str(),
            Some("completed" | "failed" | "cancelled")
        ) {
            return response;
        }
    }
}

struct FileStatusDirectory {
    path: PathBuf,
    previous: PathBuf,
}
impl FileStatusDirectory {
    fn new(port: u16) -> Self {
        let previous = lumina_core::file_transfer::incoming_directory().unwrap();
        let path =
            std::env::temp_dir().join(format!("lumina-file-status-{}-{port}", std::process::id()));
        std::fs::create_dir_all(&path).unwrap();
        lumina_core::file_transfer::set_incoming_directory(&path).unwrap();
        Self { path, previous }
    }
}
impl Drop for FileStatusDirectory {
    fn drop(&mut self) {
        let _ = lumina_core::file_transfer::set_incoming_directory(&self.previous);
        let _ = std::fs::remove_dir_all(&self.path);
    }
}

/// One invitation, one viewer place: another holder of the invitation cannot
/// take over a connected viewer, but replaces one whose network went silent.
#[test]
fn a_live_viewer_is_not_taken_over_but_a_silent_one_is_replaced() {
    let _serial = crate::engine::lock_engine_tests();
    let host = HostFixture::start();
    let credential = host.invitation(60, &["view", "input"]);
    let runtime = tokio::runtime::Runtime::new().unwrap();

    // The first viewer runs on its own runtime so it can later go silent
    // without sending a close.
    let first_runtime = tokio::runtime::Runtime::new().unwrap();
    let (first_connection, _first_control) = first_runtime.block_on(connected(&host, &credential));

    runtime.block_on(async {
        let (second, mut second_control) = handshake(&host, &credential).await;
        lumina_transport::session_intent::client_with_cursor_codec_and_profile(
            &mut second_control,
            lumina_core::control::StreamConfigPayload {
                max_width: 640,
                max_height: 480,
                bitrate_kbps: 4_000,
                max_fps: 30,
                color_space: "SRGB".into(),
            },
        )
        .await
        .unwrap();
        // The host checks the current viewer before opening any video.
        let video = tokio::time::timeout(
            listener::REPLACEMENT_LIVENESS_WINDOW + deadline(),
            second.accept_video_stream(),
        )
        .await
        .expect("the second viewer gets an answer");
        assert!(video.is_err(), "a live viewer must not be taken over");
        assert!(!first_connection.is_closed());
        assert!(host_is_viewer_connected());
        second.close(0, b"refused");
    });

    // The first viewer's network drops: no close packet, no traffic.
    drop(first_runtime);
    runtime.block_on(async {
        let (_third, _third_control) = connected(&host, &credential).await;
    });
    assert!(host_is_viewer_connected());
}

/// Setup runs beside the accept loop: a peer that connects and then says
/// nothing does not delay the next viewer.
#[test]
fn a_stalled_unauthenticated_peer_does_not_delay_the_next_viewer() {
    let _serial = crate::engine::lock_engine_tests();
    let host = HostFixture::start();
    let credential = host.invitation(30, &["view", "input"]);
    let runtime = tokio::runtime::Runtime::new().unwrap();
    runtime.block_on(async {
        let client = QuicClient::with_trusted_cert(
            QuicConfig {
                bind_addr: "127.0.0.1:0".parse().unwrap(),
                ..Default::default()
            },
            &tls::load_certificate(&host.certificate).unwrap(),
        )
        .unwrap();
        // Connected at the QUIC level, but never opens its control stream.
        let _silent = client.connect(host.address).await.unwrap();
        let started = std::time::Instant::now();
        let (_viewer, _control) = connected(&host, &credential).await;
        assert!(
            started.elapsed() < Duration::from_secs(2),
            "the next viewer waited {:?} behind a silent peer",
            started.elapsed()
        );
    });
}
