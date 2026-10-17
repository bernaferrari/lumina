//! Integration test for the authenticated E2EE *handshake* itself over real
//! loopback QUIC.
//!
//! [`tests::e2e_session`] proves the full data path (a sealed video keyframe
//! round-trips through the handshake-derived video key). This file is narrower
//! and complementary: it proves the **key agreement** is sound — that after a
//! genuine host↔viewer handshake both endpoints converge on the *same*
//! [`SessionSecret`] and therefore derive byte-identical keys for **every**
//! directional channel (control c2s/s2c, video s2c, audio c2s/s2c), and that a
//! viewer presenting the wrong credential is refused.
//!
//! Nothing is mocked: a quinn QUIC connection runs on `127.0.0.1` with an
//! ephemeral port, and the production [`server_handshake`] / [`client_handshake`]
//! drivers exchange real ephemeral X25519 keys.

use std::net::SocketAddr;

use lumina_core::error::LuminaError;
use lumina_crypto::{
    LABEL_AUDIO_C2S, LABEL_AUDIO_S2C, LABEL_CTRL_C2S, LABEL_CTRL_S2C, LABEL_VIDEO_S2C,
};
use lumina_transport::{client_handshake, server_handshake, QuicClient, QuicConfig, QuicServer};

/// The shared credential both endpoints know (device access code). It is mixed
/// into HKDF-Extract, so only parties that know it can derive traffic keys — a
/// relaying MITM that merely observes the handshake cannot.
const CREDENTIAL: &[u8] = b"e2ee-handshake-password";

/// A `QuicConfig` bound to an ephemeral loopback port. Each endpoint gets its
/// own OS-assigned port.
fn loopback_config() -> QuicConfig {
    QuicConfig {
        bind_addr: "127.0.0.1:0"
            .parse::<SocketAddr>()
            .expect("valid loopback addr"),
        ..QuicConfig::default()
    }
}

/// Install rustls's process-default crypto provider (ring). rustls 0.23 will
/// not auto-select a provider when more than one backend is reachable in the
/// dependency graph, so the first QUIC TLS call panics unless a default is
/// installed. Idempotent: a second call returns `Err`, which we ignore.
fn install_ring_provider() {
    let _ = rustls::crypto::ring::default_provider().install_default();
}

/// Every per-stream AEAD label, paired with a readable name for assertion
/// messages. Asserting across the *whole* set is what distinguishes this test
/// from the single-video-key check in `e2e_session`.
const ALL_CHANNELS: [(&str, &[u8]); 5] = [
    ("ctrl-c2s", LABEL_CTRL_C2S),
    ("ctrl-s2c", LABEL_CTRL_S2C),
    ("video-s2c", LABEL_VIDEO_S2C),
    ("audio-s2c", LABEL_AUDIO_S2C),
    ("audio-c2s", LABEL_AUDIO_C2S),
];

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn handshake_establishes_matching_shared_secret_across_all_channels() {
    install_ring_provider();
    let server = QuicServer::new(loopback_config()).expect("server bind");
    let server_addr = server.local_addr().expect("local addr");
    let trusted_cert = server.identity().cert();

    // --- HOST task ---
    // Accept the connection, accept the viewer-OPENED control stream, and run
    // the host side of the authenticated ECDHE handshake. Stream direction
    // matters: the side that WRITES a stream must OPEN it. The viewer writes
    // the first handshake message (ClientHello), so the viewer opens control
    // and the host accepts (see `e2e_session` for the quinn rationale).
    let host_handle = tokio::spawn(async move {
        let conn = server.accept().await.expect("accept connection");
        let mut control = conn.accept_control_stream().await.expect("accept control");
        let secret = server_handshake(&mut control, CREDENTIAL)
            .await
            .expect("host handshake");
        // Hold the connection briefly so quinn flushes before this task drops
        // the stream (otherwise the peer's reads can race the close).
        tokio::time::sleep(std::time::Duration::from_millis(200)).await;
        secret
    });

    // --- VIEWER ---
    // Connect with the pinned cert, OPEN control (we write the ClientHello),
    // and run the viewer side with the matching credential.
    let viewer = async {
        let client =
            QuicClient::with_trusted_cert(loopback_config(), &trusted_cert).expect("client bind");
        let conn = client.connect(server_addr).await.expect("connect");
        let mut control = conn.open_control_stream().await.expect("open control");
        client_handshake(&mut control, CREDENTIAL)
            .await
            .expect("viewer handshake")
    };

    let viewer_secret = tokio::time::timeout(std::time::Duration::from_secs(10), viewer)
        .await
        .expect("viewer handshake did not complete within 10s");
    let host_secret = tokio::time::timeout(std::time::Duration::from_secs(10), host_handle)
        .await
        .expect("host handshake did not complete within 10s")
        .expect("host task panicked");

    // 1. The handshake agreed a SINGLE shared secret: for EVERY directional
    //    channel, host and viewer derive the identical 32-byte key. (The
    //    mutual auth proofs already verified inside the handshake drivers;
    //    matching keys here is the cryptographic consequence of both sides
    //    having known the credential AND completed the ECDHE.)
    for (name, label) in ALL_CHANNELS {
        assert_eq!(
            host_secret.key(label),
            viewer_secret.key(label),
            "host and viewer must agree on the {name} channel key"
        );
    }

    // 2. The five channels are cryptographically independent: no two share a
    //    key, so their independent monotonic nonce counters can never collide
    //    (a per-channel key is what makes a counter restart at 0 safe).
    let viewer_keys = [
        viewer_secret.key(LABEL_CTRL_C2S),
        viewer_secret.key(LABEL_CTRL_S2C),
        viewer_secret.key(LABEL_VIDEO_S2C),
        viewer_secret.key(LABEL_AUDIO_S2C),
        viewer_secret.key(LABEL_AUDIO_C2S),
    ];
    for i in 0..viewer_keys.len() {
        assert_ne!(
            viewer_keys[i], [0u8; 32],
            "channel {i} derived an all-zero key"
        );
        for j in (i + 1)..viewer_keys.len() {
            assert_ne!(
                viewer_keys[i], viewer_keys[j],
                "channels {i} and {j} must not share a key"
            );
        }
    }
}

#[tokio::test]
async fn handshake_rejects_wrong_credential() {
    install_ring_provider();
    let server = QuicServer::new(loopback_config()).expect("server bind");
    let server_addr = server.local_addr().expect("local addr");
    let trusted_cert = server.identity().cert();

    // Host expects the real credential.
    let host = async {
        let conn = server.accept().await.expect("accept connection");
        let mut control = conn.accept_control_stream().await.expect("accept control");
        server_handshake(&mut control, CREDENTIAL).await
    };

    // Viewer presents the WRONG credential.
    let viewer = async {
        let client =
            QuicClient::with_trusted_cert(loopback_config(), &trusted_cert).expect("client bind");
        let conn = client.connect(server_addr).await.expect("connect");
        let mut control = conn.open_control_stream().await.expect("open control");
        client_handshake(&mut control, b"definitely-not-the-password").await
    };

    // Bound both halves so a buggy handshake can never hang the suite.
    let (host_result, viewer_result) = tokio::join!(
        tokio::time::timeout(std::time::Duration::from_secs(5), host),
        tokio::time::timeout(std::time::Duration::from_secs(5), viewer),
    );
    let host_result = host_result.expect("host handshake did not resolve in 5s");
    let viewer_result = viewer_result.expect("viewer handshake did not resolve in 5s");

    // The host MUST refuse the viewer: the client auth proof is HMAC-bound to
    // the credential, so with the wrong credential it cannot verify, and the
    // host returns `Err(Auth)` — never enabling crypto nor granting any key.
    assert!(
        matches!(&host_result, Err(LuminaError::Auth(_))),
        "host must reject a viewer with the wrong credential, got: {:?}",
        host_result.as_ref().err()
    );

    // The viewer MUST also fail: the host aborts right after the proof check
    // fails, so no server proof is ever sent and the viewer's pending recv on
    // the control stream errors out.
    assert!(
        viewer_result.is_err(),
        "viewer must not establish a session with the wrong credential, got: {:?}",
        viewer_result.as_ref().err()
    );
}

/// Version 3 over real QUIC: the viewer pins the host certificate, both sides
/// bind the TLS exporter, and the host signs with its listener key.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn pinned_quic_handshake_binds_tls_and_proves_the_host_identity() {
    install_ring_provider();
    let server = QuicServer::new(loopback_config()).expect("server bind");
    let server_addr = server.local_addr().expect("local addr");
    let trusted_cert = server.identity().cert();
    let identity = lumina_transport::HostIdentity::new(server.identity()).expect("identity");
    let host = tokio::spawn(async move {
        let conn = server.accept().await.expect("accept connection");
        let mut control = conn.accept_control_stream().await.expect("accept control");
        let authenticated = lumina_transport::server_handshake_quic(
            &mut control,
            &conn,
            &[("viewer-1".to_owned(), CREDENTIAL.to_vec())],
            &identity,
        )
        .await
        .expect("host handshake");
        tokio::time::sleep(std::time::Duration::from_millis(200)).await;
        authenticated
    });
    let client =
        QuicClient::with_trusted_cert(loopback_config(), &trusted_cert).expect("client bind");
    let conn = client.connect(server_addr).await.expect("connect");
    let mut control = conn.open_control_stream().await.expect("open control");
    let pin =
        lumina_transport::HostPin::new(lumina_crypto::cert_fingerprint(&trusted_cert).to_vec())
            .expect("pin");
    let viewer_secret = tokio::time::timeout(
        std::time::Duration::from_secs(10),
        lumina_transport::client_handshake_pinned(&mut control, &conn, CREDENTIAL, &pin),
    )
    .await
    .expect("viewer handshake did not complete within 10s")
    .expect("viewer handshake");
    let authenticated = host.await.expect("host task panicked");
    assert!(authenticated.bound);
    assert_eq!(
        viewer_secret.key(LABEL_VIDEO_S2C),
        authenticated.secret.key(LABEL_VIDEO_S2C)
    );
}
