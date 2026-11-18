//! WebRTC signaling exchange handlers (offer/answer/ICE trickle) plus the
//! authenticated ICE-server list used by signaling peers.

use axum::Json;
use axum::extract::{Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::IntoResponse;
use serde_json::{Value, json};

use crate::state::{
    AppState, AuthQuery, MAX_ICE_CANDIDATE_BYTES, MAX_ICE_CANDIDATES, MAX_SDP_BYTES,
    MAX_SDP_MID_BYTES, RATE_MAX_DEFAULT, RATE_MAX_SIGNAL, SessionRole, WebRtcSignalPost,
    WebRtcSignalQuery,
};
use crate::util::{
    bearer_token, client_ip, ice_servers_for_user, now_epoch, rate_limited, rate_limited_for,
    resolve_authed_device,
};

use super::{PeerAddr, check_session_role, check_session_token, try_or_respond};

/// `GET /v1/webrtc/signal` — read the current offer/answer/ICE-candidates for a
/// session's signaling room.
pub(in crate::routes) async fn webrtc_signal_get(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Query(query): Query<WebRtcSignalQuery>,
) -> impl IntoResponse {
    let ip = client_ip(&headers, peer.0);
    if rate_limited_for(
        &state,
        "signal-poll",
        &ip,
        RATE_MAX_SIGNAL,
        crate::state::RATE_WINDOW,
    ) {
        return super::too_many_requests();
    }
    let token = bearer_token(&headers).unwrap_or_default();
    let authorized = match check_session_token(&state, &ip, &query.session_id, token).await {
        Ok(authorized) => authorized,
        Err(refusal) => return refusal,
    };
    if !authorized {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid session token" })),
        )
            .into_response();
    }
    let room = state
        .ephemeral
        .read()
        .session(&query.session_id)
        .and_then(|session| session.room.clone());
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
        "ice" => {
            // Cursor-based trickle: each entry carries the sender's `role` and
            // its epoch-seconds `ts`; `?since=<ts>` returns only strictly newer
            // entries plus `latestTs` to feed the next poll. Without a cursor
            // the full list comes back (backward compatible with in-flight
            // clients that drain everything on each poll).
            let since = query.since;
            let entries: Vec<Value> = room
                .ice
                .iter()
                .filter(|entry| {
                    since.is_none_or(|floor| {
                        entry
                            .get("ts")
                            .and_then(Value::as_f64)
                            .is_some_and(|ts| ts > floor)
                    })
                })
                .cloned()
                .collect();
            let latest_ts = entries
                .iter()
                .filter_map(|entry| entry.get("ts").and_then(Value::as_f64))
                .fold(since.unwrap_or(0.0), f64::max);
            Some(json!({ "candidates": entries, "latestTs": latest_ts }))
        }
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
///
/// The first SDP or ICE post also flips the session's `signaled` flag, which
/// is what distinguishes a live session from a "ghost" for activity-refresh
/// and eviction purposes (see `touch_session_unless_ghost` / `evict_state`).
///
/// Admission order matters because this endpoint is unauthenticated until the
/// token is checked: the per-network rate limit and the failed-token budget
/// are enforced first (on the limiter's own lock), the token is then checked
/// under the session map's *read* lock, and only an authenticated post ever
/// takes the global write lock.
pub(in crate::routes) async fn webrtc_signal_post(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Json(body): Json<WebRtcSignalPost>,
) -> impl IntoResponse {
    let ip = client_ip(&headers, peer.0);
    if rate_limited_for(
        &state,
        "signal",
        &ip,
        RATE_MAX_SIGNAL,
        crate::state::RATE_WINDOW,
    ) {
        return super::too_many_requests();
    }
    if body.session_id.is_empty() || body.role.is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "error": "sessionId and role required" })),
        )
            .into_response();
    }
    let too_long =
        |field: &Option<String>, max: usize| field.as_ref().is_some_and(|v| v.len() > max);
    if too_long(&body.sdp, MAX_SDP_BYTES)
        || too_long(&body.candidate, MAX_ICE_CANDIDATE_BYTES)
        || too_long(&body.sdp_mid, MAX_SDP_MID_BYTES)
    {
        return (
            StatusCode::PAYLOAD_TOO_LARGE,
            Json(json!({
                "error": "signal field is too large",
                "code": "signal_too_large",
            })),
        )
            .into_response();
    }
    let role = match check_session_role(&state, &ip, &body.session_id, &body.token).await {
        Ok(Some(role)) => role,
        Ok(None) => {
            return (
                StatusCode::UNAUTHORIZED,
                Json(json!({ "error": "invalid session token" })),
            )
                .into_response();
        }
        Err(refusal) => return refusal,
    };
    // Roles: the viewer (offerer) writes the offer, the host (answerer) the
    // answer. The token decides the side; a client-supplied `peerRole` may
    // only confirm it.
    let required = match body.role.as_str() {
        "offer" => Some(SessionRole::Viewer),
        "answer" => Some(SessionRole::Host),
        "ice" => None,
        _ => {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({
                    "error": "role must be offer, answer or ice",
                    "code": "signal_role_unknown",
                })),
            )
                .into_response();
        }
    };
    let claimed = body.peer_role.as_deref().map(str::trim).unwrap_or("");
    if required.is_some_and(|required| required != role)
        || (!claimed.is_empty() && !claimed.eq_ignore_ascii_case(role.as_str()))
    {
        return signal_role_forbidden(&body.role, role);
    }
    let session_id = body.session_id.clone();
    let has_signal = match body.role.as_str() {
        "offer" | "answer" => body.sdp.is_some(),
        "ice" => body.candidate.is_some(),
        _ => false,
    };
    // Persist the first authenticated signal before acknowledging it. No database
    // work happens while holding the shared signaling lock.
    if has_signal
        && body.generation == 0
        && state
            .ephemeral
            .read()
            .session(&session_id)
            .is_some_and(|session| !session.signaled)
    {
        let durable_id = session_id.clone();
        super::db!(state, |s| s.store.mark_session_signaled(&durable_id));
    }
    let mut e = state.ephemeral.write();
    let Some(session) = e.session_mut(&session_id) else {
        return StatusCode::UNAUTHORIZED.into_response();
    };
    let room = session.room.get_or_insert_with(Default::default);
    if body.generation != room.generation {
        let may_advance = body.role == "offer"
            && has_signal
            && room.restart_supported
            && room.answered
            && room.generation.checked_add(1) == Some(body.generation);
        if !may_advance {
            return (
                StatusCode::CONFLICT,
                Json(json!({ "error": "signaling generation expired or unavailable", "code": "signal_generation" })),
            ).into_response();
        }
        room.generation = body.generation;
        room.offer = None;
        room.answer = None;
        room.answered = false;
        room.ice.clear();
    }
    if room.answered && room.answer.is_none() && has_signal {
        // The SDP was retired after its generation completed. It must not
        // become writable again just because only restart metadata remains.
        return StatusCode::CONFLICT.into_response();
    }
    if room.generation > 0 && body.role == "ice" {
        // Restart SDPs contain their full candidate sets. Legacy trickle must
        // not carry a candidate from an earlier ICE username into this round.
        return StatusCode::CONFLICT.into_response();
    }
    if body.role == "answer" && room.offer.is_none() && room.generation > 0 {
        return StatusCode::CONFLICT.into_response();
    }
    let now = now_epoch();
    match body.role.as_str() {
        "offer" | "answer" if has_signal => {
            let payload = json!({
                "sessionId": body.session_id,
                "role": body.role,
                "sdp": body.sdp,
                "generation": room.generation,
                "restartSupported": body.role == "answer" && (room.restart_supported || body.restart_supported),
            });
            let slot = if body.role == "offer" {
                &mut room.offer
            } else {
                &mut room.answer
            };
            // Each SDP is write-once within its generation. Identical retries
            // are safe even if the original response was lost.
            match slot {
                Some(existing) if existing.get("sdp") == payload.get("sdp") => {}
                Some(_) => {
                    return (
                        StatusCode::CONFLICT,
                        Json(json!({
                            "error": format!("the {} for this session is already set", body.role),
                            "code": "signal_already_set",
                        })),
                    )
                        .into_response();
                }
                None => {
                    *slot = Some(payload);
                    if body.role == "answer" {
                        room.answered = true;
                        if room.generation == 0 {
                            room.restart_supported = body.restart_supported;
                        }
                    }
                }
            }
            room.last_activity = now;
            session.signaled = true;
        }
        "ice" if body.candidate.is_some() => {
            room.last_activity = now;
            // Bound memory: once this side is full, drop its oldest candidate.
            // The other side's candidates are never touched.
            let mine =
                |entry: &Value| entry.get("role").and_then(Value::as_str) == Some(role.as_str());
            if room.ice.iter().filter(|entry| mine(entry)).count() >= MAX_ICE_CANDIDATES
                && let Some(oldest) = room.ice.iter().position(mine)
            {
                room.ice.remove(oldest);
            }
            room.ice.push(json!({
                "role": role.as_str(),
                "candidate": body.candidate,
                "sdpMid": body.sdp_mid,
                "sdpMLineIndex": body.sdp_mline_index,
                "ts": now,
            }));
            session.signaled = true;
        }
        _ => room.last_activity = now,
    }
    (StatusCode::OK, Json(json!({ "ok": true }))).into_response()
}

fn signal_role_forbidden(signal: &str, role: SessionRole) -> axum::response::Response {
    let error = match signal {
        "offer" => "only the session's viewer may post the offer".to_string(),
        "answer" => "only the host may post the answer".to_string(),
        _ => format!("this token belongs to the {} side", role.as_str()),
    };
    (
        StatusCode::FORBIDDEN,
        Json(json!({ "error": error, "code": "signal_role_forbidden" })),
    )
        .into_response()
}

/// `GET /v1/webrtc/ice` — the `RTCIceServer` list for signaling peers.
///
/// Auth-gated exactly like `/v1/bootstrap`: a device bearer token (with
/// `?deviceId=`) or a session token (with `?sessionId=`) in
/// `Authorization: Bearer`. Returns `{"iceServers": [...]}` minted with the
/// same time-limited TURN REST credential scheme as bootstrap, so a client
/// whose connect-time credentials expired mid-session can re-fetch them
/// without opening a new session.
pub(in crate::routes) async fn webrtc_ice(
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
    let Some(authed_device) = try_or_respond!(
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
    (
        StatusCode::OK,
        Json(json!({ "iceServers": ice_servers_for_user(&authed_device) })),
    )
        .into_response()
}
