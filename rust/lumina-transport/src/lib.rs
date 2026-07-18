pub mod latest;
pub mod handshake;
pub mod metrics;
pub mod quic;
pub mod relay;
pub mod tls;
#[cfg(feature = "webrtc")]
pub mod webrtc;
#[cfg(feature = "str0m-webrtc")]
pub mod str0m_webrtc;
#[cfg(feature = "vpn")]
pub mod vpn;

pub use latest::{coalesce_latest, LatestSlot};
pub use handshake::{client_handshake, server_handshake, server_handshake_webrtc, WebRtcHandshakeIo};
pub use metrics::{StreamMetricsSampler, StreamMetricsSnapshot};
pub use quic::{FrameReceiver, QuicClient, QuicConfig, QuicConnection, QuicServer, VideoStream};
pub use lumina_core::protocol::VideoPacket;
pub use relay::{RelayConfig, RelayConnector};
#[cfg(feature = "webrtc")]
pub use webrtc::{WebRtcConfig, WebRtcConnection};
#[cfg(feature = "str0m-webrtc")]
pub use str0m_webrtc::{Str0mConfig, Str0mConnection};
pub use tls::SelfSigned;