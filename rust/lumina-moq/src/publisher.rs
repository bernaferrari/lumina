//! MoQT publisher — mirrors `moq-clock-ietf` with Lumina `VideoPacket` payloads.

use std::net::SocketAddr;

use anyhow::Context;
use tracing::info;

use moq_native_ietf::quic;
use moq_transport::{coding::TrackNamespace, serve, session::Publisher};
use tokio::sync::broadcast;
use url::Url;

use crate::catalog::{DEFAULT_NAMESPACE, TRACK_VIDEO};
use crate::packet::encode_packet;
use lumina_core::protocol::VideoPacket;
use lumina_transport::latest::accept_encoded_frame;

/// Publish encoded frames to a MoQT relay (or peer) at `relay_url`.
///
/// Example: `https://127.0.0.1:4443/` with TLS trusting the relay/host cert.
pub async fn run_moq_publisher(
    relay_url: Url,
    bind: SocketAddr,
    tls: moq_native_ietf::tls::Config,
    namespace: &str,
    mut video_rx: broadcast::Receiver<VideoPacket>,
) -> anyhow::Result<()> {
    let quic = quic::Endpoint::new(quic::Config::new(bind, None, tls)?)?;

    info!(%relay_url, "MOQ publisher connecting");
    let (session, _cid, transport) = quic.client.connect(&relay_url, None).await?;

    let (moq_session, mut publisher) = Publisher::connect(session, transport)
        .await
        .context("MoQT publisher session")?;

    let ns = TrackNamespace::from_utf8_path(namespace);
    let (mut tracks_writer, _, tracks_reader) = serve::Tracks { namespace: ns }.produce();
    let track_writer = tracks_writer
        .create(TRACK_VIDEO)
        .context("create video track")?;
    let mut subgroups = track_writer.subgroups().context("video subgroups")?;

    let mut group_id: u64 = 0;
    // A lagged broadcast receiver has missed one or more references. Drop
    // packets until the next keyframe establishes a decodable chain.
    let mut needs_keyframe = true;

    let publish_loop = async {
        loop {
            match video_rx.recv().await {
                Ok(packet) => {
                    if !accept_encoded_frame(&mut needs_keyframe, packet.keyframe) {
                        continue;
                    }
                    let payload = encode_packet(&packet);
                    let mut subgroup = subgroups
                        .create(moq_transport::serve::Subgroup {
                            group_id,
                            subgroup_id: 0,
                            priority: 0,
                        })
                        .context("create subgroup")?;
                    subgroup.write(payload).context("write video frame")?;
                    group_id = group_id.saturating_add(1);
                }
                Err(broadcast::error::RecvError::Lagged(_)) => {
                    needs_keyframe = true;
                }
                Err(broadcast::error::RecvError::Closed) => break,
            }
        }
        Ok::<(), anyhow::Error>(())
    };

    tokio::select! {
        res = moq_session.run() => res.context("moq session")?,
        res = publish_loop => res?,
        res = publisher.publish_namespace(tracks_reader) => res.context("announce tracks")?,
    }

    Ok(())
}

/// Default namespace for Lumina desktop sessions.
pub fn default_namespace() -> &'static str {
    DEFAULT_NAMESPACE
}
