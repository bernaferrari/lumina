use std::sync::Arc;
use std::thread;

use lumina_core::control::ControlMessage;
use lumina_core::protocol::VideoPacket;
use lumina_crypto::{session_key_from_cert, Decryptor};
use lumina_transport::tls;
use lumina_transport::webrtc::{WebRtcConfig, WebRtcConnection};
use parking_lot::Mutex;
use tokio::runtime::Runtime;

#[cfg(feature = "software-decode")]
use lumina_decode::VideoDecoder;

use crate::viewer_pump;
use crate::{FrameCallback, LuminaFfiError, MetricsCallback};

#[derive(Clone, Copy, PartialEq, Eq)]
enum WebRtcRole {
    Viewer,
    Host,
}

struct WebRtcEngineState {
    connection: Option<Arc<WebRtcConnection>>,
    runtime: Option<Arc<Runtime>>,
    decryptor: Option<Decryptor>,
    role: Option<WebRtcRole>,
}

static WEBRTC: Mutex<WebRtcEngineState> = Mutex::new(WebRtcEngineState {
    connection: None,
    runtime: None,
    decryptor: None,
    role: None,
});

#[uniffi::export]
pub fn webrtc_connect_viewer(
    signaling_url: String,
    session_id: String,
    session_token: Option<String>,
    cert_path: String,
    stun_url: Option<String>,
) -> Result<(), LuminaFfiError> {
    if WEBRTC.lock().connection.is_some() {
        return Err(LuminaFfiError::AlreadyConnected);
    }

    let cert = tls::load_certificate(&std::path::PathBuf::from(&cert_path))
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let session_key = session_key_from_cert(cert.as_ref());

    let runtime = Arc::new(
        Runtime::new().map_err(|_| LuminaFfiError::ConnectionFailed)?,
    );
    let connection = runtime
        .block_on(WebRtcConnection::connect_viewer(WebRtcConfig {
            signaling_url,
            session_id,
            session_token,
            stun_url,
        }))
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;

    let mut state = WEBRTC.lock();
    state.connection = Some(Arc::new(connection));
    state.runtime = Some(runtime);
    state.decryptor = Some(Decryptor::new(&session_key));
    state.role = Some(WebRtcRole::Viewer);
    Ok(())
}

#[uniffi::export]
pub fn webrtc_connect_host(
    signaling_url: String,
    session_id: String,
    session_token: Option<String>,
    stun_url: Option<String>,
) -> Result<(), LuminaFfiError> {
    if WEBRTC.lock().connection.is_some() {
        return Err(LuminaFfiError::AlreadyConnected);
    }

    let runtime = Arc::new(
        Runtime::new().map_err(|_| LuminaFfiError::ConnectionFailed)?,
    );
    let connection = runtime
        .block_on(WebRtcConnection::connect_host(WebRtcConfig {
            signaling_url,
            session_id,
            session_token,
            stun_url,
        }))
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;

    let mut state = WEBRTC.lock();
    state.connection = Some(Arc::new(connection));
    state.runtime = Some(runtime);
    state.decryptor = None;
    state.role = Some(WebRtcRole::Host);
    Ok(())
}

pub(crate) fn host_send_video(encoded: &[u8]) -> Result<(), LuminaFfiError> {
    let state = WEBRTC.lock();
    if state.role != Some(WebRtcRole::Host) {
        return Err(LuminaFfiError::NotInitialized);
    }
    let connection = state
        .connection
        .as_ref()
        .ok_or(LuminaFfiError::NotInitialized)?;
    let runtime = state
        .runtime
        .as_ref()
        .ok_or(LuminaFfiError::NotInitialized)?;
    runtime
        .block_on(connection.send_video(encoded))
        .map_err(|_| LuminaFfiError::Transport)
}

#[uniffi::export]
pub fn webrtc_disconnect() {
    let mut state = WEBRTC.lock();
    state.connection = None;
    state.runtime = None;
    state.decryptor = None;
    state.role = None;
}

#[uniffi::export]
pub fn webrtc_is_connected() -> bool {
    WEBRTC.lock().connection.is_some()
}

#[uniffi::export]
pub fn webrtc_send_input(serialized: String) -> Result<(), LuminaFfiError> {
    let state = WEBRTC.lock();
    let connection = state
        .connection
        .as_ref()
        .ok_or(LuminaFfiError::NotInitialized)?;
    let runtime = state
        .runtime
        .as_ref()
        .ok_or(LuminaFfiError::NotInitialized)?;
    let message = ControlMessage::input(&serialized);
    let payload = message.encode();
    runtime
        .block_on(connection.send_control(&payload))
        .map_err(|_| LuminaFfiError::Transport)?;
    Ok(())
}

#[uniffi::export]
pub fn webrtc_start_frame_pump(
    frame_callback: Box<dyn FrameCallback>,
    metrics_callback: Box<dyn MetricsCallback>,
) {
    let (connection, runtime, decryptor) = {
        let state = WEBRTC.lock();
        (
            state.connection.clone(),
            state.runtime.clone(),
            state.decryptor.clone(),
        )
    };
    let Some(connection) = connection else { return };
    let Some(runtime) = runtime else { return };
    let frame_callback: Arc<dyn FrameCallback> = Arc::from(frame_callback);
    let metrics_callback: Arc<dyn MetricsCallback> = Arc::from(metrics_callback);

    #[cfg(not(feature = "software-decode"))]
    {
        let _ = (connection, runtime, decryptor, frame_callback, metrics_callback);
        tracing::warn!("webrtc_start_frame_pump requires software-decode feature");
        return;
    }

    #[cfg(feature = "software-decode")]
    thread::spawn(move || {
        let Ok(mut decoder) = VideoDecoder::try_new() else {
            tracing::error!("failed to create webrtc software decoder");
            return;
        };
        let mut pump_state = viewer_pump::DecodePumpState::new();
        runtime.block_on(async move {
            loop {
                let encoded = match connection.recv_video().await {
                    Ok(bytes) => bytes,
                    Err(_) => break,
                };
                let mut packet = match VideoPacket::decode(&encoded) {
                    Ok(packet) => packet,
                    Err(_) => continue,
                };
                viewer_pump::process_video_packet(
                    &mut packet,
                    decryptor.as_ref(),
                    &mut decoder,
                    &frame_callback,
                    Some(&metrics_callback),
                    &mut pump_state,
                    0.0,
                );
            }
        });
    });
}

#[uniffi::export]
pub fn webrtc_start_control_pump(callback: Box<dyn crate::ClipboardCallback>) {
    let (connection, runtime) = {
        let state = WEBRTC.lock();
        (state.connection.clone(), state.runtime.clone())
    };
    let Some(connection) = connection else { return };
    let Some(runtime) = runtime else { return };

    thread::spawn(move || {
        runtime.block_on(async move {
            loop {
                let payload = match connection.recv_control().await {
                    Ok(bytes) => bytes,
                    Err(_) => break,
                };
                let message = match lumina_core::control::ControlMessage::decode(&payload) {
                    Ok(message) => message,
                    Err(_) => continue,
                };
                if message.kind == lumina_core::control::MSG_CLIPBOARD {
                    if let Ok(text) = message.clipboard_text() {
                        callback.on_clipboard(text);
                    }
                }
            }
        });
    });
}