//! Host-side VPN tunnel orchestration.
//!
//! When a viewer sends [`MSG_VPN_START`](lumina_core::control::MSG_VPN_START),
//! the control loop calls [`start_vpn`], which:
//! 1. creates a TUN device on the negotiated subnet (requires root/admin),
//! 2. opens a host-initiated QUIC bi-stream, and
//! 3. spawns a bidirectional packet-forwarding loop bridging the TUN to the
//!    stream ([`lumina_transport::vpn::VpnTunnel::bridge`]).
//!
//! The viewer accepts that same stream and runs the bridge in reverse, so IP
//! packets flow TUN → QUIC → TUN in both directions.
//!
//! [`VpnHandle::stop`] tears the tunnel down: it raises the shutdown flag (which
//! the bridge polls) and aborts the forwarding task. Aborting drops the TUN
//! device, which removes the virtual interface.
//!
//! Without the `vpn` cargo feature every type here is a no-op stub so the host
//! agent still compiles and merely refuses VPN requests with a clear message.

#[cfg(any(feature = "vpn", not(test)))]
use lumina_core::control::VpnConfig;
#[cfg(feature = "vpn")]
use lumina_transport::quic::QuicConnection;
#[cfg(feature = "vpn")]
use lumina_transport::vpn::VpnTunnel;
#[cfg(feature = "vpn")]
use tracing::{info, warn};

/// Handle to a running VPN forwarding task. Drop is *not* enough — call
/// [`stop`](Self::stop) to tear the tunnel down.
#[cfg(feature = "vpn")]
pub struct VpnHandle {
    shutdown: Arc<AtomicBool>,
    task: tokio::task::JoinHandle<()>,
}

/// Zero-sized stub when the `vpn` feature is disabled.
#[cfg(not(feature = "vpn"))]
pub struct VpnHandle;

#[cfg(feature = "vpn")]
impl VpnHandle {
    /// Tear down the tunnel: signal shutdown and abort the forwarding task.
    /// Aborting drops the TUN device, which removes the virtual interface.
    pub fn stop(self) {
        self.shutdown.store(true, Ordering::SeqCst);
        self.task.abort();
    }
}

#[cfg(not(feature = "vpn"))]
impl VpnHandle {
    pub fn stop(self) {}
}

#[cfg(feature = "vpn")]
use std::sync::Arc;
#[cfg(feature = "vpn")]
use std::sync::atomic::{AtomicBool, Ordering};

/// Create the TUN device, open a host-initiated QUIC bi-stream, and spawn the
/// forwarding loop. Returns `None` (after logging) if the TUN device cannot be
/// created — typically because the process lacks the required privileges.
///
/// Runs on the host side; the viewer mirrors this with a viewer-side
/// `accept_bi_stream`.
#[cfg(feature = "vpn")]
pub async fn start_vpn(
    connection: QuicConnection,
    config: VpnConfig,
    session_id: &str,
) -> Option<VpnHandle> {
    let tunnel = match VpnTunnel::create(&config, true) {
        Ok(tunnel) => tunnel,
        Err(error) => {
            warn!("VPN tunnel for {session_id} could not be created (needs root/admin): {error}");
            return None;
        }
    };
    info!(
        "VPN TUN device created for {session_id} on subnet {} (mtu {})",
        config.subnet, config.mtu
    );

    // Host-initiated stream: the viewer `accept_bi_stream`s this end. Using a
    // host-initiated (server) stream keeps it off the viewer-initiated lane that
    // the SOCKS5 tunnel acceptor drains.
    let (send, recv) = match connection.open_bi_stream().await {
        Ok(pair) => pair,
        Err(error) => {
            warn!("VPN bi-stream open for {session_id} failed: {error}");
            return None;
        }
    };

    let shutdown = Arc::new(AtomicBool::new(false));
    let shutdown_clone = shutdown.clone();
    let session_id_owned = session_id.to_owned();
    let task = tokio::spawn(async move {
        tunnel.bridge(recv, send, shutdown_clone).await;
        info!("VPN forwarding loop ended for {session_id_owned}");
    });

    Some(VpnHandle { shutdown, task })
}

/// Stub when the `vpn` feature is disabled — always refuses.
#[cfg(all(not(feature = "vpn"), not(test)))]
#[allow(dead_code)]
pub async fn start_vpn(
    _connection: lumina_transport::quic::QuicConnection,
    _config: VpnConfig,
    _session_id: &str,
) -> Option<VpnHandle> {
    None
}
