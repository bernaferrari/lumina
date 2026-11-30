//! SSO / OpenID Connect route handlers.
//!
//! All four are env-gated: when the `RELAY_OIDC_*` vars are unset the relay has
//! no [`OidcProvider`] and the handlers return `503 SSO disabled` (or, for the
//! config probe, `{ "enabled": false }`). This keeps SSO fully opt-in and never
//! breaks the legacy relay.

use axum::Json;
use axum::extract::{Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Redirect};
use serde::Deserialize;
use serde_json::json;

use crate::sso::{NONCE_TTL, SsoVerifyError};
use crate::state::{AppState, RATE_MAX_DEFAULT};
use crate::util::{client_ip, rate_limited};

use super::PeerAddr;

/// Query params for `GET /v1/auth/sso/callback` (the IdP redirect target).
#[derive(Deserialize)]
pub(in crate::routes) struct SsoCallbackQuery {
    #[serde(default)]
    pub code: Option<String>,
    #[serde(default)]
    pub state: Option<String>,
    /// Some IdPs echo back an error here instead of `code`/`state`.
    #[serde(default)]
    pub error: Option<String>,
}

/// Body for `POST /v1/auth/sso/verify` — a client-supplied ID token (e.g. from
/// a JS OIDC library that ran the flow itself) and the relay nonce it was
/// requested with.
#[derive(Deserialize)]
pub(in crate::routes) struct SsoVerifyRequest {
    #[serde(alias = "idToken", alias = "token", rename = "id_token")]
    pub id_token: String,
    /// Nonce from `POST /v1/auth/sso/nonce`, sent to the IdP in the
    /// authorization request. Required; older clients that omit it get a 400.
    #[serde(default)]
    pub nonce: Option<String>,
}

fn sso_disabled() -> axum::response::Response {
    (
        StatusCode::SERVICE_UNAVAILABLE,
        Json(json!({ "enabled": false, "error": "SSO is not enabled on this relay" })),
    )
        .into_response()
}

/// `GET /v1/auth/sso/authorize` — 302-redirect the browser to the IdP
/// authorization endpoint (the relay mints and remembers `state`/`nonce`).
pub(in crate::routes) async fn sso_authorize(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
) -> impl IntoResponse {
    let Some(provider) = state.oidc.as_ref() else {
        return sso_disabled();
    };
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_DEFAULT) {
        return super::too_many_requests();
    }
    match provider.authorize_url().await {
        Ok(url) => Redirect::to(&url).into_response(),
        Err(e) => {
            tracing::warn!("SSO authorize failed: {e}");
            (
                StatusCode::BAD_GATEWAY,
                Json(json!({ "error": "SSO authorization endpoint unavailable" })),
            )
                .into_response()
        }
    }
}

/// `GET /v1/auth/sso/callback` — IdP redirect target. Validates `state`,
/// exchanges `code`, verifies the ID token, and redirects the browser to the
/// web app root with a relay token in the URL fragment (fragments are never sent
/// to servers, so the token never appears in relay logs or `Referer` headers).
pub(in crate::routes) async fn sso_callback(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Query(q): Query<SsoCallbackQuery>,
) -> impl IntoResponse {
    let Some(provider) = state.oidc.as_ref() else {
        return sso_disabled();
    };
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_DEFAULT) {
        return super::too_many_requests();
    }
    if q.error.is_some() {
        return Redirect::to("/?sso_error=provider").into_response();
    }
    let (Some(code), Some(state)) = (
        q.code.filter(|value| !value.is_empty()),
        q.state.filter(|value| !value.is_empty()),
    ) else {
        return Redirect::to("/?sso_error=exchange").into_response();
    };
    match provider.exchange_code(code, state).await {
        Ok((_bundle, _claims, relay_token)) => {
            Redirect::to(&format!("/#sso_token={relay_token}")).into_response()
        }
        Err(e) => {
            tracing::warn!("SSO callback exchange failed: {e}");
            Redirect::to("/?sso_error=exchange").into_response()
        }
    }
}

/// `GET /v1/auth/sso/config` — discovery-derived config for the web viewer's
/// login button (whether SSO is on, and where to send the user).
pub(in crate::routes) async fn sso_config(State(state): State<AppState>) -> impl IntoResponse {
    match state.oidc.as_ref() {
        Some(provider) => {
            let cfg = provider.client_config().await;
            (StatusCode::OK, Json(cfg)).into_response()
        }
        None => (StatusCode::OK, Json(json!({ "enabled": false }))).into_response(),
    }
}

/// `POST /v1/auth/sso/nonce` — issue a single-use nonce for a client-driven
/// OIDC flow. The client puts it in its IdP authorization request and returns
/// it to `/verify` with the resulting ID token within `expiresInSec`.
pub(in crate::routes) async fn sso_nonce(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
) -> impl IntoResponse {
    let Some(provider) = state.oidc.as_ref() else {
        return sso_disabled();
    };
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_DEFAULT) {
        return super::too_many_requests();
    }
    (
        StatusCode::OK,
        Json(json!({
            "nonce": provider.issue_nonce(),
            "expiresInSec": NONCE_TTL.as_secs(),
        })),
    )
        .into_response()
}

/// `POST /v1/auth/sso/verify` — verify a client-supplied ID token and mint a
/// relay token. Used by JS-side OIDC flows (e.g. `oidc-client-ts`) that perform
/// the authorization themselves and hand the resulting ID token to the relay.
/// The token must carry, as its `nonce` claim, a nonce this relay issued from
/// `/v1/auth/sso/nonce` that has not been used or expired.
pub(in crate::routes) async fn sso_verify(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Json(body): Json<SsoVerifyRequest>,
) -> impl IntoResponse {
    let Some(provider) = state.oidc.as_ref() else {
        return sso_disabled();
    };
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_DEFAULT) {
        return super::too_many_requests();
    }
    let Some(nonce) = body
        .nonce
        .as_deref()
        .map(str::trim)
        .filter(|n| !n.is_empty())
    else {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({
                "error": "nonce required: request one from POST /v1/auth/sso/nonce, send it to the identity provider, and pass it here with the ID token",
                "code": "sso_nonce_required",
            })),
        )
            .into_response();
    };
    match provider.verify_and_mint(body.id_token, nonce).await {
        Ok((claims, relay_token)) => (
            StatusCode::OK,
            Json(json!({ "relayToken": relay_token, "identity": claims })),
        )
            .into_response(),
        Err(SsoVerifyError::Nonce) => (
            StatusCode::UNAUTHORIZED,
            Json(json!({
                "error": "unknown, expired or already used SSO nonce",
                "code": "sso_nonce_invalid",
            })),
        )
            .into_response(),
        Err(SsoVerifyError::Token(e)) => {
            tracing::warn!("SSO verify failed: {e}");
            (
                StatusCode::UNAUTHORIZED,
                Json(json!({ "error": "ID token verification failed", "detail": e })),
            )
                .into_response()
        }
    }
}
