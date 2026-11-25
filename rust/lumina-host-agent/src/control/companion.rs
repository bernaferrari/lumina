use std::sync::atomic::Ordering;

use lumina_core::companion::CompanionActionKind;
use lumina_core::control::ControlMessage;
use lumina_core::error::Result;

use crate::input_injection;

use super::session_loop::{CompanionActionResult, SessionLoop};
use super::{DispatchContext, release_input_if_control_lease_lost, take_input_failure_message};

impl SessionLoop {
    pub(super) async fn handle_companion_request(
        &mut self,
        context: &DispatchContext<'_>,
        snapshot_replies: &mut crate::companion_snapshots::SnapshotReplies,
        message: &ControlMessage,
    ) -> Result<()> {
        let DispatchContext {
            session_id,
            permissions,
            host_policy,
            lease_registry,
            ..
        } = *context;
        let (media, video_available) = context
            .companion_media
            .map(|(media, video_available)| (media, *video_available))
            .unwrap_or((&self.fallback_media, false));
        if let Some(queued) = snapshot_replies.try_queue(
            message,
            crate::companion_snapshots::SnapshotContext {
                media: media.clone(),
                permissions,
                host_policy,
                video_available,
                session_id: session_id.to_owned(),
            },
        ) {
            self.notification_content_subscribed = queued.notification_content;
            self.companion_outbound
                .set_notification_content(self.notification_content_subscribed);
            if let Some(response) = queued.immediate_response {
                self.companion_outbound.enqueue(response)?;
            }
            release_input_if_control_lease_lost(&mut self.input, lease_registry, session_id);
            return Ok(());
        }
        // RemoteKey uses the same input owner as the low-level input stream.
        // Other desktop actions can run with no access to that owner.
        if message.payload.len() <= lumina_core::companion::COMPANION_MAX_REQUEST_BYTES
            && let Ok(request) =
                serde_json::from_slice::<lumina_core::companion::CompanionRequest>(&message.payload)
            && request.correlation_id().is_ok()
            && request.action.validate_wire().is_ok()
            && request
                .control_lease_command()
                .is_ok_and(|command| command.is_none())
            && request.action.action_type != crate::device_activity::VIEWER_NAME_ACTION
            && request.action.action_type != "video_intent"
        {
            self.notification_content_subscribed =
                request.action.subscribes_to_notification_content();
            self.companion_outbound
                .set_notification_content(self.notification_content_subscribed);
            if !self.companion_actions.work.is_empty() {
                self.companion_outbound.enqueue(
                    lumina_core::companion::CompanionResponse::rejected(
                        request.request_id,
                        "another desktop action is still running",
                    ),
                )?;
                return Ok(());
            }
            if request.action.kind() != CompanionActionKind::RemoteKey {
                let mut notification_content = self.notification_content_subscribed;
                let mut replay = std::mem::replace(
                    &mut self.companion_replay,
                    crate::companion_replay::CompanionReplayCache::new(session_id),
                );
                let record_input =
                    permissions.input && request.action.policy().permission.requires_input_lease();
                let requires_lease =
                    crate::session_media::companion_mutation_requires_control_lease(&request);
                let session_id = session_id.to_owned();
                let active = self.companion_actions.active.clone();
                let media = media.clone();
                let message = message.clone();
                self.companion_actions.work.spawn(async move {
                    let mut unused_input =
                        input_injection::InputInjector::new_for_session(&session_id);
                    let owner = session_id.clone();
                    let response = crate::session_media::handle_companion_guarded(
                        &message,
                        &media,
                        permissions,
                        host_policy,
                        video_available,
                        &session_id,
                        lease_registry,
                        &mut replay,
                        &mut unused_input,
                        &mut notification_content,
                        Some(Box::new(move || {
                            active.load(Ordering::Acquire)
                                && (!requires_lease
                                    || lease_registry.can_mutate(&owner, crate::now_millis()))
                        })),
                    )
                    .await;
                    CompanionActionResult {
                        response,
                        replay,
                        record_input,
                    }
                });
                return Ok(());
            }
        }
        let response = crate::session_media::handle_companion(
            message,
            media,
            permissions,
            host_policy,
            video_available,
            session_id,
            lease_registry,
            &mut self.companion_replay,
            &mut self.input,
            &mut self.notification_content_subscribed,
        )
        .await;
        self.companion_outbound
            .set_notification_content(self.notification_content_subscribed);
        if let Some(response) = response {
            if response.error.is_none()
                && permissions.input
                && serde_json::from_slice::<lumina_core::companion::CompanionRequest>(
                    &message.payload,
                )
                .is_ok_and(|request| {
                    request.action.kind() != CompanionActionKind::Snapshot
                        && request.action.policy().permission.requires_input_lease()
                })
            {
                context.limits.record_input();
            }
            self.companion_outbound.enqueue(response)?;
        }
        if let Some(event) = take_input_failure_message(&mut self.input) {
            self.companion_outbound.enqueue_message(event)?;
        }
        release_input_if_control_lease_lost(&mut self.input, lease_registry, session_id);
        Ok(())
    }
}
