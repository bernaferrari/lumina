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
    tokio::spawn(run_tunnel_acceptor(host, move || {
        grant.load(Ordering::SeqCst)
    }));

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
