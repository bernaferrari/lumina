//! Background MoQT publisher for the host agent.

use std::net::SocketAddr;
use std::path::PathBuf;

use lumina_core::protocol::VideoPacket;
use tokio::sync::broadcast;
use tracing::warn;
use url::Url;

use crate::publisher::{KeyframeRequester, PublisherOptions, run_moq_publisher_with};
use crate::tls_config::client_tls_trust_host_cert;

/// Connect to `relay_url` and publish `video_rx` on MoQT namespace
/// `namespace`, reconnecting after relay drops until `video_rx` closes.
/// `request_keyframe` is invoked whenever the published chain must restart
/// (new relay session, or the publisher fell behind its source).
pub fn spawn_moq_publisher(
    relay_url: Url,
    trust_cert: PathBuf,
    namespace: &'static str,
    video_rx: broadcast::Receiver<VideoPacket>,
    request_keyframe: Option<KeyframeRequester>,
) {
    let bind: SocketAddr = "0.0.0.0:0".parse().expect("valid");
    std::thread::spawn(move || {
        let Ok(runtime) = tokio::runtime::Runtime::new() else {
            return;
        };
        let tls = match client_tls_trust_host_cert(&trust_cert) {
            Ok(t) => t,
            Err(e) => {
                warn!("MOQ publisher TLS: {e}");
                return;
            }
        };
        let options = PublisherOptions {
            request_keyframe,
            ..PublisherOptions::default()
        };
        if let Err(e) = runtime.block_on(run_moq_publisher_with(
            relay_url, bind, tls, namespace, video_rx, options,
        )) {
            warn!("MOQ publisher exited: {e}");
        }
    });
}
