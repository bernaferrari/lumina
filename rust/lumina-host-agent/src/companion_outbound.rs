//! Companion replies must not park inbound dispatch behind a slow reader.
//! One session-owned worker admits complete replies to the existing ordered
//! control writer; bounded waiting lanes make sustained backpressure fail.

use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};

use lumina_core::companion::CompanionResponse;
use lumina_core::control::{ControlMessage, MAX_CONTROL_PAYLOAD_BYTES, MSG_COMPANION_RESPONSE};
use lumina_core::error::{LuminaError, Result};
use lumina_core::remote_cursor::RemoteCursorUpdate;
use tokio::sync::{OwnedSemaphorePermit, Semaphore, mpsc, watch};
use tokio::task::JoinSet;

// Retain at most five companion replies total, including any active record.
// When another kind of record is active, all five may be waiting. A stalled
// reader must never cause unbounded snapshot or acknowledgement work.
pub(super) const MAX_RETAINED_COMPANION_REPLIES: usize = 5;
const MAX_MESSAGES: usize = 64;

enum Reply {
    Companion(Box<CompanionResponse>, OwnedSemaphorePermit),
    Control(ControlMessage),
    Cursor(RemoteCursorUpdate),
    IdleHealth,
}

pub(super) struct CompanionOutbound {
    priority_replies: mpsc::Sender<Reply>,
    bulk_replies: mpsc::Sender<Reply>,
    companion_slots: Arc<Semaphore>,
    cursor: watch::Sender<Option<RemoteCursorUpdate>>,
    idle_health: watch::Sender<()>,
    notification_content: Arc<AtomicBool>,
    worker: JoinSet<Result<()>>,
}

impl Drop for CompanionOutbound {
    fn drop(&mut self) {
        // Cancel before dropping admission/watch senders: their closure must
        // not let the worker drain replies after its session starts unwinding.
        self.worker.abort_all();
    }
}

impl CompanionOutbound {
    pub(super) fn new(
        sender: impl Into<crate::control_transport::ControlSink>,
        video: Option<watch::Receiver<bool>>,
        desktop_idle_signal: Arc<AtomicU64>,
    ) -> Self {
        let (priority_replies, mut priority_received) = mpsc::channel::<Reply>(MAX_MESSAGES);
        let (bulk_replies, mut bulk_received) = mpsc::channel::<Reply>(MAX_MESSAGES);
        let companion_slots = Arc::new(Semaphore::new(MAX_RETAINED_COMPANION_REPLIES));
        let (cursor, mut cursor_updates) = watch::channel::<Option<RemoteCursorUpdate>>(None);
        let (idle_health, mut health_updates) = watch::channel(());
        let notification_content = Arc::new(AtomicBool::new(false));
        let consent = notification_content.clone();
        let sender = sender.into();
        let mut worker = JoinSet::new();
        worker.spawn(async move {
            let mut sent_shape = None;
            let mut sent_display = None;
            loop {
                let reply = tokio::select! {
                    biased;
                    reply = priority_received.recv() => match reply {
                        Some(reply) => reply,
                        None => return Ok(()),
                    },
                    changed = cursor_updates.changed() => {
                        changed.map_err(|_| LuminaError::Transport("cursor reply lane stopped".into()))?;
                        let Some(update) = cursor_updates.borrow_and_update().clone() else { continue; };
                        Reply::Cursor(update)
                    },
                    reply = bulk_received.recv() => match reply {
                        Some(reply) => reply,
                        None => continue,
                    },
                    changed = health_updates.changed() => {
                        changed.map_err(|_| LuminaError::Transport("health reply lane stopped".into()))?;
                        health_updates.borrow_and_update();
                        Reply::IdleHealth
                    },
                };
                // Waiting replies remain structured until the preceding write
                // completes. Revocation therefore removes private content even
                // when the reply was prepared under an earlier subscription.
                let mut cursor_state = None;
                let (message, _slot) = match reply {
                    Reply::Companion(mut response, slot) => {
                        if !consent.load(Ordering::Acquire)
                            && let Some(snapshot) = response.snapshot.as_mut() {
                                crate::companion::strip_notification_content(snapshot);
                            }
                        let bulk = response.snapshot.is_some() || response.asset_batch.is_some();
                        let payload = if bulk {
                            tokio::task::spawn_blocking(move || serde_json::to_vec(&response))
                                .await
                                .map_err(|error| {
                                    LuminaError::Transport(format!(
                                        "companion reply serialization failed: {error}"
                                    ))
                                })?
                                .map_err(|error| LuminaError::Transport(error.to_string()))?
                        } else {
                            serde_json::to_vec(&response)
                                .map_err(|error| LuminaError::Transport(error.to_string()))?
                        };
                        (ControlMessage { kind: MSG_COMPANION_RESPONSE, payload }, Some(slot))
                    }
                    Reply::Control(message) => (message, None),
                    Reply::Cursor(mut update) => {
                        let shape = update.shape.clone();
                        if !update.reset && sent_display == Some(update.display_index)
                            && sent_shape == shape {
                            update.shape = None;
                        }
                        cursor_state = Some((update.display_index, if update.reset { None } else { shape }));
                        (update.message()?, None)
                    }
                    Reply::IdleHealth => {
                        if !super::should_relay_desktop_idle(
                            video.as_ref().is_some_and(|media| *media.borrow()),
                            desktop_idle_signal.load(Ordering::Relaxed),
                            super::now_millis(),
                        ) {
                            continue;
                        }
                        (ControlMessage::desktop_idle_healthy(), None)
                    },
                };
                sender.send_message(&message).await?;
                // Shape suppression follows completed transmission, never a
                // producer update that a coalesced position may replace.
                if let Some((display, shape)) = cursor_state {
                    sent_display = Some(display);
                    sent_shape = shape;
                }
            }
        });
        Self {
            priority_replies,
            bulk_replies,
            companion_slots,
            cursor,
            idle_health,
            notification_content,
            worker,
        }
    }

    pub(super) fn set_notification_content(&self, subscribed: bool) {
        self.notification_content
            .store(subscribed, Ordering::Release);
    }

    /// Never wait for network credit inside inbound dispatch. Overflow is an
    /// explicit session failure, rather than dropped replies or an ever-growing
    /// queue whose acknowledgements would no longer reflect a usable session.
    pub(super) fn enqueue(&self, response: CompanionResponse) -> Result<()> {
        let slot = self
            .companion_slots
            .clone()
            .try_acquire_owned()
            .map_err(|_| {
                LuminaError::Transport(
                    "companion reply queue is full: the viewer is not reading replies".into(),
                )
            })?;
        let bulk = response.snapshot.is_some() || response.asset_batch.is_some();
        let reply = Reply::Companion(Box::new(response), slot);
        self.admit(
            if bulk {
                &self.bulk_replies
            } else {
                &self.priority_replies
            },
            reply,
        )
    }

    pub(super) fn enqueue_message(&self, message: ControlMessage) -> Result<()> {
        if message.payload.len() > MAX_CONTROL_PAYLOAD_BYTES {
            return Err(LuminaError::Transport(
                "control reply exceeds the payload limit".into(),
            ));
        }
        self.admit(&self.priority_replies, Reply::Control(message))
    }

    /// These are latest state, not acknowledgements: retain one complete
    /// cursor image/position and one health statement during a blocked write.
    pub(super) fn update_cursor(&self, update: RemoteCursorUpdate) {
        self.cursor.send_replace(Some(update));
    }

    pub(super) fn update_idle_health(&self) {
        self.idle_health.send_replace(());
    }

    fn admit(&self, lane: &mpsc::Sender<Reply>, reply: Reply) -> Result<()> {
        lane.try_send(reply).map_err(|error| {
            LuminaError::Transport(match error {
                mpsc::error::TrySendError::Full(_) => {
                    "control reply queue is full: the viewer is not reading replies".into()
                }
                mpsc::error::TrySendError::Closed(_) => "companion reply writer stopped".into(),
            })
        })
    }

    /// The owned worker reports the actual shared writer failure to the loop.
    /// JoinSet polling is cancellation-safe in select; dropping the session
    /// aborts its worker and drops all queued responses and sender ownership.
    pub(super) async fn failed(&mut self) -> Result<()> {
        match self.worker.join_next().await {
            Some(Ok(Err(error))) => Err(error),
            Some(Err(error)) => Err(LuminaError::Transport(format!(
                "companion reply worker failed: {error}"
            ))),
            _ => Err(LuminaError::Transport(
                "companion reply writer stopped".into(),
            )),
        }
    }
}
