//! Regression tests for the relay hardening pass: signaling roles, bounded
//! transfers and pending sessions, owner-only password rotation, global
//! fair-share admission, support-code guessing limits, bounded ephemeral maps
//! and the SSO `/verify` nonce.

use axum::body::Body;
use axum::http::{Request, StatusCode};
use http_body_util::BodyExt;
use serde_json::Value;
use tower::ServiceExt;

use lumina_relay::routes::{build_router, test_state};

async fn send(app: &axum::Router, request: Request<Body>) -> (StatusCode, Value) {
    let response = app.clone().oneshot(request).await.unwrap();
    let status = response.status();
    let bytes = response.into_body().collect().await.unwrap().to_bytes();
    (
        status,
        serde_json::from_slice(&bytes).unwrap_or(Value::Null),
    )
}

async fn post_json(app: &axum::Router, uri: &str, body: Value) -> (StatusCode, Value) {
    send(
        app,
        Request::builder()
            .method("POST")
            .uri(uri)
            .header("content-type", "application/json")
            .header("host", "relay.test:8080")
            .body(Body::from(body.to_string()))
            .unwrap(),
    )
    .await
}

/// POST as if from the TCP peer `peer` (no trusted proxy is configured, so
/// the relay keys rate limits by this address).
async fn post_json_from(
    app: &axum::Router,
    uri: &str,
    peer: &str,
    body: Value,
) -> (StatusCode, Value) {
    let peer: std::net::SocketAddr = format!("{peer}:40000").parse().unwrap();
    let mut request = Request::builder()
        .method("POST")
        .uri(uri)
        .header("content-type", "application/json")
        .body(Body::from(body.to_string()))
        .unwrap();
    request
        .extensions_mut()
        .insert(axum::extract::ConnectInfo(peer));
    send(app, request).await
}

async fn get_json(app: &axum::Router, uri: &str, token: &str) -> (StatusCode, Value) {
    send(
        app,
        Request::builder()
            .method("GET")
            .uri(uri)
            .header("authorization", format!("Bearer {token}"))
            .header("host", "relay.test:8080")
            .body(Body::empty())
            .unwrap(),
    )
    .await
}

/// Register a device and mark it online. Returns (id, password, token).
async fn register_online(app: &axum::Router, name: &str) -> (String, String, String) {
    let (status, json) = post_json(
        app,
        "/v1/devices/register",
        serde_json::json!({ "name": name, "platform": "macos" }),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "register failed: {json}");
    let id = json["deviceId"].as_str().unwrap().to_string();
    let password = json["password"].as_str().unwrap().to_string();
    let token = json["token"].as_str().unwrap().to_string();
    let (status, _) = post_json(
        app,
        "/v1/devices/heartbeat",
        serde_json::json!({ "deviceId": id, "token": token }),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    (id, password, token)
}

/// Open a viewer session with the device password. Returns (sessionId, viewer token).
async fn connect(app: &axum::Router, device_id: &str, password: &str) -> (String, String) {
    let (status, json) = post_json(
        app,
        "/v1/devices/connect",
        serde_json::json!({ "deviceId": device_id, "password": password }),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "connect failed: {json}");
    (
        json["sessionId"].as_str().unwrap().to_string(),
        json["token"].as_str().unwrap().to_string(),
    )
}

/// The host-role token the device's pending poll hands out for `session_id`.
async fn host_token_for(
    app: &axum::Router,
    device_id: &str,
    device_token: &str,
    session_id: &str,
) -> String {
    let (status, json) = get_json(
        app,
        &format!("/v1/devices/pending?deviceId={device_id}&all=true"),
        device_token,
    )
    .await;
    assert_eq!(status, StatusCode::OK, "pending failed: {json}");
    json["sessions"]
        .as_array()
        .unwrap()
        .iter()
        .find(|s| s["sessionId"] == session_id)
        .and_then(|s| s["sessionToken"].as_str())
        .expect("pending session listed")
        .to_string()
}

fn signal(session_id: &str, token: &str, role: &str, sdp: &str) -> Value {
    serde_json::json!({ "sessionId": session_id, "token": token, "role": role, "sdp": sdp })
}

// ── A. Signaling roles ──────────────────────────────────────────────────────

#[tokio::test]
async fn legacy_session_mint_cannot_bypass_second_factor_or_enterprise_admission() {
    let state = test_state();
    let app = build_router(state.clone(), false);
    let (device, password, _) = register_online(&app, "legacy-admission-host").await;
    let secret = lumina_relay::auth::generate_totp_secret();
    state.store.set_device_totp(&device, Some(&secret)).unwrap();

    let (canonical, _) = post_json(
        &app,
        "/v1/devices/connect",
        serde_json::json!({ "deviceId": device, "password": password }),
    )
    .await;
    assert_eq!(canonical, StatusCode::UNAUTHORIZED);
    let (status, body) = post_json(
        &app,
        "/v1/sessions",
        serde_json::json!({ "hostId": device, "password": password }),
    )
    .await;
    assert_eq!(status, StatusCode::GONE);
    assert!(body.get("token").is_none());
    assert!(state.ephemeral.read().sessions.is_empty());

    state.store.set_device_totp(&device, None).unwrap();
    state
        .sso_store
        .link_device(
            &device,
            &lumina_relay::sso::OidcClaims {
                subject: "isolated-owner".into(),
                email: None,
                groups: vec!["isolated-group".into()],
            },
        )
        .unwrap();
    let (canonical, _) = post_json(
        &app,
        "/v1/devices/connect",
        serde_json::json!({ "deviceId": device, "password": password }),
    )
    .await;
    assert_eq!(canonical, StatusCode::FORBIDDEN);
    let (status, body) = post_json(
        &app,
        "/v1/sessions",
        serde_json::json!({ "hostId": device, "password": password }),
    )
    .await;
    assert_eq!(status, StatusCode::GONE);
    assert!(body.get("token").is_none());
    assert!(state.ephemeral.read().sessions.is_empty());
}

#[tokio::test]
async fn only_the_viewer_offers_only_the_host_answers_and_sdp_is_write_once() {
    let app = build_router(test_state(), false);
    let (device_id, password, device_token) = register_online(&app, "roles-host").await;
    let (session_id, viewer) = connect(&app, &device_id, &password).await;
    let host = host_token_for(&app, &device_id, &device_token, &session_id).await;
    assert_ne!(
        host, viewer,
        "the pending poll must not leak the viewer token"
    );

    // The host token cannot write the offer; the viewer token can.
    let (status, json) = post_json(
        &app,
        "/v1/webrtc/signal",
        signal(&session_id, &host, "offer", "v=0 forged"),
    )
    .await;
    assert_eq!(status, StatusCode::FORBIDDEN);
    assert_eq!(json["code"], "signal_role_forbidden");
    let offer = signal(&session_id, &viewer, "offer", "v=0 offer");
    assert_eq!(
        post_json(&app, "/v1/webrtc/signal", offer.clone()).await.0,
        StatusCode::OK
    );
    // An identical retry is idempotent; a different offer is refused.
    assert_eq!(
        post_json(&app, "/v1/webrtc/signal", offer).await.0,
        StatusCode::OK
    );
    let (status, json) = post_json(
        &app,
        "/v1/webrtc/signal",
        signal(&session_id, &viewer, "offer", "v=0 replaced"),
    )
    .await;
    assert_eq!(status, StatusCode::CONFLICT);
    assert_eq!(json["code"], "signal_already_set");

    // The viewer token cannot write the answer; the host token can, once.
    let (status, json) = post_json(
        &app,
        "/v1/webrtc/signal",
        signal(&session_id, &viewer, "answer", "v=0 forged"),
    )
    .await;
    assert_eq!(status, StatusCode::FORBIDDEN);
    assert_eq!(json["code"], "signal_role_forbidden");
    assert_eq!(
        post_json(
            &app,
            "/v1/webrtc/signal",
            signal(&session_id, &host, "answer", "v=0 answer")
        )
        .await
        .0,
        StatusCode::OK
    );
    assert_eq!(
        post_json(
            &app,
            "/v1/webrtc/signal",
            signal(&session_id, &host, "answer", "v=0 second")
        )
        .await
        .0,
        StatusCode::CONFLICT
    );

    // Both sides read what the other wrote.
    let (status, json) = get_json(
        &app,
        &format!("/v1/webrtc/signal?sessionId={session_id}&role=offer"),
        &host,
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(json["sdp"], "v=0 offer");
    let (status, json) = get_json(
        &app,
        &format!("/v1/webrtc/signal?sessionId={session_id}&role=answer"),
        &viewer,
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(json["sdp"], "v=0 answer");

    // Unknown roles are a clear client error, not a silent no-op.
    let (status, json) = post_json(
        &app,
        "/v1/webrtc/signal",
        signal(&session_id, &viewer, "renegotiate", "v=0"),
    )
    .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert_eq!(json["code"], "signal_role_unknown");
}

#[tokio::test]
async fn host_token_may_close_but_not_transfer_the_session() {
    let app = build_router(test_state(), false);
    let (device_id, password, device_token) = register_online(&app, "close-host").await;
    let (target_id, _, _) = register_online(&app, "target").await;
    let (session_id, _viewer) = connect(&app, &device_id, &password).await;
    let host = host_token_for(&app, &device_id, &device_token, &session_id).await;

    let (status, json) = post_json(
        &app,
        &format!("/v1/sessions/{session_id}/transfer"),
        serde_json::json!({ "token": host, "targetDeviceId": target_id }),
    )
    .await;
    assert_eq!(status, StatusCode::FORBIDDEN);
    assert_eq!(json["code"], "transfer_role_forbidden");

    // The browser host retires rooms with the token it was handed, and a
    // repeated close stays idempotent for it.
    for _ in 0..2 {
        let (status, json) = post_json(
            &app,
            &format!("/v1/sessions/{session_id}/close"),
            serde_json::json!({ "token": host }),
        )
        .await;
        assert_eq!(status, StatusCode::OK, "{json}");
    }
}

#[tokio::test]
async fn pre_role_ledger_rows_get_a_distinct_host_token_after_restart() {
    use lumina_relay::util::{hydrate_open_sessions, now_epoch};

    let state = test_state();
    let app = build_router(state.clone(), false);
    let (device_id, _password, device_token) = register_online(&app, "legacy-host").await;
    // A row written by a relay that predates host tokens.
    state
        .store
        .insert_session("legacy", &device_id, "legacy-viewer", "WEBRTC", now_epoch())
        .unwrap();
    assert_eq!(hydrate_open_sessions(&state).unwrap(), 1);
    let host = host_token_for(&app, &device_id, &device_token, "legacy").await;
    assert_ne!(host, "legacy-viewer");
    assert!(!host.is_empty());
    // The minted token is durable and authorizes the host side only.
    let row = state.store.get_session("legacy").unwrap().unwrap();
    assert_eq!(row.host_token, host);
    assert_eq!(
        post_json(
            &app,
            "/v1/webrtc/signal",
            signal("legacy", "legacy-viewer", "answer", "v=0")
        )
        .await
        .0,
        StatusCode::FORBIDDEN
    );
    assert_eq!(
        post_json(
            &app,
            "/v1/webrtc/signal",
            signal("legacy", &host, "answer", "v=0")
        )
        .await
        .0,
        StatusCode::OK
    );
}

// ── B. Bounded transfers and pending sessions ───────────────────────────────

#[tokio::test]
async fn a_device_cannot_accumulate_more_open_sessions_than_the_cap() {
    use lumina_relay::state::{MAX_SESSIONS_PER_DEVICE, SessionCredentials};
    use lumina_relay::util::{now_epoch, reserve_session};

    let state = test_state();
    let app = build_router(state.clone(), false);
    let (device_id, password, device_token) = register_online(&app, "capped-host").await;
    {
        let mut e = state.ephemeral.write();
        for index in 0..MAX_SESSIONS_PER_DEVICE {
            reserve_session(
                &mut e,
                &format!("filler-{index}"),
                &device_id,
                &SessionCredentials::mint(),
                "WEBRTC",
                now_epoch(),
            )
            .expect("below the cap");
            e.publish_open(&format!("filler-{index}"));
        }
    }
    let (status, json) = post_json(
        &app,
        "/v1/devices/connect",
        serde_json::json!({ "deviceId": device_id, "password": password }),
    )
    .await;
    assert_eq!(status, StatusCode::TOO_MANY_REQUESTS);
    assert_eq!(json["code"], "device_session_cap");
    // The host's pending list stays well inside its own 128-row budget.
    let (status, json) = get_json(
        &app,
        &format!("/v1/devices/pending?deviceId={device_id}&all=true"),
        &device_token,
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(
        json["sessions"].as_array().unwrap().len(),
        MAX_SESSIONS_PER_DEVICE
    );
    const { assert!(MAX_SESSIONS_PER_DEVICE * 4 <= 128) };
}

#[tokio::test]
async fn transfers_are_one_at_a_time_and_cannot_be_chained() {
    let state = test_state();
    let app = build_router(state.clone(), false);
    let (device_id, password, _device_token) = register_online(&app, "handoff-host").await;
    let (target_id, _, target_token) = register_online(&app, "handoff-target").await;
    let (session_id, viewer) = connect(&app, &device_id, &password).await;
    let transfer =
        |token: &str| serde_json::json!({ "token": token, "targetDeviceId": target_id.clone() });
    let uri = format!("/v1/sessions/{session_id}/transfer");

    let (status, first) = post_json(&app, &uri, transfer(&viewer)).await;
    assert_eq!(status, StatusCode::OK, "{first}");
    // A second handoff of the same session while the first is pending.
    let (status, json) = post_json(&app, &uri, transfer(&viewer)).await;
    assert_eq!(status, StatusCode::CONFLICT);
    assert_eq!(json["code"], "transfer_pending");
    // The minted session cannot be handed on before its target accepted.
    let minted = first["newSessionId"].as_str().unwrap();
    let minted_token = first["newSessionToken"].as_str().unwrap();
    let (status, json) = post_json(
        &app,
        &format!("/v1/sessions/{minted}/transfer"),
        transfer(minted_token),
    )
    .await;
    assert_eq!(status, StatusCode::CONFLICT);
    assert_eq!(json["code"], "transfer_pending");
    // The rule holds from the durable ledger alone (relay restart).
    state.ephemeral.write().pending_transfers.clear();
    assert_eq!(
        post_json(&app, &uri, transfer(&viewer)).await.0,
        StatusCode::CONFLICT
    );

    // Once the target resolves the handoff, the session may transfer again.
    let transfer_id = first["transferId"].as_str().unwrap();
    let (status, _) = post_json(
        &app,
        &format!("/v1/sessions/transfer/{transfer_id}/decline"),
        serde_json::json!({ "token": target_token }),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(
        post_json(&app, &uri, transfer(&viewer)).await.0,
        StatusCode::OK
    );
}

#[tokio::test]
async fn unanswered_transfers_expire_with_their_minted_session() {
    use lumina_relay::util::{evict_state, forget_session};

    let state = test_state();
    let app = build_router(state.clone(), false);
    let (device_id, password, _device_token) = register_online(&app, "expiry-host").await;
    let (target_id, _, target_token) = register_online(&app, "expiry-target").await;
    let (session_id, viewer) = connect(&app, &device_id, &password).await;
    let (status, json) = post_json(
        &app,
        &format!("/v1/sessions/{session_id}/transfer"),
        serde_json::json!({ "token": viewer, "targetDeviceId": target_id }),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let transfer_id = json["transferId"].as_str().unwrap().to_string();
    let minted = json["newSessionId"].as_str().unwrap().to_string();

    // Accepting after the minted session was reaped is refused, not a
    // hand-out of dead credentials.
    forget_session(&mut state.ephemeral.write(), &minted);
    state.store.end_session(&minted, 1.0).unwrap();
    let (status, json) = post_json(
        &app,
        &format!("/v1/sessions/transfer/{transfer_id}/accept"),
        serde_json::json!({ "token": target_token }),
    )
    .await;
    assert_eq!(status, StatusCode::GONE);
    assert_eq!(json["code"], "transfer_expired");

    // A second handoff whose minted session dies is swept by eviction.
    let (status, json) = post_json(
        &app,
        &format!("/v1/sessions/{session_id}/transfer"),
        serde_json::json!({ "token": viewer, "targetDeviceId": target_id }),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{json}");
    let second = json["transferId"].as_str().unwrap().to_string();
    let minted = json["newSessionId"].as_str().unwrap().to_string();
    forget_session(&mut state.ephemeral.write(), &minted);
    evict_state(&state);
    assert!(state.ephemeral.read().pending_transfers.is_empty());
    assert_eq!(
        state.store.get_transfer(&second).unwrap().unwrap().status,
        "expired"
    );
    let (status, json) = get_json(
        &app,
        &format!("/v1/sessions/transfer/incoming?deviceId={target_id}"),
        &target_token,
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(json["count"], 0);
}

// ── C. Password rotation is an owner action ─────────────────────────────────

async fn rotate(
    app: &axum::Router,
    device_id: &str,
    password: &str,
    bearer: Option<&str>,
) -> (StatusCode, Value) {
    let mut request = Request::builder()
        .method("POST")
        .uri("/v1/devices/connect?rotate_password=true")
        .header("content-type", "application/json");
    if let Some(bearer) = bearer {
        request = request.header("authorization", format!("Bearer {bearer}"));
    }
    send(
        app,
        request
            .body(Body::from(
                serde_json::json!({ "deviceId": device_id, "password": password }).to_string(),
            ))
            .unwrap(),
    )
    .await
}

#[tokio::test]
async fn a_viewer_that_knows_the_password_cannot_rotate_it() {
    use lumina_relay::auth::verify_password;

    let state = test_state();
    let app = build_router(state.clone(), false);
    let (device_id, password, device_token) = register_online(&app, "rotation-host").await;
    // An admitted viewer has the password and a session token, not the
    // device owner token.
    let (_session_id, viewer_token) = connect(&app, &device_id, &password).await;
    for bearer in [None, Some(viewer_token.as_str()), Some("not-a-token")] {
        let (status, json) = rotate(&app, &device_id, &password, bearer).await;
        assert_eq!(status, StatusCode::FORBIDDEN, "{bearer:?}: {json}");
        assert_eq!(json["code"], "rotation_requires_owner");
        assert!(json.get("newPassword").is_none());
    }
    let device = state.store.get_device(&device_id).unwrap().unwrap();
    assert!(verify_password(&password, &device.password_hash));
    // Refused rotations open no session.
    assert_eq!(
        lumina_relay::util::device_session_count(&state.ephemeral.read(), &device_id),
        1
    );

    // The owner rotates with its device token.
    let (status, json) = rotate(&app, &device_id, &password, Some(&device_token)).await;
    assert_eq!(status, StatusCode::OK, "{json}");
    let fresh = json["newPassword"].as_str().unwrap();
    let device = state.store.get_device(&device_id).unwrap().unwrap();
    assert!(verify_password(fresh, &device.password_hash));
    assert!(!verify_password(&password, &device.password_hash));
    let (_rotated_session, _rotated_viewer_token) = connect(&app, &device_id, fresh).await;
}

// ── E. Support-code guessing ────────────────────────────────────────────────

async fn mint_code(app: &axum::Router, device_id: &str, device_token: &str) -> String {
    let (status, json) = post_json(
        app,
        "/v1/devices/support-code",
        serde_json::json!({ "deviceId": device_id, "token": device_token }),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{json}");
    assert_eq!(json["expiresInSec"], 600, "support codes live ten minutes");
    json["code"].as_str().unwrap().to_string()
}

fn wrong_code(code: &str) -> String {
    // Any other 6-digit value.
    let n: u32 = code.parse().unwrap();
    format!("{:06}", (n + 1) % 1_000_000)
}

#[tokio::test]
async fn failed_redemptions_spend_the_source_failure_budget() {
    use lumina_relay::state::RATE_MAX_AUTH_FAILURES;

    let state = test_state();
    let app = build_router(state.clone(), false);
    let (device_id, _password, device_token) = register_online(&app, "support-host").await;
    let code = mint_code(&app, &device_id, &device_token).await;
    // Bring the source to one failure short of its budget with bad session
    // tokens, then fail one redemption.
    for _ in 0..RATE_MAX_AUTH_FAILURES - 1 {
        let (status, _) = post_json(
            &app,
            "/v1/webrtc/signal",
            signal("no-such-session", "wrong", "offer", "v=0"),
        )
        .await;
        assert_eq!(status, StatusCode::UNAUTHORIZED);
    }
    let (status, _) = post_json(
        &app,
        "/v1/devices/support-connect",
        serde_json::json!({ "code": wrong_code(&code) }),
    )
    .await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);
    // The failed redemption was counted: now even the right code is refused
    // before it is looked at (and so is not consumed).
    let (status, _) = post_json(
        &app,
        "/v1/devices/support-connect",
        serde_json::json!({ "code": code }),
    )
    .await;
    assert_eq!(status, StatusCode::TOO_MANY_REQUESTS);
    let (status, json) = post_json_from(
        &app,
        "/v1/devices/support-connect",
        "198.51.100.77",
        serde_json::json!({ "code": code }),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{json}");
}

#[tokio::test]
async fn distributed_guessing_is_bounded_relay_wide() {
    use lumina_relay::state::GLOBAL_SUPPORT_FAILURE_BUDGET;

    let state = test_state();
    let app = build_router(state.clone(), false);
    let (device_id, _password, device_token) = register_online(&app, "support-host").await;
    let code = mint_code(&app, &device_id, &device_token).await;
    // One guess from each of many sources: no per-source budget trips...
    for index in 0..GLOBAL_SUPPORT_FAILURE_BUDGET {
        let (status, _) = post_json_from(
            &app,
            "/v1/devices/support-connect",
            &format!("203.0.{}.{}", index / 200, 1 + index % 200),
            serde_json::json!({ "code": wrong_code(&code) }),
        )
        .await;
        assert_eq!(status, StatusCode::UNAUTHORIZED);
    }
    // ...but the relay-wide failure budget does, for every source.
    let (status, json) = post_json_from(
        &app,
        "/v1/devices/support-connect",
        "192.0.2.10",
        serde_json::json!({ "code": code }),
    )
    .await;
    assert_eq!(status, StatusCode::TOO_MANY_REQUESTS);
    assert_eq!(json["code"], "support_code_throttled");
    // The refused attempt did not consume the code.
    assert!(state.store.support_code_exists(&code).unwrap());
}

#[tokio::test]
async fn minting_a_code_revokes_the_oldest_beyond_the_per_device_cap() {
    use lumina_relay::state::MAX_LIVE_SUPPORT_CODES_PER_DEVICE;

    let app = build_router(test_state(), false);
    let (device_id, _password, device_token) = register_online(&app, "support-host").await;
    let mut codes = Vec::new();
    for _ in 0..=MAX_LIVE_SUPPORT_CODES_PER_DEVICE {
        codes.push(mint_code(&app, &device_id, &device_token).await);
        // Distinct expiry instants keep "oldest" well defined.
        tokio::time::sleep(std::time::Duration::from_millis(2)).await;
    }
    let (status, _) = post_json(
        &app,
        "/v1/devices/support-connect",
        serde_json::json!({ "code": codes[0] }),
    )
    .await;
    assert_eq!(
        status,
        StatusCode::UNAUTHORIZED,
        "the oldest code is revoked"
    );
    let (status, json) = post_json(
        &app,
        "/v1/devices/support-connect",
        serde_json::json!({ "code": codes.last().unwrap() }),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{json}");
}

// ── F. Every growing relay map is bounded ───────────────────────────────────

#[tokio::test]
async fn direct_sessions_follow_device_presence_after_the_webrtc_signaling_deadline() {
    use lumina_relay::state::{ONLINE_TIMEOUT_SEC, SESSION_UNSIGNALED_EVICTION_SEC};
    use lumina_relay::util::{evict_state, hydrate_open_sessions, now_epoch};

    let state = test_state();
    let app = build_router(state.clone(), false);
    let (device_id, _, _) = register_online(&app, "direct-host").await;
    let started = now_epoch() - ONLINE_TIMEOUT_SEC - SESSION_UNSIGNALED_EVICTION_SEC - 1.0;
    for transport in ["QUIC", "MoQ", "WEBRTC"] {
        state
            .store
            .insert_session(transport, &device_id, "viewer", transport, started)
            .unwrap();
    }
    hydrate_open_sessions(&state).unwrap();

    evict_state(&state);
    for transport in ["QUIC", "MoQ"] {
        assert!(state.ephemeral.read().session(transport).is_some());
    }
    assert!(state.ephemeral.read().session("WEBRTC").is_none());

    state
        .store
        .set_device_last_seen(&device_id, started)
        .unwrap();
    evict_state(&state);
    assert!(state.store.list_open_sessions().unwrap().is_empty());
}

#[tokio::test]
async fn eviction_drops_orphans_idle_queue_entries_and_uncollected_promotions() {
    use lumina_relay::state::{
        PROMOTED_PICKUP_TTL_SEC, PromotedSession, QUEUED_VIEWER_IDLE_TTL_SEC, QueuedViewer,
        SessionCredentials, WebRtcRoom,
    };
    use lumina_relay::util::{evict_state, now_epoch, reserve_session};

    let state = test_state();
    let app = build_router(state.clone(), false);
    let (device_id, _password, _token) = register_online(&app, "bounded-host").await;
    let now = now_epoch();
    let queued = |id: &str, last_seen: f64| QueuedViewer {
        viewer_id: id.into(),
        queued_at: now - 1000.0,
        token: format!("{id}-token"),
        transport: "WEBRTC".into(),
        viewer_ip_hash: String::new(),
        last_seen,
    };
    let promoted = |session: &str, promoted_at: f64| PromotedSession {
        session_id: session.into(),
        token: "t".into(),
        viewer_token: "v".into(),
        promoted_at,
    };
    {
        let mut e = state.ephemeral.write();
        reserve_session(
            &mut e,
            "live",
            &device_id,
            &SessionCredentials::mint(),
            "WEBRTC",
            now,
        )
        .unwrap();
        e.publish_open("live");
        e.session_mut("live").unwrap().signaled = true;
        // A closing session retains its one entry until the durable close completes.
        reserve_session(
            &mut e,
            "orphan",
            "retired-device",
            &SessionCredentials::mint(),
            "WEBRTC",
            now,
        )
        .unwrap();
        let orphan = e.sessions.get_mut("orphan").unwrap();
        orphan.phase = lumina_relay::state::SessionPhase::Closing { ended_at: now };
        orphan.e2ee_secret = Some("retired secret".into());
        orphan.room = Some(WebRtcRoom {
            last_activity: now,
            ..Default::default()
        });
        e.viewer_queues.insert(
            device_id.clone(),
            vec![
                queued("gone", now - QUEUED_VIEWER_IDLE_TTL_SEC - 1.0),
                queued("polling", now),
            ],
        );
        e.viewer_queues.insert(
            "other-device".into(),
            vec![queued("gone-too", now - QUEUED_VIEWER_IDLE_TTL_SEC - 1.0)],
        );
        e.promoted_viewers.insert(
            "stale".into(),
            promoted("live", now - PROMOTED_PICKUP_TTL_SEC - 1.0),
        );
        e.promoted_viewers
            .insert("dead-session".into(), promoted("closed", now));
        e.promoted_viewers
            .insert("fresh".into(), promoted("live", now));
    }

    evict_state(&state);

    let e = state.ephemeral.read();
    assert!(!e.session("live").unwrap().credentials.host.is_empty());
    assert!(!e.sessions.contains_key("orphan"));
    let queue = e.viewer_queues.get(&device_id).expect("queue kept");
    assert_eq!(queue.len(), 1);
    assert_eq!(queue[0].viewer_id, "polling");
    assert!(!e.viewer_queues.contains_key("other-device"));
    let mut promotions: Vec<_> = e.promoted_viewers.keys().cloned().collect();
    promotions.sort();
    assert_eq!(promotions, ["fresh"]);
}

#[test]
fn the_relay_refuses_sessions_beyond_its_total_capacity() {
    use lumina_relay::state::{MAX_OPEN_SESSIONS, SessionCredentials};
    use lumina_relay::util::{SessionRefusal, reserve_session};

    let state = test_state();
    let mut e = state.ephemeral.write();
    use lumina_relay::state::{LiveSession, SessionPhase};
    let credentials = SessionCredentials::mint();
    for index in 0..MAX_OPEN_SESSIONS {
        e.sessions.insert(
            format!("s{index}"),
            LiveSession {
                device_id: format!("device-{index}"),
                credentials: credentials.clone(),
                transport: "WEBRTC".into(),
                phase: SessionPhase::Open,
                created_at: 0.0,
                last_activity: 0.0,
                signaled: false,
                e2ee_secret: None,
                room: None,
            },
        );
    }
    assert_eq!(
        reserve_session(
            &mut e,
            "one-more",
            "fresh-device",
            &SessionCredentials::mint(),
            "WEBRTC",
            0.0
        ),
        Err(SessionRefusal::RelayCap)
    );
}

#[tokio::test]
async fn offline_admission_does_not_consume_a_totp_step() {
    let state = test_state();
    let app = build_router(state.clone(), false);
    let (device_id, password, device_token) = register_online(&app, "totp-offline-host").await;
    let secret = lumina_relay::auth::generate_totp_secret();
    state
        .store
        .set_device_totp(&device_id, Some(&secret))
        .unwrap();
    let now = lumina_relay::util::now_epoch() as u64;
    let code = lumina_relay::auth::totp_code(&secret, now).unwrap();
    let request =
        serde_json::json!({ "deviceId": device_id, "password": password, "totpCode": code });

    state
        .store
        .set_device_last_seen(&device_id, lumina_relay::util::now_epoch() - 120.0)
        .unwrap();
    let (status, _) = post_json(&app, "/v1/devices/connect", request.clone()).await;
    assert_eq!(status, StatusCode::NOT_FOUND);
    assert!(
        !state
            .ephemeral
            .read()
            .totp_last_steps
            .contains_key(&device_id)
    );

    let (status, _) = post_json(
        &app,
        "/v1/devices/heartbeat",
        serde_json::json!({ "deviceId": device_id, "token": device_token }),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let (status, json) = post_json(&app, "/v1/devices/connect", request.clone()).await;
    assert_eq!(status, StatusCode::OK, "{json}");

    let (status, json) = post_json(&app, "/v1/devices/connect", request).await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);
    assert_eq!(json["code"], "totp_reused");
}

async fn get_response(app: &axum::Router, uri: &str) -> axum::response::Response {
    app.clone()
        .oneshot(
            Request::builder()
                .method("GET")
                .uri(uri)
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap()
}

#[tokio::test]
async fn sso_callback_provider_and_missing_code_errors_redirect_instead_of_failing_extraction() {
    let app = build_router(sso_state(), false);

    let response = get_response(&app, "/v1/auth/sso/callback?error=access_denied").await;
    assert_eq!(response.status(), StatusCode::SEE_OTHER);
    assert_eq!(
        response.headers().get("location").unwrap(),
        "/?sso_error=provider"
    );

    let response = get_response(&app, "/v1/auth/sso/callback").await;
    assert_eq!(response.status(), StatusCode::SEE_OTHER);
    assert_eq!(
        response.headers().get("location").unwrap(),
        "/?sso_error=exchange"
    );
}

#[tokio::test]
async fn sso_callback_is_rate_limited() {
    use lumina_relay::state::RATE_MAX_DEFAULT;

    let app = build_router(sso_state(), false);
    for _ in 0..RATE_MAX_DEFAULT {
        let response = get_response(&app, "/v1/auth/sso/callback").await;
        assert_eq!(response.status(), StatusCode::SEE_OTHER);
    }
    let response = get_response(&app, "/v1/auth/sso/callback").await;
    assert_eq!(response.status(), StatusCode::TOO_MANY_REQUESTS);
}

// ── G. SSO /verify binds a single-use relay nonce ───────────────────────────

const IDP: &str = "https://idp.example.com";
const CLIENT_ID: &str = "relay-client";
const CLIENT_SECRET: &str = "an-hs256-client-secret-of-32-bytes!";

fn sso_state() -> lumina_relay::state::AppState {
    use lumina_relay::sso::{OidcConfig, OidcProvider};
    let provider = OidcProvider::new(OidcConfig {
        issuer_url: IDP.into(),
        client_id: CLIENT_ID.into(),
        client_secret: CLIENT_SECRET.into(),
        redirect_url: "https://relay.example.com/v1/auth/sso/callback".into(),
    })
    .unwrap();
    // HS256 ID tokens are verified with the client secret, so the test needs
    // no JWKS and no network.
    provider.install_discovery_for_tests(serde_json::json!({
        "issuer": IDP,
        "authorization_endpoint": format!("{IDP}/authorize"),
        "token_endpoint": format!("{IDP}/token"),
        "jwks_uri": format!("{IDP}/jwks"),
        "response_types_supported": ["code"],
        "subject_types_supported": ["public"],
        "id_token_signing_alg_values_supported": ["HS256"]
    }));
    let mut state = test_state();
    state.oidc = Some(std::sync::Arc::new(provider));
    state
}

/// A valid HS256 ID token for `CLIENT_ID` carrying `nonce` (if any).
fn id_token(nonce: Option<&str>) -> String {
    use base64::Engine;
    let b64 = |bytes: &[u8]| base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(bytes);
    let now = lumina_relay::util::now_epoch() as i64;
    let mut claims = serde_json::json!({
        "iss": IDP, "aud": CLIENT_ID, "sub": "user-1",
        "iat": now, "exp": now + 600, "groups": ["dev"],
    });
    if let Some(nonce) = nonce {
        claims["nonce"] = serde_json::json!(nonce);
    }
    let signing_input = format!(
        "{}.{}",
        b64(br#"{"alg":"HS256","typ":"JWT"}"#),
        b64(claims.to_string().as_bytes())
    );
    let key = ring::hmac::Key::new(ring::hmac::HMAC_SHA256, CLIENT_SECRET.as_bytes());
    let tag = ring::hmac::sign(&key, signing_input.as_bytes());
    format!("{signing_input}.{}", b64(tag.as_ref()))
}

async fn fresh_nonce(app: &axum::Router) -> String {
    let (status, json) = post_json(app, "/v1/auth/sso/nonce", serde_json::json!({})).await;
    assert_eq!(status, StatusCode::OK, "{json}");
    assert_eq!(json["expiresInSec"], 600);
    json["nonce"].as_str().unwrap().to_string()
}

#[tokio::test]
async fn sso_verify_requires_a_single_use_relay_nonce() {
    let app = build_router(sso_state(), false);
    let verify = |token: String, nonce: Option<String>| {
        let mut body = serde_json::json!({ "id_token": token });
        if let Some(nonce) = nonce {
            body["nonce"] = serde_json::json!(nonce);
        }
        body
    };

    // Older clients that send no nonce get a clear, actionable 400.
    let (status, json) = post_json(&app, "/v1/auth/sso/verify", verify(id_token(None), None)).await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert_eq!(json["code"], "sso_nonce_required");

    // Issued nonce, echoed by the IdP in the token: accepted once.
    let nonce = fresh_nonce(&app).await;
    let token = id_token(Some(&nonce));
    let (status, json) = post_json(
        &app,
        "/v1/auth/sso/verify",
        verify(token.clone(), Some(nonce.clone())),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{json}");
    assert!(json["relayToken"].as_str().is_some());
    assert_eq!(json["identity"]["subject"], "user-1");
    // Replaying the same token and nonce fails: the nonce was consumed.
    let (status, json) = post_json(&app, "/v1/auth/sso/verify", verify(token, Some(nonce))).await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);
    assert_eq!(json["code"], "sso_nonce_invalid");

    // A nonce the relay never issued is refused before the token is checked.
    let forged = "attacker-chosen-nonce";
    let (status, json) = post_json(
        &app,
        "/v1/auth/sso/verify",
        verify(id_token(Some(forged)), Some(forged.into())),
    )
    .await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);
    assert_eq!(json["code"], "sso_nonce_invalid");

    // A token bound to another login (different nonce claim, or none) does
    // not verify against a fresh nonce, and that nonce is burned.
    for claim in [Some("some-other-login"), None] {
        let nonce = fresh_nonce(&app).await;
        let (status, json) = post_json(
            &app,
            "/v1/auth/sso/verify",
            verify(id_token(claim), Some(nonce.clone())),
        )
        .await;
        assert_eq!(status, StatusCode::UNAUTHORIZED, "{json}");
        assert!(
            json.get("code").is_none(),
            "token failure, not nonce: {json}"
        );
        let (status, json) = post_json(
            &app,
            "/v1/auth/sso/verify",
            verify(id_token(Some(&nonce)), Some(nonce)),
        )
        .await;
        assert_eq!(status, StatusCode::UNAUTHORIZED);
        assert_eq!(json["code"], "sso_nonce_invalid");
    }
}

// ── H. Signaling fields and connect credentials are bounded ─────────────────

fn ice(session_id: &str, token: &str, candidate: &str) -> Value {
    serde_json::json!({
        "sessionId": session_id, "token": token, "role": "ice", "candidate": candidate,
    })
}

#[tokio::test]
async fn oversized_signal_fields_are_refused_before_they_are_stored() {
    use lumina_relay::state::{MAX_ICE_CANDIDATE_BYTES, MAX_SDP_BYTES};

    let state = test_state();
    let app = build_router(state.clone(), false);
    let (device_id, password, _) = register_online(&app, "big-signal-host").await;
    let (session_id, viewer) = connect(&app, &device_id, &password).await;

    let huge_sdp = format!("v=0\r\n{}", "a".repeat(MAX_SDP_BYTES));
    let (status, json) = post_json(
        &app,
        "/v1/webrtc/signal",
        signal(&session_id, &viewer, "offer", &huge_sdp),
    )
    .await;
    assert_eq!(status, StatusCode::PAYLOAD_TOO_LARGE);
    assert_eq!(json["code"], "signal_too_large");
    let huge_candidate = format!("candidate:{}", "1".repeat(MAX_ICE_CANDIDATE_BYTES));
    let (status, _) = post_json(
        &app,
        "/v1/webrtc/signal",
        ice(&session_id, &viewer, &huge_candidate),
    )
    .await;
    assert_eq!(status, StatusCode::PAYLOAD_TOO_LARGE);
    assert!(
        state
            .ephemeral
            .read()
            .sessions
            .values()
            .all(|session| session.room.is_none())
    );

    // A large but real-sized offer (browsers send a few KiB) still goes through.
    let real_sdp = format!(
        "v=0\r\n{}",
        "a=candidate:1 1 udp 1 1.2.3.4 1 typ host\r\n".repeat(400)
    );
    let (status, _) = post_json(
        &app,
        "/v1/webrtc/signal",
        signal(&session_id, &viewer, "offer", &real_sdp),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
}

#[tokio::test]
async fn one_side_cannot_push_the_other_sides_candidates_out() {
    use lumina_relay::state::MAX_ICE_CANDIDATES;

    let app = build_router(test_state(), false);
    let (device_id, password, device_token) = register_online(&app, "ice-ring-host").await;
    let (session_id, viewer) = connect(&app, &device_id, &password).await;
    let host = host_token_for(&app, &device_id, &device_token, &session_id).await;

    let host_candidate = "candidate:1 1 udp 1 10.0.0.1 1 typ host";
    let (status, _) = post_json(
        &app,
        "/v1/webrtc/signal",
        ice(&session_id, &host, host_candidate),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    for n in 0..MAX_ICE_CANDIDATES + 10 {
        let candidate = format!("candidate:{n} 1 udp 1 10.0.1.1 {n} typ host");
        let (status, _) = post_json(
            &app,
            "/v1/webrtc/signal",
            ice(&session_id, &viewer, &candidate),
        )
        .await;
        assert_eq!(status, StatusCode::OK);
    }

    let (status, json) = get_json(
        &app,
        &format!("/v1/webrtc/signal?sessionId={session_id}&role=ice"),
        &host,
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let entries = json["candidates"].as_array().unwrap();
    let from = |role: &str| entries.iter().filter(|e| e["role"] == role).count();
    assert_eq!(from("host"), 1, "the host's candidate must survive");
    assert_eq!(from("viewer"), MAX_ICE_CANDIDATES);
    // The viewer's own ring dropped its oldest entries, not its newest.
    assert!(entries.iter().any(|e| {
        e["candidate"]
            .as_str()
            .is_some_and(|c| c.starts_with(&format!("candidate:{} ", MAX_ICE_CANDIDATES + 9)))
    }));
    assert!(!entries.iter().any(|e| {
        e["candidate"]
            .as_str()
            .is_some_and(|c| c.starts_with("candidate:0 "))
    }));
}

#[tokio::test]
async fn wrong_connect_passwords_and_2fa_codes_spend_the_failure_budget() {
    use lumina_relay::state::RATE_MAX_AUTH_FAILURES;

    let state = test_state();
    let app = build_router(state.clone(), false);
    let (device_id, password, _) = register_online(&app, "connect-budget-host").await;
    for _ in 0..RATE_MAX_AUTH_FAILURES - 2 {
        let (status, _) = post_json(
            &app,
            "/v1/webrtc/signal",
            signal("no-such-session", "wrong", "offer", "v=0"),
        )
        .await;
        assert_eq!(status, StatusCode::UNAUTHORIZED);
    }
    let (status, _) = post_json(
        &app,
        "/v1/devices/connect",
        serde_json::json!({ "deviceId": device_id, "password": "not-the-password" }),
    )
    .await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);
    let secret = lumina_relay::auth::generate_totp_secret();
    state
        .store
        .set_device_totp(&device_id, Some(&secret))
        .unwrap();
    let now = lumina_relay::util::now_epoch() as u64;
    let code = lumina_relay::auth::totp_code(&secret, now).unwrap();
    let wrong = format!("{:06}", (code.parse::<u32>().unwrap() + 1) % 1_000_000);
    let (status, json) = post_json(
        &app,
        "/v1/devices/connect",
        serde_json::json!({ "deviceId": device_id, "password": password, "totpCode": wrong }),
    )
    .await;
    assert_eq!(status, StatusCode::UNAUTHORIZED, "{json}");
    // Both failures counted: even the right password and code are refused.
    let (status, _) = post_json(
        &app,
        "/v1/devices/connect",
        serde_json::json!({ "deviceId": device_id, "password": password, "totpCode": code }),
    )
    .await;
    assert_eq!(status, StatusCode::TOO_MANY_REQUESTS);
}

#[tokio::test]
async fn a_2fa_code_opens_one_session_only() {
    let state = test_state();
    let app = build_router(state.clone(), false);
    let (device_id, password, _) = register_online(&app, "totp-replay-host").await;
    let secret = lumina_relay::auth::generate_totp_secret();
    state
        .store
        .set_device_totp(&device_id, Some(&secret))
        .unwrap();
    let now = lumina_relay::util::now_epoch() as u64;
    let code = lumina_relay::auth::totp_code(&secret, now).unwrap();
    let request =
        serde_json::json!({ "deviceId": device_id, "password": password, "totpCode": code });

    let (status, json) = post_json(&app, "/v1/devices/connect", request.clone()).await;
    assert_eq!(status, StatusCode::OK, "{json}");
    let (status, json) = post_json(&app, "/v1/devices/connect", request).await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);
    assert_eq!(json["code"], "totp_reused");
    // The previous step's code (still inside the skew window) is refused too.
    let earlier = lumina_relay::auth::totp_code(&secret, now - 30).unwrap();
    let (status, _) = post_json(
        &app,
        "/v1/devices/connect",
        serde_json::json!({ "deviceId": device_id, "password": password, "totpCode": earlier }),
    )
    .await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);
    assert_eq!(state.ephemeral.read().totp_last_steps.len(), 1);

    // Remembered steps are dropped once they fall outside the skew window.
    state
        .ephemeral
        .write()
        .totp_last_steps
        .insert("long-ago".into(), now / 30 - 5);
    lumina_relay::util::evict_state(&state);
    let e = state.ephemeral.read();
    assert!(!e.totp_last_steps.contains_key("long-ago"));
    assert!(e.totp_last_steps.contains_key(&device_id));
}

#[tokio::test]
async fn magic_link_stub_route_is_not_exposed() {
    let app = build_router(test_state(), false);
    let (status, _) = post_json(
        &app,
        "/v1/auth/magic-link/request",
        serde_json::json!({ "email": "user@example.com" }),
    )
    .await;
    assert_eq!(status, StatusCode::NOT_FOUND);
}

// ── Round 3: transfer/API authentication budgets ────────────────────────────

async fn open_transfer(
    app: &axum::Router,
    session_id: &str,
    viewer_token: &str,
    target_id: &str,
) -> String {
    let (status, json) = post_json(
        app,
        &format!("/v1/sessions/{session_id}/transfer"),
        serde_json::json!({ "token": viewer_token, "targetDeviceId": target_id }),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{json}");
    json["transferId"].as_str().unwrap().to_string()
}

#[tokio::test]
async fn transfer_accept_and_decline_apply_default_rate_limits() {
    for (action, peer) in [("accept", "198.51.100.201"), ("decline", "198.51.100.202")] {
        let state = test_state();
        let app = build_router(state, false);
        let uri = format!("/v1/sessions/transfer/no-such-transfer/{action}");
        for index in 0..60 {
            let (status, _) = post_json_from(
                &app,
                &uri,
                peer,
                serde_json::json!({ "token": "irrelevant" }),
            )
            .await;
            assert_eq!(status, StatusCode::NOT_FOUND, "{action} request {index}");
        }
        let (status, _) = post_json_from(
            &app,
            &uri,
            peer,
            serde_json::json!({ "token": "irrelevant" }),
        )
        .await;
        assert_eq!(
            status,
            StatusCode::TOO_MANY_REQUESTS,
            "{action} must rate-limit"
        );
    }
}

#[tokio::test]
async fn transfer_accept_and_decline_charge_invalid_tokens_to_auth_budget() {
    use lumina_relay::state::{RATE_MAX_AUTH_FAILURES, RATE_WINDOW};

    for action in ["accept", "decline"] {
        let state = test_state();
        let app = build_router(state.clone(), false);
        let (device_id, password, _) = register_online(&app, "budget-transfer-host").await;
        let (target_id, _, target_token) = register_online(&app, "budget-transfer-target").await;
        let (session_id, viewer) = connect(&app, &device_id, &password).await;
        let transfer_id = open_transfer(&app, &session_id, &viewer, &target_id).await;
        for _ in 0..RATE_MAX_AUTH_FAILURES - 1 {
            state.limiter.record(
                "auth-fail",
                "127.0.0.1",
                RATE_MAX_AUTH_FAILURES as u64,
                RATE_WINDOW,
            );
        }

        let uri = format!("/v1/sessions/transfer/{transfer_id}/{action}");
        let (status, _) = post_json(&app, &uri, serde_json::json!({ "token": "wrong" })).await;
        assert_eq!(status, StatusCode::UNAUTHORIZED, "{action} wrong token");
        let (status, _) = post_json(&app, &uri, serde_json::json!({ "token": target_token })).await;
        assert_eq!(
            status,
            StatusCode::TOO_MANY_REQUESTS,
            "{action} must refuse an exhausted source before looking up the transfer"
        );
    }
}

#[tokio::test]
async fn api_create_session_charges_invalid_tokens_to_auth_budget() {
    use lumina_relay::state::{RATE_MAX_AUTH_FAILURES, RATE_WINDOW};

    let state = test_state();
    let app = build_router(state.clone(), false);
    let (device_id, _, device_token) = register_online(&app, "api-budget-host").await;
    for _ in 0..RATE_MAX_AUTH_FAILURES - 1 {
        state.limiter.record(
            "auth-fail",
            "127.0.0.1",
            RATE_MAX_AUTH_FAILURES as u64,
            RATE_WINDOW,
        );
    }

    let (status, _) = post_json(
        &app,
        "/v1/api/sessions/create",
        serde_json::json!({ "deviceId": device_id, "token": "wrong" }),
    )
    .await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);
    let (status, _) = post_json(
        &app,
        "/v1/api/sessions/create",
        serde_json::json!({ "deviceId": device_id, "token": device_token }),
    )
    .await;
    assert_eq!(status, StatusCode::TOO_MANY_REQUESTS);
}
