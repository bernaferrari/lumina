//! Viewer-side VPN tunnels belong to an explicit native QUIC session.

use crate::engine::{SessionLease, ENGINE};
use crate::errors::LuminaFfiError;
#[cfg(feature = "vpn")]
use lumina_core::control::ControlMessage;
use parking_lot::Mutex;
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;

struct ViewerVpn {
    owner: SessionLease,
    shutdown: Arc<AtomicBool>,
    task: Option<tokio::task::AbortHandle>,
}

static VPN: std::sync::LazyLock<Mutex<HashMap<u64, ViewerVpn>>> =
    std::sync::LazyLock::new(|| Mutex::new(HashMap::new()));

#[uniffi::export]
pub fn start_vpn_tunnel(config_json: String) -> Result<(), LuminaFfiError> {
    let owner = ENGINE
        .lock()
        .current_session()
        .ok_or(LuminaFfiError::NotInitialized)?;
    start_vpn_tunnel_for(&owner, config_json)
}

pub(crate) fn start_vpn_tunnel_for(
    owner: &SessionLease,
    config_json: String,
) -> Result<(), LuminaFfiError> {
    if !ENGINE.lock().owns_session(owner) {
        return Err(LuminaFfiError::NotInitialized);
    }
    #[cfg(not(feature = "vpn"))]
    {
        let _ = config_json;
        Err(LuminaFfiError::InvalidInput(
            "VPN tunneling is not compiled into this build (requires the vpn feature)".into(),
        ))
    }
    #[cfg(feature = "vpn")]
    {
        use lumina_core::control::VpnConfig;
        use lumina_transport::vpn::VpnTunnel;
        let config: VpnConfig = serde_json::from_str(&config_json).map_err(|error| {
            LuminaFfiError::InvalidInput(format!("invalid VPN config JSON: {error}"))
        })?;
        let (runtime, connection) = ENGINE
            .lock()
            .with_session(owner, |state| {
                let runtime = state
                    .runtime
                    .clone()
                    .ok_or(LuminaFfiError::NotInitialized)?;
                let connection = state
                    .quic_connection
                    .clone()
                    .ok_or(LuminaFfiError::NotInitialized)?;
                Ok::<_, LuminaFfiError>((runtime, connection))
            })
            .ok_or(LuminaFfiError::NotInitialized)??;
        let shutdown = Arc::new(AtomicBool::new(false));
        {
            let mut registry = VPN.lock();
            if registry.contains_key(&owner.generation()) {
                return Err(LuminaFfiError::AlreadyConnected);
            }
            registry.insert(
                owner.generation(),
                ViewerVpn {
                    owner: owner.clone(),
                    shutdown: Arc::clone(&shutdown),
                    task: None,
                },
            );
        }
        let mut guard = VpnStartGuard {
            owner: owner.clone(),
            shutdown: Arc::clone(&shutdown),
            armed: true,
        };
        crate::engine::dispatch_control_message_for(owner, ControlMessage::vpn_start(&config))?;
        let tunnel = VpnTunnel::create(&config, false).map_err(|error| {
            let _ = crate::engine::dispatch_control_message_for(owner, ControlMessage::vpn_stop());
            LuminaFfiError::InvalidInput(format!(
                "VPN TUN device creation failed (needs root/admin): {error}"
            ))
        })?;
        let (send, recv) = runtime
            .block_on(async {
                tokio::time::timeout(
                    std::time::Duration::from_secs(5),
                    connection.accept_bi_stream(),
                )
                .await
            })
            .map_err(|_| LuminaFfiError::ConnectionFailed)?
            .map_err(|_| LuminaFfiError::ConnectionFailed)?;
        if !ENGINE.lock().owns_session(owner) || shutdown.load(Ordering::SeqCst) {
            return Err(LuminaFfiError::NotInitialized);
        }
        let task_shutdown = Arc::clone(&shutdown);
        let task_owner = owner.clone();
        let task = runtime.spawn(async move {
            tunnel.bridge(recv, send, Arc::clone(&task_shutdown)).await;
            let mut registry = VPN.lock();
            if registry
                .get(&task_owner.generation())
                .is_some_and(|entry| Arc::ptr_eq(&entry.shutdown, &task_shutdown))
            {
                registry.remove(&task_owner.generation());
            }
        });
        let mut registry = VPN.lock();
        let Some(entry) = registry.get_mut(&owner.generation()).filter(|entry| {
            entry.owner.same_identity(owner) && Arc::ptr_eq(&entry.shutdown, &shutdown)
        }) else {
            task.abort();
            return Err(LuminaFfiError::NotInitialized);
        };
        entry.task = Some(task.abort_handle());
        guard.armed = false;
        Ok(())
    }
}

#[cfg(feature = "vpn")]
struct VpnStartGuard {
    owner: SessionLease,
    shutdown: Arc<AtomicBool>,
    armed: bool,
}
#[cfg(feature = "vpn")]
impl Drop for VpnStartGuard {
    fn drop(&mut self) {
        if !self.armed {
            return;
        }
        let mut registry = VPN.lock();
        if registry
            .get(&self.owner.generation())
            .is_some_and(|entry| Arc::ptr_eq(&entry.shutdown, &self.shutdown))
        {
            if let Some(entry) = registry.remove(&self.owner.generation()) {
                stop_entry(entry);
            }
        }
    }
}

fn stop_entry(entry: ViewerVpn) {
    entry.shutdown.store(true, Ordering::SeqCst);
    if let Some(task) = entry.task {
        task.abort();
    }
}

#[uniffi::export]
pub fn stop_vpn_tunnel() {
    let owner = ENGINE.lock().current_session();
    if let Some(owner) = owner {
        let _ = stop_vpn_tunnel_for(&owner);
    }
}

pub(crate) fn stop_vpn_tunnel_for(owner: &SessionLease) -> Result<(), LuminaFfiError> {
    if !ENGINE.lock().owns_session(owner) {
        return Err(LuminaFfiError::NotInitialized);
    }
    clear_vpn_for(owner);
    #[cfg(feature = "vpn")]
    crate::engine::dispatch_control_message_for(owner, ControlMessage::vpn_stop())?;
    Ok(())
}

pub(crate) fn clear_vpn_for(owner: &SessionLease) {
    let mut registry = VPN.lock();
    if registry
        .get(&owner.generation())
        .is_some_and(|entry| entry.owner.same_identity(owner))
    {
        if let Some(entry) = registry.remove(&owner.generation()) {
            stop_entry(entry);
        }
    }
}

pub(crate) fn clear_vpn() {
    for entry in std::mem::take(&mut *VPN.lock()).into_values() {
        stop_entry(entry);
    }
}
