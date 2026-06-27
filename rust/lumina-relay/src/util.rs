//! Shared helpers: time, rate limiting, ICE, endpoint URLs.

use std::fs;
use std::net::{IpAddr, SocketAddr};
use std::path::{Path as FsPath, PathBuf};
use std::sync::LazyLock;
use std::sync::atomic::Ordering;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use axum::http::HeaderMap;
use base64::Engine;
use serde_json::{json, Value};

use crate::state::{AppState, DeviceRecord, ONLINE_TIMEOUT_SEC, RATE_WINDOW, WEBRTC_SIGNAL_TTL_SEC};

pub(crate) fn devices_file_path() -> PathBuf {
    std::env::var("RELAY_DEVICES_FILE")
        .map(PathBuf::from)
        .unwrap_or_else(|_| PathBuf::from("relay/devices.json"))
}

pub(crate) fn load_devices(path: &FsPath) -> std::collections::HashMap<String, DeviceRecord> {
    let Ok(raw) = fs::read_to_string(path) else {
        return std::collections::HashMap::new();
    };
    let mut devices: std::collections::HashMap<String, DeviceRecord> =
        serde_json::from_str(&raw).unwrap_or_default();
    for (id, record) in &mut devices {
        record.id.clone_from(id);
    }
    devices
}

pub(crate) fn save_devices(path: &FsPath, devices: &std::collections::HashMap<String, DeviceRecord>) {
    if let Some(parent) = path.parent() {
        let _ = fs::create_dir_all(parent);
    }
    let tmp = path.with_extension("json.tmp");
    if let Ok(payload) = serde_json::to_string_pretty(devices) {
        if fs::write(&tmp, payload).is_ok() {
            let _ = fs::rename(tmp, path);
        }
    }
}

/// Mark the device registry dirty instead of rewriting the file under the devices
/// lock on every register/pin. A background task (`run_persist_loop`) flushes it.
pub(crate) fn persist_devices(state: &AppState) {
    state.devices_dirty.store(true, Ordering::SeqCst);
}

/// Flush the device registry to disk now (background loop / shutdown).
pub(crate) fn flush_devices(state: &AppState) {
    let snapshot = state.devices.lock().clone();
    save_devices(&state.devices_file, &snapshot);
}

pub(crate) fn relay_endpoint(headers: &HeaderMap, addr: Option<SocketAddr>, scheme: &str) -> String {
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

pub(crate) fn now_epoch() -> f64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs_f64()
}

pub(crate) fn device_online(last_seen: f64) -> bool {
    now_epoch() - last_seen < ONLINE_TIMEOUT_SEC
}

/// Resolve the caller IP for rate limiting.
///
/// `X-Forwarded-For` is honored ONLY when the immediate TCP peer is a configured
/// trusted proxy (`RELAY_TRUSTED_PROXIES`). Otherwise the on-the-wire peer address
/// is authoritative, so a client cannot spoof a forged `X-Forwarded-For` to dodge
/// per-IP rate limits.
pub(crate) fn client_ip(headers: &HeaderMap, addr: Option<SocketAddr>) -> String {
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
pub(crate) fn hash_viewer_ip(ip: &str) -> String {
    let digest = ring::digest::digest(&ring::digest::SHA256, ip.as_bytes());
    base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(digest.as_ref())
}

/// A trusted-proxy allowlist entry parsed from `RELAY_TRUSTED_PROXIES`.
pub(crate) enum TrustedProxy {
    /// Exact IP match (spec had no `/`).
    Exact(IpAddr),
    /// CIDR match — network bytes already masked to the prefix.
    V4 { net: [u8; 4], prefix: u8 },
    V6 { net: [u8; 16], prefix: u8 },
}

/// Parse a comma-separated list of IPs / CIDRs. Pure (no global state) so it can
/// be unit-tested deterministically. Invalid entries are silently skipped.
pub(crate) fn parse_trusted_proxies(raw: &str) -> Vec<TrustedProxy> {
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
pub(crate) fn ip_trusted_by(ip: IpAddr, entries: &[TrustedProxy]) -> bool {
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
pub(crate) fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    let len_eq = a.len() == b.len();
    let n = a.len().min(b.len());
    let mut diff: u8 = if len_eq { 0 } else { 1 };
    for i in 0..n {
        diff |= a[i] ^ b[i];
    }
    diff == 0
}

pub(crate) fn rate_limited(state: &AppState, ip: &str, max_requests: usize) -> bool {
    let now = Instant::now();
    let mut hits = state.rate_hits.lock();
    let entry = hits.entry(ip.to_string()).or_default();
    entry.retain(|stamp| now.duration_since(*stamp) < RATE_WINDOW);
    if entry.len() >= max_requests {
        return true;
    }
    entry.push(now);
    false
}

pub(crate) fn touch_session(state: &AppState, session_id: &str) {
    state
        .session_activity
        .lock()
        .insert(session_id.to_string(), now_epoch());
}

pub(crate) fn validate_session_token(state: &AppState, session_id: &str, token: &str) -> bool {
    let ok = state
        .session_tokens
        .lock()
        .get(session_id)
        .is_some_and(|expected| constant_time_eq(expected.as_bytes(), token.as_bytes()));
    if ok {
        touch_session(state, session_id);
    }
    ok
}

pub(crate) fn ice_servers() -> Vec<Value> {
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

pub(crate) fn split_ice_urls(raw: &str) -> Vec<String> {
    raw.split(',')
        .map(str::trim)
        .filter(|url| !url.is_empty())
        .map(str::to_string)
        .collect()
}

/// Resolve the caller's device id from a device token OR a session token.
/// Returns `Some(device_id)` on success, `None` when unauthenticated.
pub(crate) fn resolve_authed_device(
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
                    .sessions
                    .lock()
                    .get(sid)
                    .cloned()
                    .unwrap_or_else(|| sid.to_string()),
            );
        }
        return None;
    }
    if let Some(did) = device_id.map(str::trim).filter(|s| !s.is_empty()) {
        let devices = state.devices.lock();
        if let Some(record) = devices.get(did) {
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
pub(crate) fn evict_state(state: &AppState) {
    let now = now_epoch();

    // Support codes carry an absolute expiry timestamp.
    state
        .support_codes
        .lock()
        .retain(|_, (_, _, expires)| *expires > now);

    // A session is stale when neither the session nor its owning device has seen
    // activity within the online-timeout window.
    let stale_ids: Vec<String> = {
        let sessions = state.sessions.lock().clone();
        let activity = state.session_activity.lock().clone();
        let devices = state.devices.lock();
        sessions
            .iter()
            .filter_map(|(id, device_id)| {
                let dev_last = devices.get(device_id).map(|d| d.last_seen).unwrap_or(0.0);
                let act = activity.get(id).copied().unwrap_or(0.0);
                if now - dev_last.max(act) > ONLINE_TIMEOUT_SEC {
                    Some(id.clone())
                } else {
                    None
                }
            })
            .collect()
    };
    for id in &stale_ids {
        state.sessions.lock().remove(id);
        state.session_tokens.lock().remove(id);
        state.session_transports.lock().remove(id);
        state.session_activity.lock().remove(id);
    }

    // Finalize session-history rows for pruned sessions (stamp endedAt once).
    if !stale_ids.is_empty() {
        let mut history = state.session_history.lock();
        for entry in history.iter_mut() {
            if entry.ended_at.is_none() && stale_ids.iter().any(|id| id == &entry.session_id) {
                entry.ended_at = Some(now);
            }
        }
    }

    // Idle WebRTC signaling rooms.
    state
        .webrtc_signals
        .lock()
        .retain(|_, room| now - room.last_activity < WEBRTC_SIGNAL_TTL_SEC);

    // Stale rate-limit buckets (prune expired hits, drop now-empty buckets).
    let nowi = Instant::now();
    state.rate_hits.lock().retain(|_, hits| {
        hits.retain(|stamp| nowi.duration_since(*stamp) < RATE_WINDOW);
        !hits.is_empty()
    });
}

/// Background loop: periodically evict unbounded state.
pub(crate) async fn run_eviction_loop(state: AppState) {
    let mut interval = tokio::time::interval(Duration::from_secs(30));
    loop {
        interval.tick().await;
        evict_state(&state);
    }
}

/// Background loop: flush the device registry at most every ~2s when dirty.
pub(crate) async fn run_persist_loop(state: AppState) {
    let mut interval = tokio::time::interval(Duration::from_secs(2));
    loop {
        interval.tick().await;
        if state.devices_dirty.swap(false, Ordering::SeqCst) {
            flush_devices(&state);
        }
    }
}
