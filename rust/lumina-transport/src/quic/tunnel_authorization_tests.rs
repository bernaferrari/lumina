use super::*;
use std::sync::atomic::AtomicBool;
use tokio::io::{AsyncReadExt, AsyncWriteExt};

async fn pair() -> (QuicServer, QuicConnection, QuicConnection) {
    let _ = rustls::crypto::ring::default_provider().install_default();
    let config = QuicConfig {
        bind_addr: "127.0.0.1:0".parse().unwrap(),
        ..QuicConfig::default()
    };
    let server = QuicServer::new(config.clone()).unwrap();
    let client = QuicClient::with_trusted_cert(config, &server.identity().cert()).unwrap();
    let (host, viewer) = tokio::join!(
        server.accept(),
        client.connect(server.local_addr().unwrap())
    );
    (server, host.unwrap(), viewer.unwrap())
}

/// Open a tunnel stream to `target` and report whether bytes round-trip.
async fn echo_server() -> SocketAddr {
    let echo = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let target = echo.local_addr().unwrap();
    tokio::spawn(async move {
        while let Ok((mut socket, _)) = echo.accept().await {
            tokio::spawn(async move {
                let mut buffer = [0u8; 4];
                if socket.read_exact(&mut buffer).await.is_ok() {
                    let _ = socket.write_all(&buffer).await;
                }
            });
        }
    });
    target
}

async fn tunnel_echoes(viewer: &QuicConnection, target: SocketAddr) -> bool {
    let Ok((mut send, mut recv)) = viewer.open_bi_stream().await else {
        return false;
    };
    let header = lumina_core::tunnel::encode_tunnel_header("127.0.0.1", target.port());
    if send.write_all(&header).await.is_err() || send.write_all(b"ping").await.is_err() {
        return false;
    }
    let mut reply = [0u8; 4];
    matches!(
        time::timeout(Duration::from_secs(2), recv.read_exact(&mut reply)).await,
        Ok(Ok(_))
    ) && &reply == b"ping"
}

#[tokio::test]
async fn tunnel_returns_the_response_after_viewer_finishes_writing() {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let target = listener.local_addr().unwrap();
    let endpoint = tokio::spawn(async move {
        let (mut socket, _) = listener.accept().await.unwrap();
        let mut request = Vec::new();
        socket.read_to_end(&mut request).await.unwrap();
        assert_eq!(request, b"request");
        socket.write_all(b"complete response").await.unwrap();
        socket.shutdown().await.unwrap();
    });
    let (_server, host, viewer) = pair().await;
    tokio::spawn(run_tunnel_acceptor(
        host,
        || true,
        |_| true,
        TunnelLimits::default(),
    ));
    let (mut send, mut recv) = viewer.open_bi_stream().await.unwrap();
    send.write_all(&lumina_core::tunnel::encode_tunnel_header(
        "127.0.0.1",
        target.port(),
    ))
    .await
    .unwrap();
    send.write_all(b"request").await.unwrap();
    send.finish().unwrap();
    let reply = time::timeout(Duration::from_secs(2), recv.read_to_end(1024))
        .await
        .unwrap()
        .unwrap();
    assert_eq!(reply, b"complete response");
    endpoint.await.unwrap();
}

#[tokio::test]
async fn every_tunnel_open_is_checked_against_the_live_grant() {
    let echo = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let target = echo.local_addr().unwrap();
    tokio::spawn(async move {
        while let Ok((mut socket, _)) = echo.accept().await {
            tokio::spawn(async move {
                let mut buffer = [0u8; 4];
                if socket.read_exact(&mut buffer).await.is_ok() {
                    let _ = socket.write_all(&buffer).await;
                }
            });
        }
    });
    let (_server, host, viewer) = pair().await;
    let granted = Arc::new(AtomicBool::new(true));
    let grant = granted.clone();
    tokio::spawn(run_tunnel_acceptor(
        host,
        move || grant.load(Ordering::SeqCst),
        |_| true,
        TunnelLimits::default(),
    ));

    assert!(tunnel_echoes(&viewer, target).await, "granted tunnel works");
    // Revoking the grant refuses the very next open on the same session.
    granted.store(false, Ordering::SeqCst);
    assert!(
        !tunnel_echoes(&viewer, target).await,
        "revoked grant must refuse"
    );
    granted.store(true, Ordering::SeqCst);
    assert!(
        tunnel_echoes(&viewer, target).await,
        "acceptor keeps serving"
    );
}

#[tokio::test]
async fn a_silent_tunnel_stream_neither_blocks_others_nor_lingers() {
    let target = echo_server().await;
    let (_server, host, viewer) = pair().await;
    tokio::spawn(run_tunnel_acceptor(
        host,
        || true,
        |_| true,
        TunnelLimits {
            header_timeout: Duration::from_millis(200),
            ..TunnelLimits::default()
        },
    ));
    // Open a stream and never send its header.
    let (mut silent_send, mut silent_recv) = viewer.open_bi_stream().await.unwrap();
    silent_send
        .write_all(&[lumina_core::tunnel::TUNNEL_MAGIC])
        .await
        .unwrap();
    assert!(
        tunnel_echoes(&viewer, target).await,
        "a later tunnel must not wait behind a silent header"
    );
    let mut byte = [0u8; 1];
    let dropped = time::timeout(Duration::from_secs(2), silent_recv.read(&mut byte)).await;
    assert!(
        matches!(dropped, Ok(Err(_)) | Ok(Ok(None))),
        "the silent stream is reset after the header timeout"
    );
}

#[tokio::test]
async fn tunnels_beyond_the_open_limit_are_refused_until_one_closes() {
    let target = echo_server().await;
    let (_server, host, viewer) = pair().await;
    tokio::spawn(run_tunnel_acceptor(
        host,
        || true,
        |_| true,
        TunnelLimits {
            header_timeout: Duration::from_secs(5),
            max_open: 2,
            ..TunnelLimits::default()
        },
    ));
    // Two streams hold both slots while they wait to send a header.
    let held = [
        viewer.open_bi_stream().await.unwrap(),
        viewer.open_bi_stream().await.unwrap(),
    ];
    let mut pending = Vec::new();
    for (mut send, recv) in held {
        send.write_all(&[lumina_core::tunnel::TUNNEL_MAGIC])
            .await
            .unwrap();
        pending.push((send, recv));
    }
    time::sleep(Duration::from_millis(100)).await;
    assert!(
        !tunnel_echoes(&viewer, target).await,
        "a third tunnel is refused while two are open"
    );
    for (mut send, _) in pending {
        let _ = send.reset(0u32.into());
    }
    time::sleep(Duration::from_millis(200)).await;
    assert!(
        tunnel_echoes(&viewer, target).await,
        "closing a tunnel frees its slot"
    );
}

#[tokio::test]
async fn targets_outside_the_policy_are_refused_after_resolution() {
    let target = echo_server().await;
    let (_server, host, viewer) = pair().await;
    let allowed_port = target.port();
    tokio::spawn(run_tunnel_acceptor(
        host,
        || true,
        move |address: SocketAddr| address.ip().is_loopback() && address.port() != allowed_port,
        TunnelLimits::default(),
    ));
    assert!(
        !tunnel_echoes(&viewer, target).await,
        "a target the policy refuses is never dialed"
    );
}
