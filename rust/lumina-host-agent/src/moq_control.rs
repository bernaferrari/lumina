//! QUIC control-only session while video is published over MoQT.

use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::Duration;

use tracing::{info, warn};

use crate::audit;
use crate::control;
use crate::power_action::DisconnectPowerAction;
use crate::stream_runtime::StreamRuntimeConfig;
use crate::{check_session_timeouts, now_millis};

pub struct MoqControlSession {
    pub display_index: Arc<AtomicUsize>,
    pub stream_config: Arc<StreamRuntimeConfig>,
    pub on_disconnect: DisconnectPowerAction,
    pub session_id: String,
    pub audio_rx: tokio::sync::broadcast::Receiver<lumina_encode::EncodedAudioFrame>,
    pub max_session_millis: Option<u64>,
    pub idle_timeout_millis: Option<u64>,
    pub allow_power_actions: bool,
    pub permissions: control::HostPermissions,
}

/// Viewer opened only the Lumina control bidi stream (MOQ video on relay).
pub async fn stream_moq_control_only(
    connection: lumina_transport::quic::QuicConnection,
    session: MoqControlSession,
) -> lumina_core::error::Result<()> {
    let MoqControlSession {
        display_index,
        stream_config,
        on_disconnect,
        session_id,
        audio_rx,
        max_session_millis,
        idle_timeout_millis,
        allow_power_actions,
        permissions,
    } = session;
    let control_stream = connection.accept_control_stream().await?;
    info!(
        "MOQ control channel from {} (video on MoQT relay)",
        connection.remote_address()
    );

    let session_start_millis = now_millis();
    // Shared with the control loop: every injected input refreshes this so the
    // idle-timeout policy measures real viewer activity, not wall-clock alone.
    let last_input = Arc::new(AtomicU64::new(session_start_millis));
    let control_last_input = last_input.clone();
    let control_session_id = session_id.clone();

    let control_fut = control::run_control_loop(
        control_stream,
        connection,
        display_index,
        stream_config,
        on_disconnect,
        control_session_id,
        audio_rx,
        control_last_input,
        allow_power_actions,
        // VPN is not offered on MOQ control-only sessions.
        false,
        permissions,
    );
    tokio::pin!(control_fut);

    // Same 1s timeout ticker as stream_to_client: poll max-session / idle clocks
    // so MOQ control-only sessions cannot outlive the host policy.
    let enforce_timeouts = max_session_millis.is_some() || idle_timeout_millis.is_some();
    let mut timeout_ticker = tokio::time::interval(Duration::from_secs(1));
    timeout_ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    // The first tick fires immediately; consume it so a fresh session is not
    // evaluated against the clocks before control has started.
    timeout_ticker.tick().await;

    loop {
        if enforce_timeouts {
            if let Some(reason) = check_session_timeouts(
                session_start_millis,
                last_input.load(Ordering::Relaxed),
                max_session_millis,
                idle_timeout_millis,
            ) {
                warn!("disconnecting {session_id}: {reason}");
                audit::record_session_timeout(&session_id, reason);
                break;
            }
        }

        tokio::select! {
            result = &mut control_fut => return result,
            _ = timeout_ticker.tick(), if enforce_timeouts => continue,
        }
    }

    Ok(())
}
