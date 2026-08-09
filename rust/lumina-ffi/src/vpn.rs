//! Viewer-side VPN tunnel: creates a local TUN device, opens a QUIC bi-stream
//! bridged to the host, and forwards IP packets both ways.
//!
//! Start flow:
//! 1. send [`MSG_VPN_START`](lumina_core::control::MSG_VPN_START) so the host
//!    creates its TUN and opens a host-initiated bi-stream;
//! 2. accept that stream (host-initiated, so it never collides with the
//!    viewer-initiated SOCKS5 tunnel lane);
//! 3. create the viewer TUN device (needs root/admin);
//! 4. spawn [`lumina_transport::vpn::VpnTunnel::bridge`].
//!
use lumina_core::control::ControlMessage;

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;

use parking_lot::Mutex;

use crate::engine::{send_control_message, ENGINE};
use crate::errors::LuminaFfiError;

/// Whether a viewer VPN tunnel is currently active (and its shutdown flag).
static VPN: std::sync::LazyLock<Mutex<Option<Arc<AtomicBool>>>> =
    std::sync::LazyLock::new(|| Mutex::new(None));

/// Start a VPN tunnel with the given JSON [`VpnConfig`] (tunnel_name, mtu,
/// subnet). Requires an active session and root/admin privileges.
#[uniffi::export]
pub fn start_vpn_tunnel(config_json: String) -> Result<(), LuminaFfiError> {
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

        // Already running?
        if VPN.lock().is_some() {
            return Err(LuminaFfiError::AlreadyConnected);
        }

        let (runtime, control, connection) = {
            let state = ENGINE.lock();
            let runtime = state
                .runtime
                .clone()
                .ok_or(LuminaFfiError::NotInitialized)?;
            let control = state
                .control_stream
                .clone()
                .ok_or(LuminaFfiError::NotInitialized)?;
            let connection = state
                .quic_connection
                .clone()
                .ok_or(LuminaFfiError::NotInitialized)?;
            (runtime, control, connection)
        };

        // Ask the host to create its TUN and open the VPN bi-stream.
        send_control_message(&runtime, &control, ControlMessage::vpn_start(&config))?;

        // Create the viewer TUN device (privileged — fails cleanly otherwise).
        let tunnel = match VpnTunnel::create(&config, false) {
            Ok(t) => t,
            Err(error) => {
                tracing::warn!("viewer VPN TUN creation failed (needs root/admin): {error}");
                let _ = send_control_message(&runtime, &control, ControlMessage::vpn_stop());
                return Err(LuminaFfiError::InvalidInput(format!(
                    "VPN TUN device creation failed (needs root/admin): {error}"
                )));
            }
        };

        // Accept the host-initiated VPN bi-stream.
        let (send, recv) = runtime
            .block_on(connection.accept_bi_stream())
            .map_err(|_| LuminaFfiError::ConnectionFailed)?;

        let shutdown = Arc::new(AtomicBool::new(false));
        VPN.lock().get_or_insert_with(|| shutdown.clone());

        runtime.spawn(async move {
            tunnel.bridge(recv, send, shutdown).await;
            tracing::info!("viewer VPN forwarding loop ended");
        });

        Ok(())
    }
}

/// Stop an active VPN tunnel and notify the host to tear down its end.
#[uniffi::export]
pub fn stop_vpn_tunnel() {
    if let Some(shutdown) = VPN.lock().take() {
        shutdown.store(true, Ordering::SeqCst);
    }
    // Notify the host even if the viewer had no local TUN (e.g. start failed
    // after the host already created its device).
    if let (Some(runtime), Some(control)) = {
        let state = ENGINE.lock();
        (state.runtime.clone(), state.control_stream.clone())
    } {
        let _ = send_control_message(&runtime, &control, ControlMessage::vpn_stop());
    }
}

/// Drop the viewer VPN registry on session disconnect (the runtime is dropped,
/// aborting the forwarding task).
pub(crate) fn clear_vpn() {
    if let Some(shutdown) = VPN.lock().take() {
        shutdown.store(true, Ordering::SeqCst);
    }
}
