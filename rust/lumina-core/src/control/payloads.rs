//! Typed control-message payload structs and field validators.

use serde::{Deserialize, Serialize};

use crate::error::{LuminaError, Result};

use super::constants::{MAX_FILE_NAME_BYTES, MAX_FILE_PATH_BYTES, MAX_TRANSFER_ID_BYTES};

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct DisplayInfo {
    pub index: usize,
    pub width: u32,
    pub height: u32,
    pub name: String,
    pub primary: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ClipboardPayload {
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub text: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub mime_type: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub image_base64: Option<String>,
}

impl ClipboardPayload {
    /// 2.5 MiB of raw PNG keeps the base64-inflated sealed control record
    /// safely below [`super::MAX_CONTROL_PAYLOAD_BYTES`] (base64 expands 4/3, plus
    /// header/nonce/tag overhead), so an oversized image is refused at the
    /// source instead of fatally erroring the peer's receive loop.
    pub const MAX_IMAGE_BYTES: usize = 2 * 1024 * 1024 + 512 * 1024;

    pub fn text_only(text: impl Into<String>) -> Self {
        Self {
            text: text.into(),
            mime_type: None,
            image_base64: None,
        }
    }

    pub fn image(mime_type: impl Into<String>, bytes: &[u8]) -> Option<Self> {
        if bytes.is_empty() || bytes.len() > Self::MAX_IMAGE_BYTES {
            return None;
        }
        Some(Self {
            text: String::new(),
            mime_type: Some(mime_type.into()),
            image_base64: Some(base64::Engine::encode(
                &base64::engine::general_purpose::STANDARD,
                bytes,
            )),
        })
    }

    pub fn image_bytes(&self) -> Option<Vec<u8>> {
        let encoded = self.image_base64.as_ref()?;
        let bytes =
            base64::Engine::decode(&base64::engine::general_purpose::STANDARD, encoded).ok()?;
        (!bytes.is_empty() && bytes.len() <= Self::MAX_IMAGE_BYTES).then_some(bytes)
    }

    pub fn has_image(&self) -> bool {
        self.image_base64
            .as_ref()
            .is_some_and(|value| !value.is_empty())
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct FileStartPayload {
    pub transfer_id: String,
    pub file_name: String,
    pub total_bytes: u64,
    pub direction: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub remote_path: Option<String>,
}

impl FileStartPayload {
    pub fn validate(&self) -> Result<()> {
        validate_transfer_id(&self.transfer_id)?;
        validate_text_field("file name", &self.file_name, MAX_FILE_NAME_BYTES, false)?;
        if let Some(path) = self.remote_path.as_deref() {
            validate_text_field("remote path", path, MAX_FILE_PATH_BYTES, true)?;
        }
        Ok(())
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct FileAckPayload {
    pub transfer_id: String,
    pub bytes_received: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct SelectDisplayPayload {
    pub index: usize,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub request_id: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub display_name: Option<String>,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub frame_proof: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct DisplaySelectionPayload {
    pub index: usize,
    pub request_id: u32,
    pub accepted: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub first_frame_us: Option<u64>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct CollabCursorPayload {
    pub participant_id: String,
    pub name: String,
    pub x: f32,
    pub y: f32,
    pub active: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct CollabParticipantPayload {
    pub participant_id: String,
    pub name: String,
    pub joined: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct AudioFramePayload {
    pub timestamp_us: u64,
    pub sample_rate: u32,
    pub channels: u8,
    pub samples: Vec<u8>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ScrollDirectionPayload {
    /// When true the host flips (negates) vertical scroll delta on injection.
    pub reversed: bool,
}

/// Remote power action requested by the viewer. `action` is one of
/// `"reboot"`, `"shutdown"`, `"lock"`, or `"logoff"`.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PowerActionPayload {
    pub action: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct StreamConfigPayload {
    pub max_width: u32,
    pub max_height: u32,
    pub bitrate_kbps: u32,
    pub max_fps: u32,
    pub color_space: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ViewerVideoPayload {
    pub width: u32,
    pub height: u32,
    pub timestamp_us: u64,
    pub keyframe: bool,
    pub payload: Vec<u8>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ChatMessagePayload {
    pub text: String,
    pub timestamp_us: u64,
    pub from_host: bool,
}

/// Relay → host: a viewer entered the connection queue for a busy device.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ViewerWaitingPayload {
    pub device_id: String,
    /// 1-based position in the queue.
    pub position: usize,
    /// Coarse estimate of remaining wait time, in seconds.
    pub estimated_wait_seconds: u64,
}

/// Machine-readable key for an action a viewer wants elevated permission for.
/// Known values: `file_transfer`, `input`, `clipboard`, `tunnel`.
pub type PermissionAction = String;

/// What a device that isn't paired tells the computer it asks to join.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct AccessRequestPayload {
    /// What the device calls itself ("Galaxy S25"), shown in the computer's prompt.
    pub device_name: String,
}

/// First message of a verified access request (see `lumina_crypto::access_sas`).
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct AccessAskPayload {
    /// Exchange version; anything but the host's own is refused with "update Lumina".
    pub version: u32,
    /// What the device calls itself. Self-reported: shown to the owner as unverified.
    pub device_name: String,
    /// SHA-256 commitment to the viewer's nonce, 64 hex digits.
    pub commitment: String,
}

/// The host's nonce, sent only after it holds the viewer's commitment.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct AccessNoncePayload {
    pub version: u32,
    /// 64 hex digits.
    pub nonce: String,
}

/// The viewer's nonce, revealed only after the host's nonce arrived.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct AccessRevealPayload {
    /// 64 hex digits.
    pub nonce: String,
}

/// The person at the computer's answer. When granted, the device is paired from now on:
/// the credential and id work exactly like a pairing link's.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct AccessDecisionPayload {
    pub granted: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub credential: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub device_id: Option<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub scopes: Vec<String>,
    /// The computer's name, as it shares under.
    #[serde(default)]
    pub host_name: String,
    /// Why it was refused, in words for people ("Declined on Omarchy").
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub message: Option<String>,
}

/// Viewer → host: request an action the current permission profile denies.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PermissionRequestPayload {
    pub action: PermissionAction,
    pub reason: String,
}

/// Scope of a granted permission: a single use, or the rest of the session.
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
pub enum PermissionScope {
    #[serde(rename = "once")]
    Once,
    #[serde(rename = "always")]
    Always,
}

/// Host → viewer: the decision on a permission request.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PermissionResponsePayload {
    pub action: PermissionAction,
    pub granted: bool,
    pub scope: PermissionScope,
}

/// Metadata for a session transfer (handoff to another operator). Carried by
/// [`super::MSG_SESSION_TRANSFER`] / [`super::MSG_TRANSFER_ACCEPT`] / [`super::MSG_TRANSFER_DECLINE`].
/// `from_device` is the current viewer relinquishing the session; `to_device`
/// is the operator taking it over; `message` is an optional human note such as
/// "Escalating to senior support".
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct SessionTransferPayload {
    pub transfer_id: String,
    pub from_device: String,
    pub to_device: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub message: Option<String>,
}

/// Largest serialized [`SessionTransferPayload`] a host reads.
pub const SESSION_TRANSFER_MAX_BYTES: usize = 8 * 1024;
/// Longest device name a session transfer may name.
pub const SESSION_TRANSFER_MAX_NAME_CHARS: usize = 128;
/// Longest handoff note a session transfer may carry.
pub const SESSION_TRANSFER_MAX_NOTE_CHARS: usize = 1024;

impl SessionTransferPayload {
    /// The host writes these fields to its log and audit record, so they are
    /// bounded, the transfer id keeps `[A-Za-z0-9._-]`, and device names carry
    /// no control, bidi or invisible format characters.
    pub fn validate(&self) -> std::result::Result<(), String> {
        let id_ok = !self.transfer_id.is_empty()
            && self.transfer_id.len() <= MAX_TRANSFER_ID_BYTES
            && self
                .transfer_id
                .bytes()
                .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'.' | b'_' | b'-'));
        if !id_ok {
            return Err("invalid session transfer id".into());
        }
        for name in [&self.from_device, &self.to_device] {
            if name.chars().count() > SESSION_TRANSFER_MAX_NAME_CHARS
                || name.chars().any(is_unsafe_display_char)
            {
                return Err("invalid session transfer device name".into());
            }
        }
        if self
            .message
            .as_ref()
            .is_some_and(|note| note.chars().count() > SESSION_TRANSFER_MAX_NOTE_CHARS)
        {
            return Err("session transfer note is too long".into());
        }
        Ok(())
    }
}

/// Control characters and the Unicode bidi and invisible format characters
/// that can make logged text read differently from what it contains.
fn is_unsafe_display_char(character: char) -> bool {
    character.is_control()
        || matches!(
            character,
            '\u{00AD}'
                | '\u{061C}'
                | '\u{180E}'
                | '\u{200B}'..='\u{200F}'
                | '\u{202A}'..='\u{202E}'
                | '\u{2060}'..='\u{206F}'
                | '\u{FEFF}'
                | '\u{FFF9}'..='\u{FFFB}'
        )
}

/// Configuration for a VPN tunnel, carried by [`super::MSG_VPN_START`]. Both peers
/// create a TUN device on this subnet: the host takes the first usable address
/// (`.1`) and the viewer the second (`.2`). Creating a TUN device requires
/// root/admin privileges (`CAP_NET_ADMIN` on Linux, `sudo` on macOS); the host
/// additionally requires the `--enable-vpn` flag.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct VpnConfig {
    /// TUN interface name, e.g. `luminavpn0`. On macOS the kernel assigns a
    /// `utunN` name and this field is informational.
    pub tunnel_name: String,
    /// MTU for the virtual interface (1400 is a safe default under QUIC).
    pub mtu: u32,
    /// Subnet shared by both peers, e.g. `10.8.0.0/24`.
    pub subnet: String,
}

impl Default for VpnConfig {
    fn default() -> Self {
        Self {
            tunnel_name: "luminavpn0".to_owned(),
            mtu: 1400,
            subnet: "10.8.0.0/24".to_owned(),
        }
    }
}

pub(super) fn validate_transfer_id(value: &str) -> Result<()> {
    if value.is_empty()
        || value.len() > MAX_TRANSFER_ID_BYTES
        || value.chars().any(char::is_control)
    {
        return Err(LuminaError::Transport(
            "transfer id exceeds the configured limit or contains control characters".into(),
        ));
    }
    Ok(())
}

pub(super) fn validate_text_field(
    label: &str,
    value: &str,
    max_bytes: usize,
    allow_empty: bool,
) -> Result<()> {
    if (!allow_empty && value.is_empty())
        || value.len() > max_bytes
        || value.chars().any(char::is_control)
    {
        return Err(LuminaError::Transport(format!(
            "{label} exceeds the configured limit or contains control characters"
        )));
    }
    Ok(())
}
