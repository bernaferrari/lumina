use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;

use lumina_core::companion::{
    CompanionAction, CompanionActionKind, CompanionRequest, CompanionResponse,
};
use lumina_core::control::ControlMessage;

use crate::engine::{ENGINE, SessionLease, dispatch_control_message, dispatch_control_message_for};

static NEXT_REQUEST_ID: AtomicU64 = AtomicU64::new(1);
const REQUEST_TIMEOUT: Duration = Duration::from_secs(5);

fn error_response(request_id: impl Into<String>, error: impl Into<String>) -> String {
    serde_json::to_string(&CompanionResponse::error(request_id, error.into()))
        .unwrap_or_else(|_| r#"{"request_id":"","error":"companion request failed"}"#.into())
}

/// Send one authenticated direct-QUIC companion action and wait for its
/// correlated response. The control pump completes the pending sender.
#[uniffi::export]
pub fn companion_request(action_json: String) -> String {
    companion_request_inner(action_json, None)
}

/// Send a companion request through the exact session that owns the caller.
///
/// The legacy export above intentionally remains active-session based for old
/// bindings. New handle-based callers must use this path so a response cannot
/// be inserted into (or sent through) a different viewer that became active
/// while the request was waiting.
pub(crate) fn companion_request_for(session: &SessionLease, action_json: String) -> String {
    companion_request_inner(action_json, Some(session))
}

fn companion_request_inner(action_json: String, session: Option<&SessionLease>) -> String {
    let action = match serde_json::from_str::<CompanionAction>(&action_json) {
        Ok(action) => action,
        Err(error) => return error_response("", format!("invalid companion action: {error}")),
    };
    let request_id = match action.validated_action_id() {
        Ok(Some(action_id)) => format!("companion-action-{action_id}"),
        Ok(None) => format!(
            "companion-{}",
            NEXT_REQUEST_ID.fetch_add(1, Ordering::Relaxed)
        ),
        Err(error) => return error_response("", error),
    };
    let is_video_action = action.kind() == CompanionActionKind::Video;
    let request = CompanionRequest {
        request_id: request_id.clone(),
        action,
    };
    #[cfg(feature = "webrtc")]
    if session.is_none() && crate::webrtc_transport::is_connected() {
        return error_response(
            request_id,
            "desktop companion is supported only over direct QUIC",
        );
    }
    let (sender, receiver) = std::sync::mpsc::channel();
    let validation = {
        let mut registry = ENGINE.lock();
        if let Some(session) = session {
            registry
                .with_session_mut(session, |state| {
                    validate_and_queue_request(state, is_video_action, &request_id, sender)
                })
                .unwrap_or_else(|| Err("companion session is not initialized".into()))
        } else {
            validate_and_queue_request(&mut registry, is_video_action, &request_id, sender)
        }
    };
    if let Err(error) = validation {
        return error_response(request_id, error);
    }
    let dispatch = match session {
        Some(session) => {
            dispatch_control_message_for(session, ControlMessage::companion_request(&request))
        }
        None => dispatch_control_message(ControlMessage::companion_request(&request)),
    };
    if let Err(error) = dispatch {
        remove_pending_request(session, &request_id);
        return error_response(request_id, error.to_string());
    }
    match receiver.recv_timeout(REQUEST_TIMEOUT) {
        Ok(response) => response,
        Err(error) => {
            remove_pending_request(session, &request_id);
            error_response(request_id, format!("companion request timed out: {error}"))
        }
    }
}

fn validate_and_queue_request(
    state: &mut crate::engine::EngineState,
    is_video_action: bool,
    request_id: &str,
    sender: std::sync::mpsc::Sender<String>,
) -> Result<(), String> {
    if !state.connection.is_connected() || state.control_stream.is_none() {
        return Err("companion session is not connected".into());
    }
    if state.moq_active {
        return Err("desktop companion is supported only over direct QUIC".into());
    }
    if state.companion_mode && is_video_action {
        return Err("video control is unavailable on a video-free companion session".into());
    }
    if state.pending_companion.len() >= 64 {
        return Err("too many companion requests in flight".into());
    }
    state
        .pending_companion
        .insert(request_id.to_owned(), sender);
    Ok(())
}

fn remove_pending_request(session: Option<&SessionLease>, request_id: &str) {
    let mut registry = ENGINE.lock();
    if let Some(session) = session {
        let _ = registry.with_session_mut(session, |state| {
            state.pending_companion.remove(request_id);
        });
    } else {
        registry.pending_companion.remove(request_id);
    }
}

/// Complete a pending request from the authenticated control receive pump.
#[cfg(test)]
pub(crate) fn complete_companion_response(response: CompanionResponse) {
    let payload = match serde_json::to_string(&response) {
        Ok(payload) => payload,
        Err(error) => error_response(response.request_id.clone(), error.to_string()),
    };
    if let Some(sender) = ENGINE.lock().pending_companion.remove(&response.request_id) {
        let _ = sender.send(payload);
    }
}

/// Complete a response against the control pump's captured session rather
/// than whichever session is currently selected by the compatibility facade.
pub(crate) fn complete_companion_response_for(session: &SessionLease, response: CompanionResponse) {
    let payload = match serde_json::to_string(&response) {
        Ok(payload) => payload,
        Err(error) => error_response(response.request_id.clone(), error.to_string()),
    };
    if let Some(sender) = ENGINE
        .lock()
        .with_session_mut(session, |state| {
            state.pending_companion.remove(&response.request_id)
        })
        .flatten()
    {
        let _ = sender.send(payload);
    }
}

/// Wake all blocked callers when the transport disconnects.
pub(crate) fn clear_pending_companion(reason: &str) {
    let pending = std::mem::take(&mut ENGINE.lock().pending_companion);
    for (request_id, sender) in pending {
        let _ = sender.send(error_response(request_id, reason));
    }
}

/// Wake only requests owned by the control pump's captured session.
pub(crate) fn clear_pending_companion_for_session(
    session: &SessionLease,
    generation: u64,
    reason: &str,
) {
    let pending = {
        let mut registry = ENGINE.lock();
        registry
            .with_session_mut(session, |state| {
                if state.control_generation != generation {
                    return None;
                }
                Some(std::mem::take(&mut state.pending_companion))
            })
            .flatten()
    };
    if let Some(pending) = pending {
        for (request_id, sender) in pending {
            let _ = sender.send(error_response(request_id, reason));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use lumina_core::companion::CompanionResponse;

    #[test]
    fn response_correlation_routes_by_request_id_and_removes_pending_entry() {
        let _serial = crate::engine::lock_engine_tests();
        let request_id = "companion-test-correlation".to_owned();
        let (sender, receiver) = std::sync::mpsc::channel();
        ENGINE
            .lock()
            .pending_companion
            .insert(request_id.clone(), sender);
        complete_companion_response(CompanionResponse::error(&request_id, "test error"));
        let response = receiver
            .recv_timeout(Duration::from_secs(1))
            .expect("response");
        assert!(response.contains(&request_id));
        assert!(!ENGINE.lock().pending_companion.contains_key(&request_id));
    }

    #[test]
    fn overview_fields_survive_native_response_forwarding() {
        let _serial = crate::engine::lock_engine_tests();
        let request_id = "companion-test-overview";
        let wire = serde_json::json!({
            "request_id":request_id,
            "snapshot":{
                "schema":1,"supported":true,"video_enabled":false,
                "capabilities":["move_window_to_workspace"],
                "workspaces":[],"shortcuts":[],
                "windows":[{
                    "address":"0xabc","title":"Terminal","app":"terminal",
                    "workspace_id":2,"focused":false,"floating":true,
                    "minimized":true,"restore_workspace":2,
                    "x":-1920,"y":24,"width":1000,"height":800
                }]
            }
        });
        let (sender, receiver) = std::sync::mpsc::channel();
        ENGINE
            .lock()
            .pending_companion
            .insert(request_id.into(), sender);
        complete_companion_response(serde_json::from_value(wire.clone()).unwrap());
        let forwarded: serde_json::Value = serde_json::from_str(
            &receiver
                .recv_timeout(Duration::from_secs(1))
                .expect("forwarded response"),
        )
        .unwrap();
        assert_eq!(
            forwarded["snapshot"]["capabilities"],
            wire["snapshot"]["capabilities"]
        );
        assert_eq!(
            forwarded["snapshot"]["windows"],
            wire["snapshot"]["windows"]
        );
    }

    #[test]
    fn invalid_action_returns_bounded_json_error() {
        let response = companion_request("{".to_owned());
        assert!(response.contains("invalid companion action"));
        assert!(response.len() < 1024);
    }
}
