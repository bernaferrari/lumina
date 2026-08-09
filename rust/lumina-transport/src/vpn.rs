//! VPN tunneling over QUIC using TUN/TAP virtual interfaces.
//!
//! A VPN tunnel bridges the host and viewer at the IP layer: each peer creates a
//! TUN device on a shared subnet, and IP packets are relayed between the local
//! TUN and a dedicated QUIC stream. Because the bridge operates on raw IP
//! packets, any IP-based protocol (TCP, UDP, ICMP, …) flows through the tunnel,
//! not just proxied TCP connections like the SOCKS5 path.
//!
//! # Privileges
//!
//! Creating a TUN device is a privileged operation:
//! - **Linux**: the binary needs `CAP_NET_ADMIN` (or root). Grant it with
//!   `sudo setcap cap_net_admin=eip ./lumina-host-agent`.
//! - **macOS**: the process must run under `sudo` (a Network Extension
//!   entitlement would be required for an unprivileged app, which we cannot
//!   automate here).
//! - **Windows**: requires the WinTun driver; not wired up in this build.
//!
//! When privileges are insufficient, [`VpnTunnel::create`] returns a clean error
//! and the caller logs and degrades gracefully — no panic, no crash.
//!
//! # Framing
//!
//! QUIC streams are byte streams, but a TUN read/writes one whole IP packet at a
//! time. Each direction is therefore length-framed on the wire as
//! `u32 LE length || packet bytes` so the receiver can recover packet boundaries.

use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};
use std::sync::atomic::AtomicBool;
use std::sync::Arc;

use ipnet::IpNet;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

pub use lumina_core::control::VpnConfig;

use lumina_core::error::{LuminaError, Result};

/// Largest IP packet we ever read or allocate. Caps hostile length headers on
/// the receive side before a multi-MB allocation.
pub const MAX_PACKET: usize = 65_535;

/// Host offset within the subnet: the host takes `.1`, the viewer `.2`.
const HOST_OFFSET: u32 = 1;
const VIEWER_OFFSET: u32 = 2;

/// A live TUN device, split into non-blocking read/write halves.
///
/// Construct with [`VpnTunnel::create`]; forward packets with
/// [`VpnTunnel::bridge`] or drive the halves directly via [`VpnTunnel::split`].
pub struct VpnTunnel {
    reader: tokio::io::ReadHalf<tun::AsyncDevice>,
    writer: tokio::io::WriteHalf<tun::AsyncDevice>,
}

impl VpnTunnel {
    /// Create and configure a TUN device on the given subnet. `is_host` selects
    /// the peer address within the subnet (host = `.1`, viewer = `.2`).
    ///
    /// This performs privileged ioctl/socket setup and will fail with a
    /// [`LuminaError::Config`] if the process lacks the required privileges.
    pub fn create(config: &VpnConfig, is_host: bool) -> Result<Self> {
        let net: IpNet = config
            .subnet
            .parse()
            .map_err(|error| LuminaError::Config(format!("invalid VPN subnet: {error}")))?;
        let offset = if is_host { HOST_OFFSET } else { VIEWER_OFFSET };
        let address = host_address(&net, offset);
        let mask = netmask(&net);

        let mut cfg = tun::Configuration::default();
        cfg.layer(tun::Layer::L3)
            .mtu(mtu_u16(config.mtu))
            .address(address)
            .netmask(mask)
            .up();
        // Linux honours an explicit interface name; on macOS the kernel assigns
        // a `utunN` name and the requested name is informational only.
        #[cfg(target_os = "linux")]
        if !config.tunnel_name.is_empty() {
            cfg.name(config.tunnel_name.as_str());
        }

        let dev = tun::create_as_async(&cfg)
            .map_err(|error| LuminaError::Config(format!("TUN device creation failed: {error}")))?;
        let (reader, writer) = tokio::io::split(dev);
        Ok(Self { reader, writer })
    }

    /// Split the tunnel into owned read/write halves for concurrent forwarding.
    pub fn split(
        self,
    ) -> (
        tokio::io::ReadHalf<tun::AsyncDevice>,
        tokio::io::WriteHalf<tun::AsyncDevice>,
    ) {
        (self.reader, self.writer)
    }

    /// Read one IP packet from the TUN device. Returns the raw packet bytes; an
    /// empty result indicates the device was closed.
    pub async fn read_packet(&mut self) -> Result<Vec<u8>> {
        let mut buf = vec![0u8; MAX_PACKET];
        let n = self.reader.read(&mut buf).await?;
        buf.truncate(n);
        Ok(buf)
    }

    /// Write one IP packet to the TUN device.
    pub async fn write_packet(&mut self, data: &[u8]) -> Result<()> {
        self.writer.write_all(data).await?;
        self.writer.flush().await?;
        Ok(())
    }

    /// Bridge the TUN device to a QUIC stream until either direction closes or
    /// the `shutdown` flag is set. Consumes the tunnel; dropping the device
    /// removes the virtual interface.
    pub async fn bridge<R, W>(self, stream_read: R, stream_write: W, shutdown: Arc<AtomicBool>)
    where
        R: AsyncRead + Unpin + Send + 'static,
        W: AsyncWrite + Unpin + Send + 'static,
    {
        let (tun_read, tun_write) = self.split();
        let tun_to_quic = forward_tun_to_quic(tun_read, stream_write);
        let quic_to_tun = forward_quic_to_tun(stream_read, tun_write);
        tokio::pin!(tun_to_quic, quic_to_tun);
        tokio::select! {
            biased;
            _ = &mut tun_to_quic => {}
            _ = &mut quic_to_tun => {}
            _ = shutdown_signal(&shutdown) => {}
        }
    }
}

/// Forward TUN reads to a length-framed QUIC write stream until EOF or error.
///
/// Each TUN read returns exactly one IP packet; we prefix it with a little-endian
/// `u32` length and flush immediately so latency stays low.
pub async fn forward_tun_to_quic<R, W>(mut tun: R, mut quic: W)
where
    R: AsyncRead + Unpin,
    W: AsyncWrite + Unpin,
{
    let mut buf = vec![0u8; MAX_PACKET];
    loop {
        let n = match tun.read(&mut buf).await {
            Ok(0) | Err(_) => break,
            Ok(n) => n,
        };
        let len = u32::try_from(n).unwrap_or(u32::MAX);
        if quic.write_all(&len.to_le_bytes()).await.is_err() {
            break;
        }
        if quic.write_all(&buf[..n]).await.is_err() {
            break;
        }
        let _ = quic.flush().await;
    }
}

/// Forward length-framed QUIC reads to TUN writes until EOF, error, or a
/// hostile (over-sized / zero) length header.
pub async fn forward_quic_to_tun<R, W>(mut quic: R, mut tun: W)
where
    R: AsyncRead + Unpin,
    W: AsyncWrite + Unpin,
{
    let mut len_buf = [0u8; 4];
    loop {
        if quic.read_exact(&mut len_buf).await.is_err() {
            break;
        }
        let len = usize::try_from(u32::from_le_bytes(len_buf)).unwrap_or(0);
        if len == 0 || len > MAX_PACKET {
            break;
        }
        let mut packet = vec![0u8; len];
        if quic.read_exact(&mut packet).await.is_err() {
            break;
        }
        if tun.write_all(&packet).await.is_err() {
            break;
        }
        let _ = tun.flush().await;
    }
}

/// Resolve the `offset`-th host address within `net` (host bits added to the
/// network address).
fn host_address(net: &IpNet, offset: u32) -> IpAddr {
    match net {
        IpNet::V4(n) => {
            let base = u32::from(n.network());
            IpAddr::V4(Ipv4Addr::from(base.wrapping_add(offset)))
        }
        IpNet::V6(n) => {
            let base = u128::from(n.network());
            IpAddr::V6(Ipv6Addr::from(base.wrapping_add(u128::from(offset))))
        }
    }
}

/// The dotted netmask for `net`.
fn netmask(net: &IpNet) -> IpAddr {
    match net {
        IpNet::V4(n) => IpAddr::V4(n.netmask()),
        IpNet::V6(n) => IpAddr::V6(n.netmask()),
    }
}

/// Clamp an MTU into the `u16` the `tun` crate expects, defaulting to 1500 for
/// out-of-range input.
fn mtu_u16(mtu: u32) -> u16 {
    if (576..=u32::from(u16::MAX)).contains(&mtu) {
        u16::try_from(mtu).unwrap_or(1500)
    } else {
        1500
    }
}

/// A future that completes once `shutdown` is raised. Used as a select branch so
/// an explicit stop tears the bridge down promptly.
async fn shutdown_signal(shutdown: &Arc<AtomicBool>) {
    use std::sync::atomic::Ordering;
    loop {
        if shutdown.load(Ordering::Relaxed) {
            return;
        }
        tokio::time::sleep(std::time::Duration::from_millis(100)).await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn derives_host_and_viewer_addresses() {
        let net: IpNet = "10.8.0.0/24".parse().unwrap();
        assert_eq!(
            host_address(&net, HOST_OFFSET),
            "10.8.0.1".parse::<IpAddr>().unwrap()
        );
        assert_eq!(
            host_address(&net, VIEWER_OFFSET),
            "10.8.0.2".parse::<IpAddr>().unwrap()
        );
        assert_eq!(netmask(&net), "255.255.255.0".parse::<IpAddr>().unwrap());
    }

    #[test]
    fn clamps_mtu_to_u16() {
        assert_eq!(mtu_u16(1400), 1400);
        assert_eq!(mtu_u16(0), 1500);
        assert_eq!(mtu_u16(70_000), 1500);
    }

    #[tokio::test]
    async fn frames_and_deframes_packets_in_memory() {
        use tokio::io::{duplex, AsyncReadExt, AsyncWriteExt};
        // Simulate the QUIC byte stream with a tokio duplex.
        let (mut client, server) = duplex(8 * 1024);
        let (sink_tx, mut sink_rx) = duplex(8 * 1024);

        // Two framed packets exactly as the TUN→QUIC forwarder would emit.
        let pkt_a = b"hello";
        let pkt_b = b"world!!";
        let mut framed = Vec::new();
        framed.extend_from_slice(&(pkt_a.len() as u32).to_le_bytes());
        framed.extend_from_slice(pkt_a);
        framed.extend_from_slice(&(pkt_b.len() as u32).to_le_bytes());
        framed.extend_from_slice(pkt_b);
        client.write_all(&framed).await.unwrap();
        client.flush().await.unwrap();
        drop(client); // EOF → the forwarder drains and completes.

        // Consumer side: drain the QUIC→TUN forwarder into the sink.
        forward_quic_to_tun(server, sink_tx).await;

        let mut received = Vec::new();
        sink_rx.read_to_end(&mut received).await.unwrap();
        assert_eq!(received, b"helloworld!!");
    }
}
