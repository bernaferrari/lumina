//! End-to-end integration test: a real host↔viewer Lumina session over
//! loopback QUIC, through the authenticated E2EE handshake.
//!
//! This exercises a *genuine*
//! QUIC connection (quinn) on `127.0.0.1` with an ephemeral port — nothing is
//! mocked. It proves:
//!
//! 1. **Positive round-trip:** a synthetic video keyframe, sealed on the host
//!    with the per-session host→viewer video key derived from the authenticated
//!    hybrid handshake, is recovered bit-for-bit on the viewer.
//! 2. **Authentication is enforced:** a viewer that presents the *wrong*
//!    credential is rejected — no `SessionSecret`, and therefore no video key,
//!    is ever granted.
//!
//! The test stays at the transport+crypto layer (the place the E2EE session
//! actually lives) and deliberately avoids the heavy `lumina-ffi` global ENGINE
//! state — no capture/encode is required to prove the sealed path.

use std::net::SocketAddr;

use lumina_core::capabilities::VideoCodec;
use lumina_core::control::ControlMessage;
use lumina_core::error::LuminaError;
use lumina_crypto::{Decryptor, Encryptor, LABEL_VIDEO_S2C};
use lumina_transport::{
    QuicClient, QuicConfig, QuicServer, VideoPacket, client_handshake, server_handshake,
    session_intent,
};

/// The shared credential both endpoints know (e.g. device access code). Because
/// it is mixed into HKDF-Extract, only parties that know it can derive traffic
/// keys. This does not protect against a relay that already knows the credential.
const CREDENTIAL: &[u8] = b"e2ee-test-password";

/// A `QuicConfig` bound to an ephemeral loopback port (`127.0.0.1:0`). Each
/// server and client endpoint gets its own OS-assigned port.
fn loopback_config() -> QuicConfig {
    QuicConfig {
        bind_addr: "127.0.0.1:0"
            .parse::<SocketAddr>()
            .expect("valid loopback addr"),
        ..QuicConfig::default()
    }
}

/// A small fake AV1-ish keyframe payload. We never decode it — we only assert
/// that whatever bytes the host seals are the exact bytes the viewer recovers,
/// so the content is arbitrary but non-trivial (128 distinct bytes).
fn synthetic_payload() -> Vec<u8> {
    (0..128u32).map(|i| (i & 0xff) as u8).collect()
}

/// Install rustls's process-default crypto provider (ring).
///
/// rustls 0.23 will not auto-select a provider when more than one backend is
/// reachable in the dependency graph (here `ring` via lumina_transport and
/// `aws-lc-rs` pulled in transitively by reqwest), so the first QUIC TLS call
/// panics unless a default is installed. Idempotent: a second call returns
/// `Err`, which we ignore — tests run in one process and all install the same
/// ring provider.
fn install_ring_provider() {
    let _ = rustls::crypto::ring::default_provider().install_default();
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn negotiated_datagrams_preserve_pinned_e2ee_and_allow_control_during_media() {
    install_ring_provider();
    let server = QuicServer::new(QuicConfig {
        experimental_video_datagrams: true,
        ..loopback_config()
    })
    .unwrap();
    let address = server.local_addr().unwrap();
    let cert = server.identity().cert();
    let identity = lumina_transport::HostIdentity::new(server.identity()).unwrap();
    let pin = lumina_transport::HostPin::new(cert.to_vec()).unwrap();
    let host = tokio::spawn(async move {
        let connection = server.accept().await.unwrap();
        let mut control = connection.accept_control_stream().await.unwrap();
        let authenticated = lumina_transport::server_handshake_quic(
            &mut control,
            &connection,
            &[("viewer-1".to_owned(), CREDENTIAL.to_vec())],
            &identity,
        )
        .await
        .unwrap();
        assert!(authenticated.bound);
        let secret = authenticated.secret;
        session_intent::server_with_media_codec(&mut control, true, VideoCodec::H264)
            .await
            .unwrap();
        let mut video = connection.open_video_stream().await.unwrap();
        let mut seal = Encryptor::new(&secret.key(LABEL_VIDEO_S2C));
        let original = (0..100_000).map(|i| (i % 251) as u8).collect::<Vec<_>>();
        let mut packet = VideoPacket {
            timestamp_us: 7,
            width: 1920,
            height: 1080,
            keyframe: true,
            encrypted: true,
            payload: original,
        };
        lumina_crypto::encrypt_video_packet(&mut seal, &mut packet, &[]).unwrap();
        // Start the 100 kB keyframe before polling control. It exceeds the
        // 16 KiB datagram queue, so QUIC must pace it alongside reliable data.
        let chat = ControlMessage::chat("control while media sends", true);
        let (sent, control_sent) = tokio::join!(
            biased;
            video.send_packet(&packet),
            control.send_message(&chat),
        );
        assert!(sent.unwrap(), "first keyframe missed its send deadline");
        control_sent.unwrap();
        assert_eq!(
            control
                .recv_message()
                .await
                .unwrap()
                .parse_chat()
                .unwrap()
                .text,
            "media authenticated"
        );
    });
    let client = QuicClient::with_trusted_cert(loopback_config(), &cert).unwrap();
    let connection = client.connect(address).await.unwrap();
    let mut control = connection.open_control_stream().await.unwrap();
    let secret =
        lumina_transport::client_handshake_pinned(&mut control, &connection, CREDENTIAL, &pin)
            .await
            .unwrap();
    let mut payload = lumina_core::control::SessionOpenPayload::versioned(true);
    payload
        .features
        .push(lumina_core::control::SESSION_FEATURE_VIDEO_DATAGRAMS.into());
    session_intent::client_with_payload(&mut control, payload)
        .await
        .unwrap();
    let mut video = connection.accept_video_stream().await.unwrap();
    let packet = tokio::time::timeout(std::time::Duration::from_secs(1), video.recv_packet())
        .await
        .unwrap()
        .unwrap();
    assert!(packet.encrypted && packet.keyframe);
    assert_eq!(
        lumina_crypto::decrypt_video_packet(
            &mut Decryptor::new(&secret.key(LABEL_VIDEO_S2C)),
            &packet
        )
        .unwrap(),
        (0..100_000).map(|i| (i % 251) as u8).collect::<Vec<_>>()
    );
    assert_eq!(
        control
            .recv_message()
            .await
            .unwrap()
            .parse_chat()
            .unwrap()
            .text,
        "control while media sends"
    );
    assert!(
        connection.accept_video_stream().await.is_err(),
        "a second datagram reader must fail before waiting for another stream"
    );
    drop(video);
    assert!(
        connection.accept_video_stream().await.is_err(),
        "replacing media requires a fresh connection so old datagrams cannot enter the new sequence"
    );
    control
        .send_message(&ControlMessage::chat("media authenticated", false))
        .await
        .unwrap();
    tokio::time::timeout(std::time::Duration::from_secs(2), host)
        .await
        .unwrap()
        .unwrap();
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn default_host_does_not_activate_experimental_datagrams() {
    install_ring_provider();
    let server = QuicServer::new(loopback_config()).unwrap();
    let address = server.local_addr().unwrap();
    let cert = server.identity().cert();
    let host = tokio::spawn(async move {
        let connection = server.accept().await.unwrap();
        let mut control = connection.accept_control_stream().await.unwrap();
        server_handshake(&mut control, CREDENTIAL).await.unwrap();
        session_intent::server_with_media_codec(&mut control, true, VideoCodec::H264)
            .await
            .unwrap();
        control.recv_message().await.unwrap();
    });
    let client = QuicClient::with_trusted_cert(loopback_config(), &cert).unwrap();
    let connection = client.connect(address).await.unwrap();
    let mut control = connection.open_control_stream().await.unwrap();
    client_handshake(&mut control, CREDENTIAL).await.unwrap();
    let mut intent = lumina_core::control::SessionOpenPayload::versioned(true);
    intent
        .features
        .push(lumina_core::control::SESSION_FEATURE_VIDEO_DATAGRAMS.into());
    control
        .send_message(&ControlMessage {
            kind: lumina_core::control::MSG_SESSION_OPEN,
            payload: serde_json::to_vec(&intent).unwrap(),
        })
        .await
        .unwrap();
    let ack = control.recv_message().await.unwrap();
    let payload: lumina_core::control::SessionOpenAckPayload =
        serde_json::from_slice(&ack.payload).unwrap();
    assert!(
        !payload
            .features
            .iter()
            .any(|f| f == lumina_core::control::SESSION_FEATURE_VIDEO_DATAGRAMS)
    );
    control
        .send_message(&ControlMessage::chat("negotiated default media", false))
        .await
        .unwrap();
    host.await.unwrap();
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn negotiated_video_waits_for_receipts_without_parking_control() {
    use std::sync::{
        Arc,
        atomic::{AtomicUsize, Ordering},
    };
    use std::time::Duration;
    install_ring_provider();
    for (viewer_receipts, host_receipts) in [(true, true), (false, true), (true, false)] {
        let negotiated = viewer_receipts && host_receipts;
        let server = QuicServer::new(loopback_config()).unwrap();
        let address = server.local_addr().unwrap();
        let certificate = server.identity().cert();
        let sent = Arc::new(AtomicUsize::new(0));
        let host_sent = sent.clone();
        let (ready_tx, ready_rx) = tokio::sync::oneshot::channel();
        let host = tokio::spawn(async move {
            let connection = server.accept().await.unwrap();
            let mut control = if host_receipts {
                connection.accept_control_stream().await.unwrap()
            } else {
                // An endpoint without receipt support must not acknowledge it,
                // even when the newer viewer requests it.
                let (send, recv) = connection.accept_bi_stream().await.unwrap();
                lumina_transport::quic::ControlStream::new(send, recv)
            };
            server_handshake(&mut control, CREDENTIAL).await.unwrap();
            assert!(session_intent::server(&mut control).await.unwrap());
            let mut video = connection.open_video_stream().await.unwrap();
            video.set_frame_rate(1); // Deterministic two-frame window on busy CI.
            let writer = tokio::spawn(async move {
                let mut ready_tx = Some(ready_tx);
                for index in 1..=3 {
                    video
                        .send_packet(&VideoPacket {
                            timestamp_us: index,
                            width: 16,
                            height: 16,
                            keyframe: index == 1,
                            encrypted: false,
                            payload: vec![index as u8; 4096],
                        })
                        .await
                        .unwrap();
                    host_sent.fetch_add(1, Ordering::SeqCst);
                    if index == 2 {
                        ready_tx.take().unwrap().send(()).unwrap();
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
                "while video waits"
            );
            control
                .send_message(&ControlMessage::chat("control is responsive", true))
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
                "video consumed"
            );
            let _video = writer.await.unwrap();
        });
        let client = QuicClient::with_trusted_cert(loopback_config(), &certificate).unwrap();
        let connection = client.connect(address).await.unwrap();
        let mut control = connection.open_control_stream().await.unwrap();
        client_handshake(&mut control, CREDENTIAL).await.unwrap();
        let mut intent = lumina_core::control::SessionOpenPayload::versioned(true);
        if viewer_receipts {
            intent.features.push("video_receipts_v1".into());
        }
        session_intent::client_with_payload(&mut control, intent)
            .await
            .unwrap();
        let mut video = connection.accept_video_stream().await.unwrap();
        ready_rx.await.unwrap();
        tokio::time::sleep(Duration::from_millis(50)).await;
        assert_eq!(
            sent.load(Ordering::SeqCst),
            if negotiated { 2 } else { 3 },
            "a parked viewer must bound outstanding video"
        );
        control
            .send_message(&ControlMessage::chat("while video waits", false))
            .await
            .unwrap();
        assert_eq!(
            tokio::time::timeout(Duration::from_secs(1), control.recv_message())
                .await
                .unwrap()
                .unwrap()
                .parse_chat()
                .unwrap()
                .text,
            "control is responsive"
        );
        for index in 1..=3 {
            let packet = tokio::time::timeout(Duration::from_secs(1), video.recv_packet())
                .await
                .unwrap()
                .unwrap();
            assert_eq!(packet.timestamp_us, index);
            assert_eq!(packet.payload, vec![index as u8; 4096]);
        }
        control
            .send_message(&ControlMessage::chat("video consumed", false))
            .await
            .unwrap();
        host.await.unwrap();
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn negotiated_bulk_replies_survive_split_ownership_and_following_records() {
    install_ring_provider();
    for negotiated in [true, false] {
        let server = QuicServer::new(loopback_config()).unwrap();
        let server_addr = server.local_addr().unwrap();
        let trusted_cert = server.identity().cert();
        let expected = ControlMessage {
            kind: lumina_core::control::MSG_COMPANION_RESPONSE,
            payload: br#"{"desktop":"large repeated catalog"}"#.repeat(16_000),
        };
        let outgoing = expected.clone();
        let host = tokio::spawn(async move {
            let conn = server.accept().await.unwrap();
            let mut control = conn.accept_control_stream().await.unwrap();
            server_handshake(&mut control, CREDENTIAL).await.unwrap();
            assert!(!session_intent::server(&mut control).await.unwrap());
            // Production host audio shares this writer with desktop replies.
            let sender = control.split_sender();
            sender.send_message(&outgoing).await.unwrap();
            sender
                .send_message(&ControlMessage::chat("after catalog", true))
                .await
                .unwrap();
            control.recv_message().await.unwrap()
        });
        let client = QuicClient::with_trusted_cert(loopback_config(), &trusted_cert).unwrap();
        let conn = client.connect(server_addr).await.unwrap();
        let mut control = conn.open_control_stream().await.unwrap();
        client_handshake(&mut control, CREDENTIAL).await.unwrap();
        if negotiated {
            session_intent::client_versioned(&mut control, false)
                .await
                .unwrap();
        } else {
            // A peer that does not advertise the extension gets ordinary records.
            session_intent::client_with_payload(
                &mut control,
                lumina_core::control::SessionOpenPayload::versioned(false),
            )
            .await
            .unwrap();
        }
        let (mut sender, mut receiver) = control.into_split().unwrap();
        let receive = async {
            assert_eq!(receiver.recv_message().await.unwrap(), expected);
            assert_eq!(
                receiver
                    .recv_message()
                    .await
                    .unwrap()
                    .parse_chat()
                    .unwrap()
                    .text,
                "after catalog"
            );
            sender
                .send_message(&ControlMessage::chat("ack", false))
                .await
                .unwrap();
            assert_eq!(host.await.unwrap().parse_chat().unwrap().text, "ack");
        };
        tokio::time::timeout(std::time::Duration::from_secs(5), receive)
            .await
            .unwrap();
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn e2e_video_round_trips_through_authenticated_e2ee_handshake() {
    install_ring_provider();
    // --- Host: bind a QUIC server on an ephemeral loopback port. ---
    let server = QuicServer::new(loopback_config()).expect("server bind");
    let server_addr = server.local_addr().expect("local addr");
    // Viewer trusts exactly this self-signed host cert (TOFU / pinned).
    let trusted_cert = server.identity().cert();

    // --- HOST task ---
    // Accept one connection, accept the viewer-opened control stream, run the
    // host side of the authenticated ECDHE handshake, then open the video
    // stream, seal ONE synthetic keyframe with the host→viewer video key, and
    // send it. It runs on its OWN task (`tokio::spawn`), not `tokio::join!`-ed
    // onto the viewer's task, so each side gets independent poll time — the
    // real two-process layout.
    //
    // Stream DIRECTION is what made this test hang, fixed by one rule: the side
    // that WRITES a stream must be the one that OPENS it. quinn only delivers a
    // peer-opened stream to `accept_bi` once the peer has actually written to
    // it (a STREAM frame) — a bare `open_bi` is invisible on the wire (verified
    // against quinn 0.11.9: accept_bi does not resolve without a write). So the
    // viewer opens control (it writes the first handshake message) and the host
    // opens video (it writes the sealed keyframe); the other side accepts. The
    // original test had the viewer open the video stream it never writes, so
    // the host's `accept_video` waited forever.
    let host_handle = tokio::spawn(async move {
        let conn = server.accept().await.expect("accept connection");

        // Accept the viewer-OPENED control stream. quinn hands a peer-opened
        // stream to accept_bi only once the peer writes to it, so this resolves
        // exactly when the viewer's first handshake message (ClientHello)
        // arrives.
        let mut control = conn.accept_control_stream().await.expect("accept control");

        // Authenticated ECDHE handshake — host side. Control remains disabled
        // unless a real ClientHello arrives and authentication completes.
        let secret = server_handshake(&mut control, CREDENTIAL)
            .await
            .expect("host handshake");
        eprintln!("HOST: handshake done");

        // Host OPENs the video stream because the host is the side that WRITES
        // to it (the sealed keyframe). The viewer's accept_video resolves only
        // once we write here — matching the host→viewer data direction.
        let mut video = conn.open_video_stream().await.expect("open video");

        // Seal the synthetic payload with the host→viewer video channel key.
        let mut seal = Encryptor::new(&secret.key(LABEL_VIDEO_S2C));
        let plaintext = synthetic_payload();
        let mut packet = VideoPacket {
            timestamp_us: 1,
            width: 320,
            height: 180,
            keyframe: true,
            encrypted: true,
            payload: plaintext,
        };
        lumina_crypto::encrypt_video_packet(&mut seal, &mut packet, &[]).expect("encrypt frame");
        eprintln!("HOST: sending video packet...");
        video.send_packet(&packet).await.expect("send packet");
        eprintln!("HOST: video packet sent");
        // Keep the connection alive briefly so quinn flushes the frame before
        // this task returns and drops the stream (otherwise the viewer's
        // recv can race the connection close in the test harness).
        tokio::time::sleep(std::time::Duration::from_millis(300)).await;

        secret
    });

    // --- VIEWER task ---
    // Connect with the pinned cert, OPEN the control stream (the viewer writes
    // the first handshake message), run the viewer side of the handshake with
    // the *matching* credential, then accept the host-opened video stream and
    // decrypt the one frame with the same video key.
    let viewer = async {
        let client =
            QuicClient::with_trusted_cert(loopback_config(), &trusted_cert).expect("client bind");
        let conn = client.connect(server_addr).await.expect("connect");
        eprintln!("VIEWER: connected");

        // Viewer OPENs control because the handshake is viewer-initiated: it
        // must write the ClientHello, and the host's accept_control resolves
        // only once that write lands.
        let mut control = conn.open_control_stream().await.expect("open control");

        let secret = client_handshake(&mut control, CREDENTIAL)
            .await
            .expect("viewer handshake");

        // Accept the host-OPENED video stream; this blocks until the host
        // writes the sealed keyframe (right after its own handshake completes).
        let mut video = conn.accept_video_stream().await.expect("accept video");
        let packet = video.recv_packet().await.expect("recv packet");

        let mut open = Decryptor::new(&secret.key(LABEL_VIDEO_S2C));
        let plaintext =
            lumina_crypto::decrypt_video_packet(&mut open, &packet).expect("decrypt frame");

        (secret, packet, plaintext)
    };

    // Bound both halves at 10s so a future regression fails loudly instead of
    // hanging the suite. 10s is comfortably above the loopback round-trip even
    // under contention.
    let (viewer_secret, recv_packet, recv_plaintext) =
        tokio::time::timeout(std::time::Duration::from_secs(10), viewer)
            .await
            .expect("viewer did not complete the round-trip within 10s");

    let host_secret = tokio::time::timeout(std::time::Duration::from_secs(10), host_handle)
        .await
        .expect("host did not complete the round-trip within 10s")
        .expect("host task panicked");

    // 1. The handshake succeeded on BOTH sides and both endpoints converged on
    //    the same host→viewer video key (mutual authentication + key agreement).
    assert_eq!(
        host_secret.key(LABEL_VIDEO_S2C),
        viewer_secret.key(LABEL_VIDEO_S2C),
        "host and viewer must derive the same video key from the handshake"
    );

    // 2. Packet metadata survived the trip as a sealed keyframe.
    assert!(recv_packet.keyframe, "keyframe flag lost in transit");
    assert!(recv_packet.encrypted, "encrypted flag lost in transit");
    assert_eq!(
        recv_packet.timestamp_us, 1,
        "timestamp_us changed in transit"
    );

    // 3. The AEAD-protected payload round-trips bit-for-bit: what the host
    //    sealed is exactly what the viewer recovered.
    assert_eq!(
        recv_plaintext,
        synthetic_payload(),
        "viewer-decrypted payload must equal the host's original plaintext"
    );
}

#[tokio::test]
async fn wrong_credential_is_rejected_by_e2ee_handshake() {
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

    // Viewer presents the *wrong* credential.
    let viewer = async {
        let client =
            QuicClient::with_trusted_cert(loopback_config(), &trusted_cert).expect("client bind");
        let conn = client.connect(server_addr).await.expect("connect");
        let mut control = conn.open_control_stream().await.expect("open control");
        client_handshake(&mut control, b"wrong-password").await
    };

    // Bound both sides so a buggy handshake can never hang the test.
    let (host_result, viewer_result) = tokio::join!(
        tokio::time::timeout(std::time::Duration::from_secs(5), host),
        tokio::time::timeout(std::time::Duration::from_secs(5), viewer),
    );

    let host_result = host_result.expect("host handshake did not resolve in 5s");
    let viewer_result = viewer_result.expect("viewer handshake did not resolve in 5s");

    // The host MUST refuse the viewer: the auth proof is HMAC-bound to the
    // credential, so with the wrong credential it cannot verify, and the host
    // returns `Err(Auth)` without enabling crypto or granting any video key.
    assert!(
        matches!(&host_result, Err(LuminaError::Auth(_))),
        "host must reject a viewer with the wrong credential, got: {:?}",
        host_result.as_ref().err()
    );

    // The viewer MUST also fail to establish a session. Because the host aborts
    // right after the proof check fails, no server proof is ever sent; the
    // viewer's proof-verify or its pending recv on the control stream errors.
    assert!(
        viewer_result.is_err(),
        "viewer must not establish a session with the wrong credential, got: {:?}",
        viewer_result.as_ref().err()
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn encrypted_control_message_round_trips_after_handshake() {
    install_ring_provider();
    let server = QuicServer::new(loopback_config()).expect("server bind");
    let server_addr = server.local_addr().expect("local addr");
    let trusted_cert = server.identity().cert();

    let host = tokio::spawn(async move {
        let conn = server.accept().await.expect("accept connection");
        let mut control = conn.accept_control_stream().await.expect("accept control");
        server_handshake(&mut control, CREDENTIAL)
            .await
            .expect("host handshake");
        control
            .recv_message()
            .await
            .expect("encrypted control receive")
    });

    let client = QuicClient::with_trusted_cert(loopback_config(), &trusted_cert).expect("client");
    let conn = client.connect(server_addr).await.expect("connect");
    let mut control = conn.open_control_stream().await.expect("open control");
    client_handshake(&mut control, CREDENTIAL)
        .await
        .expect("client handshake");
    control
        .send_message(&ControlMessage::chat("encrypted companion", false))
        .await
        .expect("encrypted control send");

    let message = tokio::time::timeout(std::time::Duration::from_secs(5), host)
        .await
        .expect("host receive timeout")
        .expect("host task panic");
    assert_eq!(
        message.parse_chat().expect("chat payload").text,
        "encrypted companion"
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn cancelled_fragmented_plaintext_receive_preserves_next_record() {
    install_ring_provider();
    let server = QuicServer::new(loopback_config()).expect("server bind");
    let server_addr = server.local_addr().expect("local addr");
    let trusted_cert = server.identity().cert();
    let (ready_tx, ready_rx) = tokio::sync::oneshot::channel();
    let (prefix_tx, prefix_rx) = tokio::sync::oneshot::channel();
    let (rest_tx, rest_rx) = tokio::sync::oneshot::channel();

    let host = tokio::spawn(async move {
        let conn = server.accept().await.expect("accept connection");
        let (send, recv) = conn.accept_bi_stream().await.expect("accept raw control");
        let mut control = lumina_transport::quic::ControlStream::new(send, recv);
        ready_tx.send(()).unwrap();
        prefix_rx.await.unwrap();
        let timed =
            tokio::time::timeout(std::time::Duration::from_millis(1), control.recv_message()).await;
        assert!(timed.is_err(), "partial record should still be pending");
        rest_tx.send(()).unwrap();
        let first = tokio::time::timeout(std::time::Duration::from_secs(5), control.recv_message())
            .await
            .expect("first receive timeout")
            .expect("first receive failed");
        let second =
            tokio::time::timeout(std::time::Duration::from_secs(5), control.recv_message())
                .await
                .expect("second receive timeout")
                .expect("second receive failed");
        (first, second)
    });

    let client = QuicClient::with_trusted_cert(loopback_config(), &trusted_cert).expect("client");
    let conn = client.connect(server_addr).await.expect("connect");
    let (mut send, _recv) = conn.open_bi_stream().await.expect("open raw control");
    // Plaintext before authentication carries only handshake-phase kinds.
    let handshake = |text: &str| ControlMessage {
        kind: lumina_core::control::MSG_HANDSHAKE,
        payload: text.as_bytes().to_vec(),
    };
    let first = handshake("fragmented").encode();
    let second = handshake("next").encode();
    send.write_all(&first[..4]).await.expect("write prefix");
    ready_rx.await.unwrap();
    tokio::time::sleep(std::time::Duration::from_millis(20)).await;
    prefix_tx.send(()).unwrap();
    rest_rx.await.unwrap();
    send.write_all(&first[4..]).await.expect("write remainder");
    send.write_all(&second).await.expect("write next record");

    let (first, second) = tokio::time::timeout(std::time::Duration::from_secs(5), host)
        .await
        .expect("host task timeout")
        .expect("host task panic");
    assert_eq!(first.payload, b"fragmented");
    assert_eq!(second.payload, b"next");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn authenticated_control_only_session_negotiates_without_video() {
    install_ring_provider();
    let server = QuicServer::new(loopback_config()).expect("server bind");
    let server_addr = server.local_addr().expect("local addr");
    let trusted_cert = server.identity().cert();
    let host = tokio::spawn(async move {
        let conn = server.accept().await.expect("accept connection");
        let mut control = conn.accept_control_stream().await.expect("accept control");
        server_handshake(&mut control, CREDENTIAL)
            .await
            .expect("host handshake");
        let video = session_intent::server_with_media_policy(&mut control, false)
            .await
            .expect("control-only intent");
        tokio::time::sleep(std::time::Duration::from_millis(100)).await;
        video
    });
    let client = QuicClient::with_trusted_cert(loopback_config(), &trusted_cert).expect("client");
    let conn = client.connect(server_addr).await.expect("connect");
    let mut control = conn.open_control_stream().await.expect("open control");
    client_handshake(&mut control, CREDENTIAL)
        .await
        .expect("client handshake");
    session_intent::client(&mut control, false)
        .await
        .expect("client control-only intent");
    assert!(
        !tokio::time::timeout(std::time::Duration::from_secs(5), host)
            .await
            .expect("host timeout")
            .expect("host panic")
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn authenticated_video_session_reports_the_hosts_actual_codec() {
    install_ring_provider();
    for codec in [VideoCodec::H264, VideoCodec::H265] {
        let server = QuicServer::new(loopback_config()).expect("server bind");
        let server_addr = server.local_addr().expect("local addr");
        let trusted_cert = server.identity().cert();
        let host = tokio::spawn(async move {
            let conn = server.accept().await.expect("accept connection");
            let mut control = conn.accept_control_stream().await.expect("accept control");
            server_handshake(&mut control, CREDENTIAL)
                .await
                .expect("host handshake");
            let video = session_intent::server_with_media_codec(&mut control, true, codec)
                .await
                .expect("video intent");
            tokio::time::sleep(std::time::Duration::from_millis(100)).await;
            video
        });
        let client =
            QuicClient::with_trusted_cert(loopback_config(), &trusted_cert).expect("client");
        let conn = client.connect(server_addr).await.expect("connect");
        let mut control = conn.open_control_stream().await.expect("open control");
        client_handshake(&mut control, CREDENTIAL)
            .await
            .expect("client handshake");
        assert_eq!(
            session_intent::client_with_host_codec(&mut control)
                .await
                .unwrap(),
            codec
        );
        assert!(host.await.expect("host task"));
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn video_client_rejects_hosts_without_a_codec_report() {
    install_ring_provider();
    let server = QuicServer::new(loopback_config()).expect("server bind");
    let server_addr = server.local_addr().expect("local addr");
    let trusted_cert = server.identity().cert();
    let host = tokio::spawn(async move {
        let conn = server.accept().await.expect("accept connection");
        let mut control = conn.accept_control_stream().await.expect("accept control");
        server_handshake(&mut control, CREDENTIAL)
            .await
            .expect("host handshake");
        let video = session_intent::server_with_media_policy(&mut control, true)
            .await
            .expect("legacy video intent");
        tokio::time::sleep(std::time::Duration::from_millis(100)).await;
        video
    });
    let client = QuicClient::with_trusted_cert(loopback_config(), &trusted_cert).expect("client");
    let conn = client.connect(server_addr).await.expect("connect");
    let mut control = conn.open_control_stream().await.expect("open control");
    client_handshake(&mut control, CREDENTIAL)
        .await
        .expect("client handshake");
    assert!(matches!(
        session_intent::client_with_host_codec(&mut control).await,
        Err(LuminaError::NegotiationFailed(_))
    ));
    assert!(host.await.expect("host task"));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn cursor_channel_is_opt_in_and_authenticated_independently_of_video() {
    use lumina_core::remote_cursor::{CursorShape, RemoteCursorUpdate};
    install_ring_provider();
    for available in [false, true] {
        let server = QuicServer::new(loopback_config()).unwrap();
        let address = server.local_addr().unwrap();
        let cert = server.identity().cert();
        let update = RemoteCursorUpdate {
            display_index: 0,
            visible: true,
            x: 0.2,
            y: 0.3,
            shape: Some(CursorShape {
                width: 1,
                height: 1,
                hotspot_x: 0,
                hotspot_y: 0,
                rgba: vec![255, 128, 64, 128],
            }),
            reset: false,
        };
        let expected = update.clone();
        let host = tokio::spawn(async move {
            let connection = server.accept().await.unwrap();
            let mut control = connection.accept_control_stream().await.unwrap();
            server_handshake(&mut control, CREDENTIAL).await.unwrap();
            let (video, cursor) = session_intent::server_with_cursor_and_codec(
                &mut control,
                true,
                VideoCodec::H264,
                available,
            )
            .await
            .unwrap();
            assert!(video);
            assert_eq!(cursor, available);
            if cursor {
                control
                    .send_message(&update.message().unwrap())
                    .await
                    .unwrap();
            }
            tokio::time::sleep(std::time::Duration::from_millis(100)).await;
        });
        let client = QuicClient::with_trusted_cert(loopback_config(), &cert).unwrap();
        let connection = client.connect(address).await.unwrap();
        let mut control = connection.open_control_stream().await.unwrap();
        client_handshake(&mut control, CREDENTIAL).await.unwrap();
        let (codec, cursor) = session_intent::client_with_cursor_and_codec(&mut control)
            .await
            .unwrap();
        assert_eq!(codec, VideoCodec::H264);
        assert_eq!(cursor, available);
        if cursor {
            assert_eq!(
                RemoteCursorUpdate::parse(&control.recv_message().await.unwrap()).unwrap(),
                expected
            );
        }
        host.await.unwrap();
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn authenticated_viewer_profile_is_bounded_before_media_starts() {
    use lumina_core::control::StreamConfigPayload;
    install_ring_provider();
    let limit = StreamConfigPayload {
        max_width: 1920,
        max_height: 1080,
        max_fps: 60,
        bitrate_kbps: 12000,
        color_space: "SRGB".into(),
    };
    for (width, height, fps, bitrate) in [(1280, 720, 30, 2000), (3840, 2160, 144, 40000)] {
        let request = StreamConfigPayload {
            max_width: width,
            max_height: height,
            max_fps: fps,
            bitrate_kbps: bitrate,
            color_space: "srgb".into(),
        };
        let expected = StreamConfigPayload {
            max_width: width.min(limit.max_width),
            max_height: height.min(limit.max_height),
            max_fps: fps.min(limit.max_fps),
            bitrate_kbps: bitrate.min(limit.bitrate_kbps),
            color_space: "SRGB".into(),
        };
        let server = QuicServer::new(loopback_config()).unwrap();
        let address = server.local_addr().unwrap();
        let certificate = server.identity().cert();
        let host_limit = limit.clone();
        let host_expected = expected.clone();
        let host = tokio::spawn(async move {
            let connection = server.accept().await.unwrap();
            let mut control = connection.accept_control_stream().await.unwrap();
            server_handshake(&mut control, CREDENTIAL).await.unwrap();
            let (video, cursor, profile) = session_intent::server_with_cursor_codec_and_profile(
                &mut control,
                true,
                VideoCodec::H264,
                false,
                host_limit,
            )
            .await
            .unwrap();
            assert!(video);
            assert!(!cursor);
            assert_eq!(profile, Some(host_expected));
            tokio::time::sleep(std::time::Duration::from_millis(100)).await;
        });
        let client = QuicClient::with_trusted_cert(loopback_config(), &certificate).unwrap();
        let connection = client.connect(address).await.unwrap();
        let mut control = connection.open_control_stream().await.unwrap();
        client_handshake(&mut control, CREDENTIAL).await.unwrap();
        let (codec, cursor, profile) =
            session_intent::client_with_cursor_codec_and_profile(&mut control, request)
                .await
                .unwrap();
        assert_eq!(codec, VideoCodec::H264);
        assert!(!cursor);
        assert_eq!(profile, expected);
        host.await.unwrap();
    }
}
