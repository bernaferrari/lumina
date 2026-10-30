//! Actual encrypted QUIC regression: a viewer that is not yet reading a large
//! desktop reply must observe bounded failure, including all queued senders.
use super::*;

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn backpressured_companion_write_fails_all_shared_senders() {
    let _ = rustls::crypto::ring::default_provider().install_default();
    let config = QuicConfig {
        bind_addr: "127.0.0.1:0".parse().unwrap(),
        ..QuicConfig::default()
    };
    const CREDIT_BYTES: u32 = 32 * 1024;
    const RECORD_BYTES: usize = 256 * 1024;
    // Pin test-only credit so a modest record deterministically backpressures
    // the real writer without spending its deadline preparing a huge payload.
    let identity = tls::generate_self_signed().unwrap();
    let mut server_transport = tls::transport_config(false, config.max_idle_timeout_ms);
    Arc::get_mut(&mut server_transport)
        .unwrap()
        .send_window(u64::from(CREDIT_BYTES));
    let server = QuicServer {
        endpoint: Endpoint::server(
            tls::server_config_with_transport(&identity, server_transport).unwrap(),
            config.bind_addr,
        )
        .unwrap(),
        identity,
        video_datagrams: false,
        handshakes: tokio::sync::Mutex::new(tokio::task::JoinSet::new()),
        handshake_budget: crate::source_budget::SourceBudget::new(64, 8),
        diagnostics: None,
    };
    let address = server.local_addr().unwrap();
    let mut client =
        QuicClient::with_trusted_cert(config.clone(), &server.identity().cert()).unwrap();
    let mut client_transport = tls::transport_config(false, config.max_idle_timeout_ms);
    Arc::get_mut(&mut client_transport)
        .unwrap()
        .stream_receive_window(CREDIT_BYTES.into())
        .receive_window(CREDIT_BYTES.into());
    client.endpoint.set_default_client_config(
        tls::client_config_from_cert_with_transport(&server.identity().cert(), client_transport)
            .unwrap(),
    );
    let host = tokio::spawn(async move {
        let connection = server.accept().await.unwrap();
        let mut control = connection.accept_control_stream().await.unwrap();
        crate::handshake::server_handshake(&mut control, b"disposable-test")
            .await
            .unwrap();
        crate::session_intent::server(&mut control).await.unwrap();
        (server, connection, control)
    });
    let viewer = client.connect(address).await.unwrap();
    let mut incoming = viewer.open_control_stream().await.unwrap();
    crate::handshake::client_handshake(&mut incoming, b"disposable-test")
        .await
        .unwrap();
    crate::session_intent::client(&mut incoming, false)
        .await
        .unwrap();
    let (_server, _connection, mut outgoing) = host.await.unwrap();
    let mut seed = 0x1234_5678u32;
    let payload: Vec<u8> = (0..RECORD_BYTES)
        .map(|_| {
            seed ^= seed << 13;
            seed ^= seed >> 17;
            seed ^= seed << 5;
            seed as u8
        })
        .collect();
    let reply = ControlMessage {
        kind: lumina_core::control::MSG_COMPANION_RESPONSE,
        payload: payload.clone(),
    };
    let bulk = outgoing.split_sender();
    let control = outgoing.split_sender();
    let transfer = tokio::spawn(async move { bulk.send_message(&reply).await });
    // Observe this encrypted control record, not a global UDP count that also
    // includes unrelated ACKs/probes and varies with QUIC packetization. Keep
    // the prefix for recv_message so its final partial-envelope check remains
    // the actual authenticated receive path. Reading four bytes cannot release
    // enough credit for the rest of this record to finish.
    assert!(incoming.recv_buf.is_empty());
    let mut prefix = [0; 4];
    time::timeout(
        Duration::from_secs(2),
        incoming.recv.read_exact(&mut prefix),
    )
    .await
    .expect("encrypted bulk record must actually start on the stream")
    .expect("encrypted bulk record prefix");
    assert!(u32::from_le_bytes(prefix) as usize > RECORD_BYTES);
    incoming.recv_buf.extend_from_slice(&prefix);
    assert!(
        !transfer.is_finished(),
        "fixture must backpressure the bulk record"
    );
    let queued = ControlMessage::chat("queued", true);
    let results = time::timeout(Duration::from_secs(4), async {
        tokio::join!(transfer, control.send_message(&queued))
    })
    .await
    .expect("a stalled encrypted write must fail every waiting sender");
    assert!(results.0.unwrap().is_err());
    assert!(results.1.is_err());
    assert!(
        control
            .send_message(&ControlMessage::chat("late", true))
            .await
            .is_err()
    );
    assert!(
        time::timeout(Duration::from_secs(2), incoming.recv_message())
            .await
            .unwrap()
            .is_err(),
        "the peer must reject a partial envelope instead of accepting queued control"
    );
}

#[tokio::test]
async fn stalled_tls_peer_does_not_block_another_viewer_and_codes_bind_the_connection() {
    let server = QuicServer::new(QuicConfig {
        bind_addr: "127.0.0.1:0".parse().unwrap(),
        ..Default::default()
    })
    .unwrap();
    let address = server.local_addr().unwrap();
    let cert = server.identity().cert();
    let stalled_client =
        QuicClient::with_trusted_cert(QuicConfig::client_for(address), &cert).unwrap();
    let proxy = tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap();
    let stalled = stalled_client
        .endpoint
        .connect(proxy.local_addr().unwrap(), "localhost")
        .unwrap();
    let mut packet = [0u8; 65535];
    let (len, _) = tokio::time::timeout(
        std::time::Duration::from_secs(2),
        proxy.recv_from(&mut packet),
    )
    .await
    .unwrap()
    .unwrap();
    proxy.send_to(&packet[..len], address).await.unwrap();
    // Drop all replies to this first peer; its TLS handshake cannot complete.
    let accepting = tokio::spawn(async move {
        let first = server.accept().await.unwrap();
        (server, first)
    });
    tokio::time::sleep(std::time::Duration::from_millis(20)).await;
    let viewer = QuicClient::with_trusted_cert(QuicConfig::client_for(address), &cert)
        .unwrap()
        .connect(address)
        .await
        .unwrap();
    let (server, host) = tokio::time::timeout(std::time::Duration::from_secs(2), accepting)
        .await
        .unwrap()
        .unwrap();
    assert_eq!(
        viewer.access_channel_binding().unwrap(),
        host.access_channel_binding().unwrap()
    );
    let other_accept = tokio::spawn(async move {
        let connection = server.accept().await.unwrap();
        (server, connection)
    });
    let other = QuicClient::with_trusted_cert(QuicConfig::client_for(address), &cert)
        .unwrap()
        .connect(address)
        .await
        .unwrap();
    let (_server, other_host) = other_accept.await.unwrap();
    assert_ne!(
        viewer.access_channel_binding().unwrap(),
        other.access_channel_binding().unwrap()
    );
    assert_eq!(
        other.access_channel_binding().unwrap(),
        other_host.access_channel_binding().unwrap()
    );
    drop(stalled);
}
