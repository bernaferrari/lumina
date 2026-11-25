//! Semantic companion controls for Hyprland/Omarchy hosts.
//!
//! The module is intentionally independent of the network/control loop.  The
//! caller authenticates the request and supplies the existing scoped
use lumina_core::companion::{
    CompanionActionKind, CompanionActionOutcome, CompanionCapability, CompanionPermission,
    CompanionRequest, CompanionResponse, CompanionShortcut, CompanionTheme,
    DesktopCompanionSnapshot, validate_paste_destination,
};
#[cfg(target_os = "linux")]
use lumina_core::companion::{CompanionWindow, CompanionWorkspace};
#[cfg(target_os = "linux")]
use parking_lot::Mutex;
use serde_json::Value;
#[cfg(target_os = "linux")]
use std::collections::VecDeque;
#[cfg(target_os = "linux")]
use std::io::{ErrorKind, Read};
#[cfg(target_os = "linux")]
use std::os::unix::net::UnixStream;
use std::path::{Path, PathBuf};
use std::sync::OnceLock;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;
#[cfg(target_os = "linux")]
use std::time::Instant;

#[cfg(target_os = "linux")]
use crate::input_injection::{self, InputStatus};
use crate::input_injection::{InputFailureReason, InputInjector};

#[path = "companion_assets.rs"]
mod companion_assets;
#[path = "companion_menu.rs"]
mod companion_menu;
#[cfg(any(target_os = "linux", test))]
#[path = "companion_notifications.rs"]
mod companion_notifications;
#[path = "companion_operation.rs"]
mod companion_operation;
#[path = "companion_overview.rs"]
mod companion_overview;
#[path = "companion_remote.rs"]
mod companion_remote;

#[path = "companion_text.rs"]
mod companion_text;
#[path = "companion_viewport.rs"]
mod companion_viewport;
#[path = "companion_workspaces.rs"]
mod companion_workspaces;

#[path = "companion_authorization.rs"]
mod companion_authorization;
#[path = "companion_dispatch/mod.rs"]
mod companion_dispatch;
#[path = "companion_events.rs"]
mod companion_events;
#[cfg(target_os = "linux")]
#[path = "companion_ipc.rs"]
mod companion_ipc;
#[path = "companion_snapshot.rs"]
mod companion_snapshot;
pub(crate) use companion_authorization::CompanionPermissions;
use companion_authorization::*;
use companion_dispatch::*;
use companion_events::*;
#[cfg(target_os = "linux")]
use companion_ipc::*;
use companion_snapshot::*;

const IPC_TIMEOUT: Duration = Duration::from_millis(600);
const MAX_IPC_BYTES: usize = 1024 * 1024;
const MAX_ITEMS: usize = 256;
const MAX_TEXT_CHARS: usize = 512;
const MAX_ASSET_RESPONSE_BYTES: usize = 512 * 1024;
#[cfg(target_os = "linux")]
const MAX_EVENT_LINE_BYTES: usize = 1024;
#[cfg(target_os = "linux")]
const MAX_EVENT_BUFFER_BYTES: usize = 16 * 1024;
#[cfg(target_os = "linux")]
const MAX_EVENT_HISTORY: usize = 256;
#[cfg(target_os = "linux")]
const MAX_RECONCILE_ATTEMPTS: usize = 2;

static DESKTOP_REVISION: AtomicU64 = AtomicU64::new(0);
static DESKTOP_GENERATION: OnceLock<AtomicU64> = OnceLock::new();

/// Start slow display catalog work before the first viewer arrives.
#[cfg(target_os = "linux")]
pub(crate) fn prewarm_menu() {
    let _ = companion_menu::build();
}

pub(crate) type ActionAdmission = Box<dyn FnOnce() -> bool + Send>;

pub(crate) async fn handle_guarded(
    request: CompanionRequest,
    permissions: CompanionPermissions,
    host_policy: CompanionPermissions,
    input: InputInjector,
    runtime: Option<std::sync::Arc<crate::encoder_runtime::EncoderRuntime>>,
    admission: Option<ActionAdmission>,
) -> (CompanionResponse, InputInjector) {
    let request_id = request.request_id.clone();
    match tokio::task::spawn_blocking(move || {
        let mut input = input;
        if admission.is_some_and(|check| !check()) {
            return (
                CompanionResponse::rejected(&request.request_id, "desktop action was cancelled"),
                input,
            );
        }
        let response = handle_sync_with_runtime(
            &request,
            permissions,
            host_policy,
            &mut input,
            runtime.as_deref(),
        );
        (response, input)
    })
    .await
    {
        Ok(result) => result,
        Err(error) => worker_failure_response(request_id, error),
    }
}

fn worker_failure_response(
    request_id: String,
    error: impl std::fmt::Display,
) -> (CompanionResponse, InputInjector) {
    (
        CompanionResponse::failed(request_id, format!("companion worker failed: {error}")),
        InputInjector::failed(InputFailureReason::BackendStopped),
    )
}

/// Notification-content consent enforced at the transmission boundary
/// (per session): unless the requesting session subscribed (see
/// [`CompanionAction::subscribes_to_notification_content`]), titles,
/// summaries, and bodies never leave the host. Ids, app names, the
/// notification count, and `notifications_available` always flow, so an
/// unsubscribed or legacy client keeps a working indicator and inbox rows
/// without ever receiving content it did not consent to. Idempotent, so it
/// can be applied on fresh responses and replays alike.
pub(crate) fn strip_notification_content(snapshot: &mut DesktopCompanionSnapshot) {
    for notification in &mut snapshot.notifications {
        notification.summary.clear();
        notification.body.clear();
    }
}

#[cfg(test)]
fn handle_sync(
    request: &CompanionRequest,
    permissions: CompanionPermissions,
    host_policy: CompanionPermissions,
    input: &mut InputInjector,
) -> CompanionResponse {
    handle_sync_with_runtime(request, permissions, host_policy, input, None)
}

fn handle_sync_with_runtime(
    request: &CompanionRequest,
    permissions: CompanionPermissions,
    host_policy: CompanionPermissions,
    input: &mut InputInjector,
    runtime: Option<&crate::encoder_runtime::EncoderRuntime>,
) -> CompanionResponse {
    let kind = match authorize_with_runtime(request, permissions, host_policy, runtime.is_some()) {
        Ok(kind) => kind,
        Err(error) => return CompanionResponse::rejected(&request.request_id, error),
    };
    // Target-bound paste (the client named the focused window it keyed the
    // submission by): reconcile that destination against the LIVE focus
    // before any dispatch — and long before any clipboard mutation — so a
    // focus race can only ever be refused, never resolved by silently
    // delivering into whichever window gained focus. Runs AFTER authorize, so
    // an unpermissioned viewer never learns the focus. Legacy actions without
    // the field keep today's behavior (no destination binding).
    if kind == CompanionActionKind::PasteText
        && let Some(refusal) = paste_destination_refusal(
            request,
            current_focused_window_address().as_deref(),
            desktop_generation(),
        )
    {
        return refusal;
    }
    let result = match kind {
        CompanionActionKind::Snapshot
            if request.action.target.as_deref() == Some("cursor_presentation") =>
        {
            Ok(cursor_presentation_response(
                crate::remote_cursor::presentation(),
            ))
        }
        CompanionActionKind::Snapshot
            if request.action.target.as_deref() == Some("stream_performance") =>
        {
            performance_snapshot(runtime)
        }
        CompanionActionKind::Assets => {
            return match companion_assets::menu_batch(request.action.target.as_deref()) {
                Ok(batch) => CompanionResponse::with_assets(&request.request_id, batch),
                Err(error) => CompanionResponse::rejected(&request.request_id, error),
            };
        }
        CompanionActionKind::Snapshot => snapshot(),
        CompanionActionKind::PerformanceActivity => runtime
            .map_or_else(
                || crate::encoder_runtime::activity(request.action.target.as_deref().unwrap_or("")),
                |runtime| runtime.activity(request.action.target.as_deref().unwrap_or("")),
            )
            .and_then(|()| performance_snapshot(runtime)),
        CompanionActionKind::EncoderMode => runtime
            .map_or_else(
                || crate::encoder_runtime::request(request.action.target.as_deref().unwrap_or("")),
                |runtime| runtime.request(request.action.target.as_deref().unwrap_or("")),
            )
            .and_then(|()| performance_snapshot(runtime)),
        // The current capture pipeline is intentionally isolated from the
        // companion worker. Keep the request explicit and truthful until a
        // bounded visible-region capture seam is available.
        CompanionActionKind::FocusedPreview => focused_preview(request.action.target.as_deref()),
        CompanionActionKind::Video => Err("video is negotiated by the session layer".to_owned()),
        CompanionActionKind::Workspace => dispatch_workspace(request.action.target.as_deref()),
        CompanionActionKind::WorkspaceLayout
        | CompanionActionKind::MinimizeWindow
        | CompanionActionKind::RestoreWindow
        | CompanionActionKind::MoveFloatingWindow => {
            dispatch_desktop_mode(kind, request.action.target.as_deref())
        }
        CompanionActionKind::FocusWindow => dispatch_focus_window(request.action.target.as_deref()),
        CompanionActionKind::MoveWindowToWorkspace => {
            dispatch_move_window(request.action.target.as_deref())
        }
        CompanionActionKind::ReorderWindow => {
            dispatch_reorder_window(request.action.target.as_deref())
        }
        CompanionActionKind::ResizeWindow => {
            dispatch_resize_window(request.action.target.as_deref())
        }
        CompanionActionKind::FullscreenWindow => {
            dispatch_window_state(request.action.target.as_deref(), "fullscreen")
        }
        CompanionActionKind::FloatingWindow => {
            dispatch_window_state(request.action.target.as_deref(), "floating")
        }
        CompanionActionKind::CloseWindow => {
            dispatch_window_state(request.action.target.as_deref(), "close")
        }
        CompanionActionKind::PasteText => dispatch_paste_text(request.action.target.as_deref()),
        CompanionActionKind::RemoteKey => {
            dispatch_remote_key(request.action.target.as_deref(), input)
        }
        CompanionActionKind::Shortcut => dispatch_shortcut(request.action.target.as_deref()),
        CompanionActionKind::FocusLeft
        | CompanionActionKind::FocusRight
        | CompanionActionKind::FocusUp
        | CompanionActionKind::FocusDown
        | CompanionActionKind::WorkspaceNext
        | CompanionActionKind::WorkspacePrevious
        | CompanionActionKind::Fullscreen
        | CompanionActionKind::Floating
        | CompanionActionKind::Menu
        | CompanionActionKind::ThemeMenu
        | CompanionActionKind::SystemMenu
        | CompanionActionKind::Scratchpad => dispatch_semantic(request.action.action_type.as_str()),
        CompanionActionKind::Theme => dispatch_theme(
            request.action.target.as_deref(),
            request.action.action_id.as_deref(),
        ),
        CompanionActionKind::MenuAction => dispatch_menu_action(
            request.action.target.as_deref(),
            request.action.action_id.as_deref(),
        ),
        CompanionActionKind::VirtualDisplay => {
            dispatch_virtual_display(request.action.target.as_deref())
        }
        CompanionActionKind::VirtualDisplayOff => dispatch_virtual_display_off(),
        CompanionActionKind::AppMode => dispatch_app_mode(request.action.target.as_deref()),
        CompanionActionKind::Unknown => Err("unsupported companion action".to_owned()),
    };
    let result = result.map(|mut snapshot| {
        if let Some(runtime) = runtime {
            snapshot.stream_performance = Some(runtime.snapshot());
        }
        snapshot
    });
    match result {
        Ok(snapshot) => {
            let outcome = semantic_action_outcome(kind, &snapshot);
            CompanionResponse::with_snapshot(request.request_id.clone(), snapshot, outcome)
        }
        Err(error) => CompanionResponse::failed(&request.request_id, error),
    }
}

fn semantic_action_outcome(
    kind: CompanionActionKind,
    snapshot: &DesktopCompanionSnapshot,
) -> Option<CompanionActionOutcome> {
    match kind {
        CompanionActionKind::Snapshot
        | CompanionActionKind::Assets
        | CompanionActionKind::FocusedPreview
        | CompanionActionKind::Video => None,
        _ if snapshot
            .operation
            .as_ref()
            .is_some_and(|operation| operation.status == "running") =>
        {
            Some(CompanionActionOutcome::Running)
        }
        _ => Some(CompanionActionOutcome::Accepted),
    }
}

#[cfg(test)]
#[path = "companion_tests.rs"]
mod tests;
