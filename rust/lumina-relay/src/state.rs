//! Relay application state and request/response DTOs.

use std::collections::{HashMap, HashSet};
use std::future::Future;
use std::sync::Arc;
use std::time::Duration;

use parking_lot::RwLock;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use tokio::sync::Semaphore;

use crate::rate_limit::RateLimiter;
use crate::sso::OidcProvider;
use crate::sso_store::SsoStore;
use crate::store::{RegistrationLimits, RelayStore, StoreError, StoreResult};

/// Shared application state handed to every route handler.
///
/// The durable registry lives in the SQLite [`RelayStore`]; everything else is
/// in-memory and ephemeral. All ephemeral maps are grouped behind a single
/// [`RwLock`] (see [`RelayEphemeralState`]) so that a session open/close or an
/// eviction sweep touches every related map under one atomic write lock — there
/// is no lock-ordering hazard between maps and multi-map updates are
/// transactional.
#[derive(Clone)]
pub struct AppState {
    /// Durable device/session/support-code/session-history registry (SQLite).
    pub store: Arc<RelayStore>,
    /// All in-memory (non-durable) maps, guarded by one [`RwLock`].
    pub ephemeral: Arc<RwLock<RelayEphemeralState>>,
    pub web_root: String,
    pub public_scheme: String,
    /// Whether the relay terminates TLS itself (`RELAY_TLS_CERT` +
    /// `RELAY_TLS_KEY` both set). Drives the `Strict-Transport-Security`
    /// response header, which is only meaningful on TLS listeners.
    pub tls_enabled: bool,
    /// Cap on the per-device connection queue (0 disables queueing).
    pub max_queue_size: usize,
    /// Administrative enrollment token; never sent to connecting viewers.
    pub registration_token: Option<String>,
    /// Explicit development-only opt-in for unauthenticated enrollment.
    pub open_registration: bool,
    /// OIDC Relying Party. `None` when the `RELAY_OIDC_*` env vars are unset
    /// (SSO disabled — fully backward compatible).
    #[allow(clippy::redundant_allocation)]
    pub oidc: Option<Arc<OidcProvider>>,
    /// Durable device↔identity ownership bindings (the `sso_subjects` table).
    pub sso_store: Arc<SsoStore>,
    /// `RELAY_SSO_REQUIRED_GROUPS` allowlist. When non-empty, only viewers in
    /// one of these groups may connect to an enterprise-managed host.
    pub sso_required_groups: Vec<String>,
    /// Admission gate for blocking database work (see [`AppState::db`]). Sized
    /// to the SQLite pool so a blocking worker almost never waits on the pool.
    pub db_slots: Arc<Semaphore>,
    /// Per-network rate limiter. Has its own lock, separate from `ephemeral`.
    pub limiter: Arc<RateLimiter>,
    /// Caps applied atomically when a new device row is minted.
    pub registration_limits: RegistrationLimits,
    /// Registered-but-never-used devices older than this are pruned.
    pub unused_device_ttl_secs: f64,
}

/// How long a request may queue for a database slot before it is refused
/// with 503 instead of piling up blocking threads.
pub const DB_QUEUE_TIMEOUT: Duration = Duration::from_secs(2);

impl AppState {
    /// Run blocking database work off the async workers.
    ///
    /// SQLite calls block, so they must never run on a Tokio worker thread
    /// (one slow query would stall every request multiplexed onto it). The
    /// closure runs on the blocking pool after acquiring one of `db_slots`; if
    /// no slot frees up within [`DB_QUEUE_TIMEOUT`] the call fails fast with
    /// [`StoreError::Busy`] (HTTP 503) rather than queuing without bound. The
    /// closure receives the whole state so it can combine store calls with
    /// brief ephemeral-map updates, but it must not await.
    pub fn db<T, F>(
        &self,
        work: F,
    ) -> impl Future<Output = StoreResult<T>> + Send + 'static + use<T, F>
    where
        F: FnOnce(&AppState) -> StoreResult<T> + Send + 'static,
        T: Send + 'static,
    {
        let state = self.clone();
        async move {
            let slot = match tokio::time::timeout(
                DB_QUEUE_TIMEOUT,
                Arc::clone(&state.db_slots).acquire_owned(),
            )
            .await
            {
                Ok(Ok(slot)) => slot,
                Ok(Err(_closed)) => return Err(StoreError::busy("database gate closed")),
                Err(_elapsed) => return Err(StoreError::busy("database queue is full")),
            };
            tokio::task::spawn_blocking(move || {
                let _slot = slot;
                work(&state)
            })
            .await
            .map_err(|error| {
                StoreError::internal(anyhow::anyhow!("database worker failed: {error}"))
            })?
        }
    }
}

/// All of the relay's in-memory maps, grouped behind one [`RwLock`] on
/// [`AppState::ephemeral`]. Holding a single guard lets a session open/close
/// update every related map atomically.
#[derive(Default)]
pub struct RelayEphemeralState {
    /// Live session_id -> owning device id (ephemeral hot index).
    pub sessions: HashMap<String, String>,
    /// session_id -> viewer-role bearer token (the token `connect` and
    /// `support-connect` return). Auth cache; the ledger is durable.
    pub session_tokens: HashMap<String, String>,
    /// session_id -> host-role bearer token. Handed out only by the
    /// device-authenticated `GET /v1/devices/pending` poll, so only the host
    /// may post the SDP answer and host ICE candidates.
    pub session_host_tokens: HashMap<String, String>,
    /// session_id -> last activity epoch-seconds (drives eviction).
    pub session_activity: HashMap<String, f64>,
    /// session_id -> creation epoch-seconds. Anchors the ghost rules: an
    /// unsignaled session stops being refreshed by host pending polls after
    /// [`SESSION_UNSIGNALED_TOUCH_GRACE_SEC`] and is evicted outright once it
    /// outlives [`SESSION_UNSIGNALED_EVICTION_SEC`].
    pub session_created: HashMap<String, f64>,
    /// Sessions that exchanged at least one SDP offer/answer or ICE
    /// candidate. A session missing from this set is a "ghost" — opened but
    /// never signaled — and must not be kept alive by host pending polls.
    pub signaled_sessions: HashSet<String>,
    pub eviction_revision: u64,
    pub pending_evictions: HashMap<String, (String, f64)>,
    pub webrtc_signals: HashMap<String, WebRtcRoom>,
    /// session_id -> agreed transport (MOQ, WEBRTC, QUIC) — ephemeral.
    pub session_transports: HashMap<String, String>,
    /// session_id -> base64url/random E2EE credential for wormhole/support
    /// sessions (viewer and host both need the same secret; device password
    /// is never sent to the helper).
    pub session_e2ee_secrets: HashMap<String, String>,
    /// device_id -> FIFO queue of viewers waiting for the active session to end.
    pub viewer_queues: HashMap<String, Vec<QueuedViewer>>,
    /// viewer_id -> session credentials minted on promotion; consumed on pickup.
    pub promoted_viewers: HashMap<String, PromotedSession>,
    /// transfer_id -> an in-flight session handoff awaiting the target's
    /// accept/decline. Drives the relay-side coordination of session transfers
    /// without disconnecting the host; also persisted in the durable ledger.
    pub pending_transfers: HashMap<String, TransferRequest>,
    /// device_id -> the last TOTP time step accepted on connect, so a code
    /// works once. Pruned once the step is outside the skew window.
    pub totp_last_steps: HashMap<String, u64>,
}

/// Which side of a relay session a session bearer token belongs to.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SessionRole {
    /// The connecting viewer (offerer). Holds the token returned by
    /// `/v1/devices/connect`, `/v1/devices/support-connect` and friends.
    Viewer,
    /// The host device (answerer). Holds the token returned by the
    /// device-authenticated pending poll.
    Host,
}

impl SessionRole {
    /// The wire name stamped onto ICE entries (`"viewer"` / `"host"`).
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Viewer => "viewer",
            Self::Host => "host",
        }
    }
}

/// The two bearer tokens minted for every relay session.
#[derive(Clone, Debug)]
pub struct SessionCredentials {
    /// Viewer-role token, returned to whoever opened the session.
    pub viewer: String,
    /// Host-role token, returned only to the host device's pending poll.
    pub host: String,
}

impl SessionCredentials {
    /// Two independent random UUIDv4 tokens.
    pub fn mint() -> Self {
        Self {
            viewer: uuid::Uuid::new_v4().to_string(),
            host: uuid::Uuid::new_v4().to_string(),
        }
    }
}

/// An in-flight session transfer (handoff) coordinated by the relay. Mirrored
/// to the durable `session_transfers` ledger; the ephemeral copy lets the
/// accept/decline endpoints resolve a transfer under one lock without a store
/// round-trip.
#[derive(Clone, Serialize, Deserialize)]
pub struct TransferRequest {
    #[serde(rename = "transferId")]
    pub transfer_id: String,
    #[serde(rename = "sessionId")]
    pub session_id: String,
    #[serde(rename = "fromDeviceId")]
    pub from_device_id: String,
    #[serde(rename = "toDeviceId")]
    pub to_device_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub message: Option<String>,
    #[serde(rename = "createdAt")]
    pub created_at: f64,
    /// The fresh relay session minted for the target viewer. The current
    /// session stays alive; this new session is what the target connects to
    /// once it accepts, and what the host discovers via its pending-session poll.
    #[serde(rename = "newSessionId")]
    pub new_session_id: String,
    /// Bearer token authorizing the target's new session traffic.
    #[serde(rename = "newSessionToken", skip_serializing_if = "Option::is_none")]
    pub new_session_token: Option<String>,
}

#[derive(Clone, Serialize, Deserialize)]
pub struct DeviceRecord {
    pub id: String,
    pub name: String,
    pub platform: String,
    #[serde(default)]
    pub public_key: String,
    pub password_hash: String,
    pub token: String,
    /// Last negotiated transport for relay sessions (MOQ, WEBRTC, QUIC).
    #[serde(default, rename = "agreedTransport")]
    pub agreed_transport: String,
    #[serde(default, rename = "hostCertB64")]
    pub host_cert_b64: Option<String>,
    #[serde(rename = "lastSeen")]
    pub last_seen: f64,
    #[serde(default)]
    pub pinned: bool,
    /// Base32 TOTP shared secret. When present, `/v1/devices/connect` requires a
    /// valid `totpCode` (RFC 6238). Cleared by the 2FA disable endpoint.
    #[serde(default)]
    pub totp_secret: Option<String>,
}

#[derive(Default, Clone)]
pub struct WebRtcRoom {
    pub generation: u32,
    pub restart_supported: bool,
    pub answered: bool,
    pub offer: Option<Value>,
    pub answer: Option<Value>,
    pub ice: Vec<Value>,
    pub last_activity: f64,
}

#[derive(Deserialize)]
pub struct RegisterHostRequest {
    #[serde(alias = "hostId")]
    pub host_id: String,
    #[serde(default)]
    pub public_key: Option<String>,
    /// Owner bearer token — required when refreshing an existing device id.
    #[serde(default)]
    pub token: Option<String>,
}

#[derive(Deserialize)]
pub struct RegisterDeviceRequest {
    pub name: String,
    pub platform: String,
    #[serde(default, alias = "deviceId")]
    pub device_id: Option<String>,
    /// Required (owner proof) when re-registering an existing `device_id`.
    #[serde(default)]
    pub token: Option<String>,
    #[serde(default, alias = "hostCertB64")]
    pub host_cert_b64: Option<String>,
    /// Optional OIDC ID token. When present (and SSO is enabled), the device is
    /// bound to the verified identity and becomes "enterprise-managed".
    #[serde(default, alias = "oidcToken", rename = "oidc_token")]
    pub oidc_token: Option<String>,
}

#[derive(Deserialize)]
pub struct ConnectDeviceRequest {
    #[serde(alias = "deviceId")]
    pub device_id: String,
    pub password: String,
    #[serde(default, rename = "transport")]
    pub transport: Option<String>,
    /// Required when the device has a TOTP secret (2FA enabled).
    #[serde(default, rename = "totpCode", alias = "totp_code")]
    pub totp_code: Option<String>,
    /// When `true` and the device already has an active session, the viewer is
    /// placed in the connection queue instead of opening a second session.
    #[serde(default)]
    pub queue: bool,
    /// Optional SSO credential: a relay token (from `/v1/auth/sso/callback` or
    /// `/verify`) or a raw OIDC ID token. Required when connecting to an
    /// enterprise-managed host (group-based ACL).
    #[serde(default, alias = "oidcToken", rename = "oidc_token")]
    pub oidc_token: Option<String>,
}

/// Body for the auth-gated 2FA endpoints (`token` = device owner proof, same
/// bearer token used by pin/heartbeat).
#[derive(Deserialize)]
pub struct TwoFaActionRequest {
    pub token: String,
}

/// Provisioning response for 2FA setup: the raw secret (manual entry) plus an
/// `otpauth://` URL ready to render as a QR code.
#[derive(Serialize)]
pub struct TwoFaSetupResponse {
    pub secret: String,
    #[serde(rename = "otpauthUrl")]
    pub otpauth_url: String,
}

#[derive(Deserialize)]
pub struct HeartbeatRequest {
    #[serde(alias = "deviceId")]
    pub device_id: String,
    pub token: String,
}

#[derive(Deserialize)]
pub struct WebRtcSignalPost {
    #[serde(default)]
    pub generation: u32,
    #[serde(default, alias = "restartSupported")]
    pub restart_supported: bool,
    #[serde(alias = "sessionId")]
    pub session_id: String,
    pub token: String,
    pub role: String,
    #[serde(default)]
    pub sdp: Option<String>,
    #[serde(default)]
    pub candidate: Option<String>,
    #[serde(default, alias = "sdpMid")]
    pub sdp_mid: Option<String>,
    #[serde(default, alias = "sdpMLineIndex")]
    pub sdp_mline_index: Option<i32>,
    /// Sender's peer role ("host" or "viewer"), stamped onto the ICE entries
    /// this POST appends so each side can apply only remote candidates.
    /// Older clients omit it; their entries are tagged "unknown".
    #[serde(default, alias = "peerRole")]
    pub peer_role: Option<String>,
}

#[derive(Deserialize)]
pub struct WebRtcSignalQuery {
    #[serde(alias = "sessionId")]
    pub session_id: String,
    pub role: String,
    /// Cursor for `role=ice`: return only entries whose `ts` is strictly
    /// greater than this epoch-seconds value. Absent → the full list
    /// (backward compatible with in-flight clients).
    #[serde(default)]
    pub since: Option<f64>,
}

#[derive(Deserialize)]
pub struct PendingQuery {
    #[serde(alias = "deviceId")]
    pub device_id: String,
    /// When `true`, return *all* pending sessions for the device as
    /// `{"sessions": [...]}` (multi-viewer fan-out). Without it the endpoint
    /// keeps its backward-compatible single-session shape.
    #[serde(default)]
    pub all: bool,
}

/// Auth carried as query params for `GET` endpoints (`/v1/devices`, `/v1/bootstrap`).
/// A valid session token OR a valid device token is accepted.
#[derive(Deserialize)]
pub struct AuthQuery {
    #[serde(default, alias = "deviceId")]
    pub device_id: Option<String>,
    #[serde(default, alias = "sessionId")]
    pub session_id: Option<String>,
}

#[derive(Serialize)]
pub struct DeviceListItem {
    pub id: String,
    pub name: String,
    pub platform: String,
    pub online: bool,
    #[serde(rename = "lastSeen")]
    pub last_seen: f64,
    #[serde(default)]
    pub pinned: bool,
}

#[derive(Deserialize)]
pub struct SupportCodeCreateRequest {
    #[serde(rename = "deviceId")]
    pub device_id: String,
    pub token: String,
}

#[derive(Deserialize)]
pub struct SupportCodeConnectRequest {
    pub code: String,
}

#[derive(Deserialize)]
pub struct PinDeviceRequest {
    pub token: String,
    pub pinned: bool,
}

#[derive(Deserialize)]
pub struct MagicLinkRequestBody {
    pub email: String,
}

/// One row in the append-only session-history log, written on every successful
/// session connect. The viewer IP is stored only as a SHA-256 hash for privacy.
#[derive(Clone, Serialize)]
pub struct SessionLogEntry {
    /// When the session started (epoch seconds).
    #[serde(rename = "timestamp")]
    pub timestamp: f64,
    #[serde(rename = "deviceId")]
    pub device_id: String,
    /// SHA-256 of the viewer IP (base64url), never the raw address.
    #[serde(rename = "viewerIpHash")]
    pub viewer_ip_hash: String,
    #[serde(rename = "sessionId")]
    pub session_id: String,
    /// Negotiated transport (MOQ, WEBRTC, QUIC).
    pub transport: String,
    #[serde(rename = "startedAt")]
    pub started_at: f64,
    /// When the session ended, finalized by the eviction loop. `None` while live.
    #[serde(rename = "endedAt", skip_serializing_if = "Option::is_none")]
    pub ended_at: Option<f64>,
    /// Free-form operator note attached to a (typically completed) session.
    #[serde(rename = "notes", default, skip_serializing_if = "String::is_empty")]
    pub notes: String,
    /// Operator-assigned tags (persisted in SQLite as a JSON array string).
    #[serde(rename = "tags", default, skip_serializing_if = "Vec::is_empty")]
    pub tags: Vec<String>,
}

/// One viewer held in a device's connection queue, waiting for the active
/// session to end. Secret fields (token, transport, IP hash) are never
/// serialized into queue-status responses.
#[derive(Clone, Serialize)]
pub struct QueuedViewer {
    #[serde(rename = "viewerId")]
    pub viewer_id: String,
    #[serde(rename = "queuedAt")]
    pub queued_at: f64,
    #[serde(skip)]
    pub token: String,
    #[serde(skip)]
    pub transport: String,
    #[serde(skip)]
    pub viewer_ip_hash: String,
    /// Last time the viewer polled its queue position (epoch seconds). A
    /// viewer that stops polling for [`QUEUED_VIEWER_IDLE_TTL_SEC`] is
    /// dropped from the queue.
    #[serde(skip)]
    pub last_seen: f64,
}

/// A queued viewer that has been promoted to a live session; the viewer
/// collects these credentials on its next queue poll, then the entry is dropped.
#[derive(Clone)]
pub struct PromotedSession {
    pub session_id: String,
    /// Bearer token authorizing the promoted session's signal/heartbeat traffic.
    pub token: String,
    /// The viewer's queue token, retained so the promotion is authenticated on
    /// pickup by the rightful viewer.
    pub viewer_token: String,
    /// When the promotion happened (epoch seconds). Uncollected promotions
    /// are dropped after [`PROMOTED_PICKUP_TTL_SEC`].
    pub promoted_at: f64,
}

/// Body for `PUT /v1/sessions/{id}/notes` — update notes/tags on the most
/// recent history row for a session (device-owner auth via `token`).
#[derive(Deserialize)]
pub struct NotesUpdateRequest {
    pub token: String,
    #[serde(default)]
    pub notes: Option<String>,
    /// When omitted the tags are left untouched; supply an empty array to clear.
    #[serde(default)]
    pub tags: Option<Vec<String>>,
}

/// Body for `POST /v1/sessions/{id}/close` — explicit session teardown.
/// `token` is either the session's viewer token or the owning device's
/// bearer token (same body-token convention as `/v1/webrtc/signal`).
#[derive(Deserialize)]
pub struct CloseSessionRequest {
    pub token: String,
}

/// Body for `POST /v1/sessions/{id}/transfer` — hand the active session off to
/// another viewer. Authenticated by the current viewer's session `token`.
#[derive(Deserialize)]
pub struct TransferSessionRequest {
    /// Session bearer token proving the caller owns the active session.
    pub token: String,
    #[serde(alias = "targetDeviceId")]
    pub target_device_id: String,
    /// Optional human note shown to the target (e.g. "Escalating to senior support").
    #[serde(default)]
    pub message: Option<String>,
}

/// Body for `POST /v1/sessions/transfer/{transfer_id}/accept` and `/decline` —
/// the target viewer's decision on an incoming handoff. Authenticated by the
/// target device's bearer `token`.
#[derive(Deserialize)]
pub struct TransferActionRequest {
    pub token: String,
}

/// Query params for `GET /v1/devices/{id}/queue`. A device token yields the
/// full queue (host view); a viewer token + `viewerId` yields that viewer's
/// position or promoted-session credentials.
#[derive(Deserialize)]
pub struct QueueQuery {
    #[serde(default, alias = "viewerId")]
    pub viewer_id: String,
}

/// REST automation API: create a session for an owned device (bearer-token auth).
#[derive(Deserialize)]
pub struct ApiCreateSessionRequest {
    #[serde(alias = "deviceId")]
    pub device_id: String,
    /// Owner bearer token (proves ownership; acts as the API key).
    pub token: String,
    #[serde(default, rename = "transport")]
    pub transport: Option<String>,
}

/// REST automation API: optional `?limit=` query for the history endpoint.
#[derive(Deserialize)]
pub struct HistoryQuery {
    #[serde(default)]
    pub limit: Option<usize>,
    #[serde(default, alias = "deviceId")]
    pub device_id: Option<String>,
    #[serde(default, alias = "sessionId")]
    pub session_id: Option<String>,
}

/// Query params for `GET /v1/sessions/transfer/incoming` — a device polls for
/// session transfers addressed to it. Authenticated by the device bearer `token`.
#[derive(Deserialize)]
pub struct TransferIncomingQuery {
    #[serde(alias = "deviceId")]
    pub device_id: String,
}

pub const ONLINE_TIMEOUT_SEC: f64 = 90.0;
pub const RATE_WINDOW: std::time::Duration = std::time::Duration::from_secs(60);
pub const RATE_MAX_DEFAULT: usize = 60;
pub const RATE_MAX_CONNECT: usize = 8;
/// New-device registrations per network source per [`RATE_REGISTER_WINDOW`]
/// (owner refreshes of an existing device are charged to the default budget).
pub const RATE_MAX_REGISTER: usize = 10;
pub const RATE_REGISTER_WINDOW: std::time::Duration = std::time::Duration::from_secs(600);
/// WebRTC signaling posts per network source per [`RATE_WINDOW`]. ICE trickle
/// is bursty, so this is looser than the default API budget.
pub const RATE_MAX_SIGNAL: usize = 600;
/// Failed session-token checks per network source per [`RATE_WINDOW`] before
/// the source is refused without any authentication work.
pub const RATE_MAX_AUTH_FAILURES: usize = 30;
/// Default retention for registered-but-never-used devices.
pub const UNUSED_DEVICE_TTL_SEC_DEFAULT: f64 = 24.0 * 3600.0;
/// Lifetime of a support code. Ten minutes covers reading a code out over
/// the phone; the browser invitation it is minted for lives at most five.
pub const SUPPORT_CODE_TTL_SEC: f64 = 600.0;
/// Live support codes per device. Minting another revokes the oldest, which
/// bounds how many codes a guesser can hit at once.
pub const MAX_LIVE_SUPPORT_CODES_PER_DEVICE: usize = 4;
/// Failed support-code redemptions relay-wide per [`RATE_WINDOW`]. Once spent,
/// every redemption is refused (429) until the window slides, so distributed
/// guessing of the 10^6 code space is bounded no matter how many sources
/// take part. Each failure also counts against the source's
/// [`RATE_MAX_AUTH_FAILURES`].
pub const GLOBAL_SUPPORT_FAILURE_BUDGET: u64 = 60;
/// Max ICE candidates buffered per side of a WebRTC room (memory bound). Each
/// side has its own budget so one peer cannot push out the other's.
pub const MAX_ICE_CANDIDATES: usize = 64;
/// Largest accepted SDP offer/answer. Real ones are a few KiB.
pub const MAX_SDP_BYTES: usize = 64 * 1024;
/// Largest accepted ICE candidate line (real ones are ~100-200 bytes) and
/// `sdpMid` tag.
pub const MAX_ICE_CANDIDATE_BYTES: usize = 4 * 1024;
pub const MAX_SDP_MID_BYTES: usize = 256;
pub const WEBRTC_SIGNAL_TTL_SEC: f64 = 600.0;
/// Cap on retained session-history rows (newest kept; oldest dropped on insert).
pub const MAX_SESSION_HISTORY: usize = 1000;
/// Default + hard cap on rows returned by `GET /v1/sessions/history`.
pub const SESSION_HISTORY_DEFAULT_LIMIT: usize = 50;
/// Default per-device connection-queue capacity.
pub const MAX_QUEUE_SIZE_DEFAULT: usize = 5;
/// Coarse per-viewer wait estimate used for `estimatedWaitSeconds`.
pub const ESTIMATED_WAIT_PER_VIEWER_SEC: u64 = 60;
/// Grace window during which a host's pending poll still refreshes a session
/// that has never exchanged SDP/ICE ("ghost").
pub const SESSION_UNSIGNALED_TOUCH_GRACE_SEC: f64 = 30.0;
/// Hard age at which an unsignaled ghost session is evicted even if the
/// device is online and polling for it.
pub const SESSION_UNSIGNALED_EVICTION_SEC: f64 = 120.0;
/// Open relay sessions one device may have at once (live + pending). Every
/// open session appears in the host's pending poll, so this stays well below
/// the host agent's `MAX_PENDING_SESSIONS` (128); new sessions beyond it are
/// refused with 429 `device_session_cap`.
pub const MAX_SESSIONS_PER_DEVICE: usize = 32;
/// Open relay sessions relay-wide; more are refused with 503
/// `relay_session_capacity`.
pub const MAX_OPEN_SESSIONS: usize = 65_536;
/// A queued viewer that has not polled its position for this long is
/// dropped from the connection queue.
pub const QUEUED_VIEWER_IDLE_TTL_SEC: f64 = 180.0;
/// A promoted viewer must collect its session credentials within this
/// window (the minted session is reaped as a ghost at the same age).
pub const PROMOTED_PICKUP_TTL_SEC: f64 = SESSION_UNSIGNALED_EVICTION_SEC;
/// In-flight session handoffs relay-wide; more are refused with 503.
pub const MAX_PENDING_TRANSFERS: usize = 1024;
/// A handoff the target has not accepted or declined within this window
/// expires (it also expires as soon as its minted session is evicted).
pub const PENDING_TRANSFER_TTL_SEC: f64 = 600.0;
