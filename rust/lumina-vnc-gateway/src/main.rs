use std::net::{IpAddr, SocketAddr};
use std::time::Duration;

use std::sync::Arc;

use clap::Parser;
use futures_util::{SinkExt, StreamExt};
use serde::Deserialize;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::Mutex;
use tokio_tungstenite::accept_async;
use tokio_tungstenite::tungstenite::Message;
use tracing::{info, warn};
use tracing_subscriber::EnvFilter;

#[derive(Parser, Debug)]
#[command(
    name = "lumina-vnc-gateway",
    about = "Bridge browser WebSockets to VNC TCP servers"
)]
struct Args {
    /// Address to bind the WebSocket gateway on. Defaults to loopback; set
    /// `RELAY_VNC_BIND` (or `--bind 0.0.0.0:8091`) to expose it on the LAN.
    #[arg(long, env = "RELAY_VNC_BIND", default_value = "127.0.0.1:8091")]
    bind: SocketAddr,
}

#[derive(Debug, Deserialize)]
struct VncConnectRequest {
    host: String,
    port: u16,
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(EnvFilter::from_default_env().add_directive("lumina=info".parse()?))
        .init();

    let args = Args::parse();
    let listener = TcpListener::bind(args.bind).await?;
    info!("VNC gateway listening on ws://{}", args.bind);

    loop {
        let (stream, peer) = listener.accept().await?;
        tokio::spawn(async move {
            if let Err(error) = handle_client(stream, peer).await {
                warn!("VNC client {peer} ended: {error}");
            }
        });
    }
}

async fn handle_client(stream: TcpStream, peer: SocketAddr) -> anyhow::Result<()> {
    let ws = accept_async(stream).await?;
    let (sink, mut source) = ws.split();
    let sink = Arc::new(Mutex::new(sink));

    let first = source
        .next()
        .await
        .ok_or_else(|| anyhow::anyhow!("client closed before connect"))??;
    let request: VncConnectRequest = match first {
        Message::Text(text) => serde_json::from_str(&text)?,
        Message::Binary(bytes) => serde_json::from_slice(&bytes)?,
        _ => anyhow::bail!("expected JSON connect request"),
    };

    let allow_private = private_targets_allowed();
    let target_addr = resolve_vnc_target(&request.host, request.port, allow_private).await?;
    let target = target_addr.to_string();
    let mut vnc = tokio::time::timeout(Duration::from_secs(15), TcpStream::connect(target_addr))
        .await
        .map_err(|_| anyhow::anyhow!("VNC connect timed out"))??;

    sink.lock()
        .await
        .send(Message::Text(
            serde_json::json!({ "type": "vnc_ready", "target": target })
                .to_string()
                .into(),
        ))
        .await?;

    info!("proxying {peer} -> {target}");

    let (mut vnc_read, mut vnc_write) = vnc.split();

    let browser_to_vnc = async {
        while let Some(message) = source.next().await {
            match message? {
                Message::Binary(data) => vnc_write.write_all(data.as_ref()).await?,
                Message::Text(text) => vnc_write.write_all(text.as_bytes()).await?,
                Message::Close(_) => break,
                Message::Ping(data) => {
                    sink.lock().await.send(Message::Pong(data)).await?;
                }
                Message::Pong(_) | Message::Frame(_) => {}
            }
        }
        anyhow::Ok(())
    };

    let vnc_to_browser = async {
        let mut buffer = vec![0u8; 64 * 1024];
        loop {
            let read = vnc_read.read(&mut buffer).await?;
            if read == 0 {
                break;
            }
            sink.lock()
                .await
                .send(Message::Binary(buffer[..read].to_vec().into()))
                .await?;
        }
        anyhow::Ok(())
    };

    tokio::select! {
        result = browser_to_vnc => result?,
        result = vnc_to_browser => result?,
    }

    Ok(())
}
/// Smallest port that may be proxied to (0 is never a valid connect target).
const MIN_TARGET_PORT: u16 = 1;

/// Whether the operator opted into proxying to private/loopback destinations.
fn private_targets_allowed() -> bool {
    std::env::var("RELAY_VNC_ALLOW_PRIVATE")
        .map(|value| value == "1")
        .unwrap_or(false)
}

/// A connect port must be a real, allocatable TCP port.
fn port_allowed(port: u16) -> bool {
    (MIN_TARGET_PORT..=u16::MAX).contains(&port)
}

/// Returns true if `ip` falls into a range the gateway must not proxy to by
/// default — loopback, private, link-local (incl. cloud metadata `169.254.169.254`),
/// broadcast and unspecified addresses — i.e. the SSRF-relevant space.
fn is_restricted_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => {
            v4.is_loopback()
                || v4.is_private()
                || v4.is_link_local()
                || v4.is_unspecified()
                || v4.is_broadcast()
        }
        IpAddr::V6(v6) => {
            v6.is_loopback()
                || v6.is_unspecified()
                || is_unique_local_v6(v6)
                || v6.is_unicast_link_local()
        }
    }
}

/// `fc00::/7` — IPv6 unique-local addresses (covers `fd00::/8` too).
fn is_unique_local_v6(v6: std::net::Ipv6Addr) -> bool {
    (v6.segments()[0] & 0xfe00) == 0xfc00
}

/// Decision combining the restricted-range check with the opt-in override.
fn destination_allowed(ip: IpAddr, allow_private: bool) -> bool {
    !is_restricted_ip(ip) || allow_private
}

/// Resolve `host:port`, validate the port, and reject SSRF-relevant destinations
/// unless the operator opted in. Returns the exact [`SocketAddr`] to connect to
/// so a re-resolution between the check and the connect cannot bypass the guard.
async fn resolve_vnc_target(
    host: &str,
    port: u16,
    allow_private: bool,
) -> anyhow::Result<SocketAddr> {
    if !port_allowed(port) {
        anyhow::bail!("invalid VNC target port {port}: must be in 1..=65535");
    }
    let mut addresses = tokio::net::lookup_host((host, port))
        .await
        .map_err(|error| anyhow::anyhow!("failed to resolve {host}:{port}: {error}"))?;
    let addr = addresses
        .next()
        .ok_or_else(|| anyhow::anyhow!("no address resolved for {host}:{port}"))?;
    if !destination_allowed(addr.ip(), allow_private) {
        anyhow::bail!(
            "refusing to proxy to restricted destination {addr} \
             (set RELAY_VNC_ALLOW_PRIVATE=1 to allow private/loopback targets)"
        );
    }
    Ok(addr)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn v4(s: &str) -> IpAddr {
        IpAddr::V4(s.parse().unwrap())
    }
    fn v6(s: &str) -> IpAddr {
        IpAddr::V6(s.parse().unwrap())
    }

    #[test]
    fn rejects_metadata_and_loopback_allows_public() {
        // cloud metadata endpoint + loopback must be restricted by default
        assert!(is_restricted_ip(v4("169.254.169.254")));
        assert!(is_restricted_ip(v4("127.0.0.1")));
        // a public IP is allowed
        assert!(!is_restricted_ip(v4("8.8.8.8")));
    }

    #[test]
    fn rejects_all_private_v4_ranges() {
        assert!(is_restricted_ip(v4("10.0.0.1")));
        assert!(is_restricted_ip(v4("172.16.0.1")));
        assert!(is_restricted_ip(v4("172.31.255.255")));
        assert!(is_restricted_ip(v4("192.168.1.1")));
        assert!(is_restricted_ip(v4("169.254.2.3")));
        assert!(is_restricted_ip(v4("0.0.0.0")));
        assert!(is_restricted_ip(v4("255.255.255.255")));
    }

    #[test]
    fn rejects_private_v6_ranges() {
        assert!(is_restricted_ip(v6("::1")));
        assert!(is_restricted_ip(v6("::")));
        assert!(is_restricted_ip(v6("fc00::1")));
        assert!(is_restricted_ip(v6("fd12:3456::1")));
        assert!(is_restricted_ip(v6("fe80::1")));
        assert!(!is_restricted_ip(v6("2606:4700::1")));
    }

    #[test]
    fn allow_private_override_flips_decision() {
        let metadata = v4("169.254.169.254");
        // by default the cloud-metadata destination is blocked
        assert!(!destination_allowed(metadata, false));
        // the operator opt-in permits the same restricted destination
        assert!(destination_allowed(metadata, true));
    }

    #[test]
    fn port_zero_is_rejected() {
        assert!(!port_allowed(0));
        assert!(port_allowed(1));
        assert!(port_allowed(65535));
    }
}
