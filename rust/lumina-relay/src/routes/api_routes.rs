//! REST automation API handlers (AnyDesk parity) — all auth-gated by a device
//! or session bearer token.

use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::IntoResponse;
use axum::Json;
use serde_json::json;

use crate::state::{
    ApiCreateSessionRequest, AppState, AuthQuery, DeviceListItem, RATE_MAX_CONNECT,
    RATE_MAX_DEFAULT,
};
use crate::util::{
    bearer_token, client_ip, constant_time_eq, device_online, ice_servers_for_user, now_epoch,
    rate_limited, relay_endpoint, resolve_authed_device,
};

use super::{record_session_log, PeerAddr};

/// `GET /v1/api/devices` — return only the device represented by the caller's
/// device/session credential. Credentials are never tenant-wide capabilities.
pub(in crate::routes) async fn api_list_devices(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Query(query): Query<AuthQuery>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_DEFAULT) {
        return (
            StatusCode::TOO_MANY_REQUESTS,
            Json(json!({ "error": "rate limit exceeded" })),
        )
            .into_response();
    }
    let Some(device_id) = resolve_authed_device(
        &state,
        query.device_id.as_deref(),
        query.session_id.as_deref(),
        bearer_token(&headers),
    ) else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "authentication required" })),
        )
            .into_response();
    };
    let items: Vec<DeviceListItem> = state
        .store
        .get_device(&device_id)
        .into_iter()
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
pub(in crate::routes) async fn api_create_session(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Json(body): Json<ApiCreateSessionRequest>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_CONNECT) {
        return (
            StatusCode::TOO_MANY_REQUESTS,
            Json(json!({ "error": "rate limit exceeded" })),
        )
            .into_response();
    }
    let Some(device) = state.store.get_device(&body.device_id) else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid device credentials" })),
        )
            .into_response();
    };
    if device.token.is_empty() || !constant_time_eq(device.token.as_bytes(), body.token.as_bytes())
    {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid device credentials" })),
        )
            .into_response();
    }
    if !device_online(device.last_seen) {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "error": "device offline" })),
        )
            .into_response();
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
        e.session_transports
            .insert(session_id.clone(), agreed.clone());
        e.sessions.insert(session_id.clone(), device.id.clone());
        e.session_tokens.insert(session_id.clone(), token.clone());
        e.session_activity.insert(session_id.clone(), now_epoch());
        e.session_created.insert(session_id.clone(), now_epoch());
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
            "deviceId": device.id,
            "relayEndpoint": relay_endpoint,
            "iceServers": ice_servers_for_user(&session_id),
            "agreedTransport": agreed,
        })),
    )
        .into_response()
}

/// `GET /v1/api/sessions/{id}/status` — live status of a session (active/ended,
/// transport, startedAt, durationSec). Auth-gated; 404 when the session is
/// unknown to both the live registry and the history log.
pub(in crate::routes) async fn api_session_status(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Path(id): Path<String>,
    Query(query): Query<AuthQuery>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_DEFAULT) {
        return (
            StatusCode::TOO_MANY_REQUESTS,
            Json(json!({ "error": "rate limit exceeded" })),
        )
            .into_response();
    }
    let Some(caller_device_id) = resolve_authed_device(
        &state,
        query.device_id.as_deref(),
        query.session_id.as_deref(),
        bearer_token(&headers),
    ) else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "authentication required" })),
        )
            .into_response();
    };
    let now = now_epoch();
    let live = state.ephemeral.read().session_tokens.contains_key(&id);
    let session_row = state.store.get_session(&id);
    let entry = state.store.find_session_log(&id);
    if !live && session_row.is_none() && entry.is_none() {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "error": "session not found" })),
        )
            .into_response();
    }
    let (started_at, ended_at, device_id, transport) = if let Some(row) = session_row {
        (row.started_at, row.ended_at, row.device_id, row.transport)
    } else if let Some(entry) = entry {
        (
            entry.started_at,
            entry.ended_at,
            entry.device_id,
            entry.transport,
        )
    } else {
        (now, None, String::new(), "WEBRTC".into())
    };
    if device_id != caller_device_id {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "error": "session not found" })),
        )
            .into_response();
    }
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
