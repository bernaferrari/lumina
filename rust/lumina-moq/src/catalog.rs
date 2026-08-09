//! MoQT namespace / track names (see cloudflare/moq-rs `moq-clock-ietf`).

pub const DEFAULT_NAMESPACE: &str = "lumina";
pub const TRACK_VIDEO: &str = "video";
pub const TRACK_CONTROL: &str = "control";

/// Suggested UDP port when running `moq-relay-ietf` beside Lumina QUIC (4433).
pub const DEFAULT_RELAY_PORT: u16 = 4443;
