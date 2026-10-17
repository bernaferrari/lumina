//! Semantic companion controls for Hyprland/Omarchy hosts.
//!
//! The module is intentionally independent of the network/control loop.  The
//! caller authenticates the request and supplies the existing scoped
use lumina_core::companion::{
    validate_paste_destination, CompanionActionKind, CompanionActionOutcome, CompanionCapability,
    CompanionPermission, CompanionRequest, CompanionResponse, CompanionShortcut, CompanionTheme,
    DesktopCompanionSnapshot,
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
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::OnceLock;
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

#[cfg(target_os = "linux")]
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum CompositorEventKind {
    Focus,
    Workspace,
    Window,
    Output,
    Configuration,
    Other,
}

#[cfg(target_os = "linux")]
impl CompositorEventKind {
    fn parse(line: &[u8]) -> Self {
        let Ok(line) = std::str::from_utf8(line) else {
            return Self::Other;
        };
        let name = line.split_once(">>").map(|(name, _)| name).unwrap_or(line);
        match name {
            "activewindow" | "activewindowv2" | "focusedmon" => Self::Focus,
            "workspace" | "workspacev2" | "moveworkspace" | "moveworkspacev2"
            | "createworkspace" | "destroyworkspace" | "renameworkspace" => Self::Workspace,
            "openwindow" | "openwindowv2" | "closewindow" | "closewindowv2" | "movewindow"
            | "movewindowv2" | "windowtitle" | "urgent" | "changefloatingmode" | "fullscreen"
            | "fullscreenstate" | "minimize" | "pin" => Self::Window,
            "monitoradded"
            | "monitoraddedv2"
            | "monitorremoved"
            | "monitorremovedv2"
            | "configreloaded"
            | "forcerendererreload" => Self::Output,
            "activelayout" | "submap" => Self::Configuration,
            _ => Self::Other,
        }
    }

    fn requires_reconcile(self) -> bool {
        !matches!(self, Self::Other)
    }
}

#[cfg(target_os = "linux")]
#[derive(Default)]
struct EventDrain {
    relevant: bool,
    overflowed: bool,
    disconnected: bool,
}

#[cfg(target_os = "linux")]
struct EventSubscription {
    stream: UnixStream,
    partial: Vec<u8>,
    history: VecDeque<CompositorEventKind>,
}

#[cfg(target_os = "linux")]
impl EventSubscription {
    fn connect() -> Option<Self> {
        let path = ipc_event_socket().ok()?;
        let stream = UnixStream::connect(path).ok()?;
        stream.set_nonblocking(true).ok()?;
        Some(Self {
            stream,
            partial: Vec::new(),
            history: VecDeque::with_capacity(MAX_EVENT_HISTORY),
        })
    }

    fn drain(&mut self) -> EventDrain {
        let mut result = EventDrain::default();
        let mut bytes = [0u8; 4096];
        loop {
            match self.stream.read(&mut bytes) {
                Ok(0) => {
                    result.disconnected = true;
                    break;
                }
                Ok(read) => {
                    self.partial.extend_from_slice(&bytes[..read]);
                    if self.partial.len() > MAX_EVENT_BUFFER_BYTES {
                        self.partial.clear();
                        result.overflowed = true;
                    }
                }
                Err(error) if error.kind() == ErrorKind::WouldBlock => break,
                Err(_) => {
                    result.disconnected = true;
                    break;
                }
            }
        }

        while let Some(newline) = self.partial.iter().position(|byte| *byte == b'\n') {
            let line = self.partial.drain(..=newline).collect::<Vec<_>>();
            let line = line.strip_suffix(b"\n").unwrap_or(&line);
            let line = line.strip_suffix(b"\r").unwrap_or(line);
            if line.len() > MAX_EVENT_LINE_BYTES {
                result.overflowed = true;
                continue;
            }
            let kind = CompositorEventKind::parse(line);
            result.relevant |= kind.requires_reconcile();
            if self.history.len() >= MAX_EVENT_HISTORY {
                self.history.pop_front();
                result.overflowed = true;
            }
            self.history.push_back(kind);
        }
        if self.partial.len() > MAX_EVENT_LINE_BYTES {
            self.partial.clear();
            result.overflowed = true;
        }
        result
    }
}

#[cfg(target_os = "linux")]
struct DesktopSync {
    subscription: Option<EventSubscription>,
    last_fingerprint: Option<u64>,
}

#[cfg(target_os = "linux")]
impl DesktopSync {
    fn new() -> Self {
        Self {
            subscription: None,
            last_fingerprint: None,
        }
    }

    /// Connect before any authoritative query. If the event socket is not
    /// available, snapshots continue through the bounded low-frequency
    /// reconciliation path rather than claiming event support.
    fn begin_snapshot(&mut self) {
        if self.subscription.is_none() {
            self.subscription = EventSubscription::connect();
        }
        let disconnected = self
            .subscription
            .as_mut()
            .map(|subscription| subscription.drain().disconnected)
            .unwrap_or(false);
        if disconnected {
            self.reset_generation();
        }
    }

    fn drain_pending_events(&mut self) -> bool {
        let Some(drain) = self.subscription.as_mut().map(EventSubscription::drain) else {
            return false;
        };
        if drain.disconnected {
            self.reset_generation();
        }
        drain.relevant || drain.overflowed || drain.disconnected
    }

    fn reset_generation(&mut self) {
        self.subscription = None;
        self.last_fingerprint = None;
        advance_desktop_generation();
    }

    fn changed_during_snapshot(&mut self) -> bool {
        self.drain_pending_events()
    }

    fn commit_fingerprint(&mut self, fingerprint: u64) -> u64 {
        if self.last_fingerprint != Some(fingerprint) {
            self.last_fingerprint = Some(fingerprint);
            next_desktop_revision();
        }
        DESKTOP_REVISION.load(Ordering::Acquire)
    }
}

#[cfg(target_os = "linux")]
fn desktop_sync() -> &'static Mutex<DesktopSync> {
    static SYNC: OnceLock<Mutex<DesktopSync>> = OnceLock::new();
    SYNC.get_or_init(|| Mutex::new(DesktopSync::new()))
}

/// The companion permission profile is deliberately narrower than the host's
/// complete control profile. A request must pass both this scope check and
/// the live capability check below before any compositor or shell operation.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct CompanionPermissions {
    pub view: bool,
    pub input: bool,
    pub clipboard: bool,
    pub files: bool,
    pub app_launch: bool,
    pub theme: bool,
    pub system: bool,
    pub admin: bool,
}

impl CompanionPermissions {
    /// Minimal permission fixture. Production sessions use `from_scopes`,
    /// which starts newly privileged permissions disabled.
    #[cfg(test)]
    pub(crate) const fn new(input: bool, clipboard: bool) -> Self {
        Self {
            view: true,
            input,
            clipboard,
            files: false,
            app_launch: false,
            theme: false,
            system: false,
            admin: false,
        }
    }

    // This adapter spells out the independent permission bits from the wire contract.
    #[allow(clippy::too_many_arguments)]
    pub(crate) const fn from_scopes(
        view: bool,
        input: bool,
        clipboard: bool,
        files: bool,
        app_launch: bool,
        theme: bool,
        system: bool,
        admin: bool,
    ) -> Self {
        Self {
            view,
            input,
            clipboard,
            files,
            app_launch,
            theme,
            system,
            admin,
        }
    }
}

/// Start slow display catalog work before the first viewer arrives.
#[cfg(target_os = "linux")]
pub(crate) fn prewarm_menu() {
    let _ = companion_menu::build();
}

/// Handle one semantic request without blocking Tokio's reactor.
pub(crate) async fn handle(
    request: CompanionRequest,
    permissions: CompanionPermissions,
    host_policy: CompanionPermissions,
    input: InputInjector,
    runtime: Option<std::sync::Arc<crate::encoder_runtime::EncoderRuntime>>,
) -> (CompanionResponse, InputInjector) {
    let request_id = request.request_id.clone();
    match tokio::task::spawn_blocking(move || {
        let mut input = input;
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
    if kind == CompanionActionKind::PasteText {
        if let Some(refusal) = paste_destination_refusal(
            request,
            current_focused_window_address().as_deref(),
            desktop_generation(),
        ) {
            return refusal;
        }
    }
    let result = match kind {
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
        CompanionActionKind::Theme => dispatch_theme(request.action.target.as_deref()),
        CompanionActionKind::MenuAction => dispatch_menu_action(request.action.target.as_deref()),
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

fn authorize_with_runtime(
    request: &CompanionRequest,
    permissions: CompanionPermissions,
    host_policy: CompanionPermissions,
    viewer_runtime: bool,
) -> Result<CompanionActionKind, String> {
    request.correlation_id()?;
    let kind = request.action.kind();
    if kind == CompanionActionKind::Unknown {
        return Err("unsupported companion action".to_owned());
    }

    let permission = required_permission(request, kind);
    match permission {
        CompanionPermission::None => {}
        CompanionPermission::View => {
            if !permissions.view {
                return Err(permission_denial_message("viewing", host_policy.view));
            }
        }
        CompanionPermission::Input => {
            if !permissions.input {
                return Err("companion actions are disabled".to_owned());
            }
        }
        CompanionPermission::Clipboard => {
            if !permissions.clipboard {
                return Err(permission_denial_message(
                    "clipboard",
                    host_policy.clipboard,
                ));
            }
        }
        CompanionPermission::InputAndClipboard => {
            if !permissions.input {
                return Err("companion actions are disabled".to_owned());
            }
            if !permissions.clipboard {
                return Err(permission_denial_message(
                    "clipboard",
                    host_policy.clipboard,
                ));
            }
        }
        CompanionPermission::Files => {
            if !permissions.files {
                return Err(permission_denial_message("file", host_policy.files));
            }
        }
        CompanionPermission::AppLaunch => {
            if !permissions.app_launch {
                return Err(permission_denial_message(
                    "app-launch",
                    host_policy.app_launch,
                ));
            }
        }
        CompanionPermission::Theme => {
            if !permissions.theme {
                return Err(permission_denial_message("theme", host_policy.theme));
            }
        }
        CompanionPermission::System => {
            if !permissions.system {
                return Err(permission_denial_message("system", host_policy.system));
            }
        }
        CompanionPermission::Admin => {
            if !permissions.admin {
                return Err(permission_denial_message(
                    "administration",
                    host_policy.admin,
                ));
            }
        }
    }

    validate_snapshot_token(&request.action)?;
    let capability = request.action.policy().capability;
    if capability != CompanionCapability::StreamPerformance || !viewer_runtime {
        check_live_capability(kind, capability)?;
    }
    Ok(kind)
}

/// Distinguishes WHY a companion permission is missing: the operator disabled
/// it on this computer (enable it in the host's sharing setup), versus the
/// pairing grant for this device not including it (re-pair or extend grants).
/// Both end with the shared `permission is disabled`-family suffixes the
/// client maps on; only the recovery instructions differ.
fn permission_denial_message(capability: &str, host_allows: bool) -> String {
    if host_allows {
        format!("companion {capability} permission is not granted to this device")
    } else {
        format!("companion {capability} permission is disabled on this computer")
    }
}

fn required_permission(
    request: &CompanionRequest,
    kind: CompanionActionKind,
) -> CompanionPermission {
    if kind != CompanionActionKind::MenuAction {
        return request.action.policy().permission;
    }

    // Menu actions are a host-owned catalog, not a client-provided command.
    // Installed-app rows receive the narrow app-launch scope; every other
    // menu command is treated as administration until it has an explicit,
    // independently classified policy.
    #[cfg(target_os = "linux")]
    if request
        .action
        .target
        .as_deref()
        .and_then(companion_menu::menu_app_launch_target)
        .is_some()
    {
        return CompanionPermission::AppLaunch;
    }
    CompanionPermission::Admin
}

fn validate_snapshot_token(action: &lumina_core::companion::CompanionAction) -> Result<(), String> {
    let Some(expected_generation) = action.generation else {
        if action.revision.is_some() {
            return Err("desktop state token is incomplete".to_owned());
        }
        return Ok(());
    };
    if expected_generation != desktop_generation() {
        return Err("desktop state is stale; host generation changed".to_owned());
    }
    #[cfg(target_os = "linux")]
    {
        let mut sync = desktop_sync().lock();
        if sync.drain_pending_events() {
            // Invalidate the action before it reaches the compositor. The
            // next snapshot will authoritatively reconcile the event stream.
            next_desktop_revision();
            return Err("desktop state is stale; refresh the companion snapshot".to_owned());
        }
    }
    if let Some(expected_revision) = action.revision {
        let current_revision = DESKTOP_REVISION.load(Ordering::Acquire);
        if expected_revision != current_revision {
            return Err("desktop state is stale; refresh the companion snapshot".to_owned());
        }
    }
    Ok(())
}

fn check_live_capability(
    _kind: CompanionActionKind,
    capability: CompanionCapability,
) -> Result<(), String> {
    match capability {
        CompanionCapability::StreamPerformance => {
            if crate::encoder_runtime::snapshot().is_none() {
                return Err("encoder comparison is unavailable on this host".into());
            }
        }
        CompanionCapability::FocusedPreview => {
            #[cfg(target_os = "linux")]
            if !Path::new("/usr/bin/grim").is_file() {
                return Err("focused preview capability is unavailable".to_owned());
            }
            #[cfg(not(target_os = "linux"))]
            return Err("focused preview capability is unavailable".to_owned());
        }
        CompanionCapability::PasteText => {
            #[cfg(target_os = "linux")]
            {
                let version = ipc_json("version")?;
                let active = ipc_json("activewindow").ok();
                let clients = ipc_json("clients")?;
                if !companion_remote::available(&version, active.as_ref(), &clients) {
                    return Err(
                        "companion capability requires a focused native Wayland app".to_owned()
                    );
                }
                if !Path::new("/usr/bin/wl-copy").is_file() {
                    return Err("paste text capability is unavailable".to_owned());
                }
            }
            #[cfg(not(target_os = "linux"))]
            return Err("Hyprland companion capability is unavailable".to_owned());
        }
        CompanionCapability::RemoteNavigation => {
            #[cfg(target_os = "linux")]
            {
                let version = ipc_json("version")?;
                let active = ipc_json("activewindow").ok();
                let clients = ipc_json("clients")?;
                if !companion_remote::available(&version, active.as_ref(), &clients)
                    && !input_injection::InputInjector::remote_navigation_available()
                {
                    return Err(
                        "remote navigation requires a supported native Wayland app or acknowledged Linux uinput readiness".to_owned(),
                    );
                }
            }
            #[cfg(not(target_os = "linux"))]
            return Err("Hyprland companion capability is unavailable".to_owned());
        }
        CompanionCapability::WindowArrangement => {
            #[cfg(target_os = "linux")]
            {
                let version = ipc_json("version")?;
                if companion_remote::uses_lua(&version).is_none() {
                    return Err("window arrangement dispatchers are unavailable".to_owned());
                }
            }
            #[cfg(not(target_os = "linux"))]
            return Err("Hyprland companion capability is unavailable".to_owned());
        }
        CompanionCapability::WindowState => {
            #[cfg(target_os = "linux")]
            {
                let version = ipc_json("version")?;
                if companion_remote::uses_lua(&version).is_none() {
                    return Err("window state dispatchers are unavailable".to_owned());
                }
            }
            #[cfg(not(target_os = "linux"))]
            return Err("Hyprland companion capability is unavailable".to_owned());
        }
        _ => {}
    }
    Ok(())
}

fn desktop_generation() -> u64 {
    DESKTOP_GENERATION
        .get_or_init(|| AtomicU64::new(initial_desktop_generation()))
        .load(Ordering::Acquire)
}

fn initial_desktop_generation() -> u64 {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|value| value.as_nanos() as u64)
        .unwrap_or(1);
    let pid = u64::from(std::process::id());
    let generation = nanos ^ pid.rotate_left(17);
    if generation == 0 {
        1
    } else {
        generation
    }
}

fn advance_desktop_generation() -> u64 {
    let generation = DESKTOP_GENERATION
        .get_or_init(|| AtomicU64::new(initial_desktop_generation()))
        .try_update(Ordering::AcqRel, Ordering::Acquire, |current| {
            Some(current.saturating_add(1).max(1))
        })
        .unwrap_or_else(|current| current.saturating_add(1).max(1));
    DESKTOP_REVISION.store(0, Ordering::Release);
    generation
}

#[cfg(target_os = "linux")]
fn next_desktop_revision() -> u64 {
    DESKTOP_REVISION
        .try_update(Ordering::AcqRel, Ordering::Acquire, |current| {
            Some(current.saturating_add(1))
        })
        .unwrap_or(u64::MAX)
}

/// Runtime counters must not wait for compositor IPC, menus or icon loading.
/// This partial response is never a replacement for the client's desktop cache.
fn performance_snapshot(
    runtime: Option<&crate::encoder_runtime::EncoderRuntime>,
) -> Result<DesktopCompanionSnapshot, String> {
    let report = runtime
        .map(crate::encoder_runtime::EncoderRuntime::snapshot)
        .or_else(crate::encoder_runtime::snapshot)
        .ok_or("encoder comparison is unavailable on this host")?;
    Ok(performance_response(report))
}

fn performance_response(
    report: lumina_core::companion::StreamPerformanceSnapshot,
) -> DesktopCompanionSnapshot {
    DesktopCompanionSnapshot {
        catalog_revision: None,
        catalog_unchanged: false,
        menu_loading: false,
        stream_performance: Some(report),
        schema: 1,
        supported: true,
        message: None,
        theme: None,
        workspaces: Vec::new(),
        windows: Vec::new(),
        shortcuts: Vec::new(),
        keybinds: Vec::new(),
        virtual_display: None,
        locked: false,
        notifications: Vec::new(),
        notifications_available: false,
        menu: Vec::new(),
        operation: None,
        capabilities: Vec::new(),
        video_enabled: false,
        focused_preview: None,
        workspace_viewport: None,
        generation: 0,
        revision: 0,
    }
}

fn snapshot() -> Result<DesktopCompanionSnapshot, String> {
    #[cfg(target_os = "linux")]
    {
        let mut sync = desktop_sync().lock();
        for attempt in 0..MAX_RECONCILE_ATTEMPTS {
            // The subscription is established before the first query in the
            // authoritative assembly. Events seen after the query cause a
            // bounded retry; persistent churn becomes an explicit resync
            // error instead of an unbounded polling/backlog loop.
            sync.begin_snapshot();
            let mut snapshot = snapshot_authoritative()?;
            if sync.changed_during_snapshot() {
                if attempt + 1 < MAX_RECONCILE_ATTEMPTS {
                    continue;
                }
                return Err("desktop state changed during snapshot; resync required".to_owned());
            }
            snapshot.generation = desktop_generation();
            snapshot.revision = sync.commit_fingerprint(snapshot_fingerprint(&snapshot));
            snapshot
                .project_catalog(None)
                .map_err(|error| error.to_string())?;
            return Ok(snapshot);
        }
        unreachable!("bounded snapshot reconciliation always returns")
    }
    #[cfg(not(target_os = "linux"))]
    {
        snapshot_authoritative()
    }
}

fn snapshot_fingerprint(snapshot: &DesktopCompanionSnapshot) -> u64 {
    let mut hash = 0xcbf29ce484222325u64;
    // Generation/revision are deliberately excluded: the fingerprint is the
    // desktop state that determines whether a new revision is warranted.
    if let Ok(bytes) = serde_json::to_vec(&(
        &snapshot.theme,
        &snapshot.workspaces,
        &snapshot.windows,
        &snapshot.shortcuts,
        &snapshot.menu,
        &snapshot.operation,
        &snapshot.capabilities,
        &snapshot.workspace_viewport,
    )) {
        for byte in bytes {
            hash ^= u64::from(byte);
            hash = hash.wrapping_mul(0x100000001b3);
        }
    }
    hash
}

fn snapshot_authoritative() -> Result<DesktopCompanionSnapshot, String> {
    #[cfg(target_os = "linux")]
    {
        let workspaces = ipc_json("workspaces")?;
        let clients = ipc_json("clients")?;
        let active_workspace = ipc_json("activeworkspace").ok();
        let active_window = ipc_json("activewindow").ok();
        let binds = ipc_json("binds").unwrap_or(Value::Array(Vec::new()));
        // Reuse fresh reads within this one reconciled snapshot. Repeating
        // compositor roundtrips costs time and can disagree during hotplug.
        let version = ipc_json("version").ok();
        let monitors = ipc_json("monitors").ok();
        let active_id = active_workspace
            .as_ref()
            .and_then(|v| v.get("id"))
            .and_then(as_i32);
        let focused_address = active_window
            .as_ref()
            .and_then(|v| v.get("address"))
            .and_then(as_string);

        let mut capabilities = vec![
            "video_intent".to_owned(),
            "move_window_to_workspace".to_owned(),
            "conditional_window_move".to_owned(),
            "app_icons".to_owned(),
        ];
        #[cfg(target_os = "linux")]
        if Path::new("/usr/bin/grim").is_file() {
            capabilities.push("focused_preview".to_owned());
        }
        if version.as_ref().is_some_and(|version| {
            companion_remote::advertised(
                version,
                active_window.as_ref(),
                &clients,
                input_injection::InputInjector::remote_navigation_available(),
            )
        }) {
            capabilities.push("remote_navigation".to_owned());
            if Path::new("/usr/bin/wl-copy").is_file() {
                capabilities.push("paste_text".to_owned());
            }
        }
        if version
            .as_ref()
            .is_some_and(|version| companion_remote::uses_lua(version).is_some())
        {
            capabilities.push("reorder_window".to_owned());
            capabilities.push("resize_window".to_owned());
            capabilities.push("window_state".to_owned());
            capabilities.push("close_window".to_owned());
        }
        let mut asset_budget = MAX_ASSET_RESPONSE_BYTES;
        let windows = clients
            .as_array()
            .into_iter()
            .flatten()
            .take(MAX_ITEMS)
            .map(|window| {
                let geometry = companion_overview::window_geometry(window);
                let app_name = window
                    .get("class")
                    .and_then(as_string)
                    .map(|value| bounded_string(&value))
                    .unwrap_or_else(|| bounded_value_string(window, "initialClass"));
                let icon = companion_assets::window_icon(&app_name).and_then(|asset| {
                    let bytes = asset.data_base64.len();
                    (bytes <= asset_budget).then(|| {
                        asset_budget = asset_budget.saturating_sub(bytes);
                        asset
                    })
                });
                CompanionWindow {
                    address: bounded_value_string(window, "address"),
                    title: bounded_value_string(window, "title"),
                    app: app_name.clone(),
                    workspace_id: window
                        .get("workspace")
                        .and_then(|v| v.get("id"))
                        .and_then(as_i32)
                        .unwrap_or(-1),
                    focused: window.get("address").and_then(as_string).as_deref()
                        == focused_address.as_deref(),
                    x: geometry.map(|g| g.0),
                    y: geometry.map(|g| g.1),
                    width: geometry.map(|g| g.2),
                    height: geometry.map(|g| g.3),
                    floating: window
                        .get("floating")
                        .and_then(Value::as_bool)
                        .unwrap_or(false),
                    icon,
                }
            })
            .collect::<Vec<_>>();

        let workspaces = workspaces
            .as_array()
            .into_iter()
            .flatten()
            .take(MAX_ITEMS)
            .map(|workspace| {
                let id = workspace.get("id").and_then(as_i32).unwrap_or(-1);
                CompanionWorkspace {
                    id,
                    name: bounded_value_string(workspace, "name"),
                    active: active_id == Some(id),
                    windows: workspace
                        .get("windows")
                        .and_then(|v| v.as_u64())
                        .unwrap_or(0) as u32,
                }
            })
            .collect::<Vec<_>>();
        let workspaces = companion_workspaces::merge_declared_slots(
            workspaces,
            &companion_workspaces::declared_ids(),
            active_id,
        );
        // An unreadable notification daemon is reported as provider-unavailable,
        // never as a silently quiet desktop (RVW-W).
        let (notifications, notifications_available) = match read_notifications() {
            Some(list) => (list, true),
            None => (Vec::new(), false),
        };

        let menu = companion_menu::build();
        Ok(DesktopCompanionSnapshot {
            catalog_revision: None,
            catalog_unchanged: false,
            menu_loading: menu.loading,
            stream_performance: crate::encoder_runtime::snapshot(),
            schema: 1,
            supported: true,
            message: None,
            theme: read_theme(),
            workspaces,
            workspace_viewport: monitors
                .as_ref()
                .and_then(|monitors| companion_viewport::from_monitors(monitors, active_id)),
            windows,
            shortcuts: semantic_shortcuts()
                .into_iter()
                .chain(parse_safe_shortcuts(&binds))
                .take(MAX_ITEMS)
                .collect(),
            keybinds: parse_keybinds(&binds),
            virtual_display: monitors.as_ref().and_then(find_virtual_display),
            locked: lock_screen_active(),
            notifications,
            notifications_available,
            menu: menu.rows,
            operation: companion_operation::current(),
            capabilities,
            video_enabled: false,
            focused_preview: Some(lumina_core::companion::CompanionPreview {
                status: "unsupported".into(),
                window_address: None,
                asset: None,
            }),
            generation: 0,
            revision: 0,
        })
    }
    #[cfg(not(target_os = "linux"))]
    {
        Err("Hyprland companion is only supported on Linux".to_owned())
    }
}

#[cfg(target_os = "linux")]
fn focused_preview(target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    let before = ipc_json("activewindow").ok();
    let address = before
        .as_ref()
        .and_then(|value| value.get("address"))
        .and_then(Value::as_str);
    if target != address {
        return Err("focused preview target is stale or unavailable".into());
    }
    let monitors = ipc_json("monitors").ok();
    let mut preview = companion_assets::focused_preview(before.as_ref(), monitors.as_ref());
    let after = ipc_json("activewindow").ok();
    if preview.status == "ready" && !companion_assets::same_window(before.as_ref(), after.as_ref())
    {
        preview.status = "empty".into();
        preview.asset = None;
    }
    let mut snapshot = snapshot()?;
    snapshot.focused_preview = Some(preview);
    Ok(snapshot)
}

#[cfg(not(target_os = "linux"))]
fn focused_preview(_target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    Err("focused preview is only supported on Linux".into())
}

#[cfg(target_os = "linux")]
fn dispatch_workspace(target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    let target = parse_workspace_target(target)?;
    let workspaces = ipc_json("workspaces")?;
    if !companion_workspaces::is_declared_or_live(target, &workspaces) {
        return Err("workspace target is stale or unavailable".to_owned());
    }
    dispatch_workspace_command(target)?;
    snapshot()
}

#[cfg(not(target_os = "linux"))]
fn dispatch_workspace(_target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
fn dispatch_focus_window(target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    let target = validate_target(target)?;
    let current = ipc_json("clients")?;
    let present = current.as_array().into_iter().flatten().any(|window| {
        window.get("address").and_then(as_string).as_deref() == Some(target.as_str())
    });
    if !present {
        return Err("window target is stale or unavailable".to_owned());
    }
    dispatch_focus_window_command(&target)?;
    snapshot()
}

#[cfg(not(target_os = "linux"))]
fn dispatch_focus_window(_target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
fn dispatch_move_window(target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    let target = companion_overview::MoveWindowTarget::parse(target)?;
    // Never act on the phone's cached overview without rechecking live state.
    let clients = ipc_json("clients")?;
    let mut workspaces = ipc_json("workspaces")?;
    // The bar advertises empty slots before Hyprland creates them.
    if let Some(items) = workspaces.as_array_mut() {
        for id in companion_workspaces::declared_ids() {
            if !items
                .iter()
                .any(|item| item.get("id").and_then(as_i32) == Some(id))
            {
                items.push(serde_json::json!({ "id": id }));
            }
        }
    }
    target.validate_current(&clients, &workspaces)?;
    let (legacy, lua) = target.commands();
    dispatch_legacy_or_lua(&legacy, &lua)?;
    snapshot()
}

#[cfg(not(target_os = "linux"))]
fn dispatch_move_window(_target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
fn dispatch_reorder_window(target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    let target = companion_overview::ReorderWindowTarget::parse(target)?;
    let clients = ipc_json("clients")?;
    let active_workspace = ipc_json("activeworkspace")?;
    // Re-read both addresses and the active workspace immediately before the
    // compositor operation; the phone's overview is only a rendering hint.
    target.validate_current(&clients, &active_workspace)?;
    dispatch_focus_window_command(target.source())?;
    let (legacy, lua) = target.commands();
    dispatch_legacy_or_lua(&legacy, &lua)?;
    snapshot()
}

#[cfg(not(target_os = "linux"))]
fn dispatch_reorder_window(_target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
fn dispatch_resize_window(target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    let target = companion_overview::ResizeWindowTarget::parse(target)?;
    let clients = ipc_json("clients")?;
    let active_workspace = ipc_json("activeworkspace")?;
    target.validate_current(&clients, &active_workspace)?;
    let (legacy, lua) = target.commands();
    dispatch_legacy_or_lua(&legacy, &lua)?;
    snapshot()
}

#[cfg(not(target_os = "linux"))]
fn dispatch_resize_window(_target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
fn dispatch_window_state(
    target: Option<&str>,
    state: &str,
) -> Result<DesktopCompanionSnapshot, String> {
    let clients = ipc_json("clients")?;
    let active_workspace = ipc_json("activeworkspace")?;
    let address = companion_overview::validate_current_window(target, &clients, &active_workspace)?;
    dispatch_focus_window_command(&address)?;
    let (legacy, lua) = match state {
        "fullscreen" => (
            "dispatch fullscreen".to_owned(),
            lua_window_fullscreen_command(&address),
        ),
        "floating" => (
            "dispatch togglefloating".to_owned(),
            lua_window_floating_command(&address),
        ),
        // The address is the one just validated against the live client list.
        "close" => (
            format!("dispatch closewindow address:{address}"),
            format!(r##"dispatch hl.dsp.window.close({{ window = "address:{address}" }})"##),
        ),
        _ => return Err("unsupported window state action".to_owned()),
    };
    dispatch_legacy_or_lua(&legacy, &lua)?;
    snapshot()
}

#[cfg(not(target_os = "linux"))]
fn dispatch_window_state(
    _target: Option<&str>,
    _state: &str,
) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
fn dispatch_paste_text(target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    let text = companion_text::validate(target)?;
    let version = ipc_json("version")?;
    let active = ipc_json("activewindow")?;
    let clients = ipc_json("clients")?;
    if !companion_remote::available(&version, Some(&active), &clients) {
        return Err(
            "Paste requires a focused native Wayland app and supported Hyprland version".into(),
        );
    }
    let lua = companion_remote::uses_lua(&version).ok_or("Paste is unavailable")?;
    companion_text::copy(text)?;
    ipc_command(companion_text::command(lua))?;
    snapshot()
}

#[cfg(not(target_os = "linux"))]
fn dispatch_paste_text(_target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    Err("Wayland clipboard paste is only available on Linux".into())
}

/// The live focused-window address, when the compositor answers. Feeds the
/// target-bound paste check in [`handle_sync`].
#[cfg(target_os = "linux")]
fn current_focused_window_address() -> Option<String> {
    ipc_json("activewindow")
        .ok()
        .and_then(|value| value.get("address").and_then(as_string))
}

/// The typed stale-destination refusal for a target-bound paste whose
/// expected destination no longer matches the live focus, or `None` when the
/// paste may proceed (or carried no destination binding at all). [current]
/// is the live focused-window address; `None` means the compositor could not
/// confirm any focus, which is itself an unconfirmable destination.
fn paste_destination_refusal(
    request: &CompanionRequest,
    current: Option<&str>,
    generation: u64,
) -> Option<CompanionResponse> {
    let expected = request.action.expected_target.as_deref()?;
    validate_paste_destination(
        expected,
        request.action.expected_target_generation,
        current,
        generation,
    )
    .err()
    .map(|stale| {
        CompanionResponse::stale_destination(
            request.request_id.clone(),
            stale.current_target,
            stale.current_generation,
        )
    })
}

/// The non-Linux host cannot confirm any focus; target-bound pastes are
/// unavailable there anyway and authorize refuses them first.
#[cfg(not(target_os = "linux"))]
fn current_focused_window_address() -> Option<String> {
    None
}

#[cfg(target_os = "linux")]
fn dispatch_remote_key(
    target: Option<&str>,
    input: &mut InputInjector,
) -> Result<DesktopCompanionSnapshot, String> {
    // Validate the complete input vocabulary before any compositor access.
    companion_remote::key_name(target)?;
    let version = ipc_json("version")?;
    let active = ipc_json("activewindow")?;
    let clients = ipc_json("clients")?;
    if companion_remote::available(&version, Some(&active), &clients) {
        let lua = companion_remote::uses_lua(&version).ok_or("remote navigation is unavailable")?;
        ipc_command(&companion_remote::command(target, lua)?)?;
    } else {
        if !input_injection::InputInjector::remote_navigation_available() {
            return Err(
                "remote navigation requires a focused native Wayland app or acknowledged Linux uinput readiness".to_owned(),
            );
        }
        let key = target.ok_or_else(|| "unsupported remote navigation key".to_owned())?;
        match input.inject_remote_navigation_key(key) {
            InputStatus::Accepted => {}
            status => {
                return Err(status
                    .user_message()
                    .unwrap_or("remote navigation input was not acknowledged")
                    .to_owned());
            }
        }
    }
    snapshot()
}

#[cfg(not(target_os = "linux"))]
fn dispatch_remote_key(
    target: Option<&str>,
    _input: &mut InputInjector,
) -> Result<DesktopCompanionSnapshot, String> {
    companion_remote::key_name(target)?;
    Err("Hyprland remote navigation is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
fn dispatch_shortcut(target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    let target = target.ok_or_else(|| "action target is required".to_owned())?;
    if let Some(semantic) = target.strip_prefix("semantic:") {
        return dispatch_semantic(semantic);
    }
    if !target.starts_with("bind-") || target.len() > 32 {
        return Err("invalid shortcut target".to_owned());
    }
    let binds = ipc_json("binds")?;
    let bind = binds
        .as_array()
        .into_iter()
        .flatten()
        .take(MAX_ITEMS)
        .find(|bind| shortcut_id(bind) == target)
        .ok_or_else(|| "shortcut target is stale or unavailable".to_owned())?;
    let dispatcher = bind
        .get("dispatcher")
        .and_then(as_string)
        .ok_or_else(|| "shortcut dispatcher is unavailable".to_owned())?;
    let argument = bind.get("arg").and_then(as_string).unwrap_or_default();
    dispatch_safe_bind(dispatcher.as_str(), &argument)?;
    snapshot()
}

#[cfg(not(target_os = "linux"))]
fn dispatch_shortcut(_target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
fn dispatch_semantic(action: &str) -> Result<DesktopCompanionSnapshot, String> {
    match action {
        "focus_left" | "focus_right" | "focus_up" | "focus_down" => {
            let direction =
                focus_direction(action).ok_or_else(|| "unsupported focus action".to_owned())?;
            dispatch_focus_direction(direction)?;
        }
        "workspace_next" | "workspace_previous" => {
            let current = ipc_json("activeworkspace")?;
            let workspaces = ipc_json("workspaces")?;
            let active_id = current
                .get("id")
                .and_then(as_i32)
                .ok_or_else(|| "active workspace unavailable".to_owned())?;
            let mut ids = workspaces
                .as_array()
                .into_iter()
                .flatten()
                .filter_map(|w| w.get("id").and_then(as_i32))
                .collect::<Vec<_>>();
            ids.sort_unstable();
            ids.dedup();
            let index = ids
                .iter()
                .position(|id| *id == active_id)
                .ok_or_else(|| "active workspace is unavailable".to_owned())?;
            let next = if action == "workspace_next" {
                ids.get(index + 1)
            } else {
                index.checked_sub(1).and_then(|i| ids.get(i))
            }
            .ok_or_else(|| "no adjacent workspace".to_owned())?;
            dispatch_workspace_command(*next)?;
        }
        "fullscreen" | "floating" => {
            ensure_focused_window()?;
            if action == "fullscreen" {
                dispatch_legacy_or_lua(
                    "dispatch fullscreen",
                    r#"dispatch hl.dsp.window.fullscreen({ action = "toggle" })"#,
                )?;
            } else {
                dispatch_legacy_or_lua(
                    "dispatch togglefloating",
                    r#"dispatch hl.dsp.window.float({ action = "toggle" })"#,
                )?;
            }
        }
        "menu" => run_omarchy_action(&[])?,
        "theme_menu" => run_omarchy_action(&["menu", "summon", "style.theme"])?,
        "system_menu" => run_omarchy_action(&["menu", "toggle", "system"])?,
        "scratchpad" => dispatch_scratchpad()?,
        _ => return Err("unsupported semantic action".to_owned()),
    }
    snapshot()
}

#[cfg(not(target_os = "linux"))]
fn dispatch_semantic(_action: &str) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
fn dispatch_theme(target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    let theme = companion_menu::validate_theme_target(target)?;
    if !companion_menu::theme_is_installed(&theme) {
        return Err("theme target is stale or unavailable".to_owned());
    }
    companion_operation::start_fixed("/usr/bin/omarchy-theme-set", &[theme.as_str()], "Theme")?;
    snapshot()
}

#[cfg(not(target_os = "linux"))]
fn dispatch_theme(_target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
fn dispatch_menu_action(target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    let target = target.ok_or_else(|| "menu action target is required".to_owned())?;
    if let Some(desktop_id) = companion_menu::menu_app_launch_target(target) {
        // The desktop ID was freshly resolved from the host catalog. Keep the
        // launch path argument-based so neither the desktop file's Exec value
        // nor a client-supplied shell string reaches a shell.
        let desktop_file = format!("{desktop_id}.desktop");
        companion_operation::start_fixed(
            "uwsm-app",
            &["--", "gtk-launch", desktop_file.as_str()],
            "Launch app",
        )?;
        return snapshot();
    }
    let command = companion_menu::menu_action_command(target)
        .ok_or_else(|| "menu action is unsupported or stale".to_owned())?;
    companion_operation::start_fixed("/usr/bin/bash", &["-c", &command], "Omarchy menu")?;
    snapshot()
}

#[cfg(not(target_os = "linux"))]
fn dispatch_menu_action(_target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(target_os = "linux")]
fn ensure_focused_window() -> Result<(), String> {
    let active = ipc_json("activewindow")?;
    let address = active
        .get("address")
        .and_then(as_string)
        .ok_or_else(|| "focused window unavailable".to_owned())?;
    let clients = ipc_json("clients")?;
    if clients.as_array().into_iter().flatten().any(|window| {
        window.get("address").and_then(as_string).as_deref() == Some(address.as_str())
    }) {
        Ok(())
    } else {
        Err("focused window is stale or unavailable".to_owned())
    }
}

#[cfg(target_os = "linux")]
fn hyprland_lua_dispatch() -> Result<bool, String> {
    let version = ipc_json("version")?;
    let raw = version
        .get("version")
        .and_then(as_string)
        .ok_or_else(|| "Hyprland version unavailable".to_owned())?;
    let mut parts = raw.trim_start_matches('v').split('.');
    let major = parts
        .next()
        .ok_or_else(|| "Hyprland version is malformed".to_owned())?
        .parse::<u32>()
        .map_err(|_| "Hyprland version is malformed".to_owned())?;
    let minor = parts
        .next()
        .ok_or_else(|| "Hyprland version is malformed".to_owned())?
        .parse::<u32>()
        .map_err(|_| "Hyprland version is malformed".to_owned())?;
    Ok(major > 0 || minor >= 55)
}

#[cfg(target_os = "linux")]
fn dispatch_legacy_or_lua(legacy: &str, lua: &str) -> Result<(), String> {
    let command = if hyprland_lua_dispatch()? {
        lua
    } else {
        legacy
    };
    let _ = ipc_command(command)?;
    Ok(())
}

#[cfg(target_os = "linux")]
fn dispatch_workspace_command(id: i32) -> Result<(), String> {
    let lua = lua_workspace_command(id);
    dispatch_legacy_or_lua(&format!("dispatch workspace {id}"), &lua)
}

#[cfg(target_os = "linux")]
fn dispatch_focus_window_command(address: &str) -> Result<(), String> {
    let lua = lua_focus_window_command(address);
    dispatch_legacy_or_lua(&format!("dispatch focuswindow address:{address}"), &lua)
}

#[cfg(target_os = "linux")]
fn dispatch_focus_direction(direction: &str) -> Result<(), String> {
    let lua = lua_focus_direction_command(direction);
    dispatch_legacy_or_lua(&format!("dispatch movefocus {direction}"), &lua)
}

#[cfg(target_os = "linux")]
fn lua_workspace_command(id: i32) -> String {
    format!(r##"dispatch hl.dsp.focus({{ workspace = "{id}" }})"##)
}

#[cfg(target_os = "linux")]
fn lua_focus_window_command(address: &str) -> String {
    format!(r##"dispatch hl.dsp.focus({{ window = "address:{address}" }})"##)
}

#[cfg(target_os = "linux")]
fn lua_focus_direction_command(direction: &str) -> String {
    format!(r##"dispatch hl.dsp.focus({{ direction = "{direction}" }})"##)
}

#[cfg(target_os = "linux")]
fn lua_window_fullscreen_command(address: &str) -> String {
    format!(
        r##"dispatch hl.dsp.window.fullscreen({{ window = "address:{address}", action = "toggle" }})"##
    )
}

#[cfg(target_os = "linux")]
fn lua_window_floating_command(address: &str) -> String {
    format!(
        r##"dispatch hl.dsp.window.float({{ window = "address:{address}", action = "toggle" }})"##
    )
}

#[cfg(target_os = "linux")]
fn dispatch_safe_bind(dispatcher: &str, argument: &str) -> Result<(), String> {
    match dispatcher {
        "workspace" => {
            let id = argument
                .parse::<i32>()
                .map_err(|_| "shortcut workspace is not an integer".to_owned())?;
            dispatch_workspace_command(id)
        }
        "focusworkspaceoncurrentmonitor" => {
            let id = argument
                .parse::<i32>()
                .map_err(|_| "shortcut workspace is not an integer".to_owned())?;
            let lua = format!(
                r##"dispatch hl.dsp.focus({{ workspace = "{id}", on_current_monitor = true }})"##
            );
            dispatch_legacy_or_lua(
                &format!("dispatch focusworkspaceoncurrentmonitor {id}"),
                &lua,
            )
        }
        "togglefloating" if argument.is_empty() => dispatch_legacy_or_lua(
            "dispatch togglefloating",
            r##"dispatch hl.dsp.window.float({ action = "toggle" })"##,
        ),
        "fullscreen" if argument.is_empty() => dispatch_legacy_or_lua(
            "dispatch fullscreen",
            r##"dispatch hl.dsp.window.fullscreen({ action = "toggle" })"##,
        ),
        "movefocus" if matches!(argument, "l" | "r" | "u" | "d") => {
            dispatch_focus_direction(argument)
        }
        _ => Err("shortcut is not an allowed semantic action".to_owned()),
    }
}

#[cfg(target_os = "linux")]
fn dispatch_scratchpad() -> Result<(), String> {
    // Keep the scratchpad semantic and fixed: the phone cannot supply a
    // workspace name or command. Hyprland owns the special-workspace toggle.
    let _ = ipc_command("dispatch togglespecialworkspace magic")?;
    Ok(())
}

#[cfg(target_os = "linux")]
fn run_omarchy_action(args: &[&str]) -> Result<(), String> {
    run_fixed_command("omarchy", args)
}

#[cfg(target_os = "linux")]
fn run_fixed_command(program: &str, args: &[&str]) -> Result<(), String> {
    use std::process::{Command, Stdio};
    let mut child = Command::new(program)
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .map_err(|error| format!("Omarchy command unavailable: {error}"))?;
    // Menu commands may intentionally remain alive until the user dismisses
    // them. Reap in a detached waiter and report a fixed-command failure.
    std::thread::spawn(move || match child.wait() {
        Ok(status) if !status.success() => {
            tracing::warn!("fixed Omarchy companion command failed: {status}")
        }
        Err(error) => tracing::warn!("fixed Omarchy companion command wait failed: {error}"),
        Ok(_) => {}
    });
    Ok(())
}

#[cfg(target_os = "linux")]
fn validate_target(target: Option<&str>) -> Result<String, String> {
    let target = target.ok_or_else(|| "action target is required".to_owned())?;
    if target.is_empty()
        || target.len() > 128
        || target
            .chars()
            .any(|c| c.is_control() || c.is_whitespace() || ";|&$`\\\"'".contains(c))
    {
        return Err("invalid action target".to_owned());
    }
    Ok(target.to_owned())
}

#[cfg(target_os = "linux")]
fn ipc_socket() -> Result<PathBuf, String> {
    let runtime = std::env::var_os("XDG_RUNTIME_DIR")
        .ok_or_else(|| "XDG_RUNTIME_DIR is missing".to_owned())?;
    let instance = std::env::var_os("HYPRLAND_INSTANCE_SIGNATURE")
        .ok_or_else(|| "HYPRLAND_INSTANCE_SIGNATURE is missing".to_owned())?;
    Ok(PathBuf::from(runtime)
        .join("hypr")
        .join(instance)
        .join(".socket.sock"))
}

#[cfg(target_os = "linux")]
fn ipc_event_socket() -> Result<PathBuf, String> {
    let runtime = std::env::var_os("XDG_RUNTIME_DIR")
        .ok_or_else(|| "XDG_RUNTIME_DIR is missing".to_owned())?;
    let instance = std::env::var_os("HYPRLAND_INSTANCE_SIGNATURE")
        .ok_or_else(|| "HYPRLAND_INSTANCE_SIGNATURE is missing".to_owned())?;
    Ok(PathBuf::from(runtime)
        .join("hypr")
        .join(instance)
        .join(".socket2.sock"))
}

#[cfg(target_os = "linux")]
fn ipc_json(command: &str) -> Result<Value, String> {
    let bytes = ipc_command(&format!("j/{command}"))?;
    serde_json::from_slice(&bytes).map_err(|error| format!("invalid Hyprland JSON: {error}"))
}

#[cfg(target_os = "linux")]
fn ipc_command(command: &str) -> Result<Vec<u8>, String> {
    use std::io::{Read, Write};
    use std::os::unix::net::UnixStream;
    let deadline = Instant::now() + IPC_TIMEOUT;
    let socket = ipc_socket()?;
    // Hyprland's endpoint is a local Unix socket. Connect is local-kernel
    // bounded; all potentially blocking I/O below uses the one total deadline.
    let mut stream = UnixStream::connect(&socket)
        .map_err(|error| format!("Hyprland IPC unavailable: {error}"))?;
    let remaining = deadline.saturating_duration_since(Instant::now());
    if remaining.is_zero() {
        return Err("Hyprland IPC deadline exceeded".to_owned());
    }
    stream
        .set_read_timeout(Some(remaining))
        .map_err(|e| e.to_string())?;
    stream
        .set_write_timeout(Some(remaining))
        .map_err(|e| e.to_string())?;
    stream
        .write_all(command.as_bytes())
        .map_err(|error| format!("Hyprland IPC write failed: {error}"))?;
    let mut output = Vec::new();
    let mut buffer = [0u8; 8192];
    loop {
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            return Err("Hyprland IPC deadline exceeded".to_owned());
        }
        stream
            .set_read_timeout(Some(remaining))
            .map_err(|e| e.to_string())?;
        match stream.read(&mut buffer) {
            Ok(0) => break,
            Ok(read) => {
                output.extend_from_slice(&buffer[..read]);
                if output.len() > MAX_IPC_BYTES {
                    return Err("Hyprland IPC response too large".to_owned());
                }
            }
            Err(error) => return Err(format!("Hyprland IPC read failed: {error}")),
        }
    }
    if output.len() > MAX_IPC_BYTES {
        return Err("Hyprland IPC response too large".to_owned());
    }
    let text = String::from_utf8_lossy(&output);
    if text.trim_start().starts_with("error") {
        return Err(text.trim().to_owned());
    }
    Ok(output)
}

fn read_theme() -> Option<CompanionTheme> {
    let mut candidates = Vec::new();
    if let Some(state) = std::env::var_os("XDG_STATE_HOME") {
        candidates.push(PathBuf::from(state).join("omarchy/current/theme/colors.toml"));
    } else if let Some(home) = std::env::var_os("HOME") {
        candidates.push(PathBuf::from(home).join(".local/state/omarchy/current/theme/colors.toml"));
    }
    if let Some(config) = std::env::var_os("XDG_CONFIG_HOME") {
        candidates.push(PathBuf::from(config).join("omarchy/current/theme/colors.toml"));
    } else if let Some(home) = std::env::var_os("HOME") {
        candidates.push(PathBuf::from(home).join(".config/omarchy/current/theme/colors.toml"));
    }
    candidates
        .into_iter()
        .find_map(|path| parse_theme_file(&path))
}

fn parse_theme_file(path: &Path) -> Option<CompanionTheme> {
    let text = std::fs::read_to_string(path).ok()?;
    let get = |key: &str| {
        text.lines().find_map(|line| {
            let (left, right) = line.split_once('=')?;
            if left.trim() != key {
                return None;
            }
            Some(right.trim().trim_matches('"').trim_matches('\'').to_owned())
        })
    };
    Some(CompanionTheme {
        name: get("name")
            .or_else(|| {
                let name_path = path.parent()?.parent()?.join("theme.name");
                let name = std::fs::read_to_string(name_path).ok()?;
                let name = bounded_string(name.trim());
                (!name.is_empty()).then_some(name)
            })
            .or_else(|| theme_name_from_path(path))
            .unwrap_or_else(|| "Omarchy".to_owned()),
        background: get("background")
            .or_else(|| get("background_color"))
            .unwrap_or_default(),
        foreground: get("foreground")
            .or_else(|| get("foreground_color"))
            .unwrap_or_default(),
        accent: get("accent")
            .or_else(|| get("accent_color"))
            .unwrap_or_default(),
    })
}

fn theme_name_from_path(path: &Path) -> Option<String> {
    let canonical = std::fs::canonicalize(path).ok()?;
    let slug = canonical.parent()?.file_name()?.to_str()?;
    if slug == "theme" || slug == "current" {
        return None;
    }
    Some(
        slug.split('-')
            .map(|part| {
                let mut chars = part.chars();
                chars
                    .next()
                    .map(|first| first.to_uppercase().collect::<String>() + chars.as_str())
                    .unwrap_or_default()
            })
            .collect::<Vec<_>>()
            .join(" "),
    )
}

fn parse_safe_shortcuts(value: &Value) -> Vec<CompanionShortcut> {
    value
        .as_array()
        .into_iter()
        .flatten()
        .take(MAX_ITEMS)
        .filter_map(|bind| {
            let dispatcher = bind.get("dispatcher").and_then(as_string)?;
            if !matches!(
                dispatcher.as_str(),
                "workspace"
                    | "focusworkspaceoncurrentmonitor"
                    | "togglefloating"
                    | "fullscreen"
                    | "movefocus"
            ) {
                return None;
            }
            let key = bind.get("key").and_then(as_string).unwrap_or_default();
            let description = bind
                .get("description")
                .and_then(as_string)
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| dispatcher.clone());
            let modmask = bind.get("modmask").and_then(|v| v.as_i64()).unwrap_or(0);
            Some(CompanionShortcut {
                id: shortcut_id(bind),
                label: bounded_string(&description),
                shortcut: bounded_string(&format_modifiers(modmask, &key)),
            })
        })
        .collect()
}

fn semantic_shortcuts() -> Vec<CompanionShortcut> {
    [
        ("focus_left", "Focus left"),
        ("focus_right", "Focus right"),
        ("focus_up", "Focus up"),
        ("focus_down", "Focus down"),
        ("workspace_next", "Next workspace"),
        ("workspace_previous", "Previous workspace"),
        ("fullscreen", "Toggle fullscreen"),
        ("floating", "Toggle floating"),
        ("scratchpad", "Toggle scratchpad"),
        ("menu", "Open Omarchy menu"),
        ("theme_menu", "Open theme menu"),
        ("system_menu", "Open system menu"),
    ]
    .into_iter()
    .map(|(id, label)| CompanionShortcut {
        id: format!("semantic:{id}"),
        label: label.to_owned(),
        // Empty means there is no verified physical shortcut hint. The phone
        // presents these as touch actions rather than inventing key mappings.
        shortcut: String::new(),
    })
    .collect()
}

#[cfg(target_os = "linux")]
fn parse_workspace_target(target: Option<&str>) -> Result<i32, String> {
    target
        .ok_or_else(|| "action target is required".to_owned())?
        .parse::<i32>()
        .map_err(|_| "workspace target must be an integer".to_owned())
}

fn focus_direction(action: &str) -> Option<&'static str> {
    match action {
        "focus_left" => Some("l"),
        "focus_right" => Some("r"),
        "focus_up" => Some("u"),
        "focus_down" => Some("d"),
        _ => None,
    }
}

/// Name of the headless output Lumina creates for the client's screen.
const VIRTUAL_DISPLAY: &str = "LUMINA-1";

/// A client screen: `WIDTHxHEIGHT@SCALE` with sane bounds and a quarter-step scale.
#[derive(Debug, Clone, Copy, PartialEq)]
struct DisplayTarget {
    width: u32,
    height: u32,
    scale: f32,
}

fn parse_display_target(target: &str) -> Result<DisplayTarget, String> {
    let (size, scale) = target.split_once('@').unwrap_or((target, "1"));
    let (w, h) = size
        .split_once('x')
        .ok_or_else(|| "display size must be WIDTHxHEIGHT".to_owned())?;
    let width: u32 = w
        .parse()
        .map_err(|_| "display width is not a number".to_owned())?;
    let height: u32 = h
        .parse()
        .map_err(|_| "display height is not a number".to_owned())?;
    let scale: f32 = scale
        .parse()
        .map_err(|_| "display scale is not a number".to_owned())?;
    if !(320..=7680).contains(&width) || !(320..=7680).contains(&height) {
        return Err("display size is out of range".to_owned());
    }
    if !(1.0..=3.0).contains(&scale) {
        return Err("display scale is out of range".to_owned());
    }
    // Hyprland needs scales that divide the size cleanly; quarter steps are safe.
    let scale = (scale * 4.0).round() / 4.0;
    Ok(DisplayTarget {
        width,
        height,
        scale,
    })
}

/// IPC commands that create (when missing) and size the client output.
/// Classic IPC only: `run_ipc_commands` refuses these on Lua-configured
/// Hyprland (a documented limitation in docs/omarchy-host.md).
fn virtual_display_commands(target: DisplayTarget, exists: bool) -> Vec<String> {
    let mut commands = Vec::new();
    if !exists {
        commands.push(format!("output create headless {VIRTUAL_DISPLAY}"));
    }
    commands.push(format!(
        "keyword monitor {VIRTUAL_DISPLAY},{}x{}@60,auto,{}",
        target.width, target.height, target.scale
    ));
    commands
}

/// IPC commands that put one window alone and full on the client output.
fn app_mode_commands(address: &str) -> Vec<String> {
    vec![
        format!("dispatch focuswindow address:{address}"),
        format!("dispatch movewindow mon:{VIRTUAL_DISPLAY}"),
        // "fullscreen 0" clears fullscreen explicitly on current Hyprland; the
        // app-mode action routes through this generic dispatcher string, and on
        // legacy builds without the argument it degrades to a toggle (RVW-H).
        // Either way the window is alone on the client output.
        "dispatch fullscreen 0".to_owned(),
    ]
}

#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
fn find_virtual_display(
    monitors: &Value,
) -> Option<lumina_core::companion::CompanionVirtualDisplay> {
    monitors.as_array()?.iter().find_map(|monitor| {
        if monitor.get("name").and_then(Value::as_str)? != VIRTUAL_DISPLAY {
            return None;
        }
        let scale = monitor.get("scale").and_then(Value::as_f64).unwrap_or(1.0);
        Some(lumina_core::companion::CompanionVirtualDisplay {
            name: VIRTUAL_DISPLAY.to_owned(),
            width: u32::try_from(monitor.get("width").and_then(Value::as_u64)?).ok()?,
            height: u32::try_from(monitor.get("height").and_then(Value::as_u64)?).ok()?,
            scale_percent: (scale * 100.0).round() as u32,
        })
    })
}

#[cfg(target_os = "linux")]
fn run_ipc_commands(commands: &[String]) -> Result<(), String> {
    if hyprland_lua_dispatch()? {
        return Err(
            "this Hyprland setup doesn't support creating a screen for this device yet".to_owned(),
        );
    }
    for command in commands {
        ipc_command(command)?;
    }
    Ok(())
}

#[cfg(target_os = "linux")]
fn dispatch_virtual_display(target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    let target =
        parse_display_target(target.ok_or_else(|| "display size is required".to_owned())?)?;
    let exists = find_virtual_display(&ipc_json("monitors")?).is_some();
    run_ipc_commands(&virtual_display_commands(target, exists))?;
    snapshot()
}

#[cfg(target_os = "linux")]
fn dispatch_virtual_display_off() -> Result<DesktopCompanionSnapshot, String> {
    if find_virtual_display(&ipc_json("monitors")?).is_some() {
        run_ipc_commands(&[format!("output remove {VIRTUAL_DISPLAY}")])?;
    }
    snapshot()
}

/// `app_mode` targets are `ADDRESS` or `ADDRESS WIDTHxHEIGHT@SCALE`; with a size, the
/// client screen is created first when it doesn't exist yet.
fn parse_app_mode_target(target: &str) -> Result<(&str, Option<DisplayTarget>), String> {
    match target.split_once(' ') {
        Some((address, size)) => Ok((address, Some(parse_display_target(size)?))),
        None => Ok((target, None)),
    }
}

#[cfg(target_os = "linux")]
fn dispatch_app_mode(target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    let (address, size) =
        parse_app_mode_target(target.ok_or_else(|| "action target is required".to_owned())?)?;
    let address = validate_target(Some(address))?;
    let clients = ipc_json("clients")?;
    let present = clients.as_array().into_iter().flatten().any(|window| {
        window.get("address").and_then(as_string).as_deref() == Some(address.as_str())
    });
    if !present {
        return Err("window target is stale or unavailable".to_owned());
    }
    let mut commands = Vec::new();
    if find_virtual_display(&ipc_json("monitors")?).is_none() {
        let size = size.ok_or_else(|| "create a screen for this device first".to_owned())?;
        commands.extend(virtual_display_commands(size, false));
    }
    commands.extend(app_mode_commands(&address));
    run_ipc_commands(&commands)?;
    snapshot()
}

#[cfg(not(target_os = "linux"))]
fn dispatch_virtual_display(_target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(not(target_os = "linux"))]
fn dispatch_virtual_display_off() -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

#[cfg(not(target_os = "linux"))]
fn dispatch_app_mode(_target: Option<&str>) -> Result<DesktopCompanionSnapshot, String> {
    Err("Hyprland companion is only supported on Linux".to_owned())
}

/// Whether hyprlock is running for this user: the desktop behind it is not usable.
#[cfg(target_os = "linux")]
fn lock_screen_active() -> bool {
    use std::os::unix::fs::MetadataExt;
    let Ok(uid) = std::fs::metadata("/proc/self").map(|m| m.uid()) else {
        return false;
    };
    std::fs::read_dir("/proc")
        .into_iter()
        .flatten()
        .flatten()
        .filter(|entry| {
            entry
                .file_name()
                .to_string_lossy()
                .bytes()
                .all(|b| b.is_ascii_digit())
        })
        .any(|entry| {
            entry.metadata().map(|m| m.uid() == uid).unwrap_or(false)
                && std::fs::read_to_string(entry.path().join("comm"))
                    .map(|c| c.trim() == "hyprlock")
                    .unwrap_or(false)
        })
}

/// Cap on the notification D-Bus reply we are willing to read: a daemon gone wild
/// must not balloon the companion snapshot.
#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
const MAX_NOTIFICATION_LIST_BYTES: usize = 1024 * 1024;

/// Read the current notification owner. Unsupported, failed or oversized
/// providers remain unavailable, rather than appearing to have an empty inbox.
#[cfg(target_os = "linux")]
fn read_notifications() -> Option<Vec<lumina_core::companion::CompanionNotification>> {
    use std::process::{Command, Stdio};
    use std::time::Duration;

    match companion_notifications::current_provider()? {
        companion_notifications::Provider::Quickshell(pid) => {
            return companion_notifications::read_quickshell(pid);
        }
        companion_notifications::Provider::Mako => {}
    }

    // Mako's CLI changed from busctl JSON to human-readable text. The
    // underlying aa{sv} method is stable and does not depend on that formatting.
    let child = Command::new("busctl")
        .args([
            "--user",
            "--timeout=1",
            "--json=short",
            "call",
            "org.freedesktop.Notifications",
            "/fr/emersion/Mako",
            "fr.emersion.Mako",
            "ListNotifications",
        ])
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()
        .ok()?;
    let bytes = read_bounded_notification_output(child, Duration::from_secs(2))?;
    let value = serde_json::from_slice::<Value>(&bytes).ok()?;
    mako_listing_notifications(&value)
}

/// Drain the bounded reply while the child runs. Waiting before reading can
/// fill the pipe and incorrectly report an available notification provider as
/// timed out. The sole stdout descriptor is nonblocking; every exit reaps the
/// child, and no reader thread survives a timeout or an oversized reply.
#[cfg(target_os = "linux")]
fn read_bounded_notification_output(
    mut child: std::process::Child,
    timeout: std::time::Duration,
) -> Option<Vec<u8>> {
    use std::io::{ErrorKind, Read};
    use std::os::fd::AsRawFd;
    use std::time::{Duration, Instant};

    let result = (|| {
        let mut stdout = child.stdout.take()?;
        // SAFETY: stdout is this child's owned pipe descriptor, kept open by
        // `stdout` for both calls. These operations only change its I/O flags.
        let flags = unsafe { libc::fcntl(stdout.as_raw_fd(), libc::F_GETFL) };
        if flags < 0
            || unsafe { libc::fcntl(stdout.as_raw_fd(), libc::F_SETFL, flags | libc::O_NONBLOCK) }
                < 0
        {
            return None;
        }
        let deadline = Instant::now().checked_add(timeout)?;
        let mut bytes = Vec::new();
        let mut buffer = [0_u8; 8 * 1024];
        let mut eof = false;
        loop {
            while !eof {
                if Instant::now() >= deadline {
                    return None;
                }
                let limit = buffer
                    .len()
                    .min(MAX_NOTIFICATION_LIST_BYTES + 1 - bytes.len());
                match stdout.read(&mut buffer[..limit]) {
                    Ok(0) => eof = true,
                    Ok(count) => {
                        bytes.extend_from_slice(&buffer[..count]);
                        if bytes.len() > MAX_NOTIFICATION_LIST_BYTES {
                            return None;
                        }
                    }
                    Err(error) if error.kind() == ErrorKind::Interrupted => continue,
                    Err(error) if error.kind() == ErrorKind::WouldBlock => break,
                    Err(_) => return None,
                }
            }
            if let Some(status) = child.try_wait().ok()? {
                if !status.success() {
                    return None;
                }
                if eof {
                    return Some(bytes);
                }
            }
            if Instant::now() >= deadline {
                return None;
            }
            std::thread::sleep(Duration::from_millis(2));
        }
    })();
    if result.is_none() {
        let _ = child.kill();
        let _ = child.wait();
    }
    result
}

/// Pure decision over a typed D-Bus reply: the notifications when the shape
/// is Mako's `aa{sv}` under `data`, or `None` when it
/// isn't, so the client sees the provider as
/// unavailable rather than silently empty.
#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
fn mako_listing_notifications(
    value: &Value,
) -> Option<Vec<lumina_core::companion::CompanionNotification>> {
    if value.get("type")?.as_str()? != "aa{sv}" {
        return None;
    }
    let outer = value.get("data")?.as_array()?;
    let [rows] = outer.as_slice() else {
        return None;
    };
    let rows = rows.as_array()?;
    if rows.is_empty() {
        return Some(Vec::new());
    }
    Some(parse_mako_notifications(value))
}

#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
fn parse_mako_notifications(value: &Value) -> Vec<lumina_core::companion::CompanionNotification> {
    fn field(item: &Value, key: &str) -> String {
        item.get(key)
            .and_then(|f| f.get("data"))
            .and_then(Value::as_str)
            .map(bounded_string)
            .unwrap_or_default()
    }
    value
        .get("data")
        .and_then(Value::as_array)
        .and_then(|outer| outer.first())
        .and_then(Value::as_array)
        .into_iter()
        .flatten()
        .filter_map(|item| {
            let id = item
                .get("id")
                .and_then(|f| f.get("data"))
                .and_then(Value::as_u64)?;
            Some(lumina_core::companion::CompanionNotification {
                id: u32::try_from(id).ok()?,
                app: field(item, "app-name"),
                summary: field(item, "summary"),
                body: field(item, "body"),
            })
        })
        .take(16)
        .collect()
}

/// Every keyboard binding in the default submap, as modifiers, key and description. The
/// client presses these as key chords; the host never dispatches from this list, so
/// `exec` binds stay behind the keyboard exactly as on the machine itself.
#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
fn parse_keybinds(value: &Value) -> Vec<lumina_core::companion::CompanionKeybind> {
    value
        .as_array()
        .into_iter()
        .flatten()
        .filter(|bind| {
            bind.get("submap")
                .and_then(as_string)
                .unwrap_or_default()
                .is_empty()
                && !bind.get("mouse").and_then(Value::as_bool).unwrap_or(false)
        })
        .filter_map(|bind| {
            let key = bind
                .get("key")
                .and_then(as_string)
                .filter(|k| !k.is_empty() && !k.starts_with("mouse"))?;
            let modmask = bind.get("modmask").and_then(|v| v.as_i64()).unwrap_or(0);
            let modifiers = [(64, "SUPER"), (4, "CTRL"), (8, "ALT"), (1, "SHIFT")]
                .iter()
                .filter(|(bit, _)| modmask & bit != 0)
                .map(|(_, name)| (*name).to_owned())
                .collect();
            let description = bind
                .get("description")
                .and_then(as_string)
                .filter(|d| !d.is_empty())
                .or_else(|| {
                    let dispatcher = bind.get("dispatcher").and_then(as_string)?;
                    let arg = bind.get("arg").and_then(as_string).unwrap_or_default();
                    Some(if arg.is_empty() {
                        dispatcher
                    } else {
                        format!("{dispatcher} {arg}")
                    })
                })?;
            Some(lumina_core::companion::CompanionKeybind {
                modifiers,
                key: bounded_string(&key),
                description: bounded_string(&description),
            })
        })
        .take(MAX_ITEMS)
        .collect()
}

fn shortcut_id(bind: &Value) -> String {
    let mut hash = 0xcbf29ce484222325u64;
    for value in ["dispatcher", "arg", "key", "modmask", "submap"] {
        let encoded = bind.get(value).map(|v| v.to_string()).unwrap_or_default();
        for byte in value
            .as_bytes()
            .iter()
            .chain(b"=".iter())
            .chain(encoded.as_bytes())
        {
            hash ^= u64::from(*byte);
            hash = hash.wrapping_mul(0x100000001b3);
        }
        hash ^= u64::from(b'|');
        hash = hash.wrapping_mul(0x100000001b3);
    }
    format!("bind-{hash:016x}")
}

fn format_modifiers(mask: i64, key: &str) -> String {
    let mut parts = Vec::new();
    if mask & 64 != 0 {
        parts.push("SUPER");
    }
    if mask & 8 != 0 {
        parts.push("ALT");
    }
    if mask & 4 != 0 {
        parts.push("CTRL");
    }
    if mask & 1 != 0 {
        parts.push("SHIFT");
    }
    parts.push(key);
    parts.join("+")
}

fn bounded_value_string(value: &Value, key: &str) -> String {
    value
        .get(key)
        .and_then(as_string)
        .map(|text| bounded_string(&text))
        .unwrap_or_default()
}
fn bounded_string(value: &str) -> String {
    value.chars().take(MAX_TEXT_CHARS).collect()
}
fn as_string(value: &Value) -> Option<String> {
    value
        .as_str()
        .map(str::to_owned)
        .or_else(|| value.as_i64().map(|n| n.to_string()))
}
fn as_i32(value: &Value) -> Option<i32> {
    value.as_i64().and_then(|n| i32::try_from(n).ok())
}

#[cfg(test)]
mod tests {
    #[test]
    fn icon_requests_are_denied_before_catalog_access_without_view_permission() {
        let request = serde_json::from_value(serde_json::json!({
            "request_id":"icons-no-view", "action":{"type":"assets", "target":"[\"/etc/passwd\"]"}
        }))
        .unwrap();
        let denied = super::CompanionPermissions::from_scopes(
            false, false, false, false, false, false, false, false,
        );
        let host = super::CompanionPermissions::new(false, false);
        let response = super::handle_sync(
            &request,
            denied,
            host,
            &mut crate::input_injection::InputInjector::new(),
        );
        assert!(response
            .error
            .as_deref()
            .unwrap()
            .contains("viewing permission"));
        assert!(response.asset_batch.is_none());
        assert!(response.snapshot.is_none());
    }

    #[test]
    fn runtime_response_is_supported_without_desktop_queries_or_revision() {
        let report = lumina_core::companion::StreamPerformanceSnapshot {
            modes: vec!["cpu".into()],
            mode: "cpu".into(),
            generation: 3,
            width: 1920,
            height: 1080,
            fps: 60,
            bitrate_kbps: 12000,
            elapsed_us: 1_000,
            encoded_frames: 1,
            encoded_bytes: 100,
            encode_time_us: 500,
            error: None,
        };
        let response = super::performance_response(report);
        assert!(response.supported);
        assert_eq!(response.stream_performance.unwrap().generation, 3);
        assert!(response.windows.is_empty() && response.menu.is_empty());
        assert_eq!((response.generation, response.revision), (0, 0));
    }
    #[test]
    fn virtual_display_targets_are_bounded_and_build_ipc_commands() {
        let target = parse_display_target("1170x2532@3").unwrap();
        assert_eq!(
            target,
            DisplayTarget {
                width: 1170,
                height: 2532,
                scale: 3.0
            }
        );
        assert_eq!(parse_display_target("2560x1600@1.3").unwrap().scale, 1.25);
        assert!(parse_display_target("10x10@1").is_err());
        assert!(parse_display_target("1920x1080@5").is_err());
        assert!(parse_display_target("wide").is_err());
        assert_eq!(
            virtual_display_commands(parse_display_target("1920x1080").unwrap(), false),
            vec![
                "output create headless LUMINA-1".to_owned(),
                "keyword monitor LUMINA-1,1920x1080@60,auto,1".to_owned()
            ],
        );
        assert_eq!(virtual_display_commands(target, true).len(), 1);
        assert_eq!(
            app_mode_commands("0xabc")[1],
            "dispatch movewindow mon:LUMINA-1"
        );
        let monitors = serde_json::json!([
            {"name": "eDP-1", "width": 2880, "height": 1800, "scale": 2.0},
            {"name": "LUMINA-1", "width": 1170, "height": 2532, "scale": 3.0}
        ]);
        let found = find_virtual_display(&monitors).unwrap();
        assert_eq!(
            (found.width, found.height, found.scale_percent),
            (1170, 2532, 300)
        );
        assert!(find_virtual_display(
            &serde_json::json!([{"name": "eDP-1", "width": 1, "height": 1}])
        )
        .is_none());
    }

    #[test]
    fn mako_notifications_are_parsed_from_its_json_listing() {
        let listing = serde_json::json!({"type": "aa{sv}", "data": [[
            {"app-name": {"type": "s", "data": "Signal"}, "summary": {"type": "s", "data": "Ana"}, "body": {"type": "s", "data": "Lunch?"}, "id": {"type": "u", "data": 42}},
            {"summary": {"type": "s", "data": "no id"}}
        ]]});
        let parsed = parse_mako_notifications(&listing);
        assert_eq!(parsed.len(), 1);
        assert_eq!(parsed[0].id, 42);
        assert_eq!(parsed[0].app, "Signal");
        assert_eq!(parsed[0].body, "Lunch?");
        assert!(parse_mako_notifications(&serde_json::json!("text")).is_empty());
    }

    #[test]
    fn mako_availability_is_decided_by_the_listing_shape() {
        let listing = serde_json::json!({"type": "aa{sv}", "data": [[
            {"app-name": {"type": "s", "data": "Signal"}, "id": {"type": "u", "data": 42}}
        ]]});
        let parsed =
            mako_listing_notifications(&listing).expect("mako's JSON listing is available");
        assert_eq!(parsed.len(), 1);
        // An empty listing is a valid, available state — not an outage.
        assert!(
            mako_listing_notifications(&serde_json::json!({"type": "aa{sv}", "data": [[]]}))
                .unwrap()
                .is_empty()
        );
        // Anything else — human-readable text, wrong shapes — is provider
        // unavailable, never silently empty.
        assert!(mako_listing_notifications(&serde_json::json!("plain text")).is_none());
        assert!(mako_listing_notifications(&serde_json::json!({"data": "text"})).is_none());
        assert!(mako_listing_notifications(&serde_json::json!({"data": [{"x": 1}]})).is_none());
        assert!(mako_listing_notifications(&serde_json::json!({"other": [[]]})).is_none());
    }

    #[test]
    fn mako_listing_requires_the_dbus_notification_array_signature() {
        let empty = serde_json::json!({"type": "aa{sv}", "data": [[]]});
        assert_eq!(mako_listing_notifications(&empty), Some(Vec::new()));
        for invalid in [
            serde_json::json!({"type": "as", "data": [[]]}),
            serde_json::json!({"type": null, "data": [[]]}),
            serde_json::json!({"data": [[]]}),
            serde_json::json!({"type": "aa{sv}", "data": []}),
            serde_json::json!({"type": "aa{sv}", "data": [[], []]}),
        ] {
            assert!(
                mako_listing_notifications(&invalid).is_none(),
                "an unrelated or malformed D-Bus reply is unavailable"
            );
        }
    }

    #[cfg(target_os = "linux")]
    struct NotificationOutputFixture(PathBuf);

    #[cfg(target_os = "linux")]
    impl NotificationOutputFixture {
        fn new(bytes: &[u8]) -> Self {
            use std::io::Write;
            use std::os::unix::fs::OpenOptionsExt;
            let path = std::env::temp_dir().join(format!(
                "lumina-notification-fixture-{}-{}",
                std::process::id(),
                std::time::SystemTime::now()
                    .duration_since(std::time::UNIX_EPOCH)
                    .unwrap()
                    .as_nanos()
            ));
            let fixture = Self(path);
            std::fs::OpenOptions::new()
                .write(true)
                .create_new(true)
                .mode(0o600)
                .open(&fixture.0)
                .unwrap()
                .write_all(bytes)
                .unwrap();
            fixture
        }

        fn reader(&self) -> std::process::Child {
            std::process::Command::new("cat")
                .arg(&self.0)
                .stdin(std::process::Stdio::null())
                .stdout(std::process::Stdio::piped())
                .stderr(std::process::Stdio::null())
                .spawn()
                .unwrap()
        }
    }

    #[cfg(target_os = "linux")]
    impl Drop for NotificationOutputFixture {
        fn drop(&mut self) {
            let _ = std::fs::remove_file(&self.0);
        }
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn notification_reply_larger_than_pipe_capacity_is_drained_and_parsed() {
        let payload = serde_json::to_vec(&serde_json::json!({"type": "aa{sv}", "data": [[
            {"id": {"type": "u", "data": 7}, "body": {"type": "s", "data": "x".repeat(256 * 1024)}}
        ]]}))
        .unwrap();
        let fixture = NotificationOutputFixture::new(&payload);
        let bytes =
            read_bounded_notification_output(fixture.reader(), std::time::Duration::from_secs(2))
                .expect("reply below the cap must not deadlock behind a full pipe");
        assert_eq!(bytes.len(), payload.len());
        let listing = serde_json::from_slice(&bytes).unwrap();
        let notifications = mako_listing_notifications(&listing).unwrap();
        assert_eq!(notifications.len(), 1);
        assert_eq!(notifications[0].id, 7);
        assert_eq!(
            notifications[0].body,
            bounded_string(&"x".repeat(256 * 1024))
        );
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn notification_reply_cap_and_deadline_stop_and_reap_the_child() {
        let fixture = NotificationOutputFixture::new(&vec![b'x'; MAX_NOTIFICATION_LIST_BYTES + 1]);
        let child = fixture.reader();
        let oversized_pid = child.id() as libc::pid_t;
        assert!(
            read_bounded_notification_output(child, std::time::Duration::from_secs(2)).is_none()
        );
        // SAFETY: signal zero only checks existence of the child just reaped;
        // it cannot send an event to another process.
        assert_ne!(unsafe { libc::kill(oversized_pid, 0) }, 0);

        let child = std::process::Command::new("sleep")
            .arg("2")
            .stdin(std::process::Stdio::null())
            .stdout(std::process::Stdio::piped())
            .stderr(std::process::Stdio::null())
            .spawn()
            .unwrap();
        let sleepy_pid = child.id() as libc::pid_t;
        assert!(
            read_bounded_notification_output(child, std::time::Duration::from_millis(20)).is_none()
        );
        // SAFETY: as above, this is a non-mutating existence check.
        assert_ne!(unsafe { libc::kill(sleepy_pid, 0) }, 0);
    }

    #[test]
    fn keybinds_list_default_submap_keys_with_descriptions() {
        let binds = serde_json::json!([
            {"modmask": 64, "key": "RETURN", "dispatcher": "exec", "arg": "uwsm app -- alacritty", "description": "Terminal", "submap": ""},
            {"modmask": 65, "key": "B", "dispatcher": "exec", "arg": "browser", "description": "", "submap": ""},
            {"modmask": 64, "key": "mouse:272", "dispatcher": "movewindow", "arg": "", "mouse": true, "submap": ""},
            {"modmask": 0, "key": "escape", "dispatcher": "submap", "arg": "reset", "submap": "resize"}
        ]);
        let parsed = parse_keybinds(&binds);
        assert_eq!(parsed.len(), 2);
        assert_eq!(parsed[0].modifiers, vec!["SUPER".to_owned()]);
        assert_eq!(parsed[0].key, "RETURN");
        assert_eq!(parsed[0].description, "Terminal");
        assert_eq!(
            parsed[1].modifiers,
            vec!["SUPER".to_owned(), "SHIFT".to_owned()]
        );
        assert_eq!(parsed[1].description, "exec browser");
    }

    use super::*;
    use lumina_core::companion::CompanionAction;

    #[cfg(target_os = "linux")]
    #[test]
    fn compositor_events_are_bounded_and_trigger_authoritative_reconciliation() {
        use std::io::Write;
        use std::os::unix::net::UnixStream;

        let (mut writer, reader) = UnixStream::pair().unwrap();
        reader.set_nonblocking(true).unwrap();
        let mut subscription = EventSubscription {
            stream: reader,
            partial: Vec::new(),
            history: VecDeque::with_capacity(MAX_EVENT_HISTORY),
        };
        writer
            .write_all(b"activewindowv2>>0xabc\nunknown>>duplicate\n")
            .unwrap();
        let first = subscription.drain();
        assert!(first.relevant);
        assert!(!first.disconnected);
        assert_eq!(subscription.history.len(), 2);

        let (mut writer, reader) = UnixStream::pair().unwrap();
        reader.set_nonblocking(true).unwrap();
        let mut sync = DesktopSync {
            subscription: Some(EventSubscription {
                stream: reader,
                partial: Vec::new(),
                history: VecDeque::with_capacity(MAX_EVENT_HISTORY),
            }),
            last_fingerprint: None,
        };
        writer.write_all(b"monitoraddedv2>>DP-1\n").unwrap();
        assert!(sync.changed_during_snapshot());

        let (mut writer, reader) = UnixStream::pair().unwrap();
        reader.set_nonblocking(true).unwrap();
        let mut overflow = EventSubscription {
            stream: reader,
            partial: Vec::new(),
            history: VecDeque::with_capacity(MAX_EVENT_HISTORY),
        };
        for _ in 0..(MAX_EVENT_HISTORY + 1) {
            writer.write_all(b"workspace>>1\n").unwrap();
        }
        assert!(overflow.drain().overflowed);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn unchanged_authoritative_state_keeps_the_same_revision() {
        let mut sync = DesktopSync::new();
        let first = sync.commit_fingerprint(0x1234);
        let second = sync.commit_fingerprint(0x1234);
        assert_eq!(first, second);
        let changed = sync.commit_fingerprint(0x5678);
        assert!(changed > second);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn rejects_shell_metacharacters_and_whitespace() {
        assert!(validate_target(Some("1; reboot")).is_err());
        assert!(validate_target(Some("0xabc def")).is_err());
        assert!(validate_target(Some("0xabc")).is_ok());
    }

    #[test]
    fn filters_unsafe_bind_dispatchers() {
        let binds = serde_json::json!([
            {"dispatcher":"workspace", "key":"1", "modmask":64, "description":"Work"},
            {"dispatcher":"exec", "key":"Q", "modmask":64, "arg":"rm -rf /"}
        ]);
        let shortcuts = parse_safe_shortcuts(&binds);
        assert_eq!(shortcuts.len(), 1);
        assert_eq!(shortcuts[0].shortcut, "SUPER+1");
    }

    #[test]
    fn semantic_catalog_has_touch_actions_without_fake_shortcuts() {
        let shortcuts = semantic_shortcuts();
        assert!(shortcuts
            .iter()
            .any(|item| item.id == "semantic:focus_left"));
        assert!(shortcuts
            .iter()
            .any(|item| item.id == "semantic:scratchpad"));
        assert!(shortcuts.iter().all(|item| item.shortcut.is_empty()));
    }

    #[test]
    fn semantic_dispatch_mapping_is_exact() {
        assert_eq!(focus_direction("focus_left"), Some("l"));
        assert_eq!(focus_direction("focus_right"), Some("r"));
        assert_eq!(focus_direction("focus_up"), Some("u"));
        assert_eq!(focus_direction("focus_down"), Some("d"));
        assert_eq!(focus_direction("focus_left;exec"), None);
    }

    #[test]
    fn semantic_success_is_accepted_until_a_snapshot_proves_application() {
        let snapshot = DesktopCompanionSnapshot {
            catalog_revision: None,
            catalog_unchanged: false,
            menu_loading: false,
            stream_performance: None,
            schema: 1,
            supported: true,
            message: None,
            theme: None,
            workspaces: vec![],
            windows: vec![],
            shortcuts: vec![],
            keybinds: Vec::new(),
            virtual_display: None,
            locked: false,
            notifications: Vec::new(),
            notifications_available: true,
            menu: vec![],
            operation: None,
            capabilities: vec![],
            video_enabled: false,
            focused_preview: None,
            workspace_viewport: None,
            generation: 0,
            revision: 0,
        };
        assert_eq!(
            semantic_action_outcome(CompanionActionKind::Workspace, &snapshot),
            Some(CompanionActionOutcome::Accepted)
        );
        assert_eq!(
            semantic_action_outcome(CompanionActionKind::Theme, &snapshot),
            Some(CompanionActionOutcome::Accepted)
        );
        assert_eq!(
            semantic_action_outcome(CompanionActionKind::Snapshot, &snapshot),
            None
        );
        assert_eq!(
            semantic_action_outcome(CompanionActionKind::FocusedPreview, &snapshot),
            None
        );

        let running = DesktopCompanionSnapshot {
            catalog_revision: None,
            catalog_unchanged: false,
            menu_loading: false,
            operation: Some(lumina_core::companion::CompanionOperation {
                label: "Theme".into(),
                status: "running".into(),
                message: None,
            }),
            ..snapshot
        };
        assert_eq!(
            semantic_action_outcome(CompanionActionKind::Theme, &running),
            Some(CompanionActionOutcome::Running)
        );
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn workspace_dispatch_requires_integer_target() {
        assert_eq!(parse_workspace_target(Some("12")), Ok(12));
        assert!(parse_workspace_target(Some("12;shutdown")).is_err());
        assert!(parse_workspace_target(Some("new-workspace")).is_err());
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn lua_dispatch_templates_use_current_hyprland_schema() {
        assert_eq!(
            lua_workspace_command(3),
            r##"dispatch hl.dsp.focus({ workspace = "3" })"##
        );
        assert_eq!(
            lua_focus_direction_command("l"),
            r##"dispatch hl.dsp.focus({ direction = "l" })"##
        );
        assert_eq!(
            lua_focus_window_command("0xabc"),
            r##"dispatch hl.dsp.focus({ window = "address:0xabc" })"##
        );
    }

    #[test]
    fn denies_workspace_move_before_parsing_or_accessing_compositor() {
        let mut input = InputInjector::new();
        let response = handle_sync(
            &CompanionRequest {
                request_id: "deny-move".into(),
                action: CompanionAction {
                    action_type: "move_window_to_workspace".into(),
                    action_id: None,
                    target: Some("malformed".into()),
                    generation: None,
                    revision: None,
                    notification_content: None,
                    expected_target: None,
                    expected_target_generation: None,
                    known_catalog_revision: None,
                },
            },
            CompanionPermissions::new(false, false),
            CompanionPermissions::new(true, true),
            &mut input,
        );
        assert_eq!(
            response.error.as_deref(),
            Some("companion actions are disabled")
        );
        assert_eq!(response.outcome, Some(CompanionActionOutcome::Rejected));
        assert!(response.snapshot.is_none());
    }

    #[test]
    fn remote_navigation_requires_input_permission_before_parsing() {
        let mut input = InputInjector::new();
        let response = handle_sync(
            &CompanionRequest {
                request_id: "remote-deny".into(),
                action: CompanionAction {
                    action_type: "remote_key".into(),
                    action_id: None,
                    target: Some("invalid".into()),
                    generation: None,
                    revision: None,
                    notification_content: None,
                    expected_target: None,
                    expected_target_generation: None,
                    known_catalog_revision: None,
                },
            },
            CompanionPermissions::new(false, false),
            CompanionPermissions::new(true, true),
            &mut input,
        );
        assert_eq!(
            response.error.as_deref(),
            Some("companion actions are disabled")
        );
        assert_eq!(response.outcome, Some(CompanionActionOutcome::Rejected));
    }

    #[test]
    fn denies_mutation_without_input_permission() {
        let mut input = InputInjector::new();
        let response = handle_sync(
            &CompanionRequest {
                request_id: "deny".into(),
                action: CompanionAction {
                    action_type: "workspace".into(),
                    action_id: None,
                    target: Some("1".into()),
                    generation: None,
                    revision: None,
                    notification_content: None,
                    expected_target: None,
                    expected_target_generation: None,
                    known_catalog_revision: None,
                },
            },
            CompanionPermissions::new(false, false),
            CompanionPermissions::new(true, true),
            &mut input,
        );
        assert_eq!(
            response.error.as_deref(),
            Some("companion actions are disabled")
        );
        assert_eq!(response.outcome, Some(CompanionActionOutcome::Rejected));
    }

    #[test]
    fn denies_viewing_before_snapshot_dispatch() {
        let mut input = InputInjector::new();
        let response = handle_sync(
            &CompanionRequest {
                request_id: "view-deny".into(),
                action: CompanionAction {
                    action_type: "snapshot".into(),
                    action_id: None,
                    target: None,
                    generation: None,
                    revision: None,
                    notification_content: None,
                    expected_target: None,
                    expected_target_generation: None,
                    known_catalog_revision: None,
                },
            },
            CompanionPermissions::from_scopes(false, true, true, true, true, true, true, true),
            CompanionPermissions::from_scopes(true, true, true, true, true, true, true, true),
            &mut input,
        );
        assert_eq!(
            response.error.as_deref(),
            Some("companion viewing permission is not granted to this device")
        );
    }

    #[test]
    fn denies_theme_before_target_validation_without_theme_scope() {
        let mut input = InputInjector::new();
        let response = handle_sync(
            &CompanionRequest {
                request_id: "theme-deny".into(),
                action: CompanionAction {
                    action_type: "theme".into(),
                    action_id: None,
                    target: Some("not-a-valid-theme".into()),
                    generation: None,
                    revision: None,
                    notification_content: None,
                    expected_target: None,
                    expected_target_generation: None,
                    known_catalog_revision: None,
                },
            },
            CompanionPermissions::from_scopes(true, true, true, true, true, false, true, true),
            CompanionPermissions::from_scopes(true, true, true, true, true, true, true, true),
            &mut input,
        );
        assert_eq!(
            response.error.as_deref(),
            Some("companion theme permission is not granted to this device")
        );
    }

    #[test]
    fn parses_theme_colors_without_executing_commands() {
        let path = std::env::temp_dir().join(format!("lumina-theme-{}", std::process::id()));
        std::fs::write(
            &path,
            "name = 'Test'\nbackground = '#111111'\nforeground='#eeeeee'\naccent = '#ff00aa'\n",
        )
        .unwrap();
        let theme = parse_theme_file(&path).unwrap();
        assert_eq!(theme.name, "Test");
        assert_eq!(theme.background, "#111111");
        assert_eq!(theme.accent, "#ff00aa");
        let _ = std::fs::remove_file(path);
    }

    #[test]
    fn stale_snapshot_token_is_rejected_before_compositor_dispatch() {
        let request = CompanionRequest {
            request_id: "stale".into(),
            action: CompanionAction {
                action_type: "workspace".into(),
                action_id: None,
                target: Some("1".into()),
                generation: Some(desktop_generation().wrapping_add(1)),
                revision: Some(1),
                notification_content: None,
                expected_target: None,
                expected_target_generation: None,
                known_catalog_revision: None,
            },
        };
        let mut input = InputInjector::new();
        let response = handle_sync(
            &request,
            CompanionPermissions::new(true, true),
            CompanionPermissions::new(true, true),
            &mut input,
        );
        assert_eq!(
            response.error.as_deref(),
            Some("desktop state is stale; host generation changed")
        );
    }

    #[test]
    fn paste_requires_both_input_and_clipboard_scope() {
        let request = CompanionRequest {
            request_id: "paste".into(),
            action: CompanionAction {
                action_type: "paste_text".into(),
                action_id: None,
                target: Some("hello".into()),
                generation: None,
                revision: None,
                notification_content: None,
                expected_target: None,
                expected_target_generation: None,
                known_catalog_revision: None,
            },
        };
        let mut input = InputInjector::new();
        let response = handle_sync(
            &request,
            CompanionPermissions::new(true, false),
            CompanionPermissions::new(true, true),
            &mut input,
        );
        assert_eq!(
            response.error.as_deref(),
            Some("companion clipboard permission is not granted to this device")
        );
    }

    #[test]
    fn target_bound_paste_with_stale_destination_is_refused_with_the_current_target() {
        let request = CompanionRequest {
            request_id: "paste-stale".into(),
            action: CompanionAction {
                action_type: "paste_text".into(),
                action_id: Some("text-op-4".into()),
                target: Some("hello".into()),
                generation: None,
                revision: None,
                notification_content: None,
                expected_target: Some("0xabc".into()),
                expected_target_generation: Some(7),
                known_catalog_revision: None,
            },
        };

        // Stale address: typed rejection, no snapshot, no paste; the response
        // names the window that IS focused so the UI can offer a re-target.
        let refusal = paste_destination_refusal(&request, Some("0xdef"), 7).unwrap();
        assert_eq!(refusal.request_id, "paste-stale");
        assert_eq!(refusal.snapshot, None);
        assert_eq!(refusal.outcome, Some(CompanionActionOutcome::Rejected));
        assert_eq!(
            refusal
                .stale_destination
                .as_ref()
                .unwrap()
                .current_target
                .as_deref(),
            Some("0xdef")
        );
        assert_eq!(
            refusal
                .stale_destination
                .as_ref()
                .unwrap()
                .current_generation,
            7
        );

        // Generation drift (host restarted / event continuity lost): also
        // refused, carrying the current generation.
        let drifted = paste_destination_refusal(&request, Some("0xabc"), 8).unwrap();
        assert_eq!(
            drifted
                .stale_destination
                .as_ref()
                .unwrap()
                .current_generation,
            8
        );

        // Unconfirmable focus: refused with no named target.
        let unconfirmed = paste_destination_refusal(&request, None, 7).unwrap();
        assert_eq!(
            unconfirmed
                .stale_destination
                .as_ref()
                .unwrap()
                .current_target,
            None
        );

        // Matching destination: no refusal, the paste proceeds.
        assert_eq!(paste_destination_refusal(&request, Some("0xabc"), 7), None);

        // Legacy actions without the binding keep today's behavior.
        let legacy = CompanionRequest {
            request_id: "paste-legacy".into(),
            action: CompanionAction {
                action_type: "paste_text".into(),
                action_id: None,
                target: Some("hello".into()),
                generation: None,
                revision: None,
                notification_content: None,
                expected_target: None,
                expected_target_generation: None,
                known_catalog_revision: None,
            },
        };
        assert_eq!(paste_destination_refusal(&legacy, Some("0xxyz"), 1), None);
    }

    #[test]
    fn companion_worker_failure_returns_typed_input_failure() {
        let (response, mut input) =
            worker_failure_response("worker-failed".into(), "simulated cancellation");
        assert_eq!(
            response.error.as_deref(),
            Some("companion worker failed: simulated cancellation")
        );
        assert_eq!(
            input.take_failure(),
            Some(crate::input_injection::InputFailedEvent {
                reason: crate::input_injection::InputFailureReason::BackendStopped,
                recoverable: true,
            })
        );
        assert_eq!(input.take_failure(), None);
        assert_eq!(
            input.state(),
            crate::input_injection::InputState::Failed(crate::input_injection::InputFailedEvent {
                reason: crate::input_injection::InputFailureReason::BackendStopped,
                recoverable: true,
            })
        );
    }
}
