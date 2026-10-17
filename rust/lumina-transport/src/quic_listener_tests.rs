//! Direct listener admission: Retry, concurrent handshakes, per-source caps.
use super::*;
use std::sync::atomic::AtomicUsize;
use tokio::net::UdpSocket;

/// A UDP relay in front of the server that forwards only the first
/// `client_budget` client datagrams. With Retry that is the first Initial
/// and the token-bearing Initial, so the server holds real handshake state
/// for a peer that then goes silent: a stalled handshake.
struct StallingRelay {
    address: SocketAddr,
    first_reply_was_retry: Arc<Mutex<Option<bool>>>,
    forwarded: Arc<AtomicUsize>,
}

async fn stalling_relay(server: SocketAddr, client_budget: usize) -> StallingRelay {
    let socket = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
    let address = socket.local_addr().unwrap();
    let first_reply_was_retry = Arc::new(Mutex::new(None));
    let forwarded = Arc::new(AtomicUsize::new(0));
    let (retry, count) = (first_reply_was_retry.clone(), forwarded.clone());
    tokio::spawn(async move {
        let mut client = None;
        let mut buffer = vec![0u8; 65_536];
        loop {
            let Ok((length, from)) = socket.recv_from(&mut buffer).await else {
                return;
            };
            let datagram = &buffer[..length];
            if from == server {
                {
                    let mut first = retry.lock();
                    if first.is_none() {
                        // QUIC v1 long header, packet type 0b11 = Retry.
                        let byte = datagram[0];
                        *first = Some(byte & 0x80 != 0 && (byte & 0x30) >> 4 == 3);
                    }
                }
                if let Some(client) = client {
                    let _ = socket.send_to(datagram, client).await;
                }
            } else {
                client = Some(from);
                if count.fetch_add(1, Ordering::SeqCst) < client_budget {
                    let _ = socket.send_to(datagram, server).await;
                }
            }
        }
    });
    StallingRelay {
        address,
        first_reply_was_retry,
        forwarded,
    }
}

fn config() -> QuicConfig {
    QuicConfig {
        bind_addr: "127.0.0.1:0".parse().unwrap(),
        ..QuicConfig::default()
    }
}

/// Start a client that will never finish its handshake through `relay`.
fn stall(server: &QuicServer, relay: SocketAddr) -> tokio::task::JoinHandle<()> {
    let client = QuicClient::with_trusted_cert(config(), &server.identity().cert()).unwrap();
    tokio::spawn(async move {
        let _ = time::timeout(Duration::from_secs(20), client.connect(relay)).await;
    })
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn unvalidated_initials_get_a_stateless_retry() {
    let _ = rustls::crypto::ring::default_provider().install_default();
    let server = Arc::new(QuicServer::new(config()).unwrap());
    let relay = stalling_relay(server.local_addr().unwrap(), usize::MAX).await;
    let accepting = {
        let server = server.clone();
        tokio::spawn(async move { server.accept().await })
    };
    let client = QuicClient::with_trusted_cert(config(), &server.identity().cert()).unwrap();
    let viewer = time::timeout(Duration::from_secs(5), client.connect(relay.address))
        .await
        .expect("validated client connects")
        .expect("handshake succeeds after Retry");
    let host = accepting.await.unwrap().unwrap();
    assert_eq!(
        *relay.first_reply_was_retry.lock(),
        Some(true),
        "the server's first answer to an unvalidated Initial must be a Retry"
    );
    drop((viewer, host));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn stalled_handshakes_do_not_block_other_viewers() {
    let _ = rustls::crypto::ring::default_provider().install_default();
    let server = Arc::new(QuicServer::new(config()).unwrap());
    let server_address = server.local_addr().unwrap();
    // Two stalled peers, each holding real post-Retry handshake state.
    let mut stalled = Vec::new();
    for _ in 0..2 {
        let relay = stalling_relay(server_address, 2).await;
        stalled.push(stall(&server, relay.address));
        stalled.push(tokio::spawn(async move {
            // Keep the relay alive for the duration of the test.
            time::sleep(Duration::from_secs(20)).await;
            drop(relay);
        }));
    }
    time::sleep(Duration::from_millis(200)).await;

    let accepting = {
        let server = server.clone();
        tokio::spawn(async move { server.accept().await })
    };
    let client = QuicClient::with_trusted_cert(config(), &server.identity().cert()).unwrap();
    let started = std::time::Instant::now();
    let _viewer = time::timeout(Duration::from_secs(2), client.connect(server_address))
        .await
        .expect("a healthy viewer is not queued behind stalled handshakes")
        .unwrap();
    let _host = time::timeout(Duration::from_secs(2), accepting)
        .await
        .expect("accept returns the healthy connection first")
        .unwrap()
        .unwrap();
    assert!(started.elapsed() < HANDSHAKE_TIMEOUT);
    for task in stalled {
        task.abort();
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn one_source_cannot_hold_more_than_its_share_of_handshakes() {
    let _ = rustls::crypto::ring::default_provider().install_default();
    let server = Arc::new(QuicServer::new(config()).unwrap());
    let server_address = server.local_addr().unwrap();
    // Drive accept() so stalled handshakes are admitted and later expire.
    let acceptor = {
        let server = server.clone();
        tokio::spawn(async move {
            loop {
                let _ = server.accept().await;
            }
        })
    };
    let mut tasks = Vec::new();
    let mut relays = Vec::new();
    for _ in 0..MAX_HANDSHAKES_PER_SOURCE {
        let relay = stalling_relay(server_address, 2).await;
        tasks.push(stall(&server, relay.address));
        relays.push(relay);
    }
    // Wait until every stalled peer's token-bearing Initial reached the server.
    let deadline = std::time::Instant::now() + Duration::from_secs(3);
    while relays
        .iter()
        .any(|relay| relay.forwarded.load(Ordering::SeqCst) < 2)
    {
        assert!(
            std::time::Instant::now() < deadline,
            "stalled peers never started"
        );
        time::sleep(Duration::from_millis(20)).await;
    }
    time::sleep(Duration::from_millis(200)).await;
    assert_eq!(
        server.handshake_budget.in_flight(),
        MAX_HANDSHAKES_PER_SOURCE
    );

    // The same source is refused promptly instead of taking another slot.
    let client = QuicClient::with_trusted_cert(config(), &server.identity().cert()).unwrap();
    let refused = time::timeout(Duration::from_secs(3), client.connect(server_address))
        .await
        .expect("refusal is prompt, not a handshake timeout");
    assert!(
        refused.is_err(),
        "ninth concurrent handshake from one source"
    );
    assert_eq!(
        server.handshake_budget.in_flight(),
        MAX_HANDSHAKES_PER_SOURCE
    );

    // Once the stalled handshakes time out, the source is admitted again.
    time::sleep(HANDSHAKE_TIMEOUT + Duration::from_millis(500)).await;
    assert_eq!(server.handshake_budget.in_flight(), 0);
    let client = QuicClient::with_trusted_cert(config(), &server.identity().cert()).unwrap();
    assert!(
        time::timeout(Duration::from_secs(3), client.connect(server_address))
            .await
            .unwrap()
            .is_ok()
    );
    acceptor.abort();
    for task in tasks {
        task.abort();
    }
}
