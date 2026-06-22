//! HTTP route handlers and router construction.

use std::collections::HashMap;
use std::sync::Arc;

use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::IntoResponse;
use axum::routing::{get, post};
use axum::{Json, Router};
use parking_lot::Mutex;
use serde_json::{json, Value};
use tower_http::cors::CorsLayer;
use tower_http::services::ServeDir;

use crate::auth::{
    generate_device_id, generate_password, generate_support_code, hash_password, verify_password,
};
use crate::state::*;
use crate::util::{
    client_ip, device_online, ice_servers, now_epoch, persist_devices, rate_limited,
    relay_endpoint, split_ice_urls, validate_session_token,
};

pub(crate) fn build_router(state: AppState, serve_web: bool) -> Router {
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

async fn relay_bootstrap(State(state): State<AppState>, headers: HeaderMap) -> Json<Value> {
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
pub(crate) fn test_state() -> AppState {
    use std::path::PathBuf;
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
