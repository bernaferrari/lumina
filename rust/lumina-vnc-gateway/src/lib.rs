//! Pure, I/O-free pieces of the VNC gateway: the browser's connect and
//! authenticate messages, the RFB `ProtocolVersion` banner, the browser Origin
//! check and the destination (SSRF) policy. The binary in `main.rs` does all
//! networking; keeping these here lets them be unit-tested and fuzzed
//! (`rust/fuzz`, target `vnc-gateway`) without sockets.

use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};

use serde::Deserialize;

#[derive(Debug, Deserialize)]
pub struct VncConnectRequest {
    pub host: String,
    pub port: u16,
}

#[derive(Debug, Deserialize)]
pub struct VncAuth {
    #[serde(rename = "type")]
    pub event_type: String,
    pub token: String,
}

/// The browser's `{"host":...,"port":...}` connect request, as text or binary JSON.
pub fn parse_connect_json(bytes: &[u8]) -> Option<VncConnectRequest> {
    serde_json::from_slice(bytes).ok()
}

/// The optional `{"type":"authenticate","token":...}` message.
pub fn parse_auth_json(text: &str) -> Option<VncAuth> {
    serde_json::from_str::<VncAuth>(text)
        .ok()
        .filter(|auth| auth.event_type == "authenticate")
}

/// `RFB xxx.yyy\n` is exactly 12 bytes (RFC 6143 §7.1.1).
pub const RFB_BANNER_LEN: usize = 12;

/// Parses an RFB `ProtocolVersion` banner, `RFB xxx.yyy\n` with three ASCII
/// digits on each side, returning `(major, minor)`.
pub fn parse_rfb_banner(bytes: &[u8]) -> Option<(u16, u16)> {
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
pub const MIN_TARGET_PORT: u16 = 1;

/// Whether the operator opted into proxying to private/loopback destinations.
pub fn private_targets_allowed() -> bool {
    std::env::var("RELAY_VNC_ALLOW_PRIVATE")
        .map(|value| value == "1")
        .unwrap_or(false)
}

/// A connect port must be a real, allocatable TCP port.
pub fn port_allowed(port: u16) -> bool {
    (MIN_TARGET_PORT..=u16::MAX).contains(&port)
}

/// What kind of address a destination is, for the SSRF policy.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Destination {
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
pub enum Verdict {
    Allow,
    /// Only with `RELAY_VNC_ALLOW_PRIVATE=1`.
    RequiresOptIn,
    Deny,
}

impl Destination {
    pub fn verdict(self) -> Verdict {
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
pub fn classify(ip: IpAddr) -> Destination {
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
pub fn destination_allowed(ip: IpAddr, allow_private: bool) -> bool {
    match classify(ip).verdict() {
        Verdict::Allow => true,
        Verdict::RequiresOptIn => allow_private,
        Verdict::Deny => false,
    }
}

/// Whether a browser Origin may open the gateway: explicitly allowed, the
/// same host as the bind address, or — for a loopback bind — any loopback
/// origin (a page served from this machine). Non-browser clients send no
/// Origin at all and are handled by the `is_none` branch in `validate_origin` (main.rs).
pub fn origin_allowed(origin: &str, allowed_origins: &[String], bind: SocketAddr) -> bool {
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

/// Compare a presented access token without an early exit on the first difference.
pub fn constant_time_eq(left: &str, right: &str) -> bool {
    let left = left.as_bytes();
    let right = right.as_bytes();
    let mut difference = u8::from(left.len() != right.len());
    for index in 0..left.len().min(right.len()) {
        difference |= left[index] ^ right[index];
    }
    difference == 0
}
