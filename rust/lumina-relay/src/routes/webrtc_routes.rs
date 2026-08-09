//! WebRTC signaling exchange handlers (offer/answer/ICE trickle).

use axum::extract::{Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::IntoResponse;
use axum::Json;
use serde_json::json;

use crate::state::{AppState, WebRtcSignalPost, WebRtcSignalQuery, MAX_ICE_CANDIDATES};
use crate::util::{bearer_token, now_epoch, validate_session_token};

/// `GET /v1/webrtc/signal` — read the current offer/answer/ICE-candidates for a
/// session's signaling room.
pub(in crate::routes) async fn webrtc_signal_get(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(query): Query<WebRtcSignalQuery>,
) -> impl IntoResponse {
    if !bearer_token(&headers)
        .is_some_and(|token| validate_session_token(&state, &query.session_id, token))
    {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid session token" })),
        )
            .into_response();
    }
    let room = state
        .ephemeral
        .read()
        .webrtc_signals
        .get(&query.session_id)
        .cloned();
    let Some(room) = room else {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "error": "signal not found" })),
        )
            .into_response();
    };
    let payload = match query.role.as_str() {
        "offer" => room.offer,
        "answer" => room.answer,
        "ice" => Some(json!({ "candidates": room.ice })),
        _ => None,
    };
    match payload {
        Some(value) => (StatusCode::OK, Json(value)).into_response(),
        None => (
            StatusCode::NOT_FOUND,
            Json(json!({ "error": "signal not found" })),
        )
            .into_response(),
    }
}

/// `POST /v1/webrtc/signal` — write an offer/answer or append an ICE candidate
/// to a session's signaling room.
pub(in crate::routes) async fn webrtc_signal_post(
    State(state): State<AppState>,
    Json(body): Json<WebRtcSignalPost>,
) -> impl IntoResponse {
    if body.session_id.is_empty() || body.role.is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "error": "sessionId and role required" })),
        )
            .into_response();
    }
    if !validate_session_token(&state, &body.session_id, &body.token) {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid session token" })),
        )
            .into_response();
    }
    let mut e = state.ephemeral.write();
    let room = e.webrtc_signals.entry(body.session_id.clone()).or_default();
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
