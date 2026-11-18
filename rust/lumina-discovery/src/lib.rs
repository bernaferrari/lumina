use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr};
use std::time::Duration;
#[cfg(not(target_os = "macos"))]
use std::time::Instant;

use lumina_core::error::{LuminaError, Result};
#[cfg(not(target_os = "macos"))]
use mdns_sd::ServiceEvent;
use mdns_sd::{ResolvedService, ServiceDaemon, ServiceInfo};
#[cfg(target_os = "macos")]
mod bonjour;
use parking_lot::Mutex;
use serde::{Deserialize, Serialize};

pub const SERVICE_TYPE: &str = "_lumina._tcp.local.";
pub const VNC_SERVICE_TYPE: &str = "_rfb._tcp.local.";
/// mDNS TXT-record key carrying the host's TLS certificate SHA-256 fingerprint
/// (hex). Optional: older hosts omit it; callers MUST treat a missing
/// fingerprint as unverified and pin/verify it themselves before trusting.
pub const FP_TXT_KEY: &str = "fp";

/// A host (or VNC server) discovered on the local network via mDNS.
///
/// `cert_fingerprint`, when present, is the advertised TLS certificate SHA-256
/// fingerprint. Callers MUST verify/pin it (e.g. via the cert TOFU store on
/// connect) before trusting the host — the advertised id/name are unauthenticated
/// and a local attacker can spoof them.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct DiscoveredHost {
    pub id: String,
    pub name: String,
    pub address: String,
    pub port: u16,
    pub platform: String,
    /// Advertised TLS certificate SHA-256 fingerprint (hex), if the host
    /// published one. `None` for hosts that don't advertise it.
    pub cert_fingerprint: Option<String>,
}

pub struct MdnsRegistry {
    daemon: ServiceDaemon,
    registered: Mutex<Option<ServiceInfo>>,
    browsing: Mutex<()>,
}

impl MdnsRegistry {
    pub fn new() -> Result<Self> {
        let daemon = ServiceDaemon::new()
            .map_err(|error| LuminaError::Transport(format!("mDNS daemon: {error}")))?;
        Ok(Self {
            daemon,
            registered: Mutex::new(None),
            browsing: Mutex::new(()),
        })
    }

    pub fn discover(&self, timeout: Duration) -> Result<Vec<DiscoveredHost>> {
        self.browse_service(SERVICE_TYPE, timeout, host_from_service)
    }

    pub fn browse_vnc(&self, timeout: Duration) -> Result<Vec<DiscoveredHost>> {
        self.browse_service(VNC_SERVICE_TYPE, timeout, |info| {
            vnc_host_from_service(info).into_iter().collect()
        })
    }

    fn browse_service(
        &self,
        service_type: &str,
        timeout: Duration,
        map_host: fn(&ResolvedService) -> Vec<DiscoveredHost>,
    ) -> Result<Vec<DiscoveredHost>> {
        // mdns-sd owns one subscriber per service type. Serialize scans so one
        // request cannot replace another's receiver or cancel its subscription.
        let _scan = self.browsing.lock();
        #[cfg(target_os = "macos")]
        {
            bonjour::browse(service_type, timeout, map_host)
        }
        #[cfg(not(target_os = "macos"))]
        {
            let receiver = self
                .daemon
                .browse(service_type)
                .map_err(|error| LuminaError::Transport(format!("mDNS browse: {error}")))?;
            let started = Instant::now();
            let mut results = HashMap::<String, Vec<DiscoveredHost>>::new();
            while let Some(remaining) = timeout.checked_sub(started.elapsed()) {
                let Ok(event) = receiver.recv_timeout(remaining) else {
                    break;
                };
                match event {
                    ServiceEvent::ServiceResolved(info) => {
                        let routes = map_host(info.as_ref());
                        if !routes.is_empty() {
                            results.insert(info.get_fullname().to_string(), routes);
                        }
                    }
                    ServiceEvent::ServiceRemoved(_, fullname) => {
                        results.remove(&fullname);
                    }
                    _ => {}
                }
            }
            self.daemon
                .stop_browse(service_type)
                .map_err(|error| LuminaError::Transport(format!("mDNS stop browse: {error}")))?;
            let mut hosts: Vec<_> = results.into_values().flatten().collect();
            hosts.sort_by(|a, b| (&a.id, &a.address, a.port).cmp(&(&b.id, &b.address, b.port)));
            Ok(hosts)
        }
    }

    pub fn advertise(&self, host_id: &str, name: &str, port: u16, platform: &str) -> Result<()> {
        self.advertise_with_fingerprint(host_id, name, port, platform, None)
    }

    /// Advertise this host, optionally publishing its TLS certificate SHA-256
    /// fingerprint (`fp`) in the TXT record so discoverers can detect spoofing.
    pub fn advertise_with_fingerprint(
        &self,
        host_id: &str,
        name: &str,
        port: u16,
        platform: &str,
        cert_fingerprint: Option<&str>,
    ) -> Result<()> {
        self.advertise_on_address(host_id, name, port, platform, cert_fingerprint, None)
    }

    /// A concrete bind address must never be replaced with unrelated LAN addresses.
    pub fn advertise_on_address(
        &self,
        host_id: &str,
        name: &str,
        port: u16,
        platform: &str,
        cert_fingerprint: Option<&str>,
        bind_address: Option<IpAddr>,
    ) -> Result<()> {
        self.stop_advertising()?;
        if bind_address.is_some_and(|address| address.is_ipv6()) {
            return Err(LuminaError::Config(
                "Nearby discovery requires an IPv4 listener".into(),
            ));
        }
        let instance_id: String = host_id
            .chars()
            .take(48)
            .map(|c| {
                if c.is_ascii_alphanumeric() || c == '-' {
                    c
                } else {
                    '-'
                }
            })
            .collect();
        let instance = format!("{instance_id}.local.");
        let mut properties = HashMap::from([
            ("id".to_string(), host_id.to_string()),
            ("name".to_string(), name.to_string()),
            ("platform".to_string(), platform.to_string()),
        ]);
        if let Some(fp) = cert_fingerprint {
            properties.insert(FP_TXT_KEY.to_string(), fp.to_string());
        }
        // DNS address records are scoped to the interface carrying the reply.
        // Publish bounded numeric IPv4 hints so another interface (Ethernet)
        // remains discoverable through Wi-Fi, including IPv6-first responses.
        let interfaces = if_addrs::get_if_addrs()
            .unwrap_or_default()
            .into_iter()
            .filter(|interface| interface.oper_status != if_addrs::IfOperStatus::Down)
            .filter_map(|interface| match interface.ip() {
                IpAddr::V4(ip) => Some(ip),
                _ => None,
            });
        let routes = advertised_ipv4_routes(bind_address, interfaces);
        if !routes.is_empty() {
            properties.insert(
                "ipv4".into(),
                routes
                    .iter()
                    .map(ToString::to_string)
                    .collect::<Vec<_>>()
                    .join(","),
            );
        }
        let address = bind_address
            .filter(|ip| !ip.is_unspecified())
            .map(|ip| ip.to_string());
        let info = ServiceInfo::new(
            SERVICE_TYPE,
            &instance_id,
            &instance,
            address.as_deref().unwrap_or(""),
            port,
            Some(properties),
        )
        .map_err(|error| LuminaError::Transport(format!("mDNS service info: {error}")))?;
        let info = if address.is_none() {
            info.enable_addr_auto()
        } else {
            info
        };
        self.daemon
            .register(info.clone())
            .map_err(|error| LuminaError::Transport(format!("mDNS register: {error}")))?;
        *self.registered.lock() = Some(info);
        Ok(())
    }

    pub fn stop_advertising(&self) -> Result<()> {
        if let Some(info) = self.registered.lock().take() {
            let fullname = info.get_fullname().to_string();
            self.daemon
                .unregister(&fullname)
                .map_err(|error| LuminaError::Transport(format!("mDNS unregister: {error}")))?;
        }
        Ok(())
    }
}

impl Drop for MdnsRegistry {
    fn drop(&mut self) {
        // ServiceDaemon clones do not automatically stop their worker.
        let _ = self.daemon.shutdown();
    }
}

fn advertised_ipv4_routes(
    bind: Option<IpAddr>,
    interfaces: impl IntoIterator<Item = Ipv4Addr>,
) -> Vec<Ipv4Addr> {
    let mut routes = match bind {
        Some(IpAddr::V4(ip)) if !ip.is_unspecified() => vec![ip],
        Some(IpAddr::V6(_)) => Vec::new(),
        _ => interfaces
            .into_iter()
            .filter(|ip| {
                // CGNAT/Tailscale belongs to the saved tailnet route, not LAN hints.
                !(ip.octets()[0] == 100 && (64..128).contains(&ip.octets()[1]))
            })
            .collect(),
    };
    routes.retain(|ip| !ip.is_unspecified() && !ip.is_loopback());
    routes.sort_by_key(|ip| (ip.is_link_local(), ip.octets()));
    routes.dedup();
    routes.truncate(4);
    routes
}

fn preferred_ipv4(addresses: impl IntoIterator<Item = Ipv4Addr>) -> Option<Ipv4Addr> {
    // Bonjour records are unordered and can include dormant adapter addresses.
    // Keep link-local as a fallback for ad-hoc networks, not the first choice.
    addresses
        .into_iter()
        .filter(|ip| !ip.is_unspecified() && !ip.is_loopback())
        .min_by_key(|ip| (ip.is_link_local(), ip.octets()))
}

fn vnc_host_from_service(info: &ResolvedService) -> Option<DiscoveredHost> {
    let instance = info
        .get_fullname()
        .split('.')
        .next()
        .unwrap_or("vnc")
        .to_string();
    let port = info.get_port();
    let address = preferred_ipv4(info.get_addresses_v4())?.to_string();
    let name = info
        .get_property_val_str("name")
        .unwrap_or(&instance)
        .to_string();
    Some(DiscoveredHost {
        id: format!("vnc://{address}:{port}"),
        name: if name.is_empty() { instance } else { name },
        address,
        port,
        platform: "macos".to_string(),
        cert_fingerprint: None,
    })
}

fn host_from_service(info: &ResolvedService) -> Vec<DiscoveredHost> {
    let id = info
        .get_property_val_str("id")
        .or_else(|| info.get_fullname().split('.').next())
        .unwrap_or("unknown")
        .to_string();
    let name = info.get_property_val_str("name").unwrap_or(&id).to_string();
    let platform = info
        .get_property_val_str("platform")
        .unwrap_or("unknown")
        .to_string();
    let port = info.get_port();
    let mut addresses: Vec<_> = info
        .get_addresses_v4()
        .into_iter()
        .filter(|ip| !ip.is_unspecified() && !ip.is_loopback())
        .collect();
    addresses.sort_by_key(|ip| (ip.is_link_local(), ip.octets()));
    for address in info
        .get_property_val_str("ipv4")
        .unwrap_or("")
        .split(',')
        .take(4)
    {
        if let Ok(ip) = address.parse::<Ipv4Addr>()
            && !ip.is_unspecified()
            && !ip.is_loopback()
            && !addresses.contains(&ip)
        {
            addresses.push(ip);
        }
    }
    // Return each usable interface as a hint for the same pinned host. The UI
    // still shows one computer; a dormant Wi-Fi address must not hide Ethernet.
    addresses.truncate(4);
    let cert_fingerprint = fingerprint_from_txt(|key| info.get_property_val_str(key));
    if cert_fingerprint.is_none() {
        tracing::warn!(
            id,
            "discovered host has no '{}' TXT record; its identity is unverified",
            FP_TXT_KEY
        );
    }
    addresses
        .into_iter()
        .map(|address| DiscoveredHost {
            id: id.clone(),
            name: name.clone(),
            address: address.to_string(),
            port,
            platform: platform.clone(),
            cert_fingerprint: cert_fingerprint.clone(),
        })
        .collect()
}
/// Extract and normalize the advertised cert fingerprint from mDNS TXT properties.
///
/// The TXT field is optional for backward compatibility: `None` (or empty) means
/// the host did not advertise a fingerprint, so the caller logs a warning and
/// falls back to the current unverified behavior.
fn fingerprint_from_txt<'a>(lookup: impl Fn(&str) -> Option<&'a str>) -> Option<String> {
    lookup(FP_TXT_KEY)
        .map(str::trim)
        .filter(|value| !value.is_empty())
        .map(str::to_string)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn advertised_routes_respect_listener_bind_and_bound_interface_hints() {
        let interfaces = [
            "192.168.0.169",
            "192.168.18.205",
            "100.107.85.3",
            "127.0.0.1",
            "0.0.0.0",
        ]
        .map(|ip| ip.parse::<Ipv4Addr>().unwrap());
        let bound: IpAddr = "100.107.85.3".parse().unwrap();
        assert_eq!(
            advertised_ipv4_routes(Some(bound), interfaces),
            vec!["100.107.85.3".parse::<Ipv4Addr>().unwrap()]
        );
        assert!(advertised_ipv4_routes(Some("::".parse().unwrap()), interfaces).is_empty());
        assert_eq!(
            advertised_ipv4_routes(Some(IpAddr::V4(Ipv4Addr::UNSPECIFIED)), interfaces).len(),
            2
        );
        let excess = (1..10).map(|i| Ipv4Addr::new(192, 168, 1, i));
        assert_eq!(advertised_ipv4_routes(None, excess).len(), 4);
    }

    #[test]
    fn ipv6_first_resolution_retains_advertised_native_ipv4_interfaces() {
        let service = ServiceInfo::new(
            SERVICE_TYPE,
            "cert_test",
            "omarchy.local.",
            "fe80::1",
            4434,
            Some(HashMap::from([(
                "ipv4".into(),
                "192.168.0.169,192.168.18.205,bad,127.0.0.1,0.0.0.0".into(),
            )])),
        )
        .unwrap()
        .as_resolved_service();
        let routes = host_from_service(&service);
        assert_eq!(
            routes
                .iter()
                .map(|route| route.address.as_str())
                .collect::<Vec<_>>(),
            vec!["192.168.0.169", "192.168.18.205"]
        );
    }

    #[test]
    fn native_discovery_retains_both_ethernet_and_wifi_routes() {
        let service = ServiceInfo::new(
            SERVICE_TYPE,
            "cert_test",
            "omarchy.local.",
            "192.168.0.169,192.168.18.205,127.0.0.1,0.0.0.0",
            4434,
            None::<HashMap<String, String>>,
        )
        .unwrap()
        .as_resolved_service();
        let routes: Vec<_> = host_from_service(&service).into_iter().collect();
        assert_eq!(
            routes
                .iter()
                .map(|route| route.address.as_str())
                .collect::<Vec<_>>(),
            vec!["192.168.0.169", "192.168.18.205"]
        );
        assert!(
            routes
                .iter()
                .all(|route| route.id == "cert_test" && route.port == 4434)
        );
    }

    #[test]
    fn usable_lan_address_wins_over_link_local_in_any_order() {
        let local = Ipv4Addr::new(169, 254, 246, 52);
        let lan = Ipv4Addr::new(192, 168, 0, 169);
        assert_eq!(preferred_ipv4([local, lan]), Some(lan));
        assert_eq!(preferred_ipv4([lan, local]), Some(lan));
        assert_eq!(
            preferred_ipv4([Ipv4Addr::UNSPECIFIED, Ipv4Addr::LOCALHOST, local]),
            Some(local)
        );
        assert_eq!(
            preferred_ipv4([Ipv4Addr::UNSPECIFIED, Ipv4Addr::LOCALHOST]),
            None
        );
    }

    #[test]
    fn equal_rank_addresses_are_stable_across_record_order() {
        let first = Ipv4Addr::new(192, 168, 0, 20);
        let second = Ipv4Addr::new(192, 168, 0, 30);
        assert_eq!(
            preferred_ipv4([second, first]),
            preferred_ipv4([first, second])
        );
    }

    #[test]
    fn registry_constructs() {
        let registry = MdnsRegistry::new().expect("daemon");
        registry.stop_advertising().expect("stop");
    }

    #[cfg(not(target_os = "macos"))]
    #[test]
    fn completed_scans_do_not_keep_sending_browse_queries() {
        let registry = MdnsRegistry::new().expect("daemon");
        for _ in 0..3 {
            registry.discover(Duration::from_millis(20)).expect("scan");
        }
        let count = || {
            registry
                .daemon
                .get_metrics()
                .unwrap()
                .recv_timeout(Duration::from_secs(2))
                .unwrap()
                .get("browse")
                .copied()
                .unwrap_or_default()
        };
        let completed = count();
        std::thread::sleep(Duration::from_millis(1250));
        assert_eq!(
            count(),
            completed,
            "completed scans must cancel retransmissions"
        );
    }

    #[test]
    fn wildcard_advertisement_uses_interface_addresses() {
        let registry = MdnsRegistry::new().expect("daemon");
        registry
            .advertise("test-host", "Test host", 4433, "linux")
            .unwrap();
        assert!(registry.registered.lock().as_ref().unwrap().is_addr_auto());
    }

    #[test]
    fn concrete_bind_advertises_only_that_address() {
        let registry = MdnsRegistry::new().expect("daemon");
        let address: IpAddr = "100.64.1.2".parse().unwrap();
        registry
            .advertise_on_address(
                "test-host",
                "Test",
                4444,
                "linux",
                Some("abc"),
                Some(address),
            )
            .unwrap();
        let registered = registry.registered.lock();
        let info = registered.as_ref().unwrap();
        assert!(!info.is_addr_auto());
        assert_eq!(info.get_addresses().len(), 1);
        assert!(info.get_addresses().contains(&address));
        assert_eq!(info.get_port(), 4444);
    }

    #[test]
    fn ipv6_listener_is_not_advertised_to_ipv4_nearby_clients() {
        let registry = MdnsRegistry::new().expect("daemon");
        assert!(
            registry
                .advertise_on_address(
                    "host",
                    "Host",
                    4433,
                    "linux",
                    None,
                    Some("2001:db8::1".parse().unwrap())
                )
                .is_err()
        );
        assert!(registry.registered.lock().is_none());
    }

    #[test]
    #[ignore = "requires a multicast-capable network interface"]
    fn real_advertisement_is_discovered_with_usable_address_and_identity() {
        let advertiser = MdnsRegistry::new().expect("advertiser");
        let browser = MdnsRegistry::new().expect("browser");
        let host_id = format!("cert_{}", "a".repeat(64));
        advertiser
            .advertise_with_fingerprint(
                &host_id,
                "Nearby regression",
                4444,
                "linux",
                Some("fingerprint"),
            )
            .unwrap();
        let hosts = browser.discover(Duration::from_secs(3)).expect("browse");
        let host = hosts
            .iter()
            .find(|host| host.id == host_id)
            .expect("advertised host");
        let address: IpAddr = host.address.parse().unwrap();
        assert!(!address.is_unspecified() && !address.is_loopback());
        assert_eq!(host.port, 4444);
        assert_eq!(host.name, "Nearby regression");
        assert_eq!(host.cert_fingerprint.as_deref(), Some("fingerprint"));
    }

    #[test]
    fn fingerprint_present_in_txt_is_parsed() {
        let props = HashMap::from([
            ("id".to_string(), "host-1".to_string()),
            (FP_TXT_KEY.to_string(), "abcdef0123456789".to_string()),
        ]);
        let fp = fingerprint_from_txt(|key| props.get(key).map(String::as_str));
        assert_eq!(fp.as_deref(), Some("abcdef0123456789"));
    }

    #[test]
    fn fingerprint_missing_from_txt_is_none() {
        let props = HashMap::from([("id".to_string(), "host-1".to_string())]);
        let fp = fingerprint_from_txt(|key| props.get(key).map(String::as_str));
        assert!(fp.is_none());
    }

    #[test]
    fn fingerprint_empty_in_txt_is_none() {
        let props = HashMap::from([(FP_TXT_KEY.to_string(), "   ".to_string())]);
        let fp = fingerprint_from_txt(|key| props.get(key).map(String::as_str));
        assert!(fp.is_none());
    }
}
