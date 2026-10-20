//! Which addresses a viewer's TCP tunnel may reach (`--tunnel-allow`).
//!
//! Tunnels are dialed from the host, so an unrestricted tunnel turns the host
//! into a pivot into every network it can reach. Without `--tunnel-allow` a
//! tunnel may reach only this host's loopback services; each `--tunnel-allow`
//! entry adds an address range, optionally limited to one port. The policy is
//! checked against every resolved address, never the name the viewer sent.

use std::net::{IpAddr, SocketAddr};

use ipnet::IpNet;

/// One `--tunnel-allow` entry: an address or CIDR range and an optional port.
#[derive(Debug, Clone, PartialEq, Eq)]
struct TunnelRule {
    network: IpNet,
    port: Option<u16>,
}

/// The targets a tunnel may dial.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct TunnelPolicy {
    rules: Vec<TunnelRule>,
}

impl TunnelPolicy {
    /// Parse `--tunnel-allow` entries. No entries means loopback only.
    ///
    /// Accepted forms: `10.0.0.5`, `10.0.0.0/8`, `10.0.0.5:22`,
    /// `10.0.0.0/8:443`, `::1`, `[fd00::/8]`, `[fd00::/8]:22`.
    pub(crate) fn parse(entries: &[String]) -> anyhow::Result<Self> {
        if entries.is_empty() {
            return Ok(Self::loopback_only());
        }
        let rules = entries
            .iter()
            .map(|entry| parse_rule(entry.trim()))
            .collect::<anyhow::Result<Vec<_>>>()?;
        Ok(Self { rules })
    }

    pub(crate) fn loopback_only() -> Self {
        let loopback = |range: &str| TunnelRule {
            network: range.parse().expect("valid loopback range"),
            port: None,
        };
        Self {
            rules: vec![loopback("127.0.0.0/8"), loopback("::1/128")],
        }
    }

    /// Whether a tunnel may dial `address`.
    pub(crate) fn permits(&self, address: SocketAddr) -> bool {
        let ip = canonical(address.ip());
        self.rules.iter().any(|rule| {
            rule.network.contains(&ip) && rule.port.is_none_or(|port| port == address.port())
        })
    }
}

/// An IPv4-mapped IPv6 address is checked as the IPv4 address it reaches.
fn canonical(ip: IpAddr) -> IpAddr {
    match ip {
        IpAddr::V6(v6) => v6
            .to_ipv4_mapped()
            .map(IpAddr::V4)
            .unwrap_or(IpAddr::V6(v6)),
        v4 => v4,
    }
}

fn parse_rule(entry: &str) -> anyhow::Result<TunnelRule> {
    let invalid = || anyhow::anyhow!("invalid --tunnel-allow entry {entry:?}");
    let (address, port) = if let Some(rest) = entry.strip_prefix('[') {
        let (address, tail) = rest.split_once(']').ok_or_else(invalid)?;
        let port = match tail {
            "" => None,
            tail => Some(tail.strip_prefix(':').ok_or_else(invalid)?),
        };
        (address, port)
    } else if entry.matches(':').count() == 1 {
        let (address, port) = entry.split_once(':').ok_or_else(invalid)?;
        (address, Some(port))
    } else {
        (entry, None)
    };
    let network = if address.contains('/') {
        address.parse::<IpNet>().map_err(|_| invalid())?
    } else {
        IpNet::from(canonical(address.parse::<IpAddr>().map_err(|_| invalid())?))
    };
    let port = port
        .map(|port| {
            port.parse::<u16>()
                .ok()
                .filter(|port| *port != 0)
                .ok_or_else(invalid)
        })
        .transpose()?;
    Ok(TunnelRule { network, port })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn address(text: &str) -> SocketAddr {
        text.parse().unwrap()
    }

    #[test]
    fn the_default_reaches_only_this_hosts_loopback_services() {
        let policy = TunnelPolicy::parse(&[]).unwrap();
        assert!(policy.permits(address("127.0.0.1:5432")));
        assert!(policy.permits(address("127.8.0.1:22")));
        assert!(policy.permits(address("[::1]:8080")));
        assert!(policy.permits(address("[::ffff:127.0.0.1]:8080")));
        for outside in [
            "192.168.1.10:22",
            "10.0.0.1:443",
            "[fd00::1]:22",
            "[::ffff:192.168.1.10]:22",
            "0.0.0.0:22",
        ] {
            assert!(!policy.permits(address(outside)), "{outside}");
        }
    }

    #[test]
    fn entries_add_ranges_and_optional_ports() {
        let policy = TunnelPolicy::parse(&[
            "192.168.1.0/24:22".into(),
            "10.0.0.5".into(),
            "[fd00::/8]:443".into(),
        ])
        .unwrap();
        assert!(policy.permits(address("192.168.1.10:22")));
        assert!(!policy.permits(address("192.168.1.10:23")));
        assert!(policy.permits(address("10.0.0.5:9999")));
        assert!(!policy.permits(address("10.0.0.6:9999")));
        assert!(policy.permits(address("[fd12::1]:443")));
        assert!(!policy.permits(address("[fd12::1]:22")));
        // Explicit entries replace the loopback default.
        assert!(!policy.permits(address("127.0.0.1:22")));
    }

    #[test]
    fn malformed_entries_are_rejected_at_startup() {
        for entry in [
            "",
            "host.example",
            "10.0.0.0/33",
            "10.0.0.1:0",
            "10.0.0.1:70000",
            "[fd00::/8",
            "[fd00::1]22",
        ] {
            assert!(TunnelPolicy::parse(&[entry.into()]).is_err(), "{entry:?}");
        }
    }
}
