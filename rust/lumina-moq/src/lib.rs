//! Lumina over [cloudflare/moq-rs](https://github.com/cloudflare/moq-rs) (`moq-transport` + `moq-native-ietf`).
//!
//! - **Lumina QUIC** (port 4433, `lumina/1`): legacy direct wire.
//! - **MoQT** (port 4443 default relay): namespace `lumina`, track `video`, payload = [`VideoPacket`](lumina_core::protocol::VideoPacket).

mod catalog;
mod packet;
mod publisher;
mod spawn;

mod subscriber;
mod tls_config;

pub use catalog::{DEFAULT_NAMESPACE, DEFAULT_RELAY_PORT, TRACK_CONTROL, TRACK_VIDEO};
pub use packet::{decode_packet, encode_packet};
pub use publisher::{
    default_namespace as publisher_default_namespace, run_moq_publisher, run_moq_publisher_with,
    KeyframeRequester, PublisherOptions, ReconnectPolicy, DEFAULT_CONNECT_TIMEOUT,
};
pub use spawn::spawn_moq_publisher;
pub use subscriber::{
    default_namespace as subscriber_default_namespace, relay_url_for_host, run_moq_subscriber,
    tls_trust_cert_path,
};
pub use tls_config::{client_tls_insecure_dev, client_tls_trust_der, client_tls_trust_host_cert};
