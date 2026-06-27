//! HTTP route handlers and router construction.

use std::collections::HashMap;
use std::convert::Infallible;
use std::net::SocketAddr;

use axum::extract::{ConnectInfo, FromRequestParts, Path, Query, State};
use axum::http::request::Parts;
use axum::http::{HeaderMap, HeaderValue, Method, StatusCode, header};
use axum::response::IntoResponse;
use axum::routing::{get, post};
use axum::{Json, Router};
use serde_json::{json, Value};
use tower_http::cors::{AllowOrigin, CorsLayer};
use tower_http::services::ServeDir;

#[cfg(test)]
use {parking_lot::Mutex, std::sync::Arc};

use crate::auth::{
    generate_device_id, generate_password, generate_support_code, generate_totp_secret,
    hash_password, totp_provisioning_url, verify_password, verify_totp,
};
use crate::state::*;
use crate::util::{
    client_ip, constant_time_eq, device_online, hash_viewer_ip, ice_servers, now_epoch,
    persist_devices, rate_limited, relay_endpoint, resolve_authed_device, split_ice_urls,
    touch_session, validate_session_token,
};

pub(crate) fn build_router(state: AppState, serve_web: bool) -> Router {
    let router = Router::new()
        .route("/health", get(health))
        .route("/v1/bootstrap", get(relay_bootstrap))
        .route("/v1/devices/support-code", post(create_support_code))
        .route("/v1/devices/support-connect", post(connect_support_code))
        .route("/v1/devices/{id}/pin", post(pin_device))
        .route("/v1/devices/{id}/2fa/enable", post(enable_2fa))
        .route("/v1/devices/{id}/2fa/setup", post(enable_2fa))
        .route("/v1/devices/{id}/2fa/disable", post(disable_2fa))
        .route("/v1/hosts/register", post(register_host))
        .route("/v1/devices/register", post(register_device))
        .route("/v1/devices/connect", post(connect_device))
        .route("/v1/devices/heartbeat", post(device_heartbeat))
        .route("/v1/devices", get(list_devices))
        .route("/v1/devices/pending", get(pending_session))
        .route("/v1/sessions", post(create_session))
        .route("/v1/sessions/history", get(session_history))
        .route("/v1/sessions/{id}", get(get_session))
        .route("/v1/webrtc/signal", get(webrtc_signal_get).post(webrtc_signal_post))
        .route("/v1/auth/magic-link/request", post(magic_link_request))
        // Automation REST API (AnyDesk parity) — all auth-gated.
        .route("/v1/api/devices", get(api_list_devices))
        .route("/v1/api/sessions/create", post(api_create_session))
        .route("/v1/api/sessions/{id}/status", get(api_session_status))
        .layer(cors_layer())
        .with_state(state.clone());
    if serve_web {
        router.fallback_service(
            ServeDir::new(state.web_root).append_index_html_on_directories(true),
        )
    } else {
        router
    }
}

/// Extractor yielding the immediate TCP peer address when available.
///
/// `Option<ConnectInfo<SocketAddr>>` is not a valid axum 0.8 extractor (the
/// optional-extractor trait is only implemented for `Path`/`Extension`/
/// `MatchedPath`), so this reads the `ConnectInfo` extension directly and yields
/// `None` when absent — which is exactly the case in `oneshot` tests.
#[derive(Clone, Copy, Default)]
struct PeerAddr(Option<SocketAddr>);

impl<S> FromRequestParts<S> for PeerAddr
where
    S: Send + Sync,
{
    type Rejection = Infallible;

    async fn from_request_parts(parts: &mut Parts, _state: &S) -> Result<Self, Self::Rejection> {
        Ok(Self(
            parts
                .extensions
                .get::<ConnectInfo<SocketAddr>>()
                .map(|ci| ci.0),
        ))
    }
}

/// CORS allowlist driven by `RELAY_ALLOWED_ORIGINS` (comma-separated origins).
///
/// When unset/empty, no cross-origin request is allowed (browsers still permit
/// same-origin requests without CORS). This replaces the former
/// `CorsLayer::permissive()` open relay.
fn cors_layer() -> CorsLayer {
    let origins: Vec<HeaderValue> = std::env::var("RELAY_ALLOWED_ORIGINS")
        .unwrap_or_default()
        .split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .filter_map(|s| s.parse::<HeaderValue>().ok())
        .collect();
    if origins.is_empty() {
        return CorsLayer::new();
    }
    CorsLayer::new()
        .allow_origin(AllowOrigin::list(origins))
        .allow_methods([Method::GET, Method::POST, Method::OPTIONS])
        .allow_headers([header::CONTENT_TYPE, header::AUTHORIZATION])
        .allow_credentials(true)
        .max_age(std::time::Duration::from_secs(600))
}

/// Insert a brand-new device record (the requested id is known to be free).
/// Returns its id and the one-time generated password.
fn create_new_device(
    devices: &mut HashMap<String, DeviceRecord>,
    body: &RegisterDeviceRequest,
) -> (String, Option<String>) {
    let id = generate_device_id(devices);
    let password = generate_password();
    let token = uuid::Uuid::new_v4().to_string();
    devices.insert(
        id.clone(),
        DeviceRecord {
            id: id.clone(),
            name: body.name.clone(),
            platform: body.platform.clone(),
            public_key: String::new(),
            password_hash: hash_password(&password),
            token,
            agreed_transport: String::new(),
            host_cert_b64: body.host_cert_b64.clone(),
            last_seen: now_epoch(),
            pinned: false,
            totp_secret: None,
        },
    );
    (id, Some(password))
}

/// Append a session-history row. Bounded: when the log exceeds
/// [`MAX_SESSION_HISTORY`] the oldest entries are dropped.
fn record_session_log(
    state: &AppState,
    device_id: &str,
    session_id: &str,
    transport: &str,
    viewer_ip: &str,
) {
    let started_at = now_epoch();
    let entry = SessionLogEntry {
        timestamp: started_at,
        device_id: device_id.to_string(),
        viewer_ip_hash: hash_viewer_ip(viewer_ip),
        session_id: session_id.to_string(),
        transport: transport.to_string(),
        started_at,
        ended_at: None,
    };
    let mut history = state.session_history.lock();
    history.push(entry);
    let overflow = history.len().saturating_sub(MAX_SESSION_HISTORY);
    if overflow > 0 {
        history.drain(0..overflow);
    }
}

async fn relay_bootstrap(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Query(query): Query<AuthQuery>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_DEFAULT) {
        return (StatusCode::TOO_MANY_REQUESTS, Json(json!({ "error": "rate limit exceeded" }))).into_response();
    }
    // Never hand TURN credentials (or any bootstrap config) to anonymous callers.
    if resolve_authed_device(
        &state,
        query.device_id.as_deref(),
        query.session_id.as_deref(),
        query.token.as_deref(),
    )
    .is_none()
    {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "authentication required" }))).into_response();
    }
    let relay_url = relay_endpoint(&headers, peer.0, &state.public_scheme);
    let stun_urls = std::env::var("STUN_URLS")
        .ok()
        .filter(|v| !v.trim().is_empty())
        .unwrap_or_else(|| "stun:stun.l.google.com:19302".into());
    let turn_urls = std::env::var("TURN_URLS")
        .ok()
        .filter(|v| !v.trim().is_empty())
        .unwrap_or_default();
    let turn_user = std::env::var("TURN_USERNAME").unwrap_or_default();
    // TURN_CREDENTIAL is read ONLY from the environment (no baked-in default).
    let turn_cred = std::env::var("TURN_CREDENTIAL").unwrap_or_default();
    (
        StatusCode::OK,
        Json(json!({
            "relayUrl": relay_url,
            "stunUrls": split_ice_urls(&stun_urls),
            "turnUrl": turn_urls.split(',').next().unwrap_or("").trim(),
            "turnUsername": turn_user,
            "turnCredential": turn_cred,
            "iceServers": ice_servers(),
        })),
    )
        .into_response()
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
    peer: PeerAddr,
    Json(body): Json<SupportCodeConnectRequest>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_CONNECT) {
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
    touch_session(&state, &session_id);
    record_session_log(&state, &device.id, &session_id, "WEBRTC", &client_ip(&headers, peer.0));
    let relay_endpoint = relay_endpoint(&headers, peer.0, &state.public_scheme);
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

/// `POST /v1/devices/{id}/2fa/enable` (also `/2fa/setup`) — generate a fresh
/// TOTP secret, store it on the device (which turns on 2FA enforcement for
/// `/connect`), and return the secret plus an `otpauth://` URL for QR
/// provisioning. Auth-gated by the device's bearer token.
async fn enable_2fa(
    State(state): State<AppState>,
    Path(id): Path<String>,
    Json(body): Json<TwoFaActionRequest>,
) -> impl IntoResponse {
    let mut devices = state.devices.lock();
    let Some(device) = devices.get_mut(&id) else {
        return (StatusCode::NOT_FOUND, Json(json!({ "error": "device not found" }))).into_response();
    };
    let supplied = body.token.trim();
    if supplied.is_empty() || !constant_time_eq(device.token.as_bytes(), supplied.as_bytes()) {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid token" }))).into_response();
    }
    let secret = generate_totp_secret();
    let otpauth_url = totp_provisioning_url(&secret, "LuminaFlex", &device.name);
    device.totp_secret = Some(secret.clone());
    drop(devices);
    persist_devices(&state);
    (
        StatusCode::OK,
        Json(TwoFaSetupResponse { secret, otpauth_url }),
    )
        .into_response()
}

/// `POST /v1/devices/{id}/2fa/disable` — clear the stored TOTP secret, turning
/// off 2FA enforcement on `/connect`. Auth-gated by the device's bearer token.
async fn disable_2fa(
    State(state): State<AppState>,
    Path(id): Path<String>,
    Json(body): Json<TwoFaActionRequest>,
) -> impl IntoResponse {
    let mut devices = state.devices.lock();
    let Some(device) = devices.get_mut(&id) else {
        return (StatusCode::NOT_FOUND, Json(json!({ "error": "device not found" }))).into_response();
    };
    let supplied = body.token.trim();
    if supplied.is_empty() || !constant_time_eq(device.token.as_bytes(), supplied.as_bytes()) {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid token" }))).into_response();
    }
    let was_enabled = device.totp_secret.is_some();
    device.totp_secret = None;
    drop(devices);
    persist_devices(&state);
    (StatusCode::OK, Json(json!({ "ok": true, "enabled": false, "wasEnabled": was_enabled }))).into_response()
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

async fn register_host(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Json(body): Json<RegisterHostRequest>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_DEFAULT) {
        return (StatusCode::TOO_MANY_REQUESTS, Json(json!({ "error": "rate limit exceeded" }))).into_response();
    }
    let token = uuid::Uuid::new_v4().to_string();
    state.session_tokens.lock().insert(body.host_id.clone(), token.clone());
    state.sessions.lock().insert(body.host_id.clone(), body.host_id.clone());
    touch_session(&state, &body.host_id);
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
            totp_secret: None,
        },
    );
    (StatusCode::OK, Json(json!({ "sessionId": body.host_id, "token": token }))).into_response()
}

async fn register_device(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Json(body): Json<RegisterDeviceRequest>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_DEFAULT) {
        return (StatusCode::TOO_MANY_REQUESTS, Json(json!({ "error": "rate limit exceeded" }))).into_response();
    }
    let mut devices = state.devices.lock();
    // Re-registering an EXISTING device_id requires owner proof (the device
    // token), compared in constant time. Without it we must neither mutate the
    // record nor leak its bearer token — otherwise anyone could hijack a device
    // id and overwrite its name/platform/host certificate. Existence check and
    // mutation happen under the same lock to close the TOCTOU window.
    let requested_exists = body
        .device_id
        .as_deref()
        .is_some_and(|rid| devices.contains_key(rid));
    let (device_id, generated_password) = if requested_exists {
        let requested = body.device_id.clone().expect("device id present");
        let stored = devices
            .get(&requested)
            .map(|record| record.token.clone())
            .expect("device present");
        let supplied = body.token.as_deref().map(str::trim).unwrap_or("");
        if supplied.is_empty() || !constant_time_eq(stored.as_bytes(), supplied.as_bytes()) {
            drop(devices);
            return (
                StatusCode::UNAUTHORIZED,
                Json(json!({ "error": "device token required to update an existing device" })),
            )
                .into_response();
        }
        let device = devices.get_mut(&requested).expect("device present");
        device.name = body.name.clone();
        device.platform = body.platform.clone();
        device.last_seen = now_epoch();
        if body.host_cert_b64.is_some() {
            device.host_cert_b64 = body.host_cert_b64.clone();
        }
        (requested, None)
    } else {
        create_new_device(&mut devices, &body)
    };
    let Some(device) = devices.get(&device_id).cloned() else {
        return (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({ "error": "device missing after register" }))).into_response();
    };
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
    peer: PeerAddr,
    Json(body): Json<ConnectDeviceRequest>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_CONNECT) {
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
    // 2FA: when the device has a stored TOTP secret, an additional one-time code
    // is required (RFC 6238). Checked after the password so a valid password
    // without the code still reveals nothing beyond "invalid credentials".
    if let Some(secret) = &device.totp_secret {
        let Some(code) = body.totp_code.as_deref() else {
            return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "2FA code required" }))).into_response();
        };
        if !verify_totp(secret, code, now_epoch() as u64) {
            return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid 2FA code" }))).into_response();
        }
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
    touch_session(&state, &session_id);
    record_session_log(
        &state,
        &device.id,
        &session_id,
        &agreed,
        &client_ip(&headers, peer.0),
    );
    let relay_endpoint = relay_endpoint(&headers, peer.0, &state.public_scheme);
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

async fn list_devices(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Query(query): Query<AuthQuery>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_DEFAULT) {
        return (StatusCode::TOO_MANY_REQUESTS, Json(json!({ "error": "rate limit exceeded" }))).into_response();
    }
    let Some(caller) = resolve_authed_device(
        &state,
        query.device_id.as_deref(),
        query.session_id.as_deref(),
        query.token.as_deref(),
    ) else {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "authentication required" }))).into_response();
    };
    let devices = state.devices.lock();
    // Only expose the caller's own device plus explicitly pinned (discoverable) devices.
    let items: Vec<DeviceListItem> = devices
        .values()
        .filter(|device| device_online(device.last_seen) && (device.id == caller || device.pinned))
        .map(|device| DeviceListItem {
            id: device.id.clone(),
            name: device.name.clone(),
            platform: device.platform.clone(),
            online: true,
            last_seen: device.last_seen,
            pinned: device.pinned,
        })
        .collect();
    (StatusCode::OK, Json(json!({ "devices": items }))).into_response()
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
    touch_session(&state, &session_id);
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
    touch_session(&state, &session_id);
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

/// `GET /v1/sessions/history` — recent session-connect log entries (auth-gated,
/// like `list_devices`). Each row carries a SHA-256 viewer-IP hash, never the
/// raw address, and a live `durationSec` for sessions still in progress.
async fn session_history(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Query(query): Query<HistoryQuery>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_DEFAULT) {
        return (StatusCode::TOO_MANY_REQUESTS, Json(json!({ "error": "rate limit exceeded" }))).into_response();
    }
    if resolve_authed_device(
        &state,
        query.device_id.as_deref(),
        query.session_id.as_deref(),
        query.token.as_deref(),
    )
    .is_none()
    {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "authentication required" }))).into_response();
    }
    let now = now_epoch();
    let limit = query
        .limit
        .unwrap_or(SESSION_HISTORY_DEFAULT_LIMIT)
        .min(SESSION_HISTORY_DEFAULT_LIMIT);
    let sessions: Vec<Value> = state
        .session_history
        .lock()
        .iter()
        .rev()
        .take(limit)
        .map(|entry| {
            let ended = entry.ended_at.unwrap_or(now);
            json!({
                "timestamp": entry.timestamp,
                "deviceId": entry.device_id,
                "viewerIpHash": entry.viewer_ip_hash,
                "sessionId": entry.session_id,
                "transport": entry.transport,
                "startedAt": entry.started_at,
                "endedAt": entry.ended_at,
                "durationSec": (ended - entry.started_at).max(0.0),
                "active": entry.ended_at.is_none(),
            })
        })
        .collect();
    Json(json!({ "sessions": sessions, "count": sessions.len() })).into_response()
}

/// `GET /v1/api/devices` — automation endpoint listing every registered device
/// (with live online status). Auth-gated by a device or session token.
async fn api_list_devices(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Query(query): Query<AuthQuery>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_DEFAULT) {
        return (StatusCode::TOO_MANY_REQUESTS, Json(json!({ "error": "rate limit exceeded" }))).into_response();
    }
    if resolve_authed_device(
        &state,
        query.device_id.as_deref(),
        query.session_id.as_deref(),
        query.token.as_deref(),
    )
    .is_none()
    {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "authentication required" }))).into_response();
    }
    let devices = state.devices.lock();
    let items: Vec<DeviceListItem> = devices
        .values()
        .map(|device| DeviceListItem {
            id: device.id.clone(),
            name: device.name.clone(),
            platform: device.platform.clone(),
            online: device_online(device.last_seen),
            last_seen: device.last_seen,
            pinned: device.pinned,
        })
        .collect();
    let count = items.len();
    Json(json!({ "devices": items, "count": count })).into_response()
}

/// `POST /v1/api/sessions/create` — automation endpoint that opens a session
/// for an owned device using its bearer token (the API key) instead of a
/// password. Returns `sessionId` + `token`, exactly like `connect_device`.
async fn api_create_session(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Json(body): Json<ApiCreateSessionRequest>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_CONNECT) {
        return (StatusCode::TOO_MANY_REQUESTS, Json(json!({ "error": "rate limit exceeded" }))).into_response();
    }
    let device = {
        let devices = state.devices.lock();
        devices.get(&body.device_id).cloned()
    };
    let Some(device) = device else {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid device credentials" }))).into_response();
    };
    if device.token.is_empty()
        || !constant_time_eq(device.token.as_bytes(), body.token.as_bytes())
    {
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
    touch_session(&state, &session_id);
    record_session_log(&state, &device.id, &session_id, &agreed, &client_ip(&headers, peer.0));
    let relay_endpoint = relay_endpoint(&headers, peer.0, &state.public_scheme);
    (
        StatusCode::OK,
        Json(json!({
            "sessionId": session_id,
            "token": token,
            "deviceId": device.id,
            "relayEndpoint": relay_endpoint,
            "iceServers": ice_servers(),
            "agreedTransport": agreed,
        })),
    )
        .into_response()
}

/// `GET /v1/api/sessions/{id}/status` — live status of a session (active/ended,
/// transport, startedAt, durationSec). Auth-gated; 404 when the session is
/// unknown to both the live registry and the history log.
async fn api_session_status(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Path(id): Path<String>,
    Query(query): Query<AuthQuery>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_DEFAULT) {
        return (StatusCode::TOO_MANY_REQUESTS, Json(json!({ "error": "rate limit exceeded" }))).into_response();
    }
    if resolve_authed_device(
        &state,
        query.device_id.as_deref(),
        query.session_id.as_deref(),
        query.token.as_deref(),
    )
    .is_none()
    {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "authentication required" }))).into_response();
    }
    let now = now_epoch();
    let live = state.session_tokens.lock().contains_key(&id);
    let entry = state
        .session_history
        .lock()
        .iter()
        .rev()
        .find(|entry| entry.session_id == id)
        .cloned();
    if !live && entry.is_none() {
        return (StatusCode::NOT_FOUND, Json(json!({ "error": "session not found" }))).into_response();
    }
    let (started_at, ended_at, device_id, transport) = match entry {
        Some(entry) => (
            entry.started_at,
            entry.ended_at,
            entry.device_id,
            entry.transport,
        ),
        None => (now, None, String::new(), "WEBRTC".into()),
    };
    let ended = ended_at.unwrap_or(now);
    (
        StatusCode::OK,
        Json(json!({
            "sessionId": id,
            "deviceId": device_id,
            "transport": transport,
            "status": if live { "active" } else { "ended" },
            "active": live,
            "startedAt": started_at,
            "endedAt": ended_at,
            "durationSec": (ended - started_at).max(0.0),
        })),
    )
        .into_response()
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
    room.last_activity = now_epoch();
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
            // Bound memory: drop the oldest candidate(s) when the room is full.
            if room.ice.len() >= MAX_ICE_CANDIDATES {
                let overflow = room.ice.len() - MAX_ICE_CANDIDATES + 1;
                room.ice.drain(0..overflow);
            }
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
pub(crate) fn test_state() -> AppState {
    use std::path::PathBuf;
    AppState {
        devices: Arc::new(Mutex::new(HashMap::new())),
        sessions: Arc::new(Mutex::new(HashMap::new())),
        session_tokens: Arc::new(Mutex::new(HashMap::new())),
        session_activity: Arc::new(Mutex::new(HashMap::new())),
        webrtc_signals: Arc::new(Mutex::new(HashMap::new())),
        rate_hits: Arc::new(Mutex::new(HashMap::new())),
        web_root: ".".into(),
        devices_file: PathBuf::from("/tmp/lumina-relay-test-devices.json"),
        public_scheme: "http".into(),
        support_codes: Arc::new(Mutex::new(HashMap::new())),
        session_transports: Arc::new(Mutex::new(HashMap::new())),
        session_history: Arc::new(Mutex::new(Vec::new())),
        devices_dirty: Arc::new(std::sync::atomic::AtomicBool::new(false)),
    }
}
