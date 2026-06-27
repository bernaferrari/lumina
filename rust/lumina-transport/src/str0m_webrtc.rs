//! str0m-based WebRTC transport (migration target for the stalled webrtc-rs 0.17).
//!
//! str0m is a Sans-IO WebRTC implementation — the application owns the UDP
//! socket and drives the `Rtc` instance via `handle_input`/`poll_output`.
//! This avoids the webrtc-rs maintenance stall and uses a pure-Rust crypto
//! backend (`str0m-rust-crypto`), so it cross-compiles to Android with zero
//! C dependencies.
//!
//! # Migration status
//!
//! This module is the **skeleton** for the str0m migration. The full
//! implementation needs:
//!
//! 1. **UDP socket management**: bind a `UdpSocket`, run a recv loop feeding
//!    `rtc.handle_input()`, and a send loop draining `rtc.poll_output()`.
//! 2. **SDP/ICE exchange via relay signaling**: map the existing relay HTTP
//!    signaling (`/v1/webrtc/signal`) to str0m's `DirectApi`/`set_remote_sdp`.
//! 3. **Media**: map str0m's `Media` events (RTP packets) to the existing
//!    `recv_video` API, and feed encoded frames to str0m via `Rtc::write_rtp`.
//! 4. **Data channels**: map str0m's `Channel` events to `send_control`/`recv`.
//!
//! The API surface mirrors [`super::webrtc::WebRtcConnection`] so the FFI layer
//! can switch between webrtc-rs and str0m via the `webrtc` / `str0m-webrtc`
//! feature flags without changing call sites.
//!
//! See beads issue (filed under epic `remote-88f`) for the full migration plan.

// This module is intentionally a skeleton. The full implementation is a
// multi-day effort (sans-IO event loop + relay signaling mapping). It compiles
// behind the `str0m-webrtc` feature so the dependency is wired and the
// migration can proceed incrementally.

use std::net::SocketAddr;

use lumina_core::error::{LuminaError, Result};

/// Configuration for a str0m-based WebRTC session (mirrors webrtc::WebRtcConfig).
#[derive(Clone, Debug)]
pub struct Str0mConfig {
    pub signaling_url: String,
    pub session_id: String,
    pub session_token: Option<String>,
    pub stun_url: Option<String>,
}

/// A str0m-based WebRTC connection (mirrors webrtc::WebRtcConnection).
///
/// TODO: implement using str0m::Rtc:
/// - Create `Rtc::new()` with `str0m_rust_crypto::CryptoProvider`.
/// - Bind a `UdpSocket` on an ephemeral port.
/// - Exchange SDP offer/answer via the relay signaling HTTP endpoints.
/// - Drive the event loop: `rtc.handle_input()` for incoming UDP, `rtc.poll_output()`
///   for outgoing, `rtc.poll_event()` for Media/DataChannel/ICE events.
/// - Map media events to `recv_video`, data-channel messages to `send_control`.
pub struct Str0mConnection {
    // rtc: str0m::Rtc,
    // udp: std::net::UdpSocket,
    _marker: (),
}

impl Str0mConnection {
    /// Connect as a viewer (receive media + send input via data channel).
    pub async fn connect_viewer(_config: Str0mConfig) -> Result<Self> {
        Err(LuminaError::Other(
            "str0m WebRTC viewer not yet implemented (migration in progress)".into(),
        ))
    }

    /// Connect as a host (send media + receive input via data channel).
    pub async fn connect_host(
        _config: Str0mConfig,
        _bind_addr: SocketAddr,
    ) -> Result<Self> {
        Err(LuminaError::Other(
            "str0m WebRTC host not yet implemented (migration in progress)".into(),
        ))
    }

    /// Receive an encoded video packet (RTP → extracted payload).
    pub async fn recv_video(&self) -> Result<Vec<u8>> {
        Err(LuminaError::Other("not yet implemented".into()))
    }

    /// Send a control message over the WebRTC data channel.
    pub fn send_control(&self, _data: &[u8]) -> Result<()> {
        Err(LuminaError::Other("not yet implemented".into()))
    }

    /// Round-trip time in milliseconds.
    pub fn rtt_ms(&self) -> f64 {
        0.0
    }
}
