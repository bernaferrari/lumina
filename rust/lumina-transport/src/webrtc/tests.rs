use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::time::Duration;

use async_trait::async_trait;
use lumina_core::error::LuminaError;
use lumina_crypto::Encryptor;
use reqwest::Client;
use tokio::sync::{Mutex, mpsc, watch};
use webrtc::peer_connection::{
    PeerConnection, PeerConnectionBuilder, PeerConnectionEventHandler, RTCPeerConnectionState,
};

use super::peer::{
    ChannelTasks, ConnectionEvents, PeerLifetime, spawn_incoming_channels, spawn_rtt_sampler,
};
use super::{
    CONTROL_WRITE_TIMEOUT, WebRtcConfig, WebRtcConnection, bounded_control_write,
    dtls_channel_binding,
};

#[tokio::test]
async fn terminal_peer_event_retires_retained_channel_pumps() {
    for terminal in [
        RTCPeerConnectionState::Failed,
        RTCPeerConnectionState::Closed,
    ] {
        let tasks = Arc::new(ChannelTasks::default());
        let (incoming_tx, incoming_rx) = mpsc::channel(1);
        let (video_tx, _) = mpsc::channel(1);
        let (control_tx, _) = mpsc::channel(1);
        tasks.track(spawn_incoming_channels(
            incoming_rx,
            video_tx,
            control_tx,
            Arc::new(Mutex::new(None)),
            Arc::new(Mutex::new(None)),
            tasks.clone(),
        ));
        let (state_tx, state_rx) = watch::channel(RTCPeerConnectionState::Connected);
        let events = ConnectionEvents {
            client: Client::new(),
            config: WebRtcConfig {
                signaling_url: "http://127.0.0.1:1".into(),
                session_id: "retained-owner".into(),
                session_token: None,
                stun_url: None,
            },
            incoming_tx: Some(incoming_tx.clone()),
            state_tx,
            tasks: tasks.clone(),
            host: false,
            restart_in_use: AtomicBool::new(false),
        };
        events.on_connection_state_change(terminal).await;
        assert_eq!(*state_rx.borrow(), terminal);
        let retired = tokio::time::timeout(Duration::from_millis(100), async {
            while !incoming_tx.is_closed() {
                tokio::task::yield_now().await;
            }
        })
        .await;
        tasks.cancel();
        assert!(
            retired.is_ok(),
            "terminal peer event must retire pumps even while its event owner remains retained"
        );
    }
}

struct NoopEvents;

#[async_trait]
impl PeerConnectionEventHandler for NoopEvents {}

async fn real_peer() -> Arc<dyn PeerConnection> {
    Arc::new(
        PeerConnectionBuilder::new()
            .with_handler(Arc::new(NoopEvents))
            .with_udp_addrs(vec!["127.0.0.1:0".to_owned()])
            .build()
            .await
            .expect("local peer must initialize"),
    )
}

fn connection_with_sampler(
    peer: Arc<dyn PeerConnection>,
    state_rx: watch::Receiver<RTCPeerConnectionState>,
) -> WebRtcConnection {
    let (_, video_rx) = mpsc::channel(1);
    let (_, control_rx) = mpsc::channel(1);
    let rtt_ms = Arc::new(AtomicU64::new(0));
    let rtt_sampler = spawn_rtt_sampler(Arc::clone(&peer), state_rx, Arc::clone(&rtt_ms));
    WebRtcConnection {
        _lifetime: PeerLifetime::new(Arc::clone(&peer), Arc::new(ChannelTasks::default())),
        _peer: peer,
        _rtt_sampler: rtt_sampler,
        video_rx: parking_lot::Mutex::new(Some(video_rx)),
        video_tx: Arc::new(Mutex::new(None)),
        control_rx: Mutex::new(control_rx),
        control_tx: Arc::new(Mutex::new(None)),
        file_transfer_status: AtomicBool::new(false),
        clipboard_parts: AtomicBool::new(false),
        clipboard_rx: parking_lot::Mutex::default(),
        clipboard_tx: Mutex::new(()),
        control_crypto: parking_lot::Mutex::new(None),
        rtt_ms,
        handshake_binding: [0; 32],
    }
}

#[test]
fn dtls_binding_covers_both_fingerprints_and_ignores_formatting() {
    let offer = "v=0\r\na=fingerprint:sha-256 AA:BB\r\na=setup:actpass\r\n";
    let answer = "v=0\r\na=fingerprint:sha-256 CC:DD\r\n";
    let binding = dtls_channel_binding(offer, answer).unwrap();
    // Same fingerprints, other case, order and repetition: same binding.
    let restated = "a=fingerprint:sha-256 cc:dd\na=fingerprint:sha-256 CC:DD\n";
    assert_eq!(dtls_channel_binding(offer, restated).unwrap(), binding);
    // A relay substituting either side's fingerprint changes it.
    let forged = "a=fingerprint:sha-256 EE:FF\r\n";
    assert_ne!(dtls_channel_binding(forged, answer).unwrap(), binding);
    assert_ne!(dtls_channel_binding(offer, forged).unwrap(), binding);
    // Roles are not interchangeable, and a description without one fails.
    assert_ne!(dtls_channel_binding(answer, offer).unwrap(), binding);
    assert!(dtls_channel_binding("v=0\r\n", answer).is_err());
}

#[tokio::test]
async fn closing_connection_rejects_an_already_queued_authenticated_mutation() {
    let peer = real_peer().await;
    let (_state_tx, state_rx) = watch::channel(RTCPeerConnectionState::Connected);
    let mut connection = connection_with_sampler(peer, state_rx);
    let (wire, receive) = mpsc::channel(1);
    connection.control_rx = Mutex::new(receive);
    connection
        .enable_control_crypto(&[0x41; 32], &[0x73; 32])
        .unwrap();
    let command = lumina_core::control::ControlMessage {
        kind: lumina_core::control::MSG_INPUT,
        payload: b"queued-mutation".to_vec(),
    }
    .encode();
    wire.send(Encryptor::new(&[0x73; 32]).encrypt(&command).unwrap())
        .await
        .unwrap();
    connection.close().await;
    assert!(
        connection.recv_control().await.is_err(),
        "closing a revoked peer must reject queued mutations before dispatch"
    );
}

#[tokio::test]
async fn authenticated_control_rejects_plaintext_tamper_replay_and_direction_reflection() {
    use crate::handshake::{HandshakeIo, WebRtcHandshakeIo};
    let peer = real_peer().await;
    let (_state_tx, state_rx) = watch::channel(RTCPeerConnectionState::Connected);
    let mut connection = connection_with_sampler(peer, state_rx);
    let (wire, receive) = mpsc::channel(8);
    connection.control_rx = Mutex::new(receive);
    let send_key = [0x41; 32];
    let receive_key = [0x73; 32];
    let mut io = WebRtcHandshakeIo {
        connection: &connection,
    };
    let _ = io.enable_control_crypto(&send_key, &receive_key);

    let control = lumina_core::control::ControlMessage::input("paired-fixture").encode();
    wire.send(control.clone()).await.unwrap();
    assert!(
        connection.recv_control().await.is_err(),
        "forwarding a valid handshake cannot authorize relay-injected plaintext controls"
    );
    let mut remote = Encryptor::new(&receive_key);
    let record = remote.encrypt(&control).unwrap();
    let mut tampered = record.clone();
    *tampered.last_mut().unwrap() ^= 1;
    wire.send(tampered).await.unwrap();
    assert!(connection.recv_control().await.is_err());
    wire.send(record.clone()).await.unwrap();
    assert_eq!(connection.recv_control().await.unwrap(), control);
    wire.send(record).await.unwrap();
    assert!(
        connection.recv_control().await.is_err(),
        "a valid control must dispatch at most once"
    );
    wire.send(Encryptor::new(&send_key).encrypt(&control).unwrap())
        .await
        .unwrap();
    assert!(
        connection.recv_control().await.is_err(),
        "opposite-direction ciphertext must not be accepted"
    );
    assert!(
        connection
            .enable_control_crypto(&send_key, &receive_key)
            .is_err(),
        "key reinstallation must never reset a nonce counter"
    );
    connection.close().await;
}

#[tokio::test(start_paused = true)]
async fn stalled_control_write_fails_within_the_deadline_and_retires_the_connection() {
    let retired = std::sync::atomic::AtomicBool::new(false);
    let started = tokio::time::Instant::now();
    let result = bounded_control_write(
        std::future::pending::<std::result::Result<usize, String>>(),
        || retired.store(true, Ordering::SeqCst),
    )
    .await;
    assert!(matches!(result, Err(LuminaError::Transport(_))));
    assert_eq!(started.elapsed(), CONTROL_WRITE_TIMEOUT);
    assert!(retired.load(Ordering::SeqCst));

    let quick = bounded_control_write(async { Ok::<_, String>(3usize) }, || {
        panic!("a completed write must not retire the connection")
    })
    .await;
    assert!(quick.is_ok());
}

#[tokio::test]
async fn control_kinds_are_read_only_in_their_own_phase() {
    use lumina_core::control::{ControlMessage, MSG_ACCESS_REVEAL, MSG_HANDSHAKE, MSG_INPUT};
    let peer = real_peer().await;
    let (_state_tx, state_rx) = watch::channel(RTCPeerConnectionState::Connected);
    let mut connection = connection_with_sampler(peer, state_rx);
    let (wire, receive) = mpsc::channel(8);
    connection.control_rx = Mutex::new(receive);
    let frame = |kind| {
        ControlMessage {
            kind,
            payload: b"{}".to_vec(),
        }
        .encode()
    };

    // Before authentication: handshake frames pass, authenticated-only
    // kinds are refused in both directions.
    wire.send(frame(MSG_HANDSHAKE)).await.unwrap();
    assert!(connection.recv_control().await.is_ok());
    wire.send(frame(MSG_INPUT)).await.unwrap();
    assert!(connection.recv_control().await.is_err());
    assert!(connection.send_control(&frame(MSG_INPUT)).await.is_err());

    // After authentication: a sealed handshake or reveal frame is refused.
    let receive_key = [0x73; 32];
    connection
        .enable_control_crypto(&[0x41; 32], &receive_key)
        .unwrap();
    let mut remote = Encryptor::new(&receive_key);
    for kind in [MSG_HANDSHAKE, MSG_ACCESS_REVEAL] {
        wire.send(remote.encrypt(&frame(kind)).unwrap())
            .await
            .unwrap();
        assert!(
            connection.recv_control().await.is_err(),
            "kind {kind} must never be read after authentication"
        );
    }
    wire.send(remote.encrypt(&frame(MSG_INPUT)).unwrap())
        .await
        .unwrap();
    assert_eq!(connection.recv_control().await.unwrap(), frame(MSG_INPUT));
    connection.close().await;
}

#[tokio::test]
async fn dropping_connection_releases_peer_retained_by_production_rtt_sampler() {
    let peer = real_peer().await;
    let retained_peer = Arc::downgrade(&peer);
    let (_state_tx, state_rx) = watch::channel(RTCPeerConnectionState::Connected);
    let connection = connection_with_sampler(peer, state_rx);
    assert!(retained_peer.upgrade().is_some());
    drop(connection);
    tokio::time::timeout(Duration::from_secs(1), async {
        while retained_peer.upgrade().is_some() {
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
    })
    .await
    .expect("retiring the connection must release its sampler's actual peer reference");
}

#[tokio::test]
async fn terminal_connection_states_release_sampler_peer_while_guard_remains_alive() {
    for terminal in [
        RTCPeerConnectionState::Closed,
        RTCPeerConnectionState::Failed,
    ] {
        let peer = real_peer().await;
        let retained_peer = Arc::downgrade(&peer);
        let (state_tx, state_rx) = watch::channel(RTCPeerConnectionState::Disconnected);
        let sampler = spawn_rtt_sampler(peer, state_rx, Arc::new(AtomicU64::new(0)));
        tokio::task::yield_now().await;
        assert!(retained_peer.upgrade().is_some(), "disconnect can recover");
        assert!(!sampler.0.is_finished());

        state_tx.send(terminal).expect("sampler must observe state");
        tokio::time::timeout(Duration::from_secs(1), async {
            while retained_peer.upgrade().is_some() {
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
        })
        .await
        .expect("terminal state must release the sampler's peer before its next tick");
        drop(sampler);
    }
}

#[tokio::test]
async fn closed_state_source_releases_sampler_peer_while_guard_remains_alive() {
    let peer = real_peer().await;
    let retained_peer = Arc::downgrade(&peer);
    let (state_tx, state_rx) = watch::channel(RTCPeerConnectionState::Connected);
    let sampler = spawn_rtt_sampler(peer, state_rx, Arc::new(AtomicU64::new(0)));
    drop(state_tx);

    tokio::time::timeout(Duration::from_secs(1), async {
        while retained_peer.upgrade().is_some() {
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
    })
    .await
    .expect("a closed state source must release the sampler's peer");
    drop(sampler);
}

#[test]
fn client_uses_only_the_advertised_ice_servers() {
    use super::config::parse_ice_servers;
    for setting in [None, Some(""), Some("[]"), Some(r#"[{"urls":[]}]"#)] {
        assert!(parse_ice_servers(setting).is_empty());
    }
    let servers = parse_ice_servers(Some(r#"[{"urls":["stun:192.168.1.2:3478"]}]"#));
    assert_eq!(servers.len(), 1);
    assert_eq!(servers[0].urls, ["stun:192.168.1.2:3478"]);
}
