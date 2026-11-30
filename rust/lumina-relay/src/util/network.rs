//! Client-address resolution, trusted-proxy CIDR matching, endpoint URLs, and
//! per-network rate-limit helpers.

use std::net::{IpAddr, SocketAddr};
use std::str::FromStr;
use std::sync::LazyLock;
use std::time::Duration;

use axum::http::HeaderMap;
use axum::http::uri::Authority;
use base64::Engine;

use crate::rate_limit::{SourceKey, canonical_ip};
use crate::state::{AppState, RATE_WINDOW};

pub fn relay_endpoint(headers: &HeaderMap, addr: Option<SocketAddr>, scheme: &str) -> String {
    let valid_host = |value: &str| {
        !value.is_empty()
            && !value.chars().any(|ch| {
                ch.is_control() || ch.is_whitespace() || matches!(ch, '@' | '/' | '?' | '#')
            })
            && Authority::from_str(value).is_ok()
    };
    let host = headers
        .get("host")
        .and_then(|value| value.to_str().ok())
        .filter(|value| valid_host(value))
        .map(str::to_string)
        .unwrap_or_else(|| {
            addr.map(|socket| socket.to_string())
                .unwrap_or_else(|| "localhost:8080".into())
        });
    format!("{scheme}://{host}")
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
                if prefix > 32 {
                    return None;
                }
                let mut net = a.octets();
                mask_v4(&mut net, prefix);
                Some(TrustedProxy::V4 { net, prefix })
            }
            IpAddr::V6(a) => {
                if prefix > 128 {
                    return None;
                }
                if let Some(v4) = a.to_ipv4_mapped()
                    && prefix >= 96
                {
                    let prefix = prefix - 96;
                    let mut net = v4.octets();
                    mask_v4(&mut net, prefix);
                    return Some(TrustedProxy::V4 { net, prefix });
                }
                let mut net = a.octets();
                mask_v6(&mut net, prefix);
                Some(TrustedProxy::V6 { net, prefix })
            }
        }
    } else {
        Some(TrustedProxy::Exact(canonical_ip(
            spec.parse::<IpAddr>().ok()?,
        )))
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
