//! Liveness and bootstrap (TURN/STUN config) handlers.

use axum::Json;
use axum::extract::{Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::IntoResponse;
use serde_json::{Value, json};

use crate::state::{AppState, AuthQuery, RATE_MAX_DEFAULT};
use crate::util::{
    bearer_token, client_ip, configured_stun_urls, configured_turn_urls, ice_servers_for_user,
    issue_turn_rest_credentials, rate_limited, relay_endpoint, resolve_authed_device,
    turn_shared_secret,
};

use super::{PeerAddr, try_or_respond};

/// `GET /health` — minimal liveness probe.
pub(in crate::routes) async fn health(State(_state): State<AppState>) -> Json<Value> {
    // Liveness only: do not disclose filesystem layout to anonymous callers.
    Json(json!({ "ok": true }))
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
        return (
            StatusCode::TOO_MANY_REQUESTS,
            Json(json!({ "error": "rate limit exceeded" })),
        )
            .into_response();
    }
    // Never hand TURN credentials (or any bootstrap config) to anonymous callers.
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
    let relay_url = relay_endpoint(&headers, peer.0, &state.public_scheme);
    let turn_url_list = configured_turn_urls();
    let rest = issue_turn_rest_credentials(&authed_device);
    let (turn_user, turn_cred, turn_expiry, turn_mode) = if let Some((u, c, exp)) = rest {
        (u, c, Some(exp), "rest")
    } else {
        // Do not fall back to echoing TURN_CREDENTIAL (coturn master secret).
        (String::new(), String::new(), None, "none")
    };
    let turn_configured = !turn_url_list.is_empty() && turn_shared_secret().is_some();
    (
        StatusCode::OK,
        Json(json!({
            "relayUrl": relay_url,
            "stunUrls": configured_stun_urls(),
            // Full TURN URL list (udp/tcp/tls). Legacy `turnUrl` keeps first entry.
            "turnUrls": turn_url_list,
            "turnUrl": turn_url_list.first().cloned().unwrap_or_default(),
            "turnUsername": turn_user,
            "turnCredential": turn_cred,
            "turnCredentialExpiry": turn_expiry,
            "turnCredentialMode": turn_mode,
            "iceServers": ice_servers_for_user(&authed_device),
            "turnConfigured": turn_configured,
        })),
    )
        .into_response()
}
