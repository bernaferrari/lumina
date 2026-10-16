//! WebSocket bridge from browsers to VNC (RFB) servers.
//!
//! # Destination policy
//!
//! Every address a connect request resolves to is classified by [`classify`]
//! and must pass [`destination_allowed`]; the gateway then connects to that
//! exact vetted [`SocketAddr`] (never re-resolving the host name), so DNS
//! rebinding cannot swap the destination between check and connect.
//!
//! * **Public** unicast is always allowed.
//! * **Opt-in** (`RELAY_VNC_ALLOW_PRIVATE=1`): loopback, RFC 1918 private,
//!   IPv6 unique-local / site-local, link-local (including cloud metadata
//!   `169.254.169.254`), shared address space `100.64.0.0/10` (CGNAT and
//!   Tailscale), benchmarking ranges and local-use NAT64 `64:ff9b:1::/48`.
//! * **Never**: unspecified / "this network", broadcast, multicast,
//!   documentation, reserved / unallocated space, and the deprecated IPv6
//!   tunnelling forms (6to4 `2002::/16`, Teredo `2001::/32`, IPv4-compatible
//!   `::/96`), whose routing depends on host tunnel configuration.
//!
//! IPv4-mapped (`::ffff:0:0/96`) and well-known NAT64 (`64:ff9b::/96`)
//! addresses are classified by their embedded IPv4 address.
//!
//! After connecting, the gateway requires the server's 12-byte RFB
//! `ProtocolVersion` banner before relaying anything, so it cannot be used as
//! a generic TCP pipe to non-VNC services.

use std::fmt;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::time::Duration;

use clap::Parser;
use futures_util::{Sink, SinkExt, Stream, StreamExt};
use serde::Deserialize;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::Mutex;
use tokio_tungstenite::tungstenite::handshake::server::{ErrorResponse, Request, Response};
use tokio_tungstenite::tungstenite::protocol::frame::coding::CloseCode;
use tokio_tungstenite::tungstenite::protocol::CloseFrame;
use tokio_tungstenite::tungstenite::{Error as WsError, Message};
use tokio_tungstenite::{accept_hdr_async, WebSocketStream};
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

/// How long a client may take to send each of its authenticate / connect
/// messages before the gateway gives up on it.
const REQUEST_TIMEOUT: Duration = Duration::from_secs(10);
/// TCP connect budget for the VNC destination.
const CONNECT_TIMEOUT: Duration = Duration::from_secs(15);
/// How long the destination has to send its RFB `ProtocolVersion` banner.
const BANNER_TIMEOUT: Duration = Duration::from_secs(5);
/// `RFB xxx.yyy\n` is exactly 12 bytes (RFC 6143 §7.1.1).
const RFB_BANNER_LEN: usize = 12;

// Close-frame reasons shown to the browser (each well under the 123-byte
// close-reason limit). Server logs carry the full detail.
const AUTH_FAILED: &str = "gateway authentication failed";
const BAD_REQUEST: &str = "invalid VNC connect request";
const RESOLVE_FAILED: &str = "could not resolve the VNC host";
const DESTINATION_REFUSED: &str = "destination not allowed by gateway policy";
const UNREACHABLE: &str = "could not reach the VNC server";
const NOT_RFB: &str = "destination is not a VNC (RFB) server";
const RELAY_FAILED: &str = "VNC relay failed";
const SESSION_ENDED: &str = "VNC session ended";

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
    let access_token = args.access_token.clone().filter(|token| !token.is_empty());
    let allowed_origins = args.allowed_origin.clone();
    let bind = args.bind;
    let allow_private = private_targets_allowed();
    let listener = TcpListener::bind(args.bind).await?;
    info!(
        "VNC gateway listening on ws://{} (auth {}, private destinations {})",
        args.bind,
        if access_token.is_some() {
            "required"
        } else {
            "disabled (loopback bind)"
        },
        if allow_private { "allowed" } else { "refused" }
    );

    loop {
        let (stream, peer) = listener.accept().await?;
        let access_token = access_token.clone();
        let allowed_origins = allowed_origins.clone();
        tokio::spawn(async move {
            if let Err(error) = handle_client(
                stream,
                peer,
                bind,
                allowed_origins,
                access_token,
                allow_private,
            )
            .await
            {
                warn!("VNC client {peer} ended: {error}");
            }
        });
    }
}

// tungstenite's handshake callback dictates the large Response error type.
#[allow(clippy::result_large_err)]
async fn handle_client(
    stream: TcpStream,
    peer: SocketAddr,
    bind: SocketAddr,
    allowed_origins: Vec<String>,
    access_token: Option<String>,
    allow_private: bool,
) -> anyhow::Result<()> {
    // Validate Origin during the handshake: browsers always send it, and a
    // missing Origin (non-browser client) is allowed — authentication still
    // applies when configured.
    let ws = accept_hdr_async(stream, move |request: &Request, response: Response| {
        validate_origin(request, response, &allowed_origins, bind)
    })
    .await?;
    serve(ws, peer, access_token.as_deref(), allow_private).await
}

/// Runs one browser session on an accepted WebSocket: authenticate, read the
/// connect request, apply the destination policy, then bridge. Any failure is
/// reported to the browser in the close frame before the socket is dropped.
async fn serve<S>(
    ws: WebSocketStream<S>,
    peer: SocketAddr,
    access_token: Option<&str>,
    allow_private: bool,
) -> anyhow::Result<()>
where
    S: AsyncRead + AsyncWrite + Unpin,
{
    let (mut sink, mut source) = ws.split();
    let result = async {
        let request = read_connect_request(&mut source, access_token).await?;
        let target = resolve_vnc_target(&request.host, request.port, allow_private).await?;
        bridge(&mut sink, &mut source, peer, target).await
    }
    .await;
    close_with_outcome(&mut sink, result).await
}

/// A failure the browser is told about via the WebSocket close frame.
#[derive(Debug)]
struct Refusal {
    code: CloseCode,
    reason: &'static str,
    detail: String,
}

impl fmt::Display for Refusal {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{}: {}", self.reason, self.detail)
    }
}

impl std::error::Error for Refusal {}

fn refusal(code: CloseCode, reason: &'static str, detail: impl fmt::Display) -> anyhow::Error {
    anyhow::Error::new(Refusal {
        code,
        reason,
        detail: detail.to_string(),
    })
}

/// Sends a close frame describing `result` (best effort — the browser may
/// already be gone) and passes the result through for logging.
async fn close_with_outcome<Si>(sink: &mut Si, result: anyhow::Result<()>) -> anyhow::Result<()>
where
    Si: Sink<Message, Error = WsError> + Unpin,
{
    let frame = match &result {
        Ok(()) => CloseFrame {
            code: CloseCode::Normal,
            reason: SESSION_ENDED.into(),
        },
        Err(error) => match error.downcast_ref::<Refusal>() {
            Some(refusal) => CloseFrame {
                code: refusal.code,
                reason: refusal.reason.into(),
            },
            None => CloseFrame {
                code: CloseCode::Error,
                reason: RELAY_FAILED.into(),
            },
        },
    };
    let _ = sink.send(Message::Close(Some(frame))).await;
    result
}

async fn next_request_message<St>(source: &mut St) -> anyhow::Result<Message>
where
    St: Stream<Item = Result<Message, WsError>> + Unpin,
{
    tokio::time::timeout(REQUEST_TIMEOUT, source.next())
        .await
        .map_err(|_| refusal(CloseCode::Policy, BAD_REQUEST, "timed out"))?
        .ok_or_else(|| anyhow::anyhow!("client closed before connect"))?
        .map_err(anyhow::Error::from)
}

fn parse_connect_request(message: &Message) -> Option<VncConnectRequest> {
    match message {
        Message::Text(text) => serde_json::from_str(text).ok(),
        Message::Binary(bytes) => serde_json::from_slice(bytes).ok(),
        _ => None,
    }
}

fn parse_auth(message: &Message) -> Option<VncAuth> {
    let Message::Text(text) = message else {
        return None;
    };
    serde_json::from_str::<VncAuth>(text)
        .ok()
        .filter(|auth| auth.event_type == "authenticate")
}

/// Reads the optional `{"type":"authenticate","token":...}` message and the
/// `{"host":...,"port":...}` connect request. Authenticated gateways require
/// the authenticate message first (mirroring the web gateway contract); the
/// connect request follows it, or may ride along in the same JSON object. An
/// unneeded authenticate message (a browser retaining a stale credential) is
/// skipped.
async fn read_connect_request<St>(
    source: &mut St,
    access_token: Option<&str>,
) -> anyhow::Result<VncConnectRequest>
where
    St: Stream<Item = Result<Message, WsError>> + Unpin,
{
    let mut message = next_request_message(source).await?;
    let auth = parse_auth(&message);
    if let Some(expected) = access_token.filter(|token| !token.is_empty()) {
        let authenticated = auth
            .as_ref()
            .is_some_and(|auth| constant_time_eq(&auth.token, expected));
        if !authenticated {
            return Err(refusal(
                CloseCode::Policy,
                AUTH_FAILED,
                "missing or wrong access token",
            ));
        }
    }
    if auth.is_some() {
        if let Some(request) = parse_connect_request(&message) {
            return Ok(request);
        }
        message = next_request_message(source).await?;
    }
    parse_connect_request(&message).ok_or_else(|| {
        refusal(
            CloseCode::Policy,
            BAD_REQUEST,
            "expected a JSON {host, port} connect request",
        )
    })
}

/// Connects to the vetted `target`, requires a valid RFB banner, and only then
/// relays bytes in both directions. Browser messages are not read (and so
/// cannot reach the destination) until the banner has been validated.
async fn bridge<Si, St>(
    sink: &mut Si,
    source: &mut St,
    peer: SocketAddr,
    target: SocketAddr,
) -> anyhow::Result<()>
where
    Si: Sink<Message, Error = WsError> + Unpin,
    St: Stream<Item = Result<Message, WsError>> + Unpin,
{
    let mut vnc = tokio::time::timeout(CONNECT_TIMEOUT, TcpStream::connect(target))
        .await
        .map_err(|_| {
            refusal(
                CloseCode::Error,
                UNREACHABLE,
                format!("{target}: timed out"),
            )
        })?
        .map_err(|error| refusal(CloseCode::Error, UNREACHABLE, format!("{target}: {error}")))?;

    let banner = read_rfb_banner(&mut vnc)
        .await
        .map_err(|detail| refusal(CloseCode::Policy, NOT_RFB, format!("{target}: {detail}")))?;
    let (major, minor) = parse_rfb_banner(&banner).expect("read_rfb_banner validated");

    let sink = Mutex::new(sink);
    {
        let mut sink = sink.lock().await;
        sink.send(Message::Text(
            serde_json::json!({ "type": "vnc_ready", "target": target.to_string() })
                .to_string()
                .into(),
        ))
        .await?;
        sink.send(Message::Binary(banner.to_vec().into())).await?;
    }

    info!("proxying {peer} -> {target} (RFB {major}.{minor})");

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

/// Reads exactly the 12-byte server `ProtocolVersion` message and validates
/// it, within [`BANNER_TIMEOUT`].
async fn read_rfb_banner<R>(stream: &mut R) -> Result<[u8; RFB_BANNER_LEN], String>
where
    R: AsyncRead + Unpin,
{
    let mut banner = [0u8; RFB_BANNER_LEN];
    match tokio::time::timeout(BANNER_TIMEOUT, stream.read_exact(&mut banner)).await {
        Err(_) => return Err("no RFB banner within timeout".to_owned()),
        Ok(Err(error)) => return Err(format!("failed reading RFB banner: {error}")),
        Ok(Ok(_)) => {}
    }
    if parse_rfb_banner(&banner).is_none() {
        return Err(format!(
            "unexpected banner {:?}",
            String::from_utf8_lossy(&banner)
        ));
    }
    Ok(banner)
}

/// Parses an RFB `ProtocolVersion` banner, `RFB xxx.yyy\n` with three ASCII
/// digits on each side, returning `(major, minor)`.
fn parse_rfb_banner(bytes: &[u8]) -> Option<(u16, u16)> {
    let bytes: &[u8; RFB_BANNER_LEN] = bytes.try_into().ok()?;
    if &bytes[..4] != b"RFB " || bytes[7] != b'.' || bytes[11] != b'\n' {
        return None;
    }
    let number = |digits: &[u8]| {
        digits.iter().all(u8::is_ascii_digit).then(|| {
            digits
                .iter()
                .fold(0u16, |value, digit| value * 10 + u16::from(digit - b'0'))
        })
    };
    Some((number(&bytes[4..7])?, number(&bytes[8..11])?))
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

/// What kind of address a destination is, for the SSRF policy.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Destination {
    /// Globally routable unicast.
    Public,
    /// `127.0.0.0/8`, `::1`.
    Loopback,
    /// RFC 1918, IPv6 unique-local `fc00::/7`, deprecated site-local
    /// `fec0::/10`, and local-use NAT64 `64:ff9b:1::/48`.
    Private,
    /// `100.64.0.0/10` shared address space: carrier-grade NAT and Tailscale.
    SharedAddressSpace,
    /// `169.254.0.0/16` (incl. cloud metadata), `fe80::/10`.
    LinkLocal,
    /// `198.18.0.0/15`, `2001:2::/48`; some networks use these internally.
    Benchmarking,
    /// `0.0.0.0/8` ("this network"; connecting to it reaches the local host)
    /// and `::`.
    Unspecified,
    /// `255.255.255.255`.
    Broadcast,
    /// `224.0.0.0/4`, `ff00::/8`.
    Multicast,
    /// `192.0.2.0/24`, `198.51.100.0/24`, `203.0.113.0/24`, `2001:db8::/32`,
    /// `3fff::/20`.
    Documentation,
    /// IETF-reserved, special-purpose or unallocated space.
    Reserved,
    /// Deprecated IPv6 transition tunnels (6to4, Teredo, IPv4-compatible),
    /// refused outright regardless of the embedded IPv4 address: where such a
    /// tunnel is configured it can reach any IPv4 address (including the
    /// gateway's own loopback/LAN), and they carry no legitimate VNC traffic.
    Tunnel,
}

/// What the policy does with a [`Destination`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Verdict {
    Allow,
    /// Only with `RELAY_VNC_ALLOW_PRIVATE=1`.
    RequiresOptIn,
    Deny,
}

impl Destination {
    fn verdict(self) -> Verdict {
        match self {
            Destination::Public => Verdict::Allow,
            Destination::Loopback
            | Destination::Private
            | Destination::SharedAddressSpace
            | Destination::LinkLocal
            | Destination::Benchmarking => Verdict::RequiresOptIn,
            Destination::Unspecified
            | Destination::Broadcast
            | Destination::Multicast
            | Destination::Documentation
            | Destination::Reserved
            | Destination::Tunnel => Verdict::Deny,
        }
    }
}

/// IPv4 special-purpose ranges, first match wins; anything else is public.
#[rustfmt::skip]
const V4_RANGES: &[(Ipv4Addr, u32, Destination)] = &[
    (Ipv4Addr::new(255, 255, 255, 255), 32, Destination::Broadcast),
    (Ipv4Addr::new(0, 0, 0, 0), 8, Destination::Unspecified),
    (Ipv4Addr::new(10, 0, 0, 0), 8, Destination::Private),
    (Ipv4Addr::new(100, 64, 0, 0), 10, Destination::SharedAddressSpace),
    (Ipv4Addr::new(127, 0, 0, 0), 8, Destination::Loopback),
    (Ipv4Addr::new(169, 254, 0, 0), 16, Destination::LinkLocal),
    (Ipv4Addr::new(172, 16, 0, 0), 12, Destination::Private),
    (Ipv4Addr::new(192, 0, 0, 0), 24, Destination::Reserved),
    (Ipv4Addr::new(192, 0, 2, 0), 24, Destination::Documentation),
    // Deprecated 6to4 relay anycast (RFC 7526).
    (Ipv4Addr::new(192, 88, 99, 0), 24, Destination::Reserved),
    (Ipv4Addr::new(192, 168, 0, 0), 16, Destination::Private),
    (Ipv4Addr::new(198, 18, 0, 0), 15, Destination::Benchmarking),
    (Ipv4Addr::new(198, 51, 100, 0), 24, Destination::Documentation),
    (Ipv4Addr::new(203, 0, 113, 0), 24, Destination::Documentation),
    (Ipv4Addr::new(224, 0, 0, 0), 4, Destination::Multicast),
    (Ipv4Addr::new(240, 0, 0, 0), 4, Destination::Reserved),
];

/// IPv6 special-purpose ranges inside or beside `2000::/3`, first match wins.
/// `::`, `::1`, IPv4-mapped/compatible and `64:ff9b::/96` are handled first in
/// [`classify_v6`]; anything outside `2000::/3` not listed here is reserved.
#[rustfmt::skip]
const V6_RANGES: &[(Ipv6Addr, u32, Destination)] = &[
    (Ipv6Addr::new(0x64, 0xff9b, 1, 0, 0, 0, 0, 0), 48, Destination::Private),
    (Ipv6Addr::new(0x100, 0, 0, 0, 0, 0, 0, 0), 64, Destination::Reserved),
    // Teredo: server IPv4 in bits 32..64, client IPv4 inverted in the low 32.
    (Ipv6Addr::new(0x2001, 0, 0, 0, 0, 0, 0, 0), 32, Destination::Tunnel),
    (Ipv6Addr::new(0x2001, 2, 0, 0, 0, 0, 0, 0), 48, Destination::Benchmarking),
    // ORCHID (deprecated) and ORCHIDv2: non-routable identifiers.
    (Ipv6Addr::new(0x2001, 0x10, 0, 0, 0, 0, 0, 0), 28, Destination::Reserved),
    (Ipv6Addr::new(0x2001, 0x20, 0, 0, 0, 0, 0, 0), 28, Destination::Reserved),
    (Ipv6Addr::new(0x2001, 0xdb8, 0, 0, 0, 0, 0, 0), 32, Destination::Documentation),
    // 6to4: IPv4 in bits 16..48.
    (Ipv6Addr::new(0x2002, 0, 0, 0, 0, 0, 0, 0), 16, Destination::Tunnel),
    (Ipv6Addr::new(0x3fff, 0, 0, 0, 0, 0, 0, 0), 20, Destination::Documentation),
    (Ipv6Addr::new(0xfc00, 0, 0, 0, 0, 0, 0, 0), 7, Destination::Private),
    (Ipv6Addr::new(0xfe80, 0, 0, 0, 0, 0, 0, 0), 10, Destination::LinkLocal),
    (Ipv6Addr::new(0xfec0, 0, 0, 0, 0, 0, 0, 0), 10, Destination::Private),
    (Ipv6Addr::new(0xff00, 0, 0, 0, 0, 0, 0, 0), 8, Destination::Multicast),
];

fn v4_in(ip: Ipv4Addr, network: Ipv4Addr, prefix: u32) -> bool {
    let mask = u32::MAX.checked_shl(32 - prefix).unwrap_or(0);
    u32::from(ip) & mask == u32::from(network) & mask
}

fn v6_in(ip: Ipv6Addr, network: Ipv6Addr, prefix: u32) -> bool {
    let mask = u128::MAX.checked_shl(128 - prefix).unwrap_or(0);
    u128::from(ip) & mask == u128::from(network) & mask
}

/// Classifies a destination address. Pure; see the module docs for policy.
fn classify(ip: IpAddr) -> Destination {
    match ip {
        IpAddr::V4(v4) => classify_v4(v4),
        IpAddr::V6(v6) => classify_v6(v6),
    }
}

fn classify_v4(ip: Ipv4Addr) -> Destination {
    V4_RANGES
        .iter()
        .find(|(network, prefix, _)| v4_in(ip, *network, *prefix))
        .map_or(Destination::Public, |(_, _, class)| *class)
}

fn classify_v6(ip: Ipv6Addr) -> Destination {
    if ip.is_unspecified() {
        return Destination::Unspecified;
    }
    if ip.is_loopback() {
        return Destination::Loopback;
    }
    // ::ffff:a.b.c.d — dual-stack resolution commonly returns these, and the
    // OS connects to the embedded IPv4 address.
    if let Some(v4) = ip.to_ipv4_mapped() {
        return classify_v4(v4);
    }
    // ::a.b.c.d (IPv4-compatible, deprecated by RFC 4291).
    if v6_in(ip, Ipv6Addr::UNSPECIFIED, 96) {
        return Destination::Tunnel;
    }
    // Well-known NAT64 prefix (RFC 6052): IPv6-only networks reach IPv4
    // hosts through it, so classify by the embedded IPv4 address.
    if v6_in(ip, Ipv6Addr::new(0x64, 0xff9b, 0, 0, 0, 0, 0, 0), 96) {
        let [.., a, b, c, d] = ip.octets();
        return classify_v4(Ipv4Addr::new(a, b, c, d));
    }
    if let Some((_, _, class)) = V6_RANGES
        .iter()
        .find(|(network, prefix, _)| v6_in(ip, *network, *prefix))
    {
        return *class;
    }
    // Only 2000::/3 is allocated for global unicast.
    if v6_in(ip, Ipv6Addr::new(0x2000, 0, 0, 0, 0, 0, 0, 0), 3) {
        Destination::Public
    } else {
        Destination::Reserved
    }
}

/// Decision combining the classification with the private-target opt-in.
fn destination_allowed(ip: IpAddr, allow_private: bool) -> bool {
    match classify(ip).verdict() {
        Verdict::Allow => true,
        Verdict::RequiresOptIn => allow_private,
        Verdict::Deny => false,
    }
}

/// Resolve `host:port`, validate the port, and require **every** resolved
/// address to pass the destination policy (a name that resolves into
/// restricted space is refused outright). Returns the exact [`SocketAddr`] to
/// connect to so a re-resolution between the check and the connect cannot
/// bypass the guard.
async fn resolve_vnc_target(
    host: &str,
    port: u16,
    allow_private: bool,
) -> anyhow::Result<SocketAddr> {
    if !port_allowed(port) {
        return Err(refusal(
            CloseCode::Policy,
            BAD_REQUEST,
            format!("invalid VNC target port {port}: must be in 1..=65535"),
        ));
    }
    let addresses: Vec<SocketAddr> = tokio::net::lookup_host((host, port))
        .await
        .map_err(|error| {
            refusal(
                CloseCode::Error,
                RESOLVE_FAILED,
                format!("{host}:{port}: {error}"),
            )
        })?
        .collect();
    let Some(first) = addresses.first().copied() else {
        return Err(refusal(
            CloseCode::Error,
            RESOLVE_FAILED,
            format!("no address resolved for {host}:{port}"),
        ));
    };
    if let Some(blocked) = addresses
        .iter()
        .find(|addr| !destination_allowed(addr.ip(), allow_private))
    {
        let class = classify(blocked.ip());
        let hint = if class.verdict() == Verdict::RequiresOptIn {
            " (set RELAY_VNC_ALLOW_PRIVATE=1 to allow private/loopback targets)"
        } else {
            ""
        };
        return Err(refusal(
            CloseCode::Policy,
            DESTINATION_REFUSED,
            format!("{host}:{port} resolves to {blocked} ({class:?}){hint}"),
        ));
    }
    Ok(first)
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
    use super::Destination::*;
    use super::*;

    fn v4(s: &str) -> IpAddr {
        IpAddr::V4(s.parse().unwrap())
    }

    #[test]
    fn classifies_every_special_purpose_range() {
        let cases: &[(&str, Destination)] = &[
            // Public addresses must pass.
            ("8.8.8.8", Public),
            ("1.1.1.1", Public),
            ("100.63.255.255", Public),
            ("100.128.0.0", Public),
            ("172.15.255.255", Public),
            ("172.32.0.0", Public),
            ("198.17.255.255", Public),
            ("198.20.0.0", Public),
            ("223.255.255.255", Public),
            ("2606:4700::1111", Public),
            ("2001:4860:4860::8888", Public),
            ("2001:3::1", Public),
            // IPv4.
            ("0.0.0.0", Unspecified),
            ("0.1.2.3", Unspecified),
            ("10.0.0.1", Private),
            ("10.255.255.255", Private),
            ("100.64.0.1", SharedAddressSpace),
            ("100.100.100.100", SharedAddressSpace),
            ("100.127.255.255", SharedAddressSpace),
            ("127.0.0.1", Loopback),
            ("127.255.255.254", Loopback),
            ("169.254.169.254", LinkLocal),
            ("169.254.2.3", LinkLocal),
            ("172.16.0.1", Private),
            ("172.31.255.255", Private),
            ("192.0.0.8", Reserved),
            ("192.0.2.1", Documentation),
            ("192.88.99.1", Reserved),
            ("192.168.1.1", Private),
            ("198.18.0.1", Benchmarking),
            ("198.19.255.255", Benchmarking),
            ("198.51.100.7", Documentation),
            ("203.0.113.9", Documentation),
            ("224.0.0.1", Multicast),
            ("239.255.255.250", Multicast),
            ("240.0.0.1", Reserved),
            ("255.255.255.254", Reserved),
            ("255.255.255.255", Broadcast),
            // IPv6.
            ("::", Unspecified),
            ("::1", Loopback),
            ("fc00::1", Private),
            ("fd12:3456::1", Private),
            ("fe80::1", LinkLocal),
            ("febf::1", LinkLocal),
            ("fec0::1", Private),
            ("ff02::1", Multicast),
            ("ff0e::1", Multicast),
            ("2001:db8::1", Documentation),
            ("3fff::1", Documentation),
            ("100::1", Reserved),
            ("2001:10::1", Reserved),
            ("2001:20::1", Reserved),
            ("2001:2::1", Benchmarking),
            ("4000::1", Reserved),
            ("5f00::1", Reserved),
            ("::ffff:0:0:1", Reserved),
            // IPv4-mapped: classified by the embedded IPv4 address.
            ("::ffff:8.8.8.8", Public),
            ("::ffff:10.0.0.1", Private),
            ("::ffff:127.0.0.1", Loopback),
            ("::ffff:169.254.169.254", LinkLocal),
            ("::ffff:100.64.0.1", SharedAddressSpace),
            ("::ffff:0.0.0.0", Unspecified),
            ("::ffff:255.255.255.255", Broadcast),
            // IPv4-compatible (deprecated): always a tunnel.
            ("::8.8.8.8", Tunnel),
            ("::127.0.0.2", Tunnel),
            ("::10.0.0.1", Tunnel),
            // Well-known NAT64: classified by the embedded IPv4 address.
            ("64:ff9b::808:808", Public),
            ("64:ff9b::0a00:0001", Private),
            ("64:ff9b::7f00:1", Loopback),
            ("64:ff9b::a9fe:a9fe", LinkLocal),
            ("64:ff9b::6440:1", SharedAddressSpace),
            // Local-use NAT64 is never public.
            ("64:ff9b:1::808:808", Private),
            // 6to4 (any embedded IPv4) and Teredo are refused outright.
            ("2002:7f00:0001::", Tunnel),
            ("2002:0a00:0001::1", Tunnel),
            ("2002:0808:0808::1", Tunnel),
            // Teredo, server 65.54.227.120, client 192.168.1.1 (inverted).
            ("2001:0:4136:e378:8000:63bf:3f57:fefe", Tunnel),
            // Teredo, client 10.0.0.1 (inverted 0xf5ff_fffe).
            ("2001:0:4136:e378::f5ff:fffe", Tunnel),
        ];
        for (address, expected) in cases {
            let ip: IpAddr = address.parse().unwrap();
            assert_eq!(classify(ip), *expected, "{address}");
        }
    }

    #[test]
    fn policy_allows_public_gates_private_and_never_allows_unroutable() {
        let cases: &[(&str, bool, bool)] = &[
            // (address, allowed by default, allowed with RELAY_VNC_ALLOW_PRIVATE=1)
            ("8.8.8.8", true, true),
            ("2606:4700::1111", true, true),
            ("64:ff9b::808:808", true, true),
            ("127.0.0.1", false, true),
            ("::1", false, true),
            ("10.0.0.1", false, true),
            ("::ffff:10.0.0.1", false, true),
            ("64:ff9b::a00:1", false, true),
            ("64:ff9b:1::808:808", false, true),
            ("100.101.102.103", false, true),
            ("169.254.169.254", false, true),
            ("fe80::1", false, true),
            ("fd00::1", false, true),
            ("198.18.0.1", false, true),
            ("0.0.0.0", false, false),
            ("::", false, false),
            ("255.255.255.255", false, false),
            ("224.0.0.1", false, false),
            ("ff02::1", false, false),
            ("240.0.0.1", false, false),
            ("192.0.2.1", false, false),
            ("2001:db8::1", false, false),
            ("2002:7f00:1::", false, false),
            ("2002:808:808::", false, false),
            ("2001:0:4136:e378:8000:63bf:3f57:fefe", false, false),
            ("::127.0.0.1", false, false),
        ];
        for (address, by_default, opted_in) in cases {
            let ip: IpAddr = address.parse().unwrap();
            assert_eq!(destination_allowed(ip, false), *by_default, "{address}");
            assert_eq!(
                destination_allowed(ip, true),
                *opted_in,
                "{address} (opt-in)"
            );
        }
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

    #[tokio::test]
    async fn resolution_refuses_restricted_targets_with_policy_reason() {
        let error = resolve_vnc_target("127.0.0.1", 5900, false)
            .await
            .unwrap_err();
        let refusal = error.downcast_ref::<Refusal>().unwrap();
        assert_eq!(refusal.reason, DESTINATION_REFUSED);
        assert!(refusal.detail.contains("RELAY_VNC_ALLOW_PRIVATE"));

        // Opt-in never unlocks unroutable space.
        let error = resolve_vnc_target("0.0.0.0", 5900, true).await.unwrap_err();
        assert_eq!(
            error.downcast_ref::<Refusal>().unwrap().reason,
            DESTINATION_REFUSED
        );

        assert_eq!(
            resolve_vnc_target("127.0.0.1", 5900, true).await.unwrap(),
            "127.0.0.1:5900".parse().unwrap()
        );
        assert!(resolve_vnc_target("127.0.0.1", 0, true).await.is_err());
    }

    #[test]
    fn rfb_banner_parser_accepts_only_protocol_versions() {
        assert_eq!(parse_rfb_banner(b"RFB 003.003\n"), Some((3, 3)));
        assert_eq!(parse_rfb_banner(b"RFB 003.008\n"), Some((3, 8)));
        assert_eq!(parse_rfb_banner(b"RFB 003.889\n"), Some((3, 889)));
        assert_eq!(parse_rfb_banner(b"HTTP/1.1 200"), None);
        assert_eq!(parse_rfb_banner(b"SSH-2.0-Open"), None);
        assert_eq!(parse_rfb_banner(b"RFB 003.008\r"), None);
        assert_eq!(parse_rfb_banner(b"RFB 03.0008\n"), None);
        assert_eq!(parse_rfb_banner(b"RFB 0x3.008\n"), None);
        assert_eq!(parse_rfb_banner(b"rfb 003.008\n"), None);
        assert_eq!(parse_rfb_banner(b"\0\0\0\0\0\0\0\0\0\0\0\0"), None);
        // Short and long inputs.
        assert_eq!(parse_rfb_banner(b"RFB 003.00"), None);
        assert_eq!(parse_rfb_banner(b""), None);
        assert_eq!(parse_rfb_banner(b"RFB 003.008\nX"), None);
    }

    #[tokio::test]
    async fn short_banner_is_rejected() {
        let mut short: &[u8] = b"RFB 003";
        assert!(read_rfb_banner(&mut short).await.is_err());
        let mut valid: &[u8] = b"RFB 003.008\nextra";
        assert_eq!(
            &read_rfb_banner(&mut valid).await.unwrap(),
            b"RFB 003.008\n"
        );
        // Only the banner is consumed.
        assert_eq!(valid, b"extra");
    }

    // --- end-to-end bridge tests over an in-memory WebSocket -------------

    type Browser = WebSocketStream<tokio::io::DuplexStream>;

    /// Starts `serve` on one end of an in-memory WebSocket and returns the
    /// browser end plus the session task.
    async fn start_session(
        access_token: Option<&'static str>,
        allow_private: bool,
    ) -> (Browser, tokio::task::JoinHandle<anyhow::Result<()>>) {
        let (browser_io, gateway_io) = tokio::io::duplex(256 * 1024);
        let gateway = tokio::spawn(async move {
            let ws = tokio_tungstenite::accept_async(gateway_io).await?;
            serve(
                ws,
                "127.0.0.1:1".parse().unwrap(),
                access_token,
                allow_private,
            )
            .await
        });
        let (browser, _) = tokio_tungstenite::client_async("ws://gateway/", browser_io)
            .await
            .unwrap();
        (browser, gateway)
    }

    fn connect_request(target: SocketAddr) -> Message {
        Message::Text(
            serde_json::json!({ "host": target.ip().to_string(), "port": target.port() })
                .to_string()
                .into(),
        )
    }

    async fn next(browser: &mut Browser) -> Message {
        tokio::time::timeout(Duration::from_secs(10), browser.next())
            .await
            .expect("gateway responded in time")
            .expect("gateway stream open")
            .expect("valid frame")
    }

    async fn expect_close(browser: &mut Browser, code: CloseCode, reason: &str) {
        match next(browser).await {
            Message::Close(Some(frame)) => {
                assert_eq!(frame.code, code);
                assert_eq!(frame.reason.as_str(), reason);
            }
            other => panic!("expected close frame, got {other:?}"),
        }
    }

    /// Reads until EOF or reset, returning everything the gateway sent.
    async fn drain(mut stream: TcpStream) -> Vec<u8> {
        let mut received = Vec::new();
        let mut buffer = [0u8; 1024];
        while let Ok(read) = stream.read(&mut buffer).await {
            if read == 0 {
                break;
            }
            received.extend_from_slice(&buffer[..read]);
        }
        received
    }

    #[tokio::test]
    async fn refuses_non_rfb_server_without_forwarding_browser_bytes() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let target = listener.local_addr().unwrap();
        let server = tokio::spawn(async move {
            let (mut stream, _) = listener.accept().await.unwrap();
            // Let the browser's premature bytes reach the gateway first.
            tokio::time::sleep(Duration::from_millis(100)).await;
            stream
                .write_all(b"HTTP/1.1 400 Bad Request\r\n\r\n")
                .await
                .unwrap();
            drain(stream).await
        });

        let (mut browser, gateway) = start_session(None, true).await;
        browser.send(connect_request(target)).await.unwrap();
        browser
            .send(Message::Binary(b"GET / HTTP/1.1\r\n\r\n".to_vec().into()))
            .await
            .unwrap();

        expect_close(&mut browser, CloseCode::Policy, NOT_RFB).await;
        let error = gateway.await.unwrap().unwrap_err();
        assert_eq!(error.downcast_ref::<Refusal>().unwrap().reason, NOT_RFB);
        assert!(
            server.await.unwrap().is_empty(),
            "no browser bytes may reach a non-RFB destination"
        );
    }

    #[tokio::test]
    async fn relays_after_valid_rfb_banner() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let target = listener.local_addr().unwrap();
        let server = tokio::spawn(async move {
            let (mut stream, _) = listener.accept().await.unwrap();
            stream.write_all(b"RFB 003.008\n").await.unwrap();
            let mut reply = [0u8; RFB_BANNER_LEN];
            stream.read_exact(&mut reply).await.unwrap();
            stream.write_all(b"\x01\x02").await.unwrap();
            reply
        });

        // Authenticated gateway: authenticate first, then the connect request.
        let (mut browser, gateway) = start_session(Some("secret"), true).await;
        browser
            .send(Message::Text(
                r#"{"type":"authenticate","token":"secret"}"#.into(),
            ))
            .await
            .unwrap();
        browser.send(connect_request(target)).await.unwrap();

        match next(&mut browser).await {
            Message::Text(text) => {
                let ready: serde_json::Value = serde_json::from_str(&text).unwrap();
                assert_eq!(ready["type"], "vnc_ready");
                assert_eq!(ready["target"], target.to_string());
            }
            other => panic!("expected vnc_ready, got {other:?}"),
        }
        assert_eq!(
            next(&mut browser).await,
            Message::Binary(b"RFB 003.008\n".to_vec().into())
        );
        browser
            .send(Message::Binary(b"RFB 003.008\n".to_vec().into()))
            .await
            .unwrap();
        assert_eq!(&server.await.unwrap(), b"RFB 003.008\n");
        assert_eq!(
            next(&mut browser).await,
            Message::Binary(b"\x01\x02".to_vec().into())
        );
        // The server hung up: the browser gets a normal close.
        expect_close(&mut browser, CloseCode::Normal, SESSION_ENDED).await;
        gateway.await.unwrap().unwrap();
    }

    #[tokio::test]
    async fn refuses_restricted_destination_without_connecting() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let target = listener.local_addr().unwrap();

        let (mut browser, gateway) = start_session(None, false).await;
        browser.send(connect_request(target)).await.unwrap();
        expect_close(&mut browser, CloseCode::Policy, DESTINATION_REFUSED).await;
        assert!(gateway.await.unwrap().is_err());
        assert!(
            tokio::time::timeout(Duration::from_millis(100), listener.accept())
                .await
                .is_err(),
            "the gateway must not connect to a refused destination"
        );
    }

    #[tokio::test]
    async fn wrong_access_token_is_refused() {
        let (mut browser, gateway) = start_session(Some("secret"), true).await;
        browser
            .send(Message::Text(
                r#"{"type":"authenticate","token":"guess","host":"127.0.0.1","port":5900}"#.into(),
            ))
            .await
            .unwrap();
        expect_close(&mut browser, CloseCode::Policy, AUTH_FAILED).await;
        assert!(gateway.await.unwrap().is_err());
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
}
