//! MoQT subscriber — receives `video` track objects as Lumina `VideoPacket`s.

use anyhow::Context;
use std::net::SocketAddr;
use std::path::Path;

use moq_native_ietf::quic;
use moq_transport::{coding::TrackNamespace, serve, serve::TrackReaderMode, session::Subscriber};
use tokio::sync::mpsc;
use tracing::info;
use url::Url;

use crate::catalog::{DEFAULT_NAMESPACE, TRACK_VIDEO};
use crate::packet::decode_packet;
use crate::publisher::DEFAULT_CONNECT_TIMEOUT;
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
    run_moq_subscriber_with_timeout(
        relay_url,
        bind,
        tls,
        namespace,
        packet_tx,
        DEFAULT_CONNECT_TIMEOUT,
    )
    .await
}

pub async fn run_moq_subscriber_with_timeout(
    relay_url: Url,
    bind: SocketAddr,
    tls: moq_native_ietf::tls::Config,
    namespace: &str,
    packet_tx: mpsc::Sender<VideoPacket>,
    connect_timeout: std::time::Duration,
) -> anyhow::Result<()> {
    let quic = quic::Endpoint::new(quic::Config::new(bind, None, tls)?)?;

    info!(%relay_url, "MOQ subscriber connecting");
    let (session, _cid, transport) =
        tokio::time::timeout(connect_timeout, quic.client.connect(&relay_url, None))
            .await
            .map_err(|_| anyhow::anyhow!("MoQT subscriber connect timed out"))??;

    let (moq_session, mut subscriber) =
        tokio::time::timeout(connect_timeout, Subscriber::connect(session, transport))
            .await
            .map_err(|_| anyhow::anyhow!("MoQT subscriber connect timed out"))?
            .context("MoQT subscriber session")?;

    let track_namespace = TrackNamespace::from_utf8_path(namespace);
    let (track_writer, track_reader) =
        serve::Track::new(track_namespace.clone(), TRACK_VIDEO.to_string()).produce();

    let recv_loop = async { recv_video_track(track_reader, packet_tx).await };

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
    Url::parse(&format!("https://{}/", SocketAddr::new(host, port))).context("parse relay url")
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
    use super::*;
    use crate::packet::encode_packet;
    use bytes::Bytes;
    use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};

    fn sample_packet(ts: u64, keyframe: bool) -> VideoPacket {
        VideoPacket {
            timestamp_us: ts,
            width: 1280,
            height: 720,
            keyframe,
            encrypted: false,
            payload: vec![0x00, 0x00, 0x01, ts as u8],
        }
    }

    #[test]
    fn relay_url_for_host_builds_https_with_trailing_slash() {
        let url =
            relay_url_for_host(IpAddr::V4(Ipv4Addr::new(192, 168, 1, 10)), 4443).expect("url");
        assert_eq!(url.as_str(), "https://192.168.1.10:4443/");

        let loopback =
            relay_url_for_host(IpAddr::V4(Ipv4Addr::LOCALHOST), 65535).expect("loopback url");
        assert_eq!(loopback.as_str(), "https://127.0.0.1:65535/");

        let ipv6 = relay_url_for_host(IpAddr::V6(Ipv6Addr::LOCALHOST), 4443).expect("ipv6 url");
        assert_eq!(ipv6.as_str(), "https://[::1]:4443/");
    }

    #[tokio::test]
    async fn recv_video_track_decodes_subgroups_mode_and_stops_when_receiver_drops() {
        let ns = TrackNamespace::from_utf8_path(DEFAULT_NAMESPACE);
        let (writer, reader) = serve::Track::new(ns, TRACK_VIDEO.to_string()).produce();
        let mut subgroups = writer.subgroups().expect("subgroups writer");

        let (tx, mut rx) = mpsc::channel(4);
        let recv_task = tokio::spawn(recv_video_track(reader, tx));

        let mut g0 = subgroups
            .create(serve::Subgroup {
                group_id: 0,
                subgroup_id: 0,
                priority: 0,
            })
            .expect("group 0");
        g0.write(encode_packet(&sample_packet(100, true)))
            .expect("write 0");
        g0.write(encode_packet(&sample_packet(200, false)))
            .expect("write 1");
        drop(g0);
        drop(subgroups);

        let p0 = rx.recv().await.expect("packet 0");
        assert_eq!(p0.timestamp_us, 100);
        assert!(p0.keyframe);
        let p1 = rx.recv().await.expect("packet 1");
        assert_eq!(p1.timestamp_us, 200);
        assert!(!p1.keyframe);
        assert!(rx.recv().await.is_none());
        recv_task.await.unwrap().expect("clean finish");
    }

    #[tokio::test]
    async fn recv_video_track_decodes_datagrams_mode() {
        let ns = TrackNamespace::from_utf8_path(DEFAULT_NAMESPACE);
        let (writer, reader) = serve::Track::new(ns, TRACK_VIDEO.to_string()).produce();
        let mut datagrams = writer.datagrams().expect("datagrams writer");

        let (tx, mut rx) = mpsc::channel(4);
        let recv_task = tokio::spawn(recv_video_track(reader, tx));

        datagrams
            .write(serve::Datagram {
                group_id: 1,
                object_id: 0,
                priority: 0,
                payload: encode_packet(&sample_packet(777, true)),
                extension_headers: Default::default(),
            })
            .expect("write datagram");
        drop(datagrams);

        let pkt = rx.recv().await.expect("datagram packet");
        assert_eq!(pkt.timestamp_us, 777);
        assert!(pkt.keyframe);
        recv_task.await.unwrap().expect("clean finish");
    }

    #[tokio::test]
    async fn recv_video_track_rejects_malformed_object_bytes() {
        let ns = TrackNamespace::from_utf8_path(DEFAULT_NAMESPACE);
        let (writer, reader) = serve::Track::new(ns, TRACK_VIDEO.to_string()).produce();
        let mut subgroups = writer.subgroups().expect("subgroups writer");

        let (tx, _rx) = mpsc::channel(4);
        let recv_task = tokio::spawn(recv_video_track(reader, tx));

        let mut g0 = subgroups
            .create(serve::Subgroup {
                group_id: 0,
                subgroup_id: 0,
                priority: 0,
            })
            .expect("group 0");
        g0.write(Bytes::from_static(b"not-a-lumina-video-packet"))
            .expect("write corrupt");
        drop(g0);
        drop(subgroups);

        let err = recv_task
            .await
            .unwrap()
            .expect_err("corrupt object must fail track receive");
        assert!(err.to_string().contains("decode lumina packet"), "{err}");
    }

    #[tokio::test]
    async fn recv_video_track_exits_ok_when_downstream_receiver_closes() {
        let ns = TrackNamespace::from_utf8_path(DEFAULT_NAMESPACE);
        let (writer, reader) = serve::Track::new(ns, TRACK_VIDEO.to_string()).produce();
        let mut subgroups = writer.subgroups().expect("subgroups writer");

        let (tx, rx) = mpsc::channel(1);
        drop(rx);
        let recv_task = tokio::spawn(recv_video_track(reader, tx));

        let mut g0 = subgroups
            .create(serve::Subgroup {
                group_id: 0,
                subgroup_id: 0,
                priority: 0,
            })
            .expect("group 0");
        g0.write(encode_packet(&sample_packet(1, true)))
            .expect("write");
        drop(g0);
        drop(subgroups);

        recv_task
            .await
            .unwrap()
            .expect("dropped receiver should stop cleanly");
    }

    #[tokio::test]
    async fn subscriber_connect_timeout_is_bounded() {
        let udp = std::net::UdpSocket::bind("127.0.0.1:0").unwrap();
        let port = udp.local_addr().unwrap().port();
        let url = Url::parse(&format!("https://127.0.0.1:{port}/")).unwrap();
        let (tx, _rx) = mpsc::channel(1);
        let started = std::time::Instant::now();
        let err = run_moq_subscriber_with_timeout(
            url,
            "127.0.0.1:0".parse().unwrap(),
            crate::tls_config::client_tls_insecure_dev().unwrap(),
            DEFAULT_NAMESPACE,
            tx,
            std::time::Duration::from_millis(50),
        )
        .await
        .unwrap_err();
        assert!(err.to_string().contains("timed out"));
        assert!(started.elapsed() < std::time::Duration::from_secs(2));
    }
}
