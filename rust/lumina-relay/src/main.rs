//! LuminaFlex relay — Rust production relay (device registry + WebRTC signaling).
//!
//! The Python `relay-server.py` was archived under `scripts/archive/relay/`.

mod auth;
mod routes;
mod state;
mod store;
mod util;

use std::net::SocketAddr;
use std::sync::Arc;

use parking_lot::Mutex;
use tracing::info;

use routes::build_router;
use state::AppState;
use store::RelayStore;
use util::{devices_file_path, relay_db_path};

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
    let db_path = relay_db_path();
    let store = Arc::new(RelayStore::open(&db_path)?);
    store.migrate_from_json(&devices_file)?;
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
        store,
        sessions: Arc::new(Mutex::new(std::collections::HashMap::new())),
        session_tokens: Arc::new(Mutex::new(std::collections::HashMap::new())),
        session_activity: Arc::new(Mutex::new(std::collections::HashMap::new())),
        webrtc_signals: Arc::new(Mutex::new(std::collections::HashMap::new())),
        rate_hits: Arc::new(Mutex::new(std::collections::HashMap::new())),
        web_root,
        public_scheme,
        session_transports: Arc::new(Mutex::new(std::collections::HashMap::new())),
    };

    let app = build_router(state.clone(), true);
    // Background maintenance: evict unbounded ephemeral state.
    tokio::spawn(util::run_eviction_loop(state));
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

    #[tokio::test]
    async fn pending_all_returns_every_session_for_multi_viewer() {
        let state = test_state();
        let app = build_router(state.clone(), false);

        // Register a device and mark it online.
        let register = Request::builder()
            .method("POST")
            .uri("/v1/devices/register")
            .header("content-type", "application/json")
            .body(Body::from(r#"{"name":"multi-host","platform":"macos"}"#))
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
        assert_eq!(
            app.clone().oneshot(heartbeat).await.expect("oneshot").status(),
            StatusCode::OK
        );

        // Two viewers connect concurrently — each gets its own session id.
        for _ in 0..2 {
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
        }

        // all=true fans out the full pending set as {"sessions": [...]}.
        let pending = Request::builder()
            .method("GET")
            .uri(format!(
                "/v1/devices/pending?deviceId={device_id}&token={token}&all=true"
            ))
            .header("host", "relay.test:8080")
            .body(Body::empty())
            .expect("request");
        let pending_response = app.clone().oneshot(pending).await.expect("oneshot");
        assert_eq!(pending_response.status(), StatusCode::OK);
        let pending_body = pending_response.into_body().collect().await.expect("body").to_bytes();
        let pending_json: Value = serde_json::from_slice(&pending_body).expect("json");
        let sessions = pending_json["sessions"].as_array().expect("sessions array");
        assert_eq!(sessions.len(), 2, "both concurrent sessions are returned");
        let mut ids = std::collections::HashSet::new();
        for entry in sessions {
            assert!(entry["sessionId"].as_str().is_some());
            assert!(entry["sessionToken"].as_str().is_some());
            assert_eq!(entry["relayEndpoint"].as_str(), Some("http://relay.test:8080"));
            assert!(entry["iceServers"].as_array().is_some());
            ids.insert(entry["sessionId"].as_str().unwrap().to_string());
        }
        assert_eq!(ids.len(), 2, "session ids are distinct");

        // Backward compatibility: without all=true the single-session shape is
        // returned (a bare object, not wrapped in "sessions").
        let single = Request::builder()
            .method("GET")
            .uri(format!("/v1/devices/pending?deviceId={device_id}&token={token}"))
            .header("host", "relay.test:8080")
            .body(Body::empty())
            .expect("request");
        let single_response = app.oneshot(single).await.expect("oneshot");
        assert_eq!(single_response.status(), StatusCode::OK);
        let single_body = single_response.into_body().collect().await.expect("body").to_bytes();
        let single_json: Value = serde_json::from_slice(&single_body).expect("json");
        assert!(single_json["sessionId"].as_str().is_some());
        assert!(single_json.get("sessions").is_none(), "no wrapping without all=true");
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

    async fn register_json(app: axum::Router, body: &str, uri: &str) -> Value {
        let req = Request::builder()
            .method("POST")
            .uri(uri)
            .header("content-type", "application/json")
            .body(Body::from(body.to_string()))
            .expect("request");
        let resp = app.oneshot(req).await.expect("oneshot");
        let status = resp.status();
        let bytes = resp.into_body().collect().await.expect("body").to_bytes();
        let json: Value = serde_json::from_slice(&bytes).unwrap_or(Value::Null);
        assert!(
            json.get("error").is_none() || status == StatusCode::OK,
            "unexpected status {status}: {json}"
        );
        json
    }

    #[tokio::test]
    async fn register_device_existing_id_requires_token() {
        let state = test_state();
        let app = build_router(state.clone(), false);

        // Initial registration of a brand-new device.
        let json = register_json(app.clone(), r#"{"name":"alice","platform":"macos"}"#, "/v1/devices/register").await;
        let device_id = json["deviceId"].as_str().expect("deviceId").to_string();
        let token = json["token"].as_str().expect("token").to_string();

        // Re-registering the SAME id WITHOUT the token must be rejected — no takeover,
        // no host-cert overwrite, no token leak.
        let req = Request::builder()
            .method("POST")
            .uri("/v1/devices/register")
            .header("content-type", "application/json")
            .body(Body::from(format!(
                r#"{{"deviceId":"{device_id}","name":"attacker","platform":"linux","hostCertB64":"EVIL"}}"#
            )))
            .expect("request");
        let resp = app.clone().oneshot(req).await.expect("oneshot");
        assert_eq!(resp.status(), StatusCode::UNAUTHORIZED);

        // The unauthorized attempt must not have mutated the record.
        {
            let dev = state.store.get_device(&device_id).expect("device present");
            assert_eq!(dev.name, "alice");
            assert_eq!(dev.platform, "macos");
            assert_eq!(dev.host_cert_b64, None);
        }

        // A WRONG token is also rejected.
        let req = Request::builder()
            .method("POST")
            .uri("/v1/devices/register")
            .header("content-type", "application/json")
            .body(Body::from(format!(
                r#"{{"deviceId":"{device_id}","name":"evil","platform":"linux","token":"not-the-token"}}"#
            )))
            .expect("request");
        let resp = app.clone().oneshot(req).await.expect("oneshot");
        assert_eq!(resp.status(), StatusCode::UNAUTHORIZED);

        // Re-registering WITH the correct token is allowed: fields update and the
        // owner's bearer token is returned (only to the authenticated owner).
        let req = Request::builder()
            .method("POST")
            .uri("/v1/devices/register")
            .header("content-type", "application/json")
            .body(Body::from(format!(
                r#"{{"deviceId":"{device_id}","name":"alice2","platform":"ios","token":"{token}","hostCertB64":"CERT"}}"#
            )))
            .expect("request");
        let resp = app.clone().oneshot(req).await.expect("oneshot");
        assert_eq!(resp.status(), StatusCode::OK);
        let body = resp.into_body().collect().await.expect("body").to_bytes();
        let json: Value = serde_json::from_slice(&body).expect("json");
        assert_eq!(json["token"].as_str(), Some(token.as_str()));
        assert_eq!(json["name"].as_str(), Some("alice2"));
        {
            let dev = state.store.get_device(&device_id).expect("device present");
            assert_eq!(dev.name, "alice2");
            assert_eq!(dev.platform, "ios");
            assert_eq!(dev.host_cert_b64.as_deref(), Some("CERT"));
        }
    }

    #[tokio::test]
    async fn list_devices_requires_auth_and_scopes_results() {
        let state = test_state();
        let app = build_router(state.clone(), false);

        // Unauthenticated + unrate-limited-before: now must be 401.
        let req = Request::builder()
            .method("GET")
            .uri("/v1/devices")
            .body(Body::empty())
            .expect("request");
        let resp = app.clone().oneshot(req).await.expect("oneshot");
        assert_eq!(resp.status(), StatusCode::UNAUTHORIZED);

        // Register a device, then authenticate as it: only the caller's own device is returned.
        let json = register_json(app.clone(), r#"{"name":"owner","platform":"macos"}"#, "/v1/devices/register").await;
        let device_id = json["deviceId"].as_str().expect("deviceId").to_string();
        let token = json["token"].as_str().expect("token").to_string();

        // A bogus token must still be 401.
        let req = Request::builder()
            .method("GET")
            .uri(format!("/v1/devices?deviceId={device_id}&token=wrong"))
            .body(Body::empty())
            .expect("request");
        let resp = app.clone().oneshot(req).await.expect("oneshot");
        assert_eq!(resp.status(), StatusCode::UNAUTHORIZED);

        // The correct device token authorizes and scopes to the caller's device.
        let req = Request::builder()
            .method("GET")
            .uri(format!("/v1/devices?deviceId={device_id}&token={token}"))
            .body(Body::empty())
            .expect("request");
        let resp = app.oneshot(req).await.expect("oneshot");
        assert_eq!(resp.status(), StatusCode::OK);
        let body = resp.into_body().collect().await.expect("body").to_bytes();
        let json: Value = serde_json::from_slice(&body).expect("json");
        let devices = json["devices"].as_array().expect("devices array");
        assert_eq!(devices.len(), 1, "only the caller's own device is visible");
        assert_eq!(devices[0]["id"].as_str(), Some(device_id.as_str()));
    }

    #[test]
    fn client_ip_ignores_untrusted_forwarded_for() {
        use crate::util::client_ip;
        let mut headers = axum::http::HeaderMap::new();
        headers.insert(
            "x-forwarded-for",
            "9.9.9.9, 8.8.8.8".parse().expect("header value"),
        );
        let peer: std::net::SocketAddr = "1.2.3.4:8080".parse().expect("addr");
        // RELAY_TRUSTED_PROXIES is unset in tests, so a forged X-Forwarded-For must be
        // ignored and the real peer IP used as the rate-limit key.
        assert_eq!(client_ip(&headers, Some(peer)), "1.2.3.4");
        // No peer info available -> deterministic fallback.
        assert_eq!(client_ip(&headers, None), "127.0.0.1");
    }

    #[test]
    fn trusted_proxy_cidr_matching() {
        use crate::util::{ip_trusted_by, parse_trusted_proxies};
        use std::net::{IpAddr, Ipv4Addr};

        let entries = parse_trusted_proxies("10.0.0.0/24, 192.168.1.1, 2001:db8::/32");
        assert!(ip_trusted_by(IpAddr::V4(Ipv4Addr::new(10, 0, 0, 255)), &entries));
        assert!(ip_trusted_by(IpAddr::V4(Ipv4Addr::new(192, 168, 1, 1)), &entries));
        assert!(ip_trusted_by("2001:db8::1".parse::<IpAddr>().unwrap(), &entries));
        // Outside the CIDR / not exact -> not trusted.
        assert!(!ip_trusted_by(IpAddr::V4(Ipv4Addr::new(10, 0, 1, 1)), &entries));
        assert!(!ip_trusted_by(IpAddr::V4(Ipv4Addr::new(192, 168, 1, 2)), &entries));
        assert!(!ip_trusted_by("8.8.8.8".parse::<IpAddr>().unwrap(), &entries));
        // Garbage entries are skipped, valid ones kept.
        let clean = parse_trusted_proxies("not-an-ip, , 1.2.3.4");
        assert_eq!(clean.len(), 1);
    }

    #[tokio::test]
    async fn eviction_drops_expired_state() {
        use crate::state::{ONLINE_TIMEOUT_SEC, SUPPORT_CODE_TTL_SEC, WebRtcRoom};
        use crate::util::{evict_state, now_epoch};

        let state = test_state();

        // Expired support code is dropped, fresh one is kept.
        state.store.insert_support_code("OLD", "dev", "hash", now_epoch() - 1.0);
        state
            .store
            .insert_support_code("OK", "dev", "hash", now_epoch() + SUPPORT_CODE_TTL_SEC);

        // Stale session (no activity within the online window) is pruned everywhere;
        // a freshly active session survives.
        state.sessions.lock().insert("stale".into(), "deviceA".into());
        state.session_tokens.lock().insert("stale".into(), "tok".into());
        state
            .session_activity
            .lock()
            .insert("stale".into(), now_epoch() - (ONLINE_TIMEOUT_SEC + 10.0));

        state.sessions.lock().insert("fresh".into(), "deviceB".into());
        state.session_tokens.lock().insert("fresh".into(), "tok".into());
        state.session_activity.lock().insert("fresh".into(), now_epoch());

        // Idle WebRTC room (never written to) is collected.
        state
            .webrtc_signals
            .lock()
            .insert("room".into(), WebRtcRoom { last_activity: 0.0, ..Default::default() });

        // Empty rate-limit bucket is pruned.
        state.rate_hits.lock().insert("ip".into(), Vec::new());

        evict_state(&state);

        assert!(!state.store.support_code_exists("OLD"));
        assert!(state.store.support_code_exists("OK"));
        assert!(!state.sessions.lock().contains_key("stale"));
        assert!(state.sessions.lock().contains_key("fresh"));
        assert!(!state.session_tokens.lock().contains_key("stale"));
        assert!(state.webrtc_signals.lock().get("room").is_none());
    }

    #[tokio::test]
    async fn session_history_requires_auth_and_logs_connects() {
        let state = test_state();
        let app = build_router(state.clone(), false);

        // No auth -> 401.
        let req = Request::builder()
            .method("GET")
            .uri("/v1/sessions/history")
            .body(Body::empty())
            .expect("request");
        assert_eq!(
            app.clone().oneshot(req).await.expect("oneshot").status(),
            StatusCode::UNAUTHORIZED
        );

        let json = register_json(
            app.clone(),
            r#"{"name":"hist","platform":"macos"}"#,
            "/v1/devices/register",
        )
        .await;
        let device_id = json["deviceId"].as_str().expect("deviceId").to_string();
        let password = json["password"].as_str().expect("password").to_string();
        let token = json["token"].as_str().expect("token").to_string();

        let hb = Request::builder()
            .method("POST")
            .uri("/v1/devices/heartbeat")
            .header("content-type", "application/json")
            .body(Body::from(format!(
                r#"{{"deviceId":"{device_id}","token":"{token}"}}"#
            )))
            .expect("request");
        assert_eq!(
            app.clone().oneshot(hb).await.expect("oneshot").status(),
            StatusCode::OK
        );

        // Connect records a history row (viewer IP is hashed, never raw).
        let connect = Request::builder()
            .method("POST")
            .uri("/v1/devices/connect")
            .header("content-type", "application/json")
            .header("host", "relay.test:8080")
            .body(Body::from(format!(
                r#"{{"deviceId":"{device_id}","password":"{password}"}}"#
            )))
            .expect("request");
        assert_eq!(
            app.clone().oneshot(connect).await.expect("oneshot").status(),
            StatusCode::OK
        );

        let req = Request::builder()
            .method("GET")
            .uri(format!("/v1/sessions/history?deviceId={device_id}&token={token}"))
            .body(Body::empty())
            .expect("request");
        let resp = app.clone().oneshot(req).await.expect("oneshot");
        assert_eq!(resp.status(), StatusCode::OK);
        let body = resp.into_body().collect().await.expect("body").to_bytes();
        let json: Value = serde_json::from_slice(&body).expect("json");
        let sessions = json["sessions"].as_array().expect("sessions array");
        assert_eq!(sessions.len(), 1);
        assert_eq!(sessions[0]["deviceId"].as_str(), Some(device_id.as_str()));
        let ip_hash = sessions[0]["viewerIpHash"].as_str().expect("viewerIpHash");
        assert!(!ip_hash.is_empty());
        assert!(!ip_hash.contains('.'), "raw IP must not leak into history");
        assert_eq!(sessions[0]["active"].as_bool(), Some(true));
        assert!(sessions[0]["durationSec"].as_f64().is_some_and(|d| d >= 0.0));
    }

    #[tokio::test]
    async fn rest_api_devices_session_create_and_status() {
        let state = test_state();
        let app = build_router(state.clone(), false);

        // Automation endpoints are auth-gated.
        let req = Request::builder()
            .method("GET")
            .uri("/v1/api/devices")
            .body(Body::empty())
            .expect("request");
        assert_eq!(
            app.clone().oneshot(req).await.expect("oneshot").status(),
            StatusCode::UNAUTHORIZED
        );

        let json = register_json(
            app.clone(),
            r#"{"name":"api","platform":"linux"}"#,
            "/v1/devices/register",
        )
        .await;
        let device_id = json["deviceId"].as_str().expect("deviceId").to_string();
        let token = json["token"].as_str().expect("token").to_string();

        let hb = Request::builder()
            .method("POST")
            .uri("/v1/devices/heartbeat")
            .header("content-type", "application/json")
            .body(Body::from(format!(
                r#"{{"deviceId":"{device_id}","token":"{token}"}}"#
            )))
            .expect("request");
        assert_eq!(
            app.clone().oneshot(hb).await.expect("oneshot").status(),
            StatusCode::OK
        );

        // Authed list returns the registered device.
        let req = Request::builder()
            .method("GET")
            .uri(format!("/v1/api/devices?deviceId={device_id}&token={token}"))
            .body(Body::empty())
            .expect("request");
        let resp = app.clone().oneshot(req).await.expect("oneshot");
        assert_eq!(resp.status(), StatusCode::OK);
        let body = resp.into_body().collect().await.expect("body").to_bytes();
        let json: Value = serde_json::from_slice(&body).expect("json");
        let devices = json["devices"].as_array().expect("devices");
        assert!(devices.iter().any(|d| d["id"].as_str() == Some(device_id.as_str())));

        // Wrong bearer token -> 401.
        let req = Request::builder()
            .method("POST")
            .uri("/v1/api/sessions/create")
            .header("content-type", "application/json")
            .body(Body::from(format!(
                r#"{{"deviceId":"{device_id}","token":"wrong"}}"#
            )))
            .expect("request");
        assert_eq!(
            app.clone().oneshot(req).await.expect("oneshot").status(),
            StatusCode::UNAUTHORIZED
        );

        // Correct bearer token creates a session.
        let req = Request::builder()
            .method("POST")
            .uri("/v1/api/sessions/create")
            .header("content-type", "application/json")
            .header("host", "relay.test:8080")
            .body(Body::from(format!(
                r#"{{"deviceId":"{device_id}","token":"{token}"}}"#
            )))
            .expect("request");
        let resp = app.clone().oneshot(req).await.expect("oneshot");
        assert_eq!(resp.status(), StatusCode::OK);
        let body = resp.into_body().collect().await.expect("body").to_bytes();
        let json: Value = serde_json::from_slice(&body).expect("json");
        let session_id = json["sessionId"].as_str().expect("sessionId").to_string();
        assert!(json["token"].as_str().is_some_and(|t| !t.is_empty()));

        // Status reflects an active session.
        let req = Request::builder()
            .method("GET")
            .uri(format!(
                "/v1/api/sessions/{session_id}/status?deviceId={device_id}&token={token}"
            ))
            .body(Body::empty())
            .expect("request");
        let resp = app.clone().oneshot(req).await.expect("oneshot");
        assert_eq!(resp.status(), StatusCode::OK);
        let body = resp.into_body().collect().await.expect("body").to_bytes();
        let json: Value = serde_json::from_slice(&body).expect("json");
        assert_eq!(json["status"].as_str(), Some("active"));
        assert_eq!(json["active"].as_bool(), Some(true));
        assert_eq!(json["deviceId"].as_str(), Some(device_id.as_str()));
        assert!(json["durationSec"].as_f64().is_some_and(|d| d >= 0.0));

        // Unknown session -> 404.
        let req = Request::builder()
            .method("GET")
            .uri(format!(
                "/v1/api/sessions/nope/status?deviceId={device_id}&token={token}"
            ))
            .body(Body::empty())
            .expect("request");
        assert_eq!(
            app.oneshot(req).await.expect("oneshot").status(),
            StatusCode::NOT_FOUND
        );
    }

    #[tokio::test]
    async fn eviction_finalizes_session_history() {
        use crate::state::{ONLINE_TIMEOUT_SEC, SessionLogEntry};
        use crate::util::{evict_state, now_epoch};

        let state = test_state();
        state.store.insert_session_log(&SessionLogEntry {
            timestamp: now_epoch(),
            device_id: "dev".into(),
            viewer_ip_hash: "hash".into(),
            session_id: "stale".into(),
            transport: "WEBRTC".into(),
            started_at: now_epoch(),
            ended_at: None,
        });
        // Same id in the live registry but stale activity -> evicted.
        state.sessions.lock().insert("stale".into(), "dev".into());
        state
            .session_activity
            .lock()
            .insert("stale".into(), now_epoch() - (ONLINE_TIMEOUT_SEC + 10.0));

        evict_state(&state);

        let entry = state
            .store
            .find_session_log("stale")
            .expect("history entry retained");
        assert!(entry.ended_at.is_some(), "endedAt finalized on eviction");
    }

    #[test]
    fn base32_roundtrip_and_rejects_invalid() {
        use crate::auth::{base32_decode, base32_encode};
        let cases: &[&[u8]] = &[b"", b"x", b"ab", b"abc", b"12345678901234567890", &[0xff; 20]];
        for bytes in cases {
            let encoded = base32_encode(bytes);
            let decoded = base32_decode(&encoded).expect("round-trip decode");
            assert_eq!(decoded.as_slice(), *bytes, "round-trip for {encoded}");
        }
        // Case-insensitive and padding-tolerant.
        assert_eq!(
            base32_decode("mfrgg===").as_deref(),
            base32_decode("MFRGG").as_deref()
        );
        // Non-alphabet characters are rejected.
        assert!(base32_decode("0189!").is_none());
    }

    #[test]
    fn totp_matches_rfc6238_vectors_and_verifies() {
        use crate::auth::{base32_encode, totp_code, verify_totp};
        // RFC 6238 §B SHA-1 seed.
        let secret = base32_encode(b"12345678901234567890");
        // (time, 6-digit code) — published SHA-1 vectors truncated to 6 digits.
        let cases = [
            (59u64, "287082"),
            (1_111_111_109, "081804"),
            (1_111_111_111, "050471"),
            (1_234_567_890, "005924"),
            (2_000_000_000, "279037"),
            (20_000_000_000, "353130"),
        ];
        for (time, expected) in cases {
            let code = totp_code(&secret, time).expect("code computed");
            assert_eq!(code, expected, "RFC 6238 vector at t={time}");
            assert!(verify_totp(&secret, expected, time), "verify own code at t={time}");
            // None of the published vectors equals "000000", so it is always wrong.
            assert!(!verify_totp(&secret, "000000", time), "wrong code rejected at t={time}");
        }
    }

    #[test]
    fn totp_generation_and_verification_roundtrip() {
        use crate::auth::{generate_totp_secret, totp_code, totp_provisioning_url, verify_totp};
        use crate::util::now_epoch;

        let secret = generate_totp_secret();
        // 20 random bytes -> 32 unpadded base32 chars over A–Z, 2–7.
        assert_eq!(secret.len(), 32, "20-byte secret encodes to 32 base32 chars");
        assert!(secret
            .bytes()
            .all(|b| b.is_ascii_uppercase() || (b'2'..=b'7').contains(&b)));

        let now = now_epoch() as u64;
        let code = totp_code(&secret, now).expect("code");
        assert_eq!(code.len(), 6);
        assert!(code.chars().all(|c| c.is_ascii_digit()));

        // Correct code verifies; a one-off-perturbed code does not.
        assert!(verify_totp(&secret, &code, now));
        let wrong = format!("{:0>6}", (code.parse::<u32>().unwrap_or(0) + 7) % 1_000_000);
        assert_ne!(wrong, code);
        assert!(!verify_totp(&secret, &wrong, now));

        // Provisioning URL is otpauth-formatted and carries the secret + params.
        let url = totp_provisioning_url(&secret, "LuminaFlex", "my-host");
        assert!(url.starts_with("otpauth://totp/LuminaFlex%3Amy-host?"));
        assert!(url.contains(&format!("secret={secret}")));
        assert!(url.contains("digits=6") && url.contains("period=30") && url.contains("algorithm=SHA1"));
    }

    #[tokio::test]
    async fn connect_device_requires_valid_totp_when_2fa_enabled() {
        use crate::auth::totp_code;
        use crate::util::now_epoch;

        let state = test_state();
        let app = build_router(state.clone(), false);

        // Register + heartbeat so the device is online.
        let json = register_json(
            app.clone(),
            r#"{"name":"2fa-host","platform":"macos"}"#,
            "/v1/devices/register",
        )
        .await;
        let device_id = json["deviceId"].as_str().expect("deviceId").to_string();
        let password = json["password"].as_str().expect("password").to_string();
        let token = json["token"].as_str().expect("token").to_string();

        let hb = Request::builder()
            .method("POST")
            .uri("/v1/devices/heartbeat")
            .header("content-type", "application/json")
            .body(Body::from(format!(
                r#"{{"deviceId":"{device_id}","token":"{token}"}}"#
            )))
            .expect("request");
        assert_eq!(
            app.clone().oneshot(hb).await.expect("oneshot").status(),
            StatusCode::OK
        );

        // Enable 2FA — returns a fresh secret + otpauth URL.
        let req = Request::builder()
            .method("POST")
            .uri(format!("/v1/devices/{device_id}/2fa/enable"))
            .header("content-type", "application/json")
            .body(Body::from(format!(r#"{{"token":"{token}"}}"#)))
            .expect("request");
        let resp = app.clone().oneshot(req).await.expect("oneshot");
        assert_eq!(resp.status(), StatusCode::OK);
        let body = resp.into_body().collect().await.expect("body").to_bytes();
        let json: Value = serde_json::from_slice(&body).expect("json");
        let secret = json["secret"].as_str().expect("secret").to_string();
        assert!(!secret.is_empty());
        assert!(json["otpauthUrl"]
            .as_str()
            .is_some_and(|u| u.starts_with("otpauth://")));

        // The secret is persisted on the device record (presence => enforced).
        assert_eq!(
            state.store.get_device(&device_id).unwrap().totp_secret.as_deref(),
            Some(secret.as_str())
        );

        // Derive a guaranteed-correct and a guaranteed-wrong code now.
        let real_code = totp_code(&secret, now_epoch() as u64).expect("totp");
        let wrong_code = format!("{:0>6}", (real_code.parse::<u32>().unwrap_or(0) + 7) % 1_000_000);
        assert_ne!(wrong_code, real_code);

        let connect = "/v1/devices/connect";

        // 1) No totpCode at all -> 401.
        let req = Request::builder()
            .method("POST")
            .uri(connect)
            .header("content-type", "application/json")
            .body(Body::from(format!(
                r#"{{"deviceId":"{device_id}","password":"{password}"}}"#
            )))
            .expect("request");
        assert_eq!(
            app.clone().oneshot(req).await.expect("oneshot").status(),
            StatusCode::UNAUTHORIZED
        );

        // 2) Wrong code -> 401.
        let req = Request::builder()
            .method("POST")
            .uri(connect)
            .header("content-type", "application/json")
            .body(Body::from(format!(
                r#"{{"deviceId":"{device_id}","password":"{password}","totpCode":"{wrong_code}"}}"#
            )))
            .expect("request");
        assert_eq!(
            app.clone().oneshot(req).await.expect("oneshot").status(),
            StatusCode::UNAUTHORIZED
        );

        // 3) Correct code -> 200 with a session.
        let req = Request::builder()
            .method("POST")
            .uri(connect)
            .header("content-type", "application/json")
            .body(Body::from(format!(
                r#"{{"deviceId":"{device_id}","password":"{password}","totpCode":"{real_code}"}}"#
            )))
            .expect("request");
        let resp = app.clone().oneshot(req).await.expect("oneshot");
        assert_eq!(resp.status(), StatusCode::OK);
        let body = resp.into_body().collect().await.expect("body").to_bytes();
        let json: Value = serde_json::from_slice(&body).expect("json");
        assert!(json["sessionId"].as_str().is_some());

        // 4) Disable 2FA; connect without a code now succeeds again.
        let req = Request::builder()
            .method("POST")
            .uri(format!("/v1/devices/{device_id}/2fa/disable"))
            .header("content-type", "application/json")
            .body(Body::from(format!(r#"{{"token":"{token}"}}"#)))
            .expect("request");
        assert_eq!(
            app.clone().oneshot(req).await.expect("oneshot").status(),
            StatusCode::OK
        );
        assert!(state
            .store
            .get_device(&device_id)
            .unwrap()
            .totp_secret
            .is_none());

        let req = Request::builder()
            .method("POST")
            .uri(connect)
            .header("content-type", "application/json")
            .body(Body::from(format!(
                r#"{{"deviceId":"{device_id}","password":"{password}"}}"#
            )))
            .expect("request");
        assert_eq!(app.oneshot(req).await.expect("oneshot").status(), StatusCode::OK);
    }

    #[tokio::test]
    async fn two_fa_endpoints_require_owner_token() {
        let state = test_state();
        let app = build_router(state.clone(), false);
        let json = register_json(
            app.clone(),
            r#"{"name":"gate","platform":"linux"}"#,
            "/v1/devices/register",
        )
        .await;
        let device_id = json["deviceId"].as_str().expect("deviceId").to_string();

        // Unknown device -> 404 (no token leak).
        let req = Request::builder()
            .method("POST")
            .uri("/v1/devices/000000000/2fa/enable")
            .header("content-type", "application/json")
            .body(Body::from(r#"{"token":"x"}"#))
            .expect("request");
        assert_eq!(
            app.clone().oneshot(req).await.expect("oneshot").status(),
            StatusCode::NOT_FOUND
        );

        // Wrong token on enable -> 401, and no secret is stored.
        let req = Request::builder()
            .method("POST")
            .uri(format!("/v1/devices/{device_id}/2fa/enable"))
            .header("content-type", "application/json")
            .body(Body::from(r#"{"token":"not-the-token"}"#))
            .expect("request");
        assert_eq!(
            app.clone().oneshot(req).await.expect("oneshot").status(),
            StatusCode::UNAUTHORIZED
        );
        assert!(state
            .store
            .get_device(&device_id)
            .unwrap()
            .totp_secret
            .is_none());

        // Wrong token on disable -> 401.
        let req = Request::builder()
            .method("POST")
            .uri(format!("/v1/devices/{device_id}/2fa/disable"))
            .header("content-type", "application/json")
            .body(Body::from(r#"{"token":"nope"}"#))
            .expect("request");
        assert_eq!(
            app.oneshot(req).await.expect("oneshot").status(),
            StatusCode::UNAUTHORIZED
        );
    }
}
