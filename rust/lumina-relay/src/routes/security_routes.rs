//! Security handlers: 2FA setup/disable, one-time support codes, and the
//! magic-link sign-in stub.

use axum::extract::{Path, State};
use axum::http::{header, HeaderMap, HeaderValue, StatusCode};
use axum::response::IntoResponse;
use axum::Json;
use serde_json::json;

use crate::auth::{generate_support_code, generate_totp_secret, totp_provisioning_url};
use crate::state::{
    AppState, MagicLinkRequestBody, SessionCredentials, SupportCodeConnectRequest,
    SupportCodeCreateRequest, TwoFaActionRequest, TwoFaSetupResponse,
    GLOBAL_SUPPORT_FAILURE_BUDGET, MAX_LIVE_SUPPORT_CODES_PER_DEVICE, RATE_MAX_CONNECT,
    RATE_MAX_DEFAULT, RATE_WINDOW, SUPPORT_CODE_TTL_SEC,
};

/// Limiter scope of the relay-wide failed-redemption budget.
const SUPPORT_FAILURE_SCOPE: &str = "support-code-failures";
use crate::store::StoreError;
use crate::util::{
    client_ip, device_online, device_token_matches, ice_servers_for_user, now_epoch,
    persist_session, rate_limited, relay_endpoint, reserve_session,
};

use super::{db, try_or_respond, PeerAddr};

/// `POST /v1/devices/support-code` — mint a one-time support code for a device
/// (owner-token gated). A support code lets a helper connect without the device
/// password.
pub(in crate::routes) async fn create_support_code(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Json(body): Json<SupportCodeCreateRequest>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_DEFAULT) {
        return super::too_many_requests();
    }
    let device_id = body.device_id.clone();
    let Some(device) = db!(state, |s| s.store.get_device(&device_id)) else {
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
    let expires = now_epoch() + SUPPORT_CODE_TTL_SEC;
    let (owner, password_hash) = (device.id.clone(), device.password_hash.clone());
    // Plain INSERT + retry on collision: an existing live code is never
    // overwritten (which would silently re-point another device's code).
    // The device keeps at most MAX_LIVE_SUPPORT_CODES_PER_DEVICE live codes:
    // its oldest ones are revoked first.
    let code = db!(state, |s| {
        s.store
            .retain_newest_support_codes(&owner, MAX_LIVE_SUPPORT_CODES_PER_DEVICE - 1)?;
        for _ in 0..32 {
            let code = generate_support_code(|_| false);
            if s.store
                .insert_support_code(&code, &owner, &password_hash, expires)?
            {
                return Ok(code);
            }
        }
        Err(StoreError::internal(anyhow::anyhow!(
            "could not allocate a free support code"
        )))
    });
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
/// host via the pending-session poll, so a helper never learns the device
/// password.
///
/// Trust model: the relay itself generates and knows this secret (and issues
/// `hostCertB64`), so it is routing metadata, not key material. No client
/// keys media with it; session keys come only from the authenticated ECDHE
/// handshake over the endpoints' private credential (docs/PROTOCOL.md). Hence
/// the field is named `sessionSecret`, not an E2EE guarantee.
pub(in crate::routes) async fn connect_support_code(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Json(body): Json<SupportCodeConnectRequest>,
) -> impl IntoResponse {
    let ip = client_ip(&headers, peer.0);
    if rate_limited(&state, &ip, RATE_MAX_CONNECT) {
        return super::too_many_requests();
    }
    // Guessing bounds: a failed redemption is a failed authentication for
    // the source, and all sources together share one failure budget. Both
    // are checked before the code is looked at, so a correct guess made
    // after the budget is spent is refused like any other.
    if let Err(refusal) = super::refuse_exhausted_auth(&state, &ip) {
        return refusal;
    }
    if state
        .limiter
        .global_exhausted(SUPPORT_FAILURE_SCOPE, GLOBAL_SUPPORT_FAILURE_BUDGET)
    {
        return (
            StatusCode::TOO_MANY_REQUESTS,
            [(header::RETRY_AFTER, HeaderValue::from_static("60"))],
            Json(json!({
                "error": "too many failed support-code attempts on this relay; try again in a minute",
                "code": "support_code_throttled",
            })),
        )
            .into_response();
    }
    // Redemption and the expiry check are one atomic statement: a code can be
    // redeemed at most once, and never after it expired.
    let code = body.code.trim().to_string();
    let redeemed = db!(state, |s| {
        let Some((device_id, _password_hash, _expires)) =
            s.store.take_support_code(&code, now_epoch())?
        else {
            return Ok(None);
        };
        s.store.get_device(&device_id)
    });
    let Some(device) = redeemed else {
        super::record_auth_failure(&state, &ip);
        state
            .limiter
            .record_global(SUPPORT_FAILURE_SCOPE, RATE_WINDOW);
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid or expired code" })),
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
    let credentials = SessionCredentials::mint();
    // 32 random bytes, standard base64 — matches password_video_key IKM shape.
    let session_secret = {
        use rand::RngExt;
        let bytes: [u8; 32] = rand::rng().random();
        base64::Engine::encode(&base64::engine::general_purpose::STANDARD, bytes)
    };
    {
        // Open the session across every ephemeral map in one transactional write.
        let mut e = state.ephemeral.write();
        if reserve_session(
            &mut e,
            &session_id,
            &device.id,
            &credentials,
            "WEBRTC",
            now_epoch(),
        )
        .is_err()
        {
            return super::device_session_cap();
        }
        e.session_e2ee_secrets
            .insert(session_id.clone(), session_secret.clone());
    }
    try_or_respond!(
        persist_session(&state, &session_id, &device.id, &credentials, "WEBRTC", &ip).await
    );
    let relay_endpoint = relay_endpoint(&headers, peer.0, &state.public_scheme);
    (
        StatusCode::OK,
        Json(json!({
            "deviceId": device.id,
            "sessionId": session_id,
            "token": credentials.viewer,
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
    headers: HeaderMap,
    peer: PeerAddr,
    Path(id): Path<String>,
    Json(body): Json<TwoFaActionRequest>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_DEFAULT) {
        return super::too_many_requests();
    }
    let lookup = id.clone();
    let Some(device) = db!(state, |s| s.store.get_device(&lookup)) else {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "error": "device not found" })),
        )
            .into_response();
    };
    if !device_token_matches(&device.token, &body.token) {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid token" })),
        )
            .into_response();
    }
    let secret = generate_totp_secret();
    let otpauth_url = totp_provisioning_url(&secret, "Lumina", &device.name);
    let stored = secret.clone();
    if !db!(state, |s| s.store.set_device_totp(&id, Some(&stored))) {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "error": "device not found" })),
        )
            .into_response();
    }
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
    headers: HeaderMap,
    peer: PeerAddr,
    Path(id): Path<String>,
    Json(body): Json<TwoFaActionRequest>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_DEFAULT) {
        return super::too_many_requests();
    }
    let lookup = id.clone();
    let Some(device) = db!(state, |s| s.store.get_device(&lookup)) else {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "error": "device not found" })),
        )
            .into_response();
    };
    if !device_token_matches(&device.token, &body.token) {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid token" })),
        )
            .into_response();
    }
    let was_enabled = device.totp_secret.is_some();
    if !db!(state, |s| s.store.set_device_totp(&id, None)) {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "error": "device not found" })),
        )
            .into_response();
    }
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
