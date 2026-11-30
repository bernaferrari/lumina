use super::*;
use std::future::Future;
use std::pin::Pin;
use std::sync::atomic::AtomicUsize;

use crate::control_transport::QuicControl;
use lumina_core::companion::{
    COMPANION_LEASE_ACQUIRE_ACTION, COMPANION_LEASE_RELEASE_ACTION, COMPANION_LEASE_RENEW_ACTION,
    CompanionRequest, CompanionResponse, DesktopCompanionSnapshot,
};
use lumina_core::control::{
    MAX_CONTROL_PAYLOAD_BYTES, MSG_COMPANION_RESPONSE, MSG_REMOTE_CURSOR, MSG_SESSION_OPEN,
    MSG_SESSION_OPEN_ACK, SessionOpenAckPayload, SessionOpenPayload, StreamConfigPayload,
};
use lumina_core::error::LuminaError;
use lumina_crypto::{Decryptor, Encryptor, MIN_RECORD_LEN};
use lumina_transport::handshake::HandshakeIo;
use lumina_transport::quic::ControlStream;
use lumina_transport::{QuicConfig, QuicServer, tls};

static LIVE_TEST_LOCK: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

const CREDIT_BYTES: u32 = 32 * 1024;
const RESPONSIVENESS_BUDGET: Duration = Duration::from_millis(500);

/// The peer keeps its raw receive half so the test can observe exactly
/// four bytes of an actual encrypted record, retain that prefix and stop
/// releasing receive credit. Host send credit is independently constrained
/// so observing the prefix cannot be mistaken for a completed buffered write.
/// All messages still use the real protocol
/// codec, handshake driver and per-direction anti-replay cipher.
struct PeerControl {
    send: quinn::SendStream,
    recv: quinn::RecvStream,
    seal: Option<Encryptor>,
    open: Option<Decryptor>,
    pending_prefix: Option<[u8; 4]>,
}

impl PeerControl {
    async fn send_message(&mut self, message: &ControlMessage) -> Result<()> {
        let encoded = message.encode();
        let encoded = if let Some(seal) = self.seal.as_mut() {
            let ciphertext = seal.encrypt(&encoded)?;
            self.send
                .write_all(&(ciphertext.len() as u32).to_le_bytes())
                .await
                .map_err(|error| LuminaError::Transport(error.to_string()))?;
            ciphertext
        } else {
            encoded
        };
        self.send
            .write_all(&encoded)
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))
    }

    async fn recv_message(&mut self) -> Result<ControlMessage> {
        if let Some(open) = self.open.as_mut() {
            let mut prefix = self.pending_prefix.take().unwrap_or([0; 4]);
            if prefix == [0; 4] {
                self.recv
                    .read_exact(&mut prefix)
                    .await
                    .map_err(|error| LuminaError::Transport(error.to_string()))?;
            }
            let length = u32::from_le_bytes(prefix) as usize;
            assert!(length <= MAX_CONTROL_PAYLOAD_BYTES + MIN_RECORD_LEN);
            let mut ciphertext = vec![0; length];
            self.recv
                .read_exact(&mut ciphertext)
                .await
                .map_err(|error| LuminaError::Transport(error.to_string()))?;
            ControlMessage::decode(&open.decrypt_packet(&ciphertext)?)
        } else {
            let mut header = [0; 9];
            self.recv
                .read_exact(&mut header)
                .await
                .map_err(|error| LuminaError::Transport(error.to_string()))?;
            let length = u32::from_le_bytes(header[5..9].try_into().unwrap()) as usize;
            assert!(length <= MAX_CONTROL_PAYLOAD_BYTES);
            let mut encoded = vec![0; 9 + length];
            encoded[..9].copy_from_slice(&header);
            self.recv
                .read_exact(&mut encoded[9..])
                .await
                .map_err(|error| LuminaError::Transport(error.to_string()))?;
            ControlMessage::decode(&encoded)
        }
    }

    async fn observe_encrypted_prefix(&mut self) -> usize {
        assert!(self.open.is_some());
        assert!(self.pending_prefix.is_none());
        let mut prefix = [0; 4];
        time::timeout(Duration::from_secs(2), self.recv.read_exact(&mut prefix))
            .await
            .expect("completed catalog reply must reach the actual QUIC stream")
            .expect("encrypted record prefix");
        self.pending_prefix = Some(prefix);
        u32::from_le_bytes(prefix) as usize
    }
}

impl HandshakeIo for PeerControl {
    fn send_msg<'a>(
        &'a mut self,
        message: &'a ControlMessage,
    ) -> Pin<Box<dyn Future<Output = Result<()>> + Send + 'a>> {
        Box::pin(self.send_message(message))
    }

    fn recv_msg<'a>(
        &'a mut self,
    ) -> Pin<Box<dyn Future<Output = Result<ControlMessage>> + Send + 'a>> {
        Box::pin(self.recv_message())
    }

    fn enable_control_crypto(&mut self, send_key: &[u8; 32], recv_key: &[u8; 32]) -> Result<()> {
        self.seal = Some(Encryptor::new(send_key));
        self.open = Some(Decryptor::new(recv_key));
        Ok(())
    }
}

fn lease_request(action: &str, id: &str) -> ControlMessage {
    let request: CompanionRequest = serde_json::from_value(serde_json::json!({
        "request_id": id,
        "action": {"type": action, "target": "{\"ttl_millis\":30000}"},
    }))
    .unwrap();
    request.validate().unwrap();
    ControlMessage::companion_request(&request)
}

fn full_catalog_reply() -> CompanionResponse {
    let mut seed = 0x1234_5678u32;
    let menu: Vec<_> = (0..1024)
        .map(|index| {
            let label: String = (0..120)
                .map(|_| {
                    seed ^= seed << 13;
                    seed ^= seed >> 17;
                    seed ^= seed << 5;
                    char::from(b'a' + (seed % 26) as u8)
                })
                .collect();
            serde_json::json!({
                "id": format!("app-{index}"),
                "label": label,
                "description": label,
            })
        })
        .collect();
    let snapshot: DesktopCompanionSnapshot = serde_json::from_value(serde_json::json!({
        "schema": 1,
        "supported": true,
        "workspaces": [],
        "windows": [],
        "shortcuts": [],
        "menu": menu,
        "video_enabled": false,
    }))
    .unwrap();
    let response = CompanionResponse::with_snapshot("complete-catalog", snapshot, None);
    response.validate().unwrap();
    let bytes = serde_json::to_vec(&response).unwrap().len();
    assert!(bytes > 8 * CREDIT_BYTES as usize && bytes < MAX_CONTROL_PAYLOAD_BYTES);
    response
}

async fn connected_peer() -> (
    QuicServer,
    quinn::Endpoint,
    quinn::Connection,
    PeerControl,
    lumina_transport::quic::QuicConnection,
    ControlStream,
) {
    connected_peer_with_file_status(false).await
}

async fn connected_peer_with_file_status(
    file_status: bool,
) -> (
    QuicServer,
    quinn::Endpoint,
    quinn::Connection,
    PeerControl,
    lumina_transport::quic::QuicConnection,
    ControlStream,
) {
    let _ = rustls::crypto::ring::default_provider().install_default();
    let config = QuicConfig {
        bind_addr: "127.0.0.1:0".parse().unwrap(),
        ..QuicConfig::default()
    };
    let server = QuicServer::new(config).unwrap();
    let address = server.local_addr().unwrap();
    let mut transport = tls::transport_config(false, 30_000);
    Arc::get_mut(&mut transport)
        .unwrap()
        .stream_receive_window(CREDIT_BYTES.into())
        .receive_window(CREDIT_BYTES.into());
    let mut endpoint = quinn::Endpoint::client("127.0.0.1:0".parse().unwrap()).unwrap();
    endpoint.set_default_client_config(
        tls::client_config_from_cert_with_transport(&server.identity().cert(), transport).unwrap(),
    );
    let accepting = tokio::spawn(async move {
        let connection = server.accept().await.unwrap();
        connection.set_send_buffer_limit(u64::from(CREDIT_BYTES));
        let mut control = connection.accept_control_stream().await.unwrap();
        lumina_transport::server_handshake(&mut control, b"disposable-loop-fixture")
            .await
            .unwrap();
        assert!(control.crypto_enabled());
        assert!(
            !lumina_transport::session_intent::server(&mut control)
                .await
                .unwrap()
        );
        (server, connection, control)
    });
    let connection = endpoint
        .connect(address, "lumina.local")
        .unwrap()
        .await
        .unwrap();
    let (send, recv) = connection.open_bi().await.unwrap();
    let mut peer = PeerControl {
        send,
        recv,
        seal: None,
        open: None,
        pending_prefix: None,
    };
    lumina_transport::handshake::client_handshake_io(&mut peer, b"disposable-loop-fixture")
        .await
        .unwrap();
    let mut intent = SessionOpenPayload::versioned(false);
    if file_status {
        intent
            .features
            .push(lumina_core::control::SESSION_FEATURE_FILE_TRANSFER_STATUS.into());
    }
    peer.send_message(&ControlMessage {
        kind: MSG_SESSION_OPEN,
        // Current versioned control-only negotiation; compression is not
        // requested so record credit stays deterministic in this fixture.
        payload: serde_json::to_vec(&intent).unwrap(),
    })
    .await
    .unwrap();
    let intent_ack = peer.recv_message().await.unwrap();
    assert_eq!(intent_ack.kind, MSG_SESSION_OPEN_ACK);
    let ack: SessionOpenAckPayload = serde_json::from_slice(&intent_ack.payload).unwrap();
    assert!(ack.error.is_none());
    assert_eq!(ack.video, Some(false));
    if file_status {
        assert!(
            ack.features.iter().any(
                |feature| feature == lumina_core::control::SESSION_FEATURE_FILE_TRANSFER_STATUS
            ),
            "setup: authentic peer must negotiate typed file status"
        );
    }
    let (server, host_connection, host_control) = accepting.await.unwrap();
    (
        server,
        endpoint,
        connection,
        peer,
        host_connection,
        host_control,
    )
}

/// A session with no limits, power actions or VPN: the dispatcher defaults
/// these regressions exercise.
pub(super) fn test_session(
    session_id: &str,
    stream_config: Arc<StreamRuntimeConfig>,
    audio_rx: broadcast::Receiver<EncodedAudioFrame>,
    permissions: HostPermissions,
) -> ControlSession {
    ControlSession {
        display_index: Arc::new(crate::display_selection::DisplaySelection::new(0)),
        stream_config,
        on_disconnect: DisconnectPowerAction::None,
        session_id: session_id.into(),
        device: None,
        audio_rx,
        limits: SessionLimits::unlimited(),
        allow_power_actions: false,
        enable_vpn: false,
        permissions,
        host_policy: permissions,
        companion_media: None,
        desktop_idle_signal: Arc::new(AtomicU64::new(0)),
        cursor_rx: None,
    }
}

fn permissions() -> HostPermissions {
    let policy = HostPermissions {
        view: true,
        input: true,
        clipboard: false,
        files: false,
        app_launch: false,
        theme: false,
        system: false,
        admin: false,
    };
    effective_permissions(&policy, &["view".into(), "input".into()], &policy)
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn lease_release_is_processed_while_catalog_reply_is_backpressured() {
    let _serial = LIVE_TEST_LOCK.lock().await;
    let (_server, _endpoint, connection, mut peer, host_connection, host_control) =
        connected_peer().await;
    let permissions = permissions();
    let session_id = format!("blocked-reply-test-{}", std::process::id());
    let response = full_catalog_reply();
    let (ready, barrier) = tokio::sync::oneshot::channel();
    let replies =
        crate::companion_snapshots::SnapshotReplies::completed_for_test(response.clone(), barrier);
    let (_audio, audio_rx) = broadcast::channel(1);
    let settings = Arc::new(StreamRuntimeConfig::viewer(1920, 1080, 12000, 60));
    let (media, _media_rx) = tokio::sync::watch::channel(false);
    let (cursor, cursor_rx) = tokio::sync::watch::channel(None);
    let mut host = tokio::spawn(run_control_loop_with_replies(
        QuicControl::new(host_control, host_connection),
        ControlSession {
            companion_media: Some((media.clone(), true)),
            cursor_rx: Some(cursor_rx),
            ..test_session(&session_id, settings.clone(), audio_rx, permissions)
        },
        replies,
    ));
    assert_eq!(peer.recv_message().await.unwrap().kind, MSG_DISPLAY_LIST);
    peer.send_message(&lease_request(COMPANION_LEASE_ACQUIRE_ACTION, "acquire"))
        .await
        .unwrap();
    let acquired = peer
        .recv_message()
        .await
        .unwrap()
        .parse_companion_response()
        .unwrap();
    assert_eq!(acquired, CompanionResponse::applied("acquire"));
    let registry = companion_lease::global_registry();
    assert!(registry.can_mutate(&session_id, now_millis()));

    ready.send(()).unwrap();
    let record_length = peer.observe_encrypted_prefix().await;
    assert!(record_length > 8 * CREDIT_BYTES as usize);
    assert!(!host.is_finished());
    media.send_replace(true);
    // More than the ordinary queue capacity. The production cursor tick must
    // keep receiving complete latest state while the encrypted catalog holds
    // credit, rather than await a cursor write or queue stale positions.
    for index in 0..70 {
        cursor.send_replace(Some(cursor_update(index as f32 / 100.0)));
        time::sleep(Duration::from_millis(17)).await;
    }
    peer.send_message(&lease_request(COMPANION_LEASE_RELEASE_ACTION, "release"))
        .await
        .unwrap();
    let released_while_blocked = time::timeout(RESPONSIVENESS_BUDGET, async {
        while registry.can_mutate(&session_id, now_millis()) {
            time::sleep(Duration::from_millis(1)).await;
        }
    })
    .await
    .is_ok();
    peer.send_message(&ControlMessage::stream_config(&StreamConfigPayload {
        max_width: 1280,
        max_height: 720,
        bitrate_kbps: 6000,
        max_fps: 30,
        color_space: "SRGB".into(),
    }))
    .await
    .unwrap();
    let configured_while_blocked = time::timeout(RESPONSIVENESS_BUDGET, async {
        while settings.snapshot().0 != 1280 {
            time::sleep(Duration::from_millis(1)).await;
        }
    })
    .await
    .is_ok();
    let host_survived_block = !host.is_finished();

    // Resume the exact partial encrypted record. Its successful decode,
    // followed by the real lease acknowledgement, proves the command and
    // its permissions are valid; the failing case is dispatch starvation.
    let catalog = time::timeout(Duration::from_secs(2), peer.recv_message())
        .await
        .expect("catalog resumes before the production writer deadline")
        .unwrap();
    assert_eq!(catalog.kind, MSG_COMPANION_RESPONSE);
    assert_eq!(catalog.parse_companion_response().unwrap(), response);
    let mut released = false;
    let mut latest_cursor = false;
    for _ in 0..2 {
        let message = time::timeout(Duration::from_secs(1), peer.recv_message())
            .await
            .unwrap()
            .unwrap();
        match message.kind {
            MSG_COMPANION_RESPONSE => {
                assert_eq!(
                    message.parse_companion_response().unwrap(),
                    CompanionResponse::applied("release")
                );
                released = true;
            }
            MSG_REMOTE_CURSOR => {
                let update =
                    lumina_core::remote_cursor::RemoteCursorUpdate::parse(&message).unwrap();
                assert_eq!(update, cursor_update(0.69));
                latest_cursor = true;
            }
            kind => panic!("unexpected queued reply kind {kind}"),
        }
    }
    assert!(released && latest_cursor);
    assert!(!registry.can_mutate(&session_id, now_millis()));
    connection.close(0u32.into(), b"test complete");
    if time::timeout(Duration::from_secs(1), &mut host)
        .await
        .is_err()
    {
        host.abort();
        let _ = host.await;
    }
    assert!(!registry.can_mutate(&session_id, now_millis()));
    assert!(
        host_survived_block,
        "host must not end or release its lease to satisfy the bound"
    );
    assert!(
        configured_while_blocked,
        "a second authenticated command must apply while both catalog and release ACK remain blocked"
    );
    assert!(
        released_while_blocked,
        "authenticated control lease release was not dispatched within 500 ms while the completed catalog reply held QUIC receive credit"
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn priority_control_preempts_waiting_bulk_catalog_reply() {
    let _serial = LIVE_TEST_LOCK.lock().await;
    let (_server, _endpoint, connection, mut peer, _host_connection, mut host_control) =
        connected_peer().await;
    let outbound = companion_outbound::CompanionOutbound::new(
        host_control.split_sender(),
        None,
        Arc::new(AtomicU64::new(0)),
    );
    let active = full_catalog_reply();
    outbound.enqueue(active.clone()).unwrap();
    assert!(peer.observe_encrypted_prefix().await > 8 * CREDIT_BYTES as usize);

    let mut waiting = full_catalog_reply();
    waiting.request_id = "waiting-catalog".into();
    outbound.enqueue(waiting.clone()).unwrap();
    let priority = ControlMessage::chat("priority lease acknowledgement", true);
    outbound.enqueue_message(priority.clone()).unwrap();

    assert_eq!(
        peer.recv_message()
            .await
            .unwrap()
            .parse_companion_response()
            .unwrap(),
        active
    );
    assert_eq!(peer.recv_message().await.unwrap(), priority);
    assert_eq!(
        peer.recv_message()
            .await
            .unwrap()
            .parse_companion_response()
            .unwrap(),
        waiting
    );
    drop(outbound);
    connection.close(0u32.into(), b"priority lane fixture complete");
}

fn cursor_update(x: f32) -> lumina_core::remote_cursor::RemoteCursorUpdate {
    lumina_core::remote_cursor::RemoteCursorUpdate {
        display_index: 0,
        visible: true,
        x,
        y: 0.4,
        shape: Some(lumina_core::remote_cursor::CursorShape {
            width: 1,
            height: 1,
            hotspot_x: 0,
            hotspot_y: 0,
            rgba: vec![12, 34, 56, 255],
        }),
        reset: false,
    }
}

fn spawn_control(
    connection: lumina_transport::quic::QuicConnection,
    control: ControlStream,
    session_id: &str,
    replies: crate::companion_snapshots::SnapshotReplies,
) -> (
    Arc<StreamRuntimeConfig>,
    tokio::task::JoinHandle<Result<()>>,
) {
    let (_audio, audio_rx) = broadcast::channel(1);
    let settings = Arc::new(StreamRuntimeConfig::viewer(1920, 1080, 12000, 60));
    let host = tokio::spawn(run_control_loop_with_replies(
        QuicControl::new(control, connection),
        test_session(session_id, settings.clone(), audio_rx, permissions()),
        replies,
    ));
    (settings, host)
}

async fn acquire_control(peer: &mut PeerControl, session_id: &str) {
    assert_eq!(peer.recv_message().await.unwrap().kind, MSG_DISPLAY_LIST);
    peer.send_message(&lease_request(COMPANION_LEASE_ACQUIRE_ACTION, "acquire"))
        .await
        .unwrap();
    assert_eq!(
        peer.recv_message()
            .await
            .unwrap()
            .parse_companion_response()
            .unwrap(),
        CompanionResponse::applied("acquire")
    );
    assert!(companion_lease::global_registry().can_mutate(session_id, now_millis()));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn blocked_reply_overflow_fails_session_and_releases_its_control_lease() {
    let _serial = LIVE_TEST_LOCK.lock().await;
    let (_server, _endpoint, connection, mut peer, host_connection, host_control) =
        connected_peer().await;
    let session_id = "blocked-overflow-fixture";
    let (ready, barrier) = tokio::sync::oneshot::channel();
    let replies = crate::companion_snapshots::SnapshotReplies::completed_for_test(
        full_catalog_reply(),
        barrier,
    );
    let (_settings, host) = spawn_control(host_connection, host_control, session_id, replies);
    acquire_control(&mut peer, session_id).await;
    ready.send(()).unwrap();
    assert!(peer.observe_encrypted_prefix().await > 8 * CREDIT_BYTES as usize);
    // One active catalog plus four guaranteed acknowledgement slots. The
    // fifth authenticated renewal must fail rather than await or drop its ACK.
    for index in 0..companion_outbound::MAX_RETAINED_COMPANION_REPLIES {
        peer.send_message(&lease_request(
            COMPANION_LEASE_RENEW_ACTION,
            &format!("renew-{index}"),
        ))
        .await
        .unwrap();
    }
    let error = time::timeout(Duration::from_secs(1), host)
        .await
        .unwrap()
        .unwrap()
        .unwrap_err();
    assert!(error.to_string().contains("companion reply queue is full"));
    assert!(!companion_lease::global_registry().can_mutate(session_id, now_millis()));
    connection.close(0u32.into(), b"overflow fixture complete");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn actual_reply_write_failure_is_returned_and_releases_control_lease() {
    let _serial = LIVE_TEST_LOCK.lock().await;
    let (_server, _endpoint, connection, mut peer, host_connection, host_control) =
        connected_peer().await;
    let session_id = "blocked-write-failure-fixture";
    let (ready, barrier) = tokio::sync::oneshot::channel();
    let replies = crate::companion_snapshots::SnapshotReplies::completed_for_test(
        full_catalog_reply(),
        barrier,
    );
    let (_settings, host) = spawn_control(host_connection, host_control, session_id, replies);
    acquire_control(&mut peer, session_id).await;
    ready.send(()).unwrap();
    assert!(peer.observe_encrypted_prefix().await > 8 * CREDIT_BYTES as usize);
    // STOP_SENDING rejects only the host's send half. The peer's authenticated
    // inbound half stays open, so a receive-close cannot satisfy this test.
    peer.recv.stop(0u32.into()).unwrap();
    let error = time::timeout(Duration::from_secs(1), host)
        .await
        .unwrap()
        .unwrap()
        .unwrap_err();
    assert!(
        error.to_string().contains("stopped"),
        "actual writer error: {error}"
    );
    assert!(!companion_lease::global_registry().can_mutate(session_id, now_millis()));
    connection.close(0u32.into(), b"write failure fixture complete");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn queued_private_content_is_stripped_after_authenticated_consent_revocation() {
    let _serial = LIVE_TEST_LOCK.lock().await;
    let (_server, _endpoint, connection, mut peer, _host_connection, mut host_control) =
        connected_peer().await;
    let session_id = "queued-content-fixture";
    let _lease = companion_lease::SessionLeaseGuard::new(session_id, None);
    let registry = companion_lease::global_registry();
    let (media, _media_rx) = tokio::sync::watch::channel(false);
    let mut replay = crate::companion_replay::CompanionReplayCache::new(session_id);
    let mut input = input_injection::InputInjector::new();
    let mut consent = false;
    let outbound = companion_outbound::CompanionOutbound::new(
        host_control.split_sender(),
        None,
        Arc::new(AtomicU64::new(0)),
    );
    let mut request: CompanionRequest =
        serde_json::from_slice(&lease_request(COMPANION_LEASE_ACQUIRE_ACTION, "subscribe").payload)
            .unwrap();
    request.action.notification_content = Some(true);
    peer.send_message(&ControlMessage::companion_request(&request))
        .await
        .unwrap();
    let message = host_control.recv_message().await.unwrap();
    let response = crate::session_media::handle_companion(
        &message,
        &media,
        permissions(),
        permissions(),
        false,
        session_id,
        registry,
        &mut replay,
        &mut input,
        &mut consent,
    )
    .await
    .unwrap();
    assert!(consent && registry.can_mutate(session_id, now_millis()));
    outbound.set_notification_content(consent);
    outbound.enqueue(response).unwrap();
    assert_eq!(
        peer.recv_message()
            .await
            .unwrap()
            .parse_companion_response()
            .unwrap(),
        CompanionResponse::applied("subscribe")
    );

    let catalog = full_catalog_reply();
    outbound.enqueue(catalog.clone()).unwrap();
    assert!(peer.observe_encrypted_prefix().await > 8 * CREDIT_BYTES as usize);
    let mut private = catalog.clone();
    private.request_id = "private-read".into();
    let snapshot = private.snapshot.as_mut().unwrap();
    snapshot.menu.clear();
    snapshot.notifications_available = true;
    snapshot.notifications = vec![lumina_core::companion::CompanionNotification {
        id: 7,
        app: "mail".into(),
        summary: "private title".into(),
        body: "private body".into(),
    }];
    private.validate().unwrap();
    outbound.enqueue(private.clone()).unwrap();

    let mut request: CompanionRequest = serde_json::from_slice(
        &lease_request(COMPANION_LEASE_RELEASE_ACTION, "unsubscribe").payload,
    )
    .unwrap();
    request.action.notification_content = Some(false);
    peer.send_message(&ControlMessage::companion_request(&request))
        .await
        .unwrap();
    let message = host_control.recv_message().await.unwrap();
    let response = crate::session_media::handle_companion(
        &message,
        &media,
        permissions(),
        permissions(),
        false,
        session_id,
        registry,
        &mut replay,
        &mut input,
        &mut consent,
    )
    .await
    .unwrap();
    assert!(!consent && !registry.can_mutate(session_id, now_millis()));
    outbound.set_notification_content(consent);
    outbound.enqueue(response).unwrap();

    assert_eq!(
        peer.recv_message()
            .await
            .unwrap()
            .parse_companion_response()
            .unwrap(),
        catalog
    );
    assert_eq!(
        peer.recv_message()
            .await
            .unwrap()
            .parse_companion_response()
            .unwrap(),
        CompanionResponse::applied("unsubscribe")
    );
    let message = peer.recv_message().await.unwrap();
    assert!(!String::from_utf8_lossy(&message.payload).contains("private title"));
    assert!(!String::from_utf8_lossy(&message.payload).contains("private body"));
    crate::companion::strip_notification_content(private.snapshot.as_mut().unwrap());
    assert_eq!(message.parse_companion_response().unwrap(), private);
    // Session-owned cancellation destroys the worker and queued sender handles.
    drop(outbound);
    connection.close(0u32.into(), b"consent fixture complete");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn aborting_session_drops_queued_replies_and_does_not_retain_lease() {
    let _serial = LIVE_TEST_LOCK.lock().await;
    let (_server, _endpoint, connection, mut peer, host_connection, host_control) =
        connected_peer().await;
    let session_id = "blocked-cancel-fixture";
    let (ready, barrier) = tokio::sync::oneshot::channel();
    let replies = crate::companion_snapshots::SnapshotReplies::completed_for_test(
        full_catalog_reply(),
        barrier,
    );
    // Production video can retain the connection after control retirement.
    // Closing the last connection handle must not mask a detached writer.
    let _video_connection = host_connection.clone();
    let (settings, host) = spawn_control(host_connection, host_control, session_id, replies);
    acquire_control(&mut peer, session_id).await;
    ready.send(()).unwrap();
    assert!(peer.observe_encrypted_prefix().await > 8 * CREDIT_BYTES as usize);
    peer.send_message(&lease_request(COMPANION_LEASE_RENEW_ACTION, "queued-renew"))
        .await
        .unwrap();
    peer.send_message(&ControlMessage::stream_config(&StreamConfigPayload {
        max_width: 1280,
        max_height: 720,
        bitrate_kbps: 6000,
        max_fps: 30,
        color_space: "SRGB".into(),
    }))
    .await
    .unwrap();
    time::timeout(RESPONSIVENESS_BUDGET, async {
        while settings.snapshot().0 != 1280 {
            time::sleep(Duration::from_millis(1)).await;
        }
    })
    .await
    .expect("renew ACK was admitted before the following config was applied");
    host.abort();
    assert!(host.await.unwrap_err().is_cancelled());
    assert!(!companion_lease::global_registry().can_mutate(session_id, now_millis()));
    // Ending the session rejects the original partial record rather than
    // sending the queued renewal acknowledgement after its owner is gone.
    if let Ok(message) = time::timeout(Duration::from_secs(1), peer.recv_message())
        .await
        .expect("retiring the control owner must cancel its active writer")
    {
        let response = message.parse_companion_response().ok();
        panic!(
            "retired writer delivered kind {} with request id {:?}",
            message.kind,
            response.as_ref().map(|response| &response.request_id),
        );
    }
    assert!(
        time::timeout(Duration::from_secs(1), peer.recv_message())
            .await
            .expect("retired writer must not leave a queued acknowledgement")
            .is_err(),
        "renewal acknowledgement survived its control owner",
    );
    connection.close(0u32.into(), b"cancel fixture complete");

    // A replacement session has a new authenticated record sequence and no
    // queued reply from the old worker. It can acquire control normally.
    let (
        _new_server,
        _new_endpoint,
        new_connection,
        mut new_peer,
        new_host_connection,
        new_host_control,
    ) = connected_peer().await;
    let (_, mut new_host) = spawn_control(
        new_host_connection,
        new_host_control,
        "replacement-control-fixture",
        crate::companion_snapshots::SnapshotReplies::default(),
    );
    acquire_control(&mut new_peer, "replacement-control-fixture").await;
    new_connection.close(0u32.into(), b"replacement fixture complete");
    if time::timeout(Duration::from_secs(1), &mut new_host)
        .await
        .is_err()
    {
        new_host.abort();
        let _ = new_host.await;
    }
    assert!(
        !companion_lease::global_registry().can_mutate("replacement-control-fixture", now_millis())
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn retained_response_and_total_message_limits_hold_behind_non_companion_record() {
    let _serial = LIVE_TEST_LOCK.lock().await;
    let (_server, _endpoint, connection, mut peer, _host_connection, mut host_control) =
        connected_peer().await;
    let outbound = companion_outbound::CompanionOutbound::new(
        host_control.split_sender(),
        None,
        Arc::new(AtomicU64::new(0)),
    );
    let blocker = ControlMessage::chat("x".repeat(300_000), true);
    outbound.enqueue_message(blocker.clone()).unwrap();
    assert!(peer.observe_encrypted_prefix().await > 8 * CREDIT_BYTES as usize);
    // With an ordinary control record active, all five retained companions
    // can be waiting. This is a total retained bound, not four waiting slots.
    for index in 0..companion_outbound::MAX_RETAINED_COMPANION_REPLIES {
        outbound
            .enqueue(CompanionResponse::applied(format!("reply-{index}")))
            .unwrap();
    }
    assert!(
        outbound
            .enqueue(CompanionResponse::applied("overflow"))
            .is_err()
    );
    let mut controls = Vec::new();
    loop {
        let message = ControlMessage::chat(format!("control-{}", controls.len()), true);
        if outbound.enqueue_message(message.clone()).is_err() {
            break;
        }
        controls.push(message);
        assert!(
            controls.len() <= 64,
            "control admission must remain bounded"
        );
    }
    assert_eq!(
        controls.len() + companion_outbound::MAX_RETAINED_COMPANION_REPLIES,
        64
    );
    assert_eq!(peer.recv_message().await.unwrap(), blocker);
    for index in 0..companion_outbound::MAX_RETAINED_COMPANION_REPLIES {
        assert_eq!(
            peer.recv_message()
                .await
                .unwrap()
                .parse_companion_response()
                .unwrap(),
            CompanionResponse::applied(format!("reply-{index}"))
        );
    }
    for message in controls {
        assert_eq!(peer.recv_message().await.unwrap(), message);
    }
    drop(outbound);
    connection.close(0u32.into(), b"retained bounds fixture complete");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn pending_idle_health_rechecks_live_subscription_and_capture_freshness() {
    let _serial = LIVE_TEST_LOCK.lock().await;
    for invalidity in ["unsubscribed", "expired", "valid"] {
        let (_server, _endpoint, connection, mut peer, _host_connection, mut host_control) =
            connected_peer().await;
        let (video, video_rx) = tokio::sync::watch::channel(true);
        let idle = Arc::new(AtomicU64::new(now_millis()));
        let outbound = companion_outbound::CompanionOutbound::new(
            host_control.split_sender(),
            Some(video_rx),
            idle.clone(),
        );
        let catalog = full_catalog_reply();
        outbound.enqueue(catalog.clone()).unwrap();
        assert!(peer.observe_encrypted_prefix().await > 8 * CREDIT_BYTES as usize);
        outbound.update_idle_health();
        match invalidity {
            "unsubscribed" => {
                video.send_replace(false);
            }
            "expired" => idle.store(
                now_millis().saturating_sub(DESKTOP_IDLE_SIGNAL_FRESHNESS_MS + 1),
                Ordering::Relaxed,
            ),
            _ => {}
        }
        assert_eq!(
            peer.recv_message()
                .await
                .unwrap()
                .parse_companion_response()
                .unwrap(),
            catalog
        );
        if invalidity == "valid" {
            assert_eq!(
                peer.recv_message().await.unwrap(),
                ControlMessage::desktop_idle_healthy()
            );
        } else {
            let marker = ControlMessage::chat("health drain marker", true);
            outbound.enqueue_message(marker.clone()).unwrap();
            assert_eq!(
                peer.recv_message().await.unwrap(),
                marker,
                "{invalidity} idle statement must not be emitted"
            );
            assert!(
                time::timeout(Duration::from_millis(100), peer.recv_message())
                    .await
                    .is_err(),
                "{invalidity} idle statement must not follow the marker either"
            );
        }
        drop(outbound);
        connection.close(0u32.into(), b"health fixture complete");
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn power_executor_runs_only_after_successful_actual_confirmation_write() {
    let _serial = LIVE_TEST_LOCK.lock().await;
    let (_server, _endpoint, connection, mut peer, _host_connection, mut host_control) =
        connected_peer().await;
    let calls = Arc::new(AtomicUsize::new(0));
    let counted = calls.clone();
    let (result, message) = tokio::join!(
        execute_confirmed_power_action(&mut host_control, RemotePowerAction::Shutdown, move |_| {
            counted.fetch_add(1, Ordering::Relaxed);
            Ok(())
        }),
        peer.recv_message(),
    );
    assert_eq!(result.unwrap(), Ok(()));
    assert_eq!(calls.load(Ordering::Relaxed), 1);
    let confirmation = message.unwrap().parse_chat().unwrap();
    assert_eq!(confirmation.text, "Executing remote shutdown…");
    assert!(confirmation.from_host && confirmation.timestamp_us > 0);
    connection.close(0u32.into(), b"successful confirmation fixture complete");

    let (
        _failed_server,
        _failed_endpoint,
        failed_connection,
        mut failed_peer,
        _failed_host_connection,
        mut failed_control,
    ) = connected_peer().await;
    let mut outbound = companion_outbound::CompanionOutbound::new(
        failed_control.split_sender(),
        None,
        Arc::new(AtomicU64::new(0)),
    );
    outbound.enqueue(full_catalog_reply()).unwrap();
    assert!(failed_peer.observe_encrypted_prefix().await > 8 * CREDIT_BYTES as usize);
    failed_peer.recv.stop(0u32.into()).unwrap();
    assert!(
        time::timeout(Duration::from_secs(1), outbound.failed())
            .await
            .unwrap()
            .is_err()
    );
    let failed_calls = Arc::new(AtomicUsize::new(0));
    let counted = failed_calls.clone();
    let result = execute_confirmed_power_action(
        &mut failed_control,
        RemotePowerAction::Shutdown,
        move |_| {
            counted.fetch_add(1, Ordering::Relaxed);
            Ok(())
        },
    )
    .await;
    assert!(result.is_err());
    assert_eq!(
        failed_calls.load(Ordering::Relaxed),
        0,
        "failed confirmation must never execute an OS action"
    );
    drop(outbound);
    failed_connection.close(0u32.into(), b"failed confirmation fixture complete");
}

/// Parks the real prepare admission after its authenticated source root is open.
/// Missing entry is setup failure, and every path releases/joins before assertions.
#[cfg(unix)]
struct HeldFolderPrepare {
    calls: AtomicUsize,
    entered: AtomicBool,
    resumed: std::sync::Mutex<bool>,
    resume: std::sync::Condvar,
}
#[cfg(unix)]
impl HeldFolderPrepare {
    fn new() -> Self {
        Self {
            calls: AtomicUsize::new(0),
            entered: AtomicBool::new(false),
            resumed: std::sync::Mutex::new(false),
            resume: std::sync::Condvar::new(),
        }
    }
    fn admitted(&self) -> bool {
        // FileTransferSession.handle check, FolderDownloadPlan::prepare check,
        // then enumerate check with actual held source root + its cloned FD.
        if self.calls.fetch_add(1, Ordering::AcqRel) == 2 {
            self.entered.store(true, Ordering::Release);
            let mut resumed = self.resumed.lock().unwrap();
            while !*resumed {
                resumed = self.resume.wait(resumed).unwrap();
            }
        }
        true
    }
    fn release(&self) {
        *self.resumed.lock().unwrap() = true;
        self.resume.notify_all();
    }
}
#[cfg(unix)]
struct ReleasePrepare(Arc<HeldFolderPrepare>);
#[cfg(unix)]
impl Drop for ReleasePrepare {
    fn drop(&mut self) {
        self.0.release();
    }
}

#[cfg(unix)]
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn authenticated_control_release_is_processed_while_real_folder_prepare_is_held() {
    use lumina_core::control::{FolderOperation, FolderRequest};
    use lumina_transport::file_transfers::{FileTransferSender, FileTransferSession};
    use std::os::unix::fs::PermissionsExt;
    let _serial = LIVE_TEST_LOCK.lock().await;
    let (_server, _endpoint, connection, mut peer, host_connection, mut host_control) =
        connected_peer_with_file_status(true).await;
    assert!(
        host_control.file_transfer_status_enabled(),
        "fixture requires genuine negotiated file status"
    );
    let home = dirs::home_dir().expect("actual HOME source authority");
    let name = lumina_core::folder_transfer::new_folder_id().unwrap();
    let source = home.join(format!("Lumina-folder-actor-test-{name}"));
    std::fs::create_dir(&source).unwrap();
    std::fs::set_permissions(&source, std::fs::Permissions::from_mode(0o700)).unwrap();
    std::fs::write(source.join("owned.txt"), b"actual source").unwrap();
    let gate = Arc::new(HeldFolderPrepare::new());
    let release = ReleasePrepare(gate.clone());
    let check = gate.clone();
    let files =
        FileTransferSession::new(FileTransferSender::Quic(host_control.split_sender()), true)
            .with_admission_guard(Arc::new(move || check.admitted()));
    let mut permissions = permissions();
    permissions.files = true;
    let session_id = format!("held-folder-control-{name}");
    let (_audio, audio_rx) = broadcast::channel(1);
    let mut host = tokio::spawn(run_control_loop_with_file_session(
        QuicControl::new(host_control, host_connection),
        test_session(
            &session_id,
            Arc::new(StreamRuntimeConfig::viewer(1920, 1080, 12000, 60)),
            audio_rx,
            permissions,
        ),
        crate::companion_snapshots::SnapshotReplies::default(),
        Some(files),
    ));
    let observed = async {
        let display = peer
            .recv_message()
            .await
            .map_err(|_| "fixture display read")?;
        if display.kind != MSG_DISPLAY_LIST {
            return Err("fixture display kind");
        }
        peer.send_message(&lease_request(
            COMPANION_LEASE_ACQUIRE_ACTION,
            "folder-acquire",
        ))
        .await
        .map_err(|_| "fixture lease write")?;
        let acquired = peer
            .recv_message()
            .await
            .map_err(|_| "fixture lease read")?
            .parse_companion_response()
            .map_err(|_| "fixture lease decode")?;
        if acquired != CompanionResponse::applied("folder-acquire") {
            return Err("fixture lease result");
        }
        let prepare = ControlMessage::folder_request(&FolderRequest {
            version: 1,
            request_id: "held-prepare".into(),
            operation: FolderOperation::PrepareDownload {
                path: source.to_str().ok_or("fixture source encoding")?.into(),
            },
        })
        .map_err(|_| "fixture prepare encode")?;
        peer.send_message(&prepare)
            .await
            .map_err(|_| "fixture prepare write")?;
        time::timeout(Duration::from_secs(2), async {
            while !gate.entered.load(Ordering::Acquire) {
                time::sleep(Duration::from_millis(1)).await;
            }
        })
        .await
        .map_err(|_| "fixture actual held-root preparation gate not entered")?;
        peer.send_message(&lease_request(
            COMPANION_LEASE_RELEASE_ACTION,
            "folder-release",
        ))
        .await
        .map_err(|_| "fixture release write")?;
        match time::timeout(RESPONSIVENESS_BUDGET, async {
            let released = peer
                .recv_message()
                .await
                .map_err(|_| "fixture release ACK read")?
                .parse_companion_response()
                .map_err(|_| "fixture release ACK decode")?;
            if released != CompanionResponse::applied("folder-release") {
                return Err("fixture correlated release ACK result");
            }
            if companion_lease::global_registry().can_mutate(&session_id, now_millis()) {
                return Err("fixture ACK did not release actual lease");
            }
            Ok::<_, &'static str>(())
        })
        .await
        {
            Ok(result) => result.map(|()| true),
            Err(_) => Ok(false),
        }
    };
    // Keep fixture failures separate and release actual blocking work before propagating.
    let outcome = time::timeout(Duration::from_secs(5), observed).await;
    drop(release);
    connection.close(0u32.into(), b"owned folder fixture finished");
    let joined = time::timeout(Duration::from_secs(10), &mut host).await;
    if joined.is_err() {
        let _ = host.await;
    }
    std::fs::remove_file(source.join("owned.txt")).unwrap();
    std::fs::remove_dir(&source).unwrap();
    let responsive = outcome
        .expect("actual fixture setup must complete within its own bound")
        .expect("actual authenticated fixture setup must succeed");
    assert!(
        matches!(joined, Ok(Ok(_))),
        "actual owned host must settle without a task panic after preparation resumes"
    );
    println!(
        "folder_prepare held_root_entered={} actual_release_ack_within_budget={responsive}",
        gate.entered.load(Ordering::Acquire)
    );
    assert!(
        responsive,
        "authenticated control dispatch must continue while real folder prepare is held"
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn encrypted_controls_stay_responsive_while_clipboard_backend_io_is_held_and_retire_cleanly()
{
    struct HeldClipboardGate {
        entered: AtomicBool,
        resumed: std::sync::Mutex<bool>,
        resume: std::sync::Condvar,
        image_writes: AtomicUsize,
        text_writes: std::sync::Mutex<Vec<String>>,
        dropped: AtomicBool,
    }
    impl HeldClipboardGate {
        fn new() -> Self {
            Self {
                entered: AtomicBool::new(false),
                resumed: std::sync::Mutex::new(false),
                resume: std::sync::Condvar::new(),
                image_writes: AtomicUsize::new(0),
                text_writes: std::sync::Mutex::new(Vec::new()),
                dropped: AtomicBool::new(false),
            }
        }
        fn release(&self) {
            *self.resumed.lock().unwrap() = true;
            self.resume.notify_all();
        }
    }
    struct ReleaseClipboard(Arc<HeldClipboardGate>);
    impl Drop for ReleaseClipboard {
        fn drop(&mut self) {
            self.0.release();
        }
    }
    struct HeldClipboardBackend {
        gate: Arc<HeldClipboardGate>,
    }
    impl crate::clipboard_sync::ClipboardBackend for HeldClipboardBackend {
        fn text(&mut self) -> Option<String> {
            None
        }
        fn image(&mut self) -> Option<arboard::ImageData<'static>> {
            None
        }
        fn set_text(&mut self, text: &str) {
            self.gate.text_writes.lock().unwrap().push(text.to_owned());
        }
        fn set_image(&mut self, _image: arboard::ImageData<'static>) {
            self.gate.image_writes.fetch_add(1, Ordering::AcqRel);
            self.gate.entered.store(true, Ordering::Release);
            let mut resumed = self.gate.resumed.lock().unwrap();
            while !*resumed {
                resumed = self.gate.resume.wait(resumed).unwrap();
            }
        }
    }
    impl Drop for HeldClipboardBackend {
        fn drop(&mut self) {
            self.gate.dropped.store(true, Ordering::Release);
        }
    }

    let _serial = LIVE_TEST_LOCK.lock().await;
    let (_server, _endpoint, connection, mut peer, host_connection, host_control) =
        connected_peer().await;
    let gate = Arc::new(HeldClipboardGate::new());
    let release = ReleaseClipboard(gate.clone());
    let worker = ClipboardWorker::spawn_with(
        HeldClipboardBackend { gate: gate.clone() },
        Duration::from_secs(30),
    );
    let mut clipboard_permissions = permissions();
    clipboard_permissions.clipboard = true;
    let session_id = format!("held-clipboard-control-{}", std::process::id());
    let limits = SessionLimits::unlimited();
    let (_audio, audio_rx) = broadcast::channel(1);
    let mut host = tokio::spawn(run_control_loop_with_workers(
        QuicControl::new(host_control, host_connection),
        ControlSession {
            display_index: unavailable_display(),
            limits: limits.clone(),
            ..test_session(
                &session_id,
                Arc::new(StreamRuntimeConfig::viewer(1920, 1080, 12000, 60)),
                audio_rx,
                clipboard_permissions,
            )
        },
        crate::companion_snapshots::SnapshotReplies::default(),
        None,
        Some(worker),
    ));

    let mut png = Vec::new();
    image::DynamicImage::ImageRgba8(image::RgbaImage::from_pixel(
        8,
        8,
        image::Rgba([12, 34, 56, 255]),
    ))
    .write_to(&mut std::io::Cursor::new(&mut png), image::ImageFormat::Png)
    .unwrap();
    let image_clipboard = ControlMessage::clipboard_payload(
        &lumina_core::control::ClipboardPayload::image("image/png", &png).unwrap(),
    );

    let observed = async {
        let display = peer
            .recv_message()
            .await
            .map_err(|_| "fixture display read")?;
        if display.kind != MSG_DISPLAY_LIST {
            return Err("fixture display kind");
        }
        // Trigger image base64/PNG preparation + native backend write on the worker.
        peer.send_message(&image_clipboard)
            .await
            .map_err(|_| "fixture clipboard image write")?;
        time::timeout(Duration::from_secs(2), async {
            while !gate.entered.load(Ordering::Acquire) {
                time::sleep(Duration::from_millis(1)).await;
            }
        })
        .await
        .map_err(|_| "fixture held clipboard backend was not entered")?;

        // Queue a subsequent text clipboard update while backend IO is held;
        // it must not stall the dispatcher and must be dropped on retirement.
        peer.send_message(&ControlMessage::clipboard("stale-after-retire"))
            .await
            .map_err(|_| "fixture queued clipboard text write")?;

        // Genuine encrypted acquire, renew, input, and release must all
        // complete well inside the 500 ms bound while native clipboard IO is held.
        peer.send_message(&lease_request(
            COMPANION_LEASE_ACQUIRE_ACTION,
            "clip-acquire",
        ))
        .await
        .map_err(|_| "fixture acquire write")?;
        let acquired = time::timeout(RESPONSIVENESS_BUDGET, peer.recv_message())
            .await
            .map_err(|_| "acquire exceeded 500 ms responsiveness budget while clipboard IO held")?
            .map_err(|_| "fixture acquire read")?
            .parse_companion_response()
            .map_err(|_| "fixture acquire decode")?;
        if acquired != CompanionResponse::applied("clip-acquire") {
            return Err("fixture acquire response mismatch");
        }
        if !companion_lease::global_registry().can_mutate(&session_id, now_millis()) {
            return Err("fixture acquire did not grant lease");
        }

        peer.send_message(&lease_request(COMPANION_LEASE_RENEW_ACTION, "clip-renew"))
            .await
            .map_err(|_| "fixture renew write")?;
        let renewed = time::timeout(RESPONSIVENESS_BUDGET, peer.recv_message())
            .await
            .map_err(|_| "renew exceeded 500 ms responsiveness budget while clipboard IO held")?
            .map_err(|_| "fixture renew read")?
            .parse_companion_response()
            .map_err(|_| "fixture renew decode")?;
        if renewed != CompanionResponse::applied("clip-renew") {
            return Err("fixture renew response mismatch");
        }

        let before_input = limits.last_input_millis();
        time::sleep(Duration::from_millis(5)).await;
        peer.send_message(&ControlMessage::input(
            r#"{"type":"mouse_move","x":0.5,"y":0.5}"#,
        ))
        .await
        .map_err(|_| "fixture input write")?;
        time::timeout(RESPONSIVENESS_BUDGET, async {
            while limits.last_input_millis() <= before_input {
                time::sleep(Duration::from_millis(1)).await;
            }
        })
        .await
        .map_err(|_| "input exceeded 500 ms responsiveness budget while clipboard IO held")?;

        peer.send_message(&lease_request(
            COMPANION_LEASE_RELEASE_ACTION,
            "clip-release",
        ))
        .await
        .map_err(|_| "fixture release write")?;
        let released = time::timeout(RESPONSIVENESS_BUDGET, peer.recv_message())
            .await
            .map_err(|_| "release exceeded 500 ms responsiveness budget while clipboard IO held")?
            .map_err(|_| "fixture release read")?
            .parse_companion_response()
            .map_err(|_| "fixture release decode")?;
        if released != CompanionResponse::applied("clip-release") {
            return Err("fixture release response mismatch");
        }
        Ok::<_, &'static str>(())
    }
    .await;

    // Retire the session while native clipboard IO is still held.
    connection.close(0u32.into(), b"clipboard responsiveness fixture complete");
    time::sleep(Duration::from_millis(30)).await;
    let joined_before_release = host.is_finished();
    assert!(
        !companion_lease::global_registry().can_mutate(&session_id, now_millis()),
        "lease must be released on disconnect even while native clipboard IO unwinds"
    );

    drop(release);
    let joined = time::timeout(Duration::from_secs(5), &mut host).await;
    if joined.is_err() {
        host.abort();
        let _ = host.await;
    }

    observed.expect("control operations must succeed within 500 ms while clipboard IO is held");
    assert!(
        !joined_before_release,
        "session retirement must truthfully join the native clipboard worker rather than detaching it"
    );
    assert!(
        matches!(joined, Ok(Ok(Ok(())))),
        "control loop must exit cleanly once the native clipboard worker unwinds"
    );
    assert!(
        gate.dropped.load(Ordering::Acquire),
        "native clipboard backend must be dropped on worker thread exit (no leaked thread)"
    );
    assert_eq!(gate.image_writes.load(Ordering::Acquire), 1);
    assert!(
        gate.text_writes.lock().unwrap().is_empty(),
        "queued viewer text update must not execute after session retirement"
    );
}

include!("file_actor_controls.rs");

include!("dispatch_tests.rs");
