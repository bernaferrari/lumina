//! Per-viewer media state, independent from semantic desktop control.
#[path = "companion_lease.rs"]
pub(crate) mod companion_lease;

use lumina_core::companion::{
    CompanionActionKind, CompanionLeaseCommand, CompanionPermission, CompanionRequest,
    CompanionResponse,
};
use lumina_core::control::ControlMessage;
use tokio::sync::watch;

pub(crate) async fn handle_companion(
    message: &ControlMessage,
    media: &watch::Sender<bool>,
    allow_input: bool,
    allow_clipboard: bool,
    video_available: bool,
    session_id: &str,
    leases: &companion_lease::CompanionLeaseRegistry,
) -> Option<CompanionResponse> {
    if message.payload.len() > 4096 {
        return None;
    }
    let mut request: CompanionRequest = serde_json::from_slice(&message.payload).ok()?;
    if request.correlation_id().is_err() {
        return Some(CompanionResponse::error(
            request.request_id,
            "invalid companion request correlation id",
        ));
    }
    let lease_command = match request.control_lease_command() {
        Ok(command) => command,
        Err(error) => return Some(CompanionResponse::error(request.request_id, error)),
    };
    if let Some(command) = lease_command {
        if !allow_input {
            return Some(CompanionResponse::error(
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
    // Keep the existing permission response authoritative. A viewer that was
    // not granted input must still receive the normal permission denial rather
    // than learning or acquiring anything about the current owner.
    if allow_input
        && companion_mutation_requires_control_lease(&request)
        && !leases.can_mutate(session_id, crate::now_millis())
    {
        return Some(CompanionResponse::error(
            request.request_id,
            "companion control lease is required for input mutations",
        ));
    }
    if request.action.kind() == CompanionActionKind::Video {
        let enabled = match request.action.target.as_deref() {
            Some("true") => true,
            Some("false") => false,
            _ => {
                return Some(CompanionResponse::error(
                    request.request_id,
                    "video target must be true or false",
                ))
            }
        };
        if enabled && !video_available {
            return Some(CompanionResponse::error(
                request.request_id,
                "Screen sharing is provided by Sunshine on this host",
            ));
        }
        // Media viewing does not grant input; watch-only viewers may choose it.
        media.send_replace(enabled);
        request.action.action_type = "snapshot".into();
        request.action.target = None;
    }
    let mut response = crate::companion::handle(
        request,
        crate::companion::CompanionPermissions::new(allow_input, allow_clipboard),
    )
    .await;
    if let Some(snapshot) = response.snapshot.as_mut() {
        snapshot.video_enabled = *media.borrow();
    }
    Some(response)
}

pub(crate) fn companion_mutation_requires_control_lease(request: &CompanionRequest) -> bool {
    matches!(
        request.action.policy().permission,
        CompanionPermission::Input | CompanionPermission::InputAndClipboard
    )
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
        },
        Err(error) => CompanionResponse::error(request_id, error.message()),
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
                target: None,
                generation: None,
                revision: None,
            },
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
}
