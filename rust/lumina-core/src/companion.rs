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
    pub video_enabled: bool,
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
                video_enabled: false,
            }),
            error: None,
        };
        let decoded: CompanionResponse =
            serde_json::from_slice(&serde_json::to_vec(&response).unwrap()).unwrap();
        assert_eq!(decoded, response);
    }
}
