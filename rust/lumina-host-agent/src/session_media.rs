//! Per-viewer media state, independent from semantic desktop control.
#[path = "companion_lease.rs"]
pub(crate) mod companion_lease;

use lumina_core::companion::{
    CompanionActionKind, CompanionActionOutcome, CompanionLeaseCommand, CompanionRequest,
    CompanionResponse,
};
use lumina_core::control::ControlMessage;
use tokio::sync::watch;

use crate::companion_replay::{CompanionReplayCache, ReplayDecision};
use crate::control::HostPermissions;
use crate::input_injection::InputInjector;

// The dispatch boundary receives independent session-owned services explicitly.
#[allow(clippy::too_many_arguments)]
pub(crate) async fn handle_companion(
    message: &ControlMessage,
    media: &watch::Sender<bool>,
    permissions: HostPermissions,
    video_available: bool,
    session_id: &str,
    leases: &companion_lease::CompanionLeaseRegistry,
    replay_cache: &mut CompanionReplayCache,
    input: &mut InputInjector,
) -> Option<CompanionResponse> {
    if message.payload.len() > 4096 {
        return None;
    }
    let mut request: CompanionRequest = serde_json::from_slice(&message.payload).ok()?;
    if request.correlation_id().is_err() {
        return Some(CompanionResponse::rejected(
            request.request_id,
            "invalid companion request correlation id",
        ));
    }
    let lease_command = match request.control_lease_command() {
        Ok(command) => command,
        Err(error) => return Some(CompanionResponse::rejected(request.request_id, error)),
    };
    if let Some(command) = lease_command {
        if !permissions.input {
            return Some(CompanionResponse::rejected(
                request.request_id,
                "companion actions are disabled",
            ));
        }
        return Some(handle_lease_command(
            request.request_id,
            command,
            session_id,
            leases,
        ));
    }

    // An exact retry is a response replay only. In particular, this path does
    // not re-enter the compositor dispatch, so toggles and destructive actions
    // cannot be applied twice. The cache is session-scoped and therefore does
    // not grant a reconnected session any authority from an older session.
    if permissions.input && companion_mutation_requires_control_lease(&request) {
        match replay_cache.lookup(session_id, &request, crate::now_millis()) {
            ReplayDecision::Execute => {}
            ReplayDecision::Replay(response) | ReplayDecision::Reject(response) => {
                return Some(response)
            }
        }
    }

    // Keep the existing permission response authoritative. A viewer that was
    // not granted input must still receive the normal permission denial rather
    // than learning or acquiring anything about the current owner.
    if permissions.input
        && companion_mutation_requires_control_lease(&request)
        && !leases.can_mutate(session_id, crate::now_millis())
    {
        return Some(CompanionResponse::rejected(
            request.request_id,
            "companion control lease is required for input mutations",
        ));
    }
    let is_video_action = request.action.kind() == CompanionActionKind::Video;
    if is_video_action {
        let enabled = match request.action.target.as_deref() {
            Some("true") => true,
            Some("false") => false,
            _ => {
                return Some(CompanionResponse::rejected(
                    request.request_id,
                    "video target must be true or false",
                ))
            }
        };
        if enabled && !permissions.view {
            return Some(CompanionResponse::rejected(
                request.request_id,
                "companion viewing permission is disabled",
            ));
        }
        if enabled && !video_available {
            return Some(CompanionResponse::rejected(
                request.request_id,
                "Screen sharing is provided by Sunshine on this host",
            ));
        }
        // Media viewing does not grant input; watch-only viewers may choose it.
        media.send_replace(enabled);
        request.action.action_type = "snapshot".into();
        request.action.target = None;
    }
    let replay_request = request.clone();
    let (mut response, restored_input) = crate::companion::handle(
        request,
        crate::companion::CompanionPermissions::from_scopes(
            permissions.view,
            permissions.input,
            permissions.clipboard,
            permissions.files,
            permissions.app_launch,
            permissions.theme,
            permissions.system,
            permissions.admin,
        ),
        std::mem::replace(input, InputInjector::new()),
    )
    .await;
    *input = restored_input;
    if let Some(snapshot) = response.snapshot.as_mut() {
        snapshot.video_enabled = *media.borrow();
    }
    mark_verified_video_outcome(&mut response, is_video_action, *media.borrow());
    // Cache the complete response after adding the session's current media
    // state, so an exact retry is a truthful response replay as well as a
    // no-double-dispatch guarantee.
    replay_cache.record(session_id, &replay_request, &response, crate::now_millis());
    Some(response)
}

fn mark_verified_video_outcome(
    response: &mut CompanionResponse,
    is_video_action: bool,
    enabled: bool,
) {
    if is_video_action
        && response.error.is_none()
        && response
            .snapshot
            .as_ref()
            .is_some_and(|snapshot| snapshot.video_enabled == enabled)
    {
        // This is the one action in this path whose local session state is
        // synchronously observable. Semantic compositor commands remain
        // `accepted` until a later authoritative snapshot can prove more.
        response.outcome = Some(CompanionActionOutcome::Applied);
    }
}

pub(crate) fn companion_mutation_requires_control_lease(request: &CompanionRequest) -> bool {
    request.action.policy().permission.requires_input_lease()
}

fn handle_lease_command(
    request_id: String,
    command: CompanionLeaseCommand,
    session_id: &str,
    leases: &companion_lease::CompanionLeaseRegistry,
) -> CompanionResponse {
    let now = crate::now_millis();
    let result = match command {
        CompanionLeaseCommand::Acquire { ttl_millis } => {
            leases.acquire(session_id, ttl_millis, now).map(|_| ())
        }
        CompanionLeaseCommand::Renew { ttl_millis } => {
            leases.renew(session_id, ttl_millis, now).map(|_| ())
        }
        CompanionLeaseCommand::Release => leases.release(session_id, now),
    };
    match result {
        Ok(()) => CompanionResponse {
            request_id,
            snapshot: None,
            error: None,
            outcome: Some(CompanionActionOutcome::Applied),
        },
        Err(error) => CompanionResponse::rejected(request_id, error.message()),
    }
}

/// A detached control task must not outlive its owning session on send failure.
pub(crate) struct SessionGuard {
    connection: lumina_transport::quic::QuicConnection,
    control: tokio::task::AbortHandle,
}
impl SessionGuard {
    pub(crate) fn new(
        connection: lumina_transport::quic::QuicConnection,
        control: tokio::task::AbortHandle,
    ) -> Self {
        Self {
            connection,
            control,
        }
    }
}
impl Drop for SessionGuard {
    fn drop(&mut self) {
        self.connection.close(0, b"session ended");
        self.control.abort();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use lumina_core::companion::{
        CompanionAction, CompanionLeaseCommand, CompanionRequest, COMPANION_LEASE_ACQUIRE_ACTION,
        COMPANION_LEASE_RELEASE_ACTION,
    };

    fn request(action_type: &str) -> CompanionRequest {
        CompanionRequest {
            request_id: "request-1".into(),
            action: CompanionAction {
                action_type: action_type.into(),
                action_id: None,
                target: None,
                generation: None,
                revision: None,
            },
        }
    }

    fn permissions() -> HostPermissions {
        HostPermissions {
            view: true,
            input: true,
            clipboard: true,
            files: true,
            app_launch: true,
            theme: true,
            system: true,
            admin: true,
        }
    }

    #[test]
    fn only_input_permission_actions_require_the_lease() {
        assert!(!companion_mutation_requires_control_lease(&request(
            "snapshot"
        )));
        assert!(companion_mutation_requires_control_lease(&request(
            "workspace"
        )));
        assert!(companion_mutation_requires_control_lease(&request(
            "paste_text"
        )));
    }

    #[test]
    fn lease_commands_are_handled_before_semantic_dispatch() {
        let mut acquire = request(COMPANION_LEASE_ACQUIRE_ACTION);
        acquire.action.target = Some(r#"{"ttl_millis":5000}"#.into());
        assert_eq!(
            acquire.action.control_lease_command().unwrap(),
            Some(CompanionLeaseCommand::Acquire { ttl_millis: 5000 })
        );
        assert_eq!(
            request(COMPANION_LEASE_RELEASE_ACTION)
                .action
                .control_lease_command()
                .unwrap(),
            Some(CompanionLeaseCommand::Release)
        );
    }

    #[tokio::test]
    async fn stale_snapshot_mutation_is_rejected_and_retries_cannot_dispatch() {
        let session_id = "stale-session";
        let now = crate::now_millis();
        let leases = companion_lease::CompanionLeaseRegistry::default();
        leases.acquire(session_id, 5_000, now).unwrap();
        let (media, _media_rx) = watch::channel(false);
        let request = CompanionRequest {
            request_id: "stale-request".into(),
            action: CompanionAction {
                action_type: "workspace".into(),
                action_id: None,
                target: Some("1".into()),
                generation: Some(0),
                revision: Some(1),
            },
        };
        let message = ControlMessage::companion_request(&request);
        let mut replay_cache = CompanionReplayCache::new(session_id);
        let mut input = InputInjector::new();

        let first = handle_companion(
            &message,
            &media,
            permissions(),
            true,
            session_id,
            &leases,
            &mut replay_cache,
            &mut input,
        )
        .await
        .unwrap();
        assert_eq!(
            first.error.as_deref(),
            Some("desktop state is stale; host generation changed")
        );
        assert_eq!(first.outcome, Some(CompanionActionOutcome::Rejected));

        let second = handle_companion(
            &message,
            &media,
            permissions(),
            true,
            session_id,
            &leases,
            &mut replay_cache,
            &mut input,
        )
        .await
        .unwrap();
        assert_eq!(second, first);
    }

    #[test]
    fn video_is_applied_only_when_the_returned_snapshot_matches_the_request() {
        let snapshot = || {
            serde_json::from_value(serde_json::json!({
                "schema": 1,
                "supported": true,
                "workspaces": [],
                "windows": [],
                "shortcuts": [],
                "video_enabled": true
            }))
            .unwrap()
        };
        let mut response = CompanionResponse::with_snapshot("video", snapshot(), None);
        mark_verified_video_outcome(&mut response, true, true);
        assert_eq!(response.outcome, Some(CompanionActionOutcome::Applied));

        let mut unverified = CompanionResponse::with_snapshot("video-2", snapshot(), None);
        mark_verified_video_outcome(&mut unverified, true, false);
        assert_eq!(unverified.outcome, None);
    }
}
