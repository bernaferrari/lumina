use super::*;
use std::future::Future;
use std::pin::Pin;

use lumina_core::companion::{
    CompanionRequest, CompanionResponse, DesktopCompanionSnapshot, COMPANION_LEASE_ACQUIRE_ACTION,
    COMPANION_LEASE_RELEASE_ACTION, COMPANION_LEASE_RENEW_ACTION,
};
use lumina_core::control::{
    SessionOpenAckPayload, SessionOpenPayload, StreamConfigPayload, MAX_CONTROL_PAYLOAD_BYTES,
    MSG_COMPANION_RESPONSE, MSG_REMOTE_CURSOR, MSG_SESSION_OPEN, MSG_SESSION_OPEN_ACK,
};
use lumina_core::error::LuminaError;
use lumina_crypto::{Decryptor, Encryptor, MIN_RECORD_LEN};
use lumina_transport::handshake::HandshakeIo;
use lumina_transport::{tls, QuicConfig, QuicServer};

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
        assert!(!lumina_transport::session_intent::server(&mut control)
            .await
            .unwrap());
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
    peer.send_message(&ControlMessage {
        kind: MSG_SESSION_OPEN,
        // Current versioned control-only negotiation; compression is not
        // requested so record credit stays deterministic in this fixture.
        payload: serde_json::to_vec(&SessionOpenPayload::versioned(false)).unwrap(),
    })
    .await
    .unwrap();
    let intent_ack = peer.recv_message().await.unwrap();
    assert_eq!(intent_ack.kind, MSG_SESSION_OPEN_ACK);
    let ack: SessionOpenAckPayload = serde_json::from_slice(&intent_ack.payload).unwrap();
    assert!(ack.error.is_none());
    assert_eq!(ack.video, Some(false));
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
        host_control,
        host_connection,
        Arc::new(AtomicUsize::new(0)),
        settings.clone(),
        DisconnectPowerAction::None,
        session_id.clone(),
        audio_rx,
        Arc::new(AtomicU64::new(0)),
        false,
        false,
        permissions,
        permissions,
        Some((media.clone(), true)),
        Arc::new(AtomicU64::new(0)),
        Some(cursor_rx),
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
        control,
        connection,
        Arc::new(AtomicUsize::new(0)),
        settings.clone(),
        DisconnectPowerAction::None,
        session_id.into(),
        audio_rx,
        Arc::new(AtomicU64::new(0)),
        false,
        false,
        permissions(),
        permissions(),
        None,
        Arc::new(AtomicU64::new(0)),
        None,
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
    let _lease = companion_lease::SessionLeaseGuard::new(session_id);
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
    let message = peer.recv_message().await.unwrap();
    assert!(!String::from_utf8_lossy(&message.payload).contains("private title"));
    assert!(!String::from_utf8_lossy(&message.payload).contains("private body"));
    crate::companion::strip_notification_content(private.snapshot.as_mut().unwrap());
    assert_eq!(message.parse_companion_response().unwrap(), private);
    assert_eq!(
        peer.recv_message()
            .await
            .unwrap()
            .parse_companion_response()
            .unwrap(),
        CompanionResponse::applied("unsubscribe")
    );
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
    assert!(outbound
        .enqueue(CompanionResponse::applied("overflow"))
        .is_err());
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
    assert!(time::timeout(Duration::from_secs(1), outbound.failed())
        .await
        .unwrap()
        .is_err());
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
