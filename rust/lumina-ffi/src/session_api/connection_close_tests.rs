//! Actual public owned connection status through pinned TLS, endpoint authentication,
//! and encrypted control intent on private OS QUIC loopback sockets.
//! No media, physical desktop, or GUI reconnect claim is made by these tests.

use super::{NativeViewerSession, ENGINE};
use crate::engine::lock_engine_tests;
use lumina_core::control::ControlMessage;
use lumina_transport::quic::{QuicConfig, QuicConnection, QuicServer};
use lumina_transport::{server_handshake, tls};
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{mpsc, Arc};
use std::time::Duration;

const DEADLINE: Duration = Duration::from_secs(3);
const CREDENTIAL: &str = "owned-close-status-private-loopback";
static NEXT_FIXTURE: AtomicU64 = AtomicU64::new(0);

struct AuthenticatedPeer {
    owner: Arc<NativeViewerSession>,
    runtime: Arc<tokio::runtime::Runtime>,
    peer: Option<QuicConnection>,
    address: String,
    received: mpsc::Receiver<ControlMessage>,
    task: Option<tokio::task::JoinHandle<()>>,
    scratch: PathBuf,
}

impl AuthenticatedPeer {
    fn connect() -> Self {
        let runtime = Arc::new(
            tokio::runtime::Builder::new_multi_thread()
                .worker_threads(2)
                .enable_all()
                .build()
                .unwrap(),
        );
        let server = runtime.block_on(async {
            QuicServer::new(QuicConfig {
                bind_addr: "127.0.0.1:0".parse().unwrap(),
                ..QuicConfig::default()
            })
            .unwrap()
        });
        let address = server.local_addr().unwrap().to_string();
        let scratch = std::env::temp_dir().join(format!(
            "lumina-authenticated-close-status-{}-{}",
            std::process::id(),
            NEXT_FIXTURE.fetch_add(1, Ordering::Relaxed),
        ));
        std::fs::create_dir(&scratch).unwrap();
        let certificate = scratch.join("cert.der");
        tls::write_certificate(&certificate, server.identity()).unwrap();
        let owner = NativeViewerSession::open(
            "owned-close-status".into(),
            None,
            serde_json::json!({
                "host_addr": address,
                "cert_path": certificate,
                "companion_mode": true,
            })
            .to_string(),
        )
        .unwrap();
        let (peer_tx, peer_rx) = mpsc::channel();
        let (received_tx, received) = mpsc::channel();
        let task = runtime.spawn(async move {
            let connection = tokio::time::timeout(DEADLINE, server.accept())
                .await
                .expect("owned loopback host accept deadline")
                .unwrap();
            let mut control = tokio::time::timeout(DEADLINE, connection.accept_control_stream())
                .await
                .expect("owned loopback control stream deadline")
                .unwrap();
            server_handshake(&mut control, CREDENTIAL.as_bytes())
                .await
                .expect("real endpoint authentication must succeed");
            assert!(control.crypto_enabled());
            let requested_video =
                lumina_transport::session_intent::server_with_media_policy(&mut control, false)
                    .await
                    .expect("real authenticated control-only intent must succeed");
            assert!(!requested_video);
            control
                .send_message(&ControlMessage::display_list(&[]))
                .await
                .unwrap();
            peer_tx.send(connection.clone()).unwrap();
            while let Ok(message) = control.recv_message().await {
                if received_tx.send(message).is_err() {
                    break;
                }
            }
            connection.close(0, b"owned loopback fixture cleanup");
            drop(server);
        });
        // Obtain the peer through a bounded channel after connect, but retain
        // cleanup ownership first so a connect assertion cannot orphan it.
        let mut fixture = Self {
            owner,
            runtime,
            peer: None,
            address,
            received,
            task: Some(task),
            scratch,
        };
        fixture
            .owner
            .set_credential(Some(CREDENTIAL.into()))
            .unwrap();
        fixture
            .owner
            .connect()
            .expect("public NativeViewerSession.connect");
        fixture.peer = Some(
            peer_rx
                .recv_timeout(DEADLINE)
                .expect("authenticated host receipt"),
        );
        assert!(fixture.owner.is_connected());
        assert_eq!(
            fixture.owner.connected_endpoint(),
            Some(fixture.address.clone())
        );
        fixture
    }

    fn close_peer_and_observe_client(&self) {
        let (runtime, client) = ENGINE
            .lock()
            .with_session(&self.owner.lease, |state| {
                (
                    state.runtime.clone().unwrap(),
                    state.quic_connection.clone().unwrap(),
                )
            })
            .unwrap();
        self.peer
            .as_ref()
            .unwrap()
            .close(0, b"owned authenticated remote disconnect");
        let result = runtime.block_on(async {
            tokio::time::timeout(DEADLINE, client.accept_bi_stream())
                .await
                .expect("real client must observe the peer close within its deadline")
        });
        assert!(
            result.is_err(),
            "OS QUIC close receipt, not a logical phase assignment"
        );
    }

    fn assert_input_usable(&self, marker: &str) {
        self.owner.send_input(marker.into()).unwrap();
        assert_eq!(
            self.received
                .recv_timeout(DEADLINE)
                .expect("fresh encrypted control receipt"),
            ControlMessage::input(marker),
        );
    }
}

impl Drop for AuthenticatedPeer {
    fn drop(&mut self) {
        let _ = self.owner.disconnect();
        if let Some(peer) = self.peer.as_ref() {
            peer.close(0, b"owned loopback fixture cleanup");
        }
        if let Some(mut task) = self.task.take() {
            self.runtime.block_on(async {
                if tokio::time::timeout(DEADLINE, &mut task).await.is_err() {
                    task.abort();
                    let _ = task.await;
                }
            });
        }
        let _ = std::fs::remove_dir_all(&self.scratch);
    }
}

#[test]
fn owned_is_connected_clears_after_authenticated_peer_close() {
    let _serial = lock_engine_tests();
    let closed = AuthenticatedPeer::connect();
    closed.assert_input_usable("before real peer close");
    closed.close_peer_and_observe_client();
    assert!(
        !closed.owner.is_connected(),
        "a closed QUIC peer cannot remain connected"
    );
    assert_eq!(closed.owner.connected_endpoint(), None);
}

#[test]
fn owned_endpoint_clears_without_retiring_an_unrelated_authenticated_owner() {
    let _serial = lock_engine_tests();
    let closed = AuthenticatedPeer::connect();
    let healthy = AuthenticatedPeer::connect();
    healthy.owner.activate().unwrap();
    closed.close_peer_and_observe_client();
    assert_eq!(
        closed.owner.connected_endpoint(),
        None,
        "closed owner's route must disappear"
    );
    assert!(!closed.owner.is_connected());
    assert!(healthy.owner.is_connected());
    assert_eq!(
        healthy.owner.connected_endpoint(),
        Some(healthy.address.clone())
    );
    assert_eq!(super::connected_endpoint(), Some(healthy.address.clone()));
    healthy.assert_input_usable("unrelated authenticated owner survived");
}

#[test]
fn a_retired_old_peer_cannot_change_the_fresh_authenticated_owner() {
    let _serial = lock_engine_tests();
    let old = AuthenticatedPeer::connect();
    let old_generation = old.owner.generation();
    old.owner.disconnect().unwrap();
    let fresh = AuthenticatedPeer::connect();
    assert_ne!(old_generation, fresh.owner.generation());
    fresh.owner.activate().unwrap();
    old.peer
        .as_ref()
        .unwrap()
        .close(0, b"late old peer close after replacement");
    assert!(!old.owner.is_connected());
    assert_eq!(old.owner.connected_endpoint(), None);
    assert!(fresh.owner.is_connected());
    assert_eq!(
        fresh.owner.connected_endpoint(),
        Some(fresh.address.clone())
    );
    assert_eq!(super::connected_endpoint(), Some(fresh.address.clone()));
    fresh.assert_input_usable("replacement owner remains usable");
}
