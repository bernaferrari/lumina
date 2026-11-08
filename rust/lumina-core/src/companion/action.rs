//! The companion request vocabulary: action kinds, capabilities and the
//! permissions they need, control leases, and request validation.

use super::*;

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
    WorkspaceLayout,
    MinimizeWindow,
    RestoreWindow,
    MoveFloatingWindow,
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
            "workspace_layout" => Self::WorkspaceLayout,
            "minimize_window" => Self::MinimizeWindow,
            "restore_window" => Self::RestoreWindow,
            "move_floating_window" => Self::MoveFloatingWindow,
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
            Workspace | WorkspaceLayout | WorkspaceNext | WorkspacePrevious => {
                CompanionActionPolicy {
                    capability: CompanionCapability::WorkspaceControl,
                    permission: CompanionPermission::Input,
                }
            }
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
            FullscreenWindow | FloatingWindow | CloseWindow | MinimizeWindow | RestoreWindow
            | MoveFloatingWindow => CompanionActionPolicy {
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
        if let Some(target) = self.target.as_deref()
            && (target.len() > MAX_COMPANION_TARGET_BYTES || target.contains('\0'))
        {
            return Err("companion action target exceeds the bounded limit".to_owned());
        }
        if let Some(expected) = self.expected_target.as_deref()
            && (expected.len() > MAX_COMPANION_TARGET_BYTES || expected.contains('\0'))
        {
            return Err("companion action expected target exceeds the bounded limit".to_owned());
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
