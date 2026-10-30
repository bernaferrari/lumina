//! Panic containment for receive and callback pump threads.
//!
//! Pumps deliver into foreign callbacks. UniFFI turns an exception thrown by a
//! Kotlin/Swift callback implementation into a Rust panic, and a plain
//! `thread::spawn` would let that panic silently end the thread: video froze
//! while the session still looked connected. A guarded pump instead retires
//! the transport it served, so `is_connected`/`connected_endpoint` turn false
//! and the app's normal connection-loss path runs.

use std::panic::{AssertUnwindSafe, catch_unwind};
use std::thread::{self, JoinHandle};

use lumina_core::ffi_boundary::panic_message;

use crate::engine::ENGINE;
use crate::transport_registry::{NativeTransportKind, TransportLease};

/// Spawn a named pump thread whose panic retires `transport` (when given)
/// instead of disappearing. Returns `None` only if the OS refused the thread,
/// in which case the transport is retired as well.
pub(crate) fn spawn_pump<F>(
    name: &'static str,
    transport: Option<TransportLease>,
    body: F,
) -> Option<JoinHandle<()>>
where
    F: FnOnce() + Send + 'static,
{
    let failed_transport = transport.clone();
    let spawned = thread::Builder::new()
        .name(format!("lumina-{name}"))
        .spawn(move || {
            if let Err(payload) = catch_unwind(AssertUnwindSafe(body)) {
                tracing::error!(
                    pump = name,
                    "pump thread panicked: {}; retiring its transport",
                    panic_message(payload.as_ref())
                );
                if let Some(transport) = transport {
                    retire_transport_after_pump_failure(&transport);
                }
            }
        });
    match spawned {
        Ok(handle) => Some(handle),
        Err(error) => {
            tracing::error!(pump = name, "could not start pump thread: {error}");
            if let Some(transport) = failed_transport {
                retire_transport_after_pump_failure(&transport);
            }
            None
        }
    }
}

/// Retire a transport whose pump died. A no-op when the transport was already
/// replaced or closed, so a late failure never disturbs a newer connection.
pub(crate) fn retire_transport_after_pump_failure(transport: &TransportLease) -> bool {
    #[cfg(feature = "webrtc")]
    if transport.kind() == NativeTransportKind::WebRtc {
        if !crate::engine::transport_is_current(transport) {
            return false;
        }
        crate::engine::close_transport_and_files(transport);
        return true;
    }
    let retired = ENGINE
        .lock()
        .with_session_mut(&transport.session(), |state| {
            if !state.owns_transport(transport) {
                return None;
            }
            state.close_transport(transport);
            if matches!(
                transport.kind(),
                NativeTransportKind::Quic | NativeTransportKind::Moq
            ) {
                state.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Disconnected;
            }
            Some((state.quic_connection.take(), state.file_tasks.clone()))
        })
        .flatten();
    let Some((connection, tasks)) = retired else {
        return false;
    };
    // Network close and file-task wakeups run without the registry lock.
    if let Some(connection) = connection {
        connection.close(0, b"native pump failed");
    }
    tasks.interrupt_transport(transport.generation());
    tasks.notify();
    true
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_api::NativeViewerSession;
    use crate::types::{FrameCallback, LuminaVideoFrame};
    use std::sync::Arc;

    /// What UniFFI does when a Kotlin `onFrame` throws: the foreign error
    /// surfaces in Rust as a panic on the calling pump thread.
    struct ThrowingConsumer;

    impl FrameCallback for ThrowingConsumer {
        fn on_frame(&self, _frame: LuminaVideoFrame) {
            panic!("Callback interface failure: IllegalStateException(consumer bug)");
        }
    }

    fn connected_session(name: &str) -> (Arc<NativeViewerSession>, TransportLease) {
        let owner = NativeViewerSession::open(name.into(), None, "{}".into()).unwrap();
        let mut registry = ENGINE.lock();
        let lease = registry.session_by_generation(owner.generation()).unwrap();
        let transport = registry
            .install_transport(&lease, NativeTransportKind::Quic)
            .unwrap();
        registry
            .with_session_mut(&lease, |state| {
                state.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Connected;
            })
            .unwrap();
        drop(registry);
        (owner, transport)
    }

    fn connection_phase_is_connected(owner: &NativeViewerSession) -> bool {
        let registry = ENGINE.lock();
        let lease = registry.session_by_generation(owner.generation()).unwrap();
        registry
            .with_session(&lease, |state| state.connection.is_connected())
            .unwrap()
    }

    #[test]
    fn throwing_consumer_retires_the_transport_instead_of_freezing() {
        let _guard = crate::engine::lock_engine_tests();
        let (owner, transport) = connected_session("pump-panic");
        assert!(crate::engine::transport_is_current(&transport));

        let callback: Arc<dyn FrameCallback> = Arc::new(ThrowingConsumer);
        let pump_transport = transport.clone();
        let handle = spawn_pump("test-frame-pump", Some(transport.clone()), move || {
            // A healthy pump keeps delivering while its transport is current.
            while crate::engine::transport_is_current(&pump_transport) {
                callback.on_frame(LuminaVideoFrame {
                    width: 1,
                    height: 1,
                    timestamp_us: 1,
                    data: vec![0; 4],
                    stride: 4,
                });
            }
        })
        .unwrap();
        handle
            .join()
            .expect("the panic is contained inside the pump thread");

        assert!(
            !crate::engine::transport_is_current(&transport),
            "a dead pump must retire its transport"
        );
        assert!(
            !connection_phase_is_connected(&owner),
            "connection-loss observers must see the failure"
        );
        assert!(!owner.is_connected());
        assert_eq!(owner.connected_endpoint(), None);
        owner.disconnect().unwrap();
    }

    #[test]
    fn late_pump_failure_does_not_retire_a_replacement_transport() {
        let _guard = crate::engine::lock_engine_tests();
        let (owner, stale) = connected_session("pump-stale");
        let replacement = {
            let mut registry = ENGINE.lock();
            let lease = registry.session_by_generation(owner.generation()).unwrap();
            registry.close_transport(&stale);
            registry
                .install_transport(&lease, NativeTransportKind::Quic)
                .unwrap()
        };
        let handle = spawn_pump("test-stale-pump", Some(stale), || panic!("late")).unwrap();
        handle.join().unwrap();
        assert!(crate::engine::transport_is_current(&replacement));
        assert!(connection_phase_is_connected(&owner));
        owner.disconnect().unwrap();
    }

    #[test]
    fn clean_exit_leaves_the_session_alone() {
        let _guard = crate::engine::lock_engine_tests();
        let (owner, transport) = connected_session("pump-clean");
        spawn_pump("test-clean-pump", Some(transport.clone()), || {})
            .unwrap()
            .join()
            .unwrap();
        assert!(crate::engine::transport_is_current(&transport));
        assert!(connection_phase_is_connected(&owner));
        owner.disconnect().unwrap();
    }
}
