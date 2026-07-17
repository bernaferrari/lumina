//! Shared helpers: time, rate limiting, ICE, endpoint URLs.

use std::net::{IpAddr, SocketAddr};
use std::collections::HashSet;
use std::path::PathBuf;
use std::sync::LazyLock;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use axum::http::HeaderMap;
use base64::Engine;
use serde_json::{json, Value};

use crate::state::{AppState, ONLINE_TIMEOUT_SEC, PromotedSession, RATE_WINDOW, SessionLogEntry, WEBRTC_SIGNAL_TTL_SEC};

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
    V4 { net: [u8; 4], prefix: u8 },
    V6 { net: [u8; 16], prefix: u8 },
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
    let entry = e.rate_hits.entry(ip.to_string()).or_default();
    entry.retain(|stamp| now.duration_since(*stamp) < RATE_WINDOW);
    if entry.len() >= max_requests {
        return true;
    }
    entry.push(now);
    false
}

pub fn touch_session(state: &AppState, session_id: &str) {
    state
        .ephemeral
        .write()
        .session_activity
        .insert(session_id.to_string(), now_epoch());
}

pub fn validate_session_token(state: &AppState, session_id: &str, token: &str) -> bool {
    // One write lock: verify the token and, on success, refresh activity so a
    // polling viewer keeps its own session from being swept by eviction.
    let mut e = state.ephemeral.write();
    let ok = e
        .session_tokens
        .get(session_id)
        .is_some_and(|expected| constant_time_eq(expected.as_bytes(), token.as_bytes()));
    if ok {
        e.session_activity
            .insert(session_id.to_string(), now_epoch());
    }
    ok
}

pub fn ice_servers() -> Vec<Value> {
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
    if !turn_urls.trim().is_empty() {
        let mut entry = json!({ "urls": split_ice_urls(&turn_urls) });
        if let Ok(user) = std::env::var("TURN_USERNAME") {
            if !user.trim().is_empty() {
                entry["username"] = json!(user.trim());
            }
        }
        if let Ok(cred) = std::env::var("TURN_CREDENTIAL") {
            if !cred.trim().is_empty() {
                entry["credential"] = json!(cred.trim());
            }
        }
        servers.push(entry);
    }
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

/// Drop expired support codes, stale sessions/tokens/transports/activity, idle
/// WebRTC rooms, and stale rate-limit buckets. Called periodically by the relay.
pub fn evict_state(state: &AppState) {
    let now = now_epoch();

    // Support codes carry an absolute expiry timestamp.
    state.store.prune_expired_support_codes(now);

    // A session is stale when neither the session nor its owning device has
    // seen activity within the online-timeout window. Collect the candidates
    // under a brief read lock, then query the durable store with NO in-memory
    // lock held (SQLite calls must never stall the relay's readers/writers).
    let candidates: Vec<(String, String, f64)> = {
        let e = state.ephemeral.read();
        e.sessions
            .iter()
            .map(|(id, device_id)| {
                let act = e.session_activity.get(id).copied().unwrap_or(0.0);
                (id.clone(), device_id.clone(), act)
            })
            .collect()
    };
    let stale: Vec<(String, String)> = candidates
        .into_iter()
        .filter_map(|(id, device_id, act)| {
            let dev_last = state.store.device_last_seen(&device_id).unwrap_or(0.0);
            if now - dev_last.max(act) > ONLINE_TIMEOUT_SEC {
                Some((id, device_id))
            } else {
                None
            }
        })
        .collect();
    let stale_ids: Vec<String> = stale.iter().map(|(id, _)| id.clone()).collect();

    // Drop every stale session from all four maps under one transactional write
    // lock, then finalize the durable store outside any in-memory lock.
    {
        let mut e = state.ephemeral.write();
        for id in &stale_ids {
            e.sessions.remove(id);
            e.session_tokens.remove(id);
            e.session_transports.remove(id);
            e.session_activity.remove(id);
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
        let still_active = state.ephemeral.read().sessions.values().any(|d| d == device_id);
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
        e.session_transports.insert(session_id.clone(), transport.clone());
        e.sessions.insert(session_id.clone(), device_id.to_string());
        e.session_tokens.insert(session_id.clone(), token.clone());
        e.session_activity.insert(session_id.clone(), now);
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
