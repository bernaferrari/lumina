use std::collections::HashMap;
use std::net::Ipv4Addr;
use std::sync::Arc;
use std::time::Duration;

use lumina_core::error::{LuminaError, Result};
use mdns_sd::{ResolvedService, ServiceDaemon, ServiceEvent, ServiceInfo};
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
}

impl MdnsRegistry {
    pub fn new() -> Result<Self> {
        let daemon = ServiceDaemon::new()
            .map_err(|error| LuminaError::Transport(format!("mDNS daemon: {error}")))?;
        Ok(Self {
            daemon,
            registered: Mutex::new(None),
        })
    }

    pub fn discover(&self, timeout: Duration) -> Result<Vec<DiscoveredHost>> {
        self.browse_service(SERVICE_TYPE, timeout, host_from_service)
    }

    pub fn browse_vnc(&self, timeout: Duration) -> Result<Vec<DiscoveredHost>> {
        self.browse_service(VNC_SERVICE_TYPE, timeout, vnc_host_from_service)
    }

    fn browse_service(
        &self,
        service_type: &str,
        timeout: Duration,
        map_host: fn(&ResolvedService) -> Option<DiscoveredHost>,
    ) -> Result<Vec<DiscoveredHost>> {
        let receiver = self
            .daemon
            .browse(service_type)
            .map_err(|error| LuminaError::Transport(format!("mDNS browse: {error}")))?;
        let results = Arc::new(Mutex::new(HashMap::<String, DiscoveredHost>::new()));
        let results_clone = Arc::clone(&results);
        let browse_handle = std::thread::spawn(move || {
            while let Ok(event) = receiver.recv() {
                match event {
                    ServiceEvent::ServiceResolved(info) => {
                        if let Some(host) = map_host(info.as_ref()) {
                            results_clone.lock().insert(host.id.clone(), host);
                        }
                    }
                    ServiceEvent::ServiceFound(_, _) => {}
                    ServiceEvent::ServiceRemoved(_, fullname) => {
                        let id = fullname.split('.').next().unwrap_or(&fullname).to_string();
                        results_clone.lock().remove(&id);
                    }
                    _ => {}
                }
            }
        });
        std::thread::sleep(timeout);
        drop(browse_handle);
        let hosts = results.lock().values().cloned().collect::<Vec<_>>();
        Ok(hosts)
    }

    pub fn advertise(
        &self,
        host_id: &str,
        name: &str,
        port: u16,
        platform: &str,
    ) -> Result<()> {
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
        self.stop_advertising()?;
        let instance = format!("{host_id}.{SERVICE_TYPE}");
        let mut properties = HashMap::from([
            ("id".to_string(), host_id.to_string()),
            ("name".to_string(), name.to_string()),
            ("platform".to_string(), platform.to_string()),
        ]);
        if let Some(fp) = cert_fingerprint {
            properties.insert(FP_TXT_KEY.to_string(), fp.to_string());
        }
        let info = ServiceInfo::new(
            SERVICE_TYPE,
            host_id,
            &instance,
            Ipv4Addr::UNSPECIFIED.to_string().as_str(),
            port,
            Some(properties),
        )
        .map_err(|error| LuminaError::Transport(format!("mDNS service info: {error}")))?;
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

fn vnc_host_from_service(info: &ResolvedService) -> Option<DiscoveredHost> {
    let instance = info
        .get_fullname()
        .split('.')
        .next()
        .unwrap_or("vnc")
        .to_string();
    let port = info.get_port();
    let address = info
        .get_addresses_v4()
        .into_iter()
        .find(|v4| !v4.is_unspecified() && !v4.is_loopback())
        .map(|v4| v4.to_string())?;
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

fn host_from_service(info: &ResolvedService) -> Option<DiscoveredHost> {
    let id = info
        .get_property_val_str("id")
        .or_else(|| info.get_fullname().split('.').next())
        .unwrap_or("unknown")
        .to_string();
    let name = info
        .get_property_val_str("name")
        .unwrap_or(&id)
        .to_string();
    let platform = info
        .get_property_val_str("platform")
        .unwrap_or("unknown")
        .to_string();
    let port = info.get_port();
    let address = info
        .get_addresses_v4()
        .into_iter()
        .find(|v4| !v4.is_unspecified() && !v4.is_loopback())
        .map(|v4| v4.to_string())?;
    let cert_fingerprint = fingerprint_from_txt(|key| info.get_property_val_str(key));
    if cert_fingerprint.is_none() {
        tracing::warn!(
            id,
            "discovered host has no '{}' TXT record; its identity is unverified",
            FP_TXT_KEY
        );
    }
    Some(DiscoveredHost {
        id,
        name,
        address,
        port,
        platform,
        cert_fingerprint,
    })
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
    fn registry_constructs() {
        let registry = MdnsRegistry::new().expect("daemon");
        registry.stop_advertising().expect("stop");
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