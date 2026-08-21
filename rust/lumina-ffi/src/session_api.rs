//! Session lifecycle: initialize, connect/disconnect, display enumeration.

use std::path::PathBuf;
use std::sync::Arc;

use lumina_core::capabilities::{CapabilitySet, TransportKind};
use lumina_core::control::{ControlMessage, StreamConfigPayload, MSG_DISPLAY_LIST};
use lumina_core::session::{SessionConfig, SessionState};
use lumina_crypto::{Decryptor, LABEL_VIDEO_S2C};
use lumina_transport::quic::{QuicClient, QuicConfig};
use lumina_transport::tls;
use parking_lot::Mutex;
use serde::Deserialize;

use crate::errors::LuminaFfiError;
use crate::types::LuminaDisplay;
use crate::{
    client_handshake,
    engine::{
        dispatch_control_message, send_control_message, to_lumina_display, DEFAULT_HOST, ENGINE,
    },
};

#[derive(Deserialize)]
struct CapabilityJson {
    #[serde(default)]
    host_addr: Option<String>,
    #[serde(default)]
    cert_path: Option<String>,
}

#[uniffi::export]
pub fn initialize(session_id: String, relay_endpoint: Option<String>, capabilities_json: String) {
    // `capabilities_json` must contain **Kotlin-agreed** caps (see TransportNegotiation + ConnectToHostUseCase).

    let caps: CapabilitySet = serde_json::from_str(&capabilities_json).unwrap_or_default();
    let json: CapabilityJson = serde_json::from_str(&capabilities_json).unwrap_or(CapabilityJson {
        host_addr: None,
        cert_path: None,
    });

    let mut state = ENGINE.lock();
    let _ = state.session_manager.create(SessionConfig {
        session_id: session_id.clone(),
        relay_endpoint,
        host_capabilities: caps.clone(),
        client_capabilities: caps.clone(),
    });

    state.session_id = Some(session_id);
    state.negotiated_caps = caps;
    if let Some(addr) = json.host_addr.and_then(|value| value.parse().ok()) {
        state.host_addr = Some(addr);
    }
    if let Some(cert_path) = json.cert_path {
        state.cert_path = PathBuf::from(cert_path);
    }
}

#[uniffi::export]
pub fn cert_fingerprint_from_path(cert_path: String) -> Result<String, LuminaFfiError> {
    let cert = tls::load_certificate(&PathBuf::from(cert_path))
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    Ok(lumina_crypto::cert_fingerprint_hex(cert.as_ref()))
}

#[uniffi::export]
pub fn moq_connect() -> Result<(), LuminaFfiError> {
    crate::moq_transport::connect_moq_viewer()
}

/// Set the shared E2EE credential (device password / access code) the viewer
/// will prove during the handshake. `None` => ECDHE-only.
#[uniffi::export]
pub fn set_session_credential(credential: Option<String>) {
    ENGINE.lock().viewer_credential = credential.map(String::into_bytes);
}

/// Snapshot of in-process pipeline stage timings. Not glass-to-glass.
#[uniffi::export]
pub fn pipeline_latency_snapshot_json() -> String {
    lumina_core::pipeline_latency::snapshot_json("viewer-session")
}

#[uniffi::export]
pub fn attach_present_surface(handle: u64) {
    #[cfg(feature = "software-decode")]
    {
        lumina_decode::present::set_active(handle as *mut std::ffi::c_void);
    }
    #[cfg(not(feature = "software-decode"))]
    {
        let _ = handle;
    }
}

#[uniffi::export]
pub fn detach_present_surface() {
    #[cfg(feature = "software-decode")]
    {
        lumina_decode::present::clear_active();
    }
}

#[uniffi::export]
pub fn create_present_view() -> u64 {
    #[cfg(feature = "software-decode")]
    {
        lumina_decode::present::create() as u64
    }
    #[cfg(not(feature = "software-decode"))]
    {
        0
    }
}

#[uniffi::export]
pub fn destroy_present_view(handle: u64) {
    #[cfg(feature = "software-decode")]
    {
        lumina_decode::present::destroy(handle as *mut std::ffi::c_void);
    }
    #[cfg(not(feature = "software-decode"))]
    {
        let _ = handle;
    }
}

#[uniffi::export]
pub fn attach_present_view_to_parent(view: u64, parent: u64) -> bool {
    #[cfg(feature = "software-decode")]
    {
        lumina_decode::present::attach_to_parent(
            view as *mut std::ffi::c_void,
            parent as *mut std::ffi::c_void,
        )
    }
    #[cfg(not(feature = "software-decode"))]
    {
        let _ = (view, parent);
        false
    }
}

#[uniffi::export]
pub fn connect() -> Result<(), LuminaFfiError> {
    let (session_id, host_addr, cert_path, negotiated_caps) = {
        let state = ENGINE.lock();
        if state.connected {
            return Err(LuminaFfiError::AlreadyConnected);
        }
        let session_id = state
            .session_id
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let host_addr = state.host_addr.unwrap_or(DEFAULT_HOST);
        (
            session_id,
            host_addr,
            state.cert_path.clone(),
            state.negotiated_caps.clone(),
        )
    };

    if negotiated_caps.transport == TransportKind::Moq {
        return crate::moq_transport::connect_moq_viewer();
    }

    let cert = tls::load_certificate(&cert_path).map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let runtime =
        Arc::new(tokio::runtime::Runtime::new().map_err(|_| LuminaFfiError::ConnectionFailed)?);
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
    let mut control_stream = runtime
        .block_on(connection.accept_control_stream())
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;

    // Authenticated E2EE handshake. The host refuses control if this viewer
    // cannot prove it knows the credential; on success the control stream is
    // switched to AEAD-protected records and a per-session video key is derived.
    let credential = ENGINE.lock().viewer_credential.clone().unwrap_or_default();
    let video_key = runtime
        .block_on(client_handshake(&mut control_stream, &credential))?
        .key(LABEL_VIDEO_S2C);
    let stream_config = StreamConfigPayload {
        max_width: negotiated_caps.max_width,
        max_height: negotiated_caps.max_height,
        bitrate_kbps: negotiated_caps.bitrate_kbps,
        max_fps: negotiated_caps.max_fps,
        color_space: negotiated_caps.color_space,
    };
    runtime
        .block_on(async {
            control_stream
                .send_message(&ControlMessage::stream_config(&stream_config))
                .await
        })
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;

    let displays = runtime
        .block_on(async {
            let message = control_stream.recv_message().await.ok()?;
            if message.kind == MSG_DISPLAY_LIST {
                message.parse_display_list().ok()
            } else {
                None
            }
        })
        .unwrap_or_default()
        .iter()
        .map(to_lumina_display)
        .collect::<Vec<_>>();
    let (control_sender, control_receiver) = control_stream.into_split();
    let control = Arc::new(Mutex::new(control_sender));

    // Publish the complete connected state atomically, then release the global
    // engine lock before starting any worker that may read it. `ENGINE` uses a
    // non-reentrant mutex: starting the RTT poller while this guard was alive
    // used to re-lock it synchronously and hang every direct QUIC connection.
    let rtt_poller_alive = {
        let mut state = ENGINE.lock();
        state
            .session_manager
            .set_state(&session_id, SessionState::Connected)
            .map_err(|_| LuminaFfiError::ConnectionFailed)?;
        state.runtime = Some(runtime);
        state.video_stream = Some(video_stream);
        state.control_stream = Some(control);
        state.control_receiver = Some(control_receiver);
        state.quic_connection = Some(quic_connection);
        state.displays = displays;
        state.latency_ms = latency_ms;
        state.decryptor = Some(Arc::new(Mutex::new(Decryptor::new(&video_key))));
        state.connected = true;
        state.rtt_poller_alive.clone()
    };
    crate::pumps::spawn_quic_rtt_poller(rtt_poller_alive);
    Ok(())
}

#[uniffi::export]
pub fn disconnect() -> Result<(), LuminaFfiError> {
    crate::moq_transport::clear_moq_flag();
    let mut state = ENGINE.lock();
    if let Some(id) = state.session_id.clone() {
        let _ = state
            .session_manager
            .set_state(&id, SessionState::Disconnected);
    }
    state.connected = false;
    state.video_stream = None;
    state.control_stream = None;
    state.control_receiver = None;
    state.pending_display_response = None;
    state.pending_directory_response = None;
    state.quic_connection = None;
    crate::tunnel::clear_all_tunnels();
    crate::vpn::clear_vpn();
    state.runtime = None;
    state.displays.clear();
    state.decryptor = None;
    Ok(())
}

#[uniffi::export]
pub fn get_displays() -> Vec<LuminaDisplay> {
    #[cfg(feature = "webrtc")]
    if crate::webrtc_transport::is_connected() {
        return crate::webrtc_transport::get_displays();
    }
    ENGINE.lock().displays.clone()
}

#[uniffi::export]
pub fn fetch_displays() -> Result<Vec<LuminaDisplay>, LuminaFfiError> {
    #[cfg(feature = "webrtc")]
    if crate::webrtc_transport::is_connected() {
        return crate::webrtc_transport::fetch_displays();
    }
    let (runtime, control, response) = {
        let mut state = ENGINE.lock();
        let runtime = state
            .runtime
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let control = state
            .control_stream
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let (sender, response) = std::sync::mpsc::channel();
        state.pending_display_response = Some(sender);
        (runtime, control, response)
    };

    if let Err(error) = send_control_message(&runtime, &control, ControlMessage::list_displays()) {
        ENGINE.lock().pending_display_response = None;
        return Err(error);
    }
    let displays = response
        .recv_timeout(std::time::Duration::from_secs(3))
        .map_err(|_| {
            ENGINE.lock().pending_display_response = None;
            LuminaFfiError::Transport
        })?;
    let converted = displays.iter().map(to_lumina_display).collect::<Vec<_>>();
    ENGINE.lock().displays = converted.clone();
    Ok(converted)
}

#[uniffi::export]
pub fn select_display(index: u32) -> Result<(), LuminaFfiError> {
    let display_index = usize::try_from(index).map_err(|_| LuminaFfiError::Transport)?;
    dispatch_control_message(ControlMessage::select_display(display_index))
}
