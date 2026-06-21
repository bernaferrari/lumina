//! MOQ-labeled viewer path — Lumina QUIC wire; moq-lite catalog planned in lumina-moq.

use std::sync::Arc;

use lumina_core::capabilities::TransportKind;
use lumina_core::control::{ControlMessage, StreamConfigPayload, MSG_DISPLAY_LIST};
use lumina_core::session::SessionState;
use lumina_crypto::{session_key_from_cert, Decryptor};
use lumina_transport::quic::{QuicClient, QuicConfig};
use lumina_transport::tls;
use parking_lot::Mutex;

use crate::{spawn_quic_rtt_poller, to_lumina_display, LuminaDisplay, LuminaFfiError, ENGINE};

pub(crate) fn is_moq_active() -> bool {
    ENGINE.lock().moq_active
}

pub(crate) fn clear_moq_flag() {
    ENGINE.lock().moq_active = false;
}

/// Viewer connect when negotiated transport is MOQ.
pub fn connect_moq_viewer() -> Result<(), LuminaFfiError> {
    let (session_id, host_addr, cert_path, negotiated_caps) = {
        let state = ENGINE.lock();
        if state.connected {
            return Err(LuminaFfiError::AlreadyConnected);
        }
        let negotiated = state.negotiated_caps.clone();
        if negotiated.transport != TransportKind::Moq {
            return Err(LuminaFfiError::Transport);
        }
        let session_id = state
            .session_id
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let host_addr = state.host_addr.ok_or(LuminaFfiError::NotInitialized)?;
        (
            session_id,
            host_addr,
            state.cert_path.clone(),
            negotiated,
        )
    };

    let cert = tls::load_certificate(&cert_path).map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let runtime = Arc::new(
        tokio::runtime::Runtime::new().map_err(|_| LuminaFfiError::ConnectionFailed)?,
    );
    let client = QuicClient::with_trusted_cert(QuicConfig::default(), &cert)
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let connection = runtime
        .block_on(client.connect(host_addr))
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let latency_ms = connection.rtt_ms();
    let quic_connection = connection.clone();

    let video_stream = runtime
        .block_on(connection.accept_video_stream())
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let control_stream = runtime
        .block_on(connection.accept_control_stream())
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let control = Arc::new(Mutex::new(control_stream));

    let stream_config = StreamConfigPayload {
        max_width: negotiated_caps.max_width,
        max_height: negotiated_caps.max_height,
        bitrate_kbps: negotiated_caps.bitrate_kbps,
        max_fps: negotiated_caps.max_fps,
        color_space: negotiated_caps.color_space.clone(),
    };
    runtime
        .block_on(async {
            control
                .lock()
                .send_message(&ControlMessage::stream_config(&stream_config))
                .await
        })
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;

    let displays = runtime
        .block_on(async {
            let message = control.lock().recv_message().await.ok()?;
            if message.kind == MSG_DISPLAY_LIST {
                message.parse_display_list().ok()
            } else {
                None
            }
        })
        .unwrap_or_default()
        .iter()
        .map(to_lumina_display)
        .collect::<Vec<LuminaDisplay>>();

    let mut state = ENGINE.lock();
    state
        .session_manager
        .set_state(&session_id, SessionState::Connected)
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    state.runtime = Some(runtime);
    state.video_stream = Some(video_stream);
    state.control_stream = Some(control);
    state.quic_connection = Some(quic_connection);
    state.displays = displays;
    state.latency_ms = latency_ms;
    spawn_quic_rtt_poller();
    state.decryptor = if negotiated_caps.e2ee {
        tls::load_certificate(&cert_path)
            .ok()
            .map(|c| Decryptor::new(&session_key_from_cert(c.as_ref())))
    } else {
        None
    };
    state.moq_active = true;
    state.connected = true;
    tracing::info!("MOQ viewer connected to {host_addr}");
    Ok(())
}