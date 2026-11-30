//! Device lifecycle handlers: registration, connection, listing, heartbeats,
//! pending-session polling, and pinning.

use axum::Json;
use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::IntoResponse;
use serde::Deserialize;
use serde_json::{Value, json};

use crate::auth::{
    generate_device_id, generate_password, hash_password_off_thread, verify_password_off_thread,
    verify_totp_step,
};
use crate::sso::{OidcClaims, groups_allow_access};
use crate::state::{
    AppState, AuthQuery, ConnectDeviceRequest, DeviceListItem, DeviceRecord,
    ESTIMATED_WAIT_PER_VIEWER_SEC, HeartbeatRequest, PendingQuery, QueueQuery, QueuedViewer,
    RATE_MAX_CONNECT, RATE_MAX_DEFAULT, RATE_MAX_REGISTER, RATE_REGISTER_WINDOW,
    RegisterDeviceRequest, RegisterHostRequest, SessionCredentials,
};
use crate::store::{NewDeviceOutcome, ReregisterResult};
use crate::util::{
    bearer_token, client_ip, device_online, device_token_matches, forget_session, hash_viewer_ip,
    ice_servers_for_user, now_epoch, persist_session, rate_limited, rate_limited_for,
    registration_source, relay_endpoint, reserve_session, resolve_authed_device,
    touch_session_unless_ghost,
};

use super::{PeerAddr, db, try_or_respond};

/// `POST /v1/hosts/register` — **removed** for production.
///
/// Unauthenticated device minting is no longer allowed. Use
/// `POST /v1/devices/register`. Existing-device owner-token refresh is also
/// retired here; clients must use the devices API.
pub(in crate::routes) async fn register_host(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Json(_body): Json<RegisterHostRequest>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_DEFAULT) {
        return (
            StatusCode::TOO_MANY_REQUESTS,
            Json(json!({ "error": "rate limit exceeded" })),
        )
            .into_response();
    }
    (
        StatusCode::GONE,
        Json(json!({
            "error": "POST /v1/hosts/register has been removed; use POST /v1/devices/register",
            "code": "hosts_register_gone",
        })),
    )
        .into_response()
}

/// `POST /v1/devices/register` — register a brand-new device or re-register an
/// existing one (owner-token gated). Returns the device id, one-time password,
/// and bearer token.
pub(in crate::routes) async fn register_device(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Json(body): Json<RegisterDeviceRequest>,
) -> impl IntoResponse {
    let ip = client_ip(&headers, peer.0);
    if rate_limited(&state, &ip, RATE_MAX_DEFAULT) {
        return super::too_many_requests();
    }
    // Authentication must complete before any durable mutation. In
    // particular, a bad/unsupported OIDC credential must never leave behind a
    // newly-created device or modify an existing one.
    let verified_claims = match (&body.oidc_token, &state.oidc) {
        (Some(token), Some(provider)) => match match provider.resolve_relay_token(token) {
            Some(claims) => Ok(claims),
            None => provider.verify_token(token.clone()).await,
        } {
            Ok(claims) => Some(claims),
            Err(error) => {
                return (
                    StatusCode::UNAUTHORIZED,
                    Json(json!({
                        "error": "OIDC token verification failed",
                        "detail": error,
                    })),
                )
                    .into_response();
            }
        },
        (Some(_), None) => {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({ "error": "SSO is not enabled on this relay" })),
            )
                .into_response();
        }
        (None, _) => None,
    };
    // Existing owners can refresh their own registration. Minting new devices
    // requires an administrator token or a verified identity, unless development
    // enrollment was deliberately enabled by the operator.
    let enrollment_allowed = state.open_registration
        || verified_claims.is_some()
        || state.registration_token.as_deref().is_some_and(|expected| {
            bearer_token(&headers).is_some_and(|supplied| {
                crate::util::constant_time_eq(expected.as_bytes(), supplied.as_bytes())
            })
        });
    let existing_owner = match body.device_id.clone().zip(body.token.clone()) {
        Some((id, token)) => db!(state, |s| s.store.get_device(&id))
            .is_some_and(|device| device_token_matches(&device.token, &token)),
        None => false,
    };
    if !enrollment_allowed && !existing_owner {
        return (StatusCode::FORBIDDEN, Json(json!({"error": "Device enrollment requires relay administrator approval", "code": "enrollment_required"}))).into_response();
    }
    // Re-registering an EXISTING device_id requires owner proof (the device
    // token), compared in constant time. `reregister_device` performs the token
    // check and the profile update under a single connection hold so a
    // concurrent request cannot race the check against the update (the TOCTOU
    // guarantee the old HashMap lock gave). A non-existent requested id falls
    // through to a fresh registration (which assigns a new random id).
    let created = if let Some(rid) = body.device_id.clone().filter(|s| !s.is_empty()) {
        let (name, platform, cert, token) = (
            body.name.clone(),
            body.platform.clone(),
            body.host_cert_b64.clone(),
            body.token.clone().unwrap_or_default(),
        );
        let refreshed = rid.clone();
        match db!(state, |s| s.store.reregister_device(
            &refreshed,
            &name,
            &platform,
            cert.as_deref(),
            &token,
            now_epoch(),
        )) {
            ReregisterResult::InvalidToken => {
                return (
                    StatusCode::UNAUTHORIZED,
                    Json(json!({ "error": "device token required to update an existing device" })),
                )
                    .into_response();
            }
            ReregisterResult::Ok => (rid, None),
            ReregisterResult::NotFound if enrollment_allowed => {
                match create_new_device(&state, &body, &ip).await {
                    Ok(created) => created,
                    Err(response) => return response,
                }
            }
            ReregisterResult::NotFound => {
                return (
                    StatusCode::UNAUTHORIZED,
                    Json(json!({"error": "Device registration no longer exists"})),
                )
                    .into_response();
            }
        }
    } else if enrollment_allowed {
        match create_new_device(&state, &body, &ip).await {
            Ok(created) => created,
            Err(response) => return response,
        }
    } else {
        return (StatusCode::FORBIDDEN, Json(json!({"error": "Device enrollment requires relay administrator approval", "code": "enrollment_required"}))).into_response();
    };
    let (device_id, generated_password) = created;
    let lookup = device_id.clone();
    let Some(device) = db!(state, |s| s.store.get_device(&lookup)) else {
        tracing::error!("device {device_id} missing right after registration");
        return (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({ "error": "internal relay error", "code": "internal" })),
        )
            .into_response();
    };
    // Bind only the identity verified above. When no token is supplied any
    // existing binding is left intact, so a bare re-registration cannot
    // silently downgrade an enterprise-managed device.
    if let Some(claims) = verified_claims {
        let (linked, bound) = (device_id.clone(), claims.clone());
        db!(state, |s| s.sso_store.link_device(&linked, &bound));
        tracing::info!(
            "linked device {device_id} to SSO subject {}",
            claims.subject
        );
    }
    (
        StatusCode::OK,
        Json(json!({
            "deviceId": device_id,
            "password": generated_password.unwrap_or_default(),
            "token": device.token,
            "name": device.name,
        })),
    )
        .into_response()
}

/// Optional query params for `POST /v1/devices/connect`.
#[derive(Deserialize)]
pub(in crate::routes) struct ConnectQuery {
    /// When `true`, generate a fresh per-session password, invalidate the old
    /// one immediately, and return the new plaintext in the response.
    #[serde(default)]
    pub rotate_password: Option<bool>,
}

/// `POST /v1/devices/connect` — authenticate against a device and open a relay
/// session. Requires 2FA when the device has a stored TOTP secret.
pub(in crate::routes) async fn connect_device(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Query(query): Query<ConnectQuery>,
    Json(body): Json<ConnectDeviceRequest>,
) -> impl IntoResponse {
    let ip = client_ip(&headers, peer.0);
    if rate_limited(&state, &ip, RATE_MAX_CONNECT) {
        return super::too_many_requests();
    }
    if let Err(refusal) = super::refuse_exhausted_auth(&state, &ip) {
        return refusal;
    }
    let lookup = body.device_id.clone();
    let Some(device) = db!(state, |s| s.store.get_device(&lookup)) else {
        super::record_auth_failure(&state, &ip);
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid device credentials" })),
        )
            .into_response();
    };
    // Password rotation is an owner action: the routing password alone is
    // what every admitted viewer knows, so it must not be enough to replace
    // it. The device owner token (`Authorization: Bearer`) is required on
    // top of the password; callers without it get a 403 they can act on.
    let rotate = query.rotate_password.unwrap_or(false);
    if rotate {
        let supplied = bearer_token(&headers);
        if !supplied.is_some_and(|token| device_token_matches(&device.token, token)) {
            if supplied.is_some() {
                super::record_auth_failure(&state, &ip);
            }
            return (
                StatusCode::FORBIDDEN,
                Json(json!({
                    "error": "password rotation requires the device owner token (Authorization: Bearer <device token>)",
                    "code": "rotation_requires_owner",
                })),
            )
                .into_response();
        }
    }
    if device.password_hash.is_empty()
        || !try_or_respond!(
            verify_password_off_thread(body.password.clone(), device.password_hash.clone()).await
        )
    {
        super::record_auth_failure(&state, &ip);
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid device credentials" })),
        )
            .into_response();
    }
    // 2FA: when the device has a stored TOTP secret, an additional one-time code
    // is required (RFC 6238). Checked after the password so a valid password
    // without the code still reveals nothing beyond "invalid credentials".
    let totp_step = if let Some(secret) = &device.totp_secret {
        let Some(code) = body.totp_code.as_deref() else {
            return (
                StatusCode::UNAUTHORIZED,
                Json(json!({ "error": "2FA code required", "code": "totp_required" })),
            )
                .into_response();
        };
        let Some(step) = verify_totp_step(secret, code, now_epoch() as u64) else {
            super::record_auth_failure(&state, &ip);
            return (
                StatusCode::UNAUTHORIZED,
                Json(json!({ "error": "invalid 2FA code", "code": "totp_invalid" })),
            )
                .into_response();
        };
        // Each code works once: a step at or before the last accepted one is
        // a replay, even inside the skew window. This is deliberately a
        // read-only freshness check; the step is committed only after admission.
        let fresh = state
            .ephemeral
            .read()
            .totp_last_steps
            .get(&device.id)
            .is_none_or(|last| step > *last);
        if !fresh {
            super::record_auth_failure(&state, &ip);
            return (
                StatusCode::UNAUTHORIZED,
                Json(json!({
                    "error": "this 2FA code was already used; wait for the next one",
                    "code": "totp_reused",
                })),
            )
                .into_response();
        }
        Some(step)
    } else {
        None
    };
    if !device_online(device.last_seen) {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "error": "device offline" })),
        )
            .into_response();
    }
    // SSO / group-based ACL: if the host device is enterprise-managed (has an
    // SSO ownership binding in the `sso_subjects` table), the viewer must
    // present a valid SSO credential and belong to an allowed group. Run after
    // every existing auth gate so a plain password never leaks whether SSO is
    // even configured.
    let mapped = device.id.clone();
    if let Some(host_sso) = db!(state, |s| s.sso_store.get_device_mapping(&mapped)) {
        match sso_viewer_identity(&state, body.oidc_token.as_deref()).await {
            Some(claims) => {
                // Global allowlist (RELAY_SSO_REQUIRED_GROUPS).
                if !groups_allow_access(&claims.groups, &state.sso_required_groups) {
                    super::record_auth_failure(&state, &ip);
                    return (
                        StatusCode::FORBIDDEN,
                        Json(json!({ "error": "viewer is not in a required SSO group" })),
                    )
                        .into_response();
                }
                // Host-scoped intersection: when the host's owner declared
                // groups, the viewer must share at least one of them.
                if !host_sso.groups.is_empty()
                    && !groups_allow_access(&claims.groups, &host_sso.groups)
                {
                    super::record_auth_failure(&state, &ip);
                    return (
                        StatusCode::FORBIDDEN,
                        Json(json!({ "error": "viewer is not in the host's allowed SSO groups" })),
                    )
                        .into_response();
                }
            }
            None => {
                super::record_auth_failure(&state, &ip);
                return (
                    StatusCode::FORBIDDEN,
                    Json(json!({ "error": "SSO authentication is required to connect to this device" })),
                )
                    .into_response();
            }
        }
    }
    // Connection queue (opt-in via body.queue): when the device already has an
    // active session and the viewer asked to queue, hold it in the FIFO queue
    // instead of opening a second session. The host reads the queue through
    // GET /v1/devices/{id}/queue; the head is promoted when a session ends.
    // The has_active check, the queue-push, and the session-open below share
    // ONE ephemeral write lock, so two racing connects can never both observe
    // "no active session" and dodge the queue. Password rotation awaits an
    // off-thread hasher, so it runs after admission and rolls the freshly
    // opened session back on failure — the queue decision and the ephemeral
    // maps stay atomic either way.
    let wants_queue = body.queue && state.max_queue_size > 0;
    let session_id = uuid::Uuid::new_v4().to_string();
    let credentials = SessionCredentials::mint();
    let agreed = body
        .transport
        .clone()
        .filter(|t| !t.is_empty())
        .unwrap_or_else(|| "WEBRTC".into());
    enum Admission {
        Opened,
        Queued {
            viewer_id: String,
            token: String,
            position: usize,
            estimated: u64,
        },
    }
    let admission = {
        let mut e = state.ephemeral.write();
        if let Some(step) = totp_step {
            let fresh = e
                .totp_last_steps
                .get(&device.id)
                .is_none_or(|last| step > *last);
            if !fresh {
                drop(e);
                super::record_auth_failure(&state, &ip);
                return (
                    StatusCode::UNAUTHORIZED,
                    Json(json!({
                        "error": "this 2FA code was already used; wait for the next one",
                        "code": "totp_reused",
                    })),
                )
                    .into_response();
            }
        }
        let has_active = crate::util::device_session_count(&e, &device.id) != 0;
        if wants_queue && has_active {
            let cap = state.max_queue_size;
            let queue = e.viewer_queues.entry(device.id.clone()).or_default();
            if queue.len() >= cap {
                drop(e);
                return (
                    StatusCode::SERVICE_UNAVAILABLE,
                    Json(json!({ "status": "full", "error": "connection queue is full" })),
                )
                    .into_response();
            }
            let viewer_id = uuid::Uuid::new_v4().to_string();
            let vtoken = uuid::Uuid::new_v4().to_string();
            let position = queue.len() + 1;
            let estimated = position as u64 * ESTIMATED_WAIT_PER_VIEWER_SEC;
            queue.push(QueuedViewer {
                viewer_id: viewer_id.clone(),
                token: vtoken.clone(),
                queued_at: now_epoch(),
                transport: agreed.clone(),
                viewer_ip_hash: hash_viewer_ip(&ip),
                last_seen: now_epoch(),
            });
            if let Some(step) = totp_step {
                e.totp_last_steps.insert(device.id.clone(), step);
            }
            drop(e);
            Admission::Queued {
                viewer_id,
                token: vtoken,
                position,
                estimated,
            }
        } else {
            // Reserve capacity until the durable session is written.
            if let Err(refusal) = reserve_session(
                &mut e,
                &session_id,
                &device.id,
                &credentials,
                &agreed,
                now_epoch(),
            ) {
                drop(e);
                return super::session_refused(refusal);
            }
            if let Some(step) = totp_step {
                e.totp_last_steps.insert(device.id.clone(), step);
            }
            Admission::Opened
        }
    };
    if let Admission::Queued {
        viewer_id,
        token: vtoken,
        position,
        estimated,
    } = admission
    {
        let cap = state.max_queue_size;
        tracing::info!(
            "viewer queued for device {} at position {position} (queue {}/{cap})",
            device.id,
            position
        );
        return (
            StatusCode::OK,
            Json(json!({
                "status": "queued",
                "viewerId": viewer_id,
                "token": vtoken,
                "position": position,
                "estimatedWaitSeconds": estimated,
            })),
        )
            .into_response();
    }
    // Optional per-session password rotation (?rotate_password=true): hash a
    // fresh random password, persist the session first, then atomically replace
    // the stored hash so a storage failure never strands the owner without the
    // old password or the new plaintext. Runs after every auth gate (owner token,
    // password, 2FA, SSO) so only the device owner can rotate it. Only a
    // caller that was actually admitted to a session reaches this point — a
    // queued viewer never rotates (and never loses) the password.
    let rotation = if rotate {
        let fresh = generate_password();
        match hash_password_off_thread(fresh.clone()).await {
            Ok(fresh_hash) => Some((fresh, fresh_hash)),
            Err(error) => {
                forget_session(&mut state.ephemeral.write(), &session_id);
                return error.into_response();
            }
        }
    } else {
        None
    };
    try_or_respond!(
        persist_session(&state, &session_id, &device.id, &credentials, &agreed, &ip).await
    );
    let rotated_password = if let Some((fresh, fresh_hash)) = rotation {
        let owner = device.id.clone();
        let rotated = state
            .db(move |s| s.store.set_device_password_hash(&owner, &fresh_hash))
            .await
            .map_err(IntoResponse::into_response);
        match rotated {
            Ok(true) => {
                tracing::info!("rotated password for device {}", device.id);
                Some(fresh)
            }
            Ok(false) => {
                let cleanup_id = session_id.clone();
                let ended_at = now_epoch();
                let _ = state
                    .db(move |s| s.store.end_session(&cleanup_id, ended_at))
                    .await;
                forget_session(&mut state.ephemeral.write(), &session_id);
                return (
                    StatusCode::INTERNAL_SERVER_ERROR,
                    Json(json!({ "error": "device password rotation failed", "code": "internal" })),
                )
                    .into_response();
            }
            Err(response) => {
                // The durable session exists, but the old device password was
                // not touched. Close both representations before surfacing the
                // storage failure.
                let cleanup_id = session_id.clone();
                let ended_at = now_epoch();
                let _ = state
                    .db(move |s| s.store.end_session(&cleanup_id, ended_at))
                    .await;
                forget_session(&mut state.ephemeral.write(), &session_id);
                return response;
            }
        }
    } else {
        None
    };
    let relay_endpoint = relay_endpoint(&headers, peer.0, &state.public_scheme);
    let ice = ice_servers_for_user(&session_id);
    let turn_expiry = ice.iter().find_map(|entry| {
        entry
            .get("username")
            .and_then(|v| v.as_str())
            .and_then(|u| u.split_once(':'))
            .and_then(|(exp, _)| exp.parse::<u64>().ok())
    });
    let mut body = json!({
        "sessionId": session_id,
        "token": credentials.viewer,
        "relayEndpoint": relay_endpoint,
        "hostCertB64": device.host_cert_b64,
        "iceServers": ice,
        "agreedTransport": agreed,
        "turnCredentialExpiry": turn_expiry,
    });
    if let Some(new_password) = rotated_password {
        body["newPassword"] = json!(new_password);
    }
    (StatusCode::OK, Json(body)).into_response()
}

/// `POST /v1/devices/heartbeat` — refresh a device's online timestamp.
pub(in crate::routes) async fn device_heartbeat(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Json(body): Json<HeartbeatRequest>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_DEFAULT) {
        return super::too_many_requests();
    }
    let lookup = body.device_id.clone();
    let Some(device) = db!(state, |s| s.store.get_device(&lookup)) else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid device token" })),
        )
            .into_response();
    };
    if !device_token_matches(&device.token, &body.token) {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid device token" })),
        )
            .into_response();
    }
    let last_seen = now_epoch();
    let lookup = body.device_id.clone();
    if !db!(state, |s| s.store.set_device_last_seen(&lookup, last_seen)) {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid device token" })),
        )
            .into_response();
    }
    (
        StatusCode::OK,
        Json(json!({ "ok": true, "lastSeen": last_seen })),
    )
        .into_response()
}

/// `GET /v1/devices` — list the caller's own device plus pinned (discoverable)
/// devices that are currently online.
pub(in crate::routes) async fn list_devices(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Query(query): Query<AuthQuery>,
) -> impl IntoResponse {
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_DEFAULT) {
        return (
            StatusCode::TOO_MANY_REQUESTS,
            Json(json!({ "error": "rate limit exceeded" })),
        )
            .into_response();
    }
    let Some(caller) = try_or_respond!(
        resolve_authed_device(
            &state,
            query.device_id.as_deref(),
            query.session_id.as_deref(),
            bearer_token(&headers),
        )
        .await
    ) else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "authentication required" })),
        )
            .into_response();
    };
    let devices = db!(state, |s| s.store.list_devices());
    // Only expose the caller's own device plus explicitly pinned (discoverable) devices.
    let items: Vec<DeviceListItem> = devices
        .iter()
        .filter(|device| device_online(device.last_seen) && (device.id == caller || device.pinned))
        .map(|device| DeviceListItem {
            id: device.id.clone(),
            name: device.name.clone(),
            platform: device.platform.clone(),
            online: true,
            last_seen: device.last_seen,
            pinned: device.pinned,
        })
        .collect();
    (StatusCode::OK, Json(json!({ "devices": items }))).into_response()
}

/// `GET /v1/devices/pending` — returns the oldest pending session for a device
/// as a single JSON object (backward compatible). With `?all=true` it instead
/// returns **every** pending session at once as `{"sessions": [...]}`, which is
/// what the host-agent polls to fan a single encoder out to many viewers.
pub(in crate::routes) async fn pending_session(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(query): Query<PendingQuery>,
) -> impl IntoResponse {
    let Some(token) = bearer_token(&headers) else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "bearer token required" })),
        )
            .into_response();
    };
    if query.device_id.is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "error": "deviceId required" })),
        )
            .into_response();
    }
    let lookup = query.device_id.clone();
    let Some(device) = db!(state, |s| s.store.get_device(&lookup)) else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid device token" })),
        )
            .into_response();
    };
    if !device_token_matches(&device.token, token) {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid device token" })),
        )
            .into_response();
    }

    if query.all {
        // Every pending session owned by this device, paired with its
        // host-role token (the viewer token never leaves the connect reply).
        // Read under one lock, collect the ids+tokens, then build payloads
        // (which themselves take a transport read lock) outside it.
        let entries: Vec<(String, String)> = {
            let e = state.ephemeral.read();
            e.pending_sessions(&query.device_id)
                .map(|(id, session)| (id.clone(), session.credentials.host.clone()))
                .collect()
        };
        let sessions: Vec<Value> = entries
            .iter()
            .map(|(sid, tok)| {
                touch_session_unless_ghost(&state, sid);
                pending_session_payload(&state, &headers, sid, tok, &device)
            })
            .collect();
        return (StatusCode::OK, Json(json!({ "sessions": sessions }))).into_response();
    }

    // Backward-compatible single (oldest) pending session.
    let pending = state
        .ephemeral
        .read()
        .pending_sessions(&query.device_id)
        .min_by(|(_, a), (_, b)| a.created_at.total_cmp(&b.created_at))
        .map(|(id, session)| (id.clone(), session.credentials.host.clone()));
    let Some((session_id, session_token)) = pending else {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "error": "no pending session" })),
        )
            .into_response();
    };
    touch_session_unless_ghost(&state, &session_id);
    let payload = pending_session_payload(&state, &headers, &session_id, &session_token, &device);
    (StatusCode::OK, Json(payload)).into_response()
}

/// `POST /v1/devices/{id}/pin` — toggle a device's pinned (discoverable) flag.
pub(in crate::routes) async fn pin_device(
    State(state): State<AppState>,
    headers: HeaderMap,
    peer: PeerAddr,
    Path(id): Path<String>,
    Json(body): Json<crate::state::PinDeviceRequest>,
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
    let pinned = body.pinned;
    if !db!(state, |s| s.store.set_device_pinned(&id, pinned)) {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "error": "device not found" })),
        )
            .into_response();
    }
    (
        StatusCode::OK,
        Json(json!({ "ok": true, "pinned": body.pinned })),
    )
        .into_response()
}

/// Mint a brand-new device record and return its id and the one-time
/// generated password.
///
/// Abuse resistance for the enrollment endpoint (callers already proved
/// enrollment authority — admin token, verified OIDC identity, or the explicit
/// development open-registration flag):
/// - a dedicated per-network budget ([`RATE_MAX_REGISTER`] per
///   [`RATE_REGISTER_WINDOW`], IPv6 keyed by /64 with a /48 aggregate);
/// - durable caps checked atomically with the insert: total devices and live
///   devices minted from the same network in the last 24h
///   ([`crate::store::RegistrationLimits`]);
/// - never-used registrations are pruned by the eviction loop.
#[allow(clippy::result_large_err)] // axum responses are the natural refusal type here.
async fn create_new_device(
    state: &AppState,
    body: &RegisterDeviceRequest,
    ip: &str,
) -> Result<(String, Option<String>), axum::response::Response> {
    if rate_limited_for(
        state,
        "register",
        ip,
        RATE_MAX_REGISTER,
        RATE_REGISTER_WINDOW,
    ) {
        return Err(super::too_many_requests());
    }
    let password = generate_password();
    let password_hash = hash_password_off_thread(password.clone())
        .await
        .map_err(IntoResponse::into_response)?;
    let record = DeviceRecord {
        id: String::new(),
        name: body.name.clone(),
        platform: body.platform.clone(),
        public_key: String::new(),
        password_hash,
        token: uuid::Uuid::new_v4().to_string(),
        agreed_transport: String::new(),
        host_cert_b64: body.host_cert_b64.clone(),
        last_seen: now_epoch(),
        pinned: false,
        totp_secret: None,
    };
    let source = registration_source(ip);
    let limits = state.registration_limits.clone();
    let outcome = state
        .db(move |s| {
            s.store
                .create_device(&record, &source, &limits, || generate_device_id(|_| false))
        })
        .await
        .map_err(IntoResponse::into_response)?;
    match outcome {
        NewDeviceOutcome::Created(id) => Ok((id, Some(password))),
        NewDeviceOutcome::TotalCapReached => {
            tracing::warn!("device registration refused: relay device cap reached");
            Err((
                StatusCode::SERVICE_UNAVAILABLE,
                Json(json!({ "error": "relay device capacity reached", "code": "device_cap" })),
            )
                .into_response())
        }
        NewDeviceOutcome::SourceCapReached => Err((
            StatusCode::TOO_MANY_REQUESTS,
            Json(json!({
                "error": "too many devices registered from this network",
                "code": "source_device_cap",
            })),
        )
            .into_response()),
    }
}

/// Resolve a viewer's SSO identity from the credential on the connect request.
/// Accepts either an opaque relay token (issued by `/v1/auth/sso/callback` or
/// `/verify`) or, as a fallback, a raw OIDC ID token. Returns `None` when SSO is
/// disabled, the credential is absent/invalid, or the raw token fails
/// verification.
pub(in crate::routes) async fn sso_viewer_identity(
    state: &AppState,
    credential: Option<&str>,
) -> Option<OidcClaims> {
    let provider = state.oidc.as_ref()?;
    let token = credential?.trim();
    if token.is_empty() {
        return None;
    }
    // Fast path: it's a relay token minted by this relay.
    if let Some(claims) = provider.resolve_relay_token(token) {
        return Some(claims);
    }
    // Fallback: a raw ID token (verify signature + iss/aud/exp).
    provider.verify_token(token.to_string()).await.ok()
}

/// Build a single pending-session JSON payload. Shared by the
/// backward-compatible single-session response and the `all=true` array so the
/// shape never drifts between the two modes.
fn pending_session_payload(
    state: &AppState,
    headers: &HeaderMap,
    session_id: &str,
    session_token: &str,
    device: &DeviceRecord,
) -> Value {
    let (agreed, e2ee_secret) = state
        .ephemeral
        .read()
        .session(session_id)
        .map(|session| (session.transport.clone(), session.e2ee_secret.clone()))
        .unwrap_or_else(|| ("WEBRTC".into(), None));
    let relay_endpoint = relay_endpoint(headers, None, &state.public_scheme);
    let mut body = json!({
        "sessionId": session_id,
        "sessionToken": session_token,
        "relayEndpoint": relay_endpoint,
        "hostCertB64": device.host_cert_b64.clone(),
        "iceServers": ice_servers_for_user(session_id),
        "agreedTransport": agreed,
    });
    if let Some(secret) = e2ee_secret {
        body["e2eeSecret"] = json!(secret);
    }
    body
}

/// `GET /v1/devices/{id}/queue` — inspect a device's connection queue.
///
/// A device bearer `token` yields the full queue (host view). A viewer's
/// `token` paired with `viewerId` reports that viewer's position, or — once the
/// relay has promoted it — hands over the live session credentials (consumed on
/// pickup so they are returned exactly once).
pub(in crate::routes) async fn device_queue(
    State(state): State<AppState>,
    Path(id): Path<String>,
    headers: HeaderMap,
    Query(query): Query<QueueQuery>,
) -> impl IntoResponse {
    let Some(token) = bearer_token(&headers) else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "bearer token required" })),
        )
            .into_response();
    };
    // Host view: device owner reads the whole queue.
    let lookup = id.clone();
    if let Some(device) = db!(state, |s| s.store.get_device(&lookup))
        && device_token_matches(&device.token, token)
    {
        let (count, entries): (usize, Vec<Value>) = {
            let e = state.ephemeral.read();
            let queue = e.viewer_queues.get(&id).cloned().unwrap_or_default();
            let total = queue.len();
            let entries = queue
                .iter()
                .enumerate()
                .map(|(i, viewer)| {
                    json!({
                        "viewerId": viewer.viewer_id,
                        "position": i + 1,
                        "queuedAt": viewer.queued_at,
                        "estimatedWaitSeconds": (i + 1) as u64 * ESTIMATED_WAIT_PER_VIEWER_SEC,
                    })
                })
                .collect();
            (total, entries)
        };
        return (
            StatusCode::OK,
            Json(json!({ "deviceId": id, "status": "ok", "count": count, "queue": entries })),
        )
            .into_response();
    }
    if query.viewer_id.is_empty() {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "authentication required" })),
        )
            .into_response();
    }
    // Promoted? Authenticate by the viewer's queue token, then hand over + drop.
    // Bind out of the read lock before taking the write lock — parking_lot's
    // RwLock is not reentrant, so holding the read guard across the write would
    // deadlock.
    let promo = state
        .ephemeral
        .read()
        .promoted_viewers
        .get(&query.viewer_id)
        .cloned();
    if let Some(promo) = promo {
        if !device_token_matches(&promo.viewer_token, token) {
            return (
                StatusCode::UNAUTHORIZED,
                Json(json!({ "error": "invalid token" })),
            )
                .into_response();
        }
        state
            .ephemeral
            .write()
            .promoted_viewers
            .remove(&query.viewer_id);
        return (
            StatusCode::OK,
            Json(json!({
                "status": "promoted",
                "sessionId": promo.session_id,
                "token": promo.token,
            })),
        )
            .into_response();
    }
    // Still waiting: report the viewer's 1-based position. Each poll keeps
    // the entry alive; a viewer that stops polling for
    // QUEUED_VIEWER_IDLE_TTL_SEC is dropped by the eviction sweep.
    let position = state
        .ephemeral
        .write()
        .viewer_queues
        .get_mut(&id)
        .and_then(|queue| {
            let index = queue.iter().position(|v| {
                v.viewer_id == query.viewer_id && device_token_matches(&v.token, token)
            })?;
            queue[index].last_seen = now_epoch();
            Some(index)
        });
    match position {
        Some(idx) => {
            let pos = idx + 1;
            (
                StatusCode::OK,
                Json(json!({
                    "status": "queued",
                    "position": pos,
                    "estimatedWaitSeconds": pos as u64 * ESTIMATED_WAIT_PER_VIEWER_SEC,
                })),
            )
                .into_response()
        }
        None => (
            StatusCode::NOT_FOUND,
            Json(json!({ "status": "not_queued", "error": "viewer not in queue" })),
        )
            .into_response(),
    }
}
