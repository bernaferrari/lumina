//! STUN/TURN server configuration and time-limited coturn REST credentials.

use base64::Engine;
use serde_json::{Value, json};

use super::now_epoch;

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

    for url in configured_stun_urls() {
        servers.push(json!({ "urls": [url] }));
    }

    let turn_urls = configured_turn_urls();
    if turn_urls.is_empty() {
        return servers;
    }

    let mut entry = json!({ "urls": turn_urls });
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

// An explicitly empty list disables the service, even if the legacy
// singular variable is still present. Bootstrap and session routes must agree.
pub(crate) fn configured_stun_urls() -> Vec<String> {
    let urls = std::env::var("STUN_URLS")
        .or_else(|_| std::env::var("STUN_URL"))
        .unwrap_or_else(|_| "stun:stun.l.google.com:19302".into());
    split_ice_urls(&urls)
}

pub(crate) fn configured_turn_urls() -> Vec<String> {
    let urls = std::env::var("TURN_URLS")
        .or_else(|_| std::env::var("TURN_URL"))
        .unwrap_or_default();
    split_ice_urls(&urls)
}

pub fn split_ice_urls(raw: &str) -> Vec<String> {
    raw.split(',')
        .map(str::trim)
        .filter(|url| !url.is_empty())
        .map(str::to_string)
        .collect()
}
