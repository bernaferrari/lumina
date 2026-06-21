//! LuminaFlex relay — Rust replacement for relay-server.py (device registry + WebRTC signaling).

use std::collections::HashMap;
use std::fs;
use std::net::SocketAddr;
use std::path::{Path as FsPath, PathBuf};
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::IntoResponse;
use axum::routing::{get, post};
use axum::{Json, Router};
use base64::Engine;
use parking_lot::Mutex;
use rand::RngExt;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tower_http::cors::CorsLayer;
use tower_http::services::ServeDir;
use tracing::info;

type SupportCodeEntry = (String, String, f64);
#[derive(Clone)]
struct AppState {
    devices: Arc<Mutex<HashMap<String, DeviceRecord>>>,
    sessions: Arc<Mutex<HashMap<String, String>>>,
    session_tokens: Arc<Mutex<HashMap<String, String>>>,
    webrtc_signals: Arc<Mutex<HashMap<String, WebRtcRoom>>>,
    rate_hits: Arc<Mutex<HashMap<String, Vec<Instant>>>>,
    web_root: String,
    devices_file: PathBuf,
    public_scheme: String,
    support_codes: Arc<Mutex<HashMap<String, SupportCodeEntry>>>,
    /// session_id -> agreed transport (MOQ, WEBRTC, QUIC)
    session_transports: Arc<Mutex<HashMap<String, String>>>,
}

#[derive(Clone, Serialize, Deserialize)]
struct DeviceRecord {
    id: String,
    name: String,
    platform: String,
    #[serde(default)]
    public_key: String,
    password_hash: String,
    token: String,
    /// Last negotiated transport for relay sessions (MOQ, WEBRTC, QUIC).
    #[serde(default, rename = "agreedTransport")]
    agreed_transport: String,
    #[serde(default, rename = "hostCertB64")]
    host_cert_b64: Option<String>,
    #[serde(rename = "lastSeen")]
    last_seen: f64,
    #[serde(default)]
    pinned: bool,
}

#[derive(Default, Clone)]
struct WebRtcRoom {
    offer: Option<Value>,
    answer: Option<Value>,
    ice: Vec<Value>,
}

#[derive(Deserialize)]
struct RegisterHostRequest {
    #[serde(alias = "hostId")]
    host_id: String,
    #[serde(default)]
    public_key: Option<String>,
}

#[derive(Deserialize)]
struct RegisterDeviceRequest {
    name: String,
    platform: String,
    #[serde(default, alias = "deviceId")]
    device_id: Option<String>,
    #[serde(default, alias = "hostCertB64")]
    host_cert_b64: Option<String>,
}

#[derive(Deserialize)]
struct ConnectDeviceRequest {
    #[serde(alias = "deviceId")]
    device_id: String,
    password: String,
    #[serde(default, rename = "transport")]
    transport: Option<String>,
}

#[derive(Deserialize)]
struct HeartbeatRequest {
    #[serde(alias = "deviceId")]
    device_id: String,
    token: String,
}

#[derive(Deserialize)]
struct WebRtcSignalPost {
    #[serde(alias = "sessionId")]
    session_id: String,
    token: String,
    role: String,
    #[serde(default)]
    sdp: Option<String>,
    #[serde(default)]
    candidate: Option<String>,
    #[serde(default, alias = "sdpMid")]
    sdp_mid: Option<String>,
    #[serde(default, alias = "sdpMLineIndex")]
    sdp_mline_index: Option<i32>,
}

#[derive(Deserialize)]
struct WebRtcSignalQuery {
    #[serde(alias = "sessionId")]
    session_id: String,
    token: String,
    role: String,
}

#[derive(Deserialize)]
struct PendingQuery {
    #[serde(alias = "deviceId")]
    device_id: String,
    token: String,
}

#[derive(Serialize)]
struct DeviceListItem {
    id: String,
    name: String,
    platform: String,
    online: bool,
    #[serde(rename = "lastSeen")]
    last_seen: f64,
    #[serde(default)]
    pinned: bool,
}

const ONLINE_TIMEOUT_SEC: f64 = 90.0;
const RATE_WINDOW: Duration = Duration::from_secs(60);
const RATE_MAX_DEFAULT: usize = 60;
const RATE_MAX_CONNECT: usize = 8;
const SUPPORT_CODE_TTL_SEC: f64 = 3600.0;

fn devices_file_path() -> PathBuf {
    std::env::var("RELAY_DEVICES_FILE")
        .map(PathBuf::from)
        .unwrap_or_else(|_| PathBuf::from("relay/devices.json"))
}

fn load_devices(path: &FsPath) -> HashMap<String, DeviceRecord> {
    let Ok(raw) = fs::read_to_string(path) else {
        return HashMap::new();
    };
    let mut devices: HashMap<String, DeviceRecord> = serde_json::from_str(&raw).unwrap_or_default();
    for (id, record) in &mut devices {
        record.id.clone_from(id);
    }
    devices
}

fn save_devices(path: &FsPath, devices: &HashMap<String, DeviceRecord>) {
    if let Some(parent) = path.parent() {
        let _ = fs::create_dir_all(parent);
    }
    let tmp = path.with_extension("json.tmp");
    if let Ok(payload) = serde_json::to_string_pretty(devices) {
        if fs::write(&tmp, payload).is_ok() {
            let _ = fs::rename(tmp, path);
        }
    }
}

fn persist_devices(state: &AppState) {
    let devices = state.devices.lock().clone();
    save_devices(&state.devices_file, &devices);
}

fn relay_endpoint(headers: &HeaderMap, addr: Option<SocketAddr>, scheme: &str) -> String {
    let host = headers
        .get("host")
        .and_then(|value| value.to_str().ok())
        .filter(|value| !value.is_empty())
        .map(str::to_string)
        .unwrap_or_else(|| {
            addr.map(|socket| format!("{}:{}", socket.ip(), socket.port()))
                .unwrap_or_else(|| "localhost:8080".into())
        });
    format!("{scheme}://{host}")
}

fn build_router(state: AppState, serve_web: bool) -> Router {
    let router = Router::new()
        .route("/health", get(health))
        .route("/v1/bootstrap", get(relay_bootstrap))
        .route("/v1/devices/support-code", post(create_support_code))
        .route("/v1/devices/support-connect", post(connect_support_code))
        .route("/v1/devices/{id}/pin", post(pin_device))
        .route("/v1/hosts/register", post(register_host))
        .route("/v1/devices/register", post(register_device))
        .route("/v1/devices/connect", post(connect_device))
        .route("/v1/devices/heartbeat", post(device_heartbeat))
        .route("/v1/devices", get(list_devices))
        .route("/v1/devices/pending", get(pending_session))
        .route("/v1/sessions", post(create_session))
        .route("/v1/sessions/{id}", get(get_session))
        .route("/v1/webrtc/signal", get(webrtc_signal_get).post(webrtc_signal_post))
        .route("/v1/auth/magic-link/request", post(magic_link_request))
        .layer(CorsLayer::permissive())
        .with_state(state.clone());
    if serve_web {
        router.fallback_service(
            ServeDir::new(state.web_root).append_index_html_on_directories(true),
        )
    } else {
        router
    }
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(tracing_subscriber::EnvFilter::from_default_env())
        .init();

    let port: u16 = std::env::var("RELAY_PORT")
        .ok()
        .and_then(|v| v.parse().ok())
        .unwrap_or(8080);
    let web_root = std::env::var("LUMINA_WEB_ROOT")
        .unwrap_or_else(|_| "../app/web".into());
    let devices_file = devices_file_path();
    let tls_cert = std::env::var("RELAY_TLS_CERT").ok();
    let tls_key = std::env::var("RELAY_TLS_KEY").ok();
    let public_scheme = std::env::var("RELAY_PUBLIC_SCHEME").unwrap_or_else(|_| {
        if tls_cert.is_some() && tls_key.is_some() {
            "https".into()
        } else {
            "http".into()
        }
    });

    let state = AppState {
        devices: Arc::new(Mutex::new(load_devices(&devices_file))),
        sessions: Arc::new(Mutex::new(HashMap::new())),
        session_tokens: Arc::new(Mutex::new(HashMap::new())),
        webrtc_signals: Arc::new(Mutex::new(HashMap::new())),
        rate_hits: Arc::new(Mutex::new(HashMap::new())),
        web_root,
        devices_file,
        public_scheme,
        support_codes: Arc::new(Mutex::new(HashMap::new())),
        session_transports: Arc::new(Mutex::new(HashMap::new())),
    };

    let app = build_router(state, true);
    let addr = SocketAddr::from(([0, 0, 0, 0], port));
    let make_service = app.into_make_service_with_connect_info::<SocketAddr>();

    match (tls_cert, tls_key) {
        (Some(cert_path), Some(key_path)) => {
            let tls = axum_server::tls_rustls::RustlsConfig::from_pem_file(cert_path, key_path).await?;
            info!("lumina-relay listening on https://{addr}");
            axum_server::bind_rustls(addr, tls).serve(make_service).await?;
        }
        _ => {
            info!("lumina-relay listening on http://{addr}");
            axum_server::bind(addr).serve(make_service).await?;
        }
    }
    Ok(())
}


async fn relay_bootstrap(
    State(state): State<AppState>,
    headers: HeaderMap,
) -> Json<Value> {
    let relay_url = relay_endpoint(&headers, None, &state.public_scheme);
    let stun_urls = std::env::var("STUN_URLS")
        .ok()
        .filter(|v| !v.trim().is_empty())
        .unwrap_or_else(|| "stun:stun.l.google.com:19302".into());
    let turn_urls = std::env::var("TURN_URLS")
        .ok()
        .filter(|v| !v.trim().is_empty())
        .unwrap_or_default();
    let turn_user = std::env::var("TURN_USERNAME").unwrap_or_default();
    let turn_cred = std::env::var("TURN_CREDENTIAL").unwrap_or_default();
    Json(json!({
        "relayUrl": relay_url,
        "stunUrls": split_ice_urls(&stun_urls),
        "turnUrl": turn_urls.split(',').next().unwrap_or("").trim(),
        "turnUsername": turn_user,
        "turnCredential": turn_cred,
        "iceServers": ice_servers(),
    }))
}

#[derive(Deserialize)]
struct SupportCodeCreateRequest {
    #[serde(rename = "deviceId")]
    device_id: String,
    token: String,
}

#[derive(Deserialize)]
struct SupportCodeConnectRequest {
    code: String,
}

fn generate_support_code(existing: &HashMap<String, (String, String, f64)>) -> String {
    let mut rng = rand::rng();
    loop {
        let code: String = (0..6)
            .map(|_| char::from(b'0' + rng.random_range(0..10)))
            .collect();
        if !existing.contains_key(&code) {
            return code;
        }
    }
}

async fn create_support_code(
    State(state): State<AppState>,
    Json(body): Json<SupportCodeCreateRequest>,
) -> impl IntoResponse {
    let device = {
        let devices = state.devices.lock();
        devices.get(&body.device_id).cloned()
    };
    let Some(device) = device else {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid device" }))).into_response();
    };
    if device.token != body.token {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid device" }))).into_response();
    }
    let mut codes = state.support_codes.lock();
    let code = generate_support_code(&codes);
    let expires = now_epoch() + SUPPORT_CODE_TTL_SEC;
    codes.insert(code.clone(), (device.id.clone(), device.password_hash.clone(), expires));
    (
        StatusCode::OK,
        Json(json!({
            "code": code,
            "expiresAt": expires,
            "expiresInSec": SUPPORT_CODE_TTL_SEC as i64,
        })),
    )
        .into_response()
}

async fn connect_support_code(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<SupportCodeConnectRequest>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, None), RATE_MAX_CONNECT) {
        return (StatusCode::TOO_MANY_REQUESTS, Json(json!({ "error": "rate limit exceeded" }))).into_response();
    }
    let entry = {
        let mut codes = state.support_codes.lock();
        codes.remove(body.code.trim())
    };
    let Some((device_id, _password_hash, expires)) = entry else {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid or expired code" }))).into_response();
    };
    if now_epoch() > expires {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid or expired code" }))).into_response();
    }
    let device = {
        let devices = state.devices.lock();
        devices.get(&device_id).cloned()
    };
    let Some(device) = device else {
        return (StatusCode::NOT_FOUND, Json(json!({ "error": "device offline" }))).into_response();
    };
    if !device_online(device.last_seen) {
        return (StatusCode::NOT_FOUND, Json(json!({ "error": "device offline" }))).into_response();
    }
    let session_id = uuid::Uuid::new_v4().to_string();
    let token = uuid::Uuid::new_v4().to_string();
    state.sessions.lock().insert(session_id.clone(), device.id.clone());
    state.session_tokens.lock().insert(session_id.clone(), token.clone());
    state
        .session_transports
        .lock()
        .insert(session_id.clone(), "WEBRTC".into());
    let relay_endpoint = relay_endpoint(&headers, None, &state.public_scheme);
    (
        StatusCode::OK,
        Json(json!({
            "deviceId": device.id,
            "sessionId": session_id,
            "token": token,
            "relayEndpoint": relay_endpoint,
            "hostCertB64": device.host_cert_b64,
            "iceServers": ice_servers(),
            "agreedTransport": "WEBRTC",
        })),
    )
        .into_response()
}

#[derive(Deserialize)]
struct PinDeviceRequest {
    token: String,
    pinned: bool,
}

async fn pin_device(
    State(state): State<AppState>,
    Path(id): Path<String>,
    Json(body): Json<PinDeviceRequest>,
) -> impl IntoResponse {
    let mut devices = state.devices.lock();
    let Some(device) = devices.get_mut(&id) else {
        return (StatusCode::NOT_FOUND, Json(json!({ "error": "device not found" }))).into_response();
    };
    if device.token != body.token {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid token" }))).into_response();
    }
    device.pinned = body.pinned;
    drop(devices);
    persist_devices(&state);
    (StatusCode::OK, Json(json!({ "ok": true, "pinned": body.pinned }))).into_response()
}

#[derive(Deserialize)]
struct MagicLinkRequestBody {
    email: String,
}

/// Account sign-in stub — no outbound email yet (CRD P1).
async fn magic_link_request(Json(body): Json<MagicLinkRequestBody>) -> impl IntoResponse {
    let email = body.email.trim();
    if email.is_empty() || !email.contains('@') {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "error": "valid email required" })),
        )
            .into_response();
    }
    (
        StatusCode::ACCEPTED,
        Json(json!({
            "ok": false,
            "status": "not_implemented",
            "message": "Magic-link sign-in is not enabled on this relay yet. Use your 9-digit device ID and password, or a one-time support code.",
            "email": email,
        })),
    )
        .into_response()
}


async fn health(State(state): State<AppState>) -> Json<Value> {
    Json(json!({ "ok": true, "web_root": state.web_root }))
}

fn now_epoch() -> f64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs_f64()
}

fn device_online(last_seen: f64) -> bool {
    now_epoch() - last_seen < ONLINE_TIMEOUT_SEC
}

fn client_ip(headers: &HeaderMap, addr: Option<SocketAddr>) -> String {
    headers
        .get("x-forwarded-for")
        .and_then(|value| value.to_str().ok())
        .and_then(|value| value.split(',').next())
        .map(str::trim)
        .filter(|ip| !ip.is_empty())
        .map(str::to_string)
        .unwrap_or_else(|| {
            addr.map(|socket| socket.ip().to_string())
                .unwrap_or_else(|| "127.0.0.1".into())
        })
}

fn rate_limited(state: &AppState, ip: &str, max_requests: usize) -> bool {
    let now = Instant::now();
    let mut hits = state.rate_hits.lock();
    let entry = hits.entry(ip.to_string()).or_default();
    entry.retain(|stamp| now.duration_since(*stamp) < RATE_WINDOW);
    if entry.len() >= max_requests {
        return true;
    }
    entry.push(now);
    false
}

fn validate_session_token(state: &AppState, session_id: &str, token: &str) -> bool {
    state
        .session_tokens
        .lock()
        .get(session_id)
        .is_some_and(|expected| expected == token)
}

fn ice_servers() -> Vec<Value> {
    let mut servers = Vec::new();

    let stun_urls = std::env::var("STUN_URLS")
        .ok()
        .filter(|value| !value.trim().is_empty())
        .or_else(|| {
            std::env::var("STUN_URL")
                .ok()
                .filter(|value| !value.trim().is_empty())
        })
        .unwrap_or_else(|| "stun:stun.l.google.com:19302".into());
    for url in split_ice_urls(&stun_urls) {
        servers.push(json!({ "urls": [url] }));
    }

    let turn_urls = std::env::var("TURN_URLS")
        .ok()
        .filter(|value| !value.trim().is_empty())
        .or_else(|| {
            std::env::var("TURN_URL")
                .ok()
                .filter(|value| !value.trim().is_empty())
        })
        .unwrap_or_default();
    if !turn_urls.trim().is_empty() {
        let mut entry = json!({ "urls": split_ice_urls(&turn_urls) });
        if let Ok(user) = std::env::var("TURN_USERNAME") {
            if !user.trim().is_empty() {
                entry["username"] = json!(user.trim());
            }
        }
        if let Ok(cred) = std::env::var("TURN_CREDENTIAL") {
            if !cred.trim().is_empty() {
                entry["credential"] = json!(cred.trim());
            }
        }
        servers.push(entry);
    }
    servers
}

fn split_ice_urls(raw: &str) -> Vec<String> {
    raw.split(',')
        .map(str::trim)
        .filter(|url| !url.is_empty())
        .map(str::to_string)
        .collect()
}

fn hash_password(plain: &str) -> String {
    let salt: [u8; 16] = rand::rng().random();
    let params = scrypt::Params::new(14, 8, 1, 32).expect("scrypt params");
    let mut derived = [0u8; 32];
    scrypt::scrypt(plain.as_bytes(), &salt, &params, &mut derived).expect("scrypt hash");
    let salt_b64 = base64::engine::general_purpose::STANDARD.encode(salt);
    let digest_b64 = base64::engine::general_purpose::STANDARD.encode(derived);
    format!("scrypt${salt_b64}${digest_b64}")
}

fn verify_password(plain: &str, stored: &str) -> bool {
    if let Some(rest) = stored.strip_prefix("scrypt$") {
        let mut parts = rest.splitn(2, '$');
        let (Some(salt_b64), Some(digest_b64)) = (parts.next(), parts.next()) else {
            return false;
        };
        let Ok(salt) = base64::engine::general_purpose::STANDARD.decode(salt_b64) else {
            return false;
        };
        let Ok(expected) = base64::engine::general_purpose::STANDARD.decode(digest_b64) else {
            return false;
        };
        let Ok(params) = scrypt::Params::new(14, 8, 1, 32) else {
            return false;
        };
        let mut actual = vec![0u8; expected.len()];
        if scrypt::scrypt(plain.as_bytes(), &salt, &params, &mut actual).is_err() {
            return false;
        }
        return actual == expected;
    }
    plain == stored
}

fn generate_device_id(devices: &HashMap<String, DeviceRecord>) -> String {
    let mut rng = rand::rng();
    loop {
        let id: String = (0..9)
            .map(|_| char::from(b'0' + rng.random_range(0..10)))
            .collect();
        if !devices.contains_key(&id) {
            return id;
        }
    }
}

fn generate_password() -> String {
    const ALPHABET: &[u8] = b"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    let mut rng = rand::rng();
    (0..12)
        .map(|_| ALPHABET[rng.random_range(0..ALPHABET.len())] as char)
        .collect()
}

async fn register_host(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<RegisterHostRequest>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, None), RATE_MAX_DEFAULT) {
        return (StatusCode::TOO_MANY_REQUESTS, Json(json!({ "error": "rate limit exceeded" }))).into_response();
    }
    let token = uuid::Uuid::new_v4().to_string();
    state.session_tokens.lock().insert(body.host_id.clone(), token.clone());
    state.sessions.lock().insert(body.host_id.clone(), body.host_id.clone());
    state.devices.lock().insert(
        body.host_id.clone(),
        DeviceRecord {
            id: body.host_id.clone(),
            name: body.host_id.clone(),
            platform: "host".into(),
            public_key: body.public_key.unwrap_or_default(),
            password_hash: String::new(),
            token: uuid::Uuid::new_v4().to_string(),
            agreed_transport: String::new(),
            host_cert_b64: None,
            last_seen: now_epoch(),
            pinned: false,
        },
    );
    (StatusCode::OK, Json(json!({ "sessionId": body.host_id, "token": token }))).into_response()
}

async fn register_device(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<RegisterDeviceRequest>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, None), RATE_MAX_DEFAULT) {
        return (StatusCode::TOO_MANY_REQUESTS, Json(json!({ "error": "rate limit exceeded" }))).into_response();
    }
    let mut devices = state.devices.lock();
    let (device_id, generated_password) = if let Some(requested) = body.device_id.clone() {
        if let Some(device) = devices.get_mut(&requested) {
            device.name = body.name;
            device.platform = body.platform;
            device.last_seen = now_epoch();
            if body.host_cert_b64.is_some() {
                device.host_cert_b64 = body.host_cert_b64.clone();
            }
            (requested, None)
        } else {
            let id = generate_device_id(&devices);
            let password = generate_password();
            let token = uuid::Uuid::new_v4().to_string();
            devices.insert(
                id.clone(),
                DeviceRecord {
                    id: id.clone(),
                    name: body.name,
                    platform: body.platform,
                    public_key: String::new(),
                    password_hash: hash_password(&password),
                    token,
                    agreed_transport: String::new(),
                    host_cert_b64: body.host_cert_b64.clone(),
                    last_seen: now_epoch(),
                    pinned: false,
                },
            );
            (id, Some(password))
        }
    } else {
        let id = generate_device_id(&devices);
        let password = generate_password();
        let token = uuid::Uuid::new_v4().to_string();
        devices.insert(
            id.clone(),
            DeviceRecord {
                id: id.clone(),
                name: body.name,
                platform: body.platform,
                public_key: String::new(),
                password_hash: hash_password(&password),
                token,
                agreed_transport: String::new(),
                host_cert_b64: body.host_cert_b64.clone(),
                last_seen: now_epoch(),
                pinned: false,
            },
        );
        (id, Some(password))
    };
    let device = devices.get(&device_id).cloned().expect("device exists");
    drop(devices);
    persist_devices(&state);
    (
        StatusCode::OK,
        Json(json!({
            "deviceId": device_id,
            "password": generated_password.unwrap_or_default(),
            "token": device.token,
            "name": device.name,
        })),
    )
        .into_response()
}

async fn connect_device(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<ConnectDeviceRequest>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, None), RATE_MAX_CONNECT) {
        return (StatusCode::TOO_MANY_REQUESTS, Json(json!({ "error": "rate limit exceeded" }))).into_response();
    }
    let device = {
        let devices = state.devices.lock();
        devices.get(&body.device_id).cloned()
    };
    let Some(device) = device else {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid device credentials" }))).into_response();
    };
    if device.password_hash.is_empty() || !verify_password(&body.password, &device.password_hash) {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid device credentials" }))).into_response();
    }
    if !device_online(device.last_seen) {
        return (StatusCode::NOT_FOUND, Json(json!({ "error": "device offline" }))).into_response();
    }
    let session_id = uuid::Uuid::new_v4().to_string();
    let token = uuid::Uuid::new_v4().to_string();
    let agreed = body
        .transport
        .clone()
        .filter(|t| !t.is_empty())
        .unwrap_or_else(|| "WEBRTC".into());
    state
        .session_transports
        .lock()
        .insert(session_id.clone(), agreed.clone());
    state.sessions.lock().insert(session_id.clone(), device.id.clone());
    state.session_tokens.lock().insert(session_id.clone(), token.clone());
    let relay_endpoint = relay_endpoint(&headers, None, &state.public_scheme);
    (
        StatusCode::OK,
        Json(json!({
            "sessionId": session_id,
            "token": token,
            "relayEndpoint": relay_endpoint,
            "hostCertB64": device.host_cert_b64,
            "iceServers": ice_servers(),
            "agreedTransport": agreed,
        })),
    )
        .into_response()
}

async fn device_heartbeat(
    State(state): State<AppState>,
    Json(body): Json<HeartbeatRequest>,
) -> impl IntoResponse {
    let mut devices = state.devices.lock();
    let Some(device) = devices.get_mut(&body.device_id) else {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid device token" }))).into_response();
    };
    if device.token != body.token {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid device token" }))).into_response();
    }
    device.last_seen = now_epoch();
    let last_seen = device.last_seen;
    (StatusCode::OK, Json(json!({ "ok": true, "lastSeen": last_seen }))).into_response()
}

async fn list_devices(State(state): State<AppState>) -> Json<Value> {
    let devices = state.devices.lock();
    let items: Vec<DeviceListItem> = devices
        .values()
        .filter(|device| device_online(device.last_seen))
        .map(|device| DeviceListItem {
            id: device.id.clone(),
            name: device.name.clone(),
            platform: device.platform.clone(),
            online: true,
            last_seen: device.last_seen,
            pinned: device.pinned,
        })
        .collect();
    Json(json!({ "devices": items }))
}

async fn pending_session(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(query): Query<PendingQuery>,
) -> impl IntoResponse {
    if query.device_id.is_empty() || query.token.is_empty() {
        return (StatusCode::BAD_REQUEST, Json(json!({ "error": "deviceId and token required" }))).into_response();
    }
    let device = {
        let devices = state.devices.lock();
        devices.get(&query.device_id).cloned()
    };
    let Some(device) = device else {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid device token" }))).into_response();
    };
    if device.token != query.token {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid device token" }))).into_response();
    }
    let session_id = state
        .sessions
        .lock()
        .iter()
        .find_map(|(session_id, device_id)| (device_id == &query.device_id).then_some(session_id.clone()));
    let Some(session_id) = session_id else {
        return (StatusCode::NOT_FOUND, Json(json!({ "error": "no pending session" }))).into_response();
    };
    let token = state.session_tokens.lock().get(&session_id).cloned();
    let Some(session_token) = token else {
        return (StatusCode::NOT_FOUND, Json(json!({ "error": "session expired" }))).into_response();
    };
    let agreed = state
        .session_transports
        .lock()
        .get(&session_id)
        .cloned()
        .unwrap_or_else(|| "WEBRTC".into());
    let relay_endpoint = relay_endpoint(&headers, None, &state.public_scheme);
    (
        StatusCode::OK,
        Json(json!({
            "sessionId": session_id,
            "sessionToken": session_token,
            "relayEndpoint": relay_endpoint,
            "hostCertB64": device.host_cert_b64,
            "iceServers": ice_servers(),
            "agreedTransport": agreed,
        })),
    )
        .into_response()
}

#[derive(Deserialize)]
struct CreateSessionRequest {
    #[serde(alias = "hostId")]
    host_id: String,
}

async fn create_session(
    State(state): State<AppState>,
    Json(body): Json<CreateSessionRequest>,
) -> impl IntoResponse {
    let token = state
        .sessions
        .lock()
        .get(&body.host_id)
        .and_then(|_| state.session_tokens.lock().get(&body.host_id).cloned())
        .unwrap_or_else(|| uuid::Uuid::new_v4().to_string());
    let session_id = body.host_id.clone();
    state.session_tokens.lock().insert(session_id.clone(), token.clone());
    Json(json!({ "sessionId": session_id, "token": token }))
}

async fn get_session(
    State(state): State<AppState>,
    Path(id): Path<String>,
) -> impl IntoResponse {
    match state.session_tokens.lock().get(&id) {
        Some(token) => (StatusCode::OK, Json(json!({ "sessionId": id, "token": token }))).into_response(),
        None => StatusCode::NOT_FOUND.into_response(),
    }
}

async fn webrtc_signal_get(
    State(state): State<AppState>,
    Query(query): Query<WebRtcSignalQuery>,
) -> impl IntoResponse {
    if !validate_session_token(&state, &query.session_id, &query.token) {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid session token" }))).into_response();
    }
    let room = state.webrtc_signals.lock().get(&query.session_id).cloned();
    let Some(room) = room else {
        return (StatusCode::NOT_FOUND, Json(json!({ "error": "signal not found" }))).into_response();
    };
    let payload = match query.role.as_str() {
        "offer" => room.offer,
        "answer" => room.answer,
        "ice" => Some(json!({ "candidates": room.ice })),
        _ => None,
    };
    match payload {
        Some(value) => (StatusCode::OK, Json(value)).into_response(),
        None => (StatusCode::NOT_FOUND, Json(json!({ "error": "signal not found" }))).into_response(),
    }
}

async fn webrtc_signal_post(
    State(state): State<AppState>,
    Json(body): Json<WebRtcSignalPost>,
) -> impl IntoResponse {
    if body.session_id.is_empty() || body.role.is_empty() {
        return (StatusCode::BAD_REQUEST, Json(json!({ "error": "sessionId and role required" }))).into_response();
    }
    if !validate_session_token(&state, &body.session_id, &body.token) {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid session token" }))).into_response();
    }
    let mut rooms = state.webrtc_signals.lock();
    let room = rooms.entry(body.session_id.clone()).or_default();
    match body.role.as_str() {
        "offer" | "answer" => {
            let payload = json!({
                "sessionId": body.session_id,
                "role": body.role,
                "sdp": body.sdp,
            });
            if body.role == "offer" {
                room.offer = Some(payload);
            } else {
                room.answer = Some(payload);
            }
        }
        "ice" if body.candidate.is_some() => {
            room.ice.push(json!({
                "candidate": body.candidate,
                "sdpMid": body.sdp_mid,
                "sdpMLineIndex": body.sdp_mline_index,
            }));
        }
        _ => {}
    }
    (StatusCode::OK, Json(json!({ "ok": true }))).into_response()
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::body::Body;
    use axum::http::Request;
    use http_body_util::BodyExt;
    use tower::ServiceExt;

    fn test_state() -> AppState {
        AppState {
            devices: Arc::new(Mutex::new(HashMap::new())),
            sessions: Arc::new(Mutex::new(HashMap::new())),
            session_tokens: Arc::new(Mutex::new(HashMap::new())),
            webrtc_signals: Arc::new(Mutex::new(HashMap::new())),
            rate_hits: Arc::new(Mutex::new(HashMap::new())),
            web_root: ".".into(),
            devices_file: PathBuf::from("/tmp/lumina-relay-test-devices.json"),
            public_scheme: "http".into(),
            support_codes: Arc::new(Mutex::new(HashMap::new())),
            session_transports: Arc::new(Mutex::new(HashMap::new())),
        }
    }

    #[tokio::test]
    async fn register_and_connect_device() {
        let state = test_state();
        let app = build_router(state.clone(), false);

        let register = Request::builder()
            .method("POST")
            .uri("/v1/devices/register")
            .header("content-type", "application/json")
            .body(Body::from(r#"{"name":"test-host","platform":"macos"}"#))
            .unwrap();
        let register_response = app.clone().oneshot(register).await.unwrap();
        assert_eq!(register_response.status(), StatusCode::OK);
        let register_body = register_response.into_body().collect().await.unwrap().to_bytes();
        let register_json: Value = serde_json::from_slice(&register_body).unwrap();
        let device_id = register_json["deviceId"].as_str().unwrap().to_string();
        let password = register_json["password"].as_str().unwrap().to_string();
        let token = register_json["token"].as_str().unwrap().to_string();
        assert!(!device_id.is_empty());
        assert!(!password.is_empty());

        let heartbeat = Request::builder()
            .method("POST")
            .uri("/v1/devices/heartbeat")
            .header("content-type", "application/json")
            .body(Body::from(format!(
                r#"{{"deviceId":"{device_id}","token":"{token}"}}"#
            )))
            .unwrap();
        let heartbeat_response = app.clone().oneshot(heartbeat).await.unwrap();
        assert_eq!(heartbeat_response.status(), StatusCode::OK);

        let connect = Request::builder()
            .method("POST")
            .uri("/v1/devices/connect")
            .header("content-type", "application/json")
            .header("host", "relay.test:8080")
            .body(Body::from(format!(
                r#"{{"deviceId":"{device_id}","password":"{password}"}}"#
            )))
            .unwrap();
        let connect_response = app.clone().oneshot(connect).await.unwrap();
        assert_eq!(connect_response.status(), StatusCode::OK);
        let connect_body = connect_response.into_body().collect().await.unwrap().to_bytes();
        let connect_json: Value = serde_json::from_slice(&connect_body).unwrap();
        assert!(connect_json["sessionId"].as_str().is_some());
        assert!(connect_json["token"].as_str().is_some());
        assert_eq!(
            connect_json["relayEndpoint"].as_str(),
            Some("http://relay.test:8080")
        );
        assert!(connect_json["iceServers"].as_array().is_some());

        let pending = Request::builder()
            .method("GET")
            .uri(format!(
                "/v1/devices/pending?deviceId={device_id}&token={token}"
            ))
            .header("host", "relay.test:8080")
            .body(Body::empty())
            .unwrap();
        let pending_response = app.clone().oneshot(pending).await.unwrap();
        assert_eq!(pending_response.status(), StatusCode::OK);
        let pending_body = pending_response.into_body().collect().await.unwrap().to_bytes();
        let pending_json: Value = serde_json::from_slice(&pending_body).unwrap();
        assert_eq!(
            pending_json["relayEndpoint"].as_str(),
            Some("http://relay.test:8080")
        );
        assert!(pending_json["iceServers"].as_array().is_some());
    }

    #[tokio::test]
    async fn connect_device_with_transport_moq_pending_returns_agreed() {
        let state = test_state();
        let app = build_router(state.clone(), false);

        let register = Request::builder()
            .method("POST")
            .uri("/v1/devices/register")
            .header("content-type", "application/json")
            .body(Body::from(r#"{"name":"moq-host","platform":"macos"}"#))
            .unwrap();
        let register_response = app.clone().oneshot(register).await.unwrap();
        assert_eq!(register_response.status(), StatusCode::OK);
        let register_body = register_response.into_body().collect().await.unwrap().to_bytes();
        let register_json: Value = serde_json::from_slice(&register_body).unwrap();
        let device_id = register_json["deviceId"].as_str().unwrap().to_string();
        let password = register_json["password"].as_str().unwrap().to_string();
        let token = register_json["token"].as_str().unwrap().to_string();

        let heartbeat = Request::builder()
            .method("POST")
            .uri("/v1/devices/heartbeat")
            .header("content-type", "application/json")
            .body(Body::from(format!(
                r#"{{"deviceId":"{device_id}","token":"{token}"}}"#
            )))
            .unwrap();
        let heartbeat_response = app.clone().oneshot(heartbeat).await.unwrap();
        assert_eq!(heartbeat_response.status(), StatusCode::OK);

        let connect = Request::builder()
            .method("POST")
            .uri("/v1/devices/connect")
            .header("content-type", "application/json")
            .header("host", "relay.test:8080")
            .body(Body::from(format!(
                r#"{{"deviceId":"{device_id}","password":"{password}","transport":"MOQ"}}"#
            )))
            .unwrap();
        let connect_response = app.clone().oneshot(connect).await.unwrap();
        assert_eq!(connect_response.status(), StatusCode::OK);
        let connect_body = connect_response.into_body().collect().await.unwrap().to_bytes();
        let connect_json: Value = serde_json::from_slice(&connect_body).unwrap();
        assert_eq!(connect_json["agreedTransport"].as_str(), Some("MOQ"));

        let pending = Request::builder()
            .method("GET")
            .uri(format!(
                "/v1/devices/pending?deviceId={device_id}&token={token}"
            ))
            .header("host", "relay.test:8080")
            .body(Body::empty())
            .unwrap();
        let pending_response = app.oneshot(pending).await.unwrap();
        assert_eq!(pending_response.status(), StatusCode::OK);
        let pending_body = pending_response.into_body().collect().await.unwrap().to_bytes();
        let pending_json: Value = serde_json::from_slice(&pending_body).unwrap();
        assert_eq!(pending_json["agreedTransport"].as_str(), Some("MOQ"));
    }


    #[test]
    fn split_ice_urls_parses_comma_separated_entries() {
        assert_eq!(
            split_ice_urls("stun:127.0.0.1:3478, stun:stun.l.google.com:19302"),
            vec![
                "stun:127.0.0.1:3478".to_string(),
                "stun:stun.l.google.com:19302".to_string(),
            ]
        );
    }

    #[tokio::test]
    async fn webrtc_signal_requires_session_token() {
        let state = test_state();
        state
            .session_tokens
            .lock()
            .insert("sess_1".into(), "tok_1".into());
        let app = build_router(state, false);

        let unauthorized = Request::builder()
            .method("POST")
            .uri("/v1/webrtc/signal")
            .header("content-type", "application/json")
            .body(Body::from(
                r#"{"sessionId":"sess_1","token":"wrong","role":"offer","sdp":"v=0"}"#,
            ))
            .unwrap();
        let response = app.clone().oneshot(unauthorized).await.unwrap();
        assert_eq!(response.status(), StatusCode::UNAUTHORIZED);

        let authorized = Request::builder()
            .method("POST")
            .uri("/v1/webrtc/signal")
            .header("content-type", "application/json")
            .body(Body::from(
                r#"{"sessionId":"sess_1","token":"tok_1","role":"offer","sdp":"v=0"}"#,
            ))
            .unwrap();
        let response = app.oneshot(authorized).await.unwrap();
        assert_eq!(response.status(), StatusCode::OK);
    }

    #[test]
    fn password_hash_roundtrip() {
        let plain = "test-password-123";
        let stored = hash_password(plain);
        assert!(verify_password(plain, &stored));
        assert!(!verify_password("wrong", &stored));
    }
}