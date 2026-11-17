//! Shared helpers: time, rate limiting, ICE, endpoint URLs.

use std::collections::{HashMap, HashSet};
use std::net::{IpAddr, SocketAddr};
use std::path::PathBuf;
use std::sync::LazyLock;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use axum::http::HeaderMap;
use base64::Engine;
use serde_json::{Value, json};

use crate::rate_limit::{SourceKey, canonical_ip};
use crate::state::{
    AppState, MAX_OPEN_SESSIONS, MAX_SESSIONS_PER_DEVICE, ONLINE_TIMEOUT_SEC,
    PENDING_TRANSFER_TTL_SEC, PROMOTED_PICKUP_TTL_SEC, PromotedSession, QUEUED_VIEWER_IDLE_TTL_SEC,
    RATE_WINDOW, RelayEphemeralState, SESSION_UNSIGNALED_EVICTION_SEC,
    SESSION_UNSIGNALED_TOUCH_GRACE_SEC, SessionCredentials, SessionLogEntry, SessionRole,
    TransferRequest, WEBRTC_SIGNAL_TTL_SEC,
};
use crate::store::StoreResult;

/// Path of the legacy JSON device file — now only consulted once on startup to
/// migrate its contents into the SQLite store (see [`RelayStore::migrate_from_json`]).
pub fn devices_file_path() -> PathBuf {
    std::env::var("RELAY_DEVICES_FILE")
        .map(PathBuf::from)
        .unwrap_or_else(|_| PathBuf::from("relay/devices.json"))
}

/// Path of the SQLite registry (`RELAY_DB_FILE`, default `relay/relay.db`).
pub fn relay_db_path() -> PathBuf {
    std::env::var("RELAY_DB_FILE")
        .map(PathBuf::from)
        .unwrap_or_else(|_| PathBuf::from("relay/relay.db"))
}

pub fn relay_endpoint(headers: &HeaderMap, addr: Option<SocketAddr>, scheme: &str) -> String {
    let host = headers
        .get("host")
        .and_then(|value| value.to_str().ok())
        .filter(|value| !value.is_empty())
        .map(str::to_string)
        .unwrap_or_else(|| {
            addr.map(|socket| format!("{}:{}", socket.ip(), socket.port()))
                .unwrap_or_else(|| "localhost:8080".into())
        });
    format!("{scheme}://{host}")
}

pub fn now_epoch() -> f64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs_f64()
}

pub fn device_online(last_seen: f64) -> bool {
    now_epoch() - last_seen < ONLINE_TIMEOUT_SEC
}

/// Resolve the caller IP for rate limiting.
///
/// `X-Forwarded-For` is honored ONLY when the immediate TCP peer is a configured
/// trusted proxy (`RELAY_TRUSTED_PROXIES`, empty by default). Otherwise the
/// on-the-wire peer address is authoritative, so a client cannot spoof a forged
/// `X-Forwarded-For` to dodge per-network rate limits.
pub fn client_ip(headers: &HeaderMap, addr: Option<SocketAddr>) -> String {
    client_ip_with(headers, addr, trusted_proxies())
}

/// [`client_ip`] with an explicit trusted-proxy list (pure, for tests).
///
/// Proxies *append* the address they received the request from, so only the
/// right-hand end of `X-Forwarded-For` is trustworthy: anything to the left was
/// supplied by the client. The chain is walked right-to-left, skipping hops
/// that are themselves trusted proxies; the first untrusted hop is the client.
/// An unparseable hop stops the walk (everything left of it is unverifiable).
/// Addresses are canonicalized (IPv4-mapped IPv6 folds to IPv4).
pub fn client_ip_with(
    headers: &HeaderMap,
    addr: Option<SocketAddr>,
    trusted: &[TrustedProxy],
) -> String {
    let Some(peer_ip) = addr.map(|socket| canonical_ip(socket.ip())) else {
        return "127.0.0.1".into();
    };
    if !ip_trusted_by(peer_ip, trusted) {
        return peer_ip.to_string();
    }
    let hops: Vec<&str> = headers
        .get_all("x-forwarded-for")
        .iter()
        .filter_map(|value| value.to_str().ok())
        .flat_map(|value| value.split(','))
        .map(str::trim)
        .filter(|hop| !hop.is_empty())
        .collect();
    let mut client = peer_ip;
    for hop in hops.iter().rev() {
        let Ok(ip) = hop.parse::<IpAddr>().map(canonical_ip) else {
            break;
        };
        client = ip;
        if !ip_trusted_by(ip, trusted) {
            break;
        }
    }
    client.to_string()
}

/// SHA-256 of the viewer IP, base64url-encoded. Used for session-history
/// attribution without storing a raw (re-identifiable) client address.
pub fn hash_viewer_ip(ip: &str) -> String {
    let digest = ring::digest::digest(&ring::digest::SHA256, ip.as_bytes());
    base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(digest.as_ref())
}

/// A trusted-proxy allowlist entry parsed from `RELAY_TRUSTED_PROXIES`.
pub enum TrustedProxy {
    /// Exact IP match (spec had no `/`).
    Exact(IpAddr),
    /// CIDR match — network bytes already masked to the prefix.
    V4 {
        net: [u8; 4],
        prefix: u8,
    },
    V6 {
        net: [u8; 16],
        prefix: u8,
    },
}

/// Parse a comma-separated list of IPs / CIDRs. Pure (no global state) so it can
/// be unit-tested deterministically. Invalid entries are silently skipped.
pub fn parse_trusted_proxies(raw: &str) -> Vec<TrustedProxy> {
    raw.split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .filter_map(parse_trusted_entry)
        .collect()
}

fn parse_trusted_entry(spec: &str) -> Option<TrustedProxy> {
    if let Some((addr_str, prefix_str)) = spec.split_once('/') {
        let prefix: u8 = prefix_str.parse().ok()?;
        match addr_str.parse::<IpAddr>().ok()? {
            IpAddr::V4(a) => {
                let mut net = a.octets();
                mask_v4(&mut net, prefix);
                Some(TrustedProxy::V4 { net, prefix })
            }
            IpAddr::V6(a) => {
                let mut net = a.octets();
                mask_v6(&mut net, prefix);
                Some(TrustedProxy::V6 { net, prefix })
            }
        }
    } else {
        Some(TrustedProxy::Exact(spec.parse::<IpAddr>().ok()?))
    }
}

fn mask_v4(bytes: &mut [u8; 4], prefix: u8) {
    let p = prefix.min(32) as u32;
    let mask: u32 = if p == 0 { 0 } else { (!0u32) << (32 - p) };
    let val = u32::from_be_bytes(*bytes) & mask;
    *bytes = val.to_be_bytes();
}

fn mask_v6(bytes: &mut [u8; 16], prefix: u8) {
    let p = (prefix.min(128)) as usize;
    for (i, byte) in bytes.iter_mut().enumerate() {
        let bits = p.saturating_sub(i * 8).min(8);
        *byte &= if bits == 0 { 0 } else { 0xFFu8 << (8 - bits) };
    }
}

/// Does `ip` fall within any parsed `entries`? Pure -> testable.
pub fn ip_trusted_by(ip: IpAddr, entries: &[TrustedProxy]) -> bool {
    entries.iter().any(|entry| trusted_match(entry, ip))
}

fn trusted_match(entry: &TrustedProxy, ip: IpAddr) -> bool {
    match (entry, ip) {
        (TrustedProxy::Exact(a), b) => *a == b,
        (TrustedProxy::V4 { net, prefix }, IpAddr::V4(a)) => {
            let mut octets = a.octets();
            mask_v4(&mut octets, *prefix);
            octets == *net
        }
        (TrustedProxy::V6 { net, prefix }, IpAddr::V6(a)) => {
            let mut octets = a.octets();
            mask_v6(&mut octets, *prefix);
            octets == *net
        }
        _ => false,
    }
}

/// Process-wide trusted-proxy allowlist, read once from `RELAY_TRUSTED_PROXIES`.
fn trusted_proxies() -> &'static [TrustedProxy] {
    static TRUSTED: LazyLock<Vec<TrustedProxy>> = LazyLock::new(|| {
        parse_trusted_proxies(&std::env::var("RELAY_TRUSTED_PROXIES").unwrap_or_default())
    });
    &TRUSTED
}

/// Constant-time byte comparison so token material is not leaked via timing.
pub fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    let len_eq = a.len() == b.len();
    let n = a.len().min(b.len());
    let mut diff: u8 = if len_eq { 0 } else { 1 };
    for i in 0..n {
        diff |= a[i] ^ b[i];
    }
    diff == 0
}

/// Extract an RFC 6750 bearer credential from the Authorization header.
/// Tokens in URL query strings are intentionally unsupported because URLs are
/// routinely retained by access logs, browser history, and monitoring tools.
pub fn bearer_token(headers: &HeaderMap) -> Option<&str> {
    headers
        .get(axum::http::header::AUTHORIZATION)?
        .to_str()
        .ok()?
        .strip_prefix("Bearer ")
        .map(str::trim)
        .filter(|token| !token.is_empty())
}

/// Validate a device owner bearer token (constant-time). Empty stored or
/// supplied tokens never match.
pub fn device_token_matches(stored: &str, supplied: &str) -> bool {
    let supplied = supplied.trim();
    !stored.is_empty()
        && !supplied.is_empty()
        && constant_time_eq(stored.as_bytes(), supplied.as_bytes())
}

/// Charge one request from `ip` against the default per-network API budget
/// (`max_requests` per [`RATE_WINDOW`]). Returns `true` when it must be
/// refused. See [`crate::rate_limit`] for the bucket keying.
pub fn rate_limited(state: &AppState, ip: &str, max_requests: usize) -> bool {
    rate_limited_for(state, "api", ip, max_requests, RATE_WINDOW)
}

/// [`rate_limited`] with an explicit scope and window.
pub fn rate_limited_for(
    state: &AppState,
    scope: &str,
    ip: &str,
    max_requests: usize,
    window: Duration,
) -> bool {
    state.limiter.check(scope, ip, max_requests as u64, window)
}

/// Stable, non-reversible identifier for the network a request came from
/// (IPv4 /32 or IPv6 /64), used to attribute device registrations without
/// storing raw client addresses.
pub fn registration_source(ip: &str) -> String {
    hash_viewer_ip(&SourceKey::from_ip_str(ip).subnet)
}

/// Pending enumeration gives an unsignaled invitation a short admission grace.
pub fn touch_session_unless_ghost(state: &AppState, session_id: &str) -> bool {
    let now = now_epoch();
    let mut e = state.ephemeral.write();
    let Some(created) = e.session_created.get(session_id).copied() else {
        return false;
    };
    if !e.sessions.contains_key(session_id)
        || e.signaled_sessions.contains(session_id)
        || now - created > SESSION_UNSIGNALED_TOUCH_GRACE_SEC
    {
        return false;
    }
    e.session_activity.insert(session_id.to_string(), now);
    true
}

/// Outcome of the in-memory half of a session-token check.
enum CachedToken {
    Valid(SessionRole),
    Invalid,
    Unknown(u64),
}

fn check_cached_token(state: &AppState, session_id: &str, token: &str) -> CachedToken {
    // Read lock only: a wrong or unknown token must never take the write lock.
    let e = state.ephemeral.read();
    if e.pending_evictions.contains_key(session_id) {
        return CachedToken::Invalid;
    }
    let viewer = e.session_tokens.get(session_id);
    let host = e.session_host_tokens.get(session_id);
    if viewer.is_none() && host.is_none() {
        return CachedToken::Unknown(e.eviction_revision);
    }
    // Compare against both so the timing does not reveal which one matched.
    let viewer_ok = viewer.is_some_and(|t| constant_time_eq(t.as_bytes(), token.as_bytes()));
    let host_ok = host.is_some_and(|t| constant_time_eq(t.as_bytes(), token.as_bytes()));
    match (viewer_ok, host_ok) {
        (true, false) => CachedToken::Valid(SessionRole::Viewer),
        (false, true) => CachedToken::Valid(SessionRole::Host),
        // A session cached without its host token falls back to the durable
        // ledger, which mints one for pre-role rows.
        (false, false) if host.is_none() => CachedToken::Unknown(e.eviction_revision),
        _ => CachedToken::Invalid,
    }
}

/// Validate a session bearer token of either role.
///
/// See [`validate_session_role`]; this is the role-agnostic form used by the
/// endpoints both sides may call (signal reads, ICE servers, close, status).
pub async fn validate_session_token(
    state: &AppState,
    session_id: &str,
    token: &str,
) -> StoreResult<bool> {
    Ok(validate_session_role(state, session_id, token)
        .await?
        .is_some())
}

/// Validate a session bearer token and report which side holds it.
///
/// Every session has two tokens: the viewer token (returned to whoever opened
/// the session) and the host token (returned only to the host device's
/// authenticated pending poll). Fast path: the in-memory auth cache, checked
/// under a *read* lock; the write lock is taken only after a token matched, to
/// refresh activity. A session that is cached with different tokens is
/// rejected without touching SQLite. Slow path (cache miss, e.g. after a
/// restart): the durable ledger, read on the blocking pool; on success the
/// ephemeral maps are re-populated so later signal polls stay hot. A ledger
/// row that predates host tokens gets one minted here.
pub async fn validate_session_role(
    state: &AppState,
    session_id: &str,
    token: &str,
) -> StoreResult<Option<SessionRole>> {
    if session_id.is_empty() || token.is_empty() {
        return Ok(None);
    }
    loop {
        let revision = match check_cached_token(state, session_id, token) {
            CachedToken::Valid(role) => {
                let mut e = state.ephemeral.write();
                if !e.sessions.contains_key(session_id)
                    || e.pending_evictions.contains_key(session_id)
                {
                    return Ok(None);
                }
                e.session_activity
                    .insert(session_id.to_string(), now_epoch());
                return Ok(Some(role));
            }
            CachedToken::Invalid => return Ok(None),
            CachedToken::Unknown(revision) => revision,
        };
        let sid = session_id.to_string();
        let Some(mut row) = state.db(move |s| s.store.get_session(&sid)).await? else {
            return Ok(None);
        };
        if row.ended_at.is_some() {
            return Ok(None);
        }
        if row.host_token.is_empty() {
            let (sid, candidate) = (session_id.to_string(), uuid::Uuid::new_v4().to_string());
            match state
                .db(move |s| s.store.ensure_session_host_token(&sid, &candidate))
                .await?
            {
                Some(host_token) => row.host_token = host_token,
                None => return Ok(None),
            }
        }
        let viewer_ok = constant_time_eq(row.token.as_bytes(), token.as_bytes());
        let host_ok = constant_time_eq(row.host_token.as_bytes(), token.as_bytes());
        let role = match (viewer_ok, host_ok) {
            (true, false) => SessionRole::Viewer,
            (false, true) => SessionRole::Host,
            _ => return Ok(None),
        };
        let now = now_epoch();
        let mut e = state.ephemeral.write();
        if e.pending_evictions.contains_key(session_id) {
            return Ok(None);
        }
        // A close may have persisted after SQLite returned the row but before we
        // acquired this lock. Reread it if that happened during our lookup.
        if revision != e.eviction_revision {
            continue;
        }
        e.sessions
            .insert(session_id.to_string(), row.device_id.clone());
        e.session_created
            .insert(session_id.to_string(), row.started_at.max(0.0).min(now));
        e.session_tokens
            .insert(session_id.to_string(), row.token.clone());
        e.session_host_tokens
            .insert(session_id.to_string(), row.host_token.clone());
        e.session_transports
            .insert(session_id.to_string(), row.transport.clone());
        e.session_activity.insert(session_id.to_string(), now);
        return Ok(Some(role));
    }
}

/// Shared secret for coturn TURN REST (HMAC-SHA1). Prefer `TURN_SECRET`, fall
/// back to `TURN_CREDENTIAL` so existing compose env keeps working.
pub fn turn_shared_secret() -> Option<String> {
    std::env::var("TURN_SECRET")
        .ok()
        .filter(|v| !v.trim().is_empty())
        .or_else(|| {
            std::env::var("TURN_CREDENTIAL")
                .ok()
                .filter(|v| !v.trim().is_empty())
        })
        .map(|v| v.trim().to_string())
}

/// TTL for time-limited TURN REST credentials (seconds). Default 1h.
pub fn turn_credential_ttl_secs() -> u64 {
    std::env::var("TURN_CREDENTIAL_TTL_SECS")
        .ok()
        .and_then(|v| v.parse().ok())
        .filter(|v| *v >= 60)
        .unwrap_or(3_600)
}

/// Issue coturn REST credentials: username = `{expiry}:{id}`, password =
/// base64(HMAC-SHA1(secret, username)). Coturn must run with `use-auth-secret`
/// + `static-auth-secret=<same secret>`.
pub fn issue_turn_rest_credentials(user_id: &str) -> Option<(String, String, u64)> {
    let secret = turn_shared_secret()?;
    let ttl = turn_credential_ttl_secs();
    let expiry = now_epoch() as u64 + ttl;
    let safe_id = if user_id.trim().is_empty() {
        "anon"
    } else {
        user_id.trim()
    };
    // Coturn REST username: expiry timestamp + opaque id (no colons in id).
    let id = safe_id.replace(':', "_");
    let username = format!("{expiry}:{id}");
    let key = ring::hmac::Key::new(ring::hmac::HMAC_SHA1_FOR_LEGACY_USE_ONLY, secret.as_bytes());
    let tag = ring::hmac::sign(&key, username.as_bytes());
    let credential = base64::engine::general_purpose::STANDARD.encode(tag.as_ref());
    Some((username, credential, expiry))
}

pub fn ice_servers() -> Vec<Value> {
    ice_servers_for_user("lumina")
}

/// ICE server list for a specific authenticated principal (device / session).
/// When a TURN shared secret is configured, credentials are time-limited REST
/// tokens — the long-lived secret never leaves the relay process.
pub fn ice_servers_for_user(user_id: &str) -> Vec<Value> {
    let mut servers = Vec::new();

    let stun_urls = std::env::var("STUN_URLS")
        .ok()
        .filter(|value| !value.trim().is_empty())
        .or_else(|| {
            std::env::var("STUN_URL")
                .ok()
                .filter(|value| !value.trim().is_empty())
        })
        .unwrap_or_else(|| "stun:stun.l.google.com:19302".into());
    for url in split_ice_urls(&stun_urls) {
        servers.push(json!({ "urls": [url] }));
    }

    let turn_urls = std::env::var("TURN_URLS")
        .ok()
        .filter(|value| !value.trim().is_empty())
        .or_else(|| {
            std::env::var("TURN_URL")
                .ok()
                .filter(|value| !value.trim().is_empty())
        })
        .unwrap_or_default();
    if turn_urls.trim().is_empty() {
        return servers;
    }

    let mut entry = json!({ "urls": split_ice_urls(&turn_urls) });
    if let Some((username, credential, _expiry)) = issue_turn_rest_credentials(user_id) {
        entry["username"] = json!(username);
        entry["credential"] = json!(credential);
        entry["credentialType"] = json!("password");
    } else {
        // Production rule: never echo TURN_CREDENTIAL / static-auth-secret to
        // clients. Without TURN_SECRET (or TURN_CREDENTIAL used as REST secret),
        // advertise TURN URLs only — clients will fail over to STUN/host paths.
        tracing::warn!(
            "TURN_URLS set but no TURN_SECRET/TURN_CREDENTIAL for REST credentials; \
             advertising bare TURN URLs (no client credentials)"
        );
    }
    servers.push(entry);
    servers
}

pub fn split_ice_urls(raw: &str) -> Vec<String> {
    raw.split(',')
        .map(str::trim)
        .filter(|url| !url.is_empty())
        .map(str::to_string)
        .collect()
}

/// Resolve the caller's device id from a device token OR a session token.
/// Returns `Some(device_id)` on success, `None` when unauthenticated.
pub async fn resolve_authed_device(
    state: &AppState,
    device_id: Option<&str>,
    session_id: Option<&str>,
    token: Option<&str>,
) -> StoreResult<Option<String>> {
    let Some(token) = token.map(str::trim).filter(|t| !t.is_empty()) else {
        return Ok(None);
    };
    if let Some(sid) = session_id.map(str::trim).filter(|s| !s.is_empty()) {
        if validate_session_token(state, sid, token).await? {
            return Ok(Some(
                state
                    .ephemeral
                    .read()
                    .sessions
                    .get(sid)
                    .cloned()
                    .unwrap_or_else(|| sid.to_string()),
            ));
        }
        return Ok(None);
    }
    if let Some(did) = device_id.map(str::trim).filter(|s| !s.is_empty()) {
        let lookup = did.to_string();
        if let Some(record) = state.db(move |s| s.store.get_device(&lookup)).await?
            && device_token_matches(&record.token, token)
        {
            return Ok(Some(did.to_string()));
        }
    }
    Ok(None)
}

/// Refusal from [`reserve_session`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SessionRefusal {
    /// The device already has [`MAX_SESSIONS_PER_DEVICE`] open sessions.
    DeviceCap,
    /// The relay already holds [`MAX_OPEN_SESSIONS`] open sessions.
    RelayCap,
}

/// Open sessions currently bound to `device_id`.
pub fn device_session_count(e: &RelayEphemeralState, device_id: &str) -> usize {
    e.sessions.values().filter(|dev| *dev == device_id).count()
}

/// Insert a freshly minted session into every ephemeral map at once, unless
/// the device already has [`MAX_SESSIONS_PER_DEVICE`] open sessions or the
/// relay [`MAX_OPEN_SESSIONS`]. The caps are checked under the caller's write
/// guard, so concurrent openers cannot overshoot them.
pub fn reserve_session(
    e: &mut RelayEphemeralState,
    session_id: &str,
    device_id: &str,
    credentials: &SessionCredentials,
    transport: &str,
    now: f64,
) -> Result<(), SessionRefusal> {
    if e.sessions.len() >= MAX_OPEN_SESSIONS {
        return Err(SessionRefusal::RelayCap);
    }
    if device_session_count(e, device_id) >= MAX_SESSIONS_PER_DEVICE {
        return Err(SessionRefusal::DeviceCap);
    }
    e.session_transports
        .insert(session_id.to_string(), transport.to_string());
    e.sessions
        .insert(session_id.to_string(), device_id.to_string());
    e.session_tokens
        .insert(session_id.to_string(), credentials.viewer.clone());
    e.session_host_tokens
        .insert(session_id.to_string(), credentials.host.clone());
    e.session_activity.insert(session_id.to_string(), now);
    e.session_created.insert(session_id.to_string(), now);
    Ok(())
}

/// Remove a session from every ephemeral map at once.
pub fn forget_session(e: &mut RelayEphemeralState, session_id: &str) {
    e.sessions.remove(session_id);
    e.session_tokens.remove(session_id);
    e.session_host_tokens.remove(session_id);
    e.session_transports.remove(session_id);
    e.session_activity.remove(session_id);
    e.session_created.remove(session_id);
    e.signaled_sessions.remove(session_id);
    e.session_e2ee_secrets.remove(session_id);
    e.webrtc_signals.remove(session_id);
}

/// Bound every per-session and queue map: drop entries whose session is no
/// longer open (a race between a token check and a close can leave one
/// behind), idle signaling rooms, queued viewers that stopped polling, empty
/// queues, and promotions nobody collected.
fn prune_ephemeral_maps(e: &mut RelayEphemeralState, now: f64) {
    let RelayEphemeralState {
        sessions,
        session_tokens,
        session_host_tokens,
        session_activity,
        session_created,
        signaled_sessions,
        pending_evictions: _,
        eviction_revision: _,
        webrtc_signals,
        session_transports,
        session_e2ee_secrets,
        viewer_queues,
        promoted_viewers,
        pending_transfers: _,
        totp_last_steps,
    } = e;
    let open = |id: &String| sessions.contains_key(id);
    session_tokens.retain(|id, _| open(id));
    session_host_tokens.retain(|id, _| open(id));
    session_activity.retain(|id, _| open(id));
    session_created.retain(|id, _| open(id));
    signaled_sessions.retain(|id| open(id));
    session_transports.retain(|id, _| open(id));
    session_e2ee_secrets.retain(|id, _| open(id));
    webrtc_signals.retain(|id, room| open(id) && now - room.last_activity < WEBRTC_SIGNAL_TTL_SEC);
    for queue in viewer_queues.values_mut() {
        queue.retain(|viewer| now - viewer.last_seen <= QUEUED_VIEWER_IDLE_TTL_SEC);
    }
    viewer_queues.retain(|_, queue| !queue.is_empty());
    promoted_viewers.retain(|_, promoted| {
        now - promoted.promoted_at <= PROMOTED_PICKUP_TTL_SEC && open(&promoted.session_id)
    });
    // A step older than the skew window can no longer be replayed.
    let counter = now as u64 / crate::auth::TOTP_STEP_SEC;
    totp_last_steps.retain(|_, step| step.saturating_add(1) >= counter);
}

/// Durably record a session that was already reserved in the ephemeral maps:
/// the ledger row and its session-history entry are written in one
/// transaction. On failure the reservation is rolled back, so a request whose
/// write failed never leaves a phantom session behind (and the caller answers
/// 5xx instead of a success the relay cannot honour after a restart).
pub async fn persist_session(
    state: &AppState,
    session_id: &str,
    device_id: &str,
    credentials: &SessionCredentials,
    transport: &str,
    viewer_ip: &str,
) -> StoreResult<()> {
    let now = now_epoch();
    let entry = SessionLogEntry {
        timestamp: now,
        device_id: device_id.to_string(),
        viewer_ip_hash: hash_viewer_ip(viewer_ip),
        session_id: session_id.to_string(),
        transport: transport.to_string(),
        started_at: now,
        ended_at: None,
        notes: String::new(),
        tags: Vec::new(),
    };
    let (sid, did, creds, transport) = (
        session_id.to_string(),
        device_id.to_string(),
        credentials.clone(),
        transport.to_string(),
    );
    let written = state
        .db(move |s| {
            s.store.insert_session_with_log(
                &sid,
                &did,
                &creds.viewer,
                &creds.host,
                &transport,
                now,
                &entry,
            )
        })
        .await;
    if let Err(error) = &written {
        tracing::error!(session_id, "failed to persist new session: {error}");
        forget_session(&mut state.ephemeral.write(), session_id);
    }
    written
}

/// Rebuild the in-memory session auth cache from durable open session rows.
///
/// After a process restart the SQLite `sessions` table still holds live tokens,
/// but `RelayEphemeralState` starts empty — without this, every in-flight
/// viewer loses signal/heartbeat auth until they reconnect. Signaling rooms and
/// rate buckets intentionally stay empty (they are not durable).
pub fn hydrate_open_sessions(state: &AppState) -> StoreResult<usize> {
    let mut open = state.store.list_open_sessions()?;
    if open.is_empty() {
        return Ok(0);
    }
    // Rows written before signaling roles have no host token: mint one now
    // so the host's next pending poll receives a host-role credential.
    for row in open.iter_mut().filter(|row| row.host_token.is_empty()) {
        let candidate = uuid::Uuid::new_v4().to_string();
        if let Some(host_token) = state
            .store
            .ensure_session_host_token(&row.session_id, &candidate)?
        {
            row.host_token = host_token;
        }
    }
    let now = now_epoch();
    let mut e = state.ephemeral.write();
    let mut n = 0usize;
    for row in open {
        e.session_host_tokens
            .insert(row.session_id.clone(), row.host_token.clone());
        e.sessions
            .insert(row.session_id.clone(), row.device_id.clone());
        e.session_created
            .insert(row.session_id.clone(), row.started_at.max(0.0).min(now));
        e.session_tokens
            .insert(row.session_id.clone(), row.token.clone());
        e.session_transports
            .insert(row.session_id.clone(), row.transport.clone());
        let activity = if row.signaled {
            e.signaled_sessions.insert(row.session_id.clone());
            // Give surviving viewers one normal liveness window to reconnect to signaling.
            now
        } else {
            row.started_at.max(0.0).min(now)
        };
        e.session_activity.insert(row.session_id, activity);
        n += 1;
    }
    Ok(n)
}

/// Drop expired support codes, never-used devices, stale sessions/tokens/
/// transports/activity, idle WebRTC rooms, and stale rate-limit buckets.
/// Called periodically by the relay on the blocking pool. Store failures are
/// logged (there is no caller to report them to) and the sweep continues with
/// the in-memory work; a session whose durable close failed stays open in the
/// ledger, and the pending close is retried on the next sweep.
pub fn evict_state(state: &AppState) {
    let now = now_epoch();

    // Support codes carry an absolute expiry timestamp.
    if let Err(error) = state.store.prune_expired_support_codes(now) {
        tracing::error!("support-code eviction failed: {error}");
    }
    // Registered-but-never-used devices (no heartbeat/refresh since creation).
    match state
        .store
        .prune_unused_devices(now, state.unused_device_ttl_secs)
    {
        Ok(0) => {}
        Ok(n) => tracing::info!("pruned {n} registered-but-unused device(s)"),
        Err(error) => tracing::error!("unused-device eviction failed: {error}"),
    }

    // WebRTC liveness belongs to each session. Device presence can still
    // support direct transports without a relay-side media lease — or when it is a
    // "ghost": opened, never exchanged a single SDP/ICE post, and older than
    // SESSION_UNSIGNALED_EVICTION_SEC no matter how often the host's pending
    // poll lists it. Collect the candidates under a brief read lock, then
    // query the durable store with NO in-memory lock held (SQLite calls must
    // never stall the relay's readers/writers).
    let candidates: Vec<_> = {
        let e = state.ephemeral.read();
        e.sessions
            .iter()
            .map(|(id, device_id)| {
                let act = e.session_activity.get(id).copied().unwrap_or(0.0);
                let created = e.session_created.get(id).copied().unwrap_or(act);
                let signaled = e.signaled_sessions.contains(id);
                let webrtc = e
                    .session_transports
                    .get(id)
                    .is_some_and(|kind| kind.eq_ignore_ascii_case("webrtc"));
                (
                    id.clone(),
                    device_id.clone(),
                    act,
                    created,
                    signaled,
                    webrtc,
                )
            })
            .collect()
    };
    let mut stale = Vec::new();
    let mut device_activity = HashMap::new();
    for (id, device_id, act, created, signaled, webrtc) in candidates {
        let dev_last = if webrtc {
            Some(0.0)
        } else {
            *device_activity.entry(device_id.clone()).or_insert_with(|| {
                match state.store.device_last_seen(&device_id) {
                    Ok(last) => Some(last.unwrap_or(0.0)),
                    Err(error) => {
                        tracing::warn!("eviction skipped on device {device_id}: {error}");
                        None
                    }
                }
            })
        };
        let Some(dev_last) = dev_last else { continue };
        if (!signaled && now - created > SESSION_UNSIGNALED_EVICTION_SEC)
            || ((signaled || !webrtc) && now - dev_last.max(act) > ONLINE_TIMEOUT_SEC)
        {
            stale.push((id, device_id, act, created, signaled));
        }
    }
    let pending = {
        let mut e = state.ephemeral.write();
        for (id, device, activity, created, signaled) in stale {
            let current_activity = e.session_activity.get(&id).copied().unwrap_or(0.0);
            if e.sessions.get(&id) != Some(&device)
                || e.session_created
                    .get(&id)
                    .copied()
                    .unwrap_or(current_activity)
                    != created
                || current_activity != activity
                || e.signaled_sessions.contains(&id) != signaled
            {
                continue;
            }
            forget_session(&mut e, &id);
            e.pending_evictions.insert(id, (device, now));
        }
        e.pending_evictions.clone()
    };
    let mut stale_devices = HashSet::new();
    for (id, (device, ended_at)) in pending {
        // Keep the tombstone until the durable close commits.
        match state.store.end_session(&id, ended_at) {
            Ok(()) => {
                let mut e = state.ephemeral.write();
                if e.pending_evictions.remove(&id).is_some() {
                    e.eviction_revision = e.eviction_revision.wrapping_add(1);
                    stale_devices.insert(device);
                }
            }
            Err(error) => tracing::error!("failed to persist evicted session {id}: {error}"),
        }
    }

    for device_id in &stale_devices {
        let still_active = state
            .ephemeral
            .read()
            .sessions
            .values()
            .any(|d| d == device_id);
        if !still_active && let Err(error) = promote_queued_viewer(state, device_id) {
            tracing::error!("failed to promote queued viewer for {device_id}: {error}");
        }
    }

    expire_pending_transfers(state, now);

    // Orphaned per-session entries, idle signaling rooms, idle queue
    // entries and uncollected promotions; then stale rate-limit buckets.
    prune_ephemeral_maps(&mut state.ephemeral.write(), now);
    state.limiter.prune();
}

/// Expire session handoffs the target never resolved: in memory when the
/// transfer outlived [`PENDING_TRANSFER_TTL_SEC`] or its minted session is
/// gone (ghost sessions are reaped after two minutes), durably for rows older
/// than the TTL (including rows only the ledger still knows after a restart).
/// The minted session of a timed-out transfer is closed with it.
fn expire_pending_transfers(state: &AppState, now: f64) {
    let expired: Vec<TransferRequest> = {
        let mut e = state.ephemeral.write();
        let ids: Vec<String> = e
            .pending_transfers
            .iter()
            .filter(|(_, transfer)| {
                now - transfer.created_at > PENDING_TRANSFER_TTL_SEC
                    || !e.sessions.contains_key(&transfer.new_session_id)
            })
            .map(|(id, _)| id.clone())
            .collect();
        let expired: Vec<TransferRequest> = ids
            .iter()
            .filter_map(|id| e.pending_transfers.remove(id))
            .collect();
        for transfer in &expired {
            forget_session(&mut e, &transfer.new_session_id);
        }
        expired
    };
    for transfer in &expired {
        if let Err(error) = state
            .store
            .update_transfer_status(&transfer.transfer_id, "expired")
            .and_then(|_| state.store.end_session(&transfer.new_session_id, now))
        {
            tracing::error!(
                "failed to expire transfer {}: {error}",
                transfer.transfer_id
            );
        }
    }
    if let Err(error) = state
        .store
        .expire_pending_transfers(now - PENDING_TRANSFER_TTL_SEC)
    {
        tracing::error!("transfer ledger expiry failed: {error}");
    }
}

/// When a device has no active session, promote the head of its connection
/// queue into a live session. The promoted viewer retrieves its credentials on
/// the next `GET /v1/devices/{id}/queue` poll (then the entry is consumed).
///
/// Blocking (writes SQLite): call it from the blocking pool. The durable rows
/// are written before the session becomes visible; if that write fails the
/// viewer is put back at the head of its queue and the error is returned.
pub fn promote_queued_viewer(state: &AppState, device_id: &str) -> StoreResult<()> {
    let now = now_epoch();
    let viewer = {
        let mut e = state.ephemeral.write();
        let Some(queue) = e.viewer_queues.get_mut(device_id) else {
            return Ok(());
        };
        if queue.is_empty() {
            return Ok(());
        }
        queue.remove(0)
    };
    let transport = if viewer.transport.is_empty() {
        "WEBRTC".to_string()
    } else {
        viewer.transport.clone()
    };
    let session_id = uuid::Uuid::new_v4().to_string();
    let credentials = SessionCredentials::mint();
    let entry = SessionLogEntry {
        timestamp: now,
        device_id: device_id.to_string(),
        viewer_ip_hash: viewer.viewer_ip_hash.clone(),
        session_id: session_id.clone(),
        transport: transport.clone(),
        started_at: now,
        ended_at: None,
        notes: String::new(),
        tags: Vec::new(),
    };
    if let Err(error) = state.store.insert_session_with_log(
        &session_id,
        device_id,
        &credentials.viewer,
        &credentials.host,
        &transport,
        now,
        &entry,
    ) {
        state
            .ephemeral
            .write()
            .viewer_queues
            .entry(device_id.to_string())
            .or_default()
            .insert(0, viewer);
        return Err(error);
    }
    let viewer_id = viewer.viewer_id.clone();
    {
        let mut e = state.ephemeral.write();
        if reserve_session(
            &mut e,
            &session_id,
            device_id,
            &credentials,
            &transport,
            now,
        )
        .is_err()
        {
            // Sessions were opened for the device since the queue head was
            // taken (promotion only runs once it had none): keep waiting.
            e.viewer_queues
                .entry(device_id.to_string())
                .or_default()
                .insert(0, viewer);
            drop(e);
            return state.store.end_session(&session_id, now);
        }
        e.promoted_viewers.insert(
            viewer_id.clone(),
            PromotedSession {
                session_id,
                token: credentials.viewer,
                viewer_token: viewer.token,
                promoted_at: now,
            },
        );
    }
    tracing::info!("promoted queued viewer {viewer_id} for device {device_id}");
    Ok(())
}

/// Background loop: periodically evict unbounded state on the blocking pool.
pub async fn run_eviction_loop(state: AppState) {
    let mut interval = tokio::time::interval(Duration::from_secs(30));
    loop {
        interval.tick().await;
        if let Err(error) = state
            .db(|s| {
                evict_state(s);
                Ok(())
            })
            .await
        {
            tracing::warn!("eviction sweep skipped: {error}");
        }
    }
}

#[cfg(test)]
include!(concat!(
    env!("CARGO_MANIFEST_DIR"),
    "/tests/support/environment.rs"
));

#[cfg(test)]
mod tests {
    use super::*;

    // TURN_* / STUN_* env vars are process-global. Serialize the tests that
    // mutate them so parallel `cargo test` threads don't race set/remove
    // against each other's reads (mirrors file_transfer.rs TEST_GUARD).
    static TEST_GUARD: parking_lot::Mutex<()> = parking_lot::Mutex::new(());

    #[test]
    fn restart_keeps_signaled_sessions_and_expires_abandoned_sessions() {
        let state = crate::routes::test_state();
        let started_at = now_epoch() - ONLINE_TIMEOUT_SEC - SESSION_UNSIGNALED_EVICTION_SEC - 1.0;
        for id in ["active", "abandoned"] {
            state
                .store
                .insert_session(id, "host", id, "WEBRTC", started_at)
                .unwrap();
        }
        state.store.mark_session_signaled("active").unwrap();

        assert_eq!(hydrate_open_sessions(&state).unwrap(), 2);
        evict_state(&state);
        let remaining = state.store.list_open_sessions().unwrap();
        assert_eq!(remaining.len(), 1);
        assert_eq!(remaining[0].session_id, "active");
        assert_eq!(
            state
                .ephemeral
                .read()
                .session_tokens
                .get("active")
                .map(String::as_str),
            Some("active")
        );
    }

    #[test]
    fn pending_enumeration_does_not_renew_a_signaled_room() {
        let state = crate::routes::test_state();
        let now = now_epoch();
        state
            .store
            .upsert_device(&crate::state::DeviceRecord {
                id: "host".into(),
                name: "Fixture host".into(),
                platform: "linux".into(),
                public_key: String::new(),
                password_hash: String::new(),
                token: "device".into(),
                agreed_transport: "WEBRTC".into(),
                host_cert_b64: None,
                last_seen: now,
                pinned: false,
                totp_secret: None,
            })
            .unwrap();
        state
            .store
            .insert_session(
                "stale",
                "host",
                "viewer",
                "WEBRTC",
                now - ONLINE_TIMEOUT_SEC - 2.0,
            )
            .unwrap();
        state.store.mark_session_signaled("stale").unwrap();
        hydrate_open_sessions(&state).unwrap();
        state
            .ephemeral
            .write()
            .session_activity
            .insert("stale".into(), now - ONLINE_TIMEOUT_SEC - 1.0);
        assert!(!touch_session_unless_ghost(&state, "stale"));
        evict_state(&state);
        assert!(
            state
                .store
                .get_session("stale")
                .unwrap()
                .unwrap()
                .ended_at
                .is_some()
        );
    }

    #[tokio::test]
    async fn failed_eviction_is_retried_without_reloading_the_open_session() {
        let state = crate::routes::test_state();
        let started = now_epoch() - SESSION_UNSIGNALED_EVICTION_SEC - 1.0;
        state
            .store
            .insert_session("stale", "host", "viewer", "WEBRTC", started)
            .unwrap();
        state
            .store
            .insert_session_log(&SessionLogEntry {
                timestamp: started,
                device_id: "host".into(),
                viewer_ip_hash: String::new(),
                session_id: "stale".into(),
                transport: "WEBRTC".into(),
                started_at: started,
                ended_at: None,
                notes: String::new(),
                tags: Vec::new(),
            })
            .unwrap();
        hydrate_open_sessions(&state).unwrap();
        state
            .store
            .execute_batch_for_tests(
                "CREATE TRIGGER fail_close BEFORE UPDATE OF ended_at ON session_history
             BEGIN SELECT RAISE(ABORT, 'temporary write failure'); END;",
            )
            .unwrap();

        evict_state(&state);
        assert!(
            state
                .ephemeral
                .read()
                .pending_evictions
                .contains_key("stale")
        );
        assert!(
            state
                .store
                .get_session("stale")
                .unwrap()
                .unwrap()
                .ended_at
                .is_none()
        );
        assert!(
            !validate_session_token(&state, "stale", "viewer")
                .await
                .unwrap()
        );

        state
            .store
            .execute_batch_for_tests("DROP TRIGGER fail_close;")
            .unwrap();
        evict_state(&state);
        assert!(state.ephemeral.read().pending_evictions.is_empty());
        let ended = state.store.get_session("stale").unwrap().unwrap().ended_at;
        assert!(ended.is_some());
        assert_eq!(
            state
                .store
                .find_session_log("stale")
                .unwrap()
                .unwrap()
                .ended_at,
            ended
        );
        assert!(
            !validate_session_token(&state, "stale", "viewer")
                .await
                .unwrap()
        );
    }

    #[test]
    fn turn_rest_credentials_are_time_limited_and_hmac() {
        if isolated_environment(&[
            ("TURN_SECRET", Some("unit-test-secret")),
            ("TURN_CREDENTIAL", None),
        ]) {
            return;
        }
        let _guard = TEST_GUARD.lock();
        let (user, cred, expiry) = issue_turn_rest_credentials("device-abc").expect("rest creds");
        assert!(user.contains(':'), "username must be expiry:id, got {user}");
        let (exp_str, id) = user.split_once(':').unwrap();
        assert_eq!(id, "device-abc");
        let exp: u64 = exp_str.parse().unwrap();
        assert_eq!(exp, expiry);
        assert!(expiry > now_epoch() as u64);
        // Credential is standard base64 of 20-byte SHA1 HMAC.
        let raw = base64::engine::general_purpose::STANDARD
            .decode(&cred)
            .expect("base64");
        assert_eq!(raw.len(), 20);
        // Recompute and match.
        let key = ring::hmac::Key::new(
            ring::hmac::HMAC_SHA1_FOR_LEGACY_USE_ONLY,
            b"unit-test-secret",
        );
        let tag = ring::hmac::sign(&key, user.as_bytes());
        assert_eq!(tag.as_ref(), raw.as_slice());
    }

    #[test]
    fn ice_servers_for_user_embeds_rest_creds_when_secret_set() {
        if isolated_environment(&[
            ("TURN_SECRET", Some("unit-test-secret")),
            (
                "TURN_URLS",
                Some("turn:127.0.0.1:3478?transport=udp,turn:127.0.0.1:3478?transport=tcp"),
            ),
            ("STUN_URLS", Some("stun:127.0.0.1:3478")),
        ]) {
            return;
        }
        let _guard = TEST_GUARD.lock();
        let servers = ice_servers_for_user("sess-1");
        assert!(servers.len() >= 2, "stun + turn");
        let turn = servers
            .iter()
            .find(|s| {
                s.get("urls").and_then(|u| u.as_array()).is_some_and(|a| {
                    a.iter()
                        .any(|v| v.as_str().is_some_and(|s| s.starts_with("turn:")))
                })
            })
            .expect("turn entry");
        let username = turn.get("username").and_then(|v| v.as_str()).unwrap();
        assert!(username.starts_with(|c: char| c.is_ascii_digit()));
        assert!(username.contains("sess-1"));
        assert!(turn.get("credential").and_then(|v| v.as_str()).is_some());
    }
}

#[cfg(test)]
mod rate_admission_tests {
    use super::*;
    use axum::http::HeaderValue;

    #[test]
    fn rotating_ipv6_interface_addresses_share_the_subnet_budget() {
        let state = crate::routes::test_state();
        assert!(!rate_limited(&state, "2001:db8:1234:5678::1", 2));
        assert!(!rate_limited(&state, "2001:db8:1234:5678::2", 2));
        assert!(rate_limited(&state, "2001:db8:1234:5678::ffff", 2));
        assert!(!rate_limited(&state, "2001:db8:1234:5679::1", 2));
    }

    #[test]
    fn ipv4_mapped_ipv6_cannot_bypass_ipv4_budget() {
        let state = crate::routes::test_state();
        assert!(!rate_limited(&state, "192.0.2.1", 1));
        assert!(rate_limited(&state, "::ffff:192.0.2.1", 1));
    }

    #[test]
    fn the_global_request_budget_cannot_be_bypassed_with_new_addresses() {
        let state = crate::routes::test_state();
        state
            .limiter
            .saturate_global_for_tests(crate::rate_limit::GLOBAL_BUDGET);
        assert!(rate_limited(&state, "192.0.2.200", 60));
    }

    #[test]
    fn registration_source_is_a_hash_of_the_network_not_the_address() {
        let a = registration_source("2001:db8:1:2::1");
        assert_eq!(a, registration_source("2001:db8:1:2:ffff::9"));
        assert_ne!(a, registration_source("2001:db8:1:3::1"));
        assert!(!a.contains("2001"));
        assert_eq!(
            registration_source("192.0.2.1"),
            registration_source("::ffff:192.0.2.1")
        );
    }

    fn forwarded(chain: &str) -> HeaderMap {
        let mut headers = HeaderMap::new();
        headers.insert("x-forwarded-for", HeaderValue::from_str(chain).unwrap());
        headers
    }

    #[test]
    fn forwarded_for_is_read_right_to_left_from_a_trusted_proxy() {
        let proxy: SocketAddr = "10.0.0.2:443".parse().unwrap();
        let trusted = parse_trusted_proxies("10.0.0.0/8");
        // A client-supplied left-most entry must not win: the proxy appended
        // the real peer on the right.
        assert_eq!(
            client_ip_with(&forwarded("6.6.6.6, 203.0.113.9"), Some(proxy), &trusted),
            "203.0.113.9"
        );
        // Chained trusted proxies are skipped.
        assert_eq!(
            client_ip_with(
                &forwarded("6.6.6.6, 203.0.113.9, 10.1.1.1"),
                Some(proxy),
                &trusted
            ),
            "203.0.113.9"
        );
        // An unparseable hop stops the walk at the last verified address.
        assert_eq!(
            client_ip_with(
                &forwarded("203.0.113.9, garbage, 10.1.1.1"),
                Some(proxy),
                &trusted
            ),
            "10.1.1.1"
        );
        // IPv4-mapped forms are canonicalized.
        assert_eq!(
            client_ip_with(&forwarded("::ffff:198.51.100.4"), Some(proxy), &trusted),
            "198.51.100.4"
        );
        // No header: the proxy itself.
        assert_eq!(
            client_ip_with(&HeaderMap::new(), Some(proxy), &trusted),
            "10.0.0.2"
        );
    }

    #[test]
    fn forwarded_for_is_ignored_without_a_configured_trusted_proxy() {
        let peer: SocketAddr = "198.51.100.7:5000".parse().unwrap();
        assert_eq!(
            client_ip_with(&forwarded("1.2.3.4"), Some(peer), &[]),
            "198.51.100.7"
        );
        let untrusted_peer: SocketAddr = "198.51.100.7:5000".parse().unwrap();
        let trusted = parse_trusted_proxies("10.0.0.0/8");
        assert_eq!(
            client_ip_with(&forwarded("1.2.3.4"), Some(untrusted_peer), &trusted),
            "198.51.100.7"
        );
    }
}
