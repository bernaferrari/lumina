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

pub(crate) const ONLINE_TIMEOUT_SEC: f64 = 90.0;
pub(crate) const RATE_WINDOW: std::time::Duration = std::time::Duration::from_secs(60);
pub(crate) const RATE_MAX_DEFAULT: usize = 60;
pub(crate) const RATE_MAX_CONNECT: usize = 8;
pub(crate) const SUPPORT_CODE_TTL_SEC: f64 = 3600.0;
/// Max ICE candidates buffered per WebRTC room (memory bound).
pub(crate) const MAX_ICE_CANDIDATES: usize = 64;
/// WebRTC signaling rooms are evicted after this many seconds of inactivity.
pub(crate) const WEBRTC_SIGNAL_TTL_SEC: f64 = 600.0;
