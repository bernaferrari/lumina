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

mod action;
mod snapshot;
pub use action::*;
pub use snapshot::*;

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
mod tests;

#[cfg(test)]
mod catalog_projection_tests;
