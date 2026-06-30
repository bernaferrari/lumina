//! Session lifecycle handlers: create, fetch, and history.

use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::IntoResponse;
use axum::Json;
use serde_json::{json, Value};

use crate::state::{AppState, CreateSessionRequest, HistoryQuery, RATE_MAX_DEFAULT, SESSION_HISTORY_DEFAULT_LIMIT};
use crate::util::{client_ip, now_epoch, rate_limited, resolve_authed_device};

use super::PeerAddr;

/// `POST /v1/sessions` — open (or refresh) a host session.
pub(in crate::routes) async fn create_session(
    State(state): State<AppState>,
    Json(body): Json<CreateSessionRequest>,
) -> impl IntoResponse {
    let token = {
        let e = state.ephemeral.read();
        e.sessions
            .get(&body.host_id)
            .and_then(|_| e.session_tokens.get(&body.host_id).cloned())
    }
    .unwrap_or_else(|| uuid::Uuid::new_v4().to_string());
    let session_id = body.host_id.clone();
    {
        let mut e = state.ephemeral.write();
        e.session_tokens.insert(session_id.clone(), token.clone());
        e.session_activity.insert(session_id.clone(), now_epoch());
    }
    state
        .store
        .insert_session(&session_id, &body.host_id, &token, "", now_epoch());
    Json(json!({ "sessionId": session_id, "token": token }))
}

/// `GET /v1/sessions/{id}` — fetch a session's bearer token by id.
pub(in crate::routes) async fn get_session(
    State(state): State<AppState>,
    Path(id): Path<String>,
) -> impl IntoResponse {
    match state.ephemeral.read().session_tokens.get(&id).cloned() {
        Some(token) => (StatusCode::OK, Json(json!({ "sessionId": id, "token": token }))).into_response(),
        None => StatusCode::NOT_FOUND.into_response(),
    }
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
        .store
        .recent_session_logs(limit)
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
            })
        })
        .collect();
    Json(json!({ "sessions": sessions, "count": sessions.len() })).into_response()
}
