//! REST automation API handlers (AnyDesk parity) — all auth-gated by a device
//! or session bearer token.

use axum::Json;
use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::IntoResponse;
use serde_json::json;

use crate::state::{
    ApiCreateSessionRequest, AppState, AuthQuery, DeviceListItem, RATE_MAX_CONNECT,
    RATE_MAX_DEFAULT, SessionCredentials,
};
use crate::util::{
    bearer_token, client_ip, device_online, device_token_matches, ice_servers_for_user, now_epoch,
    persist_session, rate_limited, relay_endpoint, reserve_session, resolve_authed_device,
};

use super::{PeerAddr, db, try_or_respond};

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
    let Some(device_id) = try_or_respond!(
        resolve_authed_device(
            &state,
            query.device_id.as_deref(),
            query.session_id.as_deref(),
            bearer_token(&headers),
        )
        .await
    ) else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "authentication required" })),
        )
            .into_response();
    };
    let items: Vec<DeviceListItem> = db!(state, |s| s.store.get_device(&device_id))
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
    let ip = client_ip(&headers, peer.0);
    if rate_limited(&state, &ip, RATE_MAX_CONNECT) {
        return super::too_many_requests();
    }
    if let Err(refusal) = super::refuse_exhausted_auth(&state, &ip) {
        return refusal;
    }
    let lookup = body.device_id.clone();
    let Some(device) = db!(state, |s| s.store.get_device(&lookup)) else {
        super::record_auth_failure(&state, &ip);
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid device credentials" })),
        )
            .into_response();
    };
    if !device_token_matches(&device.token, &body.token) {
        super::record_auth_failure(&state, &ip);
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
    let credentials = SessionCredentials::mint();
    let agreed = body
        .transport
        .filter(|t| !t.is_empty())
        .unwrap_or_else(|| "WEBRTC".into());
    // Reserve capacity before writing the durable session.
    if let Err(refusal) = reserve_session(
        &mut state.ephemeral.write(),
        &session_id,
        &device.id,
        &credentials,
        &agreed,
        now_epoch(),
    ) {
        return super::session_refused(refusal);
    }
    try_or_respond!(
        persist_session(&state, &session_id, &device.id, &credentials, &agreed, &ip).await
    );
    let relay_endpoint = relay_endpoint(&headers, peer.0, &state.public_scheme);
    (
        StatusCode::OK,
        Json(json!({
            "sessionId": session_id,
            "token": credentials.viewer,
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
    let Some(caller_device_id) = try_or_respond!(
        resolve_authed_device(
            &state,
            query.device_id.as_deref(),
            query.session_id.as_deref(),
            bearer_token(&headers),
        )
        .await
    ) else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "authentication required" })),
        )
            .into_response();
    };
    let now = now_epoch();
    let live = state.ephemeral.read().session(&id).is_some();
    let lookup = id.clone();
    let (session_row, entry) = db!(state, |s| Ok((
        s.store.get_session(&lookup)?,
        s.store.find_session_log(&lookup)?
    )));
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
