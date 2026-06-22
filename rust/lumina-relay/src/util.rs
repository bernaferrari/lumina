//! Shared helpers: time, rate limiting, ICE, endpoint URLs.

use std::fs;
use std::net::SocketAddr;
use std::path::{Path as FsPath, PathBuf};
use std::time::{Instant, SystemTime, UNIX_EPOCH};

use axum::http::HeaderMap;
use serde_json::{json, Value};

use crate::state::{AppState, DeviceRecord, ONLINE_TIMEOUT_SEC, RATE_WINDOW};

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

pub(crate) fn persist_devices(state: &AppState) {
    let devices = state.devices.lock().clone();
    save_devices(&state.devices_file, &devices);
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

pub(crate) fn client_ip(headers: &HeaderMap, addr: Option<SocketAddr>) -> String {
    headers
        .get("x-forwarded-for")
        .and_then(|value| value.to_str().ok())
        .and_then(|value| value.split(',').next())
        .map(str::trim)
        .filter(|ip| !ip.is_empty())
        .map(str::to_string)
        .unwrap_or_else(|| {
            addr.map(|socket| socket.ip().to_string())
                .unwrap_or_else(|| "127.0.0.1".into())
        })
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

pub(crate) fn validate_session_token(state: &AppState, session_id: &str, token: &str) -> bool {
    state
        .session_tokens
        .lock()
        .get(session_id)
        .is_some_and(|expected| expected == token)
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
