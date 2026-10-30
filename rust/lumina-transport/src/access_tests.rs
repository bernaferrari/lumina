use super::*;
use crate::quic::{QuicConnection, QuicServer};
use lumina_core::control::AccessRequestPayload;

fn server() -> (QuicServer, SocketAddr) {
    let server = QuicServer::new(QuicConfig {
        bind_addr: "127.0.0.1:0".parse().unwrap(),
        ..Default::default()
    })
    .unwrap();
    let address = server.local_addr().unwrap();
    (server, address)
}

async fn first_contact(address: SocketAddr) -> (QuicConnection, ControlStream, Vec<u8>) {
    let (client, seen) = QuicClient::first_contact(QuicConfig::client_for(address)).unwrap();
    let connection = client.connect(address).await.unwrap();
    let control = connection.open_control_stream().await.unwrap();
    let certificate = seen.lock().unwrap().clone().unwrap();
    (connection, control, certificate)
}

fn granted() -> AccessDecisionPayload {
    AccessDecisionPayload {
        granted: true,
        credential: Some("credential".into()),
        device_id: Some("viewer-1".into()),
        scopes: vec!["view".into()],
        host_name: "Omarchy".into(),
        message: None,
    }
}

/// Runs the host's half on the next connection and returns the code it would show.
async fn host_half(
    server: &QuicServer,
) -> (
    QuicConnection,
    ControlStream,
    std::result::Result<(String, String), ExchangeFailure>,
) {
    let connection = server.accept().await.unwrap();
    let mut control = connection.accept_control_stream().await.unwrap();
    let first = control.recv_message().await.unwrap();
    let ask = parse_ask(&first).unwrap();
    let name = ask.device_name.clone();
    let binding = connection.access_channel_binding().unwrap();
    let certificate = server.identity().cert().as_ref().to_vec();
    let code = ask
        .verify(&mut control, &certificate, &binding)
        .await
        .map(|code| (name, code));
    (connection, control, code)
}

#[tokio::test]
async fn both_screens_show_the_same_code_and_the_answer_arrives() {
    let (server, address) = server();
    let host = tokio::spawn(async move {
        let (connection, mut control, verified) = host_half(&server).await;
        let (name, code) = verified.unwrap();
        control
            .send_message(&ControlMessage {
                kind: MSG_ACCESS_DECISION,
                payload: serde_json::to_vec(&granted()).unwrap(),
            })
            .await
            .unwrap();
        // Keep the connection until the viewer has read the answer.
        let _ = tokio::time::timeout(Duration::from_secs(2), control.recv_message()).await;
        drop(connection);
        (server, name, code)
    });
    let pending = begin_access(address, "Galaxy S25", Duration::from_secs(5))
        .await
        .unwrap();
    let viewer_code = pending.security_code.clone().unwrap();
    let outcome = pending.answer(Duration::from_secs(5)).await.unwrap();
    let (server, name, host_code) = host.await.unwrap();
    assert_eq!(name, "Galaxy S25");
    assert_eq!(viewer_code.len(), 6);
    assert_eq!(viewer_code, host_code);
    assert!(outcome.decision.granted);
    assert_eq!(outcome.certificate, server.identity().cert().as_ref());
}

#[tokio::test]
async fn a_refusal_before_asking_reaches_the_device_without_a_code() {
    let (server, address) = server();
    let host = tokio::spawn(async move {
        let connection = server.accept().await.unwrap();
        let mut control = connection.accept_control_stream().await.unwrap();
        let first = control.recv_message().await.unwrap();
        assert!(parse_ask(&first).is_ok());
        let refusal = AccessDecisionPayload {
            granted: false,
            message: Some("Too many requests.".into()),
            ..granted()
        };
        control
            .send_message(&ControlMessage {
                kind: MSG_ACCESS_DECISION,
                payload: serde_json::to_vec(&refusal).unwrap(),
            })
            .await
            .unwrap();
        let _ = tokio::time::timeout(Duration::from_secs(2), control.recv_message()).await;
        drop(connection);
        server
    });
    let pending = begin_access(address, "Phone", Duration::from_secs(5))
        .await
        .unwrap();
    assert!(pending.security_code.is_none());
    let outcome = pending.answer(Duration::from_secs(5)).await.unwrap();
    assert!(!outcome.decision.granted);
    assert_eq!(
        outcome.decision.message.as_deref(),
        Some("Too many requests.")
    );
    drop(host.await.unwrap());
}

/// Someone relays every message between a real viewer and a real host, presenting its
/// own certificate to the viewer. The commitment opens fine, yet the codes differ because
/// each side folds in the TLS session and certificate it actually saw.
#[tokio::test]
async fn a_relaying_man_in_the_middle_shows_different_codes() {
    let (host_server, host_address) = server();
    let (attacker_server, attacker_address) = server();
    assert_ne!(
        host_server.identity().cert().as_ref(),
        attacker_server.identity().cert().as_ref()
    );
    let host = tokio::spawn(async move {
        let (_connection, _control, verified) = host_half(&host_server).await;
        (host_server, verified)
    });
    let attacker = tokio::spawn(async move {
        let from_viewer = attacker_server.accept().await.unwrap();
        let mut viewer_side = from_viewer.accept_control_stream().await.unwrap();
        let (_to_host, mut host_side, _) = first_contact(host_address).await;
        // ask → host, nonce → viewer, reveal → host.
        let ask = viewer_side.recv_message().await.unwrap();
        host_side.send_message(&ask).await.unwrap();
        let nonce = host_side.recv_message().await.unwrap();
        viewer_side.send_message(&nonce).await.unwrap();
        let reveal = viewer_side.recv_message().await.unwrap();
        host_side.send_message(&reveal).await.unwrap();
        tokio::time::sleep(Duration::from_millis(200)).await;
        (attacker_server, from_viewer, _to_host)
    });
    let pending = begin_access(attacker_address, "Phone", Duration::from_secs(5))
        .await
        .unwrap();
    let viewer_code = pending.security_code.clone().unwrap();
    let (_host_server, verified) = host.await.unwrap();
    let (_, host_code) = verified.expect("a relayed commitment still opens");
    // Fails by chance one time in a million.
    assert_ne!(viewer_code, host_code);
    drop(attacker.await.unwrap());
}

#[tokio::test]
async fn a_reveal_that_does_not_open_the_commitment_aborts() {
    let (server, address) = server();
    let host = tokio::spawn(async move {
        let (_connection, _control, verified) = host_half(&server).await;
        (server, verified)
    });
    let (_connection, mut control, _) = first_contact(address).await;
    let committed = ViewerSas::from_nonce([1u8; 32]).unwrap();
    send_json(
        &mut control,
        MSG_ACCESS_ASK,
        &AccessAskPayload {
            version: ACCESS_SAS_VERSION,
            device_name: "Phone".into(),
            commitment: to_hex(&committed.commitment()),
        },
    )
    .await
    .unwrap();
    let nonce = control.recv_message().await.unwrap();
    assert_eq!(nonce.kind, MSG_ACCESS_HOST_NONCE);
    // Having seen the host's nonce, try to open the commitment to something else.
    send_json(
        &mut control,
        MSG_ACCESS_REVEAL,
        &AccessRevealPayload {
            nonce: to_hex(&[2u8; 32]),
        },
    )
    .await
    .unwrap();
    let (_server, verified) = host.await.unwrap();
    assert!(matches!(verified, Err(ExchangeFailure::Mismatch)));
}

#[tokio::test]
async fn a_host_that_does_not_know_the_exchange_is_reported_as_needing_an_update() {
    let (server, address) = server();
    let host = tokio::spawn(async move {
        let connection = server.accept().await.unwrap();
        let mut control = connection.accept_control_stream().await.unwrap();
        let _ = control.recv_message().await.unwrap();
        // What an older host does with a first message it doesn't understand.
        connection.close(1, b"unexpected message");
        server
    });
    let error = begin_access(address, "Phone", Duration::from_secs(5))
        .await
        .err()
        .expect("no silent fallback to the legacy request");
    assert!(error.to_string().contains("Update Lumina"), "{error}");
    drop(host.await.unwrap());
}

#[test]
fn legacy_requests_and_other_versions_are_told_to_update() {
    let legacy = ControlMessage {
        kind: MSG_ACCESS_REQUEST,
        payload: serde_json::to_vec(&AccessRequestPayload {
            device_name: "Old phone".into(),
        })
        .unwrap(),
    };
    assert!(parse_ask(&legacy).unwrap_err().contains("Update Lumina"));
    // The legacy payload is never parsed: unreadable bytes get the same answer.
    let garbage = ControlMessage {
        kind: MSG_ACCESS_REQUEST,
        payload: vec![b'['; 16 * 1024],
    };
    assert!(parse_ask(&garbage).unwrap_err().contains("Update Lumina"));
    let ask = |version: u32, commitment: String, device_name: String| ControlMessage {
        kind: MSG_ACCESS_ASK,
        payload: serde_json::to_vec(&AccessAskPayload {
            version,
            device_name,
            commitment,
        })
        .unwrap(),
    };
    let good = to_hex(&[9u8; 32]);
    assert!(parse_ask(&ask(ACCESS_SAS_VERSION, good.clone(), "Phone".into())).is_ok());
    assert!(
        parse_ask(&ask(0, good.clone(), "Phone".into()))
            .unwrap_err()
            .contains("Update Lumina")
    );
    assert!(
        parse_ask(&ask(ACCESS_SAS_VERSION + 1, good.clone(), "Phone".into()))
            .unwrap_err()
            .contains("Update it")
    );
    assert!(parse_ask(&ask(ACCESS_SAS_VERSION, "00".repeat(32), "Phone".into())).is_err());
    assert!(parse_ask(&ask(ACCESS_SAS_VERSION, "zz".repeat(32), "Phone".into())).is_err());
    assert!(parse_ask(&ask(ACCESS_SAS_VERSION, good.clone(), "x".repeat(65))).is_err());
    let oversized = ControlMessage {
        kind: MSG_ACCESS_ASK,
        payload: vec![b' '; ACCESS_EXCHANGE_MAX_BYTES + 1],
    };
    assert!(parse_ask(&oversized).is_err());
}
