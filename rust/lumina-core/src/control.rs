#[cfg(unix)]
mod folder_status;
#[cfg(unix)]
pub use folder_status::*;
mod file_status;
pub use file_status::*;

use serde::de::{
    DeserializeOwned, Deserializer, Error as DeError, IgnoredAny, MapAccess, SeqAccess, Visitor,
};
use serde::{Deserialize, Serialize};
use std::fmt;

use crate::capabilities::VideoCodec;
use crate::error::{LuminaError, Result};

pub const CONTROL_MAGIC: [u8; 4] = *b"LMNC";

pub const MSG_CLIPBOARD: u8 = 1;
pub const MSG_FILE_START: u8 = 2;
pub const MSG_FILE_CHUNK: u8 = 3;
pub const MSG_FILE_ACK: u8 = 4;
pub const MSG_LIST_DISPLAYS: u8 = 5;
pub const MSG_DISPLAY_LIST: u8 = 6;
pub const MSG_SELECT_DISPLAY: u8 = 7;
pub const MSG_COLLAB_CURSOR: u8 = 8;
pub const MSG_COLLAB_PARTICIPANT: u8 = 9;
pub const MSG_AUDIO_FRAME: u8 = 10;
pub const MSG_VIEWER_VIDEO: u8 = 11;
pub const MSG_STREAM_CONFIG: u8 = 12;
pub const MSG_INPUT: u8 = 13;
// Message kind 14 is retired; do not reuse it.
pub const MSG_LIST_DIR: u8 = 15;
pub const MSG_DIR_LIST: u8 = 16;
pub const MSG_FILE_DOWNLOAD_REQUEST: u8 = 17;
pub const MSG_HANDSHAKE: u8 = 18;
pub const MSG_CHAT: u8 = 20;
/// Whiteboard/annotation strokes drawn on the viewer overlay. The payload is a
/// JSON array of [`WhiteboardPath`] objects; the host logs it and relays it to
/// other viewers so annotations stay in sync across participants.
pub const MSG_WHITEBOARD: u8 = 21;
/// Switch sides (reverse control): a signal with no payload. The side that
/// receives it toggles its input-direction flag — the viewer begins accepting
/// remote input and the host stops injecting it locally.
pub const MSG_SWITCH_SIDES: u8 = 22;
/// Reverse scroll direction: when the payload's `reversed` is true the host
/// negates vertical scroll delta before injecting. Used for "natural scroll"
/// parity on the remote display regardless of the viewer's local setting.
pub const MSG_SET_SCROLL_DIR: u8 = 23;
/// A viewer is waiting in the connection queue for a busy device (relay → host).
/// Payload: JSON of [`ViewerWaitingPayload`] carrying the device id, queue
/// position, and a coarse wait estimate. Delivered via the host's polling
/// channel today; reserved as a control kind for a future push path.
pub const MSG_VIEWER_WAITING: u8 = 24;
/// A viewer requests an action the current permission profile denies
/// (viewer → host). Payload: JSON of [`PermissionRequestPayload`].
pub const MSG_PERMISSION_REQUEST: u8 = 25;
/// Host grants or denies a viewer's permission request (host → viewer). Payload:
/// JSON of [`PermissionResponsePayload`] with the decision and scope.
pub const MSG_PERMISSION_RESPONSE: u8 = 26;
/// Start a VPN tunnel over a dedicated QUIC bi-stream (viewer → host). The
/// payload is the JSON [`VpnConfig`] (interface name, MTU, subnet). On receipt
/// the host creates a TUN device and runs a bidirectional packet-forwarding
/// loop bridging the TUN to a new host-initiated QUIC stream. Requires the
/// `vpn` feature and root/admin privileges; the host refuses if `--enable-vpn`
/// was not passed.
pub const MSG_VPN_START: u8 = 30;
/// Stop an active VPN tunnel (viewer → host). No payload. The host tears down
/// its TUN device and closes the forwarding stream.
pub const MSG_VPN_STOP: u8 = 31;
/// A session transfer has been initiated (relay → host). Notifies the host —
/// and through it the current operator — that ownership of the active session
/// is being handed to another viewer. Payload: JSON of
/// [`SessionTransferPayload`] carrying the transfer id and the source/target
/// devices. The host surfaces a dialog so the operator can ack the handoff.
pub const MSG_SESSION_TRANSFER: u8 = 40;
/// The target viewer accepted an incoming session transfer (viewer → relay).
/// Carries the [`SessionTransferPayload`] so the relay can correlate it with
/// the pending request and complete the handoff.
pub const MSG_TRANSFER_ACCEPT: u8 = 41;
/// The target viewer declined an incoming session transfer (viewer → relay).
/// Carries the [`SessionTransferPayload`] so the relay can mark the pending
/// request as declined and notify the original viewer.
pub const MSG_TRANSFER_DECLINE: u8 = 42;
/// Authenticated direct-session intent, exchanged before media is subscribed.
pub const MSG_SESSION_OPEN: u8 = 48;
pub const MSG_SESSION_OPEN_ACK: u8 = 49;
pub const MSG_COMPANION_REQUEST: u8 = 50;
pub const MSG_COMPANION_RESPONSE: u8 = 51;
/// Host → viewer: the capture loop probed the desktop, found it unchanged,
/// and deliberately skipped the encode (static-desktop skip). This is an
/// explicit media-PRODUCTION statement — the viewer's video-health policy
/// counts it as "idle but healthy"; it is never a substitute for presented
/// frames and never derived from connection activity or generic metrics.
/// No payload.
pub const MSG_DESKTOP_IDLE: u8 = 52;
/// Viewer → host: recover a discarded decoder reference chain. No payload.
pub const MSG_REQUEST_KEYFRAME: u8 = 53;
pub const MSG_REMOTE_CURSOR: u8 = 54;
pub const SESSION_FEATURE_REMOTE_CURSOR: &str = "remote_cursor";
/// Negotiated, AEAD-protected zlib envelope for a large companion response.
pub const MSG_COMPANION_RESPONSE_DEFLATE: u8 = 55;
pub const SESSION_FEATURE_COMPANION_DEFLATE: &str = "companion_deflate_v1";
/// Legacy (pre-commitment) access request. Hosts now refuse it with an "update Lumina"
/// decision instead of showing a weaker code. Payload: [`AccessRequestPayload`].
pub const MSG_ACCESS_REQUEST: u8 = 56;
/// Host → viewer: the answer to an access request. Payload: [`AccessDecisionPayload`].
pub const MSG_ACCESS_DECISION: u8 = 57;
/// Viewer → host, as the first message instead of a handshake: a device that isn't paired
/// asks to be let in and commits to its nonce. Payload: [`AccessAskPayload`].
/// A new kind (rather than a versioned [`MSG_ACCESS_REQUEST`]) so older hosts never put a
/// question on screen that the viewer cannot verify.
pub const MSG_ACCESS_ASK: u8 = 58;
/// Host → viewer: the host's nonce for the security code. Payload: [`AccessNoncePayload`].
pub const MSG_ACCESS_HOST_NONCE: u8 = 59;
/// Viewer → host: the nonce committed to in [`MSG_ACCESS_ASK`]. Payload: [`AccessRevealPayload`].
pub const MSG_ACCESS_REVEAL: u8 = 60;
/// Largest serialized ask, nonce or reveal payload a peer accepts.
pub const ACCESS_EXCHANGE_MAX_BYTES: usize = 1024;
pub const SESSION_FEATURE_VIDEO_DATAGRAMS: &str = "video_datagrams_fec_v1";
pub const SESSION_FEATURE_VIDEO_RECEIPTS: &str = "video_receipts_v1";

/// The only session-intent protocol version currently understood on the wire.
pub const SESSION_PROTOCOL_VERSION: i32 = 1;
/// Maximum serialized session-intent or acknowledgement payload.
pub const SESSION_INTENT_MAX_BYTES: usize = 8 * 1024;
/// Maximum number of optional feature names carried by a session intent.
pub const SESSION_INTENT_MAX_FEATURES: usize = 8;
/// Maximum feature-name length measured in Unicode scalar values.
pub const SESSION_INTENT_MAX_FEATURE_NAME_LENGTH: usize = 32;
pub const SESSION_FEATURE_CONTROL_ONLY: &str = "control_only";
pub const SESSION_FEATURE_VIDEO: &str = "video";
/// A viewer may request the host's selected encoder in the authenticated ACK.
pub const SESSION_FEATURE_CODEC_REPORT: &str = "codec_report";
pub const SESSION_FEATURE_VIDEO_PROFILE: &str = "video_profile";
pub const SESSION_UNSUPPORTED_VERSION_CODE: &str = "unsupported_version";
pub const SESSION_UNSUPPORTED_VERSION_MESSAGE: &str =
    "Update the host and viewer to a compatible protocol version.";

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct SessionOpenPayload {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub protocol_version: Option<i32>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub features: Vec<String>,
    /// Version-1 compatibility field used by old viewers and hosts.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub video: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub video_profile: Option<StreamConfigPayload>,
}

impl SessionOpenPayload {
    /// Preserve the original compact wire shape for existing peers.
    pub fn legacy(video: bool) -> Self {
        Self {
            protocol_version: None,
            features: Vec::new(),
            video: Some(video),
            video_profile: None,
        }
    }

    /// Build the versioned shape used by the shared engine contract.
    pub fn versioned(video: bool) -> Self {
        Self {
            protocol_version: Some(SESSION_PROTOCOL_VERSION),
            features: vec![if video {
                SESSION_FEATURE_VIDEO.to_owned()
            } else {
                SESSION_FEATURE_CONTROL_ONLY.to_owned()
            }],
            video: Some(video),
            video_profile: None,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct SessionOpenErrorPayload {
    pub code: String,
    pub message: String,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub supported_versions: Vec<i32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub received_version: Option<i32>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct SessionOpenAckPayload {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub protocol_version: Option<i32>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub features: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub video: Option<bool>,
    /// Only sent when the viewer requested codec_report. Legacy ACKs stay byte-compatible.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub video_codec: Option<VideoCodec>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub video_profile: Option<StreamConfigPayload>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<SessionOpenErrorPayload>,
}

impl SessionOpenAckPayload {
    /// Return a legacy-shaped acknowledgement when the request was legacy;
    /// versioned peers receive the normalized version-1 response envelope.
    pub fn accepted_for(request: &SessionOpenPayload, video: bool) -> Self {
        let legacy = request.protocol_version.is_none()
            && request.features.is_empty()
            && request.video.is_some();
        if legacy {
            return Self {
                protocol_version: None,
                features: Vec::new(),
                video: Some(video),
                video_codec: None,
                video_profile: None,
                error: None,
            };
        }
        Self {
            protocol_version: Some(SESSION_PROTOCOL_VERSION),
            features: vec![if video {
                SESSION_FEATURE_VIDEO.to_owned()
            } else {
                SESSION_FEATURE_CONTROL_ONLY.to_owned()
            }],
            video: Some(video),
            video_codec: None,
            video_profile: None,
            error: None,
        }
    }

    /// Build the stable, bounded rejection envelope for an unsupported version.
    pub fn unsupported_version(received_version: i32) -> Self {
        Self {
            protocol_version: None,
            features: Vec::new(),
            video: None,
            video_codec: None,
            video_profile: None,
            error: Some(SessionOpenErrorPayload {
                code: SESSION_UNSUPPORTED_VERSION_CODE.to_owned(),
                message: SESSION_UNSUPPORTED_VERSION_MESSAGE.to_owned(),
                supported_versions: vec![SESSION_PROTOCOL_VERSION],
                received_version: Some(received_version),
            }),
        }
    }

    pub fn as_intent(&self) -> SessionOpenPayload {
        SessionOpenPayload {
            protocol_version: self.protocol_version,
            features: self.features.clone(),
            video: self.video,
            video_profile: self.video_profile.clone(),
        }
    }
}
/// Remote power action requested by the viewer (reboot / shutdown / lock /
/// logoff). The payload is the JSON [`PowerActionPayload`]; the host executes
/// the matching system command when power actions are enabled.
pub const MSG_POWER_ACTION: u8 = 100;
pub const FILE_CHUNK_SIZE: usize = 64 * 1024;
pub const MAX_TRANSFER_ID_BYTES: usize = 256;
pub const MAX_FILE_NAME_BYTES: usize = 4096;
pub const MAX_FILE_PATH_BYTES: usize = 4096;

/// Upper bound for a single control payload before allocation (OOM hardening).
/// Generous enough for a directory listing or a clipboard image; rejects
/// hostile length headers. File *chunks* use a dedicated stream/ack path and
/// are individually capped by [`FILE_CHUNK_SIZE`].
pub const MAX_CONTROL_PAYLOAD_BYTES: usize = 4 * 1024 * 1024;
/// JSON is byte-bounded by the enclosing control frame, but a large number of
/// tiny array/object values can otherwise amplify into much larger typed
/// allocations. These limits are applied before deserializing wire payloads.
const MAX_JSON_DEPTH: usize = 64;
const MAX_JSON_NODES: usize = 65_536;
const MAX_JSON_COLLECTION_ITEMS: usize = 4_096;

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
    /// safely below [`MAX_CONTROL_PAYLOAD_BYTES`] (base64 expands 4/3, plus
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
/// A single annotation stroke drawn on the whiteboard overlay.
///
/// `points` are normalized viewer coordinates in `[0.0, 1.0]` so a stroke
/// renders correctly at any viewport size; `color` is packed ARGB (`0xAARRGGBB`);
/// `width` is the stroke thickness; `clear` marks a command to erase the whole
/// canvas rather than draw a new stroke.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct WhiteboardPath {
    pub points: Vec<(f32, f32)>,
    pub color: u32,
    pub width: f32,
    pub clear: bool,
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
/// [`MSG_SESSION_TRANSFER`] / [`MSG_TRANSFER_ACCEPT`] / [`MSG_TRANSFER_DECLINE`].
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

/// Configuration for a VPN tunnel, carried by [`MSG_VPN_START`]. Both peers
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

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ControlMessage {
    pub kind: u8,
    pub payload: Vec<u8>,
}

impl ControlMessage {
    pub fn companion_request(payload: &crate::companion::CompanionRequest) -> Self {
        Self {
            kind: MSG_COMPANION_REQUEST,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn companion_response(payload: &crate::companion::CompanionResponse) -> Self {
        Self {
            kind: MSG_COMPANION_RESPONSE,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn clipboard(text: impl Into<String>) -> Self {
        Self::clipboard_payload(&ClipboardPayload::text_only(text))
    }

    pub fn clipboard_payload(payload: &ClipboardPayload) -> Self {
        Self {
            kind: MSG_CLIPBOARD,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn list_displays() -> Self {
        Self {
            kind: MSG_LIST_DISPLAYS,
            payload: Vec::new(),
        }
    }

    /// The host's idle-but-healthy production statement
    /// ([`MSG_DESKTOP_IDLE`]); no payload.
    pub fn desktop_idle_healthy() -> Self {
        Self {
            kind: MSG_DESKTOP_IDLE,
            payload: Vec::new(),
        }
    }

    pub fn display_list(displays: &[DisplayInfo]) -> Self {
        let payload = serde_json::to_vec(displays).unwrap_or_default();
        Self {
            kind: MSG_DISPLAY_LIST,
            payload,
        }
    }

    pub fn select_display(index: usize) -> Self {
        let payload = serde_json::to_vec(&SelectDisplayPayload { index }).unwrap_or_default();
        Self {
            kind: MSG_SELECT_DISPLAY,
            payload,
        }
    }

    pub fn list_dir(path: impl Into<String>) -> Self {
        let payload =
            serde_json::to_vec(&crate::file_browser::ListDirPayload { path: path.into() })
                .unwrap_or_default();
        Self {
            kind: MSG_LIST_DIR,
            payload,
        }
    }

    pub fn dir_list(payload: &crate::file_browser::DirListPayload) -> Self {
        Self {
            kind: MSG_DIR_LIST,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn file_download_request(path: impl Into<String>, transfer_id: impl Into<String>) -> Self {
        let payload = serde_json::to_vec(&crate::file_browser::FileDownloadRequestPayload {
            path: path.into(),
            transfer_id: transfer_id.into(),
        })
        .unwrap_or_default();
        Self {
            kind: MSG_FILE_DOWNLOAD_REQUEST,
            payload,
        }
    }

    pub fn file_start(payload: &FileStartPayload) -> Self {
        Self {
            kind: MSG_FILE_START,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn file_chunk(transfer_id: &str, offset: u64, data: &[u8], eof: bool) -> Self {
        let id_bytes = transfer_id.as_bytes();
        let id_len = u32::try_from(id_bytes.len()).unwrap_or(u32::MAX);
        let mut payload = Vec::with_capacity(13 + id_bytes.len() + data.len());
        payload.extend_from_slice(&id_len.to_le_bytes());
        payload.extend_from_slice(id_bytes);
        payload.extend_from_slice(&offset.to_le_bytes());
        payload.push(u8::from(eof));
        payload.extend_from_slice(data);
        Self {
            kind: MSG_FILE_CHUNK,
            payload,
        }
    }

    pub fn collab_cursor(payload: &CollabCursorPayload) -> Self {
        Self {
            kind: MSG_COLLAB_CURSOR,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn collab_participant(payload: &CollabParticipantPayload) -> Self {
        Self {
            kind: MSG_COLLAB_PARTICIPANT,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn audio_frame(payload: &AudioFramePayload) -> Self {
        Self {
            kind: MSG_AUDIO_FRAME,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn viewer_video(payload: &ViewerVideoPayload) -> Self {
        Self {
            kind: MSG_VIEWER_VIDEO,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn stream_config(payload: &StreamConfigPayload) -> Self {
        Self {
            kind: MSG_STREAM_CONFIG,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn input(serialized: impl AsRef<str>) -> Self {
        Self {
            kind: MSG_INPUT,
            payload: serialized.as_ref().as_bytes().to_vec(),
        }
    }

    pub fn set_scroll_dir(reversed: bool) -> Self {
        let payload = serde_json::to_vec(&ScrollDirectionPayload { reversed }).unwrap_or_default();
        Self {
            kind: MSG_SET_SCROLL_DIR,
            payload,
        }
    }
    /// Build a remote power-action request. `action` is `"reboot"`, `"shutdown"`,
    /// `"lock"`, or `"logoff"`.
    pub fn power_action(action: &str) -> Self {
        let payload = serde_json::to_vec(&PowerActionPayload {
            action: action.to_owned(),
        })
        .unwrap_or_default();
        Self {
            kind: MSG_POWER_ACTION,
            payload,
        }
    }

    pub fn chat(text: impl Into<String>, from_host: bool) -> Self {
        let timestamp_us = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|duration| duration.as_micros() as u64)
            .unwrap_or(0);
        Self {
            kind: MSG_CHAT,
            payload: serde_json::to_vec(&ChatMessagePayload {
                text: text.into(),
                timestamp_us,
                from_host,
            })
            .unwrap_or_default(),
        }
    }
    /// Build a whiteboard/annotation message carrying one or more strokes.
    /// The payload is the JSON serialization of `paths`; the host relays it
    /// verbatim to other viewers so annotations stay in sync.
    pub fn whiteboard(paths: &[WhiteboardPath]) -> Self {
        Self {
            kind: MSG_WHITEBOARD,
            payload: serde_json::to_vec(paths).unwrap_or_default(),
        }
    }

    /// Build a switch-sides (reverse-control) signal — an empty payload whose
    /// receipt toggles the input direction on both peers.
    pub fn switch_sides() -> Self {
        Self {
            kind: MSG_SWITCH_SIDES,
            payload: Vec::new(),
        }
    }

    pub fn file_ack(transfer_id: impl Into<String>, bytes_received: u64) -> Self {
        let payload = serde_json::to_vec(&FileAckPayload {
            transfer_id: transfer_id.into(),
            bytes_received,
        })
        .unwrap_or_default();
        Self {
            kind: MSG_FILE_ACK,
            payload,
        }
    }

    pub fn encode(&self) -> Vec<u8> {
        let mut buf = Vec::with_capacity(9 + self.payload.len());
        buf.extend_from_slice(&CONTROL_MAGIC);
        buf.push(self.kind);
        buf.extend_from_slice(
            &u32::try_from(self.payload.len())
                .unwrap_or(u32::MAX)
                .to_le_bytes(),
        );
        buf.extend_from_slice(&self.payload);
        buf
    }

    pub fn decode(bytes: &[u8]) -> Result<Self> {
        if bytes.len() < 9 {
            return Err(LuminaError::Transport("control packet too short".into()));
        }
        if bytes[..4] != CONTROL_MAGIC {
            return Err(LuminaError::Transport("invalid control magic".into()));
        }
        let kind = bytes[4];
        let payload_len = usize::try_from(u32::from_le_bytes(
            bytes[5..9]
                .try_into()
                .map_err(|_| LuminaError::Transport("control length".into()))?,
        ))
        .map_err(|_| LuminaError::Transport("control payload overflow".into()))?;
        if payload_len > MAX_CONTROL_PAYLOAD_BYTES {
            return Err(LuminaError::Transport(
                "control payload exceeds configured limit".into(),
            ));
        }
        let frame_len = 9usize
            .checked_add(payload_len)
            .ok_or_else(|| LuminaError::Transport("control frame length overflow".into()))?;
        if bytes.len() < frame_len {
            return Err(LuminaError::Transport("truncated control payload".into()));
        }
        if bytes.len() != frame_len {
            return Err(LuminaError::Transport(
                "trailing bytes after control payload".into(),
            ));
        }
        Ok(Self {
            kind,
            payload: bytes[9..9 + payload_len].to_vec(),
        })
    }

    pub fn parse_clipboard(&self) -> Result<ClipboardPayload> {
        parse_json(&self.payload)
    }

    pub fn parse_companion_response(&self) -> Result<crate::companion::CompanionResponse> {
        let response: crate::companion::CompanionResponse = parse_json(&self.payload)?;
        response
            .validate()
            .map_err(LuminaError::Transport)
            .map(|()| response)
    }

    pub fn clipboard_text(&self) -> Result<String> {
        Ok(self.parse_clipboard()?.text)
    }

    pub fn parse_display_list(&self) -> Result<Vec<DisplayInfo>> {
        parse_json(&self.payload)
    }

    pub fn parse_select_display_index(&self) -> Result<usize> {
        let payload: SelectDisplayPayload = parse_json(&self.payload)?;
        Ok(payload.index)
    }

    pub fn parse_file_start(&self) -> Result<FileStartPayload> {
        let payload: FileStartPayload = parse_json(&self.payload)?;
        payload.validate()?;
        Ok(payload)
    }

    pub fn parse_file_ack(&self) -> Result<FileAckPayload> {
        parse_json(&self.payload)
    }

    pub fn parse_collab_cursor(&self) -> Result<CollabCursorPayload> {
        parse_json(&self.payload)
    }

    pub fn parse_collab_participant(&self) -> Result<CollabParticipantPayload> {
        parse_json(&self.payload)
    }

    pub fn parse_audio_frame(&self) -> Result<AudioFramePayload> {
        parse_json(&self.payload)
    }

    pub fn parse_viewer_video(&self) -> Result<ViewerVideoPayload> {
        parse_json(&self.payload)
    }

    pub fn parse_stream_config(&self) -> Result<StreamConfigPayload> {
        parse_json(&self.payload)
    }

    pub fn parse_input_json(&self) -> Result<String> {
        validate_json_shape(&self.payload)?;
        String::from_utf8(self.payload.clone())
            .map_err(|error| LuminaError::Transport(error.to_string()))
    }

    pub fn parse_scroll_dir(&self) -> Result<bool> {
        let payload: ScrollDirectionPayload = parse_json(&self.payload)?;
        Ok(payload.reversed)
    }
    pub fn parse_power_action(&self) -> Result<PowerActionPayload> {
        parse_json(&self.payload)
    }

    pub fn parse_chat(&self) -> Result<ChatMessagePayload> {
        parse_json(&self.payload)
    }
    pub fn parse_whiteboard(&self) -> Result<Vec<WhiteboardPath>> {
        parse_json(&self.payload)
    }

    pub fn parse_list_dir(&self) -> Result<crate::file_browser::ListDirPayload> {
        let payload: crate::file_browser::ListDirPayload = parse_json(&self.payload)?;
        validate_text_field("directory path", &payload.path, MAX_FILE_PATH_BYTES, true)?;
        Ok(payload)
    }

    pub fn parse_dir_list(&self) -> Result<crate::file_browser::DirListPayload> {
        parse_json(&self.payload)
    }

    pub fn parse_file_download_request(
        &self,
    ) -> Result<crate::file_browser::FileDownloadRequestPayload> {
        let payload: crate::file_browser::FileDownloadRequestPayload = parse_json(&self.payload)?;
        validate_text_field("download path", &payload.path, MAX_FILE_PATH_BYTES, false)?;
        validate_transfer_id(&payload.transfer_id)?;
        Ok(payload)
    }

    pub fn parse_file_chunk(&self) -> Result<(String, u64, bool, Vec<u8>)> {
        if self.payload.len() < 13 {
            return Err(LuminaError::Transport("file chunk too short".into()));
        }
        let id_len = usize::try_from(u32::from_le_bytes(
            self.payload[0..4]
                .try_into()
                .map_err(|_| LuminaError::Transport("chunk id length".into()))?,
        ))
        .map_err(|_| LuminaError::Transport("chunk id overflow".into()))?;
        if id_len == 0 || id_len > MAX_TRANSFER_ID_BYTES {
            return Err(LuminaError::Transport(
                "file chunk transfer id exceeds configured limit".into(),
            ));
        }
        if self.payload.len() < 4 + id_len + 9 {
            return Err(LuminaError::Transport("truncated file chunk".into()));
        }
        let transfer_id = String::from_utf8(self.payload[4..4 + id_len].to_vec())
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        if transfer_id.chars().any(char::is_control) {
            return Err(LuminaError::Transport(
                "file chunk transfer id contains control characters".into(),
            ));
        }
        let offset_start = 4 + id_len;
        let offset = u64::from_le_bytes(
            self.payload[offset_start..offset_start + 8]
                .try_into()
                .map_err(|_| LuminaError::Transport("chunk offset".into()))?,
        );
        let eof = match self.payload[offset_start + 8] {
            0 => false,
            1 => true,
            _ => {
                return Err(LuminaError::Transport(
                    "file chunk eof flag is not a boolean".into(),
                ))
            }
        };
        let data = self.payload[offset_start + 9..].to_vec();
        if data.len() > FILE_CHUNK_SIZE {
            return Err(LuminaError::Transport(
                "file chunk exceeds configured limit".into(),
            ));
        }
        Ok((transfer_id, offset, eof, data))
    }
    pub fn viewer_waiting(payload: &ViewerWaitingPayload) -> Self {
        Self {
            kind: MSG_VIEWER_WAITING,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn permission_request(payload: &PermissionRequestPayload) -> Self {
        Self {
            kind: MSG_PERMISSION_REQUEST,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn permission_response(payload: &PermissionResponsePayload) -> Self {
        Self {
            kind: MSG_PERMISSION_RESPONSE,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn parse_viewer_waiting(&self) -> Result<ViewerWaitingPayload> {
        parse_json(&self.payload)
    }

    pub fn parse_permission_request(&self) -> Result<PermissionRequestPayload> {
        parse_json(&self.payload)
    }

    pub fn parse_permission_response(&self) -> Result<PermissionResponsePayload> {
        parse_json(&self.payload)
    }

    pub fn session_transfer(payload: &SessionTransferPayload) -> Self {
        Self {
            kind: MSG_SESSION_TRANSFER,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn transfer_accept(payload: &SessionTransferPayload) -> Self {
        Self {
            kind: MSG_TRANSFER_ACCEPT,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn transfer_decline(payload: &SessionTransferPayload) -> Self {
        Self {
            kind: MSG_TRANSFER_DECLINE,
            payload: serde_json::to_vec(payload).unwrap_or_default(),
        }
    }

    pub fn parse_session_transfer(&self) -> Result<SessionTransferPayload> {
        parse_json(&self.payload)
    }

    /// Build a [`MSG_VPN_START`] request carrying the tunnel configuration.
    pub fn vpn_start(config: &VpnConfig) -> Self {
        Self {
            kind: MSG_VPN_START,
            payload: serde_json::to_vec(config).unwrap_or_default(),
        }
    }

    /// Build a [`MSG_VPN_STOP`] signal — empty payload.
    pub fn vpn_stop() -> Self {
        Self {
            kind: MSG_VPN_STOP,
            payload: Vec::new(),
        }
    }

    /// Parse the [`VpnConfig`] carried by a [`MSG_VPN_START`] message.
    pub fn parse_vpn_config(&self) -> Result<VpnConfig> {
        parse_json(&self.payload)
    }
}

fn validate_transfer_id(value: &str) -> Result<()> {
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

fn validate_text_field(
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

#[derive(Default)]
struct JsonBudget {
    depth: usize,
    nodes: usize,
}

impl JsonBudget {
    fn visit<E: DeError>(&mut self) -> std::result::Result<(), E> {
        self.nodes = self
            .nodes
            .checked_add(1)
            .ok_or_else(|| E::custom("JSON node budget overflow"))?;
        if self.nodes > MAX_JSON_NODES {
            return Err(E::custom("JSON node budget exceeded"));
        }
        Ok(())
    }

    fn enter<E: DeError>(&mut self) -> std::result::Result<(), E> {
        self.depth = self
            .depth
            .checked_add(1)
            .ok_or_else(|| E::custom("JSON nesting depth overflow"))?;
        if self.depth > MAX_JSON_DEPTH {
            return Err(E::custom("JSON nesting depth exceeded"));
        }
        Ok(())
    }

    fn leave(&mut self) {
        self.depth = self.depth.saturating_sub(1);
    }
}

struct JsonShapeSeed<'a> {
    budget: &'a mut JsonBudget,
}

impl<'de> serde::de::DeserializeSeed<'de> for JsonShapeSeed<'_> {
    type Value = ();

    fn deserialize<D>(self, deserializer: D) -> std::result::Result<Self::Value, D::Error>
    where
        D: serde::Deserializer<'de>,
    {
        deserializer.deserialize_any(JsonShapeVisitor {
            budget: self.budget,
        })
    }
}

struct JsonShapeVisitor<'a> {
    budget: &'a mut JsonBudget,
}

impl<'de> Visitor<'de> for JsonShapeVisitor<'_> {
    type Value = ();

    fn expecting(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter.write_str("a bounded JSON value")
    }

    fn visit_bool<E>(self, _: bool) -> std::result::Result<Self::Value, E>
    where
        E: DeError,
    {
        self.budget.visit()
    }

    fn visit_i64<E>(self, _: i64) -> std::result::Result<Self::Value, E>
    where
        E: DeError,
    {
        self.budget.visit()
    }

    fn visit_u64<E>(self, _: u64) -> std::result::Result<Self::Value, E>
    where
        E: DeError,
    {
        self.budget.visit()
    }

    fn visit_f64<E>(self, _: f64) -> std::result::Result<Self::Value, E>
    where
        E: DeError,
    {
        self.budget.visit()
    }

    fn visit_str<E>(self, value: &str) -> std::result::Result<Self::Value, E>
    where
        E: DeError,
    {
        self.budget.visit()?;
        if value.len() > MAX_CONTROL_PAYLOAD_BYTES {
            return Err(E::custom("JSON string exceeds control payload limit"));
        }
        Ok(())
    }

    fn visit_borrowed_str<E>(self, value: &'de str) -> std::result::Result<Self::Value, E>
    where
        E: DeError,
    {
        self.visit_str(value)
    }

    fn visit_string<E>(self, value: String) -> std::result::Result<Self::Value, E>
    where
        E: DeError,
    {
        self.visit_str(&value)
    }

    fn visit_none<E>(self) -> std::result::Result<Self::Value, E>
    where
        E: DeError,
    {
        self.budget.visit()
    }

    fn visit_unit<E>(self) -> std::result::Result<Self::Value, E>
    where
        E: DeError,
    {
        self.budget.visit()
    }

    fn visit_some<D>(self, deserializer: D) -> std::result::Result<Self::Value, D::Error>
    where
        D: serde::Deserializer<'de>,
    {
        deserializer.deserialize_any(self)
    }

    fn visit_newtype_struct<D>(self, deserializer: D) -> std::result::Result<Self::Value, D::Error>
    where
        D: serde::Deserializer<'de>,
    {
        deserializer.deserialize_any(self)
    }

    fn visit_seq<A>(self, mut sequence: A) -> std::result::Result<Self::Value, A::Error>
    where
        A: SeqAccess<'de>,
    {
        self.budget.visit()?;
        self.budget.enter()?;
        let mut items = 0usize;
        while sequence
            .next_element_seed(JsonShapeSeed {
                budget: self.budget,
            })?
            .is_some()
        {
            items = items
                .checked_add(1)
                .ok_or_else(|| A::Error::custom("JSON collection item budget overflow"))?;
            if items > MAX_JSON_COLLECTION_ITEMS {
                return Err(A::Error::custom("JSON collection item budget exceeded"));
            }
        }
        self.budget.leave();
        Ok(())
    }

    fn visit_map<A>(self, mut map: A) -> std::result::Result<Self::Value, A::Error>
    where
        A: MapAccess<'de>,
    {
        self.budget.visit()?;
        self.budget.enter()?;
        let mut entries = 0usize;
        while map.next_key::<IgnoredAny>()?.is_some() {
            entries = entries
                .checked_add(1)
                .ok_or_else(|| A::Error::custom("JSON object item budget overflow"))?;
            if entries > MAX_JSON_COLLECTION_ITEMS {
                return Err(A::Error::custom("JSON object item budget exceeded"));
            }
            map.next_value_seed(JsonShapeSeed {
                budget: self.budget,
            })?;
        }
        self.budget.leave();
        Ok(())
    }
}

fn validate_json_shape(payload: &[u8]) -> Result<()> {
    if payload.len() > MAX_CONTROL_PAYLOAD_BYTES {
        return Err(LuminaError::Transport(
            "JSON payload exceeds configured limit".into(),
        ));
    }
    let mut budget = JsonBudget::default();
    let mut deserializer = serde_json::Deserializer::from_slice(payload);
    deserializer
        .deserialize_any(JsonShapeVisitor {
            budget: &mut budget,
        })
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    deserializer
        .end()
        .map_err(|error| LuminaError::Transport(error.to_string()))
}

fn parse_json<T: DeserializeOwned>(payload: &[u8]) -> Result<T> {
    validate_json_shape(payload)?;
    serde_json::from_slice(payload).map_err(|error| LuminaError::Transport(error.to_string()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trips_control_messages() {
        let original = ControlMessage::clipboard("hello lumina");
        let encoded = original.encode();
        let decoded = ControlMessage::decode(&encoded).expect("decode");
        assert_eq!(decoded.kind, MSG_CLIPBOARD);
        assert_eq!(decoded.clipboard_text().expect("text"), "hello lumina");
    }

    #[test]
    fn round_trips_desktop_idle_production_statement() {
        let encoded = ControlMessage::desktop_idle_healthy().encode();
        let decoded = ControlMessage::decode(&encoded).expect("decode");
        assert_eq!(decoded.kind, MSG_DESKTOP_IDLE);
        assert!(
            decoded.payload.is_empty(),
            "the idle statement carries no payload by design"
        );
    }

    #[test]
    fn session_intent_preserves_legacy_wire_shape() {
        let payload = SessionOpenPayload::legacy(true);
        assert_eq!(serde_json::to_vec(&payload).unwrap(), br#"{"video":true}"#);

        let ack = SessionOpenAckPayload::accepted_for(&payload, true);
        assert_eq!(serde_json::to_vec(&ack).unwrap(), br#"{"video":true}"#);

        let decoded: SessionOpenPayload = serde_json::from_slice(br#"{"video":false}"#).unwrap();
        assert_eq!(decoded, SessionOpenPayload::legacy(false));
    }

    #[test]
    fn session_intent_versioned_shape_round_trips() {
        let payload = SessionOpenPayload::versioned(true);
        let encoded = serde_json::to_vec(&payload).unwrap();
        assert_eq!(
            encoded,
            br#"{"protocol_version":1,"features":["video"],"video":true}"#
        );
        assert_eq!(
            serde_json::from_slice::<SessionOpenPayload>(&encoded).unwrap(),
            payload
        );
    }

    #[test]
    fn unsupported_session_version_ack_is_stable_and_bounded() {
        let ack = SessionOpenAckPayload::unsupported_version(99);
        let encoded = serde_json::to_vec(&ack).unwrap();
        assert!(encoded.len() <= SESSION_INTENT_MAX_BYTES);
        assert_eq!(
            encoded,
            br#"{"error":{"code":"unsupported_version","message":"Update the host and viewer to a compatible protocol version.","supported_versions":[1],"received_version":99}}"#
        );
        assert_eq!(
            ack.error.as_ref().unwrap().code,
            SESSION_UNSUPPORTED_VERSION_CODE
        );
    }

    #[test]
    fn round_trips_clipboard_image_payload() {
        let payload = ClipboardPayload::image("image/png", b"\x89PNG\r\n\x1a\n").expect("image");
        let original = ControlMessage::clipboard_payload(&payload);
        let decoded = ControlMessage::decode(&original.encode()).expect("decode");
        let parsed = decoded.parse_clipboard().expect("clipboard");
        assert_eq!(parsed.mime_type.as_deref(), Some("image/png"));
        assert_eq!(parsed.image_bytes().expect("bytes"), b"\x89PNG\r\n\x1a\n");
    }

    #[test]
    fn clipboard_image_decode_rejects_payloads_over_the_raw_image_limit() {
        let oversized = vec![0u8; ClipboardPayload::MAX_IMAGE_BYTES + 1];
        let encoded = base64::Engine::encode(&base64::engine::general_purpose::STANDARD, oversized);
        let payload = ClipboardPayload {
            text: String::new(),
            mime_type: Some("image/png".into()),
            image_base64: Some(encoded),
        };
        assert!(payload.image_bytes().is_none());
    }

    #[test]
    fn round_trips_display_list() {
        let displays = vec![
            DisplayInfo {
                index: 0,
                width: 1920,
                height: 1080,
                name: "Built-in".into(),
                primary: true,
            },
            DisplayInfo {
                index: 1,
                width: 2560,
                height: 1440,
                name: "External".into(),
                primary: false,
            },
        ];
        let original = ControlMessage::display_list(&displays);
        let decoded = ControlMessage::decode(&original.encode()).expect("decode");
        assert_eq!(decoded.parse_display_list().expect("list"), displays);
    }

    #[test]
    fn round_trips_file_chunk() {
        let original = ControlMessage::file_chunk("xfer_42", 128, b"chunk-bytes", false);
        let decoded = ControlMessage::decode(&original.encode()).expect("decode");
        let (id, offset, eof, data) = decoded.parse_file_chunk().expect("chunk");
        assert_eq!(id, "xfer_42");
        assert_eq!(offset, 128);
        assert!(!eof);
        assert_eq!(data, b"chunk-bytes");
    }

    #[test]
    fn rejects_oversized_or_trailing_control_frames() {
        let mut oversized = Vec::from(CONTROL_MAGIC);
        oversized.push(MSG_CHAT);
        oversized.extend_from_slice(
            &u32::try_from(MAX_CONTROL_PAYLOAD_BYTES + 1)
                .expect("test limit fits")
                .to_le_bytes(),
        );
        assert!(ControlMessage::decode(&oversized).is_err());

        let mut trailing = ControlMessage::chat("bounded", false).encode();
        trailing.push(0xff);
        assert!(ControlMessage::decode(&trailing).is_err());
    }

    #[test]
    fn rejects_oversized_file_chunk_id_and_data() {
        let oversized_id = "x".repeat(MAX_TRANSFER_ID_BYTES + 1);
        let id_message = ControlMessage::file_chunk(&oversized_id, 0, b"x", false);
        assert!(id_message.parse_file_chunk().is_err());

        let oversized_data = vec![0u8; FILE_CHUNK_SIZE + 1];
        let data_message = ControlMessage::file_chunk("xfer_42", 0, &oversized_data, false);
        assert!(data_message.parse_file_chunk().is_err());
    }

    #[test]
    fn rejects_non_boolean_file_chunk_flags_and_control_ids() {
        let message = ControlMessage::file_chunk("xfer_42", 0, b"chunk", false);
        let flag_offset = 4 + "xfer_42".len() + 8;
        for flag in 0u8..=u8::MAX {
            let mut malformed = message.clone();
            malformed.payload[flag_offset] = flag;
            let parsed = malformed.parse_file_chunk();
            assert_eq!(parsed.is_ok(), flag <= 1, "unexpected EOF flag {flag}");
        }

        for control in [b'\0', b'\n', b'\r', 0x7f] {
            let mut payload = ControlMessage::file_chunk("xfer_42", 0, b"x", false);
            payload.payload[4] = control;
            assert!(payload.parse_file_chunk().is_err());
        }
    }

    #[test]
    fn rejects_json_shapes_that_exceed_the_collection_budget() {
        let mut payload = Vec::with_capacity(MAX_JSON_COLLECTION_ITEMS * 2 + 2);
        payload.push(b'[');
        for index in 0..=MAX_JSON_COLLECTION_ITEMS {
            if index != 0 {
                payload.push(b',');
            }
            payload.extend_from_slice(b"null");
        }
        payload.push(b']');
        let message = ControlMessage {
            kind: MSG_WHITEBOARD,
            payload,
        };
        assert!(message.parse_whiteboard().is_err());
    }

    #[test]
    fn input_parser_requires_one_bounded_json_value() {
        let valid = ControlMessage::input(r#"{"kind":"key"}"#);
        assert_eq!(valid.parse_input_json().unwrap(), r#"{"kind":"key"}"#);
        assert!(ControlMessage::input("not-json")
            .parse_input_json()
            .is_err());
    }

    #[test]
    fn round_trips_chat() {
        let original = ControlMessage::chat("hello from viewer", false);
        let encoded = original.encode();
        let decoded = ControlMessage::decode(&encoded).expect("decode");
        assert_eq!(decoded.kind, MSG_CHAT);
        let parsed = decoded.parse_chat().expect("chat");
        assert_eq!(parsed.text, "hello from viewer");
        assert!(!parsed.from_host);
        assert!(parsed.timestamp_us > 0);
    }
    #[test]
    fn round_trips_whiteboard() {
        let paths = vec![WhiteboardPath {
            points: vec![(0.1, 0.2), (0.3, 0.4)],
            color: 0xFFFF0000,
            width: 3.0,
            clear: false,
        }];
        let original = ControlMessage::whiteboard(&paths);
        let encoded = original.encode();
        let decoded = ControlMessage::decode(&encoded).expect("decode");
        assert_eq!(decoded.kind, MSG_WHITEBOARD);
        let parsed = decoded.parse_whiteboard().expect("whiteboard");
        assert_eq!(parsed.len(), 1);
        assert!((parsed[0].points[0].0 - 0.1).abs() < 1e-6);
        assert!((parsed[0].points[0].1 - 0.2).abs() < 1e-6);
        assert_eq!(parsed[0].color, 0xFFFF0000);
        assert!((parsed[0].width - 3.0).abs() < 1e-6);
        assert!(!parsed[0].clear);
    }

    #[test]
    fn round_trips_switch_sides() {
        let original = ControlMessage::switch_sides();
        assert_eq!(original.kind, MSG_SWITCH_SIDES);
        assert!(original.payload.is_empty());
        let decoded = ControlMessage::decode(&original.encode()).expect("decode");
        assert_eq!(decoded.kind, MSG_SWITCH_SIDES);
        assert!(decoded.payload.is_empty());
    }

    #[test]
    fn round_trips_scroll_dir() {
        for reversed in [false, true] {
            let original = ControlMessage::set_scroll_dir(reversed);
            assert_eq!(original.kind, MSG_SET_SCROLL_DIR);
            let decoded = ControlMessage::decode(&original.encode()).expect("decode");
            assert_eq!(decoded.kind, MSG_SET_SCROLL_DIR);
            assert_eq!(decoded.parse_scroll_dir().expect("scroll dir"), reversed);
        }
    }
    #[test]
    fn round_trips_permission_request_and_response() {
        let request = ControlMessage::permission_request(&PermissionRequestPayload {
            action: "file_transfer".into(),
            reason: "I need to upload a file".into(),
        });
        let decoded = ControlMessage::decode(&request.encode()).expect("decode");
        assert_eq!(decoded.kind, MSG_PERMISSION_REQUEST);
        let parsed = decoded.parse_permission_request().expect("request");
        assert_eq!(parsed.action, "file_transfer");
        assert_eq!(parsed.reason, "I need to upload a file");

        let response = ControlMessage::permission_response(&PermissionResponsePayload {
            action: "file_transfer".into(),
            granted: true,
            scope: PermissionScope::Once,
        });
        let decoded = ControlMessage::decode(&response.encode()).expect("decode");
        assert_eq!(decoded.kind, MSG_PERMISSION_RESPONSE);
        let parsed = decoded.parse_permission_response().expect("response");
        assert!(parsed.granted);
        assert_eq!(parsed.scope, PermissionScope::Once);
        // serde renders the scope via the renamed variants.
        let raw = serde_json::to_string(&PermissionScope::Always).unwrap();
        assert_eq!(raw, "\"always\"");
    }

    #[test]
    fn round_trips_viewer_waiting() {
        let original = ControlMessage::viewer_waiting(&ViewerWaitingPayload {
            device_id: "dev-1".into(),
            position: 3,
            estimated_wait_seconds: 180,
        });
        let decoded = ControlMessage::decode(&original.encode()).expect("decode");
        assert_eq!(decoded.kind, MSG_VIEWER_WAITING);
        let parsed = decoded.parse_viewer_waiting().expect("waiting");
        assert_eq!(parsed.device_id, "dev-1");
        assert_eq!(parsed.position, 3);
        assert_eq!(parsed.estimated_wait_seconds, 180);
    }

    #[test]
    fn round_trips_session_transfer() {
        let payload = SessionTransferPayload {
            transfer_id: "xfer_99".into(),
            from_device: "viewer-a".into(),
            to_device: "viewer-b".into(),
            message: Some("Escalating to senior support".into()),
        };
        for original in [
            ControlMessage::session_transfer(&payload),
            ControlMessage::transfer_accept(&payload),
            ControlMessage::transfer_decline(&payload),
        ] {
            let decoded = ControlMessage::decode(&original.encode()).expect("decode");
            let parsed = decoded.parse_session_transfer().expect("transfer");
            assert_eq!(parsed, payload);
        }
        assert_eq!(
            ControlMessage::session_transfer(&payload).kind,
            MSG_SESSION_TRANSFER
        );
        assert_eq!(
            ControlMessage::transfer_accept(&payload).kind,
            MSG_TRANSFER_ACCEPT
        );
        assert_eq!(
            ControlMessage::transfer_decline(&payload).kind,
            MSG_TRANSFER_DECLINE
        );

        // An omitted message round-trips as None.
        let no_msg = SessionTransferPayload {
            transfer_id: "xfer_1".into(),
            from_device: "a".into(),
            to_device: "b".into(),
            message: None,
        };
        let decoded = ControlMessage::decode(&ControlMessage::session_transfer(&no_msg).encode())
            .expect("decode");
        assert_eq!(
            decoded.parse_session_transfer().expect("transfer").message,
            None
        );
    }

    #[test]
    fn round_trips_vpn_config() {
        let config = VpnConfig {
            tunnel_name: "luminavpn0".into(),
            mtu: 1400,
            subnet: "10.8.0.0/24".into(),
        };
        let start = ControlMessage::vpn_start(&config);
        assert_eq!(start.kind, MSG_VPN_START);
        let decoded = ControlMessage::decode(&start.encode()).expect("decode");
        assert_eq!(decoded.parse_vpn_config().expect("config"), config);

        let stop = ControlMessage::vpn_stop();
        assert_eq!(stop.kind, MSG_VPN_STOP);
        assert!(stop.payload.is_empty());
    }
}
