//! Device lifecycle handlers: registration, connection, listing, heartbeats,
//! pending-session polling, and pinning.

use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::IntoResponse;
use axum::Json;
use serde_json::{json, Value};

use crate::auth::{generate_device_id, generate_password, hash_password, verify_password, verify_totp};
use crate::state::{
    AppState, AuthQuery, ConnectDeviceRequest, DeviceListItem, DeviceRecord, HeartbeatRequest,
    PendingQuery, RegisterDeviceRequest, RegisterHostRequest, RATE_MAX_CONNECT, RATE_MAX_DEFAULT,
};
use crate::store::ReregisterResult;
use crate::util::{client_ip, device_online, ice_servers, now_epoch, rate_limited, relay_endpoint, resolve_authed_device, touch_session};

use super::{record_session_log, PeerAddr};

/// `POST /v1/hosts/register` — register (or refresh) a host session.
pub(in crate::routes) async fn register_host(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Json(body): Json<RegisterHostRequest>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_DEFAULT) {
        return (StatusCode::TOO_MANY_REQUESTS, Json(json!({ "error": "rate limit exceeded" }))).into_response();
    }
    let token = uuid::Uuid::new_v4().to_string();
    {
        let mut e = state.ephemeral.write();
        e.session_tokens.insert(body.host_id.clone(), token.clone());
        e.sessions.insert(body.host_id.clone(), body.host_id.clone());
        e.session_activity.insert(body.host_id.clone(), now_epoch());
    }
    state.store.upsert_device(&DeviceRecord {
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
    });
    state
        .store
        .insert_session(&body.host_id, &body.host_id, &token, "", now_epoch());
    (StatusCode::OK, Json(json!({ "sessionId": body.host_id, "token": token }))).into_response()
}

/// `POST /v1/devices/register` — register a brand-new device or re-register an
/// existing one (owner-token gated). Returns the device id, one-time password,
/// and bearer token.
pub(in crate::routes) async fn register_device(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Json(body): Json<RegisterDeviceRequest>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_DEFAULT) {
        return (StatusCode::TOO_MANY_REQUESTS, Json(json!({ "error": "rate limit exceeded" }))).into_response();
    }
    // Re-registering an EXISTING device_id requires owner proof (the device
    // token), compared in constant time. `reregister_device` performs the token
    // check and the profile update under a single connection hold so a
    // concurrent request cannot race the check against the update (the TOCTOU
    // guarantee the old HashMap lock gave). A non-existent requested id falls
    // through to a fresh registration (which assigns a new random id).
    let (device_id, generated_password) = if let Some(rid) =
        body.device_id.as_deref().filter(|s| !s.is_empty())
    {
        match state.store.reregister_device(
            rid,
            &body.name,
            &body.platform,
            body.host_cert_b64.as_deref(),
            body.token.as_deref().unwrap_or(""),
            now_epoch(),
        ) {
            ReregisterResult::InvalidToken => {
                return (
                    StatusCode::UNAUTHORIZED,
                    Json(json!({ "error": "device token required to update an existing device" })),
                )
                    .into_response();
            }
            ReregisterResult::Ok => (rid.to_string(), None),
            ReregisterResult::NotFound => create_new_device(&state, &body),
        }
    } else {
        create_new_device(&state, &body)
    };
    let Some(device) = state.store.get_device(&device_id) else {
        return (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({ "error": "device missing after register" }))).into_response();
    };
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

/// `POST /v1/devices/connect` — authenticate against a device and open a relay
/// session. Requires 2FA when the device has a stored TOTP secret.
pub(in crate::routes) async fn connect_device(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Json(body): Json<ConnectDeviceRequest>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_CONNECT) {
        return (StatusCode::TOO_MANY_REQUESTS, Json(json!({ "error": "rate limit exceeded" }))).into_response();
    }
    let Some(device) = state.store.get_device(&body.device_id) else {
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
        .filter(|t| !t.is_empty())
        .unwrap_or_else(|| "WEBRTC".into());
    {
        // Open the session across every ephemeral map in one transactional write.
        let mut e = state.ephemeral.write();
        e.session_transports.insert(session_id.clone(), agreed.clone());
        e.sessions.insert(session_id.clone(), device.id.clone());
        e.session_tokens.insert(session_id.clone(), token.clone());
        e.session_activity.insert(session_id.clone(), now_epoch());
    }
    state
        .store
        .insert_session(&session_id, &device.id, &token, &agreed, now_epoch());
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

/// `POST /v1/devices/heartbeat` — refresh a device's online timestamp.
pub(in crate::routes) async fn device_heartbeat(
    State(state): State<AppState>,
    Json(body): Json<HeartbeatRequest>,
) -> impl IntoResponse {
    let Some(device) = state.store.get_device(&body.device_id) else {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid device token" }))).into_response();
    };
    if device.token != body.token {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid device token" }))).into_response();
    }
    let last_seen = now_epoch();
    state.store.set_device_last_seen(&body.device_id, last_seen);
    (StatusCode::OK, Json(json!({ "ok": true, "lastSeen": last_seen }))).into_response()
}

/// `GET /v1/devices` — list the caller's own device plus pinned (discoverable)
/// devices that are currently online.
pub(in crate::routes) async fn list_devices(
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
    let devices = state.store.list_devices();
    // Only expose the caller's own device plus explicitly pinned (discoverable) devices.
    let items: Vec<DeviceListItem> = devices
        .iter()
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

/// `GET /v1/devices/pending` — returns the oldest pending session for a device
/// as a single JSON object (backward compatible). With `?all=true` it instead
/// returns **every** pending session at once as `{"sessions": [...]}`, which is
/// what the host-agent polls to fan a single encoder out to many viewers.
pub(in crate::routes) async fn pending_session(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(query): Query<PendingQuery>,
) -> impl IntoResponse {
    if query.device_id.is_empty() || query.token.is_empty() {
        return (StatusCode::BAD_REQUEST, Json(json!({ "error": "deviceId and token required" }))).into_response();
    }
    let Some(device) = state.store.get_device(&query.device_id) else {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid device token" }))).into_response();
    };
    if device.token != query.token {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid device token" }))).into_response();
    }

    if query.all {
        // Every pending session owned by this device, paired with its token.
        // Read under one lock, collect the ids+tokens, then build payloads
        // (which themselves take a transport read lock) outside it.
        let entries: Vec<(String, String)> = {
            let e = state.ephemeral.read();
            let session_ids: Vec<String> = e
                .sessions
                .iter()
                .filter(|(_, dev)| *dev == &query.device_id)
                .map(|(sid, _)| sid.clone())
                .collect();
            session_ids
                .into_iter()
                .filter_map(|sid| e.session_tokens.get(&sid).map(|tok| (sid, tok.clone())))
                .collect()
        };
        let sessions: Vec<Value> = entries
            .iter()
            .map(|(sid, tok)| {
                touch_session(&state, sid);
                pending_session_payload(&state, &headers, sid, tok, &device)
            })
            .collect();
        return (StatusCode::OK, Json(json!({ "sessions": sessions }))).into_response();
    }

    // Backward-compatible single (oldest) pending session.
    let session_id = state.ephemeral.read().sessions.iter()
        .find_map(|(session_id, device_id)| (device_id == &query.device_id).then(|| session_id.clone()));
    let Some(session_id) = session_id else {
        return (StatusCode::NOT_FOUND, Json(json!({ "error": "no pending session" }))).into_response();
    };
    let Some(session_token) = state.ephemeral.read().session_tokens.get(&session_id).cloned() else {
        return (StatusCode::NOT_FOUND, Json(json!({ "error": "session expired" }))).into_response();
    };
    touch_session(&state, &session_id);
    let payload = pending_session_payload(&state, &headers, &session_id, &session_token, &device);
    (StatusCode::OK, Json(payload)).into_response()
}

/// `POST /v1/devices/{id}/pin` — toggle a device's pinned (discoverable) flag.
pub(in crate::routes) async fn pin_device(
    State(state): State<AppState>,
    Path(id): Path<String>,
    Json(body): Json<crate::state::PinDeviceRequest>,
) -> impl IntoResponse {
    let Some(device) = state.store.get_device(&id) else {
        return (StatusCode::NOT_FOUND, Json(json!({ "error": "device not found" }))).into_response();
    };
    if device.token != body.token {
        return (StatusCode::UNAUTHORIZED, Json(json!({ "error": "invalid token" }))).into_response();
    }
    state.store.set_device_pinned(&id, body.pinned);
    (StatusCode::OK, Json(json!({ "ok": true, "pinned": body.pinned }))).into_response()
}

/// Insert a brand-new device record (the requested id is known to be free).
/// Returns its id and the one-time generated password.
fn create_new_device(state: &AppState, body: &RegisterDeviceRequest) -> (String, Option<String>) {
    let id = generate_device_id(|candidate| state.store.device_exists(candidate));
    let password = generate_password();
    let token = uuid::Uuid::new_v4().to_string();
    state.store.upsert_device(&DeviceRecord {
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
    });
    (id, Some(password))
}

/// Build a single pending-session JSON payload. Shared by the
/// backward-compatible single-session response and the `all=true` array so the
/// shape never drifts between the two modes.
fn pending_session_payload(
    state: &AppState,
    headers: &HeaderMap,
    session_id: &str,
    session_token: &str,
    device: &DeviceRecord,
) -> Value {
    let agreed = state
        .ephemeral
        .read()
        .session_transports
        .get(session_id)
        .cloned()
        .unwrap_or_else(|| "WEBRTC".into());
    let relay_endpoint = relay_endpoint(headers, None, &state.public_scheme);
    json!({
        "sessionId": session_id,
        "sessionToken": session_token,
        "relayEndpoint": relay_endpoint,
        "hostCertB64": device.host_cert_b64.clone(),
        "iceServers": ice_servers(),
        "agreedTransport": agreed,
    })
}
