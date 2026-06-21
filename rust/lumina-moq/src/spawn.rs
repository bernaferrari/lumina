//! Background MoQT publisher for the host agent.

use std::net::SocketAddr;
use std::path::PathBuf;

use lumina_core::protocol::VideoPacket;
use tokio::sync::broadcast;
use tracing::warn;
use url::Url;

use crate::publisher::run_moq_publisher;
use crate::tls_config::client_tls_trust_host_cert;

/// Connect to `relay_url` and publish `video_rx` on MoQT namespace `namespace`.
pub fn spawn_moq_publisher(
    relay_url: Url,
    trust_cert: PathBuf,
    namespace: &'static str,
    video_rx: broadcast::Receiver<VideoPacket>,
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
        if let Err(e) = runtime.block_on(run_moq_publisher(
            relay_url,
            bind,
            tls,
            namespace,
            video_rx,
        )) {
            warn!("MOQ publisher exited: {e}");
        }
    });
}