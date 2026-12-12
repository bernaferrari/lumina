//! Bounded control-message dispatch and transport retirement helpers.

use std::sync::Arc;

use lumina_core::control::ControlMessage;
use lumina_core::viewer_lifecycle::{ConnectionPhase, SessionLease};
use lumina_transport::quic::ControlSendHalf;

use super::{CONTROL_SEND_TIMEOUT, ENGINE};
use crate::errors::LuminaFfiError;
#[cfg(feature = "webrtc")]
use crate::transport_registry::NativeTransportKind;
use crate::transport_registry::TransportLease;

/// Retire a mandatory control channel only if its captured resources are still installed.
/// Foreign callbacks and QUIC close run after the registry lock is released.
pub(crate) fn retire_closed_control_for(
    session: &SessionLease,
    transport: &TransportLease,
    control_generation: u64,
) -> bool {
    let retired = ENGINE
        .lock()
        .with_session_mut(session, |state| {
            if !state.owns_transport(transport)
                || state.control_generation != control_generation
                || state
                    .control_transport
                    .as_ref()
                    .is_none_or(|bound| bound.generation() != transport.generation())
            {
                return None;
            }
            let _ = state.transport_registry.close(transport);
            state
                .transport_leases
                .retain(|_, current| current.generation() != transport.generation());
            state.connection = ConnectionPhase::Disconnected;
            state.control_stream = None;
            state.control_transport = None;
            state.pending_display_response = None;
            state.directory_replies = Default::default();
            state.pending_companion.clear();
            Some((state.quic_connection.take(), state.file_tasks.clone()))
        })
        .flatten();
    let Some((connection, tasks)) = retired else {
        return false;
    };
    if let Some(connection) = connection {
        connection.close(0, b"mandatory control stream closed");
    }
    tasks.interrupt_transport(transport.generation());
    tasks.notify();
    true
}

/// Retire the captured WebRTC transport under ENGINE, then clean its file tasks without ENGINE.
#[cfg(feature = "webrtc")]
pub(crate) fn close_transport_and_files(transport: &TransportLease) {
    let tasks = {
        let mut registry = ENGINE.lock();
        let tasks = registry
            .with_session(&transport.session(), |state| {
                state
                    .owns_transport(transport)
                    .then(|| state.file_tasks.clone())
            })
            .flatten();
        if tasks.is_some() {
            registry.close_transport(transport);
        }
        tasks
    };
    if let Some(tasks) = tasks {
        tasks.interrupt_transport(transport.generation());
        tasks.notify();
    }
}

pub(crate) fn transport_is_current(lease: &TransportLease) -> bool {
    ENGINE.lock().owns_transport(lease)
}

/// Send one control message through the shared async sender with a bounded wait.
pub(crate) fn send_control_message(
    runtime: &Arc<tokio::runtime::Runtime>,
    control: &Arc<tokio::sync::Mutex<ControlSendHalf>>,
    message: ControlMessage,
) -> Result<(), LuminaFfiError> {
    runtime.block_on(async {
        let deadline = tokio::time::Instant::now() + CONTROL_SEND_TIMEOUT;
        let timed_out = || {
            LuminaFfiError::Timeout(
                "control send stalled for more than 5s (transport busy or peer stalled)".to_owned(),
            )
        };
        let mut writer = tokio::time::timeout_at(deadline, control.lock())
            .await
            .map_err(|_| timed_out())?;
        match tokio::time::timeout_at(deadline, writer.send_message(&message)).await {
            Ok(result) => result.map_err(|_| LuminaFfiError::Transport),
            Err(_) => {
                writer.abort_pending_record();
                Err(timed_out())
            }
        }
    })
}

/// Send a control message through one captured native session.
pub(crate) fn dispatch_control_message_for(
    session: &SessionLease,
    message: ControlMessage,
) -> Result<(), LuminaFfiError> {
    #[cfg(feature = "webrtc")]
    if crate::webrtc_transport::is_connected_for(session) {
        return crate::webrtc_transport::send_control_for(session, message);
    }
    let (runtime, control) = {
        let state = ENGINE.lock();
        state
            .with_session(session, |session| {
                let runtime = session
                    .runtime
                    .clone()
                    .ok_or(LuminaFfiError::NotInitialized)?;
                let control = session
                    .control_stream
                    .clone()
                    .ok_or(LuminaFfiError::NotInitialized)?;
                Ok::<_, LuminaFfiError>((runtime, control))
            })
            .ok_or(LuminaFfiError::NotInitialized)??
    };
    send_control_message(&runtime, &control, message)
}

pub(crate) fn dispatch_control_message_for_transport(
    transport: &TransportLease,
    message: ControlMessage,
) -> Result<(), LuminaFfiError> {
    #[cfg(feature = "webrtc")]
    if transport.kind() == NativeTransportKind::WebRtc {
        return crate::webrtc_transport::send_control_for_transport(transport, message);
    }
    let (runtime, control) = ENGINE
        .lock()
        .with_session(&transport.session(), |state| {
            if !state.owns_transport(transport)
                || state
                    .control_transport
                    .as_ref()
                    .is_none_or(|current| current.generation() != transport.generation())
            {
                return None;
            }
            Some((state.runtime.clone()?, state.control_stream.clone()?))
        })
        .flatten()
        .ok_or(LuminaFfiError::NotInitialized)?;
    send_control_message(&runtime, &control, message)
}
