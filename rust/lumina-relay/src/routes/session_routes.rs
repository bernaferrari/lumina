//! Session lifecycle handlers: create, fetch, and history.

use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::IntoResponse;
use axum::Json;
use serde_json::{json, Value};

use crate::auth::verify_password_off_thread;
use crate::state::{
    AppState, CloseSessionRequest, CreateSessionRequest, HistoryQuery, NotesUpdateRequest,
    TransferActionRequest, TransferIncomingQuery, TransferRequest, TransferSessionRequest,
    RATE_MAX_CONNECT, RATE_MAX_DEFAULT, SESSION_HISTORY_DEFAULT_LIMIT,
};
use crate::util::{
    bearer_token, client_ip, constant_time_eq, device_online, device_token_matches,
    ice_servers_for_user, now_epoch, promote_queued_viewer, rate_limited, relay_endpoint,
    resolve_authed_device, validate_session_token,
};

use super::PeerAddr;

/// `POST /v1/sessions` — **deprecated** alias for opening a viewer session.
///
/// Requires the device password (same gate as `POST /v1/devices/connect`). The
/// unauthenticated mint that previously lived here has been removed.
pub(in crate::routes) async fn create_session(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Json(body): Json<CreateSessionRequest>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_CONNECT) {
        return (
            StatusCode::TOO_MANY_REQUESTS,
            Json(json!({ "error": "rate limit exceeded" })),
        )
            .into_response();
    }
    // Password is required. Accept either `password` (preferred) or a legacy
    // body that only had hostId — the latter is always unauthorized now.
    let password = body.password.as_deref().unwrap_or("").trim();
    if password.is_empty() {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "authentication required" })),
        )
            .into_response();
    }
    let Some(device) = state.store.get_device(&body.host_id) else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid device credentials" })),
        )
            .into_response();
    };
    if device.password_hash.is_empty()
        || !verify_password_off_thread(password.to_owned(), device.password_hash.clone()).await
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
    {
        let mut e = state.ephemeral.write();
        e.session_transports
            .insert(session_id.clone(), "WEBRTC".into());
        e.sessions.insert(session_id.clone(), device.id.clone());
        e.session_tokens.insert(session_id.clone(), token.clone());
        e.session_activity.insert(session_id.clone(), now_epoch());
        e.session_created.insert(session_id.clone(), now_epoch());
    }
    state
        .store
        .insert_session(&session_id, &device.id, &token, "WEBRTC", now_epoch());
    super::record_session_log(
        &state,
        &device.id,
        &session_id,
        "WEBRTC",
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
            "iceServers": ice_servers_for_user(&session_id),
            "agreedTransport": "WEBRTC",
        })),
    )
        .into_response()
}

/// `GET /v1/sessions/{id}` — session **metadata** only (never the bearer token).
///
/// Requires a valid session or device-owner token in `Authorization: Bearer`.
/// Unauthenticated callers get 401 and
/// never see the session secret.
pub(in crate::routes) async fn get_session(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Path(id): Path<String>,
    Query(query): Query<crate::state::AuthQuery>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_DEFAULT) {
        return (
            StatusCode::TOO_MANY_REQUESTS,
            Json(json!({ "error": "rate limit exceeded" })),
        )
            .into_response();
    }
    let authed_via_session =
        bearer_token(&headers).is_some_and(|tok| validate_session_token(&state, &id, tok));
    let e = state.ephemeral.read();
    let Some(device_id) = e.sessions.get(&id).cloned() else {
        return StatusCode::NOT_FOUND.into_response();
    };
    let authed_via_device = resolve_authed_device(
        &state,
        query.device_id.as_deref(),
        query.session_id.as_deref(),
        bearer_token(&headers),
    )
    .is_some_and(|caller_device_id| caller_device_id == device_id);
    if !authed_via_session && !authed_via_device {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "authentication required" })),
        )
            .into_response();
    }
    let transport = e.session_transports.get(&id).cloned().unwrap_or_default();
    // Deliberately omit the bearer token — possession was proven by the
    // Authorization header on this request.
    (
        StatusCode::OK,
        Json(json!({
            "sessionId": id,
            "deviceId": device_id,
            "transport": transport,
            "active": true,
        })),
    )
        .into_response()
}

/// `GET /v1/sessions/history` — recent session-connect log entries (auth-gated,
/// like `list_devices`). Each row carries a SHA-256 viewer-IP hash, never the
/// raw address, and a live `durationSec` for sessions still in progress.
pub(in crate::routes) async fn session_history(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Query(query): Query<HistoryQuery>,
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
    let now = now_epoch();
    let limit = query
        .limit
        .unwrap_or(SESSION_HISTORY_DEFAULT_LIMIT)
        .min(SESSION_HISTORY_DEFAULT_LIMIT);
    let sessions: Vec<Value> = state
        .store
        .recent_session_logs_for_device(&device_id, limit)
        .iter()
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
                "notes": entry.notes,
                "tags": entry.tags,
            })
        })
        .collect();
    Json(json!({ "sessions": sessions, "count": sessions.len() })).into_response()
}

/// `PUT /v1/sessions/{id}/notes` — attach notes/tags to the newest history row
/// for a session. Authenticated by the owning device's bearer `token`.
pub(in crate::routes) async fn update_session_notes(
    State(state): State<AppState>,
    Path(id): Path<String>,
    Json(body): Json<NotesUpdateRequest>,
) -> impl IntoResponse {
    let Some(entry) = state.store.find_session_log(&id) else {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "error": "session not found" })),
        )
            .into_response();
    };
    let Some(device) = state.store.get_device(&entry.device_id) else {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "error": "device not found" })),
        )
            .into_response();
    };
    if !device_token_matches(&device.token, &body.token) {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid token" })),
        )
            .into_response();
    }
    let updated =
        state
            .store
            .update_session_notes(&id, body.notes.as_deref(), body.tags.as_deref());
    if !updated {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "error": "session not found" })),
        )
            .into_response();
    }
    let fresh = state.store.find_session_log(&id);
    (
        StatusCode::OK,
        Json(json!({
            "sessionId": id,
            "notes": fresh.as_ref().map(|e| e.notes.clone()).unwrap_or_default(),
            "tags": fresh.as_ref().map(|e| e.tags.clone()).unwrap_or_default(),
        })),
    )
        .into_response()
}

// ── Session transfer (handoff to another operator) ──────────────────────────

/// `POST /v1/sessions/{id}/transfer` — hand the active session `{id}` off to
/// another viewer device. Authenticated by the current viewer's session
/// `token`. The current session stays alive; a fresh relay session is minted
/// for the host so the host's pending-session poll surfaces the incoming
/// handoff (`MSG_VIEWER_WAITING`). The target discovers the transfer via
/// [`transfer_incoming`] and accepts/declines it.
pub(in crate::routes) async fn transfer_session(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Path(id): Path<String>,
    Json(body): Json<TransferSessionRequest>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_DEFAULT) {
        return (
            StatusCode::TOO_MANY_REQUESTS,
            Json(json!({ "error": "rate limit exceeded" })),
        )
            .into_response();
    }
    // Auth: the caller must hold the bearer token for the session being transferred.
    if body.token.trim().is_empty() || !validate_session_token(&state, &id, &body.token) {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid session token" })),
        )
            .into_response();
    }
    // Resolve the host device the session is bound to (the controlled machine).
    let host_device_id = state.ephemeral.read().sessions.get(&id).cloned();
    let Some(host_device_id) = host_device_id else {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "error": "session not found" })),
        )
            .into_response();
    };
    // The target must be a registered device (another operator/viewer).
    if body.target_device_id.trim().is_empty() || !state.store.device_exists(&body.target_device_id)
    {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "error": "target device not found" })),
        )
            .into_response();
    }
    if body.target_device_id == host_device_id {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "error": "cannot transfer a session to its own host" })),
        )
            .into_response();
    }
    // Mint a fresh session for the host so the pending-session mechanism surfaces
    // the handoff. The target connects to this new session once it accepts.
    let now = now_epoch();
    let transfer_id = uuid::Uuid::new_v4().to_string();
    let new_session_id = uuid::Uuid::new_v4().to_string();
    let new_token = uuid::Uuid::new_v4().to_string();
    let agreed = state
        .ephemeral
        .read()
        .session_transports
        .get(&id)
        .cloned()
        .unwrap_or_else(|| "WEBRTC".into());
    {
        let mut e = state.ephemeral.write();
        e.session_transports
            .insert(new_session_id.clone(), agreed.clone());
        e.sessions
            .insert(new_session_id.clone(), host_device_id.clone());
        e.session_tokens
            .insert(new_session_id.clone(), new_token.clone());
        e.session_activity.insert(new_session_id.clone(), now);
        e.session_created.insert(new_session_id.clone(), now);
        e.pending_transfers.insert(
            transfer_id.clone(),
            TransferRequest {
                transfer_id: transfer_id.clone(),
                session_id: id.clone(),
                from_device_id: host_device_id.clone(),
                to_device_id: body.target_device_id.clone(),
                message: body.message.clone(),
                created_at: now,
                new_session_id: new_session_id.clone(),
                new_session_token: Some(new_token.clone()),
            },
        );
    }
    state
        .store
        .insert_session(&new_session_id, &host_device_id, &new_token, &agreed, now);
    super::record_session_log(
        &state,
        &host_device_id,
        &new_session_id,
        &agreed,
        &client_ip(&headers, peer.0),
    );
    state.store.record_transfer(&crate::store::TransferRecord {
        transfer_id: transfer_id.clone(),
        session_id: id.clone(),
        from_device: host_device_id.clone(),
        to_device: body.target_device_id.clone(),
        message: body.message.clone().unwrap_or_default(),
        status: "pending".to_owned(),
        created_at: now,
        new_session_id: new_session_id.clone(),
        new_session_token: new_token.clone(),
    });
    tracing::info!(
        "session {} transferred by host {} to device {} (transfer {} → new session {})",
        id,
        host_device_id,
        body.target_device_id,
        transfer_id,
        new_session_id
    );
    (
        StatusCode::OK,
        Json(json!({
            "transferId": transfer_id,
            "status": "pending",
            "sessionId": id,
            "newSessionId": new_session_id,
            "newSessionToken": new_token,
            "targetDeviceId": body.target_device_id,
        })),
    )
        .into_response()
}

/// `GET /v1/sessions/transfer/incoming` — a device polls for session transfers
/// addressed to it. Authenticated by the device bearer `token`. Returns the
/// pending transfers newest-first.
pub(in crate::routes) async fn transfer_incoming(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Query(query): Query<TransferIncomingQuery>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_DEFAULT) {
        return (
            StatusCode::TOO_MANY_REQUESTS,
            Json(json!({ "error": "rate limit exceeded" })),
        )
            .into_response();
    }
    let Some(device) = state.store.get_device(&query.device_id) else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid device token" })),
        )
            .into_response();
    };
    if !device_token_matches(&device.token, bearer_token(&headers).unwrap_or_default()) {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid device token" })),
        )
            .into_response();
    }
    // Surface the ephemeral (still-resolvable) transfers; fall back to the
    // durable ledger for any pending rows not held in memory.
    let mut incoming: Vec<TransferRequest> = state
        .ephemeral
        .read()
        .pending_transfers
        .values()
        .filter(|req| req.to_device_id == query.device_id)
        .cloned()
        .collect();
    let known: std::collections::HashSet<String> =
        incoming.iter().map(|req| req.transfer_id.clone()).collect();
    incoming.extend(
        state
            .store
            .pending_transfers_for(&query.device_id)
            .into_iter()
            .filter(|row| !known.contains(&row.transfer_id))
            .map(transfer_request_from_record),
    );
    incoming.sort_by(|left, right| right.created_at.total_cmp(&left.created_at));
    let incoming: Vec<Value> = incoming
        .iter()
        .map(|req| serde_json::to_value(req).unwrap_or(Value::Null))
        .collect();
    Json(json!({ "transfers": incoming, "count": incoming.len() })).into_response()
}

/// Resolve a pending transfer by id, verifying the caller is the target device.
/// Returns the transfer (cloned) on success, or an error response.
fn load_transfer_for_target(
    state: &AppState,
    transfer_id: &str,
    token: &str,
) -> Result<TransferRequest, (StatusCode, Value)> {
    let req = state
        .ephemeral
        .read()
        .pending_transfers
        .get(transfer_id)
        .cloned()
        .or_else(|| {
            // Rehydrate from the durable ledger if the ephemeral copy was evicted.
            state
                .store
                .get_transfer(transfer_id)
                .map(transfer_request_from_record)
        });
    let Some(req) = req else {
        return Err((
            StatusCode::NOT_FOUND,
            json!({ "error": "transfer not found" }),
        ));
    };
    if req.to_device_id.is_empty() {
        return Err((
            StatusCode::NOT_FOUND,
            json!({ "error": "transfer not found" }),
        ));
    }
    let Some(device) = state.store.get_device(&req.to_device_id) else {
        return Err((
            StatusCode::NOT_FOUND,
            json!({ "error": "target device not found" }),
        ));
    };
    if !device_token_matches(&device.token, token) {
        return Err((
            StatusCode::UNAUTHORIZED,
            json!({ "error": "invalid device token" }),
        ));
    }
    Ok(req)
}

/// `POST /v1/sessions/transfer/{transfer_id}/accept` — the target viewer
/// accepts an incoming handoff. The transfer is marked accepted (once — a
/// double-accept is rejected) and the new session credentials are returned so
/// the target can connect.
pub(in crate::routes) async fn accept_transfer(
    State(state): State<AppState>,
    Path(transfer_id): Path<String>,
    Json(body): Json<TransferActionRequest>,
) -> impl IntoResponse {
    let req = match load_transfer_for_target(&state, &transfer_id, &body.token) {
        Ok(req) => req,
        Err((status, body)) => return (status, Json(body)).into_response(),
    };
    let session_id = req.new_session_id.clone();
    let token = req.new_session_token.clone().unwrap_or_default();
    if session_id.is_empty() || token.is_empty() {
        return (
            StatusCode::GONE,
            Json(json!({ "error": "transfer credentials are unavailable" })),
        )
            .into_response();
    }
    if !state.store.update_transfer_status(&transfer_id, "accepted") {
        return (
            StatusCode::CONFLICT,
            Json(json!({ "error": "transfer is no longer pending" })),
        )
            .into_response();
    }
    state
        .ephemeral
        .write()
        .pending_transfers
        .remove(&transfer_id);
    tracing::info!(
        "transfer {} accepted by device {} (session {})",
        transfer_id,
        req.to_device_id,
        session_id
    );
    (
        StatusCode::OK,
        Json(json!({
            "transferId": transfer_id,
            "status": "accepted",
            "sessionId": session_id,
            "token": token,
        })),
    )
        .into_response()
}

/// `POST /v1/sessions/transfer/{transfer_id}/decline` — the target viewer
/// declines an incoming handoff. The transfer is marked declined (once) and the
/// minted session is torn down so it never lingers as a phantom pending connection.
pub(in crate::routes) async fn decline_transfer(
    State(state): State<AppState>,
    Path(transfer_id): Path<String>,
    Json(body): Json<TransferActionRequest>,
) -> impl IntoResponse {
    let req = match load_transfer_for_target(&state, &transfer_id, &body.token) {
        Ok(req) => req,
        Err((status, body)) => return (status, Json(body)).into_response(),
    };
    if !state.store.update_transfer_status(&transfer_id, "declined") {
        return (
            StatusCode::CONFLICT,
            Json(json!({ "error": "transfer is no longer pending" })),
        )
            .into_response();
    }
    // Tear down the phantom session minted for this handoff.
    if !req.new_session_id.is_empty() {
        let mut e = state.ephemeral.write();
        e.sessions.remove(&req.new_session_id);
        e.session_tokens.remove(&req.new_session_id);
        e.session_activity.remove(&req.new_session_id);
        e.session_created.remove(&req.new_session_id);
        e.signaled_sessions.remove(&req.new_session_id);
        e.session_transports.remove(&req.new_session_id);
        state.store.end_session(&req.new_session_id, now_epoch());
    }
    state
        .ephemeral
        .write()
        .pending_transfers
        .remove(&transfer_id);
    tracing::info!(
        "transfer {} declined by device {}",
        transfer_id,
        req.to_device_id
    );
    (
        StatusCode::OK,
        Json(json!({ "transferId": transfer_id, "status": "declined" })),
    )
        .into_response()
}

/// `POST /v1/sessions/{id}/close` — explicitly close a live session.
///
/// Authenticated by either the session's viewer `token` or the owning
/// device's bearer token (JSON body, the same convention as
/// `/v1/webrtc/signal`). Removes the session from every ephemeral map, stamps
/// `ended_at` in the durable session ledger and the session-history log, and
/// — when this was the device's last live session — promotes the head of its
/// connection queue so the next waiting viewer takes over immediately
/// instead of waiting for the eviction sweep. Idempotent: closing an
/// already-ended session still returns 200.
pub(in crate::routes) async fn close_session(
    State(state): State<AppState>,
    Path(id): Path<String>,
    Json(body): Json<CloseSessionRequest>,
) -> impl IntoResponse {
    let supplied = body.token.trim().to_string();
    if supplied.is_empty() {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "session or device token required" })),
        )
            .into_response();
    }
    // Owning device: ephemeral hot index first, durable ledger second (the
    // row survives restarts and keeps close idempotent after rehydration).
    let record = state.store.get_session(&id);
    let device_id = state
        .ephemeral
        .read()
        .sessions
        .get(&id)
        .cloned()
        .or_else(|| record.as_ref().map(|row| row.device_id.clone()));
    let Some(device_id) = device_id else {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "error": "session not found" })),
        )
            .into_response();
    };
    // Viewer token; the durable arm keeps an already-ended session's close
    // idempotent for the viewer too (the ephemeral cache was already torn
    // down by the first close).
    let viewer_ok = validate_session_token(&state, &id, &supplied)
        || record.as_ref().is_some_and(|row| {
            row.ended_at.is_some() && constant_time_eq(row.token.as_bytes(), supplied.as_bytes())
        });
    let device_ok = state
        .store
        .get_device(&device_id)
        .is_some_and(|device| device_token_matches(&device.token, &supplied));
    if !viewer_ok && !device_ok {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid session or device token" })),
        )
            .into_response();
    }
    let now = now_epoch();
    {
        // Close the session across every ephemeral map in one transactional
        // write, then finalize the durable store outside any in-memory lock.
        let mut e = state.ephemeral.write();
        e.sessions.remove(&id);
        e.session_tokens.remove(&id);
        e.session_transports.remove(&id);
        e.session_activity.remove(&id);
        e.session_created.remove(&id);
        e.signaled_sessions.remove(&id);
        e.session_e2ee_secrets.remove(&id);
    }
    state.store.end_session(&id, now);
    state
        .store
        .finalize_session_logs(std::slice::from_ref(&id), now);
    // Promote the next queued viewer when this was the device's last session
    // (multi-viewer fan-out keeps the others alive).
    let still_active = state
        .ephemeral
        .read()
        .sessions
        .values()
        .any(|dev| dev == &device_id);
    if !still_active {
        promote_queued_viewer(&state, &device_id);
    }
    tracing::info!(
        "session {} closed by {}",
        id,
        if viewer_ok { "viewer" } else { "device owner" }
    );
    (
        StatusCode::OK,
        Json(json!({ "sessionId": id, "status": "closed" })),
    )
        .into_response()
}

fn transfer_request_from_record(row: crate::store::TransferRecord) -> TransferRequest {
    TransferRequest {
        transfer_id: row.transfer_id,
        session_id: row.session_id,
        from_device_id: row.from_device,
        to_device_id: row.to_device,
        message: (!row.message.is_empty()).then_some(row.message),
        created_at: row.created_at,
        new_session_id: row.new_session_id,
        new_session_token: (!row.new_session_token.is_empty()).then_some(row.new_session_token),
    }
}
