//! Decoder recovery admission belongs to one viewer, never the active facade.

use std::sync::Arc;
use std::time::{Duration, Instant};

use lumina_core::control::{ControlMessage, MSG_REQUEST_KEYFRAME};
use lumina_transport::quic::ControlSendHalf;
use parking_lot::Mutex;
use tokio::runtime::Runtime;

use crate::engine::{transport_is_current, SessionLease, ENGINE};
use crate::transport_registry::{NativeTransportKind, TransportLease};
use crate::LuminaFfiError;

pub(crate) const RECOVERY_INTERVAL: Duration = Duration::from_millis(250);
const RECOVERY_DEADLINE: Duration = Duration::from_millis(250);

#[derive(Default)]
pub(crate) struct RecoveryGate {
    state: Mutex<RecoveryState>,
}

#[derive(Default)]
struct RecoveryState {
    pending: bool,
    last_submission: Option<Instant>,
}

struct RecoveryPermit(Arc<RecoveryGate>);

impl Drop for RecoveryPermit {
    fn drop(&mut self) {
        self.0.state.lock().pending = false;
    }
}

impl RecoveryGate {
    fn admit(self: &Arc<Self>) -> Option<RecoveryPermit> {
        let mut state = self.state.lock();
        if state.pending
            || state
                .last_submission
                .is_some_and(|previous| previous.elapsed() < RECOVERY_INTERVAL)
        {
            return None;
        }
        state.pending = true;
        state.last_submission = Some(Instant::now());
        Some(RecoveryPermit(Arc::clone(self)))
    }
}

enum RecoverySender {
    Quic(Arc<tokio::sync::Mutex<ControlSendHalf>>),
    #[cfg(feature = "webrtc")]
    WebRtc(crate::webrtc_transport::WebRtcRecoverySender),
}

struct RecoveryTarget {
    runtime: Arc<Runtime>,
    transport: TransportLease,
    sender: RecoverySender,
}

fn capture_target(session: &SessionLease) -> Result<RecoveryTarget, LuminaFfiError> {
    let transport = ENGINE
        .lock()
        .with_session(session, |state| {
            state
                .transport_lease(NativeTransportKind::WebRtc)
                .or_else(|| state.transport_lease(NativeTransportKind::Quic))
        })
        .flatten()
        .ok_or(LuminaFfiError::NotInitialized)?;
    capture_bound_target(&transport)
}

fn capture_bound_target(transport: &TransportLease) -> Result<RecoveryTarget, LuminaFfiError> {
    let session = transport.session();
    let (runtime, control, control_transport) = ENGINE
        .lock()
        .with_session(&session, |state| {
            (
                state.runtime.clone(),
                state.control_stream.clone(),
                state.control_transport.clone(),
            )
        })
        .ok_or(LuminaFfiError::NotInitialized)?;
    if !transport_is_current(transport) {
        return Err(LuminaFfiError::NotInitialized);
    }
    #[cfg(feature = "webrtc")]
    if transport.kind() == NativeTransportKind::WebRtc {
        let (runtime, sender) =
            crate::webrtc_transport::video_recovery_sender_for(&session, transport)?;
        return Ok(RecoveryTarget {
            runtime,
            transport: transport.clone(),
            sender: RecoverySender::WebRtc(sender),
        });
    }
    if transport.kind() != NativeTransportKind::Quic
        || control_transport
            .as_ref()
            .is_none_or(|bound| bound.generation() != transport.generation())
    {
        return Err(LuminaFfiError::NotInitialized);
    }
    Ok(RecoveryTarget {
        runtime: runtime.ok_or(LuminaFfiError::NotInitialized)?,
        transport: transport.clone(),
        sender: RecoverySender::Quic(control.ok_or(LuminaFfiError::NotInitialized)?),
    })
}

pub(crate) fn request(
    session: &SessionLease,
    gate: &Arc<RecoveryGate>,
) -> Result<(), LuminaFfiError> {
    // Validate even a coalesced request: a retired handle never reports that
    // work was accepted by a different current session.
    let RecoveryTarget {
        runtime,
        transport,
        sender,
    } = capture_target(session)?;
    let Some(permit) = gate.admit() else {
        return Ok(());
    };
    // Capture send resources, not the public handle or runtime owner. Dropping
    // the viewer must retire this task; its runtime is never last-dropped from
    // one of its own async workers.
    let deadline = tokio::time::Instant::now() + RECOVERY_DEADLINE;
    runtime.spawn(async move {
        let _permit = permit;
        send_captured(transport, sender, deadline).await;
    });
    Ok(())
}

/// Pump recovery retains its exact transport and its independent500ms retry
/// policy. Sharing the writer machinery cannot select a replacement transport.
pub(crate) fn spawn_for_transport(
    transport: &TransportLease,
    timeout: Duration,
    complete: impl FnOnce() + Send + 'static,
) -> Result<(), LuminaFfiError> {
    let RecoveryTarget {
        runtime,
        transport,
        sender,
    } = capture_bound_target(transport)?;
    let deadline = tokio::time::Instant::now() + timeout;
    runtime.spawn(completing_task(
        send_captured(transport, sender, deadline),
        complete,
    ));
    Ok(())
}

fn completing_task(
    operation: impl std::future::Future<Output = ()> + Send + 'static,
    complete: impl FnOnce() + Send + 'static,
) -> impl std::future::Future<Output = ()> + Send {
    // Construct before the async body so a task retired before its first poll
    // still releases the exact request's pending accounting.
    let completion = Completion(Some(complete));
    async move {
        let _completion = completion;
        operation.await;
    }
}

struct Completion<F: FnOnce()>(Option<F>);

impl<F: FnOnce()> Drop for Completion<F> {
    fn drop(&mut self) {
        if let Some(complete) = self.0.take() {
            complete();
        }
    }
}

async fn send_captured(
    transport: TransportLease,
    sender: RecoverySender,
    deadline: tokio::time::Instant,
) {
    let message = ControlMessage {
        kind: MSG_REQUEST_KEYFRAME,
        payload: Vec::new(),
    };
    match sender {
        RecoverySender::Quic(control) => {
            let mut writer = tokio::select! {
                biased;
                _ = transport.cancelled() => return,
                _ = tokio::time::sleep_until(deadline) => return,
                writer = control.lock() => writer,
            };
            if !transport_is_current(&transport) {
                return;
            }
            let completed = tokio::select! {
                biased;
                _ = transport.cancelled() => false,
                _ = tokio::time::sleep_until(deadline) => false,
                _ = writer.send_message(&message) => true,
            };
            if !completed {
                // The send future may have written part of its envelope.
                // Reset instead of letting another message reuse it.
                writer.abort_pending_record();
            }
        }
        #[cfg(feature = "webrtc")]
        RecoverySender::WebRtc(sender) => {
            tokio::select! {
                biased;
                _ = transport.cancelled() => {},
                _ = tokio::time::sleep_until(deadline) => {},
                _ = sender.send(&message, &transport) => {},
            }
        }
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn unpolled_task_drop_runs_its_completion_once() {
        use std::sync::atomic::{AtomicUsize, Ordering};
        use std::sync::Arc;
        let hits = Arc::new(AtomicUsize::new(0));
        let completion = hits.clone();
        let task = super::completing_task(std::future::pending(), move || {
            completion.fetch_add(1, Ordering::SeqCst);
        });
        drop(task);
        assert_eq!(hits.load(Ordering::SeqCst), 1);
    }
}
