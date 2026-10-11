//! HTTP route handlers and router construction.
//!
//! Handlers are grouped by domain in this module's submodules; this file owns
//! the router wiring plus the small set of cross-cutting helpers shared across
//! handlers: the [`PeerAddr`] extractor, the CORS allowlist, the
//! security-headers middleware, the session-history appender, and the
//! in-memory [`test_state`] used by the test suite.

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

use axum::extract::{ConnectInfo, FromRequestParts, Request, State};
use axum::http::request::Parts;
use axum::http::{header, HeaderValue, Method, StatusCode};
use axum::middleware::{from_fn_with_state, Next};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post, put};
use axum::Router;
use parking_lot::RwLock;
use tower_http::cors::{AllowOrigin, CorsLayer};
use tower_http::services::ServeDir;

use crate::sso_store::SsoStore;
use crate::state::{AppState, RelayEphemeralState, SessionLogEntry, MAX_QUEUE_SIZE_DEFAULT};
use crate::store::RelayStore;
use crate::util::{hash_viewer_ip, now_epoch};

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
    // Security headers sit OUTERMOST so they wrap API responses and the
    // static-file fallback alike.
    router
        .layer(from_fn_with_state(
            Arc::new(tokio::sync::Semaphore::new(64)),
            bounded_dispatch,
        ))
        .layer(from_fn_with_state(state.clone(), security_headers))
}

/// Handlers contain synchronous SQLite calls. Run them in a bounded blocking
/// executor; slow request bodies and outbound requests are cancelled after 15s.
async fn bounded_dispatch(
    State(slots): State<Arc<tokio::sync::Semaphore>>,
    request: Request,
    next: Next,
) -> Response {
    let Ok(slot) = slots.try_acquire_owned() else {
        return (
            StatusCode::SERVICE_UNAVAILABLE,
            "Relay is busy. Try again shortly.",
        )
            .into_response();
    };
    let runtime = tokio::runtime::Handle::current();
    tokio::task::spawn_blocking(move || {
        let _slot = slot;
        runtime.block_on(async {
            tokio::time::timeout(std::time::Duration::from_secs(15), next.run(request))
                .await
                .unwrap_or_else(|_| {
                    (StatusCode::REQUEST_TIMEOUT, "Request timed out. Try again.").into_response()
                })
        })
    })
    .await
    .unwrap_or_else(|_| {
        (
            StatusCode::SERVICE_UNAVAILABLE,
            "Relay request failed. Try again shortly.",
        )
            .into_response()
    })
}

/// Append the standard browser-hardening headers to every response:
/// `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, and a
/// lock-down CSP for the served web app. `Strict-Transport-Security` is added
/// only when the relay itself terminates TLS — behind a TLS-terminating proxy
/// the header would pin clients to a scheme this process does not own.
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
        HeaderValue::from_static("default-src 'self'; connect-src 'self' wss: https:"),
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

/// Append a session-history row. Bounded to `MAX_SESSION_HISTORY` (newest kept)
/// by the store on insert. Shared by the session-opening handlers in
/// [`device_routes`], [`security_routes`], and [`api_routes`].
pub(in crate::routes) fn record_session_log(
    state: &AppState,
    device_id: &str,
    session_id: &str,
    transport: &str,
    viewer_ip: &str,
) {
    let started_at = now_epoch();
    state.store.insert_session_log(&SessionLogEntry {
        timestamp: started_at,
        device_id: device_id.to_string(),
        viewer_ip_hash: hash_viewer_ip(viewer_ip),
        session_id: session_id.to_string(),
        transport: transport.to_string(),
        started_at,
        ended_at: None,
        notes: String::new(),
        tags: Vec::new(),
    });
}

/// In-memory [`AppState`] for tests: an isolated SQLite registry plus empty
/// ephemeral maps. Not gated to `cfg(test)` so the integration tests in
/// `tests/relay_unit.rs` can build the lib and link against it.
pub fn test_state() -> AppState {
    AppState {
        store: Arc::new(RelayStore::in_memory().expect("in-memory relay store")),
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
    }
}

#[cfg(test)]
mod cors_tests {
    use axum::body::Body;
    use axum::http::{header, Request, StatusCode};
    use axum::routing::put;
    use axum::Router;
    use tower::ServiceExt;

    use super::cors_layer_for_origins;

    #[tokio::test]
    async fn preflight_allows_session_notes_put() {
        let app = Router::new()
            .route(
                "/v1/sessions/example/notes",
                put(|| async { StatusCode::OK }),
            )
            .layer(cors_layer_for_origins(vec!["https://viewer.example"
                .parse()
                .unwrap()]));
        let request = Request::builder()
            .method("OPTIONS")
            .uri("/v1/sessions/example/notes")
            .header(header::ORIGIN, "https://viewer.example")
            .header(header::ACCESS_CONTROL_REQUEST_METHOD, "PUT")
            .body(Body::empty())
            .unwrap();

        let response = app.oneshot(request).await.unwrap();

        assert_eq!(response.status(), StatusCode::OK);
        assert!(response
            .headers()
            .get(header::ACCESS_CONTROL_ALLOW_METHODS)
            .and_then(|value| value.to_str().ok())
            .is_some_and(|methods| methods.split(',').any(|method| method.trim() == "PUT")));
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
