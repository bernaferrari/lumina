//! Relay application state and request/response DTOs.

use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::Arc;
use std::sync::atomic::AtomicBool;
use std::time::Instant;

use parking_lot::Mutex;
use serde::{Deserialize, Serialize};
use serde_json::Value;

pub(crate) type SupportCodeEntry = (String, String, f64);

#[derive(Clone)]
pub(crate) struct AppState {
    pub(crate) devices: Arc<Mutex<HashMap<String, DeviceRecord>>>,
    pub(crate) sessions: Arc<Mutex<HashMap<String, String>>>,
    pub(crate) session_tokens: Arc<Mutex<HashMap<String, String>>>,
    /// session_id -> last activity epoch-seconds (drives eviction).
    pub(crate) session_activity: Arc<Mutex<HashMap<String, f64>>>,
    pub(crate) webrtc_signals: Arc<Mutex<HashMap<String, WebRtcRoom>>>,
    pub(crate) rate_hits: Arc<Mutex<HashMap<String, Vec<Instant>>>>,
    pub(crate) web_root: String,
    pub(crate) devices_file: PathBuf,
    pub(crate) public_scheme: String,
    pub(crate) support_codes: Arc<Mutex<HashMap<String, SupportCodeEntry>>>,
    /// session_id -> agreed transport (MOQ, WEBRTC, QUIC)
    pub(crate) session_transports: Arc<Mutex<HashMap<String, String>>>,
    /// Append-only session history log (newest pushed at the end), bounded by
    /// [`MAX_SESSION_HISTORY`]. Populated on every successful session connect.
    pub(crate) session_history: Arc<Mutex<Vec<SessionLogEntry>>>,
    /// Debounce flag: set by `persist_devices`, flushed by the background persist loop.
    pub(crate) devices_dirty: Arc<AtomicBool>,
}

#[derive(Clone, Serialize, Deserialize)]
pub(crate) struct DeviceRecord {
    pub(crate) id: String,
    pub(crate) name: String,
    pub(crate) platform: String,
    #[serde(default)]
    pub(crate) public_key: String,
    pub(crate) password_hash: String,
    pub(crate) token: String,
    /// Last negotiated transport for relay sessions (MOQ, WEBRTC, QUIC).
    #[serde(default, rename = "agreedTransport")]
    pub(crate) agreed_transport: String,
    #[serde(default, rename = "hostCertB64")]
    pub(crate) host_cert_b64: Option<String>,
    #[serde(rename = "lastSeen")]
    pub(crate) last_seen: f64,
    #[serde(default)]
    pub(crate) pinned: bool,
    /// Base32 TOTP shared secret. When present, `/v1/devices/connect` requires a
    /// valid `totpCode` (RFC 6238). Cleared by the 2FA disable endpoint.
    #[serde(default)]
    pub(crate) totp_secret: Option<String>,
}

#[derive(Default, Clone)]
pub(crate) struct WebRtcRoom {
    pub(crate) offer: Option<Value>,
    pub(crate) answer: Option<Value>,
    pub(crate) ice: Vec<Value>,
    pub(crate) last_activity: f64,
}

#[derive(Deserialize)]
pub(crate) struct RegisterHostRequest {
    #[serde(alias = "hostId")]
    pub(crate) host_id: String,
    #[serde(default)]
    pub(crate) public_key: Option<String>,
}

#[derive(Deserialize)]
pub(crate) struct RegisterDeviceRequest {
    pub(crate) name: String,
    pub(crate) platform: String,
    #[serde(default, alias = "deviceId")]
    pub(crate) device_id: Option<String>,
    /// Required (owner proof) when re-registering an existing `device_id`.
    #[serde(default)]
    pub(crate) token: Option<String>,
    #[serde(default, alias = "hostCertB64")]
    pub(crate) host_cert_b64: Option<String>,
}

#[derive(Deserialize)]
pub(crate) struct ConnectDeviceRequest {
    #[serde(alias = "deviceId")]
    pub(crate) device_id: String,
    pub(crate) password: String,
    #[serde(default, rename = "transport")]
    pub(crate) transport: Option<String>,
    /// Required when the device has a TOTP secret (2FA enabled).
    #[serde(default, rename = "totpCode", alias = "totp_code")]
    pub(crate) totp_code: Option<String>,
}

/// Body for the auth-gated 2FA endpoints (`token` = device owner proof, same
/// bearer token used by pin/heartbeat).
#[derive(Deserialize)]
pub(crate) struct TwoFaActionRequest {
    pub(crate) token: String,
}

/// Provisioning response for 2FA setup: the raw secret (manual entry) plus an
/// `otpauth://` URL ready to render as a QR code.
#[derive(Serialize)]
pub(crate) struct TwoFaSetupResponse {
    pub(crate) secret: String,
    #[serde(rename = "otpauthUrl")]
    pub(crate) otpauth_url: String,
}

#[derive(Deserialize)]
pub(crate) struct HeartbeatRequest {
    #[serde(alias = "deviceId")]
    pub(crate) device_id: String,
    pub(crate) token: String,
}

#[derive(Deserialize)]
pub(crate) struct WebRtcSignalPost {
    #[serde(alias = "sessionId")]
    pub(crate) session_id: String,
    pub(crate) token: String,
    pub(crate) role: String,
    #[serde(default)]
    pub(crate) sdp: Option<String>,
    #[serde(default)]
    pub(crate) candidate: Option<String>,
    #[serde(default, alias = "sdpMid")]
    pub(crate) sdp_mid: Option<String>,
    #[serde(default, alias = "sdpMLineIndex")]
    pub(crate) sdp_mline_index: Option<i32>,
}

#[derive(Deserialize)]
pub(crate) struct WebRtcSignalQuery {
    #[serde(alias = "sessionId")]
    pub(crate) session_id: String,
    pub(crate) token: String,
    pub(crate) role: String,
}

#[derive(Deserialize)]
pub(crate) struct PendingQuery {
    #[serde(alias = "deviceId")]
    pub(crate) device_id: String,
    pub(crate) token: String,
}

/// Auth carried as query params for `GET` endpoints (`/v1/devices`, `/v1/bootstrap`).
/// A valid session token OR a valid device token is accepted.
#[derive(Deserialize)]
pub(crate) struct AuthQuery {
    #[serde(default, alias = "deviceId")]
    pub(crate) device_id: Option<String>,
    #[serde(default, alias = "sessionId")]
    pub(crate) session_id: Option<String>,
    #[serde(default)]
    pub(crate) token: Option<String>,
}

#[derive(Serialize)]
pub(crate) struct DeviceListItem {
    pub(crate) id: String,
    pub(crate) name: String,
    pub(crate) platform: String,
    pub(crate) online: bool,
    #[serde(rename = "lastSeen")]
    pub(crate) last_seen: f64,
    #[serde(default)]
    pub(crate) pinned: bool,
}

#[derive(Deserialize)]
pub(crate) struct SupportCodeCreateRequest {
    #[serde(rename = "deviceId")]
    pub(crate) device_id: String,
    pub(crate) token: String,
}

#[derive(Deserialize)]
pub(crate) struct SupportCodeConnectRequest {
    pub(crate) code: String,
}

#[derive(Deserialize)]
pub(crate) struct PinDeviceRequest {
    pub(crate) token: String,
    pub(crate) pinned: bool,
}

#[derive(Deserialize)]
pub(crate) struct MagicLinkRequestBody {
    pub(crate) email: String,
}

#[derive(Deserialize)]
pub(crate) struct CreateSessionRequest {
    #[serde(alias = "hostId")]
    pub(crate) host_id: String,
}

/// One row in the append-only session-history log, written on every successful
/// session connect. The viewer IP is stored only as a SHA-256 hash for privacy.
#[derive(Clone, Serialize)]
pub(crate) struct SessionLogEntry {
    /// When the session started (epoch seconds).
    #[serde(rename = "timestamp")]
    pub(crate) timestamp: f64,
    #[serde(rename = "deviceId")]
    pub(crate) device_id: String,
    /// SHA-256 of the viewer IP (base64url), never the raw address.
    #[serde(rename = "viewerIpHash")]
    pub(crate) viewer_ip_hash: String,
    #[serde(rename = "sessionId")]
    pub(crate) session_id: String,
    /// Negotiated transport (MOQ, WEBRTC, QUIC).
    pub(crate) transport: String,
    #[serde(rename = "startedAt")]
    pub(crate) started_at: f64,
    /// When the session ended, finalized by the eviction loop. `None` while live.
    #[serde(rename = "endedAt", skip_serializing_if = "Option::is_none")]
    pub(crate) ended_at: Option<f64>,
}

/// REST automation API: create a session for an owned device (bearer-token auth).
#[derive(Deserialize)]
pub(crate) struct ApiCreateSessionRequest {
    #[serde(alias = "deviceId")]
    pub(crate) device_id: String,
    /// Owner bearer token (proves ownership; acts as the API key).
    pub(crate) token: String,
    #[serde(default, rename = "transport")]
    pub(crate) transport: Option<String>,
}

/// REST automation API: optional `?limit=` query for the history endpoint.
#[derive(Deserialize)]
pub(crate) struct HistoryQuery {
    #[serde(default)]
    pub(crate) limit: Option<usize>,
    #[serde(default, alias = "deviceId")]
    pub(crate) device_id: Option<String>,
    #[serde(default, alias = "sessionId")]
    pub(crate) session_id: Option<String>,
    #[serde(default)]
    pub(crate) token: Option<String>,
}

pub(crate) const ONLINE_TIMEOUT_SEC: f64 = 90.0;
pub(crate) const RATE_WINDOW: std::time::Duration = std::time::Duration::from_secs(60);
pub(crate) const RATE_MAX_DEFAULT: usize = 60;
pub(crate) const RATE_MAX_CONNECT: usize = 8;
pub(crate) const SUPPORT_CODE_TTL_SEC: f64 = 3600.0;
/// Max ICE candidates buffered per WebRTC room (memory bound).
pub(crate) const MAX_ICE_CANDIDATES: usize = 64;
pub(crate) const WEBRTC_SIGNAL_TTL_SEC: f64 = 600.0;
/// Cap on retained session-history rows (newest kept; oldest dropped on insert).
pub(crate) const MAX_SESSION_HISTORY: usize = 1000;
/// Default + hard cap on rows returned by `GET /v1/sessions/history`.
pub(crate) const SESSION_HISTORY_DEFAULT_LIMIT: usize = 50;
