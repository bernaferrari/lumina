//! Shared helpers: time, rate limiting, ICE, endpoint URLs.

use std::collections::HashSet;
use std::net::{IpAddr, SocketAddr};
use std::path::PathBuf;
use std::sync::LazyLock;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use axum::http::HeaderMap;
use base64::Engine;
use serde_json::{json, Value};

use crate::state::{
    AppState, PromotedSession, SessionLogEntry, ONLINE_TIMEOUT_SEC, RATE_WINDOW,
    SESSION_UNSIGNALED_EVICTION_SEC, SESSION_UNSIGNALED_TOUCH_GRACE_SEC, WEBRTC_SIGNAL_TTL_SEC,
};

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
/// trusted proxy (`RELAY_TRUSTED_PROXIES`). Otherwise the on-the-wire peer address
/// is authoritative, so a client cannot spoof a forged `X-Forwarded-For` to dodge
/// per-IP rate limits.
pub fn client_ip(headers: &HeaderMap, addr: Option<SocketAddr>) -> String {
    let peer_ip = addr.map(|socket| socket.ip());
    if peer_ip.is_some_and(peer_trusted) {
        if let Some(forwarded) = headers
            .get("x-forwarded-for")
            .and_then(|value| value.to_str().ok())
            .and_then(|value| value.split(',').next())
            .map(str::trim)
            .filter(|ip| !ip.is_empty())
        {
            return forwarded.to_string();
        }
    }
    peer_ip
        .map(|ip| ip.to_string())
        .unwrap_or_else(|| "127.0.0.1".into())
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

fn peer_trusted(ip: IpAddr) -> bool {
    ip_trusted_by(ip, trusted_proxies())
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

pub fn rate_limited(state: &AppState, ip: &str, max_requests: usize) -> bool {
    let now = Instant::now();
    let mut e = state.ephemeral.write();
    let subnet = match ip.parse::<std::net::IpAddr>() {
        Ok(std::net::IpAddr::V6(ip)) => match ip.to_ipv4_mapped() {
            Some(ip) => ip.to_string(),
            None => format!("{:032x}/64", u128::from(ip) & (!0u128 << 64)),
        },
        Ok(ip) => ip.to_string(),
        Err(_) => "unknown".into(),
    };
    let bucket = format!("{max_requests}/{subnet}");
    if !e.rate_hits.contains_key(&bucket) && e.rate_hits.len() >= 4096 {
        e.rate_hits.retain(|_, hits| {
            hits.retain(|stamp| now.duration_since(*stamp) < RATE_WINDOW);
            !hits.is_empty()
        });
        if e.rate_hits.len() >= 4096 {
            return true;
        }
    }
    let global = e.rate_hits.entry("global".into()).or_default();
    global.retain(|stamp| now.duration_since(*stamp) < RATE_WINDOW);
    if global.len() >= 12000 {
        return true;
    }
    global.push(now);
    let entry = e.rate_hits.entry(bucket).or_default();
    entry.retain(|stamp| now.duration_since(*stamp) < RATE_WINDOW);
    if entry.len() >= max_requests {
        return true;
    }
    entry.push(now);
    false
}

/// Refresh a session's activity timestamp — unless it is a "ghost".
///
/// A ghost is a session that was opened but never exchanged a single
/// SDP/ICE post (see [`RelayEphemeralState::signaled_sessions`]). Host
/// pending polls are the only thing keeping such sessions alive; once a
/// ghost is older than [`SESSION_UNSIGNALED_TOUCH_GRACE_SEC`] the poll stops
/// refreshing it so the eviction loop can reap it. Returns whether the
/// activity timestamp was refreshed.
pub fn touch_session_unless_ghost(state: &AppState, session_id: &str) -> bool {
    let now = now_epoch();
    let mut e = state.ephemeral.write();
    if !e.signaled_sessions.contains(session_id) {
        let created = e
            .session_created
            .get(session_id)
            .copied()
            .or_else(|| e.session_activity.get(session_id).copied())
            .unwrap_or(now);
        if now - created > SESSION_UNSIGNALED_TOUCH_GRACE_SEC {
            return false;
        }
    }
    e.session_activity.insert(session_id.to_string(), now);
    true
}

pub fn validate_session_token(state: &AppState, session_id: &str, token: &str) -> bool {
    // Fast path: in-memory auth cache (normal steady state).
    {
        let mut e = state.ephemeral.write();
        let ok = e
            .session_tokens
            .get(session_id)
            .is_some_and(|expected| constant_time_eq(expected.as_bytes(), token.as_bytes()));
        if ok {
            e.session_activity
                .insert(session_id.to_string(), now_epoch());
            return true;
        }
    }
    // Slow path: durable ledger (process restart / cache miss). On success,
    // re-populate the ephemeral maps so subsequent signal polls stay hot.
    let Some(row) = state.store.get_session(session_id) else {
        return false;
    };
    if row.ended_at.is_some() {
        return false;
    }
    if !constant_time_eq(row.token.as_bytes(), token.as_bytes()) {
        return false;
    }
    let now = now_epoch();
    let mut e = state.ephemeral.write();
    e.sessions
        .insert(session_id.to_string(), row.device_id.clone());
    e.session_created
        .insert(session_id.to_string(), row.started_at.max(0.0).min(now));
    e.session_tokens
        .insert(session_id.to_string(), row.token.clone());
    e.session_transports
        .insert(session_id.to_string(), row.transport.clone());
    e.session_activity.insert(session_id.to_string(), now);
    true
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
pub fn resolve_authed_device(
    state: &AppState,
    device_id: Option<&str>,
    session_id: Option<&str>,
    token: Option<&str>,
) -> Option<String> {
    let token = token.map(str::trim).filter(|t| !t.is_empty())?;
    if let Some(sid) = session_id.map(str::trim).filter(|s| !s.is_empty()) {
        if validate_session_token(state, sid, token) {
            return Some(
                state
                    .ephemeral
                    .read()
                    .sessions
                    .get(sid)
                    .cloned()
                    .unwrap_or_else(|| sid.to_string()),
            );
        }
        return None;
    }
    if let Some(did) = device_id.map(str::trim).filter(|s| !s.is_empty()) {
        if let Some(record) = state.store.get_device(did) {
            if constant_time_eq(record.token.as_bytes(), token.as_bytes()) {
                return Some(did.to_string());
            }
        }
        return None;
    }
    None
}

/// Rebuild the in-memory session auth cache from durable open session rows.
///
/// After a process restart the SQLite `sessions` table still holds live tokens,
/// but `RelayEphemeralState` starts empty — without this, every in-flight
/// viewer loses signal/heartbeat auth until they reconnect. Signaling rooms and
/// rate buckets intentionally stay empty (they are not durable).
pub fn hydrate_open_sessions(state: &AppState) -> usize {
    let open = state.store.list_open_sessions();
    if open.is_empty() {
        return 0;
    }
    let now = now_epoch();
    let mut e = state.ephemeral.write();
    let mut n = 0usize;
    for row in open {
        e.sessions
            .insert(row.session_id.clone(), row.device_id.clone());
        e.session_created
            .insert(row.session_id.clone(), row.started_at.max(0.0).min(now));
        e.session_tokens
            .insert(row.session_id.clone(), row.token.clone());
        e.session_transports
            .insert(row.session_id.clone(), row.transport.clone());
        // Prefer started_at so eviction still eventually prunes ancient rows
        // if neither side heartbeats after restart.
        e.session_activity
            .insert(row.session_id, row.started_at.max(0.0).min(now));
        n += 1;
    }
    n
}

/// Drop expired support codes, stale sessions/tokens/transports/activity, idle
/// WebRTC rooms, and stale rate-limit buckets. Called periodically by the relay.
pub fn evict_state(state: &AppState) {
    let now = now_epoch();

    // Support codes carry an absolute expiry timestamp.
    state.store.prune_expired_support_codes(now);

    // A session is stale when neither the session nor its owning device has
    // seen activity within the online-timeout window — or when it is a
    // "ghost": opened, never exchanged a single SDP/ICE post, and older than
    // SESSION_UNSIGNALED_EVICTION_SEC no matter how often the host's pending
    // poll lists it. Collect the candidates under a brief read lock, then
    // query the durable store with NO in-memory lock held (SQLite calls must
    // never stall the relay's readers/writers).
    let candidates: Vec<(String, String, f64, f64, bool)> = {
        let e = state.ephemeral.read();
        e.sessions
            .iter()
            .map(|(id, device_id)| {
                let act = e.session_activity.get(id).copied().unwrap_or(0.0);
                let created = e.session_created.get(id).copied().unwrap_or(act);
                let signaled = e.signaled_sessions.contains(id);
                (id.clone(), device_id.clone(), act, created, signaled)
            })
            .collect()
    };
    let stale: Vec<(String, String)> = candidates
        .into_iter()
        .filter_map(|(id, device_id, act, created, signaled)| {
            let dev_last = state.store.device_last_seen(&device_id).unwrap_or(0.0);
            if (!signaled && now - created > SESSION_UNSIGNALED_EVICTION_SEC)
                || (now - dev_last.max(act) > ONLINE_TIMEOUT_SEC)
            {
                Some((id, device_id))
            } else {
                None
            }
        })
        .collect();
    let stale_ids: Vec<String> = stale.iter().map(|(id, _)| id.clone()).collect();

    // Drop every stale session from all maps under one transactional write
    // lock, then finalize the durable store outside any in-memory lock.
    {
        let mut e = state.ephemeral.write();
        for id in &stale_ids {
            e.sessions.remove(id);
            e.session_tokens.remove(id);
            e.session_transports.remove(id);
            e.session_activity.remove(id);
            e.session_created.remove(id);
            e.signaled_sessions.remove(id);
            e.session_e2ee_secrets.remove(id);
        }
    }
    for id in &stale_ids {
        state.store.end_session(id, now);
    }

    // Finalize session-history rows for pruned sessions (stamp endedAt once).
    if !stale_ids.is_empty() {
        state.store.finalize_session_logs(&stale_ids, now);
    }

    // Promote queued viewers for devices whose last active session just ended:
    // once a device has no live sessions, hand its oldest waiter a real session.
    let stale_devices: HashSet<String> = stale.iter().map(|(_, dev)| dev.clone()).collect();
    for device_id in &stale_devices {
        let still_active = state
            .ephemeral
            .read()
            .sessions
            .values()
            .any(|d| d == device_id);
        if !still_active {
            promote_queued_viewer(state, device_id);
        }
    }

    // Idle WebRTC signaling rooms + stale rate-limit buckets (one write lock).
    let nowi = Instant::now();
    {
        let mut e = state.ephemeral.write();
        e.webrtc_signals
            .retain(|_, room| now - room.last_activity < WEBRTC_SIGNAL_TTL_SEC);
        e.rate_hits.retain(|_, hits| {
            hits.retain(|stamp| nowi.duration_since(*stamp) < RATE_WINDOW);
            !hits.is_empty()
        });
    }
}

/// When a device has no active session, promote the head of its connection
/// queue into a live session. The promoted viewer retrieves its credentials on
/// the next `GET /v1/devices/{id}/queue` poll (then the entry is consumed).
pub fn promote_queued_viewer(state: &AppState, device_id: &str) {
    let now = now_epoch();
    let viewer = {
        let mut e = state.ephemeral.write();
        let Some(queue) = e.viewer_queues.get_mut(device_id) else {
            return;
        };
        if queue.is_empty() {
            return;
        }
        queue.remove(0)
    };
    let viewer_id = viewer.viewer_id.clone();
    let viewer_token = viewer.token.clone();
    let transport = if viewer.transport.is_empty() {
        "WEBRTC".to_string()
    } else {
        viewer.transport.clone()
    };
    let viewer_ip_hash = viewer.viewer_ip_hash.clone();
    let session_id = uuid::Uuid::new_v4().to_string();
    let token = uuid::Uuid::new_v4().to_string();
    {
        let mut e = state.ephemeral.write();
        e.session_transports
            .insert(session_id.clone(), transport.clone());
        e.sessions.insert(session_id.clone(), device_id.to_string());
        e.session_tokens.insert(session_id.clone(), token.clone());
        e.session_activity.insert(session_id.clone(), now);
        e.session_created.insert(session_id.clone(), now);
        e.promoted_viewers.insert(
            viewer_id.clone(),
            PromotedSession {
                session_id: session_id.clone(),
                token: token.clone(),
                viewer_token,
            },
        );
    }
    state
        .store
        .insert_session(&session_id, device_id, &token, &transport, now);
    state.store.insert_session_log(&SessionLogEntry {
        timestamp: now,
        device_id: device_id.to_string(),
        viewer_ip_hash,
        session_id,
        transport,
        started_at: now,
        ended_at: None,
        notes: String::new(),
        tags: Vec::new(),
    });
    tracing::info!("promoted queued viewer {viewer_id} for device {device_id}");
}

/// Background loop: periodically evict unbounded state.
pub async fn run_eviction_loop(state: AppState) {
    let mut interval = tokio::time::interval(Duration::from_secs(30));
    loop {
        interval.tick().await;
        evict_state(&state);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    // TURN_* / STUN_* env vars are process-global. Serialize the tests that
    // mutate them so parallel `cargo test` threads don't race set/remove
    // against each other's reads (mirrors file_transfer.rs TEST_GUARD).
    static TEST_GUARD: parking_lot::Mutex<()> = parking_lot::Mutex::new(());

    #[test]
    fn turn_rest_credentials_are_time_limited_and_hmac() {
        let _guard = TEST_GUARD.lock();
        std::env::set_var("TURN_SECRET", "unit-test-secret");
        std::env::remove_var("TURN_CREDENTIAL");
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
        std::env::remove_var("TURN_SECRET");
    }

    #[test]
    fn ice_servers_for_user_embeds_rest_creds_when_secret_set() {
        let _guard = TEST_GUARD.lock();
        std::env::set_var("TURN_SECRET", "unit-test-secret");
        std::env::set_var(
            "TURN_URLS",
            "turn:127.0.0.1:3478?transport=udp,turn:127.0.0.1:3478?transport=tcp",
        );
        std::env::set_var("STUN_URLS", "stun:127.0.0.1:3478");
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
        std::env::remove_var("TURN_SECRET");
        std::env::remove_var("TURN_URLS");
        std::env::remove_var("STUN_URLS");
    }
}

#[cfg(test)]
mod rate_admission_tests {
    use super::*;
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
            .ephemeral
            .write()
            .rate_hits
            .insert("global".into(), vec![Instant::now(); 12000]);
        assert!(rate_limited(&state, "192.0.2.200", 60));
    }
}
