//! Device lifecycle handlers: registration, connection, listing, heartbeats,
//! pending-session polling, and pinning.

use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::IntoResponse;
use axum::Json;
use serde::Deserialize;
use serde_json::{json, Value};

use crate::auth::{
    generate_device_id, generate_password, hash_password_off_thread, verify_password_off_thread,
    verify_totp,
};
use crate::sso::{groups_allow_access, OidcClaims};
use crate::state::{
    AppState, AuthQuery, ConnectDeviceRequest, DeviceListItem, DeviceRecord, HeartbeatRequest,
    PendingQuery, QueueQuery, QueuedViewer, RegisterDeviceRequest, RegisterHostRequest,
    ESTIMATED_WAIT_PER_VIEWER_SEC, RATE_MAX_CONNECT, RATE_MAX_DEFAULT,
};
use crate::store::ReregisterResult;
use crate::util::{
    bearer_token, client_ip, device_online, device_token_matches, hash_viewer_ip,
    ice_servers_for_user, now_epoch, rate_limited, relay_endpoint, resolve_authed_device,
    touch_session_unless_ghost,
};

use super::{record_session_log, PeerAddr};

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
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_DEFAULT) {
        return (
            StatusCode::TOO_MANY_REQUESTS,
            Json(json!({ "error": "rate limit exceeded" })),
        )
            .into_response();
    }
    // Authentication must complete before any durable mutation. In
    // particular, a bad/unsupported OIDC credential must never leave behind a
    // newly-created device or modify an existing one.
    let verified_claims = match (&body.oidc_token, &state.oidc) {
        (Some(token), Some(provider)) => match provider.verify_token(token.clone()).await {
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
    let existing_owner = body
        .device_id
        .as_deref()
        .zip(body.token.as_deref())
        .is_some_and(|(id, token)| {
            state
                .store
                .get_device(id)
                .is_some_and(|device| device_token_matches(&device.token, token))
        });
    if !enrollment_allowed && !existing_owner {
        return (StatusCode::FORBIDDEN, Json(json!({"error": "Device enrollment requires relay administrator approval", "code": "enrollment_required"}))).into_response();
    }
    // Re-registering an EXISTING device_id requires owner proof (the device
    // token), compared in constant time. `reregister_device` performs the token
    // check and the profile update under a single connection hold so a
    // concurrent request cannot race the check against the update (the TOCTOU
    // guarantee the old HashMap lock gave). A non-existent requested id falls
    // through to a fresh registration (which assigns a new random id).
    let created = if let Some(rid) = body.device_id.as_deref().filter(|s| !s.is_empty()) {
        match state.store.reregister_device(
            rid,
            &body.name,
            &body.platform,
            body.host_cert_b64.as_deref(),
            body.token.as_deref().unwrap_or(""),
            now_epoch(),
        ) {
            ReregisterResult::Unavailable => {
                return (
                    StatusCode::SERVICE_UNAVAILABLE,
                    Json(json!({ "error": "relay database unavailable; retry shortly" })),
                )
                    .into_response();
            }
            ReregisterResult::InvalidToken => {
                return (
                    StatusCode::UNAUTHORIZED,
                    Json(json!({ "error": "device token required to update an existing device" })),
                )
                    .into_response();
            }
            ReregisterResult::Ok => Some((rid.to_string(), None)),
            ReregisterResult::NotFound if enrollment_allowed => {
                create_new_device(&state, &body).await
            }
            ReregisterResult::NotFound => {
                return (
                    StatusCode::UNAUTHORIZED,
                    Json(json!({"error": "Device registration no longer exists"})),
                )
                    .into_response()
            }
        }
    } else {
        create_new_device(&state, &body).await
    };
    let Some((device_id, generated_password)) = created else {
        return (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({ "error": "password hashing worker failed" })),
        )
            .into_response();
    };
    let Some(device) = state.store.get_device(&device_id) else {
        return (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(json!({ "error": "device missing after register" })),
        )
            .into_response();
    };
    // Bind only the identity verified above. When no token is supplied any
    // existing binding is left intact, so a bare re-registration cannot
    // silently downgrade an enterprise-managed device.
    if let Some(claims) = verified_claims {
        state.sso_store.link_device(&device_id, &claims);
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
    if rate_limited(&state, &client_ip(&headers, peer.0), RATE_MAX_CONNECT) {
        return (
            StatusCode::TOO_MANY_REQUESTS,
            Json(json!({ "error": "rate limit exceeded" })),
        )
            .into_response();
    }
    let Some(device) = state.store.get_device(&body.device_id) else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid device credentials" })),
        )
            .into_response();
    };
    if device.password_hash.is_empty()
        || !verify_password_off_thread(body.password.clone(), device.password_hash.clone()).await
    {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "invalid device credentials" })),
        )
            .into_response();
    }
    // 2FA: when the device has a stored TOTP secret, an additional one-time code
    // is required (RFC 6238). Checked after the password so a valid password
    // without the code still reveals nothing beyond "invalid credentials".
    if let Some(secret) = &device.totp_secret {
        let Some(code) = body.totp_code.as_deref() else {
            return (
                StatusCode::UNAUTHORIZED,
                Json(json!({ "error": "2FA code required" })),
            )
                .into_response();
        };
        if !verify_totp(secret, code, now_epoch() as u64) {
            return (
                StatusCode::UNAUTHORIZED,
                Json(json!({ "error": "invalid 2FA code" })),
            )
                .into_response();
        }
    }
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
    if let Some(host_sso) = state.sso_store.get_device_mapping(&device.id) {
        match sso_viewer_identity(&state, body.oidc_token.as_deref()).await {
            Some(claims) => {
                // Global allowlist (RELAY_SSO_REQUIRED_GROUPS).
                if !groups_allow_access(&claims.groups, &state.sso_required_groups) {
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
                    return (
                        StatusCode::FORBIDDEN,
                        Json(json!({ "error": "viewer is not in the host's allowed SSO groups" })),
                    )
                        .into_response();
                }
            }
            None => {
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
    let token = uuid::Uuid::new_v4().to_string();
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
        let has_active = e.sessions.values().any(|dev| dev == &device.id);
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
                viewer_ip_hash: hash_viewer_ip(&client_ip(&headers, peer.0)),
            });
            drop(e);
            Admission::Queued {
                viewer_id,
                token: vtoken,
                position,
                estimated,
            }
        } else {
            let now = now_epoch();
            // Open the session across every ephemeral map in one transactional write.
            e.session_transports
                .insert(session_id.clone(), agreed.clone());
            e.sessions.insert(session_id.clone(), device.id.clone());
            e.session_tokens.insert(session_id.clone(), token.clone());
            e.session_activity.insert(session_id.clone(), now);
            e.session_created.insert(session_id.clone(), now);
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
    // Optional per-session password rotation (?rotate_password=true): mint a
    // fresh random password, invalidate the old hash immediately, and surface
    // the new plaintext once. Runs after every auth gate so only a holder of
    // the current credential can rotate it. Only a viewer that was actually
    // admitted to a session reaches this point — a queued viewer never
    // rotates (and never loses) the password.
    let rotated_password = if query.rotate_password.unwrap_or(false) {
        let fresh = generate_password();
        let Some(fresh_hash) = hash_password_off_thread(fresh.clone()).await else {
            // Roll the just-opened ephemeral session back so the failed
            // request leaves no phantom session behind.
            let mut e = state.ephemeral.write();
            e.sessions.remove(&session_id);
            e.session_tokens.remove(&session_id);
            e.session_transports.remove(&session_id);
            e.session_activity.remove(&session_id);
            e.session_created.remove(&session_id);
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(json!({ "error": "password hashing worker failed" })),
            )
                .into_response();
        };
        if state
            .store
            .set_device_password_hash(&device.id, &fresh_hash)
        {
            tracing::info!("rotated password for device {}", device.id);
            Some(fresh)
        } else {
            None
        }
    } else {
        None
    };
    state
        .store
        .insert_session(&session_id, &device.id, &token, &agreed, now_epoch());
    record_session_log(
        &state,
        &device.id,
        &session_id,
        &agreed,
        &client_ip(&headers, peer.0),
    );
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
        "token": token,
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
    Json(body): Json<HeartbeatRequest>,
) -> impl IntoResponse {
    let Some(device) = state.store.get_device(&body.device_id) else {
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
    state.store.set_device_last_seen(&body.device_id, last_seen);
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
    let Some(caller) = resolve_authed_device(
        &state,
        query.device_id.as_deref(),
        query.session_id.as_deref(),
        bearer_token(&headers),
    ) else {
        return (
            StatusCode::UNAUTHORIZED,
            Json(json!({ "error": "authentication required" })),
        )
            .into_response();
    };
    let devices = state.store.list_devices();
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
    let Some(device) = state.store.get_device(&query.device_id) else {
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
        // Every pending session owned by this device, paired with its token.
        // Read under one lock, collect the ids+tokens, then build payloads
        // (which themselves take a transport read lock) outside it.
        let entries: Vec<(String, String)> = {
            let e = state.ephemeral.read();
            let session_ids: Vec<String> = e
                .sessions
                .iter()
                .filter(|(_, dev)| *dev == &query.device_id)
                .map(|(sid, _)| sid.clone())
                .collect();
            session_ids
                .into_iter()
                .filter_map(|sid| e.session_tokens.get(&sid).map(|tok| (sid, tok.clone())))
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
    let session_id = state
        .ephemeral
        .read()
        .sessions
        .iter()
        .find_map(|(session_id, device_id)| {
            (device_id == &query.device_id).then(|| session_id.clone())
        });
    let Some(session_id) = session_id else {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "error": "no pending session" })),
        )
            .into_response();
    };
    let Some(session_token) = state
        .ephemeral
        .read()
        .session_tokens
        .get(&session_id)
        .cloned()
    else {
        return (
            StatusCode::NOT_FOUND,
            Json(json!({ "error": "session expired" })),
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
    Path(id): Path<String>,
    Json(body): Json<crate::state::PinDeviceRequest>,
) -> impl IntoResponse {
    let Some(device) = state.store.get_device(&id) else {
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
    state.store.set_device_pinned(&id, body.pinned);
    (
        StatusCode::OK,
        Json(json!({ "ok": true, "pinned": body.pinned })),
    )
        .into_response()
}

/// Insert a brand-new device record (the requested id is known to be free).
/// Returns its id and the one-time generated password.
async fn create_new_device(
    state: &AppState,
    body: &RegisterDeviceRequest,
) -> Option<(String, Option<String>)> {
    let id = generate_device_id(|candidate| state.store.device_exists(candidate));
    let password = generate_password();
    let token = uuid::Uuid::new_v4().to_string();
    let password_hash = hash_password_off_thread(password.clone()).await?;
    state.store.upsert_device(&DeviceRecord {
        id: id.clone(),
        name: body.name.clone(),
        platform: body.platform.clone(),
        public_key: String::new(),
        password_hash,
        token,
        agreed_transport: String::new(),
        host_cert_b64: body.host_cert_b64.clone(),
        last_seen: now_epoch(),
        pinned: false,
        totp_secret: None,
    });
    Some((id, Some(password)))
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
    let (agreed, e2ee_secret) = {
        let e = state.ephemeral.read();
        let agreed = e
            .session_transports
            .get(session_id)
            .cloned()
            .unwrap_or_else(|| "WEBRTC".into());
        let secret = e.session_e2ee_secrets.get(session_id).cloned();
        (agreed, secret)
    };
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
    if let Some(device) = state.store.get_device(&id) {
        if device_token_matches(&device.token, token) {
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
        if promo.viewer_token != token {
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
    // Still waiting: report the viewer's 1-based position.
    let position = state
        .ephemeral
        .read()
        .viewer_queues
        .get(&id)
        .and_then(|queue| {
            queue.iter().position(|v| {
                v.viewer_id == query.viewer_id && device_token_matches(&v.token, token)
            })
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
