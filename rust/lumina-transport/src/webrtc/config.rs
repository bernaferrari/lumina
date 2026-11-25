//! WebRTC configuration, ICE server parsing, signaling URL checks, and DTLS channel binding.

use lumina_core::error::{LuminaError, Result};
use serde::Deserialize;

#[derive(Debug, Clone)]
pub struct IceServer {
    pub urls: Vec<String>,
    pub username: Option<String>,
    pub credential: Option<String>,
}

#[derive(Debug, Clone)]
pub struct WebRtcConfig {
    pub signaling_url: String,
    pub session_id: String,
    pub session_token: Option<String>,
    /// Single STUN URL, or JSON array of ICE server objects when relay supplies TURN.
    pub stun_url: Option<String>,
}

pub(super) fn signal_token(config: &WebRtcConfig) -> Option<String> {
    config.session_token.clone()
}

pub(super) fn parse_ice_servers(stun_url: Option<&str>) -> Vec<IceServer> {
    let Some(raw) = stun_url.map(str::trim).filter(|value| !value.is_empty()) else {
        return default_ice_servers();
    };
    if raw.starts_with('[') {
        #[derive(Deserialize)]
        struct IceServerJson {
            urls: Vec<String>,
            #[serde(default)]
            username: Option<String>,
            #[serde(default)]
            credential: Option<String>,
        }
        if let Ok(parsed) = serde_json::from_str::<Vec<IceServerJson>>(raw) {
            let servers: Vec<IceServer> = parsed
                .into_iter()
                .filter(|entry| !entry.urls.is_empty())
                .map(|entry| IceServer {
                    urls: entry.urls,
                    username: entry.username,
                    credential: entry.credential,
                })
                .collect();
            if !servers.is_empty() {
                return servers;
            }
        }
    }
    vec![IceServer {
        urls: vec![raw.to_string()],
        username: None,
        credential: None,
    }]
}

pub(super) fn default_ice_servers() -> Vec<IceServer> {
    vec![IceServer {
        urls: vec!["stun:stun.l.google.com:19302".to_string()],
        username: None,
        credential: None,
    }]
}

/// Channel binding for a relay WebRTC session.
///
/// The DTLS stack verifies each peer's certificate against the fingerprint in
/// the remote description, so binding both descriptions' fingerprints binds
/// the actual DTLS endpoints. A relay that rewrites either fingerprint to sit
/// in the middle gives the two sides different values, and the inner
/// handshake fails.
pub(super) fn fingerprints(sdp: &str) -> Result<String> {
    let mut lines: Vec<String> = sdp
        .lines()
        .filter_map(|line| line.trim().strip_prefix("a=fingerprint:"))
        .map(|value| value.trim().to_ascii_lowercase())
        .collect();
    lines.sort();
    lines.dedup();
    if lines.is_empty() {
        return Err(LuminaError::Auth(
            "the session description has no DTLS fingerprint".into(),
        ));
    }
    Ok(lines.join("\n"))
}

pub fn dtls_channel_binding(offer_sdp: &str, answer_sdp: &str) -> Result<[u8; 32]> {
    let mut context = ring::digest::Context::new(&ring::digest::SHA256);
    for part in [
        "Lumina DTLS binding v1".to_owned(),
        fingerprints(offer_sdp)?,
        fingerprints(answer_sdp)?,
    ] {
        context.update(&(part.len() as u32).to_be_bytes());
        context.update(part.as_bytes());
    }
    let mut binding = [0u8; 32];
    binding.copy_from_slice(context.finish().as_ref());
    Ok(binding)
}

pub(super) fn transport_err(error: webrtc::error::Error) -> LuminaError {
    LuminaError::Transport(error.to_string())
}

/// Reject non-HTTPS signaling URLs except loopback HTTP (local demo relay).
pub(super) fn require_https_signaling(config: &WebRtcConfig) -> Result<()> {
    let url = reqwest::Url::parse(&config.signaling_url)
        .map_err(|_| LuminaError::Transport("invalid WebRTC signaling URL".into()))?;
    let host = url.host_str().unwrap_or_default();
    let loopback = host == "localhost"
        || host
            .trim_matches(['[', ']'])
            .parse::<std::net::IpAddr>()
            .is_ok_and(|ip| ip.is_loopback());
    if url.username().is_empty()
        && url.password().is_none()
        && url.fragment().is_none()
        && (url.scheme() == "https" || (url.scheme() == "http" && loopback))
    {
        return Ok(());
    }
    Err(LuminaError::Transport(
        "WebRTC signaling requires HTTPS or loopback HTTP without URL credentials".into(),
    ))
}
