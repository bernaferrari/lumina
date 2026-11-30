//! Per-viewer media state, independent from semantic desktop control.
#[path = "companion_lease.rs"]
pub(crate) mod companion_lease;

use lumina_core::companion::{
    COMPANION_MAX_REQUEST_BYTES, COMPANION_MAX_TEXT_BYTES, CompanionActionKind,
    CompanionActionOutcome, CompanionLeaseCommand, CompanionLimitError, CompanionRequest,
    CompanionResponse,
};
use lumina_core::control::ControlMessage;
use tokio::sync::watch;

use crate::companion_replay::{CompanionReplayCache, ReplayDecision};
use crate::control::HostPermissions;
use crate::input_injection::InputInjector;

// The dispatch boundary receives independent session-owned services explicitly.
// `notification_content` is the requesting session's per-connection
// subscription state: each request restates it (absent = unsubscribed), and
// the host omits notification titles/bodies/summaries from that session's
// responses unless it is true.
#[allow(clippy::too_many_arguments)]
pub(crate) async fn handle_companion(
    message: &ControlMessage,
    media: &watch::Sender<bool>,
    permissions: HostPermissions,
    host_policy: HostPermissions,
    video_available: bool,
    session_id: &str,
    leases: &companion_lease::CompanionLeaseRegistry,
    replay_cache: &mut CompanionReplayCache,
    input: &mut InputInjector,
    notification_content: &mut bool,
) -> Option<CompanionResponse> {
    handle_companion_guarded(
        message,
        media,
        permissions,
        host_policy,
        video_available,
        session_id,
        leases,
        replay_cache,
        input,
        notification_content,
        None,
    )
    .await
}

#[allow(clippy::too_many_arguments)]
pub(crate) async fn handle_companion_guarded(
    message: &ControlMessage,
    media: &watch::Sender<bool>,
    permissions: HostPermissions,
    host_policy: HostPermissions,
    video_available: bool,
    session_id: &str,
    leases: &companion_lease::CompanionLeaseRegistry,
    replay_cache: &mut CompanionReplayCache,
    input: &mut InputInjector,
    notification_content: &mut bool,
    admission: Option<crate::companion::ActionAdmission>,
) -> Option<CompanionResponse> {
    if message.payload.len() > COMPANION_MAX_REQUEST_BYTES {
        // Typed rejection instead of the former silent drop (N03): recover the
        // correlation id when the oversized payload is still readable JSON
        // (the transport frame is bounded well above this policy limit), so
        // the client can match the rejection to its request.
        let request_id = serde_json::from_slice::<CompanionRequest>(&message.payload)
            .ok()
            .map(|request| request.request_id)
            .unwrap_or_else(|| "oversized-request".into());
        return Some(CompanionResponse::limit_rejected(
            request_id,
            CompanionLimitError::request(COMPANION_MAX_REQUEST_BYTES),
        ));
    }
    let request: CompanionRequest = match serde_json::from_slice(&message.payload) {
        Ok(request) => request,
        // Typed rejection instead of silence: the client must not wait out
        // its own timeout for a request the host can never execute.
        Err(error) => return Some(malformed_request_response(&message.payload, &error)),
    };
    // Text submissions carry their own, smaller wire limit so the JSON
    // envelope always fits; enforce it before any lease or replay logic so
    // an oversized paste is never dispatched or cached.
    if request.action.kind() == CompanionActionKind::PasteText
        && request
            .action
            .target
            .as_deref()
            .is_some_and(|text| text.len() > COMPANION_MAX_TEXT_BYTES)
    {
        return Some(CompanionResponse::limit_rejected(
            request.request_id,
            CompanionLimitError::text(COMPANION_MAX_TEXT_BYTES),
        ));
    }
    if request.correlation_id().is_err() {
        return Some(CompanionResponse::rejected(
            request.request_id,
            "invalid companion request correlation id",
        ));
    }
    if let Err(error) = request.action.validate_wire() {
        return Some(CompanionResponse::rejected(request.request_id, error));
    }
    // Session metadata, not a desktop action: the paired-devices list learns this device's name.
    if request.action.action_type == crate::device_activity::VIEWER_NAME_ACTION {
        let named = crate::device_activity::named(
            session_id,
            request.action.target.as_deref().unwrap_or_default(),
        );
        return Some(if named {
            CompanionResponse::applied(request.request_id)
        } else {
            CompanionResponse::rejected(request.request_id, "viewer name not recorded")
        });
    }
    // The subscription travels on every request (legacy-shaped requests
    // carry none and read as unsubscribed), so the session state can never
    // go stale against the client's current consent.
    *notification_content = request.action.subscribes_to_notification_content();
    // Acknowledgment correlation (N03): every response echoes the operation id
    // the client attached to the action, so an acknowledgment can be matched
    // to the exact submission that caused it.
    let operation_id = request.action.action_id.clone();
    let known_catalog_revision = request.action.known_catalog_revision.clone();
    let mut response = dispatch_companion(
        request,
        media,
        permissions,
        host_policy,
        video_available,
        session_id,
        leases,
        replay_cache,
        input,
        *notification_content,
        admission,
    )
    .await?;
    // Replay-path gating: a cached response may have been recorded while the
    // session was subscribed; an unsubscribed retry must not receive bodies.
    // (The transform is idempotent; the fresh-dispatch copy inside
    // `dispatch_companion` also gates what gets cached.)
    if !*notification_content && let Some(snapshot) = response.snapshot.as_mut() {
        crate::companion::strip_notification_content(snapshot);
    }
    // Project only the outgoing copy, after canonical replay recording. A retry
    // may acknowledge a different catalog, so cached mutations must stay complete.
    // Runtime-only replies have no catalog stamp and retain their own wire shape.
    if response.snapshot.is_some() || response.asset_batch.is_some() {
        let request_id = response.request_id.clone();
        response = match tokio::task::spawn_blocking(move || {
            project_catalog_for_reply(&mut response, known_catalog_revision.as_deref());
            response.project_menu_asset_references();
            response
        })
        .await
        {
            Ok(response) => response,
            Err(error) => {
                tracing::warn!(%error, "catalog projection worker failed");
                return Some(CompanionResponse::rejected(
                    request_id,
                    "desktop catalog projection failed",
                ));
            }
        };
    } else {
        project_catalog_for_reply(&mut response, known_catalog_revision.as_deref());
        response.project_menu_asset_references();
    }
    response.operation_id = operation_id;
    Some(response)
}

/// Correlation id used when a malformed request carries no readable one.
pub(crate) const MALFORMED_REQUEST_ID: &str = "malformed-request";

/// Rejection for a payload that is not a valid companion request. The
/// correlation id is recovered when the payload is still a JSON object with a
/// usable `request_id`, so the client can fail the exact pending call.
fn malformed_request_response(payload: &[u8], error: &serde_json::Error) -> CompanionResponse {
    let request_id = serde_json::from_slice::<serde_json::Value>(payload)
        .ok()
        .and_then(|value| {
            value
                .get("request_id")
                .and_then(serde_json::Value::as_str)
                .map(str::to_owned)
        })
        .filter(|id| lumina_core::companion::CompanionCorrelationId::parse(id).is_ok())
        .unwrap_or_else(|| MALFORMED_REQUEST_ID.into());
    tracing::warn!(%request_id, "malformed companion request: {error}");
    CompanionResponse::rejected(request_id, format!("malformed companion request: {error}"))
}

fn project_catalog_for_reply(response: &mut CompanionResponse, known_revision: Option<&str>) {
    if let Some(snapshot) = response.snapshot.as_mut()
        && snapshot.catalog_revision.is_some()
        && let Err(error) = snapshot.project_catalog(known_revision)
    {
        tracing::warn!(%error, "catalog projection failed; sending complete desktop details");
    }
}

#[allow(clippy::too_many_arguments)]
async fn dispatch_companion(
    mut request: CompanionRequest,
    media: &watch::Sender<bool>,
    permissions: HostPermissions,
    host_policy: HostPermissions,
    video_available: bool,
    session_id: &str,
    leases: &companion_lease::CompanionLeaseRegistry,
    replay_cache: &mut CompanionReplayCache,
    input: &mut InputInjector,
    notification_content_subscribed: bool,
    admission: Option<crate::companion::ActionAdmission>,
) -> Option<CompanionResponse> {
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
                return Some(response);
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
                ));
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
        if request.action.action_type == "video_intent" {
            // This session's watch state verifies the media toggle. Menu
            // assets and compositor reconciliation must not delay its ack.
            return Some(CompanionResponse::applied(request.request_id));
        }
        request.action.action_type = "snapshot".into();
        request.action.target = None;
    }
    let replay_request = request.clone();
    let (mut response, restored_input) = crate::companion::handle_guarded(
        request,
        crate::companion::CompanionPermissions::from_host(&permissions),
        crate::companion::CompanionPermissions::from_host(&host_policy),
        std::mem::replace(input, InputInjector::new_for_session(session_id)),
        crate::encoder_runtime::for_session(session_id),
        admission,
    )
    .await;
    *input = restored_input;
    input.bind_session(session_id);
    if let Some(snapshot) = response.snapshot.as_mut() {
        snapshot.video_enabled = *media.borrow();
        // Transmission-boundary consent: strip BEFORE caching so the
        // recorded replay is exactly what an unsubscribed retry receives.
        if !notification_content_subscribed {
            crate::companion::strip_notification_content(snapshot);
        }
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
            operation_id: None,
            limit_error: None,
            stale_destination: None,
            asset_batch: None,
        },
        Err(error) => CompanionResponse::rejected(request_id, error.message()),
    }
}

/// A session task must not outlive its owner on completion or cancellation.
/// Drive one media write unless the session's control task ends first.
///
/// `None` means control finished (its join outcome is logged) and the caller
/// must tear the session down; the pending write is dropped. Without this a
/// viewer that stops reading media could keep a session — and its viewer
/// slot — alive after control already ended.
pub(crate) async fn unless_control_ended<T>(
    control: &mut tokio::task::JoinHandle<()>,
    send: impl std::future::Future<Output = T>,
) -> Option<T> {
    tokio::select! {
        biased;
        result = control => {
            if let Err(error) = result {
                tracing::warn!("control task ended: {error}");
            }
            None
        }
        sent = send => Some(sent),
    }
}

pub(crate) struct SessionTask(pub(crate) tokio::task::JoinHandle<()>);
impl Drop for SessionTask {
    fn drop(&mut self) {
        self.0.abort();
    }
}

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
        COMPANION_LEASE_ACQUIRE_ACTION, COMPANION_LEASE_RELEASE_ACTION, CompanionAction,
        CompanionLeaseCommand, CompanionRequest,
    };

    #[tokio::test]
    async fn parked_media_write_yields_to_control_completion() {
        let (finish, finished) = tokio::sync::oneshot::channel::<()>();
        let mut control = tokio::spawn(async move {
            let _ = finished.await;
        });
        // A write to a viewer that never reads: pending forever.
        let parked = unless_control_ended(&mut control, std::future::pending::<()>());
        tokio::pin!(parked);
        assert!(
            tokio::time::timeout(std::time::Duration::from_millis(30), &mut parked)
                .await
                .is_err(),
            "the write stays pending while control is alive"
        );
        finish.send(()).unwrap();
        let outcome = tokio::time::timeout(std::time::Duration::from_secs(1), parked)
            .await
            .expect("control completion must unpark the media write");
        assert_eq!(outcome, None, "control ended: the caller tears down");

        // A live control task never preempts a completed write.
        let mut live = tokio::spawn(std::future::pending::<()>());
        assert_eq!(unless_control_ended(&mut live, async { 7 }).await, Some(7));
        live.abort();
    }

    #[tokio::test]
    async fn session_task_releases_audio_subscription_on_owner_drop() {
        let (sender, mut receiver) = tokio::sync::broadcast::channel::<u8>(1);
        let (started, ready) = tokio::sync::oneshot::channel();
        let task = SessionTask(tokio::spawn(async move {
            let _ = started.send(());
            while receiver.recv().await.is_ok() {}
        }));
        ready.await.unwrap();
        assert_eq!(sender.receiver_count(), 1);
        drop(task);
        tokio::time::timeout(std::time::Duration::from_millis(200), async {
            while sender.receiver_count() != 0 {
                tokio::task::yield_now().await;
            }
        })
        .await
        .expect("session audio subscriber leaked");
    }

    #[tokio::test]
    async fn video_intent_acknowledges_without_desktop_snapshot_or_input_lease() {
        let (media, _receiver) = watch::channel(false);
        let mut action = request("video_intent");
        action.action.target = Some("true".into());
        let mut cache = CompanionReplayCache::new("media-test");
        let mut input = InputInjector::new();
        let response = tokio::time::timeout(
            std::time::Duration::from_millis(200),
            dispatch_companion(
                action,
                &media,
                permissions(),
                permissions(),
                true,
                "media-test",
                &companion_lease::CompanionLeaseRegistry::default(),
                &mut cache,
                &mut input,
                false,
                None,
            ),
        )
        .await
        .expect("media intent blocked on desktop metadata")
        .unwrap();
        assert_eq!(response.outcome, Some(CompanionActionOutcome::Applied));
        assert!(response.error.is_none());
        assert!(response.snapshot.is_none());
        assert!(*media.borrow());
    }

    fn request(action_type: &str) -> CompanionRequest {
        CompanionRequest {
            request_id: "request-1".into(),
            action: CompanionAction {
                action_type: action_type.into(),
                action_id: None,
                target: None,
                generation: None,
                revision: None,
                notification_content: None,
                expected_target: None,
                expected_target_generation: None,
                known_catalog_revision: None,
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

    #[tokio::test]
    async fn catalog_projection_is_per_reply_and_retries_keep_the_complete_cached_response() {
        let session_id = "catalog-replay";
        let (media, _receiver) = watch::channel(true);
        let leases = companion_lease::CompanionLeaseRegistry::default();
        let mut cache = CompanionReplayCache::new(session_id);
        let mut input = InputInjector::new();
        let mut subscribed = false;
        let mut request = request("remote_key");
        request.action.target = Some("down".into());
        request.action.action_id = Some("command-1".into());
        let mut snapshot: lumina_core::companion::DesktopCompanionSnapshot =
            serde_json::from_value(serde_json::json!({
                "schema": 1, "supported": true, "workspaces": [], "windows": [],
                "shortcuts": [], "video_enabled": true, "generation": 7, "revision": 11,
                "capabilities": ["remote_navigation"],
                "menu": [{"id": "app", "label": "App"}],
                "notifications": [{"id": 7, "app": "mail", "summary": "private", "body": "private"}]
            }))
            .unwrap();
        snapshot.project_catalog(None).unwrap();
        let revision = snapshot.catalog_revision.clone().unwrap();
        let mut response = CompanionResponse::with_snapshot(&request.request_id, snapshot, None);
        response.outcome = Some(CompanionActionOutcome::Accepted);
        cache.record(session_id, &request, &response, crate::now_millis());

        for (known, reused) in [
            (Some(revision), true),
            (Some("unknown".into()), false),
            (None, false),
        ] {
            request.action.known_catalog_revision = known;
            let projected = handle_companion(
                &ControlMessage::companion_request(&request),
                &media,
                permissions(),
                permissions(),
                true,
                session_id,
                &leases,
                &mut cache,
                &mut input,
                &mut subscribed,
            )
            .await
            .unwrap();
            assert_eq!(projected.operation_id.as_deref(), Some("command-1"));
            assert_eq!(projected.outcome, Some(CompanionActionOutcome::Accepted));
            let snapshot = projected.snapshot.unwrap();
            assert_eq!(snapshot.catalog_unchanged, reused);
            assert_eq!(snapshot.menu.is_empty(), reused);
            assert_eq!(snapshot.capabilities.is_empty(), reused);
            assert_eq!((snapshot.generation, snapshot.revision), (7, 11));
            assert!(snapshot.notifications[0].summary.is_empty());
            assert!(snapshot.notifications[0].body.is_empty());
        }
        // Changing only the acknowledgement never changes semantic identity;
        // the cache retains all catalog data for each retry's actual hint.
        assert_eq!(
            cache.lookup(session_id, &request, crate::now_millis()),
            ReplayDecision::Replay(response)
        );
        request.action.known_catalog_revision = Some("x".repeat(129));
        let rejected = handle_companion(
            &ControlMessage::companion_request(&request),
            &media,
            permissions(),
            permissions(),
            true,
            session_id,
            &leases,
            &mut cache,
            &mut input,
            &mut subscribed,
        )
        .await
        .unwrap();
        assert_eq!(rejected.outcome, Some(CompanionActionOutcome::Rejected));
        assert_eq!(
            rejected.error.as_deref(),
            Some("known catalog revision exceeds the bounded limit")
        );
        assert!(rejected.snapshot.is_none());
    }

    #[tokio::test]
    async fn malformed_companion_request_gets_a_typed_rejection_instead_of_silence() {
        let (media, _receiver) = watch::channel(false);
        let leases = companion_lease::CompanionLeaseRegistry::default();
        let mut cache = CompanionReplayCache::new("malformed-test");
        let mut input = InputInjector::new();
        let mut subscribed = false;
        let cases: [(&[u8], &str); 4] = [
            // Readable correlation id, missing action: the exact call fails.
            (br#"{"request_id":"req-7"}"#, "req-7"),
            // Not JSON at all.
            (b"\x00not json", MALFORMED_REQUEST_ID),
            // JSON, but a hostile correlation id is never echoed back.
            (
                br#"{"request_id":"bad\u0007id","action":5}"#,
                MALFORMED_REQUEST_ID,
            ),
            // Wrong shape.
            (b"[1,2,3]", MALFORMED_REQUEST_ID),
        ];
        for (payload, expected_id) in cases {
            let message = ControlMessage {
                kind: lumina_core::control::MSG_COMPANION_REQUEST,
                payload: payload.to_vec(),
            };
            let response = handle_companion(
                &message,
                &media,
                permissions(),
                permissions(),
                true,
                "malformed-test",
                &leases,
                &mut cache,
                &mut input,
                &mut subscribed,
            )
            .await
            .expect("malformed requests must be answered");
            assert_eq!(response.request_id, expected_id);
            assert_eq!(response.outcome, Some(CompanionActionOutcome::Rejected));
            assert!(
                response
                    .error
                    .as_deref()
                    .is_some_and(|error| error.starts_with("malformed companion request"))
            );
            assert!(response.snapshot.is_none());
        }
    }

    #[test]
    fn runtime_reply_never_becomes_a_desktop_catalog() {
        let snapshot = serde_json::from_value(serde_json::json!({
            "schema": 1, "supported": true, "workspaces": [], "windows": [],
            "shortcuts": [], "video_enabled": true, "capabilities": ["stream_performance"]
        }))
        .unwrap();
        let mut response = CompanionResponse::with_snapshot("runtime-1", snapshot, None);
        let original = response.clone();
        project_catalog_for_reply(&mut response, Some("catalog-v1-abc"));
        assert_eq!(response, original);
        assert!(response.snapshot.unwrap().catalog_revision.is_none());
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
                notification_content: None,
                expected_target: None,
                expected_target_generation: None,
                known_catalog_revision: None,
            },
        };
        let message = ControlMessage::companion_request(&request);
        let mut replay_cache = CompanionReplayCache::new(session_id);
        let mut input = InputInjector::new();
        let mut notification_content = false;

        let first = handle_companion(
            &message,
            &media,
            permissions(),
            permissions(),
            true,
            session_id,
            &leases,
            &mut replay_cache,
            &mut input,
            &mut notification_content,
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
            permissions(),
            true,
            session_id,
            &leases,
            &mut replay_cache,
            &mut input,
            &mut notification_content,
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

    #[tokio::test]
    async fn oversized_request_is_a_typed_rejection_not_a_silent_drop() {
        let (media, _media_rx) = watch::channel(false);
        let mut replay_cache = CompanionReplayCache::new("oversized-session");
        let mut input = InputInjector::new();
        let mut notification_content = false;
        // A target far beyond the envelope cap, still inside the action's own
        // target bound, so the payload itself is the only violation.
        let oversized = CompanionRequest {
            request_id: "oversized-1".into(),
            action: CompanionAction {
                action_type: "paste_text".into(),
                action_id: None,
                target: Some("x".repeat(8 * 1024)),
                generation: None,
                revision: None,
                notification_content: None,
                expected_target: None,
                expected_target_generation: None,
                known_catalog_revision: None,
            },
        };
        let message = ControlMessage::companion_request(&oversized);
        assert!(message.payload.len() > COMPANION_MAX_REQUEST_BYTES);

        let response = handle_companion(
            &message,
            &media,
            permissions(),
            permissions(),
            true,
            "oversized-session",
            &companion_lease::CompanionLeaseRegistry::default(),
            &mut replay_cache,
            &mut input,
            &mut notification_content,
        )
        .await
        .expect("an oversized request must be answered, never dropped");
        assert_eq!(response.request_id, "oversized-1");
        assert_eq!(response.snapshot, None);
        assert_eq!(
            response.limit_error,
            Some(CompanionLimitError::request(COMPANION_MAX_REQUEST_BYTES))
        );
        assert!(response.error.as_deref().unwrap().contains("4096"));
    }

    #[tokio::test]
    async fn oversized_text_submission_reports_the_text_limit_before_dispatch() {
        let (media, _media_rx) = watch::channel(false);
        let mut replay_cache = CompanionReplayCache::new("text-limit-session");
        let mut input = InputInjector::new();
        let mut notification_content = false;
        let oversized_text = CompanionRequest {
            request_id: "text-limit-1".into(),
            action: CompanionAction {
                action_type: "paste_text".into(),
                action_id: Some("text-op-1".into()),
                // Above the text limit while the whole envelope stays under
                // the request cap: only the text limit is violated.
                target: Some("x".repeat(COMPANION_MAX_TEXT_BYTES + 1)),
                generation: None,
                revision: None,
                notification_content: None,
                expected_target: None,
                expected_target_generation: None,
                known_catalog_revision: None,
            },
        };
        let message = ControlMessage::companion_request(&oversized_text);
        assert!(message.payload.len() <= COMPANION_MAX_REQUEST_BYTES);

        let response = handle_companion(
            &message,
            &media,
            permissions(),
            permissions(),
            true,
            "text-limit-session",
            &companion_lease::CompanionLeaseRegistry::default(),
            &mut replay_cache,
            &mut input,
            &mut notification_content,
        )
        .await
        .unwrap();
        assert_eq!(
            response.limit_error,
            Some(CompanionLimitError::text(COMPANION_MAX_TEXT_BYTES))
        );
        // The typed error carries the limit value; the envelope limit was not hit.
        assert!(response.error.as_deref().unwrap().contains("3500"));
        assert!(!response.error.as_deref().unwrap().contains("4096"));
    }

    #[tokio::test]
    async fn target_bound_paste_never_dispatches_when_the_destination_cannot_be_confirmed() {
        let (media, _media_rx) = watch::channel(false);
        let session_id = "stale-dest-session";
        let now = crate::now_millis();
        let leases = companion_lease::CompanionLeaseRegistry::default();
        leases.acquire(session_id, 5_000, now).unwrap();
        let mut replay_cache = CompanionReplayCache::new(session_id);
        let mut input = InputInjector::new();
        let mut notification_content = false;
        // A clearly-fake bound address: no compositor reports this focus, so
        // the destination can never be confirmed and the paste must not run.
        let request = CompanionRequest {
            request_id: "stale-dest-1".into(),
            action: CompanionAction {
                action_type: "paste_text".into(),
                action_id: Some("text-op-9".into()),
                target: Some("hello".into()),
                generation: None,
                revision: None,
                notification_content: None,
                expected_target: Some("0x5ta1e".into()),
                expected_target_generation: Some(7),
                known_catalog_revision: None,
            },
        };
        let message = ControlMessage::companion_request(&request);

        let response = handle_companion(
            &message,
            &media,
            permissions(),
            permissions(),
            true,
            session_id,
            &leases,
            &mut replay_cache,
            &mut input,
            &mut notification_content,
        )
        .await
        .unwrap();

        // Whatever the compositor situation, an unconfirmable or stale
        // destination never pastes: no snapshot, an explicit error, and —
        // when the typed refusal fired — the current focus it named. The
        // client's operation id is always echoed for correlation.
        assert!(response.snapshot.is_none(), "no paste executed");
        assert!(response.error.is_some());
        if let Some(stale) = response.stale_destination.as_ref() {
            assert_ne!(stale.current_target.as_deref(), Some("0x5ta1e"));
        }
        assert_eq!(response.operation_id.as_deref(), Some("text-op-9"));
    }

    #[tokio::test]
    async fn responses_echo_the_submitted_operation_id() {
        let (media, _media_rx) = watch::channel(false);
        let mut replay_cache = CompanionReplayCache::new("echo-session");
        let mut input = InputInjector::new();
        let mut notification_content = false;
        let mut snapshot_request = request("snapshot");
        snapshot_request.request_id = "echo-1".into();
        snapshot_request.action.action_id = Some("text-op-42".into());
        let message = ControlMessage::companion_request(&snapshot_request);

        let response = handle_companion(
            &message,
            &media,
            permissions(),
            permissions(),
            true,
            "echo-session",
            &companion_lease::CompanionLeaseRegistry::default(),
            &mut replay_cache,
            &mut input,
            &mut notification_content,
        )
        .await
        .unwrap();
        assert_eq!(response.operation_id.as_deref(), Some("text-op-42"));

        // Legacy clients that send no action id get no echo.
        let legacy = ControlMessage::companion_request(&request("snapshot"));
        let legacy_response = handle_companion(
            &legacy,
            &media,
            permissions(),
            permissions(),
            true,
            "echo-session",
            &companion_lease::CompanionLeaseRegistry::default(),
            &mut replay_cache,
            &mut input,
            &mut notification_content,
        )
        .await
        .unwrap();
        assert_eq!(legacy_response.operation_id, None);
    }

    #[tokio::test]
    async fn notification_subscription_tracks_the_requesting_session() {
        let (media, _media_rx) = watch::channel(false);
        let mut replay_cache = CompanionReplayCache::new("notification-consent");
        let mut input = InputInjector::new();
        let mut notification_content = false;
        let registry = companion_lease::CompanionLeaseRegistry::default();

        // A subscribed request flips the per-connection state on...
        let mut subscribed = request("snapshot");
        subscribed.action.notification_content = Some(true);
        let _ = handle_companion(
            &ControlMessage::companion_request(&subscribed),
            &media,
            permissions(),
            permissions(),
            true,
            "notification-consent",
            &registry,
            &mut replay_cache,
            &mut input,
            &mut notification_content,
        )
        .await;
        assert!(
            notification_content,
            "a subscribed request subscribes the session"
        );

        // ...an explicit false flips it back off...
        let mut off = request("snapshot");
        off.action.notification_content = Some(false);
        let _ = handle_companion(
            &ControlMessage::companion_request(&off),
            &media,
            permissions(),
            permissions(),
            true,
            "notification-consent",
            &registry,
            &mut replay_cache,
            &mut input,
            &mut notification_content,
        )
        .await;
        assert!(!notification_content, "an explicit false unsubscribes");

        // ...and a legacy-shaped request (no field) reads as unsubscribed.
        let _ = handle_companion(
            &ControlMessage::companion_request(&request("snapshot")),
            &media,
            permissions(),
            permissions(),
            true,
            "notification-consent",
            &registry,
            &mut replay_cache,
            &mut input,
            &mut notification_content,
        )
        .await;
        assert!(!notification_content, "legacy absence is unsubscribed");
    }

    #[tokio::test]
    async fn unsubscribed_responses_have_no_notification_content_on_the_wire() {
        // The transmission gate itself: serialize the exact response the
        // host would send and assert field absence, count, availability.
        let mut snapshot: lumina_core::companion::DesktopCompanionSnapshot =
            serde_json::from_value(serde_json::json!({
                "schema": 1,
                "supported": true,
                "workspaces": [],
                "windows": [],
                "shortcuts": [],
                "video_enabled": true,
                "notifications": [
                    {"id": 7, "app": "mail", "summary": "secret summary", "body": "secret body"},
                    {"id": 8, "app": "chat", "summary": "another summary", "body": ""}
                ],
                "notifications_available": true,
            }))
            .unwrap();

        // Unsubscribed (the safe default, incl. legacy clients): titles,
        // summaries, and bodies never appear on the wire.
        crate::companion::strip_notification_content(&mut snapshot);
        let wire = serde_json::to_string(&CompanionResponse::with_snapshot(
            "consent-1",
            snapshot,
            None,
        ))
        .unwrap();
        let parsed: serde_json::Value = serde_json::from_str(&wire).unwrap();
        let notifications = parsed["snapshot"]["notifications"]
            .as_array()
            .expect("notification rows (the count) must be retained");
        assert_eq!(notifications.len(), 2, "count must survive the gate");
        for notification in notifications {
            assert_eq!(
                notification["summary"].as_str(),
                Some(""),
                "summaries must be emptied on the wire: {notification}"
            );
            assert!(
                notification
                    .get("body")
                    .is_none_or(|body| body.as_str() == Some("")),
                "bodies must be emptied (or omitted) on the wire: {notification}"
            );
            assert!(
                notification["app"]
                    .as_str()
                    .is_some_and(|app| !app.is_empty())
            );
        }
        assert!(
            parsed["snapshot"]["notifications_available"] == serde_json::json!(true),
            "availability must be retained: {wire}"
        );

        // Subscribed: the same snapshot keeps its content untouched.
        let fresh: lumina_core::companion::DesktopCompanionSnapshot =
            serde_json::from_value(serde_json::json!({
                "schema": 1,
                "supported": true,
                "workspaces": [],
                "windows": [],
                "shortcuts": [],
                "video_enabled": true,
                "notifications": [
                    {"id": 7, "app": "mail", "summary": "secret summary", "body": "secret body"}
                ],
                "notifications_available": true,
            }))
            .unwrap();
        let subscribed_wire =
            serde_json::to_string(&CompanionResponse::with_snapshot("consent-2", fresh, None))
                .unwrap();
        assert!(
            subscribed_wire.contains("secret summary"),
            "{subscribed_wire}"
        );
        assert!(subscribed_wire.contains("secret body"), "{subscribed_wire}");
    }
}
