use super::*;
#[cfg(feature = "software-decode")]
use crate::types::LuminaVideoFrame;

#[test]
fn retiring_a_runtime_never_waits_for_its_blocking_tasks() {
    let runtime = Arc::new(tokio::runtime::Runtime::new().unwrap());
    let (started_tx, started_rx) = std::sync::mpsc::channel();
    let (release_tx, release_rx) = std::sync::mpsc::channel::<()>();
    runtime.spawn_blocking(move || {
        started_tx.send(()).unwrap();
        // Parked until the test releases it (a stuck DNS/IO worker).
        let _ = release_rx.recv();
    });
    started_rx.recv().unwrap();
    let started = std::time::Instant::now();
    retire_runtime(Some(runtime));
    assert!(
        started.elapsed() < std::time::Duration::from_millis(500),
        "retiring must not wait for a parked blocking task"
    );
    drop(release_tx);
}

#[test]
fn disconnect_reaches_peer_before_retiring_a_busy_reactor() {
    use lumina_core::control::ControlMessage;
    use lumina_transport::quic::{QuicClient, QuicConfig, QuicServer};
    use std::time::{Duration, Instant};

    let server_runtime = tokio::runtime::Runtime::new().unwrap();
    let server = {
        let _entered = server_runtime.enter();
        QuicServer::new(QuicConfig {
            bind_addr: "127.0.0.1:0".parse().unwrap(),
            ..QuicConfig::default()
        })
        .unwrap()
    };
    let address = server.local_addr().unwrap();
    let identity = server.identity().clone();
    let (done_tx, done_rx) = std::sync::mpsc::channel();
    server_runtime.spawn(async move {
        let connection = server.accept().await.unwrap();
        let mut control = connection.accept_control_stream().await.unwrap();
        // Fixture keys: authenticated kinds never travel in plaintext.
        control.enable_crypto(&[0x22; 32], &[0x11; 32]);
        control.recv_message().await.unwrap();
        let result = tokio::time::timeout(Duration::from_secs(1), control.recv_message()).await;
        done_tx.send(matches!(result, Ok(Err(_)))).unwrap();
    });
    let runtime = Arc::new(
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(1)
            .enable_all()
            .build()
            .unwrap(),
    );
    let client = {
        let _entered = runtime.enter();
        QuicClient::new(QuicConfig::client_for(address), &identity).unwrap()
    };
    let connection = runtime.block_on(client.connect(address)).unwrap();
    let mut control = runtime.block_on(connection.open_control_stream()).unwrap();
    control.enable_crypto(&[0x11; 32], &[0x22; 32]);
    runtime
        .block_on(control.send_message(&ControlMessage {
            kind: lumina_core::control::MSG_CLIPBOARD,
            payload: Vec::new(),
        }))
        .unwrap();
    let (busy_tx, busy_rx) = std::sync::mpsc::channel();
    runtime.spawn(async move {
        busy_tx.send(()).unwrap();
        std::thread::sleep(Duration::from_millis(100));
    });
    busy_rx.recv().unwrap();
    let mut state = EngineState::default();
    state.runtime = Some(runtime);
    state.quic_connection = Some(connection);
    let started = Instant::now();
    state.clear_session_resources();
    assert!(
        started.elapsed() < Duration::from_millis(50),
        "Disconnect must not block the engine mutex on reactor shutdown"
    );
    assert!(
        done_rx.recv_timeout(Duration::from_secs(2)).unwrap(),
        "The peer must receive closure before its 30-second idle timeout"
    );
    drop(control);
}

#[test]
fn replacing_a_session_invalidates_the_old_lease_and_clears_owned_state() {
    let mut state = EngineState::default();
    let old = state.replace_session();
    state.set_credential(Some(b"old-secret".to_vec()));
    state.displays.push(LuminaDisplay {
        index: 0,
        width: 1920,
        height: 1080,
        name: "old".into(),
        primary: true,
    });
    state
        .pending_companion
        .insert("old-request".into(), std::sync::mpsc::channel::<String>().0);

    let current = state.replace_session();

    assert!(!old.is_active());
    assert!(!state.owns_session(&old));
    assert!(state.owns_session(&current));
    assert!(state.viewer_credential.is_none());
    assert!(state.displays.is_empty());
    assert!(state.pending_companion.is_empty());
    assert!(state.last_frame.is_none());
    assert_eq!(state.control_generation, current.generation());
}

#[test]
fn disconnected_generation_cannot_be_reactivated_by_a_late_worker() {
    let mut state = EngineState::default();
    let old = state.replace_session();
    let old_generation = old.generation();
    state.invalidate_session();

    assert!(!old.is_active());
    assert!(!state.owns_session(&old));
    assert!(state.current_session().is_none());
    assert!(state.control_generation > old_generation);
}

#[test]
fn registry_keeps_two_session_handles_and_their_mutable_state_separate() {
    let mut registry = EngineRegistry::default();
    let first = registry.create_session();
    let second = registry.create_session();

    registry
        .with_session_mut(&first, |state| {
            state.viewer_credential = Some(b"first-secret".to_vec());
            state
                .pending_companion
                .insert("first-request".into(), std::sync::mpsc::channel().0);
        })
        .expect("first session must be registry-owned");
    registry
        .with_session_mut(&second, |state| {
            state.viewer_credential = Some(b"second-secret".to_vec());
            state
                .pending_companion
                .insert("second-request".into(), std::sync::mpsc::channel().0);
        })
        .expect("second session must be registry-owned");

    assert_ne!(first.generation(), second.generation());
    assert!(registry.owns_session(&first));
    assert!(registry.owns_session(&second));
    assert_eq!(
        registry
            .with_session_mut(&first, |state| state.viewer_credential.clone())
            .flatten(),
        Some(b"first-secret".to_vec())
    );
    assert_eq!(
        registry
            .with_session_mut(&second, |state| state.viewer_credential.clone())
            .flatten(),
        Some(b"second-secret".to_vec())
    );

    assert!(registry.activate_session(&first));
    assert_eq!(
        registry.viewer_credential.as_deref(),
        Some(b"first-secret".as_slice())
    );
    assert!(registry.activate_session(&second));
    assert_eq!(
        registry.viewer_credential.as_deref(),
        Some(b"second-secret".as_slice())
    );
}

#[test]
fn reconnect_and_close_only_invalidate_the_target_session() {
    let mut registry = EngineRegistry::default();
    let first = registry.replace_session();
    let survivor = registry.create_session();
    registry
        .with_session_mut(&survivor, |state| {
            state.viewer_credential = Some(b"survivor".to_vec());
            state.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Connected;
        })
        .unwrap();

    let replacement = registry.replace_session();
    assert!(!registry.owns_session(&first));
    assert!(registry.owns_session(&replacement));
    assert!(registry.owns_session(&survivor));
    assert_eq!(
        registry.with_session_mut(&survivor, |state| {
            (
                state.viewer_credential.clone(),
                state.connection.is_connected(),
            )
        }),
        Some((Some(b"survivor".to_vec()), true))
    );

    assert!(registry.close_session(&replacement));
    assert!(!registry.owns_session(&replacement));
    assert!(registry.owns_session(&survivor));
    assert!(registry.close_session(&survivor));
    assert!(!registry.owns_session(&survivor));
    assert!(!registry.close_session(&survivor));
}

#[test]
fn stale_session_callback_is_rejected_after_replacement() {
    let mut registry = EngineRegistry::default();
    let retired = registry.replace_session();
    let current = registry.replace_session();

    assert!(!registry.owns_session(&retired));
    assert!(registry.owns_session(&current));

    #[cfg(feature = "software-decode")]
    assert!(!registry.publish_frame(
        &retired,
        LuminaVideoFrame {
            width: 1,
            height: 1,
            timestamp_us: 1,
            data: vec![0, 0, 0, 255],
            stride: 4,
        }
    ));
    assert!(registry.with_session_mut(&retired, |_state| ()).is_none());
}
