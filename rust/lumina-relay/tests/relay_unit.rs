//! Relay unit tests.
//!
//! Moved out of `src/main.rs` so the binary stays thin. These exercise the
//! relay's HTTP surface end-to-end via the in-process `axum` router (built with
//! [`lumina_relay::routes::build_router`] over an in-memory SQLite store), plus
//! a few direct checks of the eviction/state helpers.

use axum::body::Body;
use axum::http::{Request, StatusCode};
use http_body_util::BodyExt;
use serde_json::Value;
use tower::ServiceExt;

use lumina_relay::auth::{hash_password, verify_password};
use lumina_relay::routes::{build_router, test_state};
use lumina_relay::state::AppState;
use lumina_relay::util::{hydrate_open_sessions, now_epoch, split_ice_urls};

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
    let register_body = register_response
        .into_body()
        .collect()
        .await
        .expect("body")
        .to_bytes();
    let register_json: Value = serde_json::from_slice(&register_body).expect("json");
    let device_id = register_json["deviceId"]
        .as_str()
        .expect("deviceId")
        .to_string();
    let password = register_json["password"]
        .as_str()
        .expect("password")
        .to_string();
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
    let connect_body = connect_response
        .into_body()
        .collect()
        .await
        .expect("body")
        .to_bytes();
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
        .uri(format!("/v1/devices/pending?deviceId={device_id}"))
        .header("authorization", format!("Bearer {token}"))
        .header("host", "relay.test:8080")
        .body(Body::empty())
        .expect("request");
    let pending_response = app.clone().oneshot(pending).await.expect("oneshot");
    assert_eq!(pending_response.status(), StatusCode::OK);
    let pending_body = pending_response
        .into_body()
        .collect()
        .await
        .expect("body")
        .to_bytes();
    let pending_json: Value = serde_json::from_slice(&pending_body).expect("json");
    assert_eq!(
        pending_json["relayEndpoint"].as_str(),
        Some("http://relay.test:8080")
    );
    assert!(pending_json["iceServers"].as_array().is_some());
}

#[tokio::test]
async fn connect_with_rotate_password_returns_new_and_invalidates_old() {
    use lumina_relay::auth::verify_password;

    let state = test_state();
    let app = build_router(state.clone(), false);

    // Register + heartbeat so the device reads as online.
    let register = Request::builder()
        .method("POST")
        .uri("/v1/devices/register")
        .header("content-type", "application/json")
        .body(Body::from(r#"{"name":"rot-host","platform":"macos"}"#))
        .expect("request");
    let register_response = app.clone().oneshot(register).await.expect("oneshot");
    assert_eq!(register_response.status(), StatusCode::OK);
    let register_body = register_response
        .into_body()
        .collect()
        .await
        .expect("body")
        .to_bytes();
    let register_json: Value = serde_json::from_slice(&register_body).expect("json");
    let device_id = register_json["deviceId"]
        .as_str()
        .expect("deviceId")
        .to_string();
    let old_password = register_json["password"]
        .as_str()
        .expect("password")
        .to_string();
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
        app.clone()
            .oneshot(heartbeat)
            .await
            .expect("oneshot")
            .status(),
        StatusCode::OK
    );

    // Connect with rotation (owner token required): a fresh plaintext
    // password comes back in the body.
    let connect = Request::builder()
        .method("POST")
        .uri("/v1/devices/connect?rotate_password=true")
        .header("content-type", "application/json")
        .header("host", "relay.test:8080")
        .header("authorization", format!("Bearer {token}"))
        .body(Body::from(format!(
            r#"{{"deviceId":"{device_id}","password":"{old_password}"}}"#
        )))
        .expect("request");
    let connect_response = app.clone().oneshot(connect).await.expect("oneshot");
    assert_eq!(connect_response.status(), StatusCode::OK);
    let connect_body = connect_response
        .into_body()
        .collect()
        .await
        .expect("body")
        .to_bytes();
    let connect_json: Value = serde_json::from_slice(&connect_body).expect("json");
    let new_password = connect_json["newPassword"]
        .as_str()
        .expect("newPassword returned")
        .to_string();
    assert!(!new_password.is_empty());
    assert_ne!(new_password, old_password);

    // The store now verifies the new password and rejects the old one.
    let device = state
        .store
        .get_device(&device_id)
        .unwrap()
        .expect("device present");
    assert!(verify_password(&new_password, &device.password_hash));
    assert!(!verify_password(&old_password, &device.password_hash));

    // The old password can no longer open a session (password gate fails first).
    let stale = Request::builder()
        .method("POST")
        .uri("/v1/devices/connect")
        .header("content-type", "application/json")
        .body(Body::from(format!(
            r#"{{"deviceId":"{device_id}","password":"{old_password}"}}"#
        )))
        .expect("request");
    assert_eq!(
        app.clone().oneshot(stale).await.expect("oneshot").status(),
        StatusCode::UNAUTHORIZED
    );

    // The new password opens a session and, without ?rotate_password, the body
    // omits newPassword entirely.
    // The rotation + scrypt hashing above can take longer than the 90s
    // ONLINE_TIMEOUT_SEC window on a loaded machine; re-heartbeat so the
    // device still reads as online for the final connect.
    let refresh_heartbeat = Request::builder()
        .method("POST")
        .uri("/v1/devices/heartbeat")
        .header("content-type", "application/json")
        .body(Body::from(format!(
            r#"{{"deviceId":"{device_id}","token":"{token}"}}"#
        )))
        .expect("request");
    assert_eq!(
        app.clone()
            .oneshot(refresh_heartbeat)
            .await
            .expect("oneshot")
            .status(),
        StatusCode::OK
    );
    let refreshed = Request::builder()
        .method("POST")
        .uri("/v1/devices/connect")
        .header("content-type", "application/json")
        .body(Body::from(format!(
            r#"{{"deviceId":"{device_id}","password":"{new_password}"}}"#
        )))
        .expect("request");
    let refreshed_response = app.clone().oneshot(refreshed).await.expect("oneshot");
    assert_eq!(refreshed_response.status(), StatusCode::OK);
    let refreshed_body = refreshed_response
        .into_body()
        .collect()
        .await
        .expect("body")
        .to_bytes();
    let refreshed_json: Value = serde_json::from_slice(&refreshed_body).expect("json");
    assert!(refreshed_json.get("newPassword").is_none());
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
    let register_body = register_response
        .into_body()
        .collect()
        .await
        .expect("body")
        .to_bytes();
    let register_json: Value = serde_json::from_slice(&register_body).expect("json");
    let device_id = register_json["deviceId"]
        .as_str()
        .expect("deviceId")
        .to_string();
    let password = register_json["password"]
        .as_str()
        .expect("password")
        .to_string();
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
    let connect_body = connect_response
        .into_body()
        .collect()
        .await
        .expect("body")
        .to_bytes();
    let connect_json: Value = serde_json::from_slice(&connect_body).expect("json");
    assert_eq!(connect_json["agreedTransport"].as_str(), Some("MOQ"));

    let pending = Request::builder()
        .method("GET")
        .uri(format!("/v1/devices/pending?deviceId={device_id}"))
        .header("authorization", format!("Bearer {token}"))
        .header("host", "relay.test:8080")
        .body(Body::empty())
        .expect("request");
    let pending_response = app.oneshot(pending).await.expect("oneshot");
    assert_eq!(pending_response.status(), StatusCode::OK);
    let pending_body = pending_response
        .into_body()
        .collect()
        .await
        .expect("body")
        .to_bytes();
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
    let register_body = register_response
        .into_body()
        .collect()
        .await
        .expect("body")
        .to_bytes();
    let register_json: Value = serde_json::from_slice(&register_body).expect("json");
    let device_id = register_json["deviceId"]
        .as_str()
        .expect("deviceId")
        .to_string();
    let password = register_json["password"]
        .as_str()
        .expect("password")
        .to_string();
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
        app.clone()
            .oneshot(heartbeat)
            .await
            .expect("oneshot")
            .status(),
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
        .uri(format!("/v1/devices/pending?deviceId={device_id}&all=true"))
        .header("authorization", format!("Bearer {token}"))
        .header("host", "relay.test:8080")
        .body(Body::empty())
        .expect("request");
    let pending_response = app.clone().oneshot(pending).await.expect("oneshot");
    assert_eq!(pending_response.status(), StatusCode::OK);
    let pending_body = pending_response
        .into_body()
        .collect()
        .await
        .expect("body")
        .to_bytes();
    let pending_json: Value = serde_json::from_slice(&pending_body).expect("json");
    let sessions = pending_json["sessions"].as_array().expect("sessions array");
    assert_eq!(sessions.len(), 2, "both concurrent sessions are returned");
    let mut ids = std::collections::HashSet::new();
    for entry in sessions {
        assert!(entry["sessionId"].as_str().is_some());
        assert!(entry["sessionToken"].as_str().is_some());
        assert_eq!(
            entry["relayEndpoint"].as_str(),
            Some("http://relay.test:8080")
        );
        assert!(entry["iceServers"].as_array().is_some());
        ids.insert(entry["sessionId"].as_str().unwrap().to_string());
    }
    assert_eq!(ids.len(), 2, "session ids are distinct");

    // Backward compatibility: without all=true the single-session shape is
    // returned (a bare object, not wrapped in "sessions").
    let single = Request::builder()
        .method("GET")
        .uri(format!("/v1/devices/pending?deviceId={device_id}"))
        .header("authorization", format!("Bearer {token}"))
        .header("host", "relay.test:8080")
        .body(Body::empty())
        .expect("request");
    let single_response = app.oneshot(single).await.expect("oneshot");
    assert_eq!(single_response.status(), StatusCode::OK);
    let single_body = single_response
        .into_body()
        .collect()
        .await
        .expect("body")
        .to_bytes();
    let single_json: Value = serde_json::from_slice(&single_body).expect("json");
    assert!(single_json["sessionId"].as_str().is_some());
    assert!(
        single_json.get("sessions").is_none(),
        "no wrapping without all=true"
    );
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

fn seed_signaling_session(state: &AppState, id: &str, viewer: &str, host: &str) {
    state
        .store
        .insert_session(id, "test-host", viewer, "WEBRTC", now_epoch())
        .unwrap();
    assert_eq!(
        state
            .store
            .ensure_session_host_token(id, host)
            .unwrap()
            .as_deref(),
        Some(host),
    );
    assert_eq!(hydrate_open_sessions(state).unwrap(), 1);
}

#[tokio::test]
async fn webrtc_signal_requires_session_token() {
    let state = test_state();
    seed_signaling_session(&state, "sess_1", "tok_1", "tok_1_host");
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
    assert!(
        stored.starts_with("scrypt$"),
        "hash must use scrypt prefix: {stored}"
    );
    assert!(
        !stored.contains(plain),
        "hash must not embed plaintext password"
    );
    assert!(verify_password(plain, &stored));
    assert!(!verify_password("wrong", &stored));
}

#[test]
fn verify_rejects_plain_prefix_and_bare_plaintext() {
    assert!(!verify_password("secret", "plain$secret"));
    assert!(!verify_password("secret", "secret"));
    assert!(!verify_password("secret", ""));
}

#[tokio::test]
async fn legacy_create_session_is_retired() {
    let state = test_state();
    let app = build_router(state, false);
    let req = Request::builder()
        .method("POST")
        .uri("/v1/sessions")
        .header("content-type", "application/json")
        .body(Body::from(r#"{"hostId":"anything"}"#))
        .expect("request");
    let resp = app.oneshot(req).await.expect("oneshot");
    assert_eq!(resp.status(), StatusCode::GONE);
    let body = resp.into_body().collect().await.expect("body").to_bytes();
    let json: Value = serde_json::from_slice(&body).unwrap_or(Value::Null);
    assert!(json.get("token").is_none(), "must not mint token: {json}");
}

#[tokio::test]
async fn unauthenticated_get_session_does_not_leak_token() {
    let state = test_state();
    let app = build_router(state.clone(), false);

    let register = Request::builder()
        .method("POST")
        .uri("/v1/devices/register")
        .header("content-type", "application/json")
        .body(Body::from(r#"{"name":"leak-host","platform":"linux"}"#))
        .expect("request");
    let register_response = app.clone().oneshot(register).await.expect("oneshot");
    assert_eq!(register_response.status(), StatusCode::OK);
    let register_body = register_response
        .into_body()
        .collect()
        .await
        .expect("body")
        .to_bytes();
    let register_json: Value = serde_json::from_slice(&register_body).expect("json");
    let device_id = register_json["deviceId"].as_str().unwrap().to_string();
    let password = register_json["password"].as_str().unwrap().to_string();
    let device_token = register_json["token"].as_str().unwrap().to_string();

    let heartbeat = Request::builder()
        .method("POST")
        .uri("/v1/devices/heartbeat")
        .header("content-type", "application/json")
        .body(Body::from(format!(
            r#"{{"deviceId":"{device_id}","token":"{device_token}"}}"#
        )))
        .expect("request");
    assert_eq!(
        app.clone()
            .oneshot(heartbeat)
            .await
            .expect("oneshot")
            .status(),
        StatusCode::OK
    );

    let connect = Request::builder()
        .method("POST")
        .uri("/v1/devices/connect")
        .header("content-type", "application/json")
        .body(Body::from(format!(
            r#"{{"deviceId":"{device_id}","password":"{password}"}}"#
        )))
        .expect("request");
    let connect_response = app.clone().oneshot(connect).await.expect("oneshot");
    assert_eq!(connect_response.status(), StatusCode::OK);
    let connect_body = connect_response
        .into_body()
        .collect()
        .await
        .expect("body")
        .to_bytes();
    let connect_json: Value = serde_json::from_slice(&connect_body).expect("json");
    let session_id = connect_json["sessionId"].as_str().unwrap().to_string();
    let session_token = connect_json["token"].as_str().unwrap().to_string();

    let leak = Request::builder()
        .method("GET")
        .uri(format!("/v1/sessions/{session_id}"))
        .body(Body::empty())
        .expect("request");
    let leak_resp = app.clone().oneshot(leak).await.expect("oneshot");
    assert_eq!(leak_resp.status(), StatusCode::UNAUTHORIZED);
    let leak_body = leak_resp
        .into_body()
        .collect()
        .await
        .expect("body")
        .to_bytes();
    let leak_text = String::from_utf8_lossy(&leak_body);
    assert!(
        !leak_text.contains(&session_token),
        "unauth GET must not leak session token: {leak_text}"
    );

    // Authenticated metadata fetch still works and still omits the token.
    let ok = Request::builder()
        .method("GET")
        .uri(format!("/v1/sessions/{session_id}"))
        .header("authorization", format!("Bearer {session_token}"))
        .body(Body::empty())
        .expect("request");
    let ok_resp = app.oneshot(ok).await.expect("oneshot");
    assert_eq!(ok_resp.status(), StatusCode::OK);
    let ok_body = ok_resp
        .into_body()
        .collect()
        .await
        .expect("body")
        .to_bytes();
    let ok_json: Value = serde_json::from_slice(&ok_body).expect("json");
    assert!(
        ok_json.get("token").is_none(),
        "metadata must omit token: {ok_json}"
    );
    assert_eq!(ok_json["active"], true);
}

#[tokio::test]
async fn unauthenticated_hosts_register_does_not_clobber_device() {
    let state = test_state();
    let app = build_router(state.clone(), false);

    let register = Request::builder()
        .method("POST")
        .uri("/v1/devices/register")
        .header("content-type", "application/json")
        .body(Body::from(r#"{"name":"clobber-host","platform":"linux"}"#))
        .expect("request");
    let register_response = app.clone().oneshot(register).await.expect("oneshot");
    assert_eq!(register_response.status(), StatusCode::OK);
    let register_body = register_response
        .into_body()
        .collect()
        .await
        .expect("body")
        .to_bytes();
    let register_json: Value = serde_json::from_slice(&register_body).expect("json");
    let device_id = register_json["deviceId"].as_str().unwrap().to_string();
    let password = register_json["password"].as_str().unwrap().to_string();

    let clobber = Request::builder()
        .method("POST")
        .uri("/v1/hosts/register")
        .header("content-type", "application/json")
        .body(Body::from(format!(r#"{{"hostId":"{device_id}"}}"#)))
        .expect("request");
    let clobber_resp = app.clone().oneshot(clobber).await.expect("oneshot");
    // Production: hosts/register is gone — no unauthenticated mint/clobber path.
    assert_eq!(clobber_resp.status(), StatusCode::GONE);

    let device = state
        .store
        .get_device(&device_id)
        .unwrap()
        .expect("device present");
    assert!(
        verify_password(&password, &device.password_hash),
        "password hash must survive retired hosts/register route"
    );
    assert!(!device.password_hash.is_empty());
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
    let json = register_json(
        app.clone(),
        r#"{"name":"alice","platform":"macos"}"#,
        "/v1/devices/register",
    )
    .await;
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
        let dev = state
            .store
            .get_device(&device_id)
            .unwrap()
            .expect("device present");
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
        let dev = state
            .store
            .get_device(&device_id)
            .unwrap()
            .expect("device present");
        assert_eq!(dev.name, "alice2");
        assert_eq!(dev.platform, "ios");
        assert_eq!(dev.host_cert_b64.as_deref(), Some("CERT"));
    }
}

#[tokio::test]
async fn rejected_sso_registration_does_not_create_a_device() {
    let state = test_state();
    let app = build_router(state.clone(), false);
    let request = Request::builder()
        .method("POST")
        .uri("/v1/devices/register")
        .header("content-type", "application/json")
        .body(Body::from(
            r#"{"name":"managed-host","platform":"linux","oidcToken":"unverified"}"#,
        ))
        .expect("request");

    let response = app.oneshot(request).await.expect("oneshot");

    assert_eq!(response.status(), StatusCode::BAD_REQUEST);
    assert!(
        state.store.list_devices().unwrap().is_empty(),
        "authentication failure must happen before durable registration"
    );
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
    let json = register_json(
        app.clone(),
        r#"{"name":"owner","platform":"macos"}"#,
        "/v1/devices/register",
    )
    .await;
    let device_id = json["deviceId"].as_str().expect("deviceId").to_string();
    let token = json["token"].as_str().expect("token").to_string();

    // A bogus token must still be 401.
    let req = Request::builder()
        .method("GET")
        .uri(format!("/v1/devices?deviceId={device_id}"))
        .header("authorization", "Bearer wrong")
        .body(Body::empty())
        .expect("request");
    let resp = app.clone().oneshot(req).await.expect("oneshot");
    assert_eq!(resp.status(), StatusCode::UNAUTHORIZED);

    // The correct device token authorizes and scopes to the caller's device.
    let req = Request::builder()
        .method("GET")
        .uri(format!("/v1/devices?deviceId={device_id}"))
        .header("authorization", format!("Bearer {token}"))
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
    use lumina_relay::util::client_ip;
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
    use lumina_relay::util::{ip_trusted_by, parse_trusted_proxies};
    use std::net::{IpAddr, Ipv4Addr};

    let entries = parse_trusted_proxies("10.0.0.0/24, 192.168.1.1, 2001:db8::/32");
    assert!(ip_trusted_by(
        IpAddr::V4(Ipv4Addr::new(10, 0, 0, 255)),
        &entries
    ));
    assert!(ip_trusted_by(
        IpAddr::V4(Ipv4Addr::new(192, 168, 1, 1)),
        &entries
    ));
    assert!(ip_trusted_by(
        "2001:db8::1".parse::<IpAddr>().unwrap(),
        &entries
    ));
    // Outside the CIDR / not exact -> not trusted.
    assert!(!ip_trusted_by(
        IpAddr::V4(Ipv4Addr::new(10, 0, 1, 1)),
        &entries
    ));
    assert!(!ip_trusted_by(
        IpAddr::V4(Ipv4Addr::new(192, 168, 1, 2)),
        &entries
    ));
    assert!(!ip_trusted_by(
        "8.8.8.8".parse::<IpAddr>().unwrap(),
        &entries
    ));
    // Garbage entries are skipped, valid ones kept.
    let clean = parse_trusted_proxies("not-an-ip, , 1.2.3.4");
    assert_eq!(clean.len(), 1);
}

#[tokio::test]
async fn eviction_drops_expired_state() {
    use lumina_relay::state::{ONLINE_TIMEOUT_SEC, SUPPORT_CODE_TTL_SEC, WebRtcRoom};
    use lumina_relay::util::{evict_state, now_epoch};

    let state = test_state();

    // Expired support code is dropped, fresh one is kept.
    state
        .store
        .insert_support_code("OLD", "dev", "hash", now_epoch() - 1.0)
        .unwrap();
    state
        .store
        .insert_support_code("OK", "dev", "hash", now_epoch() + SUPPORT_CODE_TTL_SEC)
        .unwrap();

    // Stale session (no activity within the online window) is pruned everywhere;
    // a freshly active session survives.
    state
        .ephemeral
        .write()
        .sessions
        .insert("stale".into(), "deviceA".into());
    state
        .ephemeral
        .write()
        .session_tokens
        .insert("stale".into(), "tok".into());
    state
        .ephemeral
        .write()
        .session_activity
        .insert("stale".into(), now_epoch() - (ONLINE_TIMEOUT_SEC + 10.0));

    state
        .ephemeral
        .write()
        .sessions
        .insert("fresh".into(), "deviceB".into());
    state
        .ephemeral
        .write()
        .session_tokens
        .insert("fresh".into(), "tok".into());
    state
        .ephemeral
        .write()
        .session_activity
        .insert("fresh".into(), now_epoch());

    // Idle WebRTC room (never written to) is collected.
    state.ephemeral.write().webrtc_signals.insert(
        "room".into(),
        WebRtcRoom {
            last_activity: 0.0,
            ..Default::default()
        },
    );

    evict_state(&state);

    assert!(!state.store.support_code_exists("OLD").unwrap());
    assert!(state.store.support_code_exists("OK").unwrap());
    assert!(!state.ephemeral.read().sessions.contains_key("stale"));
    assert!(state.ephemeral.read().sessions.contains_key("fresh"));
    assert!(!state.ephemeral.read().session_tokens.contains_key("stale"));
    assert!(!state.ephemeral.read().webrtc_signals.contains_key("room"));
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
        app.clone()
            .oneshot(connect)
            .await
            .expect("oneshot")
            .status(),
        StatusCode::OK
    );

    let req = Request::builder()
        .method("GET")
        .uri(format!("/v1/sessions/history?deviceId={device_id}"))
        .header("authorization", format!("Bearer {token}"))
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
    assert!(
        sessions[0]["durationSec"]
            .as_f64()
            .is_some_and(|d| d >= 0.0)
    );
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
        .uri(format!("/v1/api/devices?deviceId={device_id}"))
        .header("authorization", format!("Bearer {token}"))
        .body(Body::empty())
        .expect("request");
    let resp = app.clone().oneshot(req).await.expect("oneshot");
    assert_eq!(resp.status(), StatusCode::OK);
    let body = resp.into_body().collect().await.expect("body").to_bytes();
    let json: Value = serde_json::from_slice(&body).expect("json");
    let devices = json["devices"].as_array().expect("devices");
    assert!(
        devices
            .iter()
            .any(|d| d["id"].as_str() == Some(device_id.as_str()))
    );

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
            "/v1/api/sessions/{session_id}/status?deviceId={device_id}"
        ))
        .header("authorization", format!("Bearer {token}"))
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
        .uri(format!("/v1/api/sessions/nope/status?deviceId={device_id}"))
        .header("authorization", format!("Bearer {token}"))
        .body(Body::empty())
        .expect("request");
    assert_eq!(
        app.oneshot(req).await.expect("oneshot").status(),
        StatusCode::NOT_FOUND
    );
}

#[tokio::test]
async fn eviction_finalizes_session_history() {
    use lumina_relay::state::{ONLINE_TIMEOUT_SEC, SessionLogEntry};
    use lumina_relay::util::{evict_state, now_epoch};

    let state = test_state();
    state
        .store
        .insert_session_log(&SessionLogEntry {
            timestamp: now_epoch(),
            device_id: "dev".into(),
            viewer_ip_hash: "hash".into(),
            session_id: "stale".into(),
            transport: "WEBRTC".into(),
            started_at: now_epoch(),
            ended_at: None,
            notes: String::new(),
            tags: Vec::new(),
        })
        .unwrap();
    // Same id in the live registry but stale activity -> evicted.
    state
        .ephemeral
        .write()
        .sessions
        .insert("stale".into(), "dev".into());
    state
        .ephemeral
        .write()
        .session_activity
        .insert("stale".into(), now_epoch() - (ONLINE_TIMEOUT_SEC + 10.0));

    evict_state(&state);

    let entry = state
        .store
        .find_session_log("stale")
        .unwrap()
        .expect("history entry retained");
    assert!(entry.ended_at.is_some(), "endedAt finalized on eviction");
}

#[test]
fn base32_roundtrip_and_rejects_invalid() {
    use lumina_relay::auth::{base32_decode, base32_encode};
    let cases: &[&[u8]] = &[
        b"",
        b"x",
        b"ab",
        b"abc",
        b"12345678901234567890",
        &[0xff; 20],
    ];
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
    use lumina_relay::auth::{base32_encode, totp_code, verify_totp};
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
        assert!(
            verify_totp(&secret, expected, time),
            "verify own code at t={time}"
        );
        // None of the published vectors equals "000000", so it is always wrong.
        assert!(
            !verify_totp(&secret, "000000", time),
            "wrong code rejected at t={time}"
        );
    }
}

#[test]
fn totp_generation_and_verification_roundtrip() {
    use lumina_relay::auth::{generate_totp_secret, totp_code, totp_provisioning_url, verify_totp};
    use lumina_relay::util::now_epoch;

    let secret = generate_totp_secret();
    // 20 random bytes -> 32 unpadded base32 chars over A–Z, 2–7.
    assert_eq!(
        secret.len(),
        32,
        "20-byte secret encodes to 32 base32 chars"
    );
    assert!(
        secret
            .bytes()
            .all(|b| b.is_ascii_uppercase() || (b'2'..=b'7').contains(&b))
    );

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
    let url = totp_provisioning_url(&secret, "Lumina", "my-host");
    assert!(url.starts_with("otpauth://totp/Lumina%3Amy-host?"));
    assert!(url.contains(&format!("secret={secret}")));
    assert!(
        url.contains("digits=6") && url.contains("period=30") && url.contains("algorithm=SHA1")
    );
}

#[tokio::test]
async fn connect_device_requires_valid_totp_when_2fa_enabled() {
    use lumina_relay::auth::totp_code;
    use lumina_relay::util::now_epoch;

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
    assert!(
        json["otpauthUrl"]
            .as_str()
            .is_some_and(|u| u.starts_with("otpauth://"))
    );

    // The secret is persisted on the device record (presence => enforced).
    assert_eq!(
        state
            .store
            .get_device(&device_id)
            .unwrap()
            .unwrap()
            .totp_secret
            .as_deref(),
        Some(secret.as_str())
    );

    // Derive a guaranteed-correct and a guaranteed-wrong code now.
    let real_code = totp_code(&secret, now_epoch() as u64).expect("totp");
    let wrong_code = format!(
        "{:0>6}",
        (real_code.parse::<u32>().unwrap_or(0) + 7) % 1_000_000
    );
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
    assert!(
        state
            .store
            .get_device(&device_id)
            .unwrap()
            .unwrap()
            .totp_secret
            .is_none()
    );

    let req = Request::builder()
        .method("POST")
        .uri(connect)
        .header("content-type", "application/json")
        .body(Body::from(format!(
            r#"{{"deviceId":"{device_id}","password":"{password}"}}"#
        )))
        .expect("request");
    assert_eq!(
        app.oneshot(req).await.expect("oneshot").status(),
        StatusCode::OK
    );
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
    assert!(
        state
            .store
            .get_device(&device_id)
            .unwrap()
            .unwrap()
            .totp_secret
            .is_none()
    );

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

#[tokio::test]
async fn session_notes_endpoint_persists_notes_and_tags() {
    let state = test_state();
    let app = build_router(state.clone(), false);

    let register = Request::builder()
        .method("POST")
        .uri("/v1/devices/register")
        .header("content-type", "application/json")
        .body(Body::from(r#"{"name":"notes-host","platform":"macos"}"#))
        .unwrap();
    let resp = app.clone().oneshot(register).await.unwrap();
    assert_eq!(resp.status(), StatusCode::OK);
    let body = resp.into_body().collect().await.unwrap().to_bytes();
    let json: Value = serde_json::from_slice(&body).unwrap();
    let device_id = json["deviceId"].as_str().unwrap().to_string();
    let token = json["token"].as_str().unwrap().to_string();
    let password = json["password"].as_str().unwrap().to_string();

    // Open a session so there is a history row to annotate.
    let connect = Request::builder()
        .method("POST")
        .uri("/v1/devices/connect")
        .header("content-type", "application/json")
        .header("host", "relay.test:8080")
        .body(Body::from(format!(
            r#"{{"deviceId":"{device_id}","password":"{password}"}}"#
        )))
        .unwrap();
    let resp = app.clone().oneshot(connect).await.unwrap();
    let body = resp.into_body().collect().await.unwrap().to_bytes();
    let json: Value = serde_json::from_slice(&body).unwrap();
    let session_id = json["sessionId"].as_str().unwrap().to_string();

    // PUT notes + tags.
    let put = Request::builder()
        .method("PUT")
        .uri(format!("/v1/sessions/{session_id}/notes"))
        .header("content-type", "application/json")
        .body(Body::from(format!(
            r#"{{"token":"{token}","notes":"important session","tags":["prod","urgent"]}}"#
        )))
        .unwrap();
    let resp = app.clone().oneshot(put).await.unwrap();
    assert_eq!(resp.status(), StatusCode::OK);
    let body = resp.into_body().collect().await.unwrap().to_bytes();
    let json: Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(json["notes"].as_str(), Some("important session"));
    assert_eq!(json["tags"].as_array().unwrap().len(), 2);

    // History reflects notes + tags on the row.
    let hist = Request::builder()
        .method("GET")
        .uri(format!("/v1/sessions/history?deviceId={device_id}"))
        .header("authorization", format!("Bearer {token}"))
        .body(Body::empty())
        .unwrap();
    let resp = app.clone().oneshot(hist).await.unwrap();
    assert_eq!(resp.status(), StatusCode::OK);
    let body = resp.into_body().collect().await.unwrap().to_bytes();
    let json: Value = serde_json::from_slice(&body).unwrap();
    let entry = &json["sessions"][0];
    assert_eq!(entry["notes"].as_str(), Some("important session"));
    assert_eq!(entry["tags"].as_array().unwrap().len(), 2);

    // PUT notes only leaves tags intact.
    let put = Request::builder()
        .method("PUT")
        .uri(format!("/v1/sessions/{session_id}/notes"))
        .header("content-type", "application/json")
        .body(Body::from(format!(
            r#"{{"token":"{token}","notes":"updated note"}}"#
        )))
        .unwrap();
    let resp = app.clone().oneshot(put).await.unwrap();
    assert_eq!(resp.status(), StatusCode::OK);
    let body = resp.into_body().collect().await.unwrap().to_bytes();
    let json: Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(json["notes"].as_str(), Some("updated note"));
    assert_eq!(json["tags"].as_array().unwrap().len(), 2);

    // Wrong owner token -> 401.
    let put = Request::builder()
        .method("PUT")
        .uri(format!("/v1/sessions/{session_id}/notes"))
        .header("content-type", "application/json")
        .body(Body::from(r#"{"token":"wrong","notes":"x"}"#))
        .unwrap();
    assert_eq!(
        app.oneshot(put).await.unwrap().status(),
        StatusCode::UNAUTHORIZED
    );
}

#[tokio::test]
async fn connection_queue_queues_and_promotes() {
    use lumina_relay::util::promote_queued_viewer;

    let state = test_state();
    let app = build_router(state.clone(), false);

    let register = Request::builder()
        .method("POST")
        .uri("/v1/devices/register")
        .header("content-type", "application/json")
        .body(Body::from(r#"{"name":"queue-host","platform":"macos"}"#))
        .unwrap();
    let resp = app.clone().oneshot(register).await.unwrap();
    let body = resp.into_body().collect().await.unwrap().to_bytes();
    let json: Value = serde_json::from_slice(&body).unwrap();
    let device_id = json["deviceId"].as_str().unwrap().to_string();
    let token = json["token"].as_str().unwrap().to_string();
    let password = json["password"].as_str().unwrap().to_string();

    // First viewer opens the active session.
    let connect = Request::builder()
        .method("POST")
        .uri("/v1/devices/connect")
        .header("content-type", "application/json")
        .header("host", "relay.test:8080")
        .body(Body::from(format!(
            r#"{{"deviceId":"{device_id}","password":"{password}"}}"#
        )))
        .unwrap();
    assert_eq!(
        app.clone().oneshot(connect).await.unwrap().status(),
        StatusCode::OK
    );

    // Second viewer asks to queue -> queued at position 1.
    let connect = Request::builder()
        .method("POST")
        .uri("/v1/devices/connect")
        .header("content-type", "application/json")
        .header("host", "relay.test:8080")
        .body(Body::from(format!(
            r#"{{"deviceId":"{device_id}","password":"{password}","queue":true}}"#
        )))
        .unwrap();
    let resp = app.clone().oneshot(connect).await.unwrap();
    assert_eq!(resp.status(), StatusCode::OK);
    let body = resp.into_body().collect().await.unwrap().to_bytes();
    let json: Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(json["status"].as_str(), Some("queued"));
    assert_eq!(json["position"].as_i64(), Some(1));
    let viewer_id = json["viewerId"].as_str().unwrap().to_string();
    let viewer_token = json["token"].as_str().unwrap().to_string();

    // Host view of the queue.
    let q = Request::builder()
        .method("GET")
        .uri(format!("/v1/devices/{device_id}/queue"))
        .header("authorization", format!("Bearer {token}"))
        .body(Body::empty())
        .unwrap();
    let resp = app.clone().oneshot(q).await.unwrap();
    assert_eq!(resp.status(), StatusCode::OK);
    let body = resp.into_body().collect().await.unwrap().to_bytes();
    let json: Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(json["count"].as_i64(), Some(1));
    assert_eq!(
        json["queue"][0]["viewerId"].as_str(),
        Some(viewer_id.as_str())
    );
    assert_eq!(json["queue"][0]["position"].as_i64(), Some(1));

    // Viewer view: still queued.
    let q = Request::builder()
        .method("GET")
        .uri(format!(
            "/v1/devices/{device_id}/queue?viewerId={viewer_id}"
        ))
        .header("authorization", format!("Bearer {viewer_token}"))
        .body(Body::empty())
        .unwrap();
    let resp = app.clone().oneshot(q).await.unwrap();
    let body = resp.into_body().collect().await.unwrap().to_bytes();
    let json: Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(json["status"].as_str(), Some("queued"));
    assert_eq!(json["position"].as_i64(), Some(1));

    // Promote (as the eviction loop would when the active session ends).
    promote_queued_viewer(&state, &device_id).unwrap();

    // Viewer polls again -> promoted, with session credentials.
    let q = Request::builder()
        .method("GET")
        .uri(format!(
            "/v1/devices/{device_id}/queue?viewerId={viewer_id}"
        ))
        .header("authorization", format!("Bearer {viewer_token}"))
        .body(Body::empty())
        .unwrap();
    let resp = app.clone().oneshot(q).await.unwrap();
    assert_eq!(resp.status(), StatusCode::OK);
    let body = resp.into_body().collect().await.unwrap().to_bytes();
    let json: Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(json["status"].as_str(), Some("promoted"));
    assert!(json["sessionId"].as_str().is_some());
    assert!(json["token"].as_str().is_some());

    // Credentials are consumed: a second pickup is gone.
    let q = Request::builder()
        .method("GET")
        .uri(format!(
            "/v1/devices/{device_id}/queue?viewerId={viewer_id}"
        ))
        .header("authorization", format!("Bearer {viewer_token}"))
        .body(Body::empty())
        .unwrap();
    assert_eq!(
        app.oneshot(q).await.unwrap().status(),
        StatusCode::NOT_FOUND
    );
}

#[tokio::test]
async fn connection_queue_rejects_when_full() {
    let mut state = test_state();
    state.max_queue_size = 1;
    let app = build_router(state.clone(), false);

    let register = Request::builder()
        .method("POST")
        .uri("/v1/devices/register")
        .header("content-type", "application/json")
        .body(Body::from(r#"{"name":"full-host","platform":"macos"}"#))
        .unwrap();
    let resp = app.clone().oneshot(register).await.unwrap();
    let body = resp.into_body().collect().await.unwrap().to_bytes();
    let json: Value = serde_json::from_slice(&body).unwrap();
    let device_id = json["deviceId"].as_str().unwrap().to_string();
    let password = json["password"].as_str().unwrap().to_string();

    // First viewer opens the active session.
    let connect = Request::builder()
        .method("POST")
        .uri("/v1/devices/connect")
        .header("content-type", "application/json")
        .header("host", "relay.test:8080")
        .body(Body::from(format!(
            r#"{{"deviceId":"{device_id}","password":"{password}"}}"#
        )))
        .unwrap();
    assert_eq!(
        app.clone().oneshot(connect).await.unwrap().status(),
        StatusCode::OK
    );

    // One queued viewer fits (cap = 1).
    let connect = Request::builder()
        .method("POST")
        .uri("/v1/devices/connect")
        .header("content-type", "application/json")
        .header("host", "relay.test:8080")
        .body(Body::from(format!(
            r#"{{"deviceId":"{device_id}","password":"{password}","queue":true}}"#
        )))
        .unwrap();
    let resp = app.clone().oneshot(connect).await.unwrap();
    let body = resp.into_body().collect().await.unwrap().to_bytes();
    let json: Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(json["status"].as_str(), Some("queued"));

    // A third viewer is rejected with 503 (queue full).
    let connect = Request::builder()
        .method("POST")
        .uri("/v1/devices/connect")
        .header("content-type", "application/json")
        .header("host", "relay.test:8080")
        .body(Body::from(format!(
            r#"{{"deviceId":"{device_id}","password":"{password}","queue":true}}"#
        )))
        .unwrap();
    let resp = app.oneshot(connect).await.unwrap();
    assert_eq!(resp.status(), StatusCode::SERVICE_UNAVAILABLE);
}

/// End-to-end session-transfer (handoff) flow: a viewer transfers an active
/// session to another device, the target polls for the incoming handoff, then
/// accepts (or declines) it. Verifies auth gating, the pending ledger, and the
/// once-only accept/decline semantics.
async fn post_json(app: axum::Router, uri: &str, body: String) -> (StatusCode, Value) {
    let req = Request::builder()
        .method("POST")
        .uri(uri)
        .header("content-type", "application/json")
        .header("host", "relay.test:8080")
        .body(Body::from(body))
        .unwrap();
    let resp = app.oneshot(req).await.unwrap();
    let status = resp.status();
    let bytes = resp.into_body().collect().await.unwrap().to_bytes();
    let json: Value = serde_json::from_slice(&bytes).unwrap_or(Value::Null);
    (status, json)
}

async fn get_json(app: axum::Router, uri: &str, token: &str) -> (StatusCode, Value) {
    let req = Request::builder()
        .method("GET")
        .uri(uri)
        .header("authorization", format!("Bearer {token}"))
        .header("host", "relay.test:8080")
        .body(Body::empty())
        .unwrap();
    let resp = app.oneshot(req).await.unwrap();
    let status = resp.status();
    let bytes = resp.into_body().collect().await.unwrap().to_bytes();
    let json: Value = serde_json::from_slice(&bytes).unwrap_or(Value::Null);
    (status, json)
}

/// Register a device + heartbeat it online through `app`. Returns (id, password, token).
async fn register_online(app: axum::Router, name: &str) -> (String, String, String) {
    let (status, json) = post_json(
        app.clone(),
        "/v1/devices/register",
        format!(r#"{{"name":"{name}","platform":"macos"}}"#),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "register failed: {json}");
    let id = json["deviceId"].as_str().unwrap().to_string();
    let password = json["password"].as_str().unwrap().to_string();
    let token = json["token"].as_str().unwrap().to_string();
    let (status, _) = post_json(
        app,
        "/v1/devices/heartbeat",
        format!(r#"{{"deviceId":"{id}","token":"{token}"}}"#),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    (id, password, token)
}

#[tokio::test]
async fn session_transfer_handoff_accept_and_decline() {
    let state = test_state();
    let app = build_router(state.clone(), false);

    // Host device A (the controlled machine).
    let (host_id, host_password, _host_token) = register_online(app.clone(), "host-a").await;

    // Connect: open a viewer session to host A.
    let (status, json) = post_json(
        app.clone(),
        "/v1/devices/connect",
        format!(r#"{{"deviceId":"{host_id}","password":"{host_password}"}}"#),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "connect failed: {json}");
    let session_id = json["sessionId"].as_str().unwrap().to_string();
    let session_token = json["token"].as_str().unwrap().to_string();

    // Target viewer device B.
    let (target_id, _target_pw, target_token) = register_online(app.clone(), "viewer-b").await;

    // 1. Transfer requires a valid session token — wrong token is rejected.
    let (status, _j) = post_json(
        app.clone(),
        &format!("/v1/sessions/{session_id}/transfer"),
        format!(r#"{{"token":"wrong","targetDeviceId":"{target_id}"}}"#),
    )
    .await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);

    // 2. Valid transfer with a message.
    let (status, json) = post_json(
        app.clone(),
        &format!("/v1/sessions/{session_id}/transfer"),
        format!(
            r#"{{"token":"{session_token}","targetDeviceId":"{target_id}","message":"Escalating"}}"#
        ),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "transfer failed: {json}");
    assert_eq!(json["status"].as_str(), Some("pending"));
    let transfer_id = json["transferId"].as_str().unwrap().to_string();
    let new_session_id = json["newSessionId"].as_str().unwrap().to_string();
    let new_session_token = json["newSessionToken"].as_str().unwrap().to_string();

    // The original session is still alive; the new session is registered.
    assert!(state.ephemeral.read().sessions.contains_key(&session_id));
    assert!(
        state
            .ephemeral
            .read()
            .sessions
            .contains_key(&new_session_id)
    );

    // Simulate a relay restart/ephemeral-cache loss. The durable handoff row
    // must retain the replacement session credentials.
    state.ephemeral.write().pending_transfers.clear();

    // 3. Target polls for incoming transfers.
    let (status, json) = get_json(
        app.clone(),
        &format!("/v1/sessions/transfer/incoming?deviceId={target_id}"),
        &target_token,
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(json["count"].as_u64(), Some(1));
    assert_eq!(
        json["transfers"][0]["transferId"].as_str(),
        Some(transfer_id.as_str())
    );
    assert_eq!(json["transfers"][0]["message"].as_str(), Some("Escalating"));

    // 4. Wrong device token cannot accept.
    let (status, _j) = post_json(
        app.clone(),
        &format!("/v1/sessions/transfer/{transfer_id}/accept"),
        r#"{"token":"wrong"}"#.to_string(),
    )
    .await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);

    // 5. Accept with the correct token → session credentials returned.
    let (status, json) = post_json(
        app.clone(),
        &format!("/v1/sessions/transfer/{transfer_id}/accept"),
        format!(r#"{{"token":"{target_token}"}}"#),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "accept failed: {json}");
    assert_eq!(json["status"].as_str(), Some("accepted"));
    assert_eq!(json["sessionId"].as_str(), Some(new_session_id.as_str()));
    assert_eq!(json["token"].as_str(), Some(new_session_token.as_str()));

    // 6. Double-accept is rejected (transfer no longer pending).
    let (status, _j) = post_json(
        app.clone(),
        &format!("/v1/sessions/transfer/{transfer_id}/accept"),
        format!(r#"{{"token":"{target_token}"}}"#),
    )
    .await;
    assert_eq!(status, StatusCode::CONFLICT);

    // 7. Decline flow on a fresh transfer — declined transfers tear down the
    //    phantom session minted for the handoff.
    let (status, json) = post_json(
        app.clone(),
        &format!("/v1/sessions/{session_id}/transfer"),
        format!(r#"{{"token":"{session_token}","targetDeviceId":"{target_id}"}}"#),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let decline_id = json["transferId"].as_str().unwrap().to_string();
    let decline_session = json["newSessionId"].as_str().unwrap().to_string();

    let (status, json) = post_json(
        app.clone(),
        &format!("/v1/sessions/transfer/{decline_id}/decline"),
        format!(r#"{{"token":"{target_token}"}}"#),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "decline failed: {json}");
    assert_eq!(json["status"].as_str(), Some("declined"));
    // The phantom session for the declined transfer was torn down.
    assert!(
        !state
            .ephemeral
            .read()
            .sessions
            .contains_key(&decline_session)
    );

    // 8. Transfer to a non-existent device is 404.
    let (status, _j) = post_json(
        app.clone(),
        &format!("/v1/sessions/{session_id}/transfer"),
        format!(r#"{{"token":"{session_token}","targetDeviceId":"ghost"}}"#),
    )
    .await;
    assert_eq!(status, StatusCode::NOT_FOUND);
}

// ── Session close (explicit teardown + queue promotion) ─────────────────────

#[tokio::test]
async fn session_close_tears_down_and_promotes_queue() {
    let state = test_state();
    let app = build_router(state.clone(), false);
    let (device_id, password, device_token) = register_online(app.clone(), "close-host").await;

    // First viewer opens the active session.
    let (status, json) = post_json(
        app.clone(),
        "/v1/devices/connect",
        format!(r#"{{"deviceId":"{device_id}","password":"{password}"}}"#),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "connect failed: {json}");
    let session_id = json["sessionId"].as_str().unwrap().to_string();
    let session_token = json["token"].as_str().unwrap().to_string();

    // Second viewer queues behind it.
    let (_status, json) = post_json(
        app.clone(),
        "/v1/devices/connect",
        format!(r#"{{"deviceId":"{device_id}","password":"{password}","queue":true}}"#),
    )
    .await;
    assert_eq!(json["status"].as_str(), Some("queued"));
    let viewer_id = json["viewerId"].as_str().unwrap().to_string();
    let viewer_token = json["token"].as_str().unwrap().to_string();

    // Unknown session -> 404, wrong token -> 401.
    let (status, _j) = post_json(
        app.clone(),
        "/v1/sessions/nonexistent/close",
        format!(r#"{{"token":"{session_token}"}}"#),
    )
    .await;
    assert_eq!(status, StatusCode::NOT_FOUND);
    let (status, _j) = post_json(
        app.clone(),
        &format!("/v1/sessions/{session_id}/close"),
        r#"{"token":"wrong"}"#.to_string(),
    )
    .await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);

    // Viewer closes its own session -> ephemeral maps dropped, queue promoted.
    let (status, json) = post_json(
        app.clone(),
        &format!("/v1/sessions/{session_id}/close"),
        format!(r#"{{"token":"{session_token}"}}"#),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "close failed: {json}");
    assert_eq!(json["status"].as_str(), Some("closed"));
    assert!(!state.ephemeral.read().sessions.contains_key(&session_id));
    assert!(
        !state
            .ephemeral
            .read()
            .session_tokens
            .contains_key(&session_id)
    );
    // Durable ledger stamped as ended.
    assert!(
        state
            .store
            .get_session(&session_id)
            .unwrap()
            .unwrap()
            .ended_at
            .is_some()
    );
    // The host's pending poll no longer lists the closed session (it lists
    // the promoted one instead, which the viewer picks up below).
    let (status, json) = get_json(
        app.clone(),
        &format!("/v1/devices/pending?deviceId={device_id}&all=true"),
        &device_token,
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let closed_listed = json["sessions"].as_array().is_some_and(|sessions| {
        sessions
            .iter()
            .any(|s| s["sessionId"].as_str() == Some(session_id.as_str()))
    });
    assert!(!closed_listed, "closed session must not be pending: {json}");

    // The queued viewer picks up its promoted credentials immediately.
    let (status, json) = get_json(
        app.clone(),
        &format!("/v1/devices/{device_id}/queue?viewerId={viewer_id}"),
        &viewer_token,
    )
    .await;
    assert_eq!(status, StatusCode::OK, "pickup failed: {json}");
    assert_eq!(json["status"].as_str(), Some("promoted"));
    let promoted_session = json["sessionId"].as_str().unwrap().to_string();
    let promoted_token = json["token"].as_str().unwrap().to_string();

    // The device owner can close the promoted session with its bearer token,
    // and closing an already-closed session stays idempotent (200).
    let (status, json) = post_json(
        app.clone(),
        &format!("/v1/sessions/{promoted_session}/close"),
        format!(r#"{{"token":"{device_token}"}}"#),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "device close failed: {json}");
    assert!(
        !state
            .ephemeral
            .read()
            .sessions
            .contains_key(&promoted_session)
    );
    let (status, _j) = post_json(
        app.clone(),
        &format!("/v1/sessions/{promoted_session}/close"),
        format!(r#"{{"token":"{promoted_token}"}}"#),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "second close should be idempotent");
}

#[tokio::test]
async fn close_with_device_token_only_works_for_owning_device() {
    let state = test_state();
    let app = build_router(state.clone(), false);
    let (device_id, password, _token) = register_online(app.clone(), "close-owner").await;
    let (_other_id, _p, other_token) = register_online(app.clone(), "close-other").await;

    let (status, json) = post_json(
        app.clone(),
        "/v1/devices/connect",
        format!(r#"{{"deviceId":"{device_id}","password":"{password}"}}"#),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let session_id = json["sessionId"].as_str().unwrap().to_string();

    // A different device's token must not close someone else's session.
    let (status, _j) = post_json(
        app.clone(),
        &format!("/v1/sessions/{session_id}/close"),
        format!(r#"{{"token":"{other_token}"}}"#),
    )
    .await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);
    assert!(state.ephemeral.read().sessions.contains_key(&session_id));
}

// ── Ghost sessions (unsignaled) ─────────────────────────────────────────────

#[tokio::test]
async fn pending_poll_stops_refreshing_unsignaled_ghost_sessions() {
    use lumina_relay::util::now_epoch;

    let state = test_state();
    let app = build_router(state.clone(), false);
    let (device_id, _password, device_token) = register_online(app.clone(), "ghost-host").await;

    // Inject a ghost: opened 60s ago, never signaled.
    let opened_at = now_epoch() - 60.0;
    {
        let mut e = state.ephemeral.write();
        e.sessions.insert("ghost_sess".into(), device_id.clone());
        e.session_tokens
            .insert("ghost_sess".into(), "ghost_tok".into());
        e.session_host_tokens
            .insert("ghost_sess".into(), "ghost_host_tok".into());
        e.session_activity.insert("ghost_sess".into(), opened_at);
        e.session_created.insert("ghost_sess".into(), opened_at);
    }

    // Host polls (all=true): the ghost is listed but NOT refreshed.
    let (status, json) = get_json(
        app.clone(),
        &format!("/v1/devices/pending?deviceId={device_id}&all=true"),
        &device_token,
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(json["sessions"].as_array().map(Vec::len), Some(1));
    let activity = state
        .ephemeral
        .read()
        .session_activity
        .get("ghost_sess")
        .copied()
        .unwrap();
    assert!(
        (activity - opened_at).abs() < 1.0,
        "ghost activity must stay at creation time, got {activity} vs {opened_at}"
    );

    // First SDP/ICE post flips the signaled flag…
    let (status, _j) = post_json(
        app.clone(),
        "/v1/webrtc/signal",
        r#"{"sessionId":"ghost_sess","token":"ghost_tok","role":"ice","candidate":"candidate:1 1 udp 1 1.2.3.4 1 typ host"}"#.to_string(),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert!(
        state
            .ephemeral
            .read()
            .signaled_sessions
            .contains("ghost_sess")
    );

    // …and the same poll now refreshes it.
    let (_status, _j) = get_json(
        app.clone(),
        &format!("/v1/devices/pending?deviceId={device_id}&all=true"),
        &device_token,
    )
    .await;
    let activity = state
        .ephemeral
        .read()
        .session_activity
        .get("ghost_sess")
        .copied()
        .unwrap();
    assert!(
        activity > opened_at + 30.0,
        "signaled session must be refreshed"
    );
}

#[tokio::test]
async fn eviction_reaps_unsignaled_ghost_sessions() {
    use lumina_relay::util::{evict_state, now_epoch};

    let state = test_state();
    let now = now_epoch();
    {
        let mut e = state.ephemeral.write();
        // Ghost older than the eviction horizon — but with FRESH activity, the
        // exact combination a host's pending poll used to keep alive forever.
        e.sessions.insert("ghost_old".into(), "devGhost".into());
        e.session_tokens.insert("ghost_old".into(), "t".into());
        e.session_activity.insert("ghost_old".into(), now);
        e.session_created.insert("ghost_old".into(), now - 121.0);
        // Old but signaled (a real exchange happened): survives.
        e.sessions.insert("live_old".into(), "devLive".into());
        e.session_tokens.insert("live_old".into(), "t".into());
        e.session_activity.insert("live_old".into(), now);
        e.session_created.insert("live_old".into(), now - 121.0);
        e.signaled_sessions.insert("live_old".into());
        // Young ghost: still inside the grace horizon, survives.
        e.sessions.insert("ghost_young".into(), "devGhost".into());
        e.session_tokens.insert("ghost_young".into(), "t".into());
        e.session_activity.insert("ghost_young".into(), now);
        e.session_created.insert("ghost_young".into(), now - 10.0);
    }

    evict_state(&state);

    let e = state.ephemeral.read();
    assert!(
        !e.sessions.contains_key("ghost_old"),
        "old ghost must be reaped"
    );
    assert!(!e.signaled_sessions.contains("ghost_old"));
    assert!(
        e.sessions.contains_key("live_old"),
        "signaled session must survive"
    );
    assert!(
        e.sessions.contains_key("ghost_young"),
        "young ghost must survive"
    );
}

// ── GET /v1/webrtc/ice (auth-gated TURN bootstrap) ──────────────────────────

#[tokio::test]
async fn webrtc_ice_endpoint_requires_auth_and_mints_turn_credentials() {
    if isolated_environment(&[
        ("TURN_SECRET", Some("relay-unit-turn-secret")),
        ("TURN_URLS", Some("turn:turn.example.test:3478")),
    ]) {
        return;
    }
    use lumina_relay::util::now_epoch;
    let state = test_state();
    let app = build_router(state.clone(), false);
    let (device_id, password, device_token) = register_online(app.clone(), "ice-host").await;

    // Anonymous callers get 401 — TURN credentials never leak.
    let (status, json) = get_json(app.clone(), "/v1/webrtc/ice", "an-invalid-token").await;
    assert_eq!(status, StatusCode::UNAUTHORIZED, "unexpected body: {json}");

    // Device bearer token (Authorization: Bearer + ?deviceId=) gets the list.
    let (status, json) = get_json(
        app.clone(),
        &format!("/v1/webrtc/ice?deviceId={device_id}"),
        &device_token,
    )
    .await;
    assert_eq!(status, StatusCode::OK, "ice failed: {json}");
    let servers = json["iceServers"].as_array().expect("iceServers array");
    assert!(!servers.is_empty());
    let turn = servers
        .iter()
        .find(|s| {
            s["urls"].as_array().is_some_and(|urls| {
                urls.first()
                    .and_then(|u| u.as_str())
                    .is_some_and(|u| u.starts_with("turn:"))
            })
        })
        .expect("TURN entry present");
    let username = turn["username"].as_str().expect("REST username");
    let (expiry, _) = username.split_once(':').expect("expiry:id format");
    let expiry: u64 = expiry.parse().expect("numeric expiry");
    assert!(
        expiry > now_epoch() as u64,
        "credential must be future-dated"
    );
    assert!(!turn["credential"].as_str().unwrap_or("").is_empty());
    assert_eq!(turn["credentialType"].as_str(), Some("password"));

    // A session token also authorizes the endpoint (same gate as bootstrap).
    let (status, json) = post_json(
        app.clone(),
        "/v1/devices/connect",
        format!(r#"{{"deviceId":"{device_id}","password":"{password}"}}"#),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let session_id = json["sessionId"].as_str().unwrap().to_string();
    let session_token = json["token"].as_str().unwrap().to_string();
    let (status, json) = get_json(
        app.clone(),
        &format!("/v1/webrtc/ice?sessionId={session_id}"),
        &session_token,
    )
    .await;
    assert_eq!(status, StatusCode::OK, "session-token ice failed: {json}");
    assert!(json["iceServers"].as_array().is_some());
}

// ── Cursor-based, role-tagged ICE trickle ──────────────────────────────────

#[tokio::test]
async fn webrtc_signal_ice_entries_are_role_tagged_and_cursor_paged() {
    let state = test_state();
    seed_signaling_session(&state, "sess_ice", "tok_ice", "tok_ice_host");
    let app = build_router(state, false);

    let post_ice = |token: &str, candidate: &str, peer_role: Option<&str>| {
        let peer = peer_role
            .map(|r| format!(r#", "peerRole":"{r}""#))
            .unwrap_or_default();
        format!(
            r#"{{"sessionId":"sess_ice","token":"{token}","role":"ice","candidate":"{candidate}"{peer}}}"#
        )
    };

    // The role is taken from the token; a matching peerRole is accepted.
    let (status, _j) = post_json(
        app.clone(),
        "/v1/webrtc/signal",
        post_ice(
            "tok_ice_host",
            "candidate:1 1 udp 1 1.2.3.4 1 typ host",
            Some("host"),
        ),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    std::thread::sleep(std::time::Duration::from_millis(5));
    let (status, _j) = post_json(
        app.clone(),
        "/v1/webrtc/signal",
        post_ice(
            "tok_ice",
            "candidate:2 1 udp 1 5.6.7.8 2 typ host",
            Some("viewer"),
        ),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    std::thread::sleep(std::time::Duration::from_millis(5));
    // Older clients omit peerRole: the relay stamps the token's side.
    let (status, _j) = post_json(
        app.clone(),
        "/v1/webrtc/signal",
        post_ice("tok_ice", "candidate:3 1 udp 1 9.9.9.9 3 typ host", None),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    // A viewer token cannot pose as the host.
    let (status, json) = post_json(
        app.clone(),
        "/v1/webrtc/signal",
        post_ice(
            "tok_ice",
            "candidate:4 1 udp 1 6.6.6.6 4 typ host",
            Some("host"),
        ),
    )
    .await;
    assert_eq!(status, StatusCode::FORBIDDEN);
    assert_eq!(json["code"].as_str(), Some("signal_role_forbidden"));

    // Auth still required for reads.
    let (status, _j) = get_json(
        app.clone(),
        "/v1/webrtc/signal?sessionId=sess_ice&role=ice",
        "bad",
    )
    .await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);

    // Full list (no cursor): every entry is role-tagged and ts-stamped.
    let (status, json) = get_json(
        app.clone(),
        "/v1/webrtc/signal?sessionId=sess_ice&role=ice",
        "tok_ice",
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let entries = json["candidates"].as_array().expect("candidates");
    assert_eq!(entries.len(), 3);
    assert_eq!(entries[0]["role"].as_str(), Some("host"));
    assert_eq!(entries[1]["role"].as_str(), Some("viewer"));
    assert_eq!(entries[2]["role"].as_str(), Some("viewer"));
    let ts1 = entries[0]["ts"].as_f64().expect("ts on first entry");
    let ts2 = entries[1]["ts"].as_f64().expect("ts on second entry");
    assert!(ts2 > ts1, "timestamps must be monotonic");
    assert_eq!(
        json["latestTs"].as_f64(),
        Some(ts2.max(entries[2]["ts"].as_f64().unwrap()))
    );
    assert!(entries[0]["candidate"].as_str().is_some());

    // Cursor: only strictly newer entries come back.
    let (status, json) = get_json(
        app.clone(),
        &format!("/v1/webrtc/signal?sessionId=sess_ice&role=ice&since={ts1}"),
        "tok_ice",
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let entries = json["candidates"].as_array().expect("candidates");
    assert_eq!(entries.len(), 2, "since must exclude the first entry");
    assert!(entries[0]["ts"].as_f64().unwrap() > ts1);
}

// ── Security response headers ───────────────────────────────────────────────

#[tokio::test]
async fn security_headers_cover_api_and_static_responses() {
    let state = test_state();
    let app = build_router(state, true); // serve_web = true, web_root = "."

    // API route: hardening headers present, HSTS absent without TLS.
    let req = Request::builder()
        .uri("/health")
        .body(Body::empty())
        .unwrap();
    let resp = app.clone().oneshot(req).await.unwrap();
    assert_eq!(resp.status(), StatusCode::OK);
    let h = resp.headers();
    assert_eq!(
        h.get("x-content-type-options")
            .and_then(|v| v.to_str().ok()),
        Some("nosniff")
    );
    assert_eq!(
        h.get("x-frame-options").and_then(|v| v.to_str().ok()),
        Some("DENY")
    );
    assert_eq!(
        h.get("content-security-policy")
            .and_then(|v| v.to_str().ok()),
        Some(lumina_relay::routes::WEB_CONTENT_SECURITY_POLICY)
    );
    assert_eq!(
        h.get("referrer-policy").and_then(|v| v.to_str().ok()),
        Some("no-referrer")
    );
    assert!(
        h.get("strict-transport-security").is_none(),
        "no HSTS without TLS"
    );

    // Static fallback (ServeDir) is wrapped by the same layer.
    let req = Request::builder()
        .uri("/Cargo.toml")
        .body(Body::empty())
        .unwrap();
    let resp = app.clone().oneshot(req).await.unwrap();
    assert_eq!(resp.status(), StatusCode::OK);
    assert_eq!(
        resp.headers()
            .get("x-content-type-options")
            .and_then(|v| v.to_str().ok()),
        Some("nosniff")
    );

    // With TLS configured, HSTS is added.
    let mut tls_state = test_state();
    tls_state.tls_enabled = true;
    let tls_app = build_router(tls_state, false);
    let req = Request::builder()
        .uri("/health")
        .body(Body::empty())
        .unwrap();
    let resp = tls_app.oneshot(req).await.unwrap();
    assert_eq!(
        resp.headers()
            .get("strict-transport-security")
            .and_then(|v| v.to_str().ok()),
        Some("max-age=31536000; includeSubDomains")
    );
}

/// The viewer's meta CSP must be exactly the relay header minus
/// `frame-ancestors` (ignored in meta). Browsers enforce both, so any drift
/// would silently tighten or loosen the effective policy.
#[test]
fn web_meta_csp_mirrors_the_relay_header() {
    use lumina_relay::routes::WEB_CONTENT_SECURITY_POLICY;
    let expected_meta = WEB_CONTENT_SECURITY_POLICY
        .strip_suffix("; frame-ancestors 'none'")
        .expect("header policy ends with frame-ancestors 'none'");
    let web = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../app/web");
    let mut pages = 0;
    for entry in std::fs::read_dir(&web).expect("app/web exists") {
        let path = entry.unwrap().path();
        if path.extension().and_then(|e| e.to_str()) != Some("html") {
            continue;
        }
        pages += 1;
        let html = std::fs::read_to_string(&path).unwrap();
        let metas: Vec<&str> = html
            .match_indices("http-equiv=\"Content-Security-Policy\"")
            .map(|(at, _)| {
                let rest = &html[at..];
                let start = rest.find("content=\"").expect("content attr") + 9;
                let end = rest[start..].find('"').unwrap();
                &rest[start..start + end]
            })
            .collect();
        assert_eq!(metas, vec![expected_meta], "{}", path.display());
        assert!(
            !html.contains("fonts.googleapis.com") && !html.contains("fonts.gstatic.com"),
            "{} must not load third-party fonts",
            path.display()
        );
    }
    assert!(pages >= 1, "no viewer pages found");
    assert!(WEB_CONTENT_SECURITY_POLICY.contains("frame-ancestors 'none'"));
}

async fn status_of(app: &axum::Router, request: Request<Body>) -> StatusCode {
    app.clone().oneshot(request).await.unwrap().status()
}

fn signal_post(session_id: &str, token: &str) -> Request<Body> {
    Request::builder()
        .method("POST")
        .uri("/v1/webrtc/signal")
        .header("content-type", "application/json")
        .body(Body::from(format!(
            r#"{{"sessionId":"{session_id}","token":"{token}","role":"offer","sdp":"v=0"}}"#
        )))
        .unwrap()
}

#[tokio::test]
async fn failed_signal_tokens_exhaust_a_budget_and_never_touch_session_state() {
    use lumina_relay::state::RATE_MAX_AUTH_FAILURES;
    let state = test_state();
    state
        .ephemeral
        .write()
        .session_tokens
        .insert("live".into(), "right".into());
    let app = build_router(state.clone(), false);
    // Wrong token for a live session: rejected without a database lookup.
    for _ in 0..RATE_MAX_AUTH_FAILURES {
        assert_eq!(
            status_of(&app, signal_post("live", "wrong")).await,
            StatusCode::UNAUTHORIZED
        );
    }
    // The source is now refused before any token check — even a correct one.
    assert_eq!(
        status_of(&app, signal_post("live", "right")).await,
        StatusCode::TOO_MANY_REQUESTS
    );
    // Nothing was written for the rejected attempts.
    let e = state.ephemeral.read();
    assert!(e.webrtc_signals.is_empty());
    assert!(e.signaled_sessions.is_empty());
    assert!(!e.session_activity.contains_key("live"));
}

#[tokio::test]
async fn database_saturation_is_a_503_not_a_hang_or_panic() {
    let mut state = test_state();
    // No database slots at all: every store call must fail fast as Busy.
    state.db_slots = std::sync::Arc::new(tokio::sync::Semaphore::new(0));
    let app = build_router(state, false);
    let request = Request::builder()
        .method("POST")
        .uri("/v1/devices/heartbeat")
        .header("content-type", "application/json")
        .body(Body::from(r#"{"deviceId":"123456789","token":"t"}"#))
        .unwrap();
    let response = app.oneshot(request).await.unwrap();
    assert_eq!(response.status(), StatusCode::SERVICE_UNAVAILABLE);
    assert_eq!(
        response
            .headers()
            .get("retry-after")
            .and_then(|v| v.to_str().ok()),
        Some("1")
    );
}

#[tokio::test]
async fn failed_session_write_returns_500_and_leaves_no_phantom_session() {
    let state = test_state();
    let app = build_router(state.clone(), false);
    // Register + bring the device online.
    let reg = register_json(
        app.clone(),
        r#"{"name":"h","platform":"linux"}"#,
        "/v1/devices/register",
    )
    .await;
    let device_id = reg["deviceId"].as_str().unwrap().to_string();
    let token = reg["token"].as_str().unwrap().to_string();
    let heartbeat = Request::builder()
        .method("POST")
        .uri("/v1/devices/heartbeat")
        .header("content-type", "application/json")
        .body(Body::from(format!(
            r#"{{"deviceId":"{device_id}","token":"{token}"}}"#
        )))
        .unwrap();
    assert_eq!(status_of(&app, heartbeat).await, StatusCode::OK);

    // Make every durable session write fail.
    state
        .db(|s| {
            s.store.execute_batch_for_tests(
                "CREATE TRIGGER no_sessions BEFORE INSERT ON sessions
                 BEGIN SELECT RAISE(ABORT, 'disk full'); END;",
            )
        })
        .await
        .unwrap();
    let create = Request::builder()
        .method("POST")
        .uri("/v1/api/sessions/create")
        .header("content-type", "application/json")
        .body(Body::from(format!(
            r#"{{"deviceId":"{device_id}","token":"{token}"}}"#
        )))
        .unwrap();
    let response = app.clone().oneshot(create).await.unwrap();
    assert_eq!(response.status(), StatusCode::INTERNAL_SERVER_ERROR);
    let body: Value =
        serde_json::from_slice(&response.into_body().collect().await.unwrap().to_bytes()).unwrap();
    assert_eq!(body["code"], "internal");
    // The ephemeral reservation was rolled back: no session the host could
    // pick up and no token a viewer could signal with.
    let e = state.ephemeral.read();
    assert!(e.sessions.is_empty(), "phantom session left behind");
    assert!(e.session_tokens.is_empty());
}

#[tokio::test]
async fn new_device_registrations_are_capped_per_network_source() {
    let mut state = test_state();
    state.registration_limits.max_per_source = 2;
    let app = build_router(state.clone(), false);
    let register = |ip: &'static str| {
        let mut request = Request::builder()
            .method("POST")
            .uri("/v1/devices/register")
            .header("content-type", "application/json")
            .body(Body::from(r#"{"name":"h","platform":"web"}"#))
            .unwrap();
        request.extensions_mut().insert(axum::extract::ConnectInfo(
            format!("[{ip}]:5000")
                .parse::<std::net::SocketAddr>()
                .unwrap(),
        ));
        request
    };
    // Two interface ids inside one /64 share the per-source cap...
    assert_eq!(
        status_of(&app, register("2001:db8:5:6::1")).await,
        StatusCode::OK
    );
    assert_eq!(
        status_of(&app, register("2001:db8:5:6::2")).await,
        StatusCode::OK
    );
    assert_eq!(
        status_of(&app, register("2001:db8:5:6::3")).await,
        StatusCode::TOO_MANY_REQUESTS
    );
    // ...while another network is unaffected.
    assert_eq!(
        status_of(&app, register("2001:db8:5:7::1")).await,
        StatusCode::OK
    );
    assert_eq!(state.store.list_devices().unwrap().len(), 3);
}

#[tokio::test]
async fn new_device_registration_has_its_own_rate_budget() {
    use lumina_relay::state::RATE_MAX_REGISTER;
    let mut state = test_state();
    state.registration_limits.max_per_source = 1_000;
    let app = build_router(state, false);
    let mut statuses = Vec::new();
    for _ in 0..=RATE_MAX_REGISTER {
        let mut request = Request::builder()
            .method("POST")
            .uri("/v1/devices/register")
            .header("content-type", "application/json")
            .body(Body::from(r#"{"name":"h","platform":"web"}"#))
            .unwrap();
        request.extensions_mut().insert(axum::extract::ConnectInfo(
            "198.51.100.20:5000"
                .parse::<std::net::SocketAddr>()
                .unwrap(),
        ));
        statuses.push(status_of(&app, request).await);
    }
    assert!(
        statuses[..RATE_MAX_REGISTER]
            .iter()
            .all(|status| *status == StatusCode::OK)
    );
    assert_eq!(statuses[RATE_MAX_REGISTER], StatusCode::TOO_MANY_REQUESTS);
}

#[tokio::test]
async fn oversized_bodies_are_rejected_before_handlers_run() {
    let state = test_state();
    let app = build_router(state.clone(), false);
    let huge = "x".repeat(lumina_relay::routes::MAX_REQUEST_BODY_BYTES + 1);
    let request = Request::builder()
        .method("POST")
        .uri("/v1/devices/register")
        .header("content-type", "application/json")
        .body(Body::from(format!(
            r#"{{"name":"{huge}","platform":"web"}}"#
        )))
        .unwrap();
    assert_eq!(
        status_of(&app, request).await,
        StatusCode::PAYLOAD_TOO_LARGE
    );
    assert!(state.store.list_devices().unwrap().is_empty());
}

#[tokio::test]
async fn single_use_support_code_cannot_be_redeemed_twice_concurrently() {
    let state = test_state();
    let app = build_router(state.clone(), false);
    let reg = register_json(
        app.clone(),
        r#"{"name":"h","platform":"linux"}"#,
        "/v1/devices/register",
    )
    .await;
    let device_id = reg["deviceId"].as_str().unwrap().to_string();
    let token = reg["token"].as_str().unwrap().to_string();
    let post = |uri: &str, body: String| {
        Request::builder()
            .method("POST")
            .uri(uri)
            .header("content-type", "application/json")
            .body(Body::from(body))
            .unwrap()
    };
    assert_eq!(
        status_of(
            &app,
            post(
                "/v1/devices/heartbeat",
                format!(r#"{{"deviceId":"{device_id}","token":"{token}"}}"#)
            )
        )
        .await,
        StatusCode::OK
    );
    let response = app
        .clone()
        .oneshot(post(
            "/v1/devices/support-code",
            format!(r#"{{"deviceId":"{device_id}","token":"{token}"}}"#),
        ))
        .await
        .unwrap();
    let code: Value =
        serde_json::from_slice(&response.into_body().collect().await.unwrap().to_bytes()).unwrap();
    let code = code["code"].as_str().unwrap().to_string();
    state.store.set_device_last_seen(&device_id, 1.0).unwrap();
    assert_eq!(
        status_of(
            &app,
            post(
                "/v1/devices/support-connect",
                format!(r#"{{"code":"{code}"}}"#)
            )
        )
        .await,
        StatusCode::NOT_FOUND
    );
    assert!(state.store.support_code_exists(&code).unwrap());
    state
        .store
        .set_device_last_seen(&device_id, now_epoch())
        .unwrap();
    let redeemers: Vec<_> = (0..6)
        .map(|_| {
            let app = app.clone();
            let request = post(
                "/v1/devices/support-connect",
                format!(r#"{{"code":"{code}"}}"#),
            );
            tokio::spawn(async move { app.oneshot(request).await.unwrap().status() })
        })
        .collect();
    let mut ok = 0;
    for redeemer in redeemers {
        if redeemer.await.unwrap() == StatusCode::OK {
            ok += 1;
        }
    }
    assert_eq!(ok, 1, "a single-use support code was redeemed {ok} times");
    assert_eq!(state.store.list_open_sessions().unwrap().len(), 1);
}

#[tokio::test]
async fn device_owner_credentials_never_consume_the_failed_token_budget() {
    use lumina_relay::state::RATE_MAX_AUTH_FAILURES;
    let state = test_state();
    let app = build_router(state.clone(), false);
    let (device_id, _password, token) = register_online(app.clone(), "owner").await;
    state
        .ephemeral
        .write()
        .sessions
        .insert("owned".into(), device_id.clone());
    // Owner reads via the device token well past the failure budget.
    for _ in 0..(RATE_MAX_AUTH_FAILURES + 5) {
        let request = Request::builder()
            .uri(format!("/v1/sessions/owned?deviceId={device_id}"))
            .header("authorization", format!("Bearer {token}"))
            .body(Body::empty())
            .unwrap();
        assert_eq!(status_of(&app, request).await, StatusCode::OK);
    }
    // A wrong credential is still charged and eventually refused.
    let mut last = StatusCode::OK;
    for _ in 0..=RATE_MAX_AUTH_FAILURES {
        let request = Request::builder()
            .uri(format!("/v1/sessions/owned?deviceId={device_id}"))
            .header("authorization", "Bearer wrong")
            .body(Body::empty())
            .unwrap();
        last = status_of(&app, request).await;
    }
    assert_eq!(last, StatusCode::TOO_MANY_REQUESTS);
}

#[cfg(test)]
include!(concat!(
    env!("CARGO_MANIFEST_DIR"),
    "/tests/support/environment.rs"
));

#[tokio::test]
async fn signaling_restart_preserves_role_and_write_once_rules() {
    let state = test_state();
    seed_signaling_session(&state, "restart", "viewer-token", "host-token");
    let app = build_router(state, false);
    let signal = |role: &str, token: &str, generation: u32, sdp: &str, supports: bool| {
        serde_json::json!({"sessionId":"restart", "token":token, "role":role,
            "generation":generation, "sdp":sdp, "restartSupported":supports})
        .to_string()
    };
    for (message, expected) in [
        (
            signal("offer", "viewer-token", 1, "too-soon", false),
            StatusCode::CONFLICT,
        ),
        (
            signal("offer", "viewer-token", 0, "initial-offer", false),
            StatusCode::OK,
        ),
        (
            signal("answer", "host-token", 0, "initial-answer", true),
            StatusCode::OK,
        ),
        (
            signal("offer", "host-token", 1, "wrong-role", false),
            StatusCode::FORBIDDEN,
        ),
        (
            signal("offer", "viewer-token", 2, "skipped", false),
            StatusCode::CONFLICT,
        ),
        (
            signal("offer", "viewer-token", 1, "new-offer", false),
            StatusCode::OK,
        ),
        (
            signal("offer", "viewer-token", 1, "new-offer", false),
            StatusCode::OK,
        ),
        (
            signal("offer", "viewer-token", 1, "rewritten", false),
            StatusCode::CONFLICT,
        ),
        (
            signal("answer", "host-token", 0, "initial-answer", true),
            StatusCode::CONFLICT,
        ),
    ] {
        assert_eq!(
            post_json(app.clone(), "/v1/webrtc/signal", message).await.0,
            expected
        );
    }
    let answer_path = "/v1/webrtc/signal?sessionId=restart&role=answer";
    assert_eq!(
        get_json(app.clone(), answer_path, "viewer-token").await.0,
        StatusCode::NOT_FOUND
    );
    assert_eq!(
        post_json(
            app.clone(),
            "/v1/webrtc/signal",
            signal("answer", "host-token", 1, "new-answer", true)
        )
        .await
        .0,
        StatusCode::OK
    );
    let (code, answer) = get_json(app, answer_path, "viewer-token").await;
    assert_eq!(code, StatusCode::OK);
    assert_eq!(answer["generation"], 1);
    assert_eq!(answer["sdp"], "new-answer");
}

#[tokio::test]
async fn idle_signaling_payload_expires_without_losing_restart_admission() {
    use lumina_relay::state::WEBRTC_SIGNAL_TTL_SEC;
    use lumina_relay::util::evict_state;

    let state = test_state();
    seed_signaling_session(&state, "idle-restart", "viewer-token", "host-token");
    let app = build_router(state.clone(), false);
    let signal = |role: &str, token: &str, generation: u32, sdp: &str| {
        serde_json::json!({
            "sessionId": "idle-restart", "role": role, "token": token,
            "generation": generation, "sdp": sdp, "restartSupported": role == "answer",
        })
        .to_string()
    };
    for generation in 0..2 {
        for (role, token) in [("offer", "viewer-token"), ("answer", "host-token")] {
            assert_eq!(
                post_json(
                    app.clone(),
                    "/v1/webrtc/signal",
                    signal(role, token, generation, role)
                )
                .await
                .0,
                StatusCode::OK
            );
        }
        state
            .ephemeral
            .write()
            .webrtc_signals
            .get_mut("idle-restart")
            .unwrap()
            .last_activity = now_epoch() - WEBRTC_SIGNAL_TTL_SEC - 1.0;
        evict_state(&state);
        let room = state.ephemeral.read().webrtc_signals["idle-restart"].clone();
        assert_eq!(room.generation, generation);
        assert!(room.answered && room.restart_supported);
        assert!(room.offer.is_none() && room.answer.is_none() && room.ice.is_empty());
        assert_eq!(
            post_json(
                app.clone(),
                "/v1/webrtc/signal",
                signal("offer", "viewer-token", generation, "old")
            )
            .await
            .0,
            StatusCode::CONFLICT
        );
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn native_host_keeps_its_data_channel_on_a_versioned_restart() {
    use lumina_transport::webrtc::{WebRtcConfig, WebRtcConnection, dtls_channel_binding};
    use std::time::Duration;
    use webrtc::peer_connection::{
        PeerConnection, PeerConnectionBuilder, RTCSessionDescription, SettingEngineBuilder,
    };

    let _ = tracing_subscriber::fmt()
        .with_test_writer()
        .with_env_filter(tracing_subscriber::EnvFilter::new("lumina_transport=debug"))
        .try_init();
    let state = test_state();
    seed_signaling_session(&state, "rtc-restart", "rtc-viewer", "rtc-host");
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let base = format!("http://{}", listener.local_addr().unwrap());
    let relay = tokio::spawn(async move {
        axum::serve(
            listener,
            build_router(state, false)
                .into_make_service_with_connect_info::<std::net::SocketAddr>(),
        )
        .await
        .unwrap();
    });
    let signal = format!("{base}/v1/webrtc/signal");
    let native = tokio::spawn(WebRtcConnection::connect_host(WebRtcConfig {
        signaling_url: base,
        session_id: "rtc-restart".into(),
        session_token: Some("rtc-host".into()),
        stun_url: Some("stun:127.0.0.1:9".into()),
    }));
    struct ViewerEvents;
    impl webrtc::peer_connection::PeerConnectionEventHandler for ViewerEvents {}
    let viewer = PeerConnectionBuilder::new()
        .with_handler(std::sync::Arc::new(ViewerEvents))
        .with_udp_addrs(vec!["0.0.0.0:0".to_owned()])
        .with_setting_engine(
            SettingEngineBuilder::new()
                .with_discard_local_candidates_during_ice_restart(true)
                .build(),
        )
        .build()
        .await
        .unwrap();
    let video = viewer
        .create_data_channel("lumina-video", None)
        .await
        .unwrap();
    let control = viewer
        .create_data_channel("lumina-control", None)
        .await
        .unwrap();
    let _video = video;
    let http = reqwest::Client::builder()
        .timeout(Duration::from_secs(3))
        .build()
        .unwrap();
    let mut identity = None;
    let mut viewer_ufrag = None;
    let mut selected_pair = String::new();
    let mut native = Some(native);
    let mut running = None;
    let viewer_key = [0x55; 32];
    let mut record_sender = lumina_crypto::Encryptor::new(&viewer_key);

    for generation in [0u32, 1, 2] {
        if generation > 0 {
            viewer.restart_ice().await.unwrap();
        }
        let offer = viewer.create_offer(None).await.unwrap();
        viewer.set_local_description(offer).await.unwrap();
        let sdp = tokio::time::timeout(Duration::from_secs(10), async {
            loop {
                let sdp = viewer.local_description().await.unwrap().sdp;
                if sdp.contains("a=candidate:") && sdp.contains("a=end-of-candidates") {
                    break sdp;
                }
                tokio::time::sleep(Duration::from_millis(50)).await;
            }
        })
        .await
        .expect("viewer candidate gathering");
        let ufrag = sdp
            .lines()
            .find(|line| line.starts_with("a=ice-ufrag:"))
            .unwrap()
            .to_string();
        if let Some(previous) = viewer_ufrag.replace(ufrag.clone()) {
            assert_ne!(ufrag, previous);
        }
        http.post(&signal).json(&serde_json::json!({
            "sessionId":"rtc-restart", "token":"rtc-viewer", "role":"offer", "generation":generation, "sdp":sdp
        })).send().await.unwrap().error_for_status().unwrap();
        let answer = tokio::time::timeout(Duration::from_secs(20), async {
            loop {
                let response = http
                    .get(format!("{signal}?sessionId=rtc-restart&role=answer"))
                    .bearer_auth("rtc-viewer")
                    .send()
                    .await
                    .unwrap();
                if let Ok(response) = response.error_for_status() {
                    let answer: Value = response.json().await.unwrap();
                    if answer["generation"] == generation {
                        assert_eq!(answer["restartSupported"], true);
                        break answer["sdp"].as_str().unwrap().to_string();
                    }
                }
                tokio::time::sleep(Duration::from_millis(150)).await;
            }
        })
        .await
        .unwrap_or_else(|error| panic!("native host answer for generation {generation}: {error}"));
        let binding = dtls_channel_binding(&sdp, &answer).unwrap();
        if let Some(initial) = identity.replace(binding) {
            assert_eq!(binding, initial);
        }
        viewer
            .set_remote_description(RTCSessionDescription::answer(answer).unwrap())
            .await
            .unwrap();
        if generation == 0 {
            let mut seen = std::collections::HashSet::new();
            tokio::time::timeout(Duration::from_secs(10), async {
                while control.ready_state().await.unwrap()
                    != webrtc::data_channel::RTCDataChannelState::Open
                {
                    let response = http
                        .get(format!("{signal}?sessionId=rtc-restart&role=ice"))
                        .bearer_auth("rtc-viewer")
                        .send()
                        .await
                        .unwrap();
                    if let Ok(response) = response.error_for_status() {
                        let ice: Value = response.json().await.unwrap();
                        for entry in ice["candidates"].as_array().unwrap() {
                            let candidate = entry["candidate"].as_str().unwrap();
                            if entry["role"] == "host" && seen.insert(candidate.to_string()) {
                                viewer
                                    .add_ice_candidate(
                                        webrtc::peer_connection::RTCIceCandidateInit {
                                            candidate: candidate.into(),
                                            sdp_mid: entry["sdpMid"].as_str().map(str::to_owned),
                                            sdp_mline_index: entry["sdpMLineIndex"]
                                                .as_u64()
                                                .map(|value| value as u16),
                                            username_fragment: None,
                                            url: None,
                                        },
                                    )
                                    .await
                                    .unwrap();
                            }
                        }
                    }
                    tokio::time::sleep(Duration::from_millis(100)).await;
                }
            })
            .await
            .expect("open original data channel");
            running = Some(
                tokio::time::timeout(Duration::from_secs(5), native.take().unwrap())
                    .await
                    .unwrap()
                    .unwrap()
                    .unwrap(),
            );
            running
                .as_ref()
                .unwrap()
                .enable_control_crypto(&[0x77; 32], &viewer_key)
                .unwrap();
        }
        selected_pair = tokio::time::timeout(Duration::from_secs(12), async {
            // An already open SCTP channel can queue a record before the new
            // ICE pair is selected. Wait for the newly negotiated route.
            loop {
                let stats = viewer
                    .get_stats(
                        std::time::Instant::now(),
                        webrtc::peer_connection::StatsSelector::None,
                    )
                    .await;
                if let Some(transport) = stats.transport()
                    && !transport.selected_candidate_pair_id.is_empty()
                    && selected_pair != transport.selected_candidate_pair_id
                {
                    break transport.selected_candidate_pair_id.clone();
                }
                tokio::time::sleep(Duration::from_millis(50)).await;
            }
        })
        .await
        .unwrap_or_else(|error| panic!("no selected pair for generation {generation}: {error}"));
        let payload = lumina_core::control::ControlMessage::input(format!(
            "same-channel-generation-{generation}"
        ))
        .encode();
        control
            .send(record_sender.encrypt(&payload).unwrap().as_slice().into())
            .await
            .unwrap();
        assert_eq!(
            tokio::time::timeout(
                Duration::from_secs(5),
                running.as_ref().unwrap().recv_control()
            )
            .await
            .unwrap_or_else(|error| panic!(
                "read encrypted control in generation {generation}: {error}"
            ))
            .unwrap(),
            payload
        );
    }
    viewer.close().await.unwrap();
    relay.abort();
}
