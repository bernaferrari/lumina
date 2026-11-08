//! The desktop snapshot a host reports to its companion, and its parts.

use super::*;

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
    /// Authenticated declaration of how the captured picture presents its pointer.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cursor_presentation: Option<String>,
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

pub(super) fn is_zero(value: &u64) -> bool {
    *value == 0
}

pub(super) fn default_true() -> bool {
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
    /// Correlates an asynchronous command with the action accepted by this host.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub action_id: Option<String>,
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
    #[serde(default)]
    pub monitor: Option<String>,
    #[serde(default)]
    pub layout: Option<String>,
    #[serde(default)]
    pub visible: bool,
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
    #[serde(default)]
    pub minimized: bool,
    #[serde(default)]
    pub restore_workspace: Option<i32>,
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
