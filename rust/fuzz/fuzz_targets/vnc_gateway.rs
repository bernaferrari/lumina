//! The VNC gateway's untrusted inputs (`lumina_vnc_gateway`): the browser's
//! connect and authenticate JSON, its Origin header, the destination server's
//! RFB `ProtocolVersion` banner, and the SSRF classification of every address
//! a connect request resolves to.
#![no_main]

use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};

use libfuzzer_sys::fuzz_target;
use lumina_vnc_gateway::{
    classify, destination_allowed, origin_allowed, parse_auth_json, parse_connect_json,
    parse_rfb_banner, port_allowed, RFB_BANNER_LEN,
};

fuzz_target!(|data: &[u8]| {
    banner(data);
    if let Some(request) = parse_connect_json(data) {
        // Only port 0 is never a connect target.
        assert_eq!(port_allowed(request.port), request.port != 0);
    }
    if let Ok(text) = std::str::from_utf8(data) {
        if let Some(auth) = parse_auth_json(text) {
            assert_eq!(auth.event_type, "authenticate");
        }
        origin(text);
    }
    if let Some(ip) = address(data) {
        destination(ip);
    }
});

/// A banner parses exactly when it is `RFB ddd.ddd\n`, and then re-spells
/// to the same twelve bytes.
fn banner(data: &[u8]) {
    let parsed = parse_rfb_banner(data);
    let well_formed = data.len() == RFB_BANNER_LEN
        && data.starts_with(b"RFB ")
        && data[7] == b'.'
        && data[11] == b'\n'
        && data[4..7]
            .iter()
            .chain(&data[8..11])
            .all(u8::is_ascii_digit);
    assert_eq!(parsed.is_some(), well_formed, "banner {data:?}");
    if let Some((major, minor)) = parsed {
        assert_eq!(format!("RFB {major:03}.{minor:03}\n").as_bytes(), data);
    }
}

/// Only http(s) origins can match without an explicit allow-list entry, and
/// an unspecified bind never matches by host.
fn origin(text: &str) {
    let binds = [
        SocketAddr::from(([127, 0, 0, 1], 8091)),
        SocketAddr::from(([192, 168, 1, 20], 8091)),
        SocketAddr::from(([0, 0, 0, 0], 8091)),
        SocketAddr::from((Ipv6Addr::LOCALHOST, 8091)),
    ];
    for bind in binds {
        let allowed = origin_allowed(text, &[], bind);
        if allowed {
            assert!(
                text.starts_with("http://") || text.starts_with("https://"),
                "non-http origin {text:?} allowed for {bind}"
            );
            assert!(!bind.ip().is_unspecified() || bind.ip().is_loopback());
        }
        // An exact allow-list entry is always honoured.
        assert!(origin_allowed(text, &[text.to_owned()], bind));
    }
}

fn address(data: &[u8]) -> Option<IpAddr> {
    if let Some(bytes) = data.first_chunk::<16>() {
        Some(IpAddr::V6(Ipv6Addr::from(*bytes)))
    } else {
        data.first_chunk::<4>()
            .map(|bytes| IpAddr::V4(Ipv4Addr::from(*bytes)))
    }
}

/// Opting into private targets only ever widens the policy, and IPv6 forms
/// that embed an IPv4 address are judged by that address.
fn destination(ip: IpAddr) {
    let class = classify(ip);
    if destination_allowed(ip, false) {
        assert!(
            destination_allowed(ip, true),
            "{ip} allowed only without opt-in"
        );
    }
    let IpAddr::V6(v6) = ip else {
        let mapped = IpAddr::V6(match ip {
            IpAddr::V4(v4) => v4.to_ipv6_mapped(),
            IpAddr::V6(_) => unreachable!(),
        });
        assert_eq!(
            classify(mapped),
            class,
            "IPv4-mapped {mapped} differs from {ip}"
        );
        return;
    };
    if let Some(v4) = v6.to_ipv4_mapped() {
        assert_eq!(class, classify(IpAddr::V4(v4)), "{v6} differs from {v4}");
    }
    let segments = v6.segments();
    if segments[..6] == [0x64, 0xff9b, 0, 0, 0, 0] {
        let octets = v6.octets();
        let v4 = Ipv4Addr::new(octets[12], octets[13], octets[14], octets[15]);
        assert_eq!(
            class,
            classify(IpAddr::V4(v4)),
            "NAT64 {v6} differs from {v4}"
        );
    }
}
