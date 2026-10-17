use super::*;
use lumina_core::control::ControlMessage;
use lumina_core::protocol::VideoPacket;
use lumina_transport::quic::QuicConnection;
use lumina_transport::{tls, QuicConfig, QuicServer};

const CREDIT_BYTES: u32 = 32 * 1024;

struct Peer {
    _endpoint: quinn::Endpoint,
    viewer: quinn::Connection,
    host: QuicConnection,
}

fn server() -> QuicServer {
    let _ = rustls::crypto::ring::default_provider().install_default();
    QuicServer::new(QuicConfig {
        bind_addr: "127.0.0.1:0".parse().unwrap(),
        ..QuicConfig::default()
    })
    .unwrap()
}

async fn peer(server: &QuicServer) -> Peer {
    let mut transport = tls::transport_config(false, 30_000);
    Arc::get_mut(&mut transport)
        .unwrap()
        .stream_receive_window(CREDIT_BYTES.into())
        .receive_window(CREDIT_BYTES.into());
    let mut endpoint = quinn::Endpoint::client("127.0.0.1:0".parse().unwrap()).unwrap();
    endpoint.set_default_client_config(
        tls::client_config_from_cert_with_transport(&server.identity().cert(), transport).unwrap(),
    );
    let (host, viewer) = tokio::join!(
        server.accept(),
        endpoint
            .connect(server.local_addr().unwrap(), "lumina.local")
            .unwrap(),
    );
    let host = host.unwrap();
    host.set_send_buffer_limit(u64::from(CREDIT_BYTES));
    Peer {
        _endpoint: endpoint,
        viewer: viewer.unwrap(),
        host,
    }
}

fn start(
    peer: &Peer,
    max: Option<u64>,
    idle: Option<u64>,
) -> (Option<SessionTimeoutSupervisor>, SessionLimits) {
    let limits = SessionLimitPolicy {
        max_session_millis: max,
        idle_timeout_millis: idle,
    }
    .start_now();
    let connection = peer.host.clone();
    (
        limits.supervise(
            "owned-timeout-fixture",
            Arc::new(move || connection.close(0, b"session_timeout")),
        ),
        limits,
    )
}

async fn usable(peer: &Peer) {
    let mut control = peer.host.open_control_stream().await.unwrap();
    // Plaintext, so a pre-authentication kind.
    let message = ControlMessage {
        kind: lumina_core::control::MSG_HANDSHAKE,
        payload: b"unrelated owner remains usable".to_vec(),
    };
    control.send_message(&message).await.unwrap();
    let (_, mut recv) = tokio::time::timeout(Duration::from_secs(1), peer.viewer.accept_bi())
        .await
        .unwrap()
        .unwrap();
    let mut header = [0; 9];
    tokio::time::timeout(Duration::from_secs(2), recv.read_exact(&mut header))
        .await
        .unwrap()
        .unwrap();
    assert_eq!(&header[..4], &lumina_core::control::CONTROL_MAGIC);
    assert_eq!(header[4], message.kind);
    let length = u32::from_le_bytes(header[5..9].try_into().unwrap()) as usize;
    assert_eq!(length, message.payload.len());
    let mut payload = vec![0; length];
    tokio::time::timeout(Duration::from_secs(2), recv.read_exact(&mut payload))
        .await
        .unwrap()
        .unwrap();
    assert_eq!(payload, message.payload);
}

#[tokio::test]
async fn timeout_unwinds_actual_held_video_write_without_closing_another_viewer() {
    let server = server();
    let affected = peer(&server).await;
    let healthy = peer(&server).await;
    let mut video = affected.host.open_video_stream().await.unwrap();
    let mut writer = tokio::spawn(async move {
        video
            .send_packet(&VideoPacket {
                timestamp_us: 1,
                width: 16,
                height: 16,
                keyframe: true,
                encrypted: false,
                payload: vec![7; 8 * CREDIT_BYTES as usize],
            })
            .await
    });
    // Reading the real header proves that the write started. Retaining this
    // receive half without draining its payload withholds QUIC stream credit.
    let (_, mut receive) =
        tokio::time::timeout(Duration::from_secs(2), affected.viewer.accept_bi())
            .await
            .unwrap()
            .unwrap();
    let mut header = [0; 25];
    tokio::time::timeout(Duration::from_secs(2), receive.read_exact(&mut header))
        .await
        .unwrap()
        .unwrap();
    assert_eq!(
        u32::from_le_bytes(header[21..25].try_into().unwrap()),
        8 * CREDIT_BYTES
    );
    assert!(
        tokio::time::timeout(Duration::from_millis(50), &mut writer)
            .await
            .is_err(),
        "actual write must remain held before its limit is admitted"
    );
    assert!(!affected.host.is_closed());
    let (_supervisor, _) = start(&affected, Some(100), None);
    assert!(
        tokio::time::timeout(Duration::from_secs(3), writer)
            .await
            .unwrap()
            .unwrap()
            .is_err(),
        "closing the captured session must unwind the parked media write"
    );
    assert!(affected.host.is_closed());
    assert!(!healthy.host.is_closed());
    usable(&healthy).await;
}

#[tokio::test]
async fn fresh_input_delays_idle_expiry_while_media_is_not_progressing() {
    let server = server();
    let owner = peer(&server).await;
    let (_supervisor, input) = start(&owner, None, Some(1_100));
    tokio::time::sleep(Duration::from_millis(700)).await;
    input.record_input();
    tokio::time::sleep(Duration::from_millis(500)).await;
    assert!(
        !owner.host.is_closed(),
        "fresh input survives the next owned timer tick"
    );
    usable(&owner).await;
    tokio::time::timeout(Duration::from_secs(2), owner.viewer.closed())
        .await
        .expect("idle limit must eventually expire after the last input");
    assert!(owner.host.is_closed());
}

#[tokio::test]
async fn retired_supervisor_cannot_close_live_or_replacement_owner() {
    let server = server();
    let retired = peer(&server).await;
    let replacement = peer(&server).await;
    let (supervisor, _) = start(&retired, Some(100), None);
    drop(supervisor);
    tokio::time::sleep(Duration::from_millis(1_100)).await;
    assert!(!retired.host.is_closed());
    assert!(!replacement.host.is_closed());
    usable(&retired).await;
    usable(&replacement).await;
}

#[tokio::test]
async fn disabled_limits_do_not_create_a_timer_or_close_an_idle_peer() {
    let server = server();
    let owner = peer(&server).await;
    let (supervisor, _) = start(&owner, None, None);
    assert!(supervisor.is_none());
    assert!(
        tokio::time::timeout(Duration::from_millis(50), owner.viewer.closed())
            .await
            .is_err()
    );
    usable(&owner).await;
}

#[tokio::test]
async fn maximum_duration_expires_even_with_fresh_input() {
    let server = server();
    let owner = peer(&server).await;
    let (_supervisor, input) = start(&owner, Some(100), Some(10_000));
    tokio::time::sleep(Duration::from_millis(700)).await;
    input.record_input();
    let error = tokio::time::timeout(Duration::from_secs(2), owner.viewer.closed())
        .await
        .unwrap();
    match error {
        quinn::ConnectionError::ApplicationClosed(close) => {
            assert_eq!(close.reason.as_ref(), b"session_timeout")
        }
        other => panic!("expected the owned configured-timeout close, got {other}"),
    }
}
