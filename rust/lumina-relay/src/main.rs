//! LuminaFlex relay — Rust production relay (device registry + WebRTC signaling).
//!
//! The Python `relay-server.py` was archived under `scripts/archive/relay/`.

mod auth;
mod routes;
mod state;
mod util;

use std::net::SocketAddr;
use std::sync::Arc;

use parking_lot::Mutex;
use tracing::info;

use routes::build_router;
use state::AppState;
use util::{devices_file_path, load_devices};

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(tracing_subscriber::EnvFilter::from_default_env())
        .init();

    let port: u16 = std::env::var("RELAY_PORT")
        .ok()
        .and_then(|v| v.parse().ok())
        .unwrap_or(8080);
    let web_root = std::env::var("LUMINA_WEB_ROOT").unwrap_or_else(|_| "../app/web".into());
    let devices_file = devices_file_path();
    let tls_cert = std::env::var("RELAY_TLS_CERT").ok();
    let tls_key = std::env::var("RELAY_TLS_KEY").ok();
    let public_scheme = std::env::var("RELAY_PUBLIC_SCHEME").unwrap_or_else(|_| {
        if tls_cert.is_some() && tls_key.is_some() {
            "https".into()
        } else {
            "http".into()
        }
    });

    let state = AppState {
        devices: Arc::new(Mutex::new(load_devices(&devices_file))),
        sessions: Arc::new(Mutex::new(std::collections::HashMap::new())),
        session_tokens: Arc::new(Mutex::new(std::collections::HashMap::new())),
        webrtc_signals: Arc::new(Mutex::new(std::collections::HashMap::new())),
        rate_hits: Arc::new(Mutex::new(std::collections::HashMap::new())),
        web_root,
        devices_file,
        public_scheme,
        support_codes: Arc::new(Mutex::new(std::collections::HashMap::new())),
        session_transports: Arc::new(Mutex::new(std::collections::HashMap::new())),
    };

    let app = build_router(state, true);
    let addr = SocketAddr::from(([0, 0, 0, 0], port));
    let make_service = app.into_make_service_with_connect_info::<SocketAddr>();

    match (tls_cert, tls_key) {
        (Some(cert_path), Some(key_path)) => {
            let tls = axum_server::tls_rustls::RustlsConfig::from_pem_file(cert_path, key_path).await?;
            info!("lumina-relay listening on https://{addr}");
            axum_server::bind_rustls(addr, tls).serve(make_service).await?;
        }
        _ => {
            info!("lumina-relay listening on http://{addr}");
            axum_server::bind(addr).serve(make_service).await?;
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use axum::body::Body;
    use axum::http::{Request, StatusCode};
    use http_body_util::BodyExt;
    use serde_json::Value;
    use tower::ServiceExt;

    use crate::auth::{hash_password, verify_password};
    use crate::routes::{build_router, test_state};
    use crate::util::split_ice_urls;

    #[tokio::test]
    async fn register_and_connect_device() {
        let state = test_state();
        let app = build_router(state.clone(), false);

        let register = Request::builder()
            .method("POST")
            .uri("/v1/devices/register")
            .header("content-type", "application/json")
            .body(Body::from(r#"{"name":"test-host","platform":"macos"}"#))
            .expect("request");
        let register_response = app.clone().oneshot(register).await.expect("oneshot");
        assert_eq!(register_response.status(), StatusCode::OK);
        let register_body = register_response.into_body().collect().await.expect("body").to_bytes();
        let register_json: Value = serde_json::from_slice(&register_body).expect("json");
        let device_id = register_json["deviceId"].as_str().expect("deviceId").to_string();
        let password = register_json["password"].as_str().expect("password").to_string();
        let token = register_json["token"].as_str().expect("token").to_string();
        assert!(!device_id.is_empty());
        assert!(!password.is_empty());

        let heartbeat = Request::builder()
            .method("POST")
            .uri("/v1/devices/heartbeat")
            .header("content-type", "application/json")
            .body(Body::from(format!(
                r#"{{"deviceId":"{device_id}","token":"{token}"}}"#
            )))
            .expect("request");
        let heartbeat_response = app.clone().oneshot(heartbeat).await.expect("oneshot");
        assert_eq!(heartbeat_response.status(), StatusCode::OK);

        let connect = Request::builder()
            .method("POST")
            .uri("/v1/devices/connect")
            .header("content-type", "application/json")
            .header("host", "relay.test:8080")
            .body(Body::from(format!(
                r#"{{"deviceId":"{device_id}","password":"{password}"}}"#
            )))
            .expect("request");
        let connect_response = app.clone().oneshot(connect).await.expect("oneshot");
        assert_eq!(connect_response.status(), StatusCode::OK);
        let connect_body = connect_response.into_body().collect().await.expect("body").to_bytes();
        let connect_json: Value = serde_json::from_slice(&connect_body).expect("json");
        assert!(connect_json["sessionId"].as_str().is_some());
        assert!(connect_json["token"].as_str().is_some());
        assert_eq!(
            connect_json["relayEndpoint"].as_str(),
            Some("http://relay.test:8080")
        );
        assert!(connect_json["iceServers"].as_array().is_some());

        let pending = Request::builder()
            .method("GET")
            .uri(format!(
                "/v1/devices/pending?deviceId={device_id}&token={token}"
            ))
            .header("host", "relay.test:8080")
            .body(Body::empty())
            .expect("request");
        let pending_response = app.clone().oneshot(pending).await.expect("oneshot");
        assert_eq!(pending_response.status(), StatusCode::OK);
        let pending_body = pending_response.into_body().collect().await.expect("body").to_bytes();
        let pending_json: Value = serde_json::from_slice(&pending_body).expect("json");
        assert_eq!(
            pending_json["relayEndpoint"].as_str(),
            Some("http://relay.test:8080")
        );
        assert!(pending_json["iceServers"].as_array().is_some());
    }

    #[tokio::test]
    async fn connect_device_with_transport_moq_pending_returns_agreed() {
        let state = test_state();
        let app = build_router(state.clone(), false);

        let register = Request::builder()
            .method("POST")
            .uri("/v1/devices/register")
            .header("content-type", "application/json")
            .body(Body::from(r#"{"name":"moq-host","platform":"macos"}"#))
            .expect("request");
        let register_response = app.clone().oneshot(register).await.expect("oneshot");
        assert_eq!(register_response.status(), StatusCode::OK);
        let register_body = register_response.into_body().collect().await.expect("body").to_bytes();
        let register_json: Value = serde_json::from_slice(&register_body).expect("json");
        let device_id = register_json["deviceId"].as_str().expect("deviceId").to_string();
        let password = register_json["password"].as_str().expect("password").to_string();
        let token = register_json["token"].as_str().expect("token").to_string();

        let heartbeat = Request::builder()
            .method("POST")
            .uri("/v1/devices/heartbeat")
            .header("content-type", "application/json")
            .body(Body::from(format!(
                r#"{{"deviceId":"{device_id}","token":"{token}"}}"#
            )))
            .expect("request");
        let heartbeat_response = app.clone().oneshot(heartbeat).await.expect("oneshot");
        assert_eq!(heartbeat_response.status(), StatusCode::OK);

        let connect = Request::builder()
            .method("POST")
            .uri("/v1/devices/connect")
            .header("content-type", "application/json")
            .header("host", "relay.test:8080")
            .body(Body::from(format!(
                r#"{{"deviceId":"{device_id}","password":"{password}","transport":"MOQ"}}"#
            )))
            .expect("request");
        let connect_response = app.clone().oneshot(connect).await.expect("oneshot");
        assert_eq!(connect_response.status(), StatusCode::OK);
        let connect_body = connect_response.into_body().collect().await.expect("body").to_bytes();
        let connect_json: Value = serde_json::from_slice(&connect_body).expect("json");
        assert_eq!(connect_json["agreedTransport"].as_str(), Some("MOQ"));

        let pending = Request::builder()
            .method("GET")
            .uri(format!(
                "/v1/devices/pending?deviceId={device_id}&token={token}"
            ))
            .header("host", "relay.test:8080")
            .body(Body::empty())
            .expect("request");
        let pending_response = app.oneshot(pending).await.expect("oneshot");
        assert_eq!(pending_response.status(), StatusCode::OK);
        let pending_body = pending_response.into_body().collect().await.expect("body").to_bytes();
        let pending_json: Value = serde_json::from_slice(&pending_body).expect("json");
        assert_eq!(pending_json["agreedTransport"].as_str(), Some("MOQ"));
    }

    #[test]
    fn split_ice_urls_parses_comma_separated_entries() {
        assert_eq!(
            split_ice_urls("stun:127.0.0.1:3478, stun:stun.l.google.com:19302"),
            vec![
                "stun:127.0.0.1:3478".to_string(),
                "stun:stun.l.google.com:19302".to_string(),
            ]
        );
    }

    #[tokio::test]
    async fn webrtc_signal_requires_session_token() {
        let state = test_state();
        state
            .session_tokens
            .lock()
            .insert("sess_1".into(), "tok_1".into());
        let app = build_router(state, false);

        let unauthorized = Request::builder()
            .method("POST")
            .uri("/v1/webrtc/signal")
            .header("content-type", "application/json")
            .body(Body::from(
                r#"{"sessionId":"sess_1","token":"wrong","role":"offer","sdp":"v=0"}"#,
            ))
            .expect("request");
        let response = app.clone().oneshot(unauthorized).await.expect("oneshot");
        assert_eq!(response.status(), StatusCode::UNAUTHORIZED);

        let authorized = Request::builder()
            .method("POST")
            .uri("/v1/webrtc/signal")
            .header("content-type", "application/json")
            .body(Body::from(
                r#"{"sessionId":"sess_1","token":"tok_1","role":"offer","sdp":"v=0"}"#,
            ))
            .expect("request");
        let response = app.oneshot(authorized).await.expect("oneshot");
        assert_eq!(response.status(), StatusCode::OK);
    }

    #[test]
    fn password_hash_roundtrip() {
        let plain = "test-password-123";
        let stored = hash_password(plain);
        assert!(verify_password(plain, &stored));
        assert!(!verify_password("wrong", &stored));
    }
}
