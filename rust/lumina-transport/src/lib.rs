pub mod latest;
pub mod quic;
pub mod relay;
pub mod tls;
#[cfg(feature = "webrtc")]
pub mod webrtc;

pub use latest::{coalesce_latest, LatestSlot};
pub use quic::{FrameReceiver, QuicClient, QuicConfig, QuicConnection, QuicServer, VideoStream};
pub use lumina_core::protocol::VideoPacket;
pub use relay::{RelayConfig, RelayConnector};
#[cfg(feature = "webrtc")]
pub use webrtc::{WebRtcConfig, WebRtcConnection};
pub use tls::SelfSigned;