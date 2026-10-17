pub mod access;
mod control_compression;
mod datagram_video;
pub mod file_transfers;
pub mod frame_datagrams;
pub mod handshake;
pub mod host_identity;
pub mod latest;
pub mod metrics;
pub mod quic;
mod quic_diagnostics;
pub mod relay;
pub mod session_intent;
pub mod source_budget;
#[cfg(feature = "str0m-webrtc")]
pub mod str0m_webrtc;
pub mod tls;
pub mod video_fragment;
mod video_receipts;

#[cfg(feature = "vpn")]
pub mod vpn;
#[cfg(feature = "webrtc")]
pub mod webrtc;

pub use handshake::{
    client_handshake, client_handshake_pinned, server_handshake, server_handshake_io_bound,
    server_handshake_io_with_credentials, server_handshake_quic, AuthenticatedSession,
    HostIdentity, HostPin,
};
#[cfg(feature = "webrtc")]
pub use handshake::{
    client_handshake_webrtc_pinned, server_handshake_webrtc, server_handshake_webrtc_bound,
    server_handshake_webrtc_with_credentials, WebRtcHandshakeIo,
};
pub use latest::{coalesce_latest_broadcast, LatestSlot};
pub use lumina_core::protocol::VideoPacket;
pub use metrics::{StreamMetricsSampler, StreamMetricsSnapshot};
pub use quic::{QuicClient, QuicConfig, QuicConnection, QuicServer, VideoStream};
pub use relay::{RelayConfig, RelayConnector};
#[cfg(feature = "str0m-webrtc")]
pub use str0m_webrtc::{Str0mConfig, Str0mConnection};
pub use tls::SelfSigned;
#[cfg(feature = "webrtc")]
pub use webrtc::{WebRtcConfig, WebRtcConnection};

/// Fuzzing seam: the control-record decode applied after AEAD opening
/// (framing plus the bounded companion-reply inflate). Not a product API.
#[doc(hidden)]
pub fn decode_control_plaintext(
    plaintext: &[u8],
    companion_deflate: bool,
) -> lumina_core::error::Result<lumina_core::control::ControlMessage> {
    control_compression::decode(plaintext, companion_deflate)
}
