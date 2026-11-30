//! Correlate one outstanding display selection with its exact transport.

use std::sync::mpsc;
use std::time::Duration;

use lumina_core::control::{ControlMessage, DisplaySelectionPayload};

use crate::engine::{ENGINE, SessionLease, dispatch_control_message_for_transport};
use crate::errors::LuminaFfiError;
use crate::transport_registry::{NativeTransportKind, TransportLease};

#[derive(Default)]
pub(crate) struct DisplaySelectionReplies {
    next_id: u32,
    pending: Option<PendingSelection>,
}

struct PendingSelection {
    transport: u64,
    index: usize,
    id: u32,
    reply: mpsc::Sender<DisplaySelectionPayload>,
}

impl DisplaySelectionReplies {
    fn request(
        &mut self,
        transport: u64,
        index: usize,
    ) -> Result<(u32, mpsc::Receiver<DisplaySelectionPayload>), LuminaFfiError> {
        if self
            .pending
            .as_ref()
            .is_some_and(|pending| pending.transport == transport)
        {
            return Err(LuminaFfiError::InvalidInput(
                "A display switch is already pending.".into(),
            ));
        }
        self.next_id = self.next_id.wrapping_add(1).max(1);
        let (reply, receiver) = mpsc::channel();
        self.pending = Some(PendingSelection {
            transport,
            index,
            id: self.next_id,
            reply,
        });
        Ok((self.next_id, receiver))
    }

    fn complete(&mut self, transport: u64, response: DisplaySelectionPayload) {
        if self.pending.as_ref().is_some_and(|p| {
            p.transport == transport && p.id == response.request_id && p.index == response.index
        }) && let Some(pending) = self.pending.take()
        {
            let _ = pending.reply.send(response);
        }
    }

    fn cancel(&mut self, transport: u64, request: u32) {
        if self
            .pending
            .as_ref()
            .is_some_and(|p| p.transport == transport && p.id == request)
        {
            self.pending = None;
        }
    }

    pub(crate) fn retire(&mut self, transport: u64) {
        if self
            .pending
            .as_ref()
            .is_some_and(|p| p.transport == transport)
        {
            self.pending = None;
        }
    }
}

pub(crate) fn select_display(
    session: &SessionLease,
    index: u32,
    display_name: String,
) -> Result<u64, LuminaFfiError> {
    if display_name.trim().is_empty() || display_name.len() > 1024 {
        return Err(LuminaFfiError::InvalidInput(
            "The display needs a valid catalog name.".into(),
        ));
    }
    let index = index as usize;
    let (transport, id, response) = ENGINE
        .lock()
        .with_session_mut(session, |state| {
            let transport = state
                .transport_lease(NativeTransportKind::WebRtc)
                .filter(TransportLease::is_active)
                .or_else(|| {
                    state
                        .control_transport
                        .clone()
                        .filter(TransportLease::is_active)
                })
                .ok_or(LuminaFfiError::NotInitialized)?;
            let (id, response) = state
                .display_selection_replies
                .request(transport.generation(), index)?;
            Ok::<_, LuminaFfiError>((transport, id, response))
        })
        .ok_or(LuminaFfiError::NotInitialized)??;

    let result = dispatch_control_message_for_transport(
        &transport,
        ControlMessage::select_display_proven(index, display_name, id),
    )
    .and_then(|()| {
        response
            .recv_timeout(Duration::from_secs(6))
            .map_err(|error| match error {
                mpsc::RecvTimeoutError::Timeout => LuminaFfiError::Timeout(
                    "The host did not confirm the display selection.".into(),
                ),
                mpsc::RecvTimeoutError::Disconnected => LuminaFfiError::NotInitialized,
            })
    });
    let _ = ENGINE.lock().with_session_mut(session, |state| {
        state
            .display_selection_replies
            .cancel(transport.generation(), id)
    });
    let response = result?;
    if !transport.is_active() {
        return Err(LuminaFfiError::NotInitialized);
    }
    if !response.accepted {
        return Err(LuminaFfiError::InvalidInput(
            "The host rejected the display selection.".into(),
        ));
    }
    // Zero denotes an accepted selection that could not publish a keyframe in time.
    Ok(response.first_frame_us.unwrap_or_default())
}

pub(crate) fn complete(transport: &TransportLease, message: &ControlMessage) {
    let Ok(response) = message.parse_display_selection() else {
        return;
    };
    let _ = ENGINE
        .lock()
        .with_session_mut(&transport.session(), |state| {
            if state.owns_transport(transport) {
                state
                    .display_selection_replies
                    .complete(transport.generation(), response);
            }
        });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_the_requested_index_and_current_transport_can_complete_a_selection() {
        let mut calls = DisplaySelectionReplies::default();
        let (old, old_ack) = calls.request(1, 2).unwrap();
        let (id, ack) = calls.request(2, 2).unwrap();
        assert!(matches!(
            old_ack.try_recv(),
            Err(mpsc::TryRecvError::Disconnected)
        ));
        calls.cancel(1, old);
        let response = DisplaySelectionPayload {
            request_id: id,
            index: 2,
            accepted: true,
            first_frame_us: Some(1234),
        };
        calls.complete(1, response.clone());
        calls.complete(
            2,
            DisplaySelectionPayload {
                index: 4,
                ..response.clone()
            },
        );
        assert!(matches!(ack.try_recv(), Err(mpsc::TryRecvError::Empty)));
        calls.complete(2, response.clone());
        assert_eq!(ack.try_recv().unwrap(), response);
    }
}
