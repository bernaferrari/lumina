//! SSO / OpenID Connect route handlers.
//!
//! All four are env-gated: when the `RELAY_OIDC_*` vars are unset the relay has
//! no [`OidcProvider`] and the handlers return `503 SSO disabled` (or, for the
//! config probe, `{ "enabled": false }`). This keeps SSO fully opt-in and never
//! breaks the legacy relay.

use axum::extract::{Query, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Redirect};
use axum::Json;
use serde::Deserialize;
use serde_json::json;

use crate::state::AppState;

/// Query params for `GET /v1/auth/sso/callback` (the IdP redirect target).
#[derive(Deserialize)]
pub(in crate::routes) struct SsoCallbackQuery {
    pub code: String,
    pub state: String,
    /// Some IdPs echo back an error here instead of `code`/`state`.
    #[serde(default)]
    pub error: Option<String>,
}

/// Body for `POST /v1/auth/sso/verify` — a client-supplied ID token (e.g. from
/// a JS OIDC library that ran the flow itself).
#[derive(Deserialize)]
pub(in crate::routes) struct SsoVerifyRequest {
    #[serde(alias = "idToken", alias = "token", rename = "id_token")]
    pub id_token: String,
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
) -> impl IntoResponse {
    let Some(provider) = state.oidc.as_ref() else {
        return sso_disabled();
    };
    match provider.authorize_url().await {
        Ok(url) => Redirect::to(&url).into_response(),
        Err(e) => {
            tracing::warn!("SSO authorize failed: {e}");
            (
                StatusCode::BAD_GATEWAY,
                Json(json!({ "error": "SSO authorization endpoint unavailable", "detail": e })),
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
    Query(q): Query<SsoCallbackQuery>,
) -> impl IntoResponse {
    let Some(provider) = state.oidc.as_ref() else {
        return sso_disabled();
    };
    if q.error.is_some() {
        return Redirect::to("/?sso_error=provider").into_response();
    }
    match provider.exchange_code(q.code, q.state).await {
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

/// `POST /v1/auth/sso/verify` — verify a client-supplied ID token and mint a
/// relay token. Used by JS-side OIDC flows (e.g. `oidc-client-ts`) that perform
/// the authorization themselves and hand the resulting ID token to the relay.
pub(in crate::routes) async fn sso_verify(
    State(state): State<AppState>,
    Json(body): Json<SsoVerifyRequest>,
) -> impl IntoResponse {
    let Some(provider) = state.oidc.as_ref() else {
        return sso_disabled();
    };
    match provider.verify_and_mint(body.id_token).await {
        Ok((claims, relay_token)) => (
            StatusCode::OK,
            Json(json!({ "relayToken": relay_token, "identity": claims })),
        )
            .into_response(),
        Err(e) => {
            tracing::warn!("SSO verify failed: {e}");
            (
                StatusCode::UNAUTHORIZED,
                Json(json!({ "error": "ID token verification failed", "detail": e })),
            )
                .into_response()
        }
    }
}
