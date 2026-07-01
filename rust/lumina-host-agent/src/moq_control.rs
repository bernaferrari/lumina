//! QUIC control-only session while video is published over MoQT.

use std::sync::atomic::{AtomicU64, AtomicUsize};
use std::sync::Arc;

use tracing::info;

use crate::control;
use crate::power_action::DisconnectPowerAction;
use crate::stream_runtime::StreamRuntimeConfig;

/// Viewer opened only the Lumina control bidi stream (MOQ video on relay).
pub async fn stream_moq_control_only(
    connection: lumina_transport::quic::QuicConnection,
    display_index: Arc<AtomicUsize>,
    stream_config: Arc<StreamRuntimeConfig>,
    on_disconnect: DisconnectPowerAction,
    session_id: String,
    audio_rx: tokio::sync::broadcast::Receiver<lumina_encode::EncodedAudioFrame>,
    allow_power_actions: bool,
) -> lumina_core::error::Result<()> {
    let control_stream = connection.accept_control_stream().await?;
    info!(
        "MOQ control channel from {} (video on MoQT relay)",
        connection.remote_address()
    );
    control::run_control_loop(
        control_stream,
        connection,
        display_index,
        stream_config,
        on_disconnect,
        session_id,
        audio_rx,
        // MOQ control-only sessions don't enforce an idle timeout; the shared
        // clock is still required by run_control_loop and stays unused here.
        Arc::new(AtomicU64::new(0)),
        allow_power_actions,
        // VPN is not offered on MOQ control-only sessions.
        false,
    )
    .await
}