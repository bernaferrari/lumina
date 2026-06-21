//! MoQT subscriber — receives `video` track objects as Lumina `VideoPacket`s.

use std::net::SocketAddr;
use std::path::Path;
use anyhow::Context;

use moq_native_ietf::quic;
use moq_transport::{
    coding::TrackNamespace,
    serve,
    serve::TrackReaderMode,
    session::Subscriber,
};
use tokio::sync::mpsc;
use tracing::info;
use url::Url;

use crate::catalog::{DEFAULT_NAMESPACE, TRACK_VIDEO};
use crate::packet::decode_packet;
use crate::tls_config::client_tls_trust_host_cert;
use lumina_core::protocol::VideoPacket;

/// Subscribe to `namespace` / `video` on the MoQT relay at `relay_url`.
pub async fn run_moq_subscriber(
    relay_url: Url,
    bind: SocketAddr,
    tls: moq_native_ietf::tls::Config,
    namespace: &str,
    packet_tx: mpsc::Sender<VideoPacket>,
) -> anyhow::Result<()> {
    let quic = quic::Endpoint::new(quic::Config::new(bind, None, tls)?)?;

    info!(%relay_url, "MOQ subscriber connecting");
    let (session, _cid, transport) = quic.client.connect(&relay_url, None).await?;

    let (moq_session, mut subscriber) = Subscriber::connect(session, transport)
        .await
        .context("MoQT subscriber session")?;

    let track_namespace = TrackNamespace::from_utf8_path(namespace);
    let (track_writer, track_reader) =
        serve::Track::new(track_namespace.clone(), TRACK_VIDEO.to_string()).produce();

    let recv_loop = async {
        recv_video_track(track_reader, packet_tx).await
    };

    tokio::select! {
        res = moq_session.run() => res.context("moq session")?,
        res = recv_loop => res?,
        res = subscriber.subscribe(track_writer) => res.context("subscribe track")?,
    }

    Ok(())
}

async fn recv_video_track(
    track_reader: moq_transport::serve::TrackReader,
    packet_tx: mpsc::Sender<VideoPacket>,
) -> anyhow::Result<()> {
    match track_reader.mode().await.context("track mode")? {
        TrackReaderMode::Subgroups(mut subgroups) => {
            while let Some(mut subgroup) = subgroups.next().await? {
                while let Some(object) = subgroup.read_next().await? {
                    let packet = decode_packet(object).context("decode lumina packet")?;
                    if packet_tx.send(packet).await.is_err() {
                        return Ok(());
                    }
                }
            }
        }
        TrackReaderMode::Stream(mut stream) => {
            while let Some(mut group) = stream.next().await? {
                while let Some(object) = group.read_next().await? {
                    let packet = decode_packet(object).context("decode lumina packet")?;
                    if packet_tx.send(packet).await.is_err() {
                        return Ok(());
                    }
                }
            }
        }
        TrackReaderMode::Datagrams(mut datagrams) => {
            while let Some(dg) = datagrams.read().await? {
                let packet = decode_packet(dg.payload).context("decode lumina packet")?;
                if packet_tx.send(packet).await.is_err() {
                    return Ok(());
                }
            }
        }
    }
    Ok(())
}

/// Build relay URL for a Lumina host MoQT sidecar on `host:port`.
pub fn relay_url_for_host(host: std::net::IpAddr, port: u16) -> anyhow::Result<Url> {
    Url::parse(&format!("https://{host}:{port}/"))
        .context("parse relay url")
}

/// Subscriber TLS trusting Lumina `host-cert.der`.
pub fn tls_trust_cert_path(cert_path: &Path) -> anyhow::Result<moq_native_ietf::tls::Config> {
    client_tls_trust_host_cert(cert_path)
}

pub fn default_namespace() -> &'static str {
    DEFAULT_NAMESPACE
}
#[cfg(test)]
mod tests {
    use super::relay_url_for_host;
    use std::net::{IpAddr, Ipv4Addr};

    #[test]
    fn relay_url_for_host_builds_https_with_trailing_slash() {
        let url = relay_url_for_host(IpAddr::V4(Ipv4Addr::new(192, 168, 1, 10)), 4443)
            .expect("url");
        assert_eq!(url.as_str(), "https://192.168.1.10:4443/");
    }
}