use std::sync::Mutex;
use std::time::Duration;

use lumina_discovery::MdnsRegistry;

use crate::LuminaFfiError;

#[derive(Debug, Clone, uniffi::Record)]
pub struct LuminaDiscoveredHost {
    pub id: String,
    pub name: String,
    pub address: String,
    pub port: u16,
    pub platform: String,
}

static MDNS: Mutex<Option<MdnsRegistry>> = Mutex::new(None);

fn registry() -> Result<std::sync::MutexGuard<'static, Option<MdnsRegistry>>, LuminaFfiError> {
    let mut guard = MDNS.lock().map_err(|_| LuminaFfiError::Transport)?;
    if guard.is_none() {
        *guard = Some(MdnsRegistry::new().map_err(|_| LuminaFfiError::Transport)?);
    }
    Ok(guard)
}

#[uniffi::export]
pub fn vnc_discover_hosts(timeout_ms: u64) -> Result<Vec<LuminaDiscoveredHost>, LuminaFfiError> {
    let guard = registry()?;
    let registry = guard.as_ref().ok_or(LuminaFfiError::Transport)?;
    let hosts = registry
        .browse_vnc(Duration::from_millis(timeout_ms.max(500)))
        .map_err(|_| LuminaFfiError::Transport)?;
    Ok(hosts
        .into_iter()
        .map(|host| LuminaDiscoveredHost {
            id: host.id,
            name: host.name,
            address: host.address,
            port: host.port,
            platform: host.platform,
        })
        .collect())
}

#[uniffi::export]
pub fn mdns_discover_hosts(timeout_ms: u64) -> Result<Vec<LuminaDiscoveredHost>, LuminaFfiError> {
    let guard = registry()?;
    let registry = guard.as_ref().ok_or(LuminaFfiError::Transport)?;
    let hosts = registry
        .discover(Duration::from_millis(timeout_ms.max(500)))
        .map_err(|_| LuminaFfiError::Transport)?;
    Ok(hosts
        .into_iter()
        .map(|host| LuminaDiscoveredHost {
            id: host.id,
            name: host.name,
            address: host.address,
            port: host.port,
            platform: host.platform,
        })
        .collect())
}

#[uniffi::export]
pub fn mdns_advertise(
    host_id: String,
    name: String,
    port: u16,
    platform: String,
) -> Result<(), LuminaFfiError> {
    let guard = registry()?;
    let registry = guard.as_ref().ok_or(LuminaFfiError::Transport)?;
    registry
        .advertise(&host_id, &name, port, &platform)
        .map_err(|_| LuminaFfiError::Transport)
}

#[uniffi::export]
pub fn mdns_stop_advertising() -> Result<(), LuminaFfiError> {
    let guard = registry()?;
    if let Some(registry) = guard.as_ref() {
        registry
            .stop_advertising()
            .map_err(|_| LuminaFfiError::Transport)?;
    }
    Ok(())
}
