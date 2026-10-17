//! Session lifecycle handlers: create, fetch, and history.

use axum::extract::{Path, Query, State};
use axum::http::{header, HeaderMap, HeaderValue, StatusCode};
use axum::response::IntoResponse;
use axum::Json;
use serde_json::{json, Value};

use crate::auth::verify_password_off_thread;
use crate::state::{
    AppState, CloseSessionRequest, CreateSessionRequest, HistoryQuery, NotesUpdateRequest,
    SessionCredentials, SessionRole, TransferActionRequest, TransferIncomingQuery, TransferRequest,
    TransferSessionRequest, MAX_PENDING_TRANSFERS, PENDING_TRANSFER_TTL_SEC, RATE_MAX_CONNECT,
    RATE_MAX_DEFAULT, SESSION_HISTORY_DEFAULT_LIMIT,
};
use crate::store::TransferRecord;
use crate::util::{
    bearer_token, client_ip, constant_time_eq, device_online, device_token_matches, forget_session,
    ice_servers_for_user, now_epoch, persist_session, promote_queued_viewer, rate_limited,
    relay_endpoint, reserve_session, resolve_authed_device, validate_session_token,
};

use super::{
    check_session_role, db, record_auth_failure, refuse_exhausted_auth, try_or_respond, PeerAddr,
};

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
    let ip = client_ip(&headers, peer.0);
    if rate_limited(&state, &ip, RATE_MAX_CONNECT) {
        return super::too_many_requests();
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
    let host_id = body.host_id.clone();
    let Some(device) = db!(state, |s| s.store.get_device(&host_id)) else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid device credentials" })),
        )
            .into_response();
    };
    if device.password_hash.is_empty()
        || !try_or_respond!(
            verify_password_off_thread(password.to_owned(), device.password_hash.clone()).await
        )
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
    let credentials = SessionCredentials::mint();
    if let Err(refusal) = reserve_session(
        &mut state.ephemeral.write(),
        &session_id,
        &device.id,
        &credentials,
        "WEBRTC",
        now_epoch(),
    ) {
        return super::session_refused(refusal);
    }
    try_or_respond!(
        persist_session(&state, &session_id, &device.id, &credentials, "WEBRTC", &ip).await
    );
    let relay_endpoint = relay_endpoint(&headers, peer.0, &state.public_scheme);
    (
        StatusCode::OK,
        Json(json!({
            "sessionId": session_id,
            "token": credentials.viewer,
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
    let ip = client_ip(&headers, peer.0);
    if rate_limited(&state, &ip, RATE_MAX_DEFAULT) {
        return super::too_many_requests();
    }
    // Session OR device-owner credential: failures are charged only when
    // neither kind matched, so device-token callers are never penalized.
    if let Err(refusal) = refuse_exhausted_auth(&state, &ip) {
        return refusal;
    }
    let token = bearer_token(&headers).unwrap_or_default();
    let authed_via_session = try_or_respond!(validate_session_token(&state, &id, token).await);
    let Some(device_id) = state.ephemeral.read().sessions.get(&id).cloned() else {
        return StatusCode::NOT_FOUND.into_response();
    };
    let authed_via_device = !authed_via_session
        && try_or_respond!(
            resolve_authed_device(
                &state,
                query.device_id.as_deref(),
                query.session_id.as_deref(),
                bearer_token(&headers),
            )
            .await
        )
        .is_some_and(|caller_device_id| caller_device_id == device_id);
    if !authed_via_session && !authed_via_device {
        record_auth_failure(&state, &ip);
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "authentication required" })),
        )
            .into_response();
    }
    let transport = state
        .ephemeral
        .read()
        .session_transports
        .get(&id)
        .cloned()
        .unwrap_or_default();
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
    let now = now_epoch();
    let limit = query
        .limit
        .unwrap_or(SESSION_HISTORY_DEFAULT_LIMIT)
        .min(SESSION_HISTORY_DEFAULT_LIMIT);
    let sessions: Vec<Value> = db!(state, |s| s
        .store
        .recent_session_logs_for_device(&device_id, limit))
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
    headers: HeaderMap,
    peer: PeerAddr,
    Path(id): Path<String>,
    Json(body): Json<NotesUpdateRequest>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_DEFAULT) {
        return super::too_many_requests();
    }
    let lookup = id.clone();
    let found = db!(state, |s| {
        let Some(entry) = s.store.find_session_log(&lookup)? else {
            return Ok(None);
        };
        Ok(Some((entry.clone(), s.store.get_device(&entry.device_id)?)))
    });
    let Some((_entry, device)) = found else {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "error": "session not found" })),
        )
            .into_response();
    };
    let Some(device) = device else {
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
    let lookup = id.clone();
    let (notes, tags) = (body.notes.clone(), body.tags.clone());
    let fresh = db!(state, |s| {
        if !s
            .store
            .update_session_notes(&lookup, notes.as_deref(), tags.as_deref())?
        {
            return Ok(None);
        }
        s.store.find_session_log(&lookup)
    });
    if fresh.is_none() {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "error": "session not found" })),
        )
            .into_response();
    }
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
/// for the host and appears in the host's pending-session poll like any other
/// connection. The target discovers the transfer via [`transfer_incoming`]
/// and accepts/declines it.
pub(in crate::routes) async fn transfer_session(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Path(id): Path<String>,
    Json(body): Json<TransferSessionRequest>,
) -> impl IntoResponse {
    let ip = client_ip(&headers, peer.0);
    if rate_limited(&state, &ip, RATE_MAX_DEFAULT) {
        return super::too_many_requests();
    }
    // Auth: the caller must hold the *viewer* token for the session being
    // transferred. The host-role token cannot hand its own session away.
    let role = match check_session_role(&state, &ip, &id, body.token.trim()).await {
        Ok(role) => role,
        Err(refusal) => return refusal,
    };
    match role {
        Some(SessionRole::Viewer) => {}
        Some(SessionRole::Host) => {
            return (
                StatusCode::FORBIDDEN,
                Json(json!({
                    "error": "only the session's viewer may transfer it",
                    "code": "transfer_role_forbidden",
                })),
            )
                .into_response();
        }
        None => {
            return (
                StatusCode::UNAUTHORIZED,
                Json(json!({ "error": "invalid session token" })),
            )
                .into_response();
        }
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
    let target = body.target_device_id.clone();
    if body.target_device_id.trim().is_empty() || !db!(state, |s| s.store.device_exists(&target)) {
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
    // Bounds: one outstanding handoff per session, and a session minted by a
    // handoff cannot be handed on until its target accepted it, so a session
    // token cannot fan out into a chain of pending sessions. The ledger is
    // consulted too, so the rule survives a relay restart.
    let lookup = id.clone();
    if db!(state, |s| s.store.session_in_pending_transfer(
        &lookup,
        now - PENDING_TRANSFER_TTL_SEC
    )) {
        return transfer_conflict();
    }
    let transfer_id = uuid::Uuid::new_v4().to_string();
    let new_session_id = uuid::Uuid::new_v4().to_string();
    let new_credentials = SessionCredentials::mint();
    let agreed = state
        .ephemeral
        .read()
        .session_transports
        .get(&id)
        .cloned()
        .unwrap_or_else(|| "WEBRTC".into());
    {
        let mut e = state.ephemeral.write();
        if e.pending_transfers
            .values()
            .any(|t| t.session_id == id || t.new_session_id == id)
        {
            return transfer_conflict();
        }
        if e.pending_transfers.len() >= MAX_PENDING_TRANSFERS {
            return (
                StatusCode::SERVICE_UNAVAILABLE,
                [(header::RETRY_AFTER, HeaderValue::from_static("30"))],
                Json(json!({
                    "error": "too many session transfers in flight; try again shortly",
                    "code": "transfer_capacity",
                })),
            )
                .into_response();
        }
        if let Err(refusal) = reserve_session(
            &mut e,
            &new_session_id,
            &host_device_id,
            &new_credentials,
            &agreed,
            now,
        ) {
            return super::session_refused(refusal);
        }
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
                new_session_token: Some(new_credentials.viewer.clone()),
            },
        );
    }
    let record = TransferRecord {
        transfer_id: transfer_id.clone(),
        session_id: id.clone(),
        from_device: host_device_id.clone(),
        to_device: body.target_device_id.clone(),
        message: body.message.clone().unwrap_or_default(),
        status: "pending".to_owned(),
        created_at: now,
        new_session_id: new_session_id.clone(),
        new_session_token: new_credentials.viewer.clone(),
    };
    let persisted = match persist_session(
        &state,
        &new_session_id,
        &host_device_id,
        &new_credentials,
        &agreed,
        &ip,
    )
    .await
    {
        Ok(()) => state.db(move |s| s.store.record_transfer(&record)).await,
        Err(error) => Err(error),
    };
    if let Err(error) = persisted {
        // Roll back the handoff so the target never sees a transfer whose
        // durable record does not exist.
        {
            let mut e = state.ephemeral.write();
            forget_session(&mut e, &new_session_id);
            e.pending_transfers.remove(&transfer_id);
        }
        let ended = new_session_id.clone();
        if let Err(cleanup) = state
            .db(move |s| s.store.end_session(&ended, now_epoch()))
            .await
        {
            tracing::error!("failed to end rolled-back transfer session: {cleanup}");
        }
        return error.into_response();
    }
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
            "newSessionToken": new_credentials.viewer,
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
        return super::too_many_requests();
    }
    let lookup = query.device_id.clone();
    let Some(device) = db!(state, |s| s.store.get_device(&lookup)) else {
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
    let lookup = query.device_id.clone();
    incoming.extend(
        db!(state, |s| s.store.pending_transfers_for(
            &lookup,
            now_epoch() - PENDING_TRANSFER_TTL_SEC
        ))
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
#[allow(clippy::result_large_err)] // axum responses are the natural refusal type here.
async fn load_transfer_for_target(
    state: &AppState,
    transfer_id: &str,
    token: &str,
) -> Result<TransferRequest, axum::response::Response> {
    let not_found =
        |error: &str| (StatusCode::NOT_FOUND, Json(json!({ "error": error }))).into_response();
    let cached = state
        .ephemeral
        .read()
        .pending_transfers
        .get(transfer_id)
        .cloned();
    let req = match cached {
        Some(req) => Some(req),
        None => {
            // Rehydrate from the durable ledger if the ephemeral copy was evicted.
            let lookup = transfer_id.to_string();
            state
                .db(move |s| s.store.get_transfer(&lookup))
                .await
                .map_err(IntoResponse::into_response)?
                .map(transfer_request_from_record)
        }
    };
    let Some(req) = req else {
        return Err(not_found("transfer not found"));
    };
    if req.to_device_id.is_empty() {
        return Err(not_found("transfer not found"));
    }
    let target = req.to_device_id.clone();
    let Some(device) = state
        .db(move |s| s.store.get_device(&target))
        .await
        .map_err(IntoResponse::into_response)?
    else {
        return Err(not_found("target device not found"));
    };
    if !device_token_matches(&device.token, token) {
        return Err((
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid device token" })),
        )
            .into_response());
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
    let req = match load_transfer_for_target(&state, &transfer_id, &body.token).await {
        Ok(req) => req,
        Err(response) => return response,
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
    // The minted session may have been reaped (unsignaled sessions live two
    // minutes): never hand out credentials for a session that is gone.
    if req.created_at <= now_epoch() - PENDING_TRANSFER_TTL_SEC
        || !try_or_respond!(validate_session_token(&state, &session_id, &token).await)
    {
        let lookup = transfer_id.clone();
        db!(state, |s| s
            .store
            .update_transfer_status(&lookup, "expired"));
        state
            .ephemeral
            .write()
            .pending_transfers
            .remove(&transfer_id);
        return (
            StatusCode::GONE,
            Json(json!({ "error": "transfer expired", "code": "transfer_expired" })),
        )
            .into_response();
    }
    let lookup = transfer_id.clone();
    if !db!(state, |s| s
        .store
        .update_transfer_status(&lookup, "accepted"))
    {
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
    let req = match load_transfer_for_target(&state, &transfer_id, &body.token).await {
        Ok(req) => req,
        Err(response) => return response,
    };
    let lookup = transfer_id.clone();
    if !db!(state, |s| s
        .store
        .update_transfer_status(&lookup, "declined"))
    {
        return (
            StatusCode::CONFLICT,
            Json(json!({ "error": "transfer is no longer pending" })),
        )
            .into_response();
    }
    // Tear down the phantom session minted for this handoff.
    if !req.new_session_id.is_empty() {
        forget_session(&mut state.ephemeral.write(), &req.new_session_id);
        let ended = req.new_session_id.clone();
        db!(state, |s| s.store.end_session(&ended, now_epoch()));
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
    headers: HeaderMap,
    peer: PeerAddr,
    Path(id): Path<String>,
    Json(body): Json<CloseSessionRequest>,
) -> impl IntoResponse {
    let ip = client_ip(&headers, peer.0);
    if rate_limited(&state, &ip, RATE_MAX_DEFAULT) {
        return super::too_many_requests();
    }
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
    let lookup = id.clone();
    let record = db!(state, |s| s.store.get_session(&lookup));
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
    // Viewer OR device-owner token: failures are charged only when neither
    // matched, so owner closes are never counted against the source.
    if let Err(refusal) = refuse_exhausted_auth(&state, &ip) {
        return refusal;
    }
    let viewer_ok = try_or_respond!(validate_session_token(&state, &id, &supplied).await)
        || record.as_ref().is_some_and(|row| {
            // Either session token keeps an already-ended close idempotent.
            let viewer = constant_time_eq(row.token.as_bytes(), supplied.as_bytes());
            let host = !row.host_token.is_empty()
                && constant_time_eq(row.host_token.as_bytes(), supplied.as_bytes());
            row.ended_at.is_some() && (viewer || host)
        });
    let owner = device_id.clone();
    let device_ok = !viewer_ok
        && db!(state, |s| s.store.get_device(&owner))
            .is_some_and(|device| device_token_matches(&device.token, &supplied));
    if !viewer_ok && !device_ok {
        record_auth_failure(&state, &ip);
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid session or device token" })),
        )
            .into_response();
    }
    let now = now_epoch();
    // Close the session across every ephemeral map in one transactional
    // write, then finalize the durable store outside any in-memory lock and
    // promote the next queued viewer when this was the device's last session
    // (multi-viewer fan-out keeps the others alive). A failed durable write is
    // reported (5xx) instead of claiming a close that would revert on restart.
    forget_session(&mut state.ephemeral.write(), &id);
    let (closed, owner) = (id.clone(), device_id.clone());
    db!(state, |s| {
        s.store.end_session(&closed, now)?;
        s.store
            .finalize_session_logs(std::slice::from_ref(&closed), now)?;
        let still_active = s
            .ephemeral
            .read()
            .sessions
            .values()
            .any(|dev| dev == &owner);
        if !still_active {
            promote_queued_viewer(s, &owner)?;
        }
        Ok(())
    });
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

/// 409 for a session that already has a handoff in flight, or that was
/// itself minted by a handoff its target has not accepted yet.
fn transfer_conflict() -> axum::response::Response {
    (
        StatusCode::CONFLICT,
        Json(json!({
            "error": "this session already has a transfer in progress",
            "code": "transfer_pending",
        })),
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
