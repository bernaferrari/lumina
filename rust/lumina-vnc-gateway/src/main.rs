use std::net::{IpAddr, SocketAddr};
use std::time::Duration;

use std::sync::Arc;

use clap::Parser;
use futures_util::{SinkExt, StreamExt};
use serde::Deserialize;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::Mutex;
use tokio_tungstenite::accept_hdr_async;
use tokio_tungstenite::tungstenite::handshake::server::{ErrorResponse, Request, Response};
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

    /// Required for any non-loopback bind. Browser clients send it as the
    /// first WebSocket message, before the VNC connect request.
    #[arg(long, env = "RELAY_VNC_ACCESS_TOKEN")]
    access_token: Option<String>,

    /// Browser origins allowed to open the gateway, in addition to
    /// same-host-as-bind and loopback origins. Repeatable / comma-separated
    /// for deployed web apps (e.g. `https://vnc.example.com`).
    #[arg(long, value_delimiter = ',', env = "RELAY_VNC_ALLOWED_ORIGINS")]
    allowed_origin: Vec<String>,
}

#[derive(Debug, Deserialize)]
struct VncConnectRequest {
    host: String,
    port: u16,
}

#[derive(Debug, Deserialize)]
struct VncAuth {
    #[serde(rename = "type")]
    event_type: String,
    token: String,
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(EnvFilter::from_default_env().add_directive("lumina=info".parse()?))
        .init();

    let args = Args::parse();
    if !args.bind.ip().is_loopback() && args.access_token.as_deref().is_none_or(str::is_empty) {
        anyhow::bail!(
            "--access-token (or RELAY_VNC_ACCESS_TOKEN) is required when --bind is not loopback"
        );
    }
    let access_token = args.access_token.clone();
    let allowed_origins = args.allowed_origin.clone();
    let bind = args.bind;
    let listener = TcpListener::bind(args.bind).await?;
    info!(
        "VNC gateway listening on ws://{} (auth {})",
        args.bind,
        if access_token.as_deref().is_some_and(|t| !t.is_empty()) {
            "required"
        } else {
            "disabled (loopback bind)"
        }
    );

    loop {
        let (stream, peer) = listener.accept().await?;
        let access_token = access_token.clone();
        let allowed_origins = allowed_origins.clone();
        tokio::spawn(async move {
            if let Err(error) =
                handle_client(stream, peer, bind, allowed_origins, access_token).await
            {
                warn!("VNC client {peer} ended: {error}");
            }
        });
    }
}

#[allow(clippy::too_many_arguments)]
// tungstenite's handshake callback dictates the large Response error type.
#[allow(clippy::result_large_err)]
async fn handle_client(
    stream: TcpStream,
    peer: SocketAddr,
    bind: SocketAddr,
    allowed_origins: Vec<String>,
    access_token: Option<String>,
) -> anyhow::Result<()> {
    // Validate Origin during the handshake: browsers always send it, and a
    // missing Origin (non-browser client) is allowed — authentication still
    // applies when configured.
    let ws = accept_hdr_async(stream, move |request: &Request, response: Response| {
        validate_origin(request, response, &allowed_origins, bind)
    })
    .await?;
    let (sink, mut source) = ws.split();
    let sink = Arc::new(Mutex::new(sink));

    let first = source
        .next()
        .await
        .ok_or_else(|| anyhow::anyhow!("client closed before connect"))??;

    // Authenticated gateways expect {"type":"authenticate","token":...} as
    // the very first message (mirrors the web gateway contract).
    if let Some(expected) = access_token.as_deref().filter(|token| !token.is_empty()) {
        let Message::Text(text) = &first else {
            anyhow::bail!("gateway authentication must be a JSON text message");
        };
        let auth: VncAuth = serde_json::from_str(text)?;
        if auth.event_type != "authenticate" || !constant_time_eq(&auth.token, expected) {
            anyhow::bail!("gateway authentication failed");
        }
    }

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
///
/// IPv4-mapped IPv6 addresses (`::ffff:a.b.c.d`) are unwrapped and re-checked
/// against the IPv4 ranges: dual-stack resolution commonly returns them, and
/// skipping the mapped form would let `::ffff:169.254.169.254` reach the
/// cloud metadata endpoint.
fn is_restricted_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => is_restricted_v4(v4),
        IpAddr::V6(v6) => match v6.to_ipv4_mapped() {
            Some(v4) => is_restricted_v4(v4),
            None => {
                v6.is_loopback()
                    || v6.is_unspecified()
                    || is_unique_local_v6(v6)
                    || v6.is_unicast_link_local()
            }
        },
    }
}

fn is_restricted_v4(v4: std::net::Ipv4Addr) -> bool {
    v4.is_loopback()
        || v4.is_private()
        || v4.is_link_local()
        || v4.is_unspecified()
        || v4.is_broadcast()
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

#[allow(clippy::result_large_err)] // tungstenite's handshake callback requires its large HTTP error type.
fn validate_origin(
    request: &Request,
    response: Response,
    allowed_origins: &[String],
    bind: SocketAddr,
) -> Result<Response, ErrorResponse> {
    let origin = request
        .headers()
        .get("origin")
        .and_then(|value| value.to_str().ok());
    if origin.is_none_or(|value| origin_allowed(value, allowed_origins, bind)) {
        Ok(response)
    } else {
        Err(tokio_tungstenite::tungstenite::http::Response::builder()
            .status(tokio_tungstenite::tungstenite::http::StatusCode::FORBIDDEN)
            .body(Some("origin not allowed".into()))
            .expect("static rejection response"))
    }
}

/// Whether a browser Origin may open the gateway: explicitly allowed, the
/// same host as the bind address, or — for a loopback bind — any loopback
/// origin (a page served from this machine). Non-browser clients send no
/// Origin at all and are handled by the `is_none` branch in [`validate_origin`].
fn origin_allowed(origin: &str, allowed_origins: &[String], bind: SocketAddr) -> bool {
    if allowed_origins.iter().any(|allowed| allowed == origin) {
        return true;
    }
    let Some((scheme, remainder)) = origin.split_once("://") else {
        return false;
    };
    if scheme != "http" && scheme != "https" {
        return false;
    }
    let authority = remainder.split('/').next().unwrap_or_default();
    let host = if authority.starts_with('[') {
        authority.split(']').next().map(|value| format!("{value}]"))
    } else {
        Some(authority.split(':').next().unwrap_or_default().to_string())
    };
    let Some(host) = host else {
        return false;
    };
    let bind_ip = bind.ip();
    if !bind_ip.is_unspecified() {
        // Same scheme/host as the bind: a page served from the gateway's own
        // address (the ws handshake upgrades from http/https origins).
        if host == bind_ip.to_string() || host == format!("[{bind_ip}]") {
            return true;
        }
    }
    bind_ip.is_loopback() && matches!(host.as_str(), "localhost" | "127.0.0.1" | "[::1]")
}

fn constant_time_eq(left: &str, right: &str) -> bool {
    let left = left.as_bytes();
    let right = right.as_bytes();
    let mut difference = u8::from(left.len() != right.len());
    for index in 0..left.len().min(right.len()) {
        difference |= left[index] ^ right[index];
    }
    difference == 0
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
    fn rejects_ipv4_mapped_private_and_metadata_ranges() {
        // Dual-stack resolution frequently returns IPv4-mapped addresses;
        // they must inherit the IPv4 private/link-local restrictions.
        assert!(is_restricted_ip(v6("::ffff:169.254.169.254")));
        assert!(is_restricted_ip(v6("::ffff:127.0.0.1")));
        assert!(is_restricted_ip(v6("::ffff:10.0.0.1")));
        assert!(is_restricted_ip(v6("::ffff:172.16.0.1")));
        assert!(is_restricted_ip(v6("::ffff:192.168.1.1")));
        assert!(is_restricted_ip(v6("::ffff:0.0.0.0")));
        assert!(is_restricted_ip(v6("::ffff:255.255.255.255")));
        // A mapped public address stays allowed.
        assert!(!is_restricted_ip(v6("::ffff:8.8.8.8")));
    }

    #[test]
    fn origin_checks_mirror_the_bind_address() {
        let loopback: SocketAddr = "127.0.0.1:8091".parse().unwrap();
        // Explicitly allowed origins always pass.
        assert!(origin_allowed(
            "https://vnc.example.com",
            &["https://vnc.example.com".to_owned()],
            loopback
        ));
        // Loopback bind accepts loopback page origins.
        assert!(origin_allowed("http://localhost:3000", &[], loopback));
        assert!(origin_allowed("http://127.0.0.1:8091", &[], loopback));
        assert!(origin_allowed("http://[::1]:8091", &[], loopback));
        // Random LAN origins are rejected on a loopback bind.
        assert!(!origin_allowed("http://192.168.1.55:8091", &[], loopback));
        assert!(!origin_allowed("null", &[], loopback));

        // Non-loopback bind: same-host-as-bind passes, other hosts need the
        // explicit allow-list.
        let lan: SocketAddr = "192.168.1.5:8091".parse().unwrap();
        assert!(origin_allowed("http://192.168.1.5:8091", &[], lan));
        assert!(!origin_allowed("http://localhost:3000", &[], lan));
        assert!(origin_allowed(
            "https://vnc.example.com",
            &["https://vnc.example.com".to_owned()],
            lan
        ));
    }

    #[test]
    fn constant_time_comparison_rejects_mismatched_tokens() {
        assert!(constant_time_eq("token", "token"));
        assert!(!constant_time_eq("token", "toke"));
        assert!(!constant_time_eq("token", "tokens"));
        assert!(!constant_time_eq("", "token"));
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
