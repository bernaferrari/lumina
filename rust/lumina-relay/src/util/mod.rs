//! Shared helpers: time, paths, network addressing, tokens, ICE, session
//! lifecycle, and background eviction.

mod eviction;
mod ice;
mod network;
mod session;
mod tokens;

#[cfg(test)]
mod tests;

use std::path::PathBuf;
use std::time::{SystemTime, UNIX_EPOCH};

use crate::state::ONLINE_TIMEOUT_SEC;

pub use eviction::{evict_state, run_eviction_loop};
pub(crate) use ice::{configured_stun_urls, configured_turn_urls};
pub use ice::{
    ice_servers, ice_servers_for_user, issue_turn_rest_credentials, split_ice_urls,
    turn_credential_ttl_secs, turn_shared_secret,
};
pub use network::{
    TrustedProxy, client_ip, client_ip_with, hash_viewer_ip, ip_trusted_by, parse_trusted_proxies,
    rate_limited, rate_limited_for, registration_source, relay_endpoint,
};
pub use session::{
    SessionRefusal, device_session_count, forget_session, hydrate_open_sessions, persist_session,
    promote_queued_viewer, reserve_session, touch_session_unless_ghost,
};
pub use tokens::{
    bearer_token, constant_time_eq, device_token_matches, resolve_authed_device,
    validate_session_role, validate_session_token,
};

/// Path of the legacy JSON device file — now only consulted once on startup to
/// migrate its contents into the SQLite store (see `RelayStore::migrate_from_json`).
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

pub fn now_epoch() -> f64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs_f64()
}

pub fn device_online(last_seen: f64) -> bool {
    now_epoch() - last_seen < ONLINE_TIMEOUT_SEC
}
