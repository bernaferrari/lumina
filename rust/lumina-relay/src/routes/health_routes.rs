//! Liveness and bootstrap (TURN/STUN config) handlers.

use axum::extract::{Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::IntoResponse;
use axum::Json;
use serde_json::{json, Value};

use crate::state::{AppState, AuthQuery, RATE_MAX_DEFAULT};
use crate::util::{client_ip, ice_servers, rate_limited, relay_endpoint, resolve_authed_device, split_ice_urls};

use super::PeerAddr;

/// `GET /health` — minimal liveness probe.
pub(in crate::routes) async fn health(State(state): State<AppState>) -> Json<Value> {
    Json(json!({ "ok": true, "web_root": state.web_root }))
}

/// `GET /v1/bootstrap` — connection bootstrap config (relay URL + ICE servers).
/// Auth-gated: TURN credentials are never handed to anonymous callers.
pub(in crate::routes) async fn relay_bootstrap(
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
