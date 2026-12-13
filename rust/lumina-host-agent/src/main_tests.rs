struct SupervisedDirectPeer {
    client_connection: lumina_transport::quic::QuicConnection,
    client_control: lumina_transport::quic::ControlStream,
    host_connection: lumina_transport::quic::QuicConnection,
    host_control: lumina_transport::quic::ControlStream,
    _supervisor: TrustSupervisorGuard,
}

async fn supervised_direct_peer(
    server: Arc<QuicServer>,
    trust: Arc<trust_store::LiveTrustState>,
    credential: &[u8],
) -> SupervisedDirectPeer {
    let accepting = server.clone();
    let host = tokio::spawn(async move {
        let connection = accepting.accept().await.unwrap();
        let mut control = connection.accept_control_stream().await.unwrap();
        let identity = lumina_transport::HostIdentity::new(accepting.identity()).unwrap();
        let host = lumina_transport::handshake::HostProof {
            identity: &identity,
            channel_binding: connection.handshake_channel_binding().unwrap(),
        };
        let (authenticated, admitted_grant) =
            authenticate_direct_control(&mut control, Some(host), &trust)
                .await
                .unwrap();
        assert!(
            authenticated.bound,
            "a pinned viewer runs the bound handshake"
        );
        let guard = spawn_trust_supervisor(
            trust,
            admitted_grant,
            "actual-direct-grant-fixture".into(),
            connection.clone(),
        );
        (connection, control, guard)
    });
    let client = lumina_transport::QuicClient::new(
        QuicConfig {
            bind_addr: "127.0.0.1:0".parse().unwrap(),
            ..QuicConfig::default()
        },
        server.identity(),
    )
    .unwrap();
    let client_connection = client.connect(server.local_addr().unwrap()).await.unwrap();
    let mut client_control = client_connection.open_control_stream().await.unwrap();
    let pin = lumina_transport::HostPin::new(server.identity().cert().to_vec()).unwrap();
    lumina_transport::client_handshake_pinned(
        &mut client_control,
        &client_connection,
        credential,
        &pin,
    )
    .await
    .unwrap();
    let (host_connection, host_control, supervisor) = host.await.unwrap();
    assert!(client_control.crypto_enabled() && host_control.crypto_enabled());
    SupervisedDirectPeer {
        client_connection,
        client_control,
        host_connection,
        host_control,
        _supervisor: supervisor,
    }
}

async fn direct_grant_change_retires_only_its_admitted_peer(rotate: bool) {
    let _ = rustls::crypto::ring::default_provider().install_default();
    let server = Arc::new(
        QuicServer::new(QuicConfig {
            bind_addr: "127.0.0.1:0".parse().unwrap(),
            ..QuicConfig::default()
        })
        .unwrap(),
    );
    let root = std::env::temp_dir().join(format!(
        "lumina-direct-grant-change-{}-{rotate}",
        std::process::id()
    ));
    let _ = std::fs::remove_dir_all(&root);
    let path = root.join("trust.json");
    let mut store =
        DeviceTrustStore::load_or_migrate(&path, server.identity().cert().as_ref(), None).unwrap();
    let affected_secret = generate_device_credential().unwrap();
    let unaffected_secret = generate_device_credential().unwrap();
    let scopes = vec!["view".into(), "input".into()];
    store
        .enroll("affected", "Affected", &affected_secret, &scopes)
        .unwrap();
    store
        .enroll("unaffected", "Unaffected", &unaffected_secret, &scopes)
        .unwrap();
    let trust = Arc::new(trust_store::LiveTrustState::new(store, None));
    let mut affected =
        supervised_direct_peer(server.clone(), trust.clone(), affected_secret.as_bytes()).await;
    let mut unaffected =
        supervised_direct_peer(server.clone(), trust, unaffected_secret.as_bytes()).await;
    let mut editor =
        DeviceTrustStore::load_or_migrate(&path, server.identity().cert().as_ref(), None).unwrap();
    if rotate {
        editor
            .rotate("affected", &generate_device_credential().unwrap())
            .unwrap();
    } else {
        editor
            .enroll("affected", "Affected", &affected_secret, &["view".into()])
            .unwrap();
    }
    let retirement = tokio::time::timeout(
        Duration::from_secs(3),
        affected.client_control.recv_message(),
    )
    .await;
    assert!(
        retirement.is_ok_and(|result| result.is_err()),
        "an authenticated peer parked on controls must retire when its admitted credential or scopes change"
    );
    // The unaffected peer still transfers an actual encrypted record.
    unaffected
        .host_control
        .send_message(&lumina_core::control::ControlMessage {
            kind: lumina_core::control::MSG_DESKTOP_IDLE,
            payload: vec![],
        })
        .await
        .unwrap();
    let response = tokio::time::timeout(
        Duration::from_secs(1),
        unaffected.client_control.recv_message(),
    )
    .await
    .unwrap()
    .unwrap();
    assert_eq!(response.kind, lumina_core::control::MSG_DESKTOP_IDLE);
    affected.host_connection.close(0, b"fixture complete");
    affected.client_connection.close(0, b"fixture complete");
    unaffected.host_connection.close(0, b"fixture complete");
    unaffected.client_connection.close(0, b"fixture complete");
    drop((affected, unaffected));
    std::fs::remove_dir_all(root).unwrap();
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn direct_peer_rotation_retires_only_the_affected_parked_session() {
    direct_grant_change_retires_only_its_admitted_peer(true).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn direct_peer_scope_reduction_retires_only_the_affected_parked_session() {
    direct_grant_change_retires_only_its_admitted_peer(false).await;
}

#[test]
fn moq_relay_cli_accepts_only_loopback_https_or_moqt_urls() {
    for value in [
        "https://127.0.0.1:4443/",
        "moqt://127.0.0.1:4443/",
        "moqt://[::1]:4443/",
        "localhost:4443",
    ] {
        let parsed = Args::try_parse_from(["lumina-host-agent", "--moq-relay", value])
            .unwrap_or_else(|error| panic!("{value} should parse: {error}"));
        assert!(parsed.moq_relay.unwrap().host().is_some());
    }
    let localhost = Args::try_parse_from(["lumina-host-agent", "--moq-relay", "localhost:4443"])
        .unwrap()
        .moq_relay
        .unwrap();
    assert_eq!(localhost.as_str(), "https://127.0.0.1:4443/");

    for value in [
        "https://moq.example.test/",
        "https://192.0.2.10:4443/",
        "moqt://192.0.2.10:4443/",
        "http://127.0.0.1:4443/",
        "https://user@127.0.0.1:4443/",
        "https://127.0.0.1:0/",
        "not a url",
    ] {
        assert!(
            Args::try_parse_from(["lumina-host-agent", "--moq-relay", value]).is_err(),
            "{value} must be rejected"
        );
    }
}

#[test]
fn application_cli_can_require_pairing_without_an_endpoint_password() {
    let parsed = Args::try_parse_from([
        "lumina-host-agent",
        "--require-pairing",
        "--relay-routing-password-file",
        "/tmp/unused-routing-only-secret",
    ]);
    assert!(
        parsed.is_ok(),
        "application sharing must accept the modern pairing and independent routing options"
    );
    let args = parsed.unwrap();
    assert!(args.require_pairing);
    assert!(args.device_password.is_none() && args.device_password_file.is_none());
}

#[test]
fn pairing_export_keeps_endpoint_identity_and_routing_credentials_separate() {
    let identity = tls::generate_self_signed().unwrap();
    let root = std::env::temp_dir().join(format!("lumina-routed-export-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&root);
    std::fs::create_dir_all(&root).unwrap();
    let routing = root.join("routing-only");
    let output = root.join("pairing.lumina");
    sharing_service::write_test_private_file(&routing, b"relay-known-routing-secret");
    let args = Args::try_parse_from([
        "lumina-host-agent",
        "--pairing-device-id",
        "independent-viewer",
        "--advertise-address",
        "192.0.2.1:4433",
        "--export-pairing",
        output.to_str().unwrap(),
        "--relay",
        "https://relay.example.test/",
        "--relay-device-id",
        "123456789",
        "--relay-routing-password-file",
        routing.to_str().unwrap(),
        "--allow-theme",
    ])
    .unwrap();
    let mut store =
        DeviceTrustStore::load_or_migrate(root.join("trust.json"), identity.cert().as_ref(), None)
            .unwrap();
    export_pairing_profile(&args, &identity, &mut store).unwrap();
    let file = std::fs::read_to_string(&output).unwrap();
    let bytes = base64::engine::general_purpose::URL_SAFE_NO_PAD
        .decode(file.trim().strip_prefix("lumina://host?data=").unwrap())
        .unwrap();
    let payload: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
    assert_eq!(payload["platform"].as_str(), Some(std::env::consts::OS));
    assert_eq!(payload["relayDeviceId"].as_str(), Some("123456789"));
    assert_eq!(
        payload["relayUrl"].as_str(),
        Some("https://relay.example.test/")
    );
    assert!(payload["relayRoutingPassword"].as_str() == Some("relay-known-routing-secret"));
    let enrolled = store.active_credentials();
    assert_eq!(enrolled.len(), 1);
    assert_eq!(enrolled[0].device_id, "independent-viewer");
    assert!(payload["credential"].as_str().unwrap().as_bytes() == enrolled[0].credential);
    assert!(payload["credential"] != payload["relayRoutingPassword"]);
    assert!(
        payload["certificate"].as_str().unwrap()
            == base64::engine::general_purpose::STANDARD.encode(identity.cert().as_ref())
    );
    let permissions = payload["permissions"].as_array().unwrap();
    assert!(permissions.contains(&serde_json::json!("theme")));
    assert!(!permissions.contains(&serde_json::json!("app_launch")));
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        assert_eq!(
            std::fs::metadata(output).unwrap().permissions().mode() & 0o777,
            0o600
        );
    }
    std::fs::remove_dir_all(root).unwrap();
}

#[test]
fn invalid_routing_cannot_leave_an_enrolled_partial_pairing() {
    let identity = tls::generate_self_signed().unwrap();
    let root = std::env::temp_dir().join(format!("lumina-invalid-route-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&root);
    let output = root.join("pairing.lumina");
    let mut args = Args::try_parse_from([
        "lumina-host-agent",
        "--pairing-device-id",
        "independent-viewer",
        "--advertise-address",
        "127.0.0.1:4433",
        "--export-pairing",
        output.to_str().unwrap(),
        "--relay",
        "https://relay.example.test/",
        "--relay-device-id",
        "123456789",
    ])
    .unwrap();
    let mut store =
        DeviceTrustStore::load_or_migrate(root.join("trust.json"), identity.cert().as_ref(), None)
            .unwrap();
    for (id, url) in [
        ("123", "https://relay.example.test/"),
        ("123456789", "http://localhost.attacker.test/"),
        ("123456789", "https://user:password@relay.example.test/"),
    ] {
        args.relay_device_id = Some(id.into());
        args.relay = Some(url.into());
        assert!(export_pairing_profile(&args, &identity, &mut store).is_err());
        assert_eq!(store.list().count(), 0);
        assert!(!output.exists());
    }
    std::fs::remove_dir_all(root).unwrap();
}

#[test]
fn private_routing_file_is_bounded_and_rejects_public_or_linked_data() {
    let root = std::env::temp_dir().join(format!("lumina-routing-file-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&root);
    std::fs::create_dir_all(&root).unwrap();
    let path = root.join("routing");
    sharing_service::write_test_private_file(&path, &vec![b'x'; 4097]);
    assert!(read_private_credential(&path).is_err());
    sharing_service::write_test_private_file(&path, b"routing-only\n");
    assert!(read_private_credential(&path).is_ok());
    #[cfg(unix)]
    {
        use std::os::unix::fs::{PermissionsExt, symlink};
        symlink(&path, root.join("link")).unwrap();
        assert!(read_private_credential(&root.join("link")).is_err());
        std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o644)).unwrap();
        assert!(read_private_credential(&path).is_err());
    }
    std::fs::remove_dir_all(root).unwrap();
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn unpaired_application_listener_rejects_empty_credentials() {
    let _ = rustls::crypto::ring::default_provider().install_default();
    let server = Arc::new(
        QuicServer::new(QuicConfig {
            bind_addr: "127.0.0.1:0".parse().unwrap(),
            ..QuicConfig::default()
        })
        .unwrap(),
    );
    let root =
        std::env::temp_dir().join(format!("lumina-unpaired-listener-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&root);
    let store = DeviceTrustStore::load_or_migrate(
        root.join("trust.json"),
        server.identity().cert().as_ref(),
        None,
    )
    .unwrap();
    let mut args = Args::try_parse_from(["lumina-host-agent", "--require-pairing"]).unwrap();
    assert!(!anonymous_development_allowed(&args, &store).unwrap());
    args.moq_relay = Some("https://127.0.0.1:4443/".parse().unwrap());
    assert!(anonymous_development_allowed(&args, &store).is_err());
    args.moq_relay = None;
    args.require_pairing = false;
    assert!(
        anonymous_development_allowed(&args, &store).is_err(),
        "a bare LAN listener never starts anonymously"
    );
    args.bind = "127.0.0.1:4433".parse().unwrap();
    assert!(anonymous_development_allowed(&args, &store).unwrap());
    let trust = Arc::new(trust_store::LiveTrustState::new(store, None));
    let (accepted, id, encrypted) = real_direct_authentication(server, trust, b"").await;
    assert!(!accepted && id.is_none() && !encrypted);
    std::fs::remove_dir_all(root).unwrap();
}

#[test]
fn pairing_export_refuses_the_legacy_relay_known_secret() {
    let identity = tls::generate_self_signed().unwrap();
    let root = std::env::temp_dir().join(format!("lumina-legacy-export-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&root);
    let output = root.join("pairing.lumina");
    let args = Args::try_parse_from([
        "lumina-host-agent",
        "--device-password",
        "relay-known-routing-secret",
        "--advertise-address",
        "127.0.0.1:4433",
        "--export-pairing",
        output.to_str().unwrap(),
    ])
    .unwrap();
    let mut store = DeviceTrustStore::load_or_migrate(
        root.join("trust.json"),
        identity.cert().as_ref(),
        args.device_password.as_deref(),
    )
    .unwrap();
    assert!(
        export_pairing_profile(&args, &identity, &mut store).is_err(),
        "pairing export must require independent device enrollment"
    );
    assert!(!output.exists());
    std::fs::remove_dir_all(root).unwrap();
}

async fn real_direct_authentication(
    server: Arc<lumina_transport::QuicServer>,
    trust: Arc<trust_store::LiveTrustState>,
    credential: &[u8],
) -> (bool, Option<String>, bool) {
    let accepting = server.clone();
    let host = tokio::spawn(async move {
        let connection = accepting.accept().await.unwrap();
        let mut control = connection.accept_control_stream().await.unwrap();
        let identity = lumina_transport::HostIdentity::new(accepting.identity()).unwrap();
        let host = lumina_transport::handshake::HostProof {
            identity: &identity,
            channel_binding: connection.handshake_channel_binding().unwrap(),
        };
        let result = authenticate_direct_control(&mut control, Some(host), &trust).await;
        let id = result
            .as_ref()
            .ok()
            .map(|(auth, _)| auth.credential_id.clone());
        let rejected = matches!(result, Err(lumina_core::error::LuminaError::Auth(_)));
        if rejected {
            connection.close_authentication_failed();
        } else if result.is_err() {
            connection.close(0, b"pairing required");
        }
        (connection, control, id, rejected)
    });
    let client = lumina_transport::QuicClient::new(
        QuicConfig {
            bind_addr: "127.0.0.1:0".parse().unwrap(),
            ..QuicConfig::default()
        },
        server.identity(),
    )
    .unwrap();
    let connection = client.connect(server.local_addr().unwrap()).await.unwrap();
    let mut control = connection.open_control_stream().await.unwrap();
    let pin = lumina_transport::HostPin::new(server.identity().cert().to_vec()).unwrap();
    let result = tokio::time::timeout(
        Duration::from_secs(3),
        lumina_transport::client_handshake_pinned(&mut control, &connection, credential, &pin),
    )
    .await
    .expect("the actual direct listener must complete or reject authentication");
    let (host_connection, host_control, id, rejected) = host.await.unwrap();
    if rejected {
        assert!(
            matches!(result, Err(lumina_core::error::LuminaError::Auth(_))),
            "the real direct host pairing denial must stay typed on the viewer"
        );
    }
    let encrypted = host_control.crypto_enabled() && control.crypto_enabled();
    host_connection.close(0, b"fixture complete");
    (result.is_ok(), id, encrypted)
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn direct_listener_rejects_relay_known_legacy_but_accepts_independent_pairing() {
    let _ = rustls::crypto::ring::default_provider().install_default();
    let server = Arc::new(
        QuicServer::new(QuicConfig {
            bind_addr: "127.0.0.1:0".parse().unwrap(),
            ..QuicConfig::default()
        })
        .unwrap(),
    );
    let root = std::env::temp_dir().join(format!("lumina-direct-pairing-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&root);
    let mut store = DeviceTrustStore::load_or_migrate(
        root.join("device-trust.json"),
        server.identity().cert().as_ref(),
        Some("relay-known-routing-secret"),
    )
    .unwrap();
    let independent = generate_device_credential().unwrap();
    store
        .enroll(
            "independent-viewer",
            "Viewer",
            &independent,
            &["view".into()],
        )
        .unwrap();
    // Renaming a migrated credential is not independent enrollment.
    store
        .enroll(
            "renamed-legacy",
            "Old viewer",
            "relay-known-routing-secret",
            &["view".into()],
        )
        .unwrap();
    let trust = Arc::new(trust_store::LiveTrustState::new(store, None));
    let (accepted, id, encrypted) =
        real_direct_authentication(server.clone(), trust.clone(), independent.as_bytes()).await;
    assert!(accepted && encrypted);
    assert_eq!(id.as_deref(), Some("independent-viewer"));
    let (accepted, id, encrypted) =
        real_direct_authentication(server.clone(), trust.clone(), b"relay-known-routing-secret")
            .await;
    assert!(
        !accepted && id.is_none() && !encrypted,
        "relay-known legacy credentials must not authenticate the production direct listener"
    );
    let mut editor = DeviceTrustStore::load_or_migrate(
        root.join("device-trust.json"),
        server.identity().cert().as_ref(),
        None,
    )
    .unwrap();
    editor.revoke(trust_store::LEGACY_DEVICE_ID).unwrap();
    let (accepted, id, encrypted) =
        real_direct_authentication(server, trust, b"relay-known-routing-secret").await;
    assert!(
        !accepted && id.is_none() && !encrypted,
        "revoking the retained legacy record cannot revive a renamed copy"
    );
    std::fs::remove_dir_all(root).unwrap();
}

#[test]
fn viewer_failure_is_scoped_and_capture_recovery_requires_encoded_delivery() {
    let host = SharingState::new(None, serde_json::json!({}));
    let first = host.viewer();
    let second = host.viewer();
    first.set_video(VideoServiceStatus::ready());
    assert!(host.video_ready());
    second.set_video(VideoServiceStatus::failed("encoder unavailable"));
    assert!(host.video_ready());
    host.set_video(VideoServiceStatus::failed("capture unavailable"));
    first.set_video(VideoServiceStatus::ready());
    assert!(!host.video_offered());
    host.set_video(VideoServiceStatus::initializing());
    assert!(host.video_offered());
    assert!(!host.video_ready());
    first.set_video(VideoServiceStatus::ready());
    assert!(host.video_ready());
    assert!(!second.video_ready());
}

use super::*;
use crate::capture_policy::*;
use crate::direct_session::*;
use crate::frame_analysis::FrameAnalysis;
use crate::pairing_cli::*;
use crate::sharing_state::*;
use crate::trust_store::{DeviceTrustStore, TrustedCredential};
use base64::Engine as _;
use lumina_capture::{CapturedFrame, FrameDiffer};
use lumina_encode::video::{PendingOutput, VideoEncoderBackend, VideoEncoderConfig};
use lumina_encode::{MotionMetrics, compute_motion_diff};
use lumina_transport::quic::{QuicConfig, QuicServer};
use lumina_transport::tls;
use std::path::PathBuf;
use std::time::Duration;

#[test]
fn video_status_transitions_are_truthful() {
    // init -> ready
    let initializing = VideoServiceStatus::initializing();
    assert!(!initializing.is_ready());
    let ready = VideoServiceStatus::ready();
    assert!(ready.is_ready());
    assert_eq!(ready.reason, None);
    assert_eq!(VideoServiceState::Ready.as_str(), "ready");

    // init -> failed(reason)
    let failed = VideoServiceStatus::failed("encoder failed at startup");
    assert!(!failed.is_ready());
    assert_eq!(failed.state, VideoServiceState::Failed);
    assert_eq!(failed.reason.as_deref(), Some("encoder failed at startup"));
    assert_eq!(VideoServiceState::Failed.as_str(), "failed");
    assert_eq!(VideoServiceState::Initializing.as_str(), "initializing");
}

#[test]
fn capture_open_failures_report_stopped_state_without_retargeting() {
    // Below the threshold the worker keeps initializing/retrying.
    for failures in 0..CAPTURE_FAILURE_REPORT_AT {
        assert_eq!(capture_open_failure_status(failures, 2, "no signal"), None);
    }
    // At and past the threshold the video service is stopped with the
    // requested display and underlying error in the reason...
    let status = capture_open_failure_status(CAPTURE_FAILURE_REPORT_AT, 2, "no signal")
        .expect("stopped status");
    assert_eq!(status.state, VideoServiceState::Failed);
    let reason = status.reason.expect("reason");
    assert!(
        reason.contains("selected display unavailable"),
        "unexpected reason: {reason}"
    );
    assert!(reason.contains("display 2"), "unexpected reason: {reason}");
    assert!(reason.contains("no signal"), "unexpected reason: {reason}");
    // ...and repeated failures keep reporting the SAME output identity
    // (no silent substitution of another display can be expressed here).
    let later = capture_open_failure_status(CAPTURE_FAILURE_REPORT_AT + 3, 2, "still down")
        .expect("stopped status");
    assert!(later.reason.expect("reason").contains("display 2"));
}

#[test]
fn capture_worker_exit_is_always_a_failure_with_reason() {
    // A clean return from the never-ending encode loop is still a dead
    // worker and must not leave videoState at ready/initializing.
    let unexpected = capture_worker_exit_status(Ok(Ok(())));
    assert_eq!(unexpected.state, VideoServiceState::Failed);
    assert_eq!(
        unexpected.reason.as_deref(),
        Some("capture worker exited unexpectedly")
    );

    let startup = capture_worker_exit_status(Ok(Err("encoder failed at startup".to_owned())));
    assert_eq!(startup.reason.as_deref(), Some("encoder failed at startup"));

    let panicked = capture_worker_exit_status(Err(
        Box::new("encoder exploded") as Box<dyn std::any::Any + Send>
    ));
    assert_eq!(
        panicked.reason.as_deref(),
        Some("capture worker panicked: encoder exploded")
    );

    let panicked_string = capture_worker_exit_status(Err(
        Box::new("boom".to_owned()) as Box<dyn std::any::Any + Send>
    ));
    assert_eq!(
        panicked_string.reason.as_deref(),
        Some("capture worker panicked: boom")
    );

    let opaque = capture_worker_exit_status(Err(Box::new(42u8) as Box<dyn std::any::Any + Send>));
    assert_eq!(
        opaque.reason.as_deref(),
        Some("capture worker panicked: unknown panic payload")
    );
}

#[test]
fn sharing_state_counts_watching_viewers() {
    let root = std::env::temp_dir().join(format!("lumina-viewers-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&root);
    std::fs::create_dir_all(&root).unwrap();
    let path = root.join("state.json");
    let read =
        || -> serde_json::Value { serde_json::from_slice(&std::fs::read(&path).unwrap()).unwrap() };
    let state = SharingState::new(Some(path.clone()), serde_json::json!({"pid": 1}));
    assert_eq!(read()["viewers"], serde_json::json!(0));
    // A viewer's own encoder state counts against the root, never itself.
    let phone = state.viewer().presence();
    let laptop = state.presence();
    assert_eq!(read()["viewers"], serde_json::json!(2));
    drop(phone);
    assert_eq!(read()["viewers"], serde_json::json!(1));
    drop(laptop);
    assert_eq!(read()["viewers"], serde_json::json!(0));
    let _ = std::fs::remove_dir_all(&root);
}

#[test]
fn disconnect_policy_requires_the_last_authenticated_viewer() {
    let sharing = SharingState::new(None, serde_json::json!({}));
    let direct = sharing.presence();
    let relay = sharing.presence();
    let mut actions = 0;
    direct.finish(|| actions += 1);
    assert_eq!(actions, 0);
    relay.finish(|| actions += 1);
    assert_eq!(actions, 1);
    // Dropping an admitted task during failure cleanup never calls the policy.
    drop(sharing.presence());
    assert_eq!(actions, 1);
}

#[test]
fn concurrent_viewer_and_video_updates_leave_a_complete_latest_snapshot() {
    let scratch = std::env::temp_dir().join(format!(
        "lumina-state-race-{}-{:?}",
        std::process::id(),
        std::thread::current().id()
    ));
    std::fs::create_dir(&scratch).unwrap();
    let path = scratch.join("state.json");
    let sharing = SharingState::new(Some(path.clone()), serde_json::json!({}));
    std::thread::scope(|threads| {
        for _ in 0..4 {
            threads.spawn(|| {
                for _ in 0..8 {
                    drop(sharing.presence());
                }
            });
        }
        threads.spawn(|| {
            for _ in 0..8 {
                sharing.set_video(VideoServiceStatus::failed("retrying"));
                sharing.set_video(VideoServiceStatus::ready());
            }
        });
    });
    let document: serde_json::Value =
        serde_json::from_slice(&std::fs::read(path).unwrap()).unwrap();
    assert_eq!(document["viewers"], 0);
    assert_eq!(document["videoState"], "ready");
    assert_eq!(std::fs::read_dir(&scratch).unwrap().count(), 1);
    std::fs::remove_dir_all(scratch).unwrap();
}

#[test]
fn sharing_state_publishes_honest_video_fields() {
    let root = std::env::temp_dir().join(format!(
        "lumina-sharing-state-{}-{:?}",
        std::process::id(),
        std::thread::current().id()
    ));
    let _ = std::fs::remove_dir_all(&root);
    std::fs::create_dir_all(&root).unwrap();
    let path = root.join("state.json");

    let state = SharingState::new(
        Some(path.clone()),
        serde_json::json!({"nearbyReady": false, "pid": 4242, "port": 9000, "fingerprint": "abc"}),
    );
    let initial: serde_json::Value =
        serde_json::from_slice(&std::fs::read(&path).unwrap()).unwrap();
    // Existing fields stay for compatibility; the new readiness split is
    // published before video is proven.
    assert_eq!(initial["nearbyReady"], serde_json::json!(false));
    assert_eq!(initial["pid"], serde_json::json!(4242));
    assert_eq!(initial["port"], serde_json::json!(9000));
    assert_eq!(initial["serviceRunning"], serde_json::json!(true));
    assert_eq!(initial["controlReady"], serde_json::json!(true));
    #[cfg(target_os = "macos")]
    {
        assert!(initial["screenCaptureAllowed"].is_boolean());
        assert!(initial["postEventsAllowed"].is_boolean());
    }
    assert_eq!(initial["videoState"], serde_json::json!("initializing"));
    assert!(initial.get("videoFailReason").is_none());
    // Video is offered while initializing (subscribers wait for frames).
    assert!(state.video_offered());
    assert!(!state.video_ready());

    // init -> ready clears any reason field.
    state.set_video(VideoServiceStatus::ready());
    let ready: serde_json::Value = serde_json::from_slice(&std::fs::read(&path).unwrap()).unwrap();
    assert_eq!(ready["videoState"], serde_json::json!("ready"));
    assert!(ready.get("videoFailReason").is_none());
    assert!(state.video_offered());
    assert!(state.video_ready());

    // ready -> failed(reason) surfaces why video stopped.
    state.set_video(VideoServiceStatus::failed(
        "selected display unavailable (display 2: no signal)",
    ));
    let failed: serde_json::Value = serde_json::from_slice(&std::fs::read(&path).unwrap()).unwrap();
    assert_eq!(failed["videoState"], serde_json::json!("failed"));
    assert_eq!(
        failed["videoFailReason"],
        serde_json::json!("selected display unavailable (display 2: no signal)")
    );
    // Failed withholds video; control-only remains.
    assert!(!state.video_offered());
    assert!(!state.video_ready());

    let _ = std::fs::remove_dir_all(root);
}

#[test]
fn revoked_device_is_detected_between_auth_and_next_tick() {
    // Simulates the session loop's decision fn: a session authenticated
    // before the revocation must observe it on its next trust tick.
    let root = std::env::temp_dir().join(format!(
        "lumina-live-trust-{}-{:?}",
        std::process::id(),
        std::thread::current().id()
    ));
    let _ = std::fs::remove_dir_all(&root);
    std::fs::create_dir_all(&root).unwrap();
    let path = root.join("device-trust.json");
    let mut store =
        trust_store::DeviceTrustStore::load_or_migrate(&path, b"host-certificate", None).unwrap();
    store
        .enroll(
            "phone-a",
            "A",
            "secret-a",
            &["view".to_owned(), "input".to_owned()],
        )
        .unwrap();
    let live = Arc::new(trust_store::LiveTrustState::new(store, None));
    live.refresh().unwrap();
    assert!(!live.session_revoked("phone-a"));

    // The CLI revokes while the session is streaming.
    let mut cli =
        trust_store::DeviceTrustStore::load_or_migrate(&path, b"host-certificate", None).unwrap();
    cli.revoke("phone-a").unwrap();

    // Next tick: refresh + check => the loop closes the connection (and
    // the control loop's input injector drop releases held input).
    live.refresh().unwrap();
    assert!(live.session_revoked("phone-a"));

    let _ = std::fs::remove_dir_all(root);
}

#[test]
fn ip_allowed_empty_list_admits_all() {
    assert!(ip_allowed("203.0.113.9".parse().unwrap(), &[]));
    assert!(ip_allowed("2001:db8::1".parse().unwrap(), &[]));
}

#[test]
fn ip_allowed_cidr_v4_match_and_mismatch() {
    let allow: Vec<IpNet> = vec!["203.0.113.0/24".parse().unwrap()];
    assert!(ip_allowed("203.0.113.7".parse().unwrap(), &allow));
    assert!(!ip_allowed("198.51.100.1".parse().unwrap(), &allow));
}

#[test]
fn ip_allowed_cidr_v6_match_and_mismatch() {
    let allow: Vec<IpNet> = vec!["2001:db8:1::/48".parse().unwrap()];
    assert!(ip_allowed("2001:db8:1::a".parse().unwrap(), &allow));
    assert!(!ip_allowed("2001:db8:2::a".parse().unwrap(), &allow));
}

#[test]
fn timeout_none_policies_never_fire() {
    assert_eq!(
        check_session_timeouts(0, 0, None, None),
        None,
        "disabled policies must not disconnect"
    );
}

#[test]
fn timeout_precedence_max_session_first() {
    let start = now_millis();
    // Both windows elapsed: max_session is checked (and reported) first.
    assert_eq!(
        check_session_timeouts(
            start.saturating_sub(10_000),
            start.saturating_sub(10_000),
            Some(5_000),
            Some(5_000)
        ),
        Some("max_session_exceeded")
    );
}

#[test]
fn timeout_idle_fires_when_session_within_limit() {
    let start = now_millis();
    assert_eq!(
        check_session_timeouts(start, start.saturating_sub(10_000), None, Some(5_000)),
        Some("idle_timeout")
    );
}

#[test]
fn timeout_saturates_before_epoch_inputs() {
    // last_input of 0 with a huge policy must not panic/overflow.
    assert_eq!(
        check_session_timeouts(0, 0, Some(u64::MAX), Some(u64::MAX)),
        None
    );
}

#[test]
fn static_capture_action_flushes_once_then_skips() {
    assert_eq!(
        static_capture_action(
            false,
            true,
            PendingOutput::Flushable { remaining: 2 },
            false
        ),
        StaticCaptureAction::FlushPending
    );
    assert_eq!(
        static_capture_action(false, true, PendingOutput::Held, false),
        StaticCaptureAction::Skip
    );
    assert_eq!(
        static_capture_action(false, true, PendingOutput::None, false),
        StaticCaptureAction::Skip
    );
}

#[test]
fn static_capture_action_keeps_first_and_changed_frames() {
    assert_eq!(
        static_capture_action(true, true, PendingOutput::None, false),
        StaticCaptureAction::Encode
    );
    assert_eq!(
        static_capture_action(false, false, PendingOutput::Held, false),
        StaticCaptureAction::Encode
    );
}

#[test]
fn small_text_change_is_encoded_even_when_motion_sampling_misses_it() {
    let first = CapturedFrame {
        width: 1920,
        height: 1080,
        stride: 1920 * 4,
        timestamp_us: 1,
        data: vec![255; 1920 * 1080 * 4],
        format: lumina_capture::PixelFormat::Rgba,
        #[cfg(all(feature = "macos-hw", target_os = "macos"))]
        pixel_buffer: None,
    };
    let mut changed = first.clone();
    changed.timestamp_us = 2;
    // A small glyph/caret occupies much less than the old 0.3% gate.
    for y in 100..112 {
        for x in 100..108 {
            changed.data[(y * 1920 + x) * 4..][..3].fill(0);
        }
    }
    let first = Arc::new(first);
    let changed = Arc::new(changed);
    let motion = MotionMetrics::from_diff(&compute_motion_diff(&first, &changed));
    assert!(motion.change_percentage < 0.3);
    let mut encoder = VideoEncoderBackend::open(VideoEncoderConfig {
        codec: VideoCodec::Vp9,
        encode_width: 1920,
        encode_height: 1080,
        max_fps: 30,
        target_bitrate_kbps: 2000,
        ..Default::default()
    })
    .unwrap();
    let mut differ = FrameAnalysis::for_encoder(&encoder);
    assert!(matches!(differ, FrameAnalysis::Tiles(_)));
    let mut packets = Vec::new();
    let dirty = differ.diff(&first).unwrap();
    encoder
        .encode_into(
            &first,
            true,
            &MotionMetrics::default(),
            &dirty,
            &mut packets,
        )
        .unwrap();
    assert!(!packets.is_empty());
    let dirty = differ.diff(&changed).unwrap();
    assert_eq!(
        static_capture_action(false, dirty.is_empty(), encoder.pending_output(), false),
        StaticCaptureAction::Encode
    );
    encoder
        .encode_into(&changed, false, &motion, &dirty, &mut packets)
        .unwrap();
    assert!(
        !packets.is_empty(),
        "small edit must produce a reference update"
    );
    // The next identical capture can skip only after the edit was encoded.
    assert!(differ.diff(&changed).unwrap().is_empty());
}

#[test]
fn deliberate_static_skips_note_the_idle_healthy_signal() {
    // Decision-level replay of the capture/encode loop: a baseline and
    // a CHANGED frame encode (no idle statement), then identical
    // captures take the exact static-skip branch and stamp the shared signal the
    // control loop relays as MSG_DESKTOP_IDLE.
    let first = rgba_frame(0x33);
    let changed = rgba_frame(0x99);
    let mut differ = FrameAnalysis::Tiles(FrameDiffer::new());
    let mut retry = EncodeRetryState::fresh_pipeline();
    let idle_signal = Arc::new(AtomicU64::new(0));
    let mut now_ms = 1_000u64;

    // Baseline + changed frame: real encodes, never an idle statement.
    for frame in [&first, &changed] {
        let dirty = differ.diff(frame).expect("grid build");
        let action = static_capture_action(
            retry.force_keyframe,
            dirty.is_empty(),
            PendingOutput::None,
            retry.owed,
        );
        assert_eq!(action, StaticCaptureAction::Encode);
        retry.note_encode_success();
        now_ms += 16;
        assert_eq!(
            idle_signal.load(Ordering::Relaxed),
            0,
            "an encoded frame is production itself, not an idle statement"
        );
    }

    // Identical captures: the exact tile-skip branch stamps the signal.
    let dirty = differ.diff(&changed).expect("grid build");
    let action = static_capture_action(
        retry.force_keyframe,
        dirty.is_empty(),
        PendingOutput::None,
        retry.owed,
    );
    assert_eq!(action, StaticCaptureAction::Skip);
    note_deliberate_capture_skip(&idle_signal, now_ms);
    assert_eq!(idle_signal.load(Ordering::Relaxed), now_ms);

    // The relaying control loop only speaks while the stamp is fresh:
    // a worker that stops skipping (encodes again, fails, or dies) goes
    // quiet past the freshness window.
    assert!(control::should_relay_desktop_idle(
        true,
        idle_signal.load(Ordering::Relaxed),
        now_ms
    ));
    assert!(!control::should_relay_desktop_idle(
        true,
        idle_signal.load(Ordering::Relaxed),
        now_ms + control::DESKTOP_IDLE_SIGNAL_FRESHNESS_MS + 1
    ));
}

#[cfg(feature = "linux-software-h264")]
use lumina_capture::DirtyRect;
#[cfg(feature = "linux-software-h264")]
#[test]
fn cpu_h264_static_skip_forced_keyframe_and_failed_encode_recovery() {
    let mut encoder = VideoEncoderBackend::open_with_preference(
        VideoEncoderConfig {
            codec: VideoCodec::H264,
            encode_width: 64,
            encode_height: 64,
            ..Default::default()
        },
        EncoderPreference::Cpu,
    )
    .unwrap();
    assert!(!encoder.uses_motion_tuning());
    let mut differ = FrameAnalysis::for_encoder(&encoder);
    assert!(matches!(differ, FrameAnalysis::FullFrame(_)));
    let mut retry = EncodeRetryState::fresh_pipeline();
    let frame = rgba_frame(0x33);
    let mut packets = Vec::new();
    let idle = AtomicU64::new(0);

    let dirty = differ.diff(&frame).unwrap();
    assert_eq!(
        static_capture_action(
            retry.force_keyframe,
            dirty.is_empty(),
            encoder.pending_output(),
            retry.owed
        ),
        StaticCaptureAction::Encode
    );
    encoder
        .encode_into(
            &frame,
            retry.force_keyframe,
            &MotionMetrics::default(),
            &dirty,
            &mut packets,
        )
        .unwrap();
    assert!(packets[0].is_keyframe);
    retry.note_encode_success();

    let dirty = differ.diff(&frame).unwrap();
    assert_eq!(
        static_capture_action(
            retry.force_keyframe,
            dirty.is_empty(),
            encoder.pending_output(),
            retry.owed
        ),
        StaticCaptureAction::Skip
    );
    note_deliberate_capture_skip(&idle, 1_000);
    assert!(control::should_relay_desktop_idle(
        true,
        idle.load(Ordering::Relaxed),
        1_000
    ));

    // A keyframe request re-encodes even the same immutable pixels.
    retry.force_keyframe = true;
    assert_eq!(
        static_capture_action(
            retry.force_keyframe,
            dirty.is_empty(),
            encoder.pending_output(),
            retry.owed
        ),
        StaticCaptureAction::Encode
    );
    encoder
        .encode_into(
            &frame,
            retry.force_keyframe,
            &MotionMetrics::default(),
            &dirty,
            &mut packets,
        )
        .unwrap();
    assert!(packets[0].is_keyframe);
    retry.note_encode_success();

    // The real malformed-frame fallback reaches the codec and fails; it
    // must not strand the previously valid, subsequently static desktop.
    let mut invalid = (*frame).clone();
    invalid.data.pop();
    let invalid = Arc::new(invalid);
    assert!(differ.diff(&invalid).is_err());
    let dirty = vec![DirtyRect {
        x: 0,
        y: 0,
        width: 64,
        height: 64,
    }];
    assert!(
        encoder
            .encode_into(
                &invalid,
                false,
                &MotionMetrics::default(),
                &dirty,
                &mut packets
            )
            .is_err()
    );
    retry.note_encode_failure(&mut differ);
    let dirty = differ.diff(&frame).unwrap();
    assert_eq!(
        static_capture_action(
            retry.force_keyframe,
            dirty.is_empty(),
            encoder.pending_output(),
            retry.owed
        ),
        StaticCaptureAction::Encode
    );
    encoder
        .encode_into(
            &frame,
            retry.force_keyframe,
            &MotionMetrics::default(),
            &dirty,
            &mut packets,
        )
        .unwrap();
    assert!(packets[0].is_keyframe);
    retry.note_encode_success();
    assert_eq!(
        static_capture_action(
            retry.force_keyframe,
            differ.diff(&frame).unwrap().is_empty(),
            encoder.pending_output(),
            retry.owed
        ),
        StaticCaptureAction::Skip
    );

    // Pipeline/output replacement invalidates static detection.
    differ = FrameAnalysis::for_encoder(&encoder);
    assert!(!differ.diff(&frame).unwrap().is_empty());
}

#[test]
fn owed_encode_retry_is_never_skipped_even_without_a_flush_budget() {
    // A failed encode still owes the viewer its frame. The owed retry
    // must reach the encoder even on the pending_output() == None
    // backends (non-rav1e), where no flush budget would otherwise
    // force an attempt, and even when the desktop is fully static.
    assert_eq!(
        static_capture_action(false, true, PendingOutput::None, true),
        StaticCaptureAction::Encode
    );
    assert_eq!(
        static_capture_action(false, true, PendingOutput::Held, true),
        StaticCaptureAction::Encode
    );
    // A flushable budget keeps its meaning while nothing is owed.
    assert_eq!(
        static_capture_action(
            false,
            true,
            PendingOutput::Flushable { remaining: 1 },
            false
        ),
        StaticCaptureAction::FlushPending
    );
}

/// Solid RGBA test frame; identical construction implies identical bytes.
fn rgba_frame(fill: u8) -> Arc<CapturedFrame> {
    Arc::new(CapturedFrame {
        width: 64,
        height: 64,
        stride: 64 * 4,
        timestamp_us: 0,
        data: vec![fill; 64 * 4 * 64],
        format: lumina_capture::PixelFormat::Rgba,
        #[cfg(all(feature = "macos-hw", target_os = "macos"))]
        pixel_buffer: None,
    })
}

#[test]
fn single_failure_then_unchanged_desktop_still_redelivers() {
    // Decision-level replay of the capture/encode loop around exactly
    // ONE injected encode failure followed by a completely unchanged
    // desktop. The differ, skip decision, and retry bookkeeping are the
    // loop's real primitives; only the encoder is modeled inline.
    let first = rgba_frame(0x11);
    let changed = rgba_frame(0x77);
    for mut differ in [
        FrameAnalysis::Tiles(FrameDiffer::new()),
        FrameAnalysis::FullFrame(lumina_capture::SharedFrameDiffer::default()),
    ] {
        let mut retry = EncodeRetryState::fresh_pipeline();
        let mut encode_calls = 0usize;
        let mut keyframe_calls = 0usize;
        let mut delivered = 0usize;

        // Frame 1 (baseline) then a CHANGED frame 2 whose encode fails,
        // then the desktop stays frozen on frame 2's content.
        for frame in [&first, &changed, &changed, &changed, &changed] {
            let dirty = differ.diff(frame).expect("grid build");
            let action = static_capture_action(
                retry.force_keyframe,
                dirty.is_empty(),
                PendingOutput::None,
                retry.owed,
            );
            if action == StaticCaptureAction::Skip {
                continue;
            }
            encode_calls += 1;
            if encode_calls == 2 {
                // Inject exactly one encoder failure: the frame was never
                // delivered, yet the differ already adopted it.
                retry.note_encode_failure(&mut differ);
                continue;
            }
            if retry.force_keyframe {
                keyframe_calls += 1;
            }
            retry.note_encode_success();
            delivered += 1;
        }

        // The unchanged desktop still got its re-attempt: a third encode
        // call, as a keyframe, and the frame was delivered afterwards.
        assert_eq!(
            encode_calls, 3,
            "the loop must re-attempt after one failure"
        );
        assert_eq!(keyframe_calls, 2, "the retry must be encoded as a keyframe");
        assert_eq!(
            delivered, 2,
            "the unchanged frame must still be redelivered"
        );
        assert!(!retry.owed, "the successful retry clears the obligation");
        assert_eq!(retry.failures, 0, "the successful retry clears the streak");
        // Steady state resumed: nothing further is owed and the skip rules
        // apply again (the fifth, identical frame produced no 4th call).
    }
}

#[test]
fn consecutive_encode_failures_still_cross_the_report_threshold() {
    // The retry obligation must not weaken the honest failure bound:
    // repeated failures keep counting and cross ENCODE_FAILURE_REPORT_AT.
    let mut differ = FrameAnalysis::Tiles(FrameDiffer::new());
    let mut retry = EncodeRetryState::fresh_pipeline();
    let frame = rgba_frame(0x22);
    for attempt in 1..=ENCODE_FAILURE_REPORT_AT {
        let _ = differ.diff(&frame).expect("grid build");
        retry.note_encode_failure(&mut differ);
        assert_eq!(retry.failures, attempt);
        assert!(retry.owed);
        assert!(retry.force_keyframe);
        let status = encode_failure_status(retry.failures, "boom");
        assert_eq!(
            status.is_some(),
            attempt >= ENCODE_FAILURE_REPORT_AT,
            "the failed status must appear exactly at the threshold"
        );
    }
}

#[test]
fn encode_failures_report_failed_state_past_threshold() {
    // Below the threshold the worker keeps retrying silently.
    for failures in 0..ENCODE_FAILURE_REPORT_AT {
        assert_eq!(encode_failure_status(failures, "boom"), None);
    }
    // At and past the threshold the video service is failed with the reason.
    let status = encode_failure_status(ENCODE_FAILURE_REPORT_AT, "boom").expect("status");
    assert_eq!(status.state, VideoServiceState::Failed);
    let reason = status.reason.expect("reason");
    assert!(
        reason.contains("video encode failed repeatedly"),
        "{reason}"
    );
    assert!(reason.contains("boom"), "{reason}");
    let later = encode_failure_status(ENCODE_FAILURE_REPORT_AT + 5, "still boom").expect("status");
    assert_eq!(later.state, VideoServiceState::Failed);
}

fn sample_pipeline(display: usize) -> ActivePipeline {
    ActivePipeline {
        display,
        max_width: 1920,
        max_height: 1080,
        bitrate_kbps: 12_000,
        fps: 30,
        matrix: lumina_encode::yuv::ColorMatrix::Bt709,
    }
}

#[test]
fn failed_reconfig_preserves_previous_encoder_and_config() {
    // A failed replacement open must keep the committed config — and
    // with it the previous encoder, since the two only ever swap
    // together — so the published state never describes a pipeline that
    // is not the one running.
    let active = sample_pipeline(0);
    let requested = sample_pipeline(2);
    assert_ne!(active, requested);
    assert_eq!(
        reconfig_decision(&requested, &active, false),
        active,
        "failed reopen must preserve BOTH previous encoder and config"
    );
    assert_eq!(
        reconfig_decision(&requested, &active, true),
        requested,
        "successful reopen commits the requested config"
    );
    // The pending request keeps differing from the committed config,
    // which is exactly what drives the paced retry.
    assert!(active.differs_from(
        requested.display,
        requested.max_width,
        requested.max_height,
        requested.bitrate_kbps,
        requested.fps,
        requested.matrix
    ));
    assert!(!active.differs_from(
        active.display,
        active.max_width,
        active.max_height,
        active.bitrate_kbps,
        active.fps,
        active.matrix
    ));
}

#[test]
fn reconfig_retry_is_paced_only_while_config_differs() {
    assert!(
        !reconfig_retry_due(false, RECONFIG_RETRY_INTERVAL * 10),
        "no request pending → no retry"
    );
    assert!(
        !reconfig_retry_due(true, RECONFIG_RETRY_INTERVAL - Duration::from_millis(1)),
        "backoff not elapsed → no retry"
    );
    assert!(reconfig_retry_due(true, RECONFIG_RETRY_INTERVAL));
    assert!(reconfig_retry_due(true, RECONFIG_RETRY_INTERVAL * 10));
}

#[test]
fn recovery_probe_runs_only_when_failed_and_bounded() {
    assert!(
        !recovery_probe_due(false, RECOVERY_PROBE_INTERVAL * 10),
        "a healthy worker never probes"
    );
    assert!(
        !recovery_probe_due(true, RECOVERY_PROBE_INTERVAL - Duration::from_millis(1)),
        "probe cadence must bound the retry rate"
    );
    assert!(recovery_probe_due(true, RECOVERY_PROBE_INTERVAL));
    assert!(recovery_probe_due(true, RECOVERY_PROBE_INTERVAL * 60));
}

#[test]
fn ready_means_encoded_output_produced() {
    // An open-but-unproven worker stays initializing: neither the
    // encoder opening nor a frame that only fed the one-frame lookahead
    // (zero delivered packets) may claim readiness.
    let initializing = VideoServiceStatus::initializing();
    assert_eq!(
        video_status_after_encode(initializing.clone(), 0),
        initializing
    );
    // The first delivered packet is exactly when ready becomes true.
    assert_eq!(
        video_status_after_encode(initializing, 1),
        VideoServiceStatus::ready()
    );
    assert_eq!(
        video_status_after_encode(VideoServiceStatus::ready(), 3),
        VideoServiceStatus::ready()
    );
    // A recovered failure also only flips back on delivered output.
    let failed = VideoServiceStatus::failed("screen frame unavailable (display 1: no signal)");
    assert_eq!(video_status_after_encode(failed.clone(), 0), failed);
    assert_eq!(
        video_status_after_encode(failed, 2),
        VideoServiceStatus::ready()
    );
}

/// Two enrolled devices on one live trust view; revoke only phone-a.
fn live_trust_with_revoked_viewer(
    temp_tag: &str,
) -> (Arc<trust_store::LiveTrustState>, std::path::PathBuf) {
    let root = std::env::temp_dir().join(format!(
        "lumina-supervisor-{tag}-{pid}",
        tag = temp_tag,
        pid = std::process::id()
    ));
    let _ = std::fs::remove_dir_all(&root);
    std::fs::create_dir_all(&root).unwrap();
    let path = root.join("device-trust.json");
    let mut store =
        trust_store::DeviceTrustStore::load_or_migrate(&path, b"host-certificate", None).unwrap();
    store
        .enroll(
            "phone-a",
            "A",
            "secret-a",
            &["view".to_owned(), "input".to_owned()],
        )
        .unwrap();
    store
        .enroll(
            "phone-b",
            "B",
            "secret-b",
            &["view".to_owned(), "input".to_owned()],
        )
        .unwrap();
    let live = Arc::new(trust_store::LiveTrustState::new(store, None));
    live.refresh().unwrap();
    let mut cli =
        trust_store::DeviceTrustStore::load_or_migrate(&path, b"host-certificate", None).unwrap();
    cli.revoke("phone-a").unwrap();
    (live, root)
}

#[tokio::test]
async fn supervisor_terminates_revoked_session_while_video_send_is_parked() {
    let (live, root) = live_trust_with_revoked_viewer("parked");
    // Model the stalled viewer: its video send is parked forever (never
    // drains a frame) while the connection stays up. The stream loop
    // would never reach an in-band trust tick in this state.
    let parked_video_send = tokio::spawn(std::future::pending::<()>());

    let closed = Arc::new(std::sync::atomic::AtomicUsize::new(0));
    let fired = Arc::new(tokio::sync::Notify::new());
    let supervisor = tokio::spawn(run_trust_supervisor(
        Duration::from_millis(20),
        live.clone(),
        TrustedCredential {
            device_id: "phone-a".into(),
            credential: b"secret-a".to_vec(),
            scopes: vec!["view".into(), "input".into()],
        },
        "sess-a".to_owned(),
        {
            let closed = closed.clone();
            let fired = fired.clone();
            move || {
                closed.fetch_add(1, Ordering::Relaxed);
                fired.notify_one();
            }
        },
    ));

    // The connection close + cleanup must arrive within the interval,
    // without any help from the parked send.
    tokio::time::timeout(Duration::from_secs(2), fired.notified())
        .await
        .expect("revoked session terminated within the interval");
    assert_eq!(closed.load(Ordering::Relaxed), 1);
    // The video send never completed: the guarantee did not depend on it.
    assert!(!parked_video_send.is_finished());
    supervisor.await.unwrap();

    let _ = std::fs::remove_dir_all(root);
}

#[tokio::test]
async fn supervisor_leaves_second_legitimate_viewer_connected() {
    let (live, root) = live_trust_with_revoked_viewer("two-viewers");
    let closed_b = Arc::new(std::sync::atomic::AtomicUsize::new(0));
    let supervisor_b = tokio::spawn(run_trust_supervisor(
        Duration::from_millis(20),
        live.clone(),
        TrustedCredential {
            device_id: "phone-b".into(),
            credential: b"secret-b".to_vec(),
            scopes: vec!["view".into(), "input".into()],
        },
        "sess-b".to_owned(),
        {
            let closed_b = closed_b.clone();
            move || {
                closed_b.fetch_add(1, Ordering::Relaxed);
            }
        },
    ));

    // The revoked viewer (phone-a) is terminated on its own session's
    // timescale; several full intervals later the still-trusted viewer's
    // session is untouched.
    tokio::time::sleep(Duration::from_millis(150)).await;
    assert_eq!(closed_b.load(Ordering::Relaxed), 0, "second viewer closed");
    assert!(!live.session_revoked("phone-b"));
    assert!(live.session_revoked("phone-a"));
    supervisor_b.abort();

    let _ = std::fs::remove_dir_all(root);
}

#[test]
fn quick_share_cli_enrolls_an_explicit_device_and_exports_private_pairing() {
    let args = Args::try_parse_from([
        "lumina-host-agent",
        "--identity-dir",
        "private/identity",
        "--trust-store",
        "private/trust.json",
        "--cert-out",
        "private/cert.der",
        "--export-pairing",
        "private/pairing.lumina",
        "--advertise-address",
        "127.0.0.1:4433",
        "--pairing-device-id",
        "quick-share",
        "--pairing-device-name",
        "Quick share viewer",
    ])
    .unwrap();
    assert_eq!(args.pairing_device_id.as_deref(), Some("quick-share"));
    assert_eq!(
        args.export_pairing,
        Some(PathBuf::from("private/pairing.lumina"))
    );
    assert_eq!(args.identity_dir, PathBuf::from("private/identity"));
    assert_eq!(args.trust_store, PathBuf::from("private/trust.json"));
}

#[test]
fn encoder_modes_are_explicit_and_unknown_modes_are_rejected() {
    assert_eq!(
        Args::try_parse_from(["lumina-host-agent"]).unwrap().encoder,
        "auto"
    );
    for mode in ["auto", "cpu", "gpu"] {
        assert_eq!(
            Args::try_parse_from(["lumina-host-agent", "--encoder", mode])
                .unwrap()
                .encoder,
            mode
        );
    }
    assert!(Args::try_parse_from(["lumina-host-agent", "--encoder", "legacy"]).is_err());
}

#[test]
fn local_cursor_is_explicit_and_unknown_modes_are_rejected() {
    let defaults = Args::try_parse_from(["lumina-host-agent"]).unwrap();
    assert_eq!(defaults.cursor_mode, CursorMode::Embedded);
    let local = Args::try_parse_from(["lumina-host-agent", "--cursor-mode", "local"]).unwrap();
    assert_eq!(local.cursor_mode, CursorMode::Local);
    assert!(Args::try_parse_from(["lumina-host-agent", "--cursor-mode", "metadata"]).is_err());
}

#[test]
fn companion_capability_flags_default_off_and_parse() {
    use clap::Parser as _;
    let defaults = Args::try_parse_from(["lumina-host-agent"]).expect("defaults parse");
    assert!(!defaults.allow_app_launch);
    assert!(!defaults.allow_theme);
    assert!(!defaults.allow_system);

    let opted_in = Args::try_parse_from([
        "lumina-host-agent",
        "--allow-app-launch",
        "--allow-theme",
        "--allow-system",
    ])
    .expect("flags parse");
    assert!(opted_in.allow_app_launch);
    assert!(opted_in.allow_theme);
    assert!(opted_in.allow_system);
}

#[test]
fn tunnel_scope_is_granted_per_device_never_by_the_host_flag() {
    let export = |extra: &[&str]| {
        let mut argv = vec!["lumina-host-agent", "--export-pairing", "/tmp/pair.txt"];
        argv.extend_from_slice(extra);
        exported_pairing_scopes(&Args::parse_from(argv))
    };
    let tunnels = trust_store::TUNNELS_SCOPE.to_owned();
    assert!(!export(&[]).contains(&tunnels));
    // A host that allows tunnels still does not hand the scope to every pairing.
    assert!(!export(&["--allow-tunnels"]).contains(&tunnels));
    assert!(export(&["--pairing-allow-tunnels"]).contains(&tunnels));
    // The per-device grant is only meaningful when exporting a pairing.
    assert!(Args::try_parse_from(["lumina-host-agent", "--pairing-allow-tunnels"]).is_err());
}

#[test]
fn pairing_export_includes_companion_scopes_only_when_enabled() {
    // Flags off (the default): the export carries only the base scopes,
    // so a paired device can never widen the disabled capabilities.
    assert!(pairing_companion_scopes(false, false, false).is_empty());
    // Each flag adds exactly its own scope.
    assert_eq!(
        pairing_companion_scopes(true, false, false),
        vec!["app_launch".to_owned()]
    );
    assert_eq!(
        pairing_companion_scopes(false, true, false),
        vec!["theme".to_owned()]
    );
    assert_eq!(
        pairing_companion_scopes(false, false, true),
        vec!["system".to_owned()]
    );
    assert_eq!(
        pairing_companion_scopes(true, true, true),
        vec![
            "app_launch".to_owned(),
            "theme".to_owned(),
            "system".to_owned()
        ]
    );
}

#[test]
fn companion_capabilities_stay_denied_when_host_flags_off() {
    // Host policy with the flags off denies the capabilities even when
    // the device's pairing scopes are broad enough to include them: the
    // intersection is the authority, not the device grant.
    let mut host = sample_permissions();
    host.app_launch = false;
    host.theme = false;
    host.system = false;
    let broad_scopes = vec![
        "view".to_owned(),
        "input".to_owned(),
        "app_launch".to_owned(),
        "theme".to_owned(),
        "system".to_owned(),
    ];
    let permissions = control::effective_permissions(&host, &broad_scopes, &sample_permissions());
    assert!(!permissions.app_launch);
    assert!(!permissions.theme);
    assert!(!permissions.system);
}

#[test]
fn companion_capabilities_allowed_when_flags_on_and_scope_present() {
    // Flags on AND the device scope present: allowed.
    let host = sample_permissions();
    let with_scopes = vec![
        "view".to_owned(),
        "app_launch".to_owned(),
        "theme".to_owned(),
        "system".to_owned(),
    ];
    let permissions = control::effective_permissions(&host, &with_scopes, &sample_permissions());
    assert!(permissions.app_launch);
    assert!(permissions.theme);
    assert!(permissions.system);

    // A scope cannot widen a host that kept the flag off, and a flag
    // cannot grant a scope the device was not paired with.
    let without_scope =
        control::effective_permissions(&host, &["view".to_owned()], &sample_permissions());
    assert!(!without_scope.app_launch);
    assert!(!without_scope.theme);
    assert!(!without_scope.system);
}

#[test]
fn enabling_companion_flags_later_grants_nothing_to_existing_devices() {
    // A device paired before the operator enabled a capability keeps its
    // pairing-time scopes: the stored grant is the record enrolled at
    // pairing, and host flags turning on later never rewrite it.
    let root = std::env::temp_dir().join(format!("lumina-flags-later-{}", std::process::id()));
    std::fs::create_dir_all(&root).unwrap();
    let mut store = trust_store::DeviceTrustStore::load_or_migrate(
        root.join("device-trust.json"),
        b"host-certificate",
        None,
    )
    .unwrap();
    let pairing_time_scopes = vec![
        "view".to_owned(),
        "input".to_owned(),
        "clipboard".to_owned(),
        "file_transfer".to_owned(),
    ];
    store
        .enroll("phone-a", "Phone A", "secret-a", &pairing_time_scopes)
        .unwrap();
    // The host restarts with every companion capability enabled.
    let host = sample_permissions();
    for credential in store.active_credentials() {
        assert_eq!(credential.scopes, pairing_time_scopes);
        let permissions =
            control::effective_permissions(&host, &credential.scopes, &sample_permissions());
        assert!(!permissions.app_launch);
        assert!(!permissions.theme);
        assert!(!permissions.system);
    }
    assert_eq!(store.list().next().unwrap().scopes, pairing_time_scopes);
    let _ = std::fs::remove_dir_all(root);
}

/// Test helper: an all-true host permission set for intersection tests.
fn sample_permissions() -> control::HostPermissions {
    control::HostPermissions {
        view: true,
        input: true,
        clipboard: true,
        files: true,
        app_launch: true,
        theme: true,
        system: true,
        admin: true,
    }
}
