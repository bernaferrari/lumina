//! Security handlers: 2FA setup/disable, one-time support codes, and the
//! magic-link sign-in stub.

use axum::extract::{Path, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::IntoResponse;
use axum::Json;
use serde_json::json;

use crate::auth::{generate_support_code, generate_totp_secret, totp_provisioning_url};
use crate::state::{
    AppState, MagicLinkRequestBody, SupportCodeConnectRequest, SupportCodeCreateRequest,
    TwoFaActionRequest, TwoFaSetupResponse, RATE_MAX_CONNECT, SUPPORT_CODE_TTL_SEC,
};
use crate::util::{
    client_ip, constant_time_eq, device_online, device_token_matches, ice_servers_for_user,
    now_epoch, rate_limited, relay_endpoint,
};

use super::{record_session_log, PeerAddr};

/// `POST /v1/devices/support-code` — mint a one-time support code for a device
/// (owner-token gated). A support code lets a helper connect without the device
/// password.
pub(in crate::routes) async fn create_support_code(
    State(state): State<AppState>,
    Json(body): Json<SupportCodeCreateRequest>,
) -> impl IntoResponse {
    let Some(device) = state.store.get_device(&body.device_id) else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid device" })),
        )
            .into_response();
    };
    if !device_token_matches(&device.token, &body.token) {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid device" })),
        )
            .into_response();
    }
    let code = generate_support_code(|c| state.store.support_code_exists(c));
    let expires = now_epoch() + SUPPORT_CODE_TTL_SEC;
    state
        .store
        .insert_support_code(&code, &device.id, &device.password_hash, expires);
    (
        StatusCode::OK,
        Json(json!({
            "code": code,
            "expiresAt": expires,
            "expiresInSec": SUPPORT_CODE_TTL_SEC as i64,
        })),
    )
        .into_response()
}

/// `POST /v1/devices/support-connect` — consume a support code and open a
/// WEBRTC session (rate-limited; code is single-use).
///
/// Mints a **per-session secret** returned to the viewer and surfaced to the
/// host via the pending-session poll. Wormhole helpers never learn the device
/// password; both ends encrypt video under this short-lived secret.
///
/// Trust model: the relay itself generates and knows this secret (and issues
/// `hostCertB64`), so encryption holds only against passive observers and
/// other relay clients — NOT against the relay operator, who can MITM the
/// optional FS ECDHE handshake. Hence the field is named `sessionSecret`,
/// not an E2EE guarantee.
pub(in crate::routes) async fn connect_support_code(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Json(body): Json<SupportCodeConnectRequest>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_CONNECT) {
        return (
            StatusCode::TOO_MANY_REQUESTS,
            Json(json!({ "error": "rate limit exceeded" })),
        )
            .into_response();
    }
    let Some((device_id, _password_hash, expires)) =
        state.store.take_support_code(body.code.trim())
    else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid or expired code" })),
        )
            .into_response();
    };
    if now_epoch() > expires {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid or expired code" })),
        )
            .into_response();
    }
    let Some(device) = state.store.get_device(&device_id) else {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "error": "device offline" })),
        )
            .into_response();
    };
    if !device_online(device.last_seen) {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "error": "device offline" })),
        )
            .into_response();
    }
    let session_id = uuid::Uuid::new_v4().to_string();
    let token = uuid::Uuid::new_v4().to_string();
    // 32 random bytes, standard base64 — matches password_video_key IKM shape.
    let session_secret = {
        use rand::RngExt;
        let bytes: [u8; 32] = rand::rng().random();
        base64::Engine::encode(&base64::engine::general_purpose::STANDARD, bytes)
    };
    {
        // Open the session across every ephemeral map in one transactional write.
        let mut e = state.ephemeral.write();
        e.sessions.insert(session_id.clone(), device.id.clone());
        e.session_tokens.insert(session_id.clone(), token.clone());
        e.session_transports
            .insert(session_id.clone(), "WEBRTC".into());
        e.session_activity.insert(session_id.clone(), now_epoch());
        e.session_created.insert(session_id.clone(), now_epoch());
        e.session_e2ee_secrets
            .insert(session_id.clone(), session_secret.clone());
    }
    state
        .store
        .insert_session(&session_id, &device.id, &token, "WEBRTC", now_epoch());
    record_session_log(
        &state,
        &device.id,
        &session_id,
        "WEBRTC",
        &client_ip(&headers, peer.0),
    );
    let relay_endpoint = relay_endpoint(&headers, peer.0, &state.public_scheme);
    (
        StatusCode::OK,
        Json(json!({
            "deviceId": device.id,
            "sessionId": session_id,
            "token": token,
            "relayEndpoint": relay_endpoint,
            "hostCertB64": device.host_cert_b64,
            "iceServers": ice_servers_for_user(&session_id),
            "agreedTransport": "WEBRTC",
            "sessionSecret": session_secret,
        })),
    )
        .into_response()
}

/// `POST /v1/devices/{id}/2fa/enable` (also `/2fa/setup`) — generate a fresh
/// TOTP secret, store it on the device (which turns on 2FA enforcement for
/// `/connect`), and return the secret plus an `otpauth://` URL for QR
/// provisioning. Auth-gated by the device's bearer token.
pub(in crate::routes) async fn enable_2fa(
    State(state): State<AppState>,
    Path(id): Path<String>,
    Json(body): Json<TwoFaActionRequest>,
) -> impl IntoResponse {
    let Some(device) = state.store.get_device(&id) else {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "error": "device not found" })),
        )
            .into_response();
    };
    let supplied = body.token.trim();
    if supplied.is_empty() || !constant_time_eq(device.token.as_bytes(), supplied.as_bytes()) {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid token" })),
        )
            .into_response();
    }
    let secret = generate_totp_secret();
    let otpauth_url = totp_provisioning_url(&secret, "Lumina", &device.name);
    state.store.set_device_totp(&id, Some(&secret));
    (
        StatusCode::OK,
        Json(TwoFaSetupResponse {
            secret,
            otpauth_url,
        }),
    )
        .into_response()
}

/// `POST /v1/devices/{id}/2fa/disable` — clear the stored TOTP secret, turning
/// off 2FA enforcement on `/connect`. Auth-gated by the device's bearer token.
pub(in crate::routes) async fn disable_2fa(
    State(state): State<AppState>,
    Path(id): Path<String>,
    Json(body): Json<TwoFaActionRequest>,
) -> impl IntoResponse {
    let Some(device) = state.store.get_device(&id) else {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "error": "device not found" })),
        )
            .into_response();
    };
    let supplied = body.token.trim();
    if supplied.is_empty() || !constant_time_eq(device.token.as_bytes(), supplied.as_bytes()) {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid token" })),
        )
            .into_response();
    }
    let was_enabled = device.totp_secret.is_some();
    state.store.set_device_totp(&id, None);
    (
        StatusCode::OK,
        Json(json!({ "ok": true, "enabled": false, "wasEnabled": was_enabled })),
    )
        .into_response()
}

/// `POST /v1/auth/magic-link/request` — account sign-in stub (no outbound email
/// yet, CRD P1). Validates the email shape and returns a clear "not enabled"
/// status so clients can fall back to device id + password or a support code.
pub(in crate::routes) async fn magic_link_request(
    Json(body): Json<MagicLinkRequestBody>,
) -> impl IntoResponse {
    let email = body.email.trim();
    if email.is_empty() || !email.contains('@') {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "error": "valid email required" })),
        )
            .into_response();
    }
    (
        StatusCode::ACCEPTED,
        Json(json!({
            "ok": false,
            "status": "not_implemented",
            "message": "Magic-link sign-in is not enabled on this relay yet. Use your 9-digit device ID and password, or a one-time support code.",
            "email": email,
        })),
    )
        .into_response()
}
