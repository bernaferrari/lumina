//! Authenticated, semantic desktop controls for a phone companion.
//!
//! This module deliberately contains no shell commands or compositor-specific
//! dispatch strings.  The host adapter translates the small action vocabulary
//! into allowlisted native operations.

use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct CompanionRequest {
    pub request_id: String,
    pub action: CompanionAction,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct CompanionAction {
    #[serde(rename = "type")]
    pub action_type: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub target: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct CompanionResponse {
    pub request_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub snapshot: Option<DesktopCompanionSnapshot>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct DesktopCompanionSnapshot {
    pub schema: u32,
    pub supported: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub message: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub theme: Option<CompanionTheme>,
    pub workspaces: Vec<CompanionWorkspace>,
    pub windows: Vec<CompanionWindow>,
    pub shortcuts: Vec<CompanionShortcut>,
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
    pub data_base64: String,
    pub width: u32,
    pub height: u32,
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

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct CompanionShortcut {
    pub id: String,
    pub label: String,
    pub shortcut: String,
}

impl CompanionResponse {
    pub fn error(request_id: impl Into<String>, error: impl Into<String>) -> Self {
        Self {
            request_id: request_id.into(),
            snapshot: None,
            error: Some(error.into()),
        }
    }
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
                target: None,
            },
        };
        let value: serde_json::Value = serde_json::to_value(request).unwrap();
        assert_eq!(value["action"]["type"], "snapshot");
        assert!(value["action"].get("action_type").is_none());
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
                schema: 1,
                supported: true,
                message: None,
                theme: None,
                workspaces: vec![],
                windows: vec![],
                shortcuts: vec![],
                menu: vec![],
                operation: None,
                capabilities: vec![],
                video_enabled: false,
                focused_preview: None,
                workspace_viewport: None,
            }),
            error: None,
        };
        let decoded: CompanionResponse =
            serde_json::from_slice(&serde_json::to_vec(&response).unwrap()).unwrap();
        assert_eq!(decoded, response);
    }
}
