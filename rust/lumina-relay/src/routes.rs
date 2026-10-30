//! HTTP route handlers and router construction.
//!
//! Handlers are grouped by domain in this module's submodules; this file owns
//! the router wiring plus the small set of cross-cutting helpers shared across
//! handlers: the [`PeerAddr`] extractor, the CORS allowlist, the admission and
//! security-headers middleware, error-to-response mapping, and the in-memory
//! [`test_state`] used by the test suite.

mod api_routes;
mod device_routes;
mod health_routes;
mod security_routes;
mod session_routes;
mod sso_routes;
mod webrtc_routes;

use std::convert::Infallible;
use std::net::SocketAddr;
use std::sync::Arc;
use std::time::Duration;

use axum::extract::{ConnectInfo, DefaultBodyLimit, FromRequestParts, Request, State};
use axum::http::request::Parts;
use axum::http::{HeaderValue, Method, StatusCode, header};
use axum::middleware::{Next, from_fn_with_state};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post, put};
use axum::{Json, Router};
use parking_lot::RwLock;
use serde_json::json;
use tokio::sync::Semaphore;
use tower_http::cors::{AllowOrigin, CorsLayer};
use tower_http::services::ServeDir;

use crate::auth::PasswordWorkError;
use crate::rate_limit::RateLimiter;
use crate::sso_store::SsoStore;
use crate::state::{
    AppState, MAX_QUEUE_SIZE_DEFAULT, RATE_MAX_AUTH_FAILURES, RATE_WINDOW, RelayEphemeralState,
    SessionRole, UNUSED_DEVICE_TTL_SEC_DEFAULT,
};
use crate::store::{RegistrationLimits, RelayStore, StoreError};
use crate::util::{SessionRefusal, validate_session_role};

/// The one Content-Security-Policy for the browser viewer (`app/web`).
///
/// Sent as a header on every relay response (API and static files alike).
/// `app/web/*.html` carry the same policy as a `<meta>` tag — minus
/// `frame-ancestors`, which browsers ignore in meta — so the static demo
/// server (which sends no headers) still gets it; browsers enforce both, and
/// since they are identical the effective policy is exactly this one. A test
/// keeps the two in lock-step.
///
/// - `connect-src` allows `ws:` because LAN/loopback `lumina-web-gateway`
///   endpoints (`ws://127.0.0.1:8090`) are a supported mode, and `https:`/
///   `wss:` for relays on other origins.
/// - `img-src data: blob:` covers clipboard images and noVNC cursors;
///   `media-src blob:` covers decoded media; fonts are self-hosted.
pub const WEB_CONTENT_SECURITY_POLICY: &str = "default-src 'self'; script-src 'self'; \
style-src 'self'; font-src 'self'; img-src 'self' data: blob:; media-src 'self' blob:; \
connect-src 'self' https: wss: ws:; worker-src 'self'; manifest-src 'self'; \
object-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'";

/// Largest accepted request body. The biggest legitimate bodies are SDP
/// offers and host certificates (a few KiB each).
pub const MAX_REQUEST_BODY_BYTES: usize = 128 * 1024;
/// Requests handled concurrently; excess requests queue briefly, then get 503.
pub const MAX_IN_FLIGHT_REQUESTS: usize = 256;
const ADMISSION_QUEUE_TIMEOUT: Duration = Duration::from_secs(1);
/// End-to-end budget for reading the body and producing a response.
pub const REQUEST_TIMEOUT: Duration = Duration::from_secs(15);

/// Database failures become a typed HTTP answer: saturation is a retryable
/// 503, anything else a 500 whose cause is logged (never sent to clients).
impl IntoResponse for StoreError {
    fn into_response(self) -> Response {
        match self {
            StoreError::Busy(reason) => {
                tracing::warn!("relay database busy: {reason}");
                (
                    StatusCode::SERVICE_UNAVAILABLE,
                    [(header::RETRY_AFTER, HeaderValue::from_static("1"))],
                    Json(json!({ "error": "relay is busy; retry shortly", "code": "busy" })),
                )
                    .into_response()
            }
            StoreError::Internal(error) => {
                tracing::error!("relay database error: {error:#}");
                (
                    StatusCode::INTERNAL_SERVER_ERROR,
                    Json(json!({ "error": "internal relay error", "code": "internal" })),
                )
                    .into_response()
            }
        }
    }
}

impl IntoResponse for PasswordWorkError {
    fn into_response(self) -> Response {
        match self {
            PasswordWorkError::Busy => (
                StatusCode::SERVICE_UNAVAILABLE,
                [(header::RETRY_AFTER, HeaderValue::from_static("2"))],
                Json(json!({ "error": "relay is busy; retry shortly", "code": "busy" })),
            )
                .into_response(),
            PasswordWorkError::WorkerFailed => {
                tracing::error!("password worker failed");
                (
                    StatusCode::INTERNAL_SERVER_ERROR,
                    Json(json!({ "error": "internal relay error", "code": "internal" })),
                )
                    .into_response()
            }
        }
    }
}

/// Unwrap a `Result` whose error converts into a response, or return that
/// response from the enclosing handler.
macro_rules! try_or_respond {
    ($result:expr_2021) => {
        match $result {
            Ok(value) => value,
            Err(error) => return axum::response::IntoResponse::into_response(error),
        }
    };
}
pub(crate) use try_or_respond;

/// Run a blocking store closure via [`AppState::db`] and unwrap it, returning
/// a 503/500 response from the handler on failure.
macro_rules! db {
    ($state:expr_2021, |$s:ident| $body:expr_2021) => {
        $crate::routes::try_or_respond!($state.db(move |$s| $body).await)
    };
}
pub(crate) use db;

/// Answer for a session the relay refused to open: 429 `device_session_cap`
/// when the device already has [`crate::state::MAX_SESSIONS_PER_DEVICE`] open
/// sessions, 503 `relay_session_capacity` when the relay holds
/// [`crate::state::MAX_OPEN_SESSIONS`]. Unused sessions are reaped within two
/// minutes, hence the short `Retry-After`.
fn session_refused(refusal: SessionRefusal) -> Response {
    let (status, error, code) = match refusal {
        SessionRefusal::DeviceCap => (
            StatusCode::TOO_MANY_REQUESTS,
            "this device has too many open sessions; try again shortly",
            "device_session_cap",
        ),
        SessionRefusal::RelayCap => (
            StatusCode::SERVICE_UNAVAILABLE,
            "the relay is at session capacity; try again shortly",
            "relay_session_capacity",
        ),
    };
    (
        status,
        [(header::RETRY_AFTER, HeaderValue::from_static("30"))],
        Json(json!({ "error": error, "code": code })),
    )
        .into_response()
}

fn too_many_requests() -> Response {
    (
        StatusCode::TOO_MANY_REQUESTS,
        Json(json!({ "error": "rate limit exceeded" })),
    )
        .into_response()
}

/// Check a session bearer token for an unauthenticated caller, with a
/// per-network failure budget: a source that already burned
/// [`RATE_MAX_AUTH_FAILURES`] bad tokens in the window is refused before any
/// lock or database work, and each failure is charged to it. Returns
/// `Err(response)` for refusals; `Ok(false)` for a bad token.
#[allow(clippy::result_large_err)] // axum responses are the natural refusal type here.
pub(in crate::routes) async fn check_session_token(
    state: &AppState,
    ip: &str,
    session_id: &str,
    token: &str,
) -> Result<bool, Response> {
    Ok(check_session_role(state, ip, session_id, token)
        .await?
        .is_some())
}

/// [`check_session_token`] that also reports which side of the session
/// (viewer or host) the token belongs to. `Ok(None)` for a bad token.
#[allow(clippy::result_large_err)] // axum responses are the natural refusal type here.
pub(in crate::routes) async fn check_session_role(
    state: &AppState,
    ip: &str,
    session_id: &str,
    token: &str,
) -> Result<Option<SessionRole>, Response> {
    refuse_exhausted_auth(state, ip)?;
    match validate_session_role(state, session_id, token).await {
        Ok(Some(role)) => Ok(Some(role)),
        Ok(None) => {
            record_auth_failure(state, ip);
            Ok(None)
        }
        Err(error) => Err(error.into_response()),
    }
}

/// Refuse a source that exhausted its failed-authentication budget, before
/// any lock or database work. For handlers that accept several credential
/// kinds and so charge failures themselves via [`record_auth_failure`].
#[allow(clippy::result_large_err)] // axum responses are the natural refusal type here.
pub(in crate::routes) fn refuse_exhausted_auth(state: &AppState, ip: &str) -> Result<(), Response> {
    if state
        .limiter
        .exhausted("auth-fail", ip, RATE_MAX_AUTH_FAILURES as u64)
    {
        return Err(too_many_requests());
    }
    Ok(())
}

/// Charge one failed authentication to the source's budget.
pub(in crate::routes) fn record_auth_failure(state: &AppState, ip: &str) {
    state
        .limiter
        .record("auth-fail", ip, RATE_MAX_AUTH_FAILURES as u64, RATE_WINDOW);
}

/// Assemble the full relay [`Router`] from the domain handlers.
pub fn build_router(state: AppState, serve_web: bool) -> Router {
    let router = Router::new()
        .route("/health", get(health_routes::health))
        .route("/v1/bootstrap", get(health_routes::relay_bootstrap))
        .route("/v1/devices/support-code", post(security_routes::create_support_code))
        .route("/v1/devices/support-connect", post(security_routes::connect_support_code))
        .route("/v1/devices/{id}/pin", post(device_routes::pin_device))
        .route("/v1/devices/{id}/2fa/enable", post(security_routes::enable_2fa))
        .route("/v1/devices/{id}/2fa/setup", post(security_routes::enable_2fa))
        .route("/v1/devices/{id}/2fa/disable", post(security_routes::disable_2fa))
        .route("/v1/hosts/register", post(device_routes::register_host))
        .route("/v1/devices/register", post(device_routes::register_device))
        .route("/v1/devices/connect", post(device_routes::connect_device))
        .route("/v1/devices/heartbeat", post(device_routes::device_heartbeat))
        .route("/v1/devices", get(device_routes::list_devices))
        .route("/v1/devices/pending", get(device_routes::pending_session))
        .route("/v1/devices/{id}/queue", get(device_routes::device_queue))
        .route("/v1/sessions", post(session_routes::create_session))
        .route("/v1/sessions/history", get(session_routes::session_history))
        .route("/v1/sessions/{id}", get(session_routes::get_session))
        .route("/v1/sessions/{id}/notes", put(session_routes::update_session_notes))
        .route("/v1/sessions/{id}/transfer", post(session_routes::transfer_session))
        .route("/v1/sessions/{id}/close", post(session_routes::close_session))
        // Session handoff: the target polls for incoming transfers, then
        // accepts/declines. Static paths are registered before the {id} route.
        .route("/v1/sessions/transfer/incoming", get(session_routes::transfer_incoming))
        .route("/v1/sessions/transfer/{transfer_id}/accept", post(session_routes::accept_transfer))
        .route("/v1/sessions/transfer/{transfer_id}/decline", post(session_routes::decline_transfer))
        .route(
            "/v1/webrtc/signal",
            get(webrtc_routes::webrtc_signal_get).post(webrtc_routes::webrtc_signal_post),
        )
        .route("/v1/webrtc/ice", get(webrtc_routes::webrtc_ice))
        .route("/v1/auth/magic-link/request", post(security_routes::magic_link_request))
        // SSO / OpenID Connect (env-gated; handlers no-op when SSO disabled).
        .route("/v1/auth/sso/authorize", get(sso_routes::sso_authorize))
        .route("/v1/auth/sso/callback", get(sso_routes::sso_callback))
        .route("/v1/auth/sso/config", get(sso_routes::sso_config))
        .route("/v1/auth/sso/nonce", post(sso_routes::sso_nonce))
        .route("/v1/auth/sso/verify", post(sso_routes::sso_verify))
        // Automation REST API (AnyDesk parity) — all auth-gated.
        .route("/v1/api/devices", get(api_routes::api_list_devices))
        .route("/v1/api/sessions/create", post(api_routes::api_create_session))
        .route("/v1/api/sessions/{id}/status", get(api_routes::api_session_status))
        .layer(cors_layer())
        .with_state(state.clone());
    let router = if serve_web {
        router.fallback_service(
            ServeDir::new(state.web_root.clone()).append_index_html_on_directories(true),
        )
    } else {
        router
    };
    // Layer order (outermost first): security headers wrap everything,
    // including admission refusals; admission bounds in-flight work and the
    // end-to-end time per request; the body limit caps what a handler reads.
    router
        .layer(DefaultBodyLimit::max(MAX_REQUEST_BODY_BYTES))
        .layer(from_fn_with_state(
            Arc::new(Semaphore::new(MAX_IN_FLIGHT_REQUESTS)),
            admission,
        ))
        .layer(from_fn_with_state(state.clone(), security_headers))
}

/// Bound concurrent requests and their duration.
///
/// Up to [`MAX_IN_FLIGHT_REQUESTS`] run at once; a request that cannot get a
/// slot within a second is shed with 503 instead of queuing without bound.
/// Each admitted request must finish reading its body and produce a response
/// within [`REQUEST_TIMEOUT`] (slow-body / slow-upstream protection); header
/// read time and connection count are bounded at the server (see `main.rs`).
/// Handlers themselves stay on the async workers: blocking work (SQLite,
/// scrypt) is dispatched by `AppState::db` and the password gate.
async fn admission(State(slots): State<Arc<Semaphore>>, request: Request, next: Next) -> Response {
    let slot = match tokio::time::timeout(ADMISSION_QUEUE_TIMEOUT, slots.acquire_owned()).await {
        Ok(Ok(slot)) => slot,
        _ => {
            return (
                StatusCode::SERVICE_UNAVAILABLE,
                [(header::RETRY_AFTER, HeaderValue::from_static("1"))],
                "Relay is busy. Try again shortly.",
            )
                .into_response();
        }
    };
    let response = tokio::time::timeout(REQUEST_TIMEOUT, next.run(request))
        .await
        .unwrap_or_else(|_| {
            (StatusCode::REQUEST_TIMEOUT, "Request timed out. Try again.").into_response()
        });
    drop(slot);
    response
}

/// Append the standard browser-hardening headers to every response:
/// `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, the viewer's
/// [`WEB_CONTENT_SECURITY_POLICY`], and a no-referrer policy.
/// `Strict-Transport-Security` is added only when the relay itself terminates
/// TLS — behind a TLS-terminating proxy the proxy owns that header.
async fn security_headers(State(state): State<AppState>, request: Request, next: Next) -> Response {
    let mut response = next.run(request).await;
    let headers = response.headers_mut();
    headers.insert(
        header::X_CONTENT_TYPE_OPTIONS,
        HeaderValue::from_static("nosniff"),
    );
    headers.insert(header::X_FRAME_OPTIONS, HeaderValue::from_static("DENY"));
    headers.insert(
        header::CONTENT_SECURITY_POLICY,
        HeaderValue::from_static(WEB_CONTENT_SECURITY_POLICY),
    );
    headers.insert(
        header::REFERRER_POLICY,
        HeaderValue::from_static("no-referrer"),
    );
    if state.tls_enabled {
        headers.insert(
            header::STRICT_TRANSPORT_SECURITY,
            HeaderValue::from_static("max-age=31536000; includeSubDomains"),
        );
    }
    response
}

/// Extractor yielding the immediate TCP peer address when available.
///
/// `Option<ConnectInfo<SocketAddr>>` is not a valid axum 0.8 extractor (the
/// optional-extractor trait is only implemented for `Path`/`Extension`/
/// `MatchedPath`), so this reads the `ConnectInfo` extension directly and yields
/// `None` when absent — which is exactly the case in `oneshot` tests.
#[derive(Clone, Copy, Default)]
pub(in crate::routes) struct PeerAddr(pub Option<SocketAddr>);

impl<S> FromRequestParts<S> for PeerAddr
where
    S: Send + Sync,
{
    type Rejection = Infallible;

    async fn from_request_parts(parts: &mut Parts, _state: &S) -> Result<Self, Self::Rejection> {
        Ok(Self(
            parts
                .extensions
                .get::<ConnectInfo<SocketAddr>>()
                .map(|ci| ci.0),
        ))
    }
}

/// CORS allowlist driven by `RELAY_ALLOWED_ORIGINS` (comma-separated origins).
///
/// When unset/empty, no cross-origin request is allowed (browsers still permit
/// same-origin requests without CORS). This replaces the former
/// `CorsLayer::permissive()` open relay.
fn cors_layer() -> CorsLayer {
    let origins: Vec<HeaderValue> = std::env::var("RELAY_ALLOWED_ORIGINS")
        .unwrap_or_default()
        .split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .filter_map(|s| s.parse::<HeaderValue>().ok())
        .collect();
    cors_layer_for_origins(origins)
}

fn cors_layer_for_origins(origins: Vec<HeaderValue>) -> CorsLayer {
    if origins.is_empty() {
        return CorsLayer::new();
    }
    CorsLayer::new()
        .allow_origin(AllowOrigin::list(origins))
        .allow_methods([Method::GET, Method::POST, Method::PUT, Method::OPTIONS])
        .allow_headers([header::CONTENT_TYPE, header::AUTHORIZATION])
        .allow_credentials(true)
        .max_age(std::time::Duration::from_secs(600))
}

/// In-memory [`AppState`] for tests: an isolated SQLite registry plus empty
/// ephemeral maps. Not gated to `cfg(test)` so the integration tests in
/// `tests/relay_unit.rs` can build the lib and link against it.
pub fn test_state() -> AppState {
    let store = Arc::new(RelayStore::in_memory().expect("in-memory relay store"));
    debug_assert_eq!(store.max_connections(), 1);
    AppState {
        store,
        ephemeral: Arc::new(RwLock::new(RelayEphemeralState::default())),
        web_root: ".".into(),
        public_scheme: "http".into(),
        tls_enabled: false,
        max_queue_size: MAX_QUEUE_SIZE_DEFAULT,
        registration_token: None,
        open_registration: true,
        // SSO disabled in tests (no RELAY_OIDC_* env); in-memory ownership store.
        oidc: None,
        sso_store: Arc::new(SsoStore::in_memory().expect("in-memory SSO store")),
        sso_required_groups: Vec::new(),
        // The in-memory store has a single connection.
        db_slots: Arc::new(Semaphore::new(1)),
        limiter: Arc::new(RateLimiter::new()),
        registration_limits: RegistrationLimits::default(),
        unused_device_ttl_secs: UNUSED_DEVICE_TTL_SEC_DEFAULT,
    }
}

#[cfg(test)]
mod cors_tests {
    use axum::Router;
    use axum::body::Body;
    use axum::http::{Request, StatusCode, header};
    use axum::routing::put;
    use tower::ServiceExt;

    use super::cors_layer_for_origins;

    #[tokio::test]
    async fn preflight_allows_session_notes_put() {
        let app = Router::new()
            .route(
                "/v1/sessions/example/notes",
                put(|| async { StatusCode::OK }),
            )
            .layer(cors_layer_for_origins(vec![
                "https://viewer.example".parse().unwrap(),
            ]));
        let request = Request::builder()
            .method("OPTIONS")
            .uri("/v1/sessions/example/notes")
            .header(header::ORIGIN, "https://viewer.example")
            .header(header::ACCESS_CONTROL_REQUEST_METHOD, "PUT")
            .body(Body::empty())
            .unwrap();

        let response = app.oneshot(request).await.unwrap();

        assert_eq!(response.status(), StatusCode::OK);
        assert!(
            response
                .headers()
                .get(header::ACCESS_CONTROL_ALLOW_METHODS)
                .and_then(|value| value.to_str().ok())
                .is_some_and(|methods| methods.split(',').any(|method| method.trim() == "PUT"))
        );
    }
}

#[cfg(test)]
mod enrollment_tests {
    use super::*;
    use axum::body::Body;
    use axum::http::Request;
    use tower::ServiceExt;

    #[tokio::test]
    async fn new_enrollment_requires_admin_proof_and_existing_owners_can_refresh() {
        let mut state = test_state();
        state.open_registration = false;
        state.registration_token = Some("enrollment-admin".into());
        let app = build_router(state, false);
        let request = |token: Option<&str>, body: String| {
            let mut request = Request::builder()
                .uri("/v1/devices/register")
                .method("POST")
                .header("Content-Type", "application/json");
            if let Some(token) = token {
                request = request.header("Authorization", format!("Bearer {token}"));
            }
            request.body(Body::from(body)).unwrap()
        };
        let fresh = r#"{"name":"host","platform":"linux"}"#;
        let response = app
            .clone()
            .oneshot(request(None, fresh.into()))
            .await
            .unwrap();
        assert_eq!(response.status(), StatusCode::FORBIDDEN);
        let response = app
            .clone()
            .oneshot(request(Some("wrong"), fresh.into()))
            .await
            .unwrap();
        assert_eq!(response.status(), StatusCode::FORBIDDEN);
        let response = app
            .clone()
            .oneshot(request(Some("enrollment-admin"), fresh.into()))
            .await
            .unwrap();
        assert_eq!(response.status(), StatusCode::OK);
        let bytes = axum::body::to_bytes(response.into_body(), 16384)
            .await
            .unwrap();
        let created: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
        let refresh = serde_json::json!({"name":"renamed", "platform":"linux", "deviceId":created["deviceId"], "token":created["token"]}).to_string();
        assert_eq!(
            app.oneshot(request(None, refresh)).await.unwrap().status(),
            StatusCode::OK
        );
    }
}
