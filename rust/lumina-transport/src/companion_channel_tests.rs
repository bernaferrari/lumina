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
    let server = QuicServer::new(config.clone()).unwrap();
    let address = server.local_addr().unwrap();
    let client = QuicClient::with_trusted_cert(config, &server.identity().cert()).unwrap();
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
    let (_server, connection, mut outgoing) = host.await.unwrap();
    let mut seed = 0x1234_5678u32;
    let payload: Vec<u8> = (0..3 * 1024 * 1024)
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
    let before = connection.connection.stats().udp_tx.datagrams;
    let transfer = tokio::spawn(async move { bulk.send_message(&reply).await });
    time::timeout(Duration::from_secs(2), async {
        while connection.connection.stats().udp_tx.datagrams < before + 50 {
            time::sleep(Duration::from_millis(1)).await;
        }
    })
    .await
    .expect("large reply must actually start on the wire");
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
    assert!(control
        .send_message(&ControlMessage::chat("late", true))
        .await
        .is_err());
    assert!(
        time::timeout(Duration::from_secs(2), incoming.recv_message())
            .await
            .unwrap()
            .is_err(),
        "the peer must reject a partial envelope instead of accepting queued control"
    );
}
