//! Authenticated, semantic desktop controls for a phone companion.
//!
//! This module deliberately contains no shell commands or compositor-specific
//! dispatch strings.  The host adapter translates the small action vocabulary
//! into allowlisted native operations.

use base64::Engine;
use serde::{Deserialize, Serialize};

#[cfg(test)]
#[path = "companion_asset_tests.rs"]
mod asset_tests;

pub mod assets;
pub use assets::CompanionAssetBatch;

/// Stable semantic identity for a companion action. The wire format remains a
/// string so older clients can continue sending actions, while host code can
/// authorize a closed set of known actions before dispatching them.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CompanionActionKind {
    Snapshot,
    Assets,
    FocusedPreview,
    Video,
    EncoderMode,
    PerformanceActivity,
    Workspace,
    FocusWindow,
    MoveWindowToWorkspace,
    ReorderWindow,
    ResizeWindow,
    FullscreenWindow,
    FloatingWindow,
    CloseWindow,
    PasteText,
    RemoteKey,
    Shortcut,
    FocusLeft,
    FocusRight,
    FocusUp,
    FocusDown,
    WorkspaceNext,
    WorkspacePrevious,
    Fullscreen,
    Floating,
    Menu,
    ThemeMenu,
    SystemMenu,
    Scratchpad,
    Theme,
    MenuAction,
    /// Create or resize a headless Hyprland output sized to the client (`WIDTHxHEIGHT@SCALE`).
    VirtualDisplay,
    VirtualDisplayOff,
    /// Move one window onto the client-sized output and make it fill it.
    AppMode,
    Unknown,
}

/// Host capability needed to execute a semantic action. Capabilities are
/// evaluated from current host state at execution time; the client's snapshot
/// is only a hint for rendering controls.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CompanionCapability {
    Snapshot,
    FocusedPreview,
    Video,
    StreamPerformance,
    WorkspaceControl,
    WindowFocus,
    WindowMove,
    WindowArrangement,
    WindowState,
    PasteText,
    RemoteNavigation,
    Shortcut,
    SemanticControl,
    Theme,
    MenuAction,
}

/// Session permission required in addition to a host capability.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CompanionPermission {
    None,
    /// Read-only companion metadata, previews, and negotiated video.
    View,
    Input,
    Clipboard,
    InputAndClipboard,
    /// Direct file listing and transfer permission. This is also represented
    /// on the legacy control channel, but remains explicit in the companion
    /// policy vocabulary for future file actions.
    Files,
    /// Launch an installed application resolved by the host catalog.
    AppLaunch,
    /// Change the host theme or open its theme controls.
    Theme,
    /// Open or change non-administrative system controls.
    System,
    /// Perform host administration such as power or VPN operations.
    Admin,
}

impl CompanionPermission {
    pub const fn requires_input_lease(self) -> bool {
        matches!(self, Self::Input | Self::InputAndClipboard)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CompanionActionPolicy {
    pub capability: CompanionCapability,
    pub permission: CompanionPermission,
}

/// The lease commands are deliberately kept outside `CompanionActionKind`.
/// They are session-management messages handled by the host before semantic
/// dispatch, rather than compositor actions that a platform adapter executes.
pub const COMPANION_LEASE_ACQUIRE_ACTION: &str = "control_lease_acquire";
pub const COMPANION_LEASE_RENEW_ACTION: &str = "control_lease_renew";
pub const COMPANION_LEASE_RELEASE_ACTION: &str = "control_lease_release";

pub const COMPANION_LEASE_DEFAULT_TTL_MILLIS: u64 = 10_000;
pub const COMPANION_LEASE_MIN_TTL_MILLIS: u64 = 1_000;
pub const COMPANION_LEASE_MAX_TTL_MILLIS: u64 = 30_000;

/// The host associates this opaque epoch with the session that acquired the
/// lease. It is not a capability on its own: every mutation is still checked
/// against the current owner and expiry under the host-side mutex.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CompanionLease {
    pub owner_session_id: String,
    pub lease_id: u64,
    pub expires_at_millis: u64,
}

impl CompanionLease {
    pub fn is_active_at(&self, now_millis: u64) -> bool {
        now_millis < self.expires_at_millis
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CompanionLeaseError {
    InvalidSessionId,
    InvalidTtl,
    Busy,
    NotOwner,
    StaleLease,
    Expired,
}

impl CompanionLeaseError {
    pub const fn message(self) -> &'static str {
        match self {
            Self::InvalidSessionId => "invalid companion control lease session id",
            Self::InvalidTtl => "companion control lease ttl is outside the bounded range",
            Self::Busy => "companion control lease is held by another viewer",
            Self::NotOwner => "companion control lease is not owned by this viewer",
            Self::StaleLease => "companion control lease request is stale",
            Self::Expired => "companion control lease has expired",
        }
    }
}

/// Host-facing request parsed from the `target` of a lease action. The
/// session identity is deliberately supplied by the authenticated control
/// loop, never by this untrusted JSON payload.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CompanionLeaseCommand {
    Acquire { ttl_millis: u64 },
    Renew { ttl_millis: u64 },
    Release,
}

impl CompanionLeaseCommand {
    pub const fn ttl_millis(&self) -> Option<u64> {
        match self {
            Self::Acquire { ttl_millis } | Self::Renew { ttl_millis } => Some(*ttl_millis),
            Self::Release => None,
        }
    }

    pub fn validate_ttl(ttl_millis: u64) -> Result<(), CompanionLeaseError> {
        if (COMPANION_LEASE_MIN_TTL_MILLIS..=COMPANION_LEASE_MAX_TTL_MILLIS).contains(&ttl_millis) {
            Ok(())
        } else {
            Err(CompanionLeaseError::InvalidTtl)
        }
    }
}

impl CompanionActionKind {
    pub fn from_wire(value: &str) -> Self {
        match value {
            "snapshot" => Self::Snapshot,
            "assets" => Self::Assets,
            "encoder_mode" => Self::EncoderMode,
            "performance_activity" => Self::PerformanceActivity,
            "focused_preview" => Self::FocusedPreview,
            "video" | "video_intent" => Self::Video,
            "workspace" => Self::Workspace,
            "focus_window" => Self::FocusWindow,
            "move_window_to_workspace" => Self::MoveWindowToWorkspace,
            "reorder_window" => Self::ReorderWindow,
            "resize_window" => Self::ResizeWindow,
            "fullscreen_window" => Self::FullscreenWindow,
            "floating_window" => Self::FloatingWindow,
            "close_window" => Self::CloseWindow,
            "paste_text" => Self::PasteText,
            "remote_key" => Self::RemoteKey,
            "shortcut" => Self::Shortcut,
            "focus_left" => Self::FocusLeft,
            "focus_right" => Self::FocusRight,
            "focus_up" => Self::FocusUp,
            "focus_down" => Self::FocusDown,
            "workspace_next" => Self::WorkspaceNext,
            "workspace_previous" => Self::WorkspacePrevious,
            "fullscreen" => Self::Fullscreen,
            "floating" => Self::Floating,
            "menu" => Self::Menu,
            "theme_menu" => Self::ThemeMenu,
            "system_menu" => Self::SystemMenu,
            "scratchpad" => Self::Scratchpad,
            "theme" => Self::Theme,
            "menu_action" => Self::MenuAction,
            "virtual_display" => Self::VirtualDisplay,
            "virtual_display_off" => Self::VirtualDisplayOff,
            "app_mode" => Self::AppMode,
            _ => Self::Unknown,
        }
    }

    pub const fn policy(self) -> CompanionActionPolicy {
        use CompanionActionKind::*;
        match self {
            Snapshot | Assets => CompanionActionPolicy {
                capability: CompanionCapability::Snapshot,
                permission: CompanionPermission::View,
            },
            FocusedPreview => CompanionActionPolicy {
                capability: CompanionCapability::FocusedPreview,
                permission: CompanionPermission::View,
            },
            Video => CompanionActionPolicy {
                capability: CompanionCapability::Video,
                permission: CompanionPermission::View,
            },
            EncoderMode | PerformanceActivity => CompanionActionPolicy {
                capability: CompanionCapability::StreamPerformance,
                permission: CompanionPermission::Input,
            },
            Workspace | WorkspaceNext | WorkspacePrevious => CompanionActionPolicy {
                capability: CompanionCapability::WorkspaceControl,
                permission: CompanionPermission::Input,
            },
            FocusWindow => CompanionActionPolicy {
                capability: CompanionCapability::WindowFocus,
                permission: CompanionPermission::Input,
            },
            MoveWindowToWorkspace => CompanionActionPolicy {
                capability: CompanionCapability::WindowMove,
                permission: CompanionPermission::Input,
            },
            ReorderWindow | ResizeWindow => CompanionActionPolicy {
                capability: CompanionCapability::WindowArrangement,
                permission: CompanionPermission::Input,
            },
            FullscreenWindow | FloatingWindow | CloseWindow => CompanionActionPolicy {
                capability: CompanionCapability::WindowState,
                permission: CompanionPermission::Input,
            },
            PasteText => CompanionActionPolicy {
                capability: CompanionCapability::PasteText,
                permission: CompanionPermission::InputAndClipboard,
            },
            RemoteKey => CompanionActionPolicy {
                capability: CompanionCapability::RemoteNavigation,
                permission: CompanionPermission::Input,
            },
            Shortcut => CompanionActionPolicy {
                capability: CompanionCapability::Shortcut,
                permission: CompanionPermission::Input,
            },
            FocusLeft | FocusRight | FocusUp | FocusDown | Fullscreen | Floating => {
                CompanionActionPolicy {
                    capability: CompanionCapability::SemanticControl,
                    permission: CompanionPermission::Input,
                }
            }
            Menu => CompanionActionPolicy {
                capability: CompanionCapability::SemanticControl,
                permission: CompanionPermission::System,
            },
            ThemeMenu => CompanionActionPolicy {
                capability: CompanionCapability::SemanticControl,
                permission: CompanionPermission::Theme,
            },
            SystemMenu => CompanionActionPolicy {
                capability: CompanionCapability::SemanticControl,
                permission: CompanionPermission::System,
            },
            Scratchpad => CompanionActionPolicy {
                capability: CompanionCapability::SemanticControl,
                permission: CompanionPermission::Input,
            },
            Theme => CompanionActionPolicy {
                capability: CompanionCapability::Theme,
                permission: CompanionPermission::Theme,
            },
            MenuAction => CompanionActionPolicy {
                capability: CompanionCapability::MenuAction,
                permission: CompanionPermission::AppLaunch,
            },
            VirtualDisplay | VirtualDisplayOff | AppMode => CompanionActionPolicy {
                capability: CompanionCapability::SemanticControl,
                permission: CompanionPermission::Input,
            },
            Unknown => CompanionActionPolicy {
                capability: CompanionCapability::Snapshot,
                permission: CompanionPermission::None,
            },
        }
    }
}

/// Validated request correlation token. It deliberately remains a transparent
/// helper over the legacy `request_id` JSON field.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct CompanionCorrelationId(String);

impl CompanionCorrelationId {
    pub fn parse(value: &str) -> Result<Self, String> {
        let length = value.chars().count();
        if value.is_empty() || length > 128 || value.chars().any(char::is_control) {
            return Err("invalid companion request correlation id".to_owned());
        }
        Ok(Self(value.to_owned()))
    }

    pub fn as_str(&self) -> &str {
        &self.0
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct CompanionRequest {
    pub request_id: String,
    pub action: CompanionAction,
}

impl CompanionRequest {
    pub fn correlation_id(&self) -> Result<CompanionCorrelationId, String> {
        CompanionCorrelationId::parse(&self.request_id)
    }

    /// Validate the parts of a request that are later used by a host adapter.
    /// The transport frame is bounded separately; these limits prevent a
    /// valid-but-hostile JSON value from becoming an oversized compositor,
    /// clipboard, or audit operation.
    pub fn validate(&self) -> Result<(), String> {
        self.correlation_id()?;
        self.action.validate_wire()?;
        Ok(())
    }

    pub fn control_lease_command(&self) -> Result<Option<CompanionLeaseCommand>, String> {
        self.action.control_lease_command()
    }
}

/// Stable semantic identity for a request payload. This is deliberately kept
/// outside the wire model so legacy clients continue to send the same
/// `request_id` and action fields while hosts can reject ambiguous retries.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct CompanionActionFingerprint {
    pub action_id: Option<String>,
    pub action_type: String,
    pub target: Option<String>,
    pub generation: Option<u64>,
    pub revision: Option<u64>,
    pub expected_target: Option<String>,
    pub expected_target_generation: Option<u64>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct CompanionAction {
    #[serde(rename = "type")]
    pub action_type: String,
    /// Stable client-generated identity for retrying one semantic mutation.
    /// Legacy clients omit it and continue using the host-generated request id.
    #[serde(rename = "action_id", default, skip_serializing_if = "Option::is_none")]
    pub action_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub target: Option<String>,
    /// Optional snapshot token. Omitted by older clients, in which case the
    /// host preserves legacy behavior and performs its live target checks.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub generation: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub revision: Option<u64>,
    /// Per-session subscription to host-notification CONTENT. Absent
    /// (legacy clients) or `false` means the host itself omits titles,
    /// summaries, and bodies from that session's snapshot responses — only
    /// an explicit `true` subscribes. Ids, app names, the notification
    /// count, and provider availability always flow so a consent-less
    /// client keeps its indicator.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub notification_content: Option<bool>,
    /// Target-bound paste (optional): the focused-window ADDRESS the sender
    /// keyed the submission by. When present, the host refuses the paste
    /// unless that exact window is still focused, answering with a typed
    /// stale-destination rejection that names the current focus. Legacy
    /// actions without the field behave as today (no destination binding).
    #[serde(
        rename = "expected_target",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub expected_target: Option<String>,
    /// Host desktop generation the [`CompanionAction::expected_target`]
    /// identity was captured from; matched exactly (see
    /// [`validate_paste_destination`]).
    #[serde(
        rename = "expected_target_generation",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub expected_target_generation: Option<u64>,
    /// Content reuse hint only; never part of mutation identity or authorization.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub known_catalog_revision: Option<String>,
}

impl CompanionAction {
    pub fn kind(&self) -> CompanionActionKind {
        CompanionActionKind::from_wire(&self.action_type)
    }

    pub fn policy(&self) -> CompanionActionPolicy {
        self.kind().policy()
    }

    pub fn validated_action_id(&self) -> Result<Option<String>, String> {
        self.action_id
            .as_deref()
            .map(CompanionCorrelationId::parse)
            .transpose()
            .map(|value| value.map(|id| id.0))
    }

    pub fn validate_wire(&self) -> Result<(), String> {
        validate_text("companion action type", &self.action_type, 64)?;
        self.validated_action_id()?;
        if let Some(revision) = self.known_catalog_revision.as_deref() {
            validate_text("known catalog revision", revision, 128)?;
        }
        if let Some(target) = self.target.as_deref() {
            if target.len() > MAX_COMPANION_TARGET_BYTES || target.contains('\0') {
                return Err("companion action target exceeds the bounded limit".to_owned());
            }
        }
        if let Some(expected) = self.expected_target.as_deref() {
            if expected.len() > MAX_COMPANION_TARGET_BYTES || expected.contains('\0') {
                return Err("companion action expected target exceeds the bounded limit".to_owned());
            }
        }
        Ok(())
    }

    /// Return the complete action identity used for bounded replay
    /// protection. Snapshot tokens are included so the same request id cannot
    /// silently move from one desktop revision to another.
    pub fn fingerprint(&self) -> CompanionActionFingerprint {
        CompanionActionFingerprint {
            action_id: self.action_id.clone(),
            action_type: self.action_type.clone(),
            target: self.target.clone(),
            generation: self.generation,
            revision: self.revision,
            expected_target: self.expected_target.clone(),
            expected_target_generation: self.expected_target_generation,
        }
    }

    /// Whether the sending session subscribed to notification CONTENT.
    /// Legacy-shaped requests (no field) and explicit `false` both count as
    /// unsubscribed: content is opt-in per request, fail-closed.
    pub fn subscribes_to_notification_content(&self) -> bool {
        self.notification_content == Some(true)
    }

    pub fn control_lease_command(&self) -> Result<Option<CompanionLeaseCommand>, String> {
        let is_acquire = self.action_type == COMPANION_LEASE_ACQUIRE_ACTION;
        let is_renew = self.action_type == COMPANION_LEASE_RENEW_ACTION;
        let is_release = self.action_type == COMPANION_LEASE_RELEASE_ACTION;
        if !is_acquire && !is_renew && !is_release {
            return Ok(None);
        }

        #[derive(Default, Deserialize)]
        struct LeaseTarget {
            ttl_millis: Option<u64>,
        }

        let target = self.target.as_deref().unwrap_or("{}");
        if target.len() > 256 {
            return Err("companion control lease payload is too large".to_owned());
        }
        let target: LeaseTarget = serde_json::from_str(target)
            .map_err(|_| "invalid companion control lease payload".to_owned())?;
        let ttl_millis = target
            .ttl_millis
            .unwrap_or(COMPANION_LEASE_DEFAULT_TTL_MILLIS);

        let command = if is_acquire {
            CompanionLeaseCommand::Acquire { ttl_millis }
        } else if is_renew {
            CompanionLeaseCommand::Renew { ttl_millis }
        } else {
            CompanionLeaseCommand::Release
        };
        if let Some(ttl_millis) = command.ttl_millis() {
            CompanionLeaseCommand::validate_ttl(ttl_millis)
                .map_err(|error| error.message().to_owned())?;
        }
        Ok(Some(command))
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct CompanionResponse {
    pub request_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub snapshot: Option<DesktopCompanionSnapshot>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    /// Optional outcome for a semantic action. Older hosts and read-only
    /// snapshot responses omit this field so the existing wire contract is
    /// unchanged for legacy peers.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub outcome: Option<CompanionActionOutcome>,
    /// Echo of the request's action-supplied operation id (`action_id`), so a
    /// client can correlate an acknowledgment with the exact submission that
    /// caused it — a retried submission carries a fresh id and therefore never
    /// matches the old one. Older hosts omit the field.
    #[serde(
        rename = "operation_id",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub operation_id: Option<String>,
    /// Typed reason a request exceeded a documented wire limit, instead of the
    /// free-form error string (or a silent drop). Carries which limit was hit
    /// and its actual value so clients can show the exact number.
    #[serde(
        rename = "limit_error",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub limit_error: Option<CompanionLimitError>,
    /// Typed refusal of a target-bound paste whose destination no longer
    /// matches: names the window that IS focused (absent when none could be
    /// confirmed) and the current desktop generation, so the client can offer
    /// an explicit re-target instead of silently pasting elsewhere.
    #[serde(
        rename = "stale_destination",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub stale_destination: Option<CompanionStaleDestination>,
    /// Bounded read-only asset reply, separate from desktop state.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub asset_batch: Option<CompanionAssetBatch>,
}

/// The host-named current destination carried by a stale-destination refusal.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct CompanionStaleDestination {
    #[serde(
        rename = "current_target",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub current_target: Option<String>,
    #[serde(rename = "current_generation", default)]
    pub current_generation: u64,
}

/// Validate a target-bound paste's expected destination against the host's
/// current focused window. The ADDRESS must match exactly, and so must the
/// desktop GENERATION when the client supplied one: the generation is a
/// random per-continuity identity (re-randomized on host restart and whenever
/// the compositor event stream loses continuity), so "within tolerance"
/// matching is meaningless — any drift means a different desktop epoch and
/// the address alone must not authorize a paste. A mismatch (or an
/// unconfirmable focus) returns the host-named current destination so the
/// caller can build a typed [`CompanionResponse::stale_destination`]
/// rejection; actions without an expected target skip this check entirely.
pub fn validate_paste_destination(
    expected_target: &str,
    expected_generation: Option<u64>,
    current_target: Option<&str>,
    current_generation: u64,
) -> Result<(), CompanionStaleDestination> {
    let current = || CompanionStaleDestination {
        current_target: current_target.map(str::to_owned),
        current_generation,
    };
    if current_target != Some(expected_target) {
        return Err(current());
    }
    if let Some(expected_generation) = expected_generation {
        if expected_generation != current_generation {
            return Err(current());
        }
    }
    Ok(())
}

/// Which bounded companion wire limit a request exceeded.
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum CompanionWireLimit {
    /// The serialized request envelope (JSON bytes).
    Request,
    /// The text payload of a text action (`paste_text` today).
    Text,
}

/// Typed limit rejection: which limit was hit and its actual value.
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
pub struct CompanionLimitError {
    pub limit: CompanionWireLimit,
    pub max_bytes: usize,
}

impl CompanionLimitError {
    pub fn request(max_bytes: usize) -> Self {
        Self {
            limit: CompanionWireLimit::Request,
            max_bytes,
        }
    }

    pub fn text(max_bytes: usize) -> Self {
        Self {
            limit: CompanionWireLimit::Text,
            max_bytes,
        }
    }

    pub fn message(&self) -> String {
        match self.limit {
            CompanionWireLimit::Request => format!(
                "companion request exceeds the {}-byte wire limit",
                self.max_bytes
            ),
            CompanionWireLimit::Text => {
                format!("text exceeds the {}-byte companion limit", self.max_bytes)
            }
        }
    }
}

/// Bounded result vocabulary for one authenticated companion action.
///
/// `accepted` means the host dispatched the request and returned a current
/// snapshot, not that the compositor has necessarily settled the mutation.
/// `applied` is reserved for paths that can verify the requested state before
/// responding. `running` is available for asynchronous operations whose final
/// state is reported by a later snapshot; this slice does not invent such a
/// claim for synchronous dispatches.
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum CompanionActionOutcome {
    Accepted,
    Running,
    Applied,
    Rejected,
    Failed,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct StreamPerformanceSnapshot {
    pub modes: Vec<String>,
    pub mode: String,
    pub generation: u64,
    pub width: u32,
    pub height: u32,
    pub fps: u32,
    pub bitrate_kbps: u32,
    pub elapsed_us: u64,
    pub encoded_frames: u64,
    pub encoded_bytes: u64,
    pub encode_time_us: u64,
    pub error: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct DesktopCompanionSnapshot {
    /// Identity of the complete static catalog, independent from desktop tokens.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub catalog_revision: Option<String>,
    /// The request acknowledged this exact catalog; its sections are omitted.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub catalog_unchanged: bool,
    /// Initial menu build is pending; an empty menu is not yet authoritative.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub menu_loading: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub stream_performance: Option<StreamPerformanceSnapshot>,
    pub schema: u32,
    pub supported: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub message: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub theme: Option<CompanionTheme>,
    pub workspaces: Vec<CompanionWorkspace>,
    pub windows: Vec<CompanionWindow>,
    pub shortcuts: Vec<CompanionShortcut>,
    /// Every keyboard binding in the host's default submap, for display and for the
    /// client to press as a key chord. Never dispatched by the host from this list.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub keybinds: Vec<CompanionKeybind>,
    /// The client-sized headless output, while one exists.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub virtual_display: Option<CompanionVirtualDisplay>,
    /// True while the host's lock screen (hyprlock) is up.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub locked: bool,
    /// The host's current desktop notifications, newest first. Best effort: empty when
    /// the notification daemon can't be read.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub notifications: Vec<CompanionNotification>,
    /// False when the notification daemon could not be read (makoctl missing, timed
    /// out, oversized, or an unrecognized listing shape) — provider unavailable, not
    /// silently empty. ALWAYS serialized, both values: skipping `false` would make
    /// provider-unavailable collapse back to the legacy-omitted form. The
    /// `default_true` deserialization default stays, so an older host that omits
    /// the field still reads as available — possibly with an empty list.
    #[serde(default = "default_true")]
    pub notifications_available: bool,
    #[serde(default)]
    pub menu: Vec<CompanionMenuItem>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub operation: Option<CompanionOperation>,
    #[serde(default)]
    pub capabilities: Vec<String>,
    pub video_enabled: bool,
    /// Optional host-provided assets. Absent on older hosts and when the host
    /// cannot provide a safe capture; clients must keep the text fallback.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub focused_preview: Option<CompanionPreview>,
    /// Optional logical-pixel viewport of the host workspace. Older hosts omit
    /// this metadata; clients should keep their existing viewport behavior.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub workspace_viewport: Option<DesktopCompanionViewport>,
    /// Host instance identity. Zero is the backward-compatible value for
    /// snapshots produced by older hosts.
    #[serde(default, skip_serializing_if = "is_zero")]
    pub generation: u64,
    /// Monotonic host-state revision within a generation. Zero means that the
    /// host did not provide a revision token.
    #[serde(default, skip_serializing_if = "is_zero")]
    pub revision: u64,
}

impl DesktopCompanionSnapshot {
    /// Opt-in wire projection, applied after authoritative desktop reconciliation.
    pub fn project_catalog(&mut self, known_revision: Option<&str>) -> serde_json::Result<()> {
        let bytes = serde_json::to_vec(&(
            &self.theme,
            &self.menu,
            &self.keybinds,
            &self.shortcuts,
            &self.capabilities,
        ))?;
        // A content reuse key, never an authorization token. Both lanes and
        // length include the actual icon bytes as well as catalog metadata.
        let mut first = 0xcbf29ce484222325u64;
        let mut second = 0x84222325cbf29ce4u64;
        for byte in &bytes {
            first ^= u64::from(*byte);
            first = first.wrapping_mul(0x100000001b3);
            second ^= u64::from(*byte).rotate_left(13);
            second = second.wrapping_mul(0x100000001b3 ^ 0x9e3779b97f4a7c15);
        }
        let revision = format!("catalog-v1-{first:016x}{second:016x}-{}", bytes.len());
        self.catalog_unchanged = known_revision == Some(revision.as_str());
        self.catalog_revision = Some(revision);
        if self.catalog_unchanged {
            self.theme = None;
            self.menu.clear();
            self.keybinds.clear();
            self.shortcuts.clear();
            self.capabilities.clear();
        }
        Ok(())
    }
}

fn is_zero(value: &u64) -> bool {
    *value == 0
}

fn default_true() -> bool {
    true
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct DesktopCompanionViewport {
    /// Logical-pixel bounds, rounded by the host before serialization.
    pub x: i32,
    pub y: i32,
    pub width: i32,
    pub height: i32,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct CompanionPreview {
    /// `unsupported`, `empty`, or `ready`; this distinguishes capability from
    /// an available-but-empty result without pretending to capture hidden windows.
    pub status: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub window_address: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub asset: Option<CompanionAsset>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct CompanionAsset {
    pub kind: String,
    pub mime_type: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub data_base64: String,
    pub width: u32,
    pub height: u32,
    /// Stable content address for clients that keep decoded assets between
    /// snapshots. Older hosts omit this field and continue to carry the
    /// complete legacy payload above.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub hash: Option<String>,
    /// Host-local source revision used to invalidate an identity without
    /// changing the legacy asset payload contract.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub revision: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct CompanionOperation {
    pub label: String,
    pub status: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub message: Option<String>,
}

/// A phone-navigable Omarchy menu row. The host constructs these rows from
/// verified metadata and only attaches actions from its semantic allowlist.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct CompanionMenuItem {
    pub id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub parent_id: Option<String>,
    pub label: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub description: Option<String>,
    /// Optional bounded PNG resolved from the host's XDG desktop entry.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub icon: Option<CompanionAsset>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub action: Option<CompanionAction>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct CompanionTheme {
    pub name: String,
    pub background: String,
    pub foreground: String,
    pub accent: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct CompanionWorkspace {
    pub id: i32,
    pub name: String,
    pub active: bool,
    pub windows: u32,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct CompanionWindow {
    pub address: String,
    pub title: String,
    pub app: String,
    pub workspace_id: i32,
    pub focused: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub x: Option<i32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub y: Option<i32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub width: Option<i32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub height: Option<i32>,
    #[serde(default)]
    pub floating: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub icon: Option<CompanionAsset>,
}

/// A headless output Lumina created to match the client's screen.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct CompanionVirtualDisplay {
    pub name: String,
    pub width: u32,
    pub height: u32,
    /// Scale in hundredths: 200 is 2x.
    pub scale_percent: u32,
}

/// A desktop notification on the host.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct CompanionNotification {
    pub id: u32,
    pub app: String,
    pub summary: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub body: String,
}

/// One host key binding: modifiers such as `SUPER`/`SHIFT`, the key name as Hyprland
/// reports it (`RETURN`, `B`, `XF86AudioRaiseVolume`), and its description.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct CompanionKeybind {
    pub modifiers: Vec<String>,
    pub key: String,
    pub description: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct CompanionShortcut {
    pub id: String,
    pub label: String,
    pub shortcut: String,
}

impl CompanionResponse {
    /// A synchronously verified session action that needs no desktop snapshot.
    pub fn applied(request_id: impl Into<String>) -> Self {
        Self {
            request_id: request_id.into(),
            snapshot: None,
            error: None,
            outcome: Some(CompanionActionOutcome::Applied),
            operation_id: None,
            limit_error: None,
            stale_destination: None,
            asset_batch: None,
        }
    }

    pub fn correlation_id(&self) -> Result<CompanionCorrelationId, String> {
        CompanionCorrelationId::parse(&self.request_id)
    }

    pub fn error(request_id: impl Into<String>, error: impl Into<String>) -> Self {
        Self {
            request_id: request_id.into(),
            snapshot: None,
            error: Some(error.into()),
            outcome: None,
            operation_id: None,
            limit_error: None,
            stale_destination: None,
            asset_batch: None,
        }
    }

    pub fn rejected(request_id: impl Into<String>, error: impl Into<String>) -> Self {
        Self {
            request_id: request_id.into(),
            snapshot: None,
            error: Some(error.into()),
            outcome: Some(CompanionActionOutcome::Rejected),
            operation_id: None,
            limit_error: None,
            stale_destination: None,
            asset_batch: None,
        }
    }

    pub fn failed(request_id: impl Into<String>, error: impl Into<String>) -> Self {
        Self {
            request_id: request_id.into(),
            snapshot: None,
            error: Some(error.into()),
            outcome: Some(CompanionActionOutcome::Failed),
            operation_id: None,
            limit_error: None,
            stale_destination: None,
            asset_batch: None,
        }
    }

    pub fn with_snapshot(
        request_id: impl Into<String>,
        snapshot: DesktopCompanionSnapshot,
        outcome: Option<CompanionActionOutcome>,
    ) -> Self {
        Self {
            request_id: request_id.into(),
            snapshot: Some(snapshot),
            error: None,
            outcome,
            operation_id: None,
            limit_error: None,
            stale_destination: None,
            asset_batch: None,
        }
    }

    /// Typed rejection for a request that exceeded a documented wire limit.
    /// Unlike [`CompanionResponse::rejected`], the client learns which limit
    /// was hit and its actual value instead of a generic string — or nothing.
    pub fn limit_rejected(request_id: impl Into<String>, limit: CompanionLimitError) -> Self {
        Self {
            request_id: request_id.into(),
            snapshot: None,
            error: Some(limit.message()),
            outcome: Some(CompanionActionOutcome::Rejected),
            operation_id: None,
            limit_error: Some(limit),
            stale_destination: None,
            asset_batch: None,
        }
    }

    /// Typed rejection of a target-bound paste whose destination no longer
    /// matches. Carries the host-named current focus so the client can offer
    /// an explicit re-target; never dispatches the paste.
    pub fn stale_destination(
        request_id: impl Into<String>,
        current_target: Option<String>,
        current_generation: u64,
    ) -> Self {
        Self {
            request_id: request_id.into(),
            snapshot: None,
            error: Some("stale paste destination: the bound window is not focused".to_owned()),
            outcome: Some(CompanionActionOutcome::Rejected),
            operation_id: None,
            limit_error: None,
            asset_batch: None,
            stale_destination: Some(CompanionStaleDestination {
                current_target,
                current_generation,
            }),
        }
    }

    /// Validate host metadata after JSON deserialization. A control frame has
    /// a byte limit, but arrays and base64 fields still need protocol-level
    /// bounds before a client renders or decodes them.
    pub fn validate(&self) -> Result<(), String> {
        self.correlation_id()?;
        if let Some(error) = self.error.as_deref() {
            validate_text("companion error", error, MAX_COMPANION_TEXT_CHARS)?;
        }
        if let Some(batch) = self.asset_batch.as_ref() {
            if self.snapshot.is_some() {
                return Err("asset reply must not carry desktop state".into());
            }
            batch.validate()?;
        }
        let Some(snapshot) = self.snapshot.as_ref() else {
            return Ok(());
        };
        if snapshot.workspaces.len() > MAX_COMPANION_ITEMS
            || snapshot.windows.len() > MAX_COMPANION_ITEMS
            || snapshot.shortcuts.len() > MAX_COMPANION_ITEMS
            || snapshot.menu.len() > MAX_COMPANION_MENU_ITEMS
            || snapshot.capabilities.len() > MAX_COMPANION_ITEMS
        {
            return Err("companion snapshot contains too many metadata items".to_owned());
        }
        if let Some(message) = snapshot.message.as_deref() {
            validate_text(
                "companion snapshot message",
                message,
                MAX_COMPANION_TEXT_CHARS,
            )?;
        }
        if let Some(theme) = snapshot.theme.as_ref() {
            validate_text(
                "companion theme name",
                &theme.name,
                MAX_COMPANION_TEXT_CHARS,
            )?;
            validate_text("companion theme background", &theme.background, 128)?;
            validate_text("companion theme foreground", &theme.foreground, 128)?;
            validate_text("companion theme accent", &theme.accent, 128)?;
        }
        for workspace in &snapshot.workspaces {
            validate_text(
                "companion workspace name",
                &workspace.name,
                MAX_COMPANION_TEXT_CHARS,
            )?;
        }
        for window in &snapshot.windows {
            validate_text(
                "companion window address",
                &window.address,
                MAX_COMPANION_TEXT_CHARS,
            )?;
            validate_text(
                "companion window title",
                &window.title,
                MAX_COMPANION_TEXT_CHARS,
            )?;
            validate_text(
                "companion window app",
                &window.app,
                MAX_COMPANION_TEXT_CHARS,
            )?;
            validate_optional_asset(window.icon.as_ref())?;
        }
        for shortcut in &snapshot.shortcuts {
            validate_text(
                "companion shortcut id",
                &shortcut.id,
                MAX_COMPANION_TEXT_CHARS,
            )?;
            validate_text(
                "companion shortcut label",
                &shortcut.label,
                MAX_COMPANION_TEXT_CHARS,
            )?;
            validate_text(
                "companion shortcut",
                &shortcut.shortcut,
                MAX_COMPANION_TEXT_CHARS,
            )?;
        }
        for item in &snapshot.menu {
            validate_text("companion menu id", &item.id, MAX_COMPANION_TEXT_CHARS)?;
            validate_optional_text("companion menu parent", item.parent_id.as_deref())?;
            validate_text(
                "companion menu label",
                &item.label,
                MAX_COMPANION_TEXT_CHARS,
            )?;
            validate_optional_text("companion menu description", item.description.as_deref())?;
            validate_optional_asset(item.icon.as_ref())?;
            if let Some(action) = item.action.as_ref() {
                action.validate_wire()?;
            }
        }
        if let Some(operation) = snapshot.operation.as_ref() {
            validate_text(
                "companion operation label",
                &operation.label,
                MAX_COMPANION_TEXT_CHARS,
            )?;
            validate_text("companion operation status", &operation.status, 64)?;
            validate_optional_text("companion operation message", operation.message.as_deref())?;
        }
        for capability in &snapshot.capabilities {
            validate_text("companion capability", capability, 64)?;
        }
        if let Some(preview) = snapshot.focused_preview.as_ref() {
            validate_text("companion preview status", &preview.status, 64)?;
            validate_optional_text(
                "companion preview window",
                preview.window_address.as_deref(),
            )?;
            validate_optional_asset(preview.asset.as_ref())?;
        }
        Ok(())
    }
}

pub const MAX_COMPANION_ITEMS: usize = 256;
pub const MAX_COMPANION_MENU_ITEMS: usize = 1024;
pub const MAX_COMPANION_TEXT_CHARS: usize = 512;
pub const MAX_COMPANION_TARGET_BYTES: usize = 16 * 1024;
pub const MAX_COMPANION_ASSET_BASE64_BYTES: usize = 512 * 1024;
pub const MAX_COMPANION_ASSET_DIMENSION: u32 = 2048;

/// Hard cap on one serialized companion request — the whole JSON envelope
/// (`request_id`, action wrapper, and escaped payloads). This is the wire
/// contract enforced by the host's companion dispatch; larger requests are
/// answered with a typed [`CompanionLimitError`] carrying this value, never a
/// silent drop.
pub const COMPANION_MAX_REQUEST_BYTES: usize = 4096;

/// Text a client may submit in one companion text action (`paste_text`
/// today). Kept safely under [`COMPANION_MAX_REQUEST_BYTES`] so the JSON
/// envelope — request id, action fields, and escaping — always fits. Clients
/// pre-validate against this constant; hosts enforce it with a typed
/// [`CompanionLimitError`] so an oversized submission still learns the limit.
pub const COMPANION_MAX_TEXT_BYTES: usize = 3500;

fn validate_text(label: &str, value: &str, max_chars: usize) -> Result<(), String> {
    if value.chars().count() > max_chars || value.contains('\0') {
        return Err(format!("{label} exceeds the bounded limit"));
    }
    Ok(())
}

fn validate_optional_text(label: &str, value: Option<&str>) -> Result<(), String> {
    if let Some(value) = value {
        validate_text(label, value, MAX_COMPANION_TEXT_CHARS)?;
    }
    Ok(())
}

fn validate_optional_asset(asset: Option<&CompanionAsset>) -> Result<(), String> {
    let Some(asset) = asset else {
        return Ok(());
    };
    validate_text("companion asset kind", &asset.kind, 64)?;
    validate_text("companion asset mime type", &asset.mime_type, 128)?;
    if asset.data_base64.len() > MAX_COMPANION_ASSET_BASE64_BYTES
        || asset.width > MAX_COMPANION_ASSET_DIMENSION
        || asset.height > MAX_COMPANION_ASSET_DIMENSION
        || asset.width == 0
        || asset.height == 0
    {
        return Err("companion asset exceeds the bounded limit".to_owned());
    }
    if let Some(hash) = asset.hash.as_deref() {
        if hash.len() > 128 || hash.is_empty() || !hash.bytes().all(|byte| byte.is_ascii_hexdigit())
        {
            return Err("companion asset hash is malformed".to_owned());
        }
    }
    if let Some(revision) = asset.revision.as_deref() {
        validate_text("companion asset revision", revision, 256)?;
    }
    if asset.data_base64.is_empty() {
        assets::validate_reference(asset)?;
    }
    base64::engine::general_purpose::STANDARD
        .decode(&asset.data_base64)
        .map_err(|_| "companion asset data is malformed".to_owned())?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn menu_icons_survive_the_native_response_round_trip() {
        let wire = serde_json::json!({
            "request_id": "menu-icons",
            "snapshot": {
                "schema": 1, "supported": true, "workspaces": [], "windows": [],
                "shortcuts": [], "video_enabled": false,
                "menu": [{"id": "apps.test", "label": "Test app", "icon": {
                    "kind": "app_icon", "mime_type": "image/png", "data_base64": "AQID",
                    "width": 16, "height": 16
                }}]
            }
        });
        let response: CompanionResponse = serde_json::from_value(wire.clone()).unwrap();
        let encoded = serde_json::to_value(response).unwrap();
        assert_eq!(
            encoded["snapshot"]["menu"][0]["icon"],
            wire["snapshot"]["menu"][0]["icon"]
        );
    }

    #[test]
    fn asset_hash_and_revision_are_optional_wire_metadata() {
        let legacy: CompanionAsset = serde_json::from_value(serde_json::json!({
            "kind": "app_icon",
            "mime_type": "image/png",
            "data_base64": "AQID",
            "width": 1,
            "height": 1
        }))
        .unwrap();
        assert_eq!(legacy.hash, None);
        assert_eq!(legacy.revision, None);

        let response = CompanionResponse {
            request_id: "asset-metadata".into(),
            snapshot: Some(DesktopCompanionSnapshot {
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
                menu: vec![CompanionMenuItem {
                    id: "app".into(),
                    parent_id: None,
                    label: "App".into(),
                    description: None,
                    icon: Some(CompanionAsset {
                        kind: "app_icon".into(),
                        mime_type: "image/png".into(),
                        data_base64: "AQID".into(),
                        width: 1,
                        height: 1,
                        hash: Some("0123456789abcdef".into()),
                        revision: Some("mtime:1".into()),
                    }),
                    action: None,
                }],
                operation: None,
                capabilities: vec![],
                video_enabled: false,
                focused_preview: None,
                workspace_viewport: None,
                generation: 0,
                revision: 0,
            }),
            error: None,
            outcome: None,
            operation_id: None,
            limit_error: None,
            stale_destination: None,
            asset_batch: None,
        };
        response.validate().unwrap();
        let encoded = serde_json::to_value(&response).unwrap();
        assert_eq!(
            encoded["snapshot"]["menu"][0]["icon"]["hash"],
            "0123456789abcdef"
        );
        assert_eq!(
            encoded["snapshot"]["menu"][0]["icon"]["revision"],
            "mtime:1"
        );
    }

    #[test]
    fn old_snapshot_defaults_overview_fields_and_new_geometry_round_trips() {
        let old = serde_json::json!({
            "schema":1,"supported":true,"workspaces":[],"shortcuts":[],"video_enabled":false,
            "windows":[{"address":"0xabc","title":"Terminal","app":"terminal","workspace_id":1,"focused":true}]
        });
        let mut snapshot: DesktopCompanionSnapshot = serde_json::from_value(old).unwrap();
        assert!(snapshot.capabilities.is_empty());
        assert_eq!(snapshot.windows[0].x, None);
        assert!(!snapshot.windows[0].floating);
        assert!(snapshot.windows[0].icon.is_none());
        assert!(snapshot.workspace_viewport.is_none());
        snapshot
            .capabilities
            .push("move_window_to_workspace".into());
        let window = &mut snapshot.windows[0];
        window.x = Some(-1920);
        window.y = Some(24);
        window.width = Some(1000);
        window.height = Some(800);
        window.floating = true;
        let encoded = serde_json::to_value(&snapshot).unwrap();
        assert_eq!(encoded["windows"][0]["x"], -1920);
        let decoded: DesktopCompanionSnapshot = serde_json::from_value(encoded).unwrap();
        assert_eq!(decoded, snapshot);
    }

    #[test]
    fn request_uses_wire_type_field() {
        let request = CompanionRequest {
            request_id: "r1".into(),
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
        };
        let value: serde_json::Value = serde_json::to_value(request).unwrap();
        assert_eq!(value["action"]["type"], "snapshot");
        assert!(value["action"].get("action_type").is_none());
        assert!(value["action"].get("generation").is_none());
        assert!(value["action"].get("revision").is_none());
    }

    #[test]
    fn workspace_viewport_is_optional_and_round_trips_logical_pixels() {
        let mut snapshot: DesktopCompanionSnapshot = serde_json::from_value(serde_json::json!({
            "schema": 1, "supported": true, "workspaces": [], "windows": [],
            "shortcuts": [], "video_enabled": false
        }))
        .unwrap();
        snapshot.workspace_viewport = Some(DesktopCompanionViewport {
            x: -1920,
            y: 24,
            width: 2560,
            height: 1440,
        });
        let encoded = serde_json::to_value(&snapshot).unwrap();
        assert_eq!(encoded["workspace_viewport"]["width"], 2560);
        let decoded: DesktopCompanionSnapshot = serde_json::from_value(encoded).unwrap();
        assert_eq!(decoded.workspace_viewport, snapshot.workspace_viewport);
    }

    #[test]
    fn response_round_trips_optional_snapshot() {
        let response = CompanionResponse {
            request_id: "r2".into(),
            snapshot: Some(DesktopCompanionSnapshot {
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
            }),
            error: None,
            outcome: None,
            operation_id: None,
            limit_error: None,
            stale_destination: None,
            asset_batch: None,
        };
        let decoded: CompanionResponse =
            serde_json::from_slice(&serde_json::to_vec(&response).unwrap()).unwrap();
        assert_eq!(decoded, response);
        let encoded = serde_json::to_value(response).unwrap();
        assert!(encoded["snapshot"].get("generation").is_none());
        assert!(encoded["snapshot"].get("revision").is_none());
    }

    #[test]
    fn companion_metadata_validation_rejects_unbounded_arrays_and_assets() {
        let too_many_windows = serde_json::json!({
            "request_id": "r3",
            "snapshot": {
                "schema": 1, "supported": true, "workspaces": [],
                "windows": (0..=MAX_COMPANION_ITEMS).map(|_| serde_json::json!({
                    "address": "0x1", "title": "title", "app": "app",
                    "workspace_id": 1, "focused": false
                })).collect::<Vec<_>>(),
                "shortcuts": [], "video_enabled": false
            }
        });
        let response: CompanionResponse = serde_json::from_value(too_many_windows).unwrap();
        assert!(response.validate().is_err());

        let oversized_asset = CompanionResponse {
            request_id: "r4".into(),
            snapshot: Some(DesktopCompanionSnapshot {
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
                focused_preview: Some(CompanionPreview {
                    status: "ready".into(),
                    window_address: None,
                    asset: Some(CompanionAsset {
                        kind: "preview".into(),
                        mime_type: "image/png".into(),
                        data_base64: "A".repeat(MAX_COMPANION_ASSET_BASE64_BYTES + 1),
                        width: 1,
                        height: 1,
                        hash: None,
                        revision: None,
                    }),
                }),
                workspace_viewport: None,
                generation: 0,
                revision: 0,
            }),
            error: None,
            outcome: None,
            operation_id: None,
            limit_error: None,
            stale_destination: None,
            asset_batch: None,
        };
        assert!(oversized_asset.validate().is_err());
    }

    #[test]
    fn action_outcome_is_optional_and_uses_stable_snake_case_values() {
        let legacy: CompanionResponse = serde_json::from_value(serde_json::json!({
            "request_id": "legacy",
            "snapshot": null,
            "error": "old response"
        }))
        .unwrap();
        assert_eq!(legacy.outcome, None);

        let response = CompanionResponse::with_snapshot(
            "accepted",
            serde_json::from_value(serde_json::json!({
                "schema": 1, "supported": true, "workspaces": [], "windows": [],
                "shortcuts": [], "video_enabled": false
            }))
            .unwrap(),
            Some(CompanionActionOutcome::Accepted),
        );
        let encoded = serde_json::to_value(response).unwrap();
        assert_eq!(encoded["outcome"], "accepted");
        assert!(
            serde_json::from_value::<CompanionResponse>(serde_json::json!({
                "request_id": "running",
                "outcome": "running"
            }))
            .unwrap()
            .outcome
                == Some(CompanionActionOutcome::Running)
        );
    }

    #[test]
    fn old_action_wire_defaults_to_no_snapshot_precondition() {
        let action: CompanionAction = serde_json::from_value(serde_json::json!({
            "type": "workspace", "target": "2"
        }))
        .unwrap();
        assert_eq!(action.generation, None);
        assert_eq!(action.revision, None);
        assert_eq!(action.kind(), CompanionActionKind::Workspace);
        assert_eq!(action.policy().permission, CompanionPermission::Input);
    }

    #[test]
    fn companion_actions_have_independent_permission_policies() {
        for wire in ["encoder_mode", "performance_activity"] {
            let policy = CompanionActionKind::from_wire(wire).policy();
            assert_eq!(policy.capability, CompanionCapability::StreamPerformance);
            assert_eq!(policy.permission, CompanionPermission::Input);
            assert!(policy.permission.requires_input_lease());
        }
        assert_eq!(
            CompanionActionKind::Snapshot.policy().permission,
            CompanionPermission::View
        );
        assert_eq!(
            CompanionActionKind::Video.policy().permission,
            CompanionPermission::View
        );
        assert_eq!(
            CompanionActionKind::Theme.policy().permission,
            CompanionPermission::Theme
        );
        assert_eq!(
            CompanionActionKind::ThemeMenu.policy().permission,
            CompanionPermission::Theme
        );
        assert_eq!(
            CompanionActionKind::SystemMenu.policy().permission,
            CompanionPermission::System
        );
        assert_eq!(
            CompanionActionKind::Scratchpad.policy().permission,
            CompanionPermission::Input
        );
        assert_eq!(
            CompanionActionKind::MenuAction.policy().permission,
            CompanionPermission::AppLaunch
        );
        assert_eq!(
            CompanionActionKind::ReorderWindow.policy().capability,
            CompanionCapability::WindowArrangement
        );
        assert_eq!(
            CompanionActionKind::ResizeWindow.policy().permission,
            CompanionPermission::Input
        );
        assert_eq!(
            CompanionActionKind::FullscreenWindow.policy().capability,
            CompanionCapability::WindowState
        );
        assert_eq!(
            CompanionActionKind::FloatingWindow.policy().permission,
            CompanionPermission::Input
        );
        assert!(!CompanionPermission::View.requires_input_lease());
        assert!(CompanionPermission::Input.requires_input_lease());
    }

    #[test]
    fn correlation_id_is_validated_without_changing_wire_shape() {
        let request = CompanionRequest {
            request_id: "request-1".into(),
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
        };
        assert_eq!(request.correlation_id().unwrap().as_str(), "request-1");
        assert!(CompanionCorrelationId::parse("bad\nrequest").is_err());
    }

    #[test]
    fn action_fingerprint_includes_payload_and_snapshot_tokens() {
        let action = CompanionAction {
            action_type: "move_window_to_workspace".into(),
            action_id: Some("action-7".into()),
            target: Some("0xabc@3".into()),
            generation: Some(7),
            revision: Some(11),
            notification_content: None,
            expected_target: Some("0xdef".into()),
            expected_target_generation: Some(9),
            known_catalog_revision: None,
        };
        assert_eq!(
            action.fingerprint(),
            CompanionActionFingerprint {
                action_id: Some("action-7".into()),
                action_type: "move_window_to_workspace".into(),
                target: Some("0xabc@3".into()),
                generation: Some(7),
                revision: Some(11),
                expected_target: Some("0xdef".into()),
                expected_target_generation: Some(9),
            }
        );
    }

    #[test]
    fn catalog_hint_is_bounded_optional_and_independent_of_mutation_identity() {
        let original: CompanionAction = serde_json::from_value(serde_json::json!({
            "type": "remote_key", "target": "down", "action_id": "command-1",
            "generation": 7, "revision": 11
        }))
        .unwrap();
        assert!(!serde_json::to_value(&original)
            .unwrap()
            .as_object()
            .unwrap()
            .contains_key("known_catalog_revision"));
        let mut acknowledged = original.clone();
        acknowledged.known_catalog_revision = Some("catalog-v1-abc".into());
        assert!(acknowledged.validate_wire().is_ok());
        assert_eq!(original.fingerprint(), acknowledged.fingerprint());
        for invalid in ["x".repeat(129), "catalog\0revision".into()] {
            acknowledged.known_catalog_revision = Some(invalid);
            assert!(acknowledged.validate_wire().is_err());
        }
    }

    #[test]
    fn paste_destination_validation_matches_address_and_generation_exactly() {
        use super::validate_paste_destination;

        // Matching address and generation: the paste may proceed.
        assert!(validate_paste_destination("0xabc", Some(7), Some("0xabc"), 7).is_ok());
        // An absent generation still binds the address alone.
        assert!(validate_paste_destination("0xabc", None, Some("0xabc"), 99).is_ok());

        // Stale address: typed refusal carrying the current focus.
        let stale = validate_paste_destination("0xabc", Some(7), Some("0xdef"), 7).unwrap_err();
        assert_eq!(stale.current_target.as_deref(), Some("0xdef"));
        assert_eq!(stale.current_generation, 7);

        // Unconfirmable focus (no compositor answer): refusal with no target.
        let unconfirmed = validate_paste_destination("0xabc", Some(7), None, 7).unwrap_err();
        assert_eq!(unconfirmed.current_target, None);

        // Different desktop generation (host restarted / event continuity
        // lost): the generation is a random identity, so exact match only.
        let generation_drift =
            validate_paste_destination("0xabc", Some(7), Some("0xabc"), 8).unwrap_err();
        assert_eq!(generation_drift.current_target.as_deref(), Some("0xabc"));
        assert_eq!(generation_drift.current_generation, 8);
    }

    #[test]
    fn stale_destination_rejections_round_trip_on_the_wire() {
        let response = CompanionResponse::stale_destination("paste-1", Some("0xdef".into()), 12);
        assert_eq!(response.outcome, Some(CompanionActionOutcome::Rejected));
        assert_eq!(
            response
                .stale_destination
                .as_ref()
                .unwrap()
                .current_target
                .as_deref(),
            Some("0xdef")
        );
        assert_eq!(
            response
                .stale_destination
                .as_ref()
                .unwrap()
                .current_generation,
            12
        );
        let wire = serde_json::to_value(&response).unwrap();
        assert_eq!(wire["stale_destination"]["current_target"], "0xdef");
        assert_eq!(wire["stale_destination"]["current_generation"], 12);
        let parsed: CompanionResponse = serde_json::from_value(wire).unwrap();
        assert_eq!(parsed, response);

        // Legacy responses without the field keep their old shape.
        let legacy: CompanionResponse =
            serde_json::from_str(r#"{"request_id":"old","error":"nope"}"#).unwrap();
        assert_eq!(legacy.stale_destination, None);
    }

    #[test]
    fn expected_target_field_is_optional_on_the_wire() {
        let legacy: CompanionAction =
            serde_json::from_str(r#"{"type":"paste_text","target":"hi"}"#).unwrap();
        assert_eq!(legacy.expected_target, None);
        assert_eq!(legacy.expected_target_generation, None);
        let bound: CompanionAction = serde_json::from_str(
            r#"{"type":"paste_text","target":"hi","expected_target":"0xabc","expected_target_generation":7}"#,
        )
        .unwrap();
        assert_eq!(bound.expected_target.as_deref(), Some("0xabc"));
        assert_eq!(bound.expected_target_generation, Some(7));
    }

    #[test]
    fn control_lease_commands_have_bounded_wire_parsing() {
        let acquire = CompanionAction {
            action_type: COMPANION_LEASE_ACQUIRE_ACTION.into(),
            action_id: None,
            target: Some(r#"{"ttl_millis":5000}"#.into()),
            generation: None,
            revision: None,
            notification_content: None,
            expected_target: None,
            expected_target_generation: None,
            known_catalog_revision: None,
        };
        assert_eq!(
            acquire.control_lease_command().unwrap(),
            Some(CompanionLeaseCommand::Acquire { ttl_millis: 5000 })
        );
        assert_eq!(acquire.kind(), CompanionActionKind::Unknown);

        let renew = CompanionAction {
            action_type: COMPANION_LEASE_RENEW_ACTION.into(),
            action_id: None,
            target: None,
            generation: None,
            revision: None,
            notification_content: None,
            expected_target: None,
            expected_target_generation: None,
            known_catalog_revision: None,
        };
        assert_eq!(
            renew.control_lease_command().unwrap(),
            Some(CompanionLeaseCommand::Renew {
                ttl_millis: COMPANION_LEASE_DEFAULT_TTL_MILLIS
            })
        );

        let release = CompanionAction {
            action_type: COMPANION_LEASE_RELEASE_ACTION.into(),
            action_id: None,
            target: None,
            generation: None,
            revision: None,
            notification_content: None,
            expected_target: None,
            expected_target_generation: None,
            known_catalog_revision: None,
        };
        assert_eq!(
            release.control_lease_command().unwrap(),
            Some(CompanionLeaseCommand::Release)
        );
        assert!(CompanionAction {
            action_type: COMPANION_LEASE_ACQUIRE_ACTION.into(),
            action_id: None,
            target: Some(r#"{"ttl_millis":1}"#.into()),
            generation: None,
            revision: None,
            notification_content: None,
            expected_target: None,
            expected_target_generation: None,
            known_catalog_revision: None,
        }
        .control_lease_command()
        .is_err());
    }

    #[test]
    fn companion_lease_expiry_is_exclusive_and_error_messages_are_stable() {
        let lease = CompanionLease {
            owner_session_id: "session-a".into(),
            lease_id: 7,
            expires_at_millis: 100,
        };
        assert!(lease.is_active_at(99));
        assert!(!lease.is_active_at(100));
        assert_eq!(
            CompanionLeaseError::Busy.message(),
            "companion control lease is held by another viewer"
        );
    }

    #[test]
    fn notifications_available_false_survives_serialization() {
        let response = CompanionResponse::with_snapshot(
            "notifications-unavailable",
            DesktopCompanionSnapshot {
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
                notifications_available: false,
                menu: vec![],
                operation: None,
                capabilities: vec![],
                video_enabled: false,
                focused_preview: None,
                workspace_viewport: None,
                generation: 0,
                revision: 0,
            },
            None,
        );
        let encoded = serde_json::to_value(&response).unwrap();
        assert_eq!(
            encoded["snapshot"]["notifications_available"], false,
            "false must be written, not skipped: provider-unavailable must not collapse to the legacy-omitted form"
        );
        // The true value stays written too, and an absent field still reads as
        // available for older hosts.
        let mut legacy = serde_json::to_value(CompanionResponse::with_snapshot(
            "legacy-host",
            DesktopCompanionSnapshot {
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
            },
            None,
        ))
        .unwrap();
        assert_eq!(legacy["snapshot"]["notifications_available"], true);
        legacy["snapshot"]
            .as_object_mut()
            .unwrap()
            .remove("notifications_available");
        let decoded: CompanionResponse = serde_json::from_value(legacy).unwrap();
        assert!(decoded.snapshot.unwrap().notifications_available);
    }

    #[test]
    fn limit_rejection_carries_the_typed_limit_and_its_actual_value() {
        let response = CompanionResponse::limit_rejected(
            "text-op-7",
            CompanionLimitError::text(COMPANION_MAX_TEXT_BYTES),
        );
        assert_eq!(response.outcome, Some(CompanionActionOutcome::Rejected));
        assert_eq!(
            response.limit_error,
            Some(CompanionLimitError {
                limit: CompanionWireLimit::Text,
                max_bytes: COMPANION_MAX_TEXT_BYTES,
            })
        );
        assert!(response.error.as_deref().unwrap().contains("3500"));
        let wire = serde_json::to_value(&response).unwrap();
        assert_eq!(wire["limit_error"]["limit"], "text");
        assert_eq!(wire["limit_error"]["max_bytes"], COMPANION_MAX_TEXT_BYTES);
        // Round trip keeps the typed error, not just the string.
        let decoded: CompanionResponse = serde_json::from_value(wire).unwrap();
        assert_eq!(decoded.limit_error, response.limit_error);

        let request_limit =
            CompanionResponse::limit_rejected("oversized", CompanionLimitError::request(4096));
        assert_eq!(
            request_limit.limit_error,
            Some(CompanionLimitError::request(COMPANION_MAX_REQUEST_BYTES))
        );
        assert_eq!(
            serde_json::to_value(&request_limit).unwrap()["limit_error"]["limit"],
            "request"
        );
    }

    #[test]
    fn operation_id_echo_round_trips_and_stays_optional_for_legacy_hosts() {
        let legacy: CompanionResponse = serde_json::from_value(serde_json::json!({
            "request_id": "legacy-1",
            "snapshot": {
                "schema": 1, "supported": true, "workspaces": [], "windows": [],
                "shortcuts": [], "video_enabled": false
            }
        }))
        .unwrap();
        assert_eq!(legacy.operation_id, None);

        let mut echoed = legacy.clone();
        echoed.operation_id = Some("text-op-9".into());
        let wire = serde_json::to_value(&echoed).unwrap();
        assert_eq!(wire["operation_id"], "text-op-9");
        assert_eq!(
            serde_json::from_value::<CompanionResponse>(wire)
                .unwrap()
                .operation_id,
            Some("text-op-9".to_owned())
        );
    }
}

#[cfg(test)]
mod catalog_projection_tests {
    use super::*;

    fn desktop() -> DesktopCompanionSnapshot {
        serde_json::from_value(serde_json::json!({
            "schema":1,"supported":true,"video_enabled":true,
            "workspaces":[],"windows":[],"shortcuts":[],
            "menu":[{"id":"app","label":"App"}],
            "capabilities":["remote_navigation"],"generation":7,"revision":10
        }))
        .unwrap()
    }

    #[test]
    fn acknowledged_catalog_omits_static_sections_but_keeps_fresh_desktop_tokens() {
        let mut first = desktop();
        first.project_catalog(None).unwrap();
        let revision = first.catalog_revision.clone().unwrap();
        assert!(!first.catalog_unchanged);
        assert_eq!(first.menu.len(), 1);
        let mut next = desktop();
        next.revision = 11;
        next.locked = true;
        next.workspaces.push(CompanionWorkspace {
            id: 2,
            name: "Work".into(),
            active: true,
            windows: 3,
        });
        next.project_catalog(Some(&revision)).unwrap();
        assert!(next.catalog_unchanged);
        assert_eq!(next.catalog_revision.as_deref(), Some(revision.as_str()));
        assert!(next.menu.is_empty());
        assert!(next.capabilities.is_empty());
        assert_eq!(next.revision, 11);
        assert!(next.locked);
        assert_eq!(next.workspaces[0].id, 2);
    }

    #[test]
    fn changed_catalog_is_transmitted_and_unrequested_snapshots_remain_complete() {
        let mut first = desktop();
        let original = serde_json::to_value(&first).unwrap();
        assert!(original.get("catalog_revision").is_none());
        assert!(original.get("catalog_unchanged").is_none());
        first.project_catalog(None).unwrap();
        let mut changed = desktop();
        changed.menu[0].label = "New app".into();
        changed
            .project_catalog(first.catalog_revision.as_deref())
            .unwrap();
        assert!(!changed.catalog_unchanged);
        assert_ne!(changed.catalog_revision, first.catalog_revision);
        assert_eq!(changed.menu[0].label, "New app");
        let mut capabilities = desktop();
        capabilities.capabilities.push("paste_text".into());
        capabilities
            .project_catalog(first.catalog_revision.as_deref())
            .unwrap();
        assert!(!capabilities.catalog_unchanged);
        assert!(!capabilities.capabilities.is_empty());
    }
}
