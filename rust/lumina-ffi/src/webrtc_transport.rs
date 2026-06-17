use std::sync::Arc;
use std::thread;

use lumina_core::control::ControlMessage;
use lumina_core::protocol::VideoPacket;
use lumina_crypto::{decrypt_video_payload, session_key_from_cert, Decryptor};
use lumina_transport::tls;
use lumina_transport::webrtc::{WebRtcConfig, WebRtcConnection};
use parking_lot::Mutex;
use tokio::runtime::Runtime;

use std::time::Instant;

#[cfg(feature = "software-decode")]
use lumina_decode::VideoDecoder;

use crate::{FrameCallback, LuminaFfiError, LuminaStreamMetrics, LuminaVideoFrame, MetricsCallback};

struct WebRtcEngineState {
    connection: Option<Arc<WebRtcConnection>>,
    runtime: Option<Arc<Runtime>>,
    decryptor: Option<Decryptor>,
}

static WEBRTC: Mutex<WebRtcEngineState> = Mutex::new(WebRtcEngineState {
    connection: None,
    runtime: None,
    decryptor: None,
});

#[uniffi::export]
pub fn webrtc_connect_viewer(
    signaling_url: String,
    session_id: String,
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
            stun_url,
        }))
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;

    let mut state = WEBRTC.lock();
    state.connection = Some(Arc::new(connection));
    state.runtime = Some(runtime);
    state.decryptor = Some(Decryptor::new(&session_key));
    Ok(())
}

#[uniffi::export]
pub fn webrtc_disconnect() {
    let mut state = WEBRTC.lock();
    state.connection = None;
    state.runtime = None;
    state.decryptor = None;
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
        let started = Instant::now();
        let mut frames = 0u64;
        let mut bytes = 0u64;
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
                if packet.encrypted {
                    if let Some(decryptor) = decryptor.as_ref() {
                        match decrypt_video_payload(decryptor, &packet.payload) {
                            Ok(plain) => {
                                packet.payload = plain;
                                packet.encrypted = false;
                            }
                            Err(_) => continue,
                        }
                    } else {
                        continue;
                    }
                }
                bytes = bytes.saturating_add(u64::try_from(packet.payload.len()).unwrap_or(u64::MAX));
                let Ok(Some(decoded)) = decoder.decode(&packet.payload, packet.timestamp_us) else {
                    continue;
                };
                frames += 1;
                frame_callback.on_frame(LuminaVideoFrame {
                    width: decoded.width,
                    height: decoded.height,
                    timestamp_us: decoded.timestamp_us,
                    data: decoded.rgba,
                    stride: decoded.width * 4,
                });
                if frames.is_multiple_of(15) {
                        let elapsed = started.elapsed().as_secs_f64().max(0.001);
                        metrics_callback.on_metrics(LuminaStreamMetrics {
                            latency_ms: 0.0,
                            fps: frames as f64 / elapsed,
                            bitrate_kbps: bytes as f64 * 8.0 / elapsed / 1000.0,
                            packet_loss: 0.0,
                            jitter_ms: 1.0,
                        });
                }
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