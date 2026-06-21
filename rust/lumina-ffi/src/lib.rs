#![allow(clippy::await_holding_lock)]

use std::collections::HashMap;
use std::fs::{self, File};
use std::io::Read;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::thread;
use std::time::Duration;

use lumina_core::capabilities::{CapabilitySet, TransportKind};
mod audio;
mod discovery;
mod file_channel;
mod host;
mod rdp;
mod rdp_sftp;
mod vnc;
mod vnc_sftp;
mod moq_transport;
// Transport connect paths: `moq_transport`, `webrtc_transport`, QUIC in `connect()` below.
// See plans/transport-architecture.md.
mod viewer_pump;
#[cfg(feature = "webrtc")]
mod webrtc_transport;

#[cfg(not(feature = "webrtc"))]
#[uniffi::export]
fn webrtc_connect_host(
    _signaling_url: String,
    _session_id: String,
    _session_token: Option<String>,
    _stun_url: Option<String>,
) -> Result<(), LuminaFfiError> {
    Err(LuminaFfiError::Transport)
}

#[cfg(not(feature = "webrtc"))]
#[uniffi::export]
fn webrtc_connect_viewer(
    _signaling_url: String,
    _session_id: String,
    _session_token: Option<String>,
    _cert_path: String,
    _stun_url: Option<String>,
) -> Result<(), LuminaFfiError> {
    Err(LuminaFfiError::Transport)
}

#[cfg(not(feature = "webrtc"))]
#[uniffi::export]
fn webrtc_disconnect() {}

#[cfg(not(feature = "webrtc"))]
#[uniffi::export]
fn webrtc_is_connected() -> bool {
    false
}

#[cfg(not(feature = "webrtc"))]
#[uniffi::export]
fn webrtc_send_input(_serialized: String) -> Result<(), LuminaFfiError> {
    Err(LuminaFfiError::Transport)
}

#[cfg(not(feature = "webrtc"))]
#[uniffi::export]
fn webrtc_start_frame_pump(
    _frame_callback: Box<dyn FrameCallback>,
    _metrics_callback: Box<dyn MetricsCallback>,
) {
}

#[cfg(not(feature = "webrtc"))]
#[uniffi::export]
fn webrtc_start_encoded_frame_pump(
    _callback: Box<dyn EncodedPacketCallback>,
    _metrics_callback: Box<dyn MetricsCallback>,
) {
}

#[cfg(not(feature = "webrtc"))]
#[uniffi::export]
fn webrtc_start_control_pump(
    _clipboard_callback: Box<dyn ClipboardCallback>,
    _file_callback: Box<dyn FileTransferCallback>,
    _collab_callback: Box<dyn CollabCallback>,
    _audio_callback: Box<dyn AudioCallback>,
) {}

use lumina_core::control::{
    AudioFramePayload, CollabCursorPayload, ControlMessage, DisplayInfo,
    FileStartPayload, StreamConfigPayload, ViewerVideoPayload, FILE_CHUNK_SIZE, MSG_AUDIO_FRAME,
    MSG_CLIPBOARD, MSG_COLLAB_CURSOR, MSG_COLLAB_PARTICIPANT, MSG_DISPLAY_LIST,
    MSG_FILE_ACK, MSG_FILE_CHUNK, MSG_FILE_START, MSG_VIEWER_VIDEO,
};
use lumina_core::file_browser::DirListPayload;
use lumina_core::file_transfer::{
    finish_transfer, register_incoming_transfer, set_incoming_directory as configure_incoming_directory,
    transfer_total_bytes, write_incoming_chunk,
};
use lumina_core::session::{SessionConfig, SessionManager, SessionState};
#[cfg(any(feature = "software-decode", feature = "mobile-vpx-decode"))]
use lumina_decode::VideoDecoder;
#[cfg(feature = "mobile-vpx-decode")]
use lumina_core::capabilities::VideoCodec;
use lumina_crypto::{session_key_from_cert, Decryptor};
use lumina_transport::quic::{ControlStream, QuicClient, QuicConfig, VideoStream};
use lumina_transport::tls;
use parking_lot::Mutex;
use serde::Deserialize;

uniffi::setup_scaffolding!();

const DEFAULT_HOST: SocketAddr =
    SocketAddr::new(IpAddr::V4(Ipv4Addr::new(127, 0, 0, 1)), 4433);

#[derive(uniffi::Record, Clone)]
pub struct LuminaVideoFrame {
    pub width: u32,
    pub height: u32,
    pub timestamp_us: u64,
    pub data: Vec<u8>,
    pub stride: u32,
}

#[derive(uniffi::Record, Clone)]
pub struct LuminaEncodedPacket {
    pub width: u32,
    pub height: u32,
    pub timestamp_us: u64,
    pub keyframe: bool,
    pub payload: Vec<u8>,
}

#[cfg(feature = "mobile-vpx-decode")]
struct MobileVpxDecoder(VideoDecoder);

#[cfg(feature = "mobile-vpx-decode")]
// libvpx contexts are raw pointers; all access is serialized by the mutex.
unsafe impl Send for MobileVpxDecoder {}

#[cfg(feature = "mobile-vpx-decode")]
static MOBILE_VPX_DECODER: std::sync::LazyLock<Mutex<Option<MobileVpxDecoder>>> =
    std::sync::LazyLock::new(|| Mutex::new(None));

#[cfg(feature = "mobile-vpx-decode")]
#[uniffi::export]
pub fn decode_vpx_frame(
    codec: String,
    payload: Vec<u8>,
    timestamp_us: u64,
) -> Option<LuminaVideoFrame> {
    let video_codec = match codec.to_ascii_uppercase().as_str() {
        "VP8" => VideoCodec::Vp8,
        "VP9" => VideoCodec::Vp9,
        _ => return None,
    };

    let mut guard = MOBILE_VPX_DECODER.lock();
    if guard.as_ref().map(|slot| slot.0.codec()) != Some(video_codec) {
        let Ok(decoder) = VideoDecoder::try_new(video_codec) else {
            return None;
        };
        *guard = Some(MobileVpxDecoder(decoder));
    }
    let decoder = &mut guard.as_mut().expect("decoder slot").0;

    let decoded = decoder
        .decode_packet(&payload, timestamp_us)
        .ok()??;
    let stride = decoded.width.checked_mul(4)?;
    Some(LuminaVideoFrame {
        width: decoded.width,
        height: decoded.height,
        timestamp_us: decoded.timestamp_us,
        data: decoded.rgba,
        stride,
    })
}

#[cfg(feature = "mobile-vpx-decode")]
#[uniffi::export]
pub fn release_vpx_decoder() {
    *MOBILE_VPX_DECODER.lock() = None;
}

#[derive(uniffi::Record, Clone)]
pub struct LuminaStreamMetrics {
    pub latency_ms: f64,
    pub fps: f64,
    pub bitrate_kbps: f64,
    pub packet_loss: f64,
    pub jitter_ms: f64,
}

#[derive(uniffi::Record, Clone)]
pub struct LuminaDisplay {
    pub index: u32,
    pub width: u32,
    pub height: u32,
    pub name: String,
    pub primary: bool,
}

#[derive(uniffi::Record, Clone)]
pub struct LuminaRemoteDirShortcut {
    pub id: String,
    pub label: String,
    pub path: String,
}

#[derive(uniffi::Record, Clone)]
pub struct LuminaRemoteDirEntry {
    pub name: String,
    pub path: String,
    pub is_dir: bool,
    pub size_bytes: u64,
}

#[derive(uniffi::Record, Clone)]
pub struct LuminaRemoteDirListing {
    pub current_path: String,
    pub parent_path: Option<String>,
    pub entries: Vec<LuminaRemoteDirEntry>,
    pub shortcuts: Vec<LuminaRemoteDirShortcut>,
    pub error: Option<String>,
}

fn to_remote_listing(payload: DirListPayload) -> LuminaRemoteDirListing {
    LuminaRemoteDirListing {
        current_path: payload.current_path,
        parent_path: payload.parent_path,
        entries: payload
            .entries
            .into_iter()
            .map(|entry| LuminaRemoteDirEntry {
                name: entry.name,
                path: entry.path,
                is_dir: entry.is_dir,
                size_bytes: entry.size_bytes,
            })
            .collect(),
        shortcuts: payload
            .shortcuts
            .into_iter()
            .map(|shortcut| LuminaRemoteDirShortcut {
                id: shortcut.id,
                label: shortcut.label,
                path: shortcut.path,
            })
            .collect(),
        error: payload.error,
    }
}

#[derive(uniffi::Error, Debug)]
pub enum LuminaFfiError {
    NotInitialized,
    AlreadyConnected,
    ConnectionFailed,
    Transport,
    FileTransfer,
}

impl std::fmt::Display for LuminaFfiError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::NotInitialized => write!(f, "engine not initialized"),
            Self::AlreadyConnected => write!(f, "already connected"),
            Self::ConnectionFailed => write!(f, "connection failed"),
            Self::Transport => write!(f, "transport error"),
            Self::FileTransfer => write!(f, "file transfer failed"),
        }
    }
}

#[uniffi::export(callback_interface)]
pub trait FrameCallback: Send + Sync {
    fn on_frame(&self, frame: LuminaVideoFrame);
}

#[uniffi::export(callback_interface)]
pub trait EncodedPacketCallback: Send + Sync {
    fn on_packet(&self, packet: LuminaEncodedPacket);
}

#[uniffi::export(callback_interface)]
pub trait MetricsCallback: Send + Sync {
    fn on_metrics(&self, metrics: LuminaStreamMetrics);
}

#[uniffi::export(callback_interface)]
pub trait ClipboardCallback: Send + Sync {
    fn on_clipboard(&self, text: String);
    fn on_clipboard_image(&self, mime_type: String, data: Vec<u8>);
}

#[uniffi::export(callback_interface)]
pub trait FileTransferCallback: Send + Sync {
    fn on_progress(&self, transfer_id: String, bytes_transferred: u64, total_bytes: u64);
}

#[uniffi::export(callback_interface)]
pub trait CollabCallback: Send + Sync {
    fn on_cursor(
        &self,
        participant_id: String,
        name: String,
        x: f32,
        y: f32,
        active: bool,
    );
    fn on_participant(&self, participant_id: String, name: String, joined: bool);
}

#[uniffi::export(callback_interface)]
pub trait AudioCallback: Send + Sync {
    fn on_audio_frame(
        &self,
        timestamp_us: u64,
        sample_rate: u32,
        channels: u8,
        samples: Vec<u8>,
    );
}

struct EngineState {
    session_manager: SessionManager,
    session_id: Option<String>,
    host_addr: Option<SocketAddr>,
    cert_path: PathBuf,
    connected: bool,
    runtime: Option<Arc<tokio::runtime::Runtime>>,
    video_stream: Option<VideoStream>,
    control_stream: Option<Arc<Mutex<ControlStream>>>,
    quic_connection: Option<lumina_transport::quic::QuicConnection>,
    displays: Vec<LuminaDisplay>,
    latency_ms: f64,
    frame_callback: Option<Arc<dyn FrameCallback>>,
    metrics_callback: Option<Arc<dyn MetricsCallback>>,
    clipboard_callback: Option<Arc<dyn ClipboardCallback>>,
    file_callback: Option<Arc<dyn FileTransferCallback>>,
    collab_callback: Option<Arc<dyn CollabCallback>>,
    audio_callback: Option<Arc<dyn AudioCallback>>,
    audio_enabled: bool,
    next_transfer_id: u64,
    upload_totals: HashMap<String, u64>,
    negotiated_caps: CapabilitySet,
    moq_active: bool,
    moq_packet_rx: Option<Arc<Mutex<tokio::sync::mpsc::Receiver<lumina_core::protocol::VideoPacket>>>>,
    decryptor: Option<Decryptor>,
}

impl Default for EngineState {
    fn default() -> Self {
        Self {
            session_manager: SessionManager::new(),
            session_id: None,
            host_addr: None,
            cert_path: PathBuf::from("config/host-cert.der"),
            connected: false,
            runtime: None,
            video_stream: None,
            control_stream: None,
            quic_connection: None,
            displays: Vec::new(),
            latency_ms: 0.0,
            frame_callback: None,
            metrics_callback: None,
            clipboard_callback: None,
            file_callback: None,
            collab_callback: None,
            audio_callback: None,
            audio_enabled: false,
            next_transfer_id: 1,
            upload_totals: HashMap::new(),
            negotiated_caps: CapabilitySet::default(),
            moq_packet_rx: None,
            moq_active: false,
            decryptor: None,
        }
    }
}

#[uniffi::export]
pub fn set_incoming_directory(path: String) {
    if let Err(error) = configure_incoming_directory(PathBuf::from(path)) {
        tracing::warn!("failed to set incoming directory: {error}");
    }
}

pub(crate) static ENGINE: std::sync::LazyLock<Mutex<EngineState>> =
    std::sync::LazyLock::new(|| Mutex::new(EngineState::default()));

#[derive(Deserialize)]
struct CapabilityJson {
    #[serde(default)]
    host_addr: Option<String>,
    #[serde(default)]
    cert_path: Option<String>,
}

pub(crate) fn to_lumina_display(info: &DisplayInfo) -> LuminaDisplay {
    LuminaDisplay {
        index: u32::try_from(info.index).unwrap_or(u32::MAX),
        width: info.width,
        height: info.height,
        name: info.name.clone(),
        primary: info.primary,
    }
}

pub(crate) fn send_control_message(
    runtime: &Arc<tokio::runtime::Runtime>,
    control: &Arc<Mutex<ControlStream>>,
    message: ControlMessage,
) -> Result<(), LuminaFfiError> {
    runtime.block_on(async {
        control
            .lock()
            .send_message(&message)
            .await
            .map_err(|_| LuminaFfiError::Transport)
    })
}

fn dispatch_control_message(message: ControlMessage) -> Result<(), LuminaFfiError> {
    #[cfg(feature = "webrtc")]
    if webrtc_transport::is_connected() {
        return webrtc_transport::send_control(message);
    }
    let (runtime, control) = {
        let state = ENGINE.lock();
        let runtime = state
            .runtime
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let control = state
            .control_stream
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        (runtime, control)
    };
    send_control_message(&runtime, &control, message)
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
    moq_transport::connect_moq_viewer()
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
        return moq_transport::connect_moq_viewer();
    }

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
        .collect::<Vec<_>>();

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
            .map(|cert| Decryptor::new(&session_key_from_cert(cert.as_ref())))
    } else {
        None
    };
    state.connected = true;
    Ok(())
}

#[uniffi::export]
pub fn disconnect() -> Result<(), LuminaFfiError> {
    moq_transport::clear_moq_flag();
    let mut state = ENGINE.lock();
    if let Some(id) = state.session_id.clone() {
        let _ = state.session_manager.set_state(&id, SessionState::Disconnected);
    }
    state.connected = false;
    state.video_stream = None;
    state.control_stream = None;
    state.quic_connection = None;
    state.runtime = None;
    state.displays.clear();
    state.decryptor = None;
    Ok(())
}

#[uniffi::export]
pub fn get_displays() -> Vec<LuminaDisplay> {
    #[cfg(feature = "webrtc")]
    if webrtc_transport::is_connected() {
        return webrtc_transport::get_displays();
    }
    ENGINE.lock().displays.clone()
}

#[uniffi::export]
pub fn fetch_displays() -> Result<Vec<LuminaDisplay>, LuminaFfiError> {
    #[cfg(feature = "webrtc")]
    if webrtc_transport::is_connected() {
        return webrtc_transport::fetch_displays();
    }
    let (runtime, control) = {
        let state = ENGINE.lock();
        let runtime = state
            .runtime
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let control = state
            .control_stream
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        (runtime, control)
    };

    send_control_message(&runtime, &control, ControlMessage::list_displays())?;
    let displays = runtime
        .block_on(async {
            let message = control
                .lock()
                .recv_message()
                .await
                .map_err(|_| LuminaFfiError::Transport)?;
            message.parse_display_list().map_err(|_| LuminaFfiError::Transport)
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

/// Send Unicode text to the remote host (virtual keyboard / IME).
#[uniffi::export]
pub fn send_text_input(text: String) -> Result<(), LuminaFfiError> {
    let payload = serde_json::json!({ "type": "text", "text": text }).to_string();
    send_input(payload)
}

#[uniffi::export]
pub fn send_input(serialized: String) -> Result<(), LuminaFfiError> {
    dispatch_control_message(ControlMessage::input(&serialized))
}

#[uniffi::export]
pub fn send_curtain(enabled: bool) -> Result<(), LuminaFfiError> {
    dispatch_control_message(ControlMessage::curtain(enabled))
}

#[uniffi::export]
pub fn send_stream_config(
    max_width: u32,
    max_height: u32,
    bitrate_kbps: u32,
    max_fps: u32,
    color_space: String,
) -> Result<(), LuminaFfiError> {
    dispatch_control_message(ControlMessage::stream_config(&StreamConfigPayload {
        max_width,
        max_height,
        bitrate_kbps,
        max_fps,
        color_space,
    }))
}

#[uniffi::export]
pub fn send_clipboard(text: String) -> Result<(), LuminaFfiError> {
    dispatch_control_message(ControlMessage::clipboard(text))
}

#[uniffi::export]
pub fn send_clipboard_payload(
    text: Option<String>,
    mime_type: Option<String>,
    image_data: Option<Vec<u8>>,
) -> Result<(), LuminaFfiError> {
    let payload = build_clipboard_payload(text, mime_type, image_data)?;
    dispatch_control_message(ControlMessage::clipboard_payload(&payload))
}

fn build_clipboard_payload(
    text: Option<String>,
    mime_type: Option<String>,
    image_data: Option<Vec<u8>>,
) -> Result<lumina_core::control::ClipboardPayload, LuminaFfiError> {
    use lumina_core::control::ClipboardPayload;

    let trimmed_text = text.unwrap_or_default().trim().to_owned();
    let image_bytes = image_data.filter(|bytes| !bytes.is_empty());
    let mime = mime_type.filter(|value| !value.is_empty());

    if let Some(bytes) = image_bytes.as_deref() {
        if let Some(payload) = ClipboardPayload::image(mime.unwrap_or_else(|| "image/png".into()), bytes) {
            if trimmed_text.is_empty() {
                return Ok(payload);
            }
            return Ok(ClipboardPayload {
                text: trimmed_text,
                mime_type: payload.mime_type,
                image_base64: payload.image_base64,
            });
        }
        return Err(LuminaFfiError::Transport);
    }

    if trimmed_text.is_empty() {
        return Err(LuminaFfiError::Transport);
    }

    Ok(ClipboardPayload::text_only(trimmed_text))
}

pub(crate) fn dispatch_clipboard_payload(
    callback: &Arc<dyn ClipboardCallback>,
    payload: lumina_core::control::ClipboardPayload,
) {
    if let Some(bytes) = payload.image_bytes() {
        if !bytes.is_empty() {
            callback.on_clipboard_image(
                payload
                    .mime_type
                    .unwrap_or_else(|| "image/png".into()),
                bytes,
            );
        }
    }
    if !payload.text.is_empty() {
        callback.on_clipboard(payload.text);
    }
}

#[uniffi::export]
pub fn fetch_remote_directory(path: String) -> Result<LuminaRemoteDirListing, LuminaFfiError> {
    let (runtime, control) = {
        let state = ENGINE.lock();
        let runtime = state
            .runtime
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let control = state
            .control_stream
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        (runtime, control)
    };

    send_control_message(&runtime, &control, ControlMessage::list_dir(path))?;
    let listing = runtime
        .block_on(async {
            let message = control
                .lock()
                .recv_message()
                .await
                .map_err(|_| LuminaFfiError::Transport)?;
            message.parse_dir_list().map_err(|_| LuminaFfiError::Transport)
        })?;
    Ok(to_remote_listing(listing))
}

#[uniffi::export]
pub fn request_remote_file_download(path: String) -> Result<String, LuminaFfiError> {
    let (runtime, control, transfer_id) = {
        let mut state = ENGINE.lock();
        let runtime = state
            .runtime
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let control = state
            .control_stream
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let transfer_id = format!("xfer_{}", state.next_transfer_id);
        state.next_transfer_id += 1;
        (runtime, control, transfer_id)
    };

    send_control_message(
        &runtime,
        &control,
        ControlMessage::file_download_request(path, transfer_id.clone()),
    )?;
    Ok(transfer_id)
}

#[uniffi::export]
pub fn start_file_transfer(path: String, direction: String) -> Result<String, LuminaFfiError> {
    start_file_transfer_to(path, direction, None)
}

#[uniffi::export]
pub fn start_file_transfer_to(
    path: String,
    direction: String,
    remote_path: Option<String>,
) -> Result<String, LuminaFfiError> {
    if !Path::new(&path).is_file() {
        return Err(LuminaFfiError::FileTransfer);
    }

    let (runtime, control, transfer_id, file_name, total_bytes) = {
        let mut state = ENGINE.lock();
        let runtime = state
            .runtime
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let control = state
            .control_stream
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let transfer_id = format!("xfer_{}", state.next_transfer_id);
        state.next_transfer_id += 1;
        let file_name = Path::new(&path)
            .file_name()
            .and_then(|name| name.to_str())
            .unwrap_or("upload.bin")
            .to_string();
        let total_bytes = fs::metadata(&path)
            .map_err(|_| LuminaFfiError::FileTransfer)?
            .len();
        state
            .upload_totals
            .insert(transfer_id.clone(), total_bytes);
        (runtime, control, transfer_id, file_name, total_bytes)
    };

    let start = FileStartPayload {
        transfer_id: transfer_id.clone(),
        file_name,
        total_bytes,
        direction,
        remote_path,
    };

    let upload_path = path;
    let chunk_transfer_id = transfer_id.clone();
    let file_callback = ENGINE.lock().file_callback.clone();

    thread::spawn(move || {
        let result: Result<(), LuminaFfiError> = (|| {
            let mut file =
                File::open(&upload_path).map_err(|_| LuminaFfiError::FileTransfer)?;
            let mut buffer = vec![0u8; FILE_CHUNK_SIZE];
            runtime.block_on(async {
                control
                    .lock()
                    .send_message(&ControlMessage::file_start(&start))
                    .await
                    .map_err(|_| LuminaFfiError::FileTransfer)?;

                let mut offset = 0u64;
                loop {
                    let read_len = file
                        .read(&mut buffer)
                        .map_err(|_| LuminaFfiError::FileTransfer)?;
                    if read_len == 0 {
                        break;
                    }
                    let chunk = &buffer[..read_len];
                    let chunk_len = u64::try_from(read_len).unwrap_or(u64::MAX);
                    offset = offset.saturating_add(chunk_len);
                    let eof = offset >= total_bytes;
                    control
                        .lock()
                        .send_message(&ControlMessage::file_chunk(
                            &chunk_transfer_id,
                            offset.saturating_sub(chunk_len),
                            chunk,
                            eof,
                        ))
                        .await
                        .map_err(|_| LuminaFfiError::FileTransfer)?;

                    if let Some(callback) = file_callback.clone() {
                        callback.on_progress(chunk_transfer_id.clone(), offset, total_bytes);
                    }
                    if eof {
                        break;
                    }
                }
                Ok(())
            })
        })();
        if let Err(error) = result {
            tracing::warn!("background file upload failed: {error}");
        }
    });

    Ok(transfer_id)
}

#[uniffi::export]
pub fn send_collab_cursor(
    participant_id: String,
    name: String,
    x: f32,
    y: f32,
    active: bool,
) -> Result<(), LuminaFfiError> {
    dispatch_control_message(ControlMessage::collab_cursor(&CollabCursorPayload {
        participant_id,
        name,
        x,
        y,
        active,
    }))
}

#[uniffi::export]
pub fn send_viewer_video(
    width: u32,
    height: u32,
    timestamp_us: u64,
    keyframe: bool,
    payload: Vec<u8>,
) -> Result<(), LuminaFfiError> {
    let (runtime, control) = {
        let state = ENGINE.lock();
        let runtime = state
            .runtime
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let control = state
            .control_stream
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        (runtime, control)
    };
    send_control_message(
        &runtime,
        &control,
        ControlMessage::viewer_video(&ViewerVideoPayload {
            width,
            height,
            timestamp_us,
            keyframe,
            payload,
        }),
    )
}

#[uniffi::export]
pub fn start_audio() {
    ENGINE.lock().audio_enabled = true;
}

#[uniffi::export]
pub fn stop_audio() {
    ENGINE.lock().audio_enabled = false;
}

#[uniffi::export]
pub fn send_audio(samples: Vec<u8>) -> Result<(), LuminaFfiError> {
    if !ENGINE.lock().audio_enabled {
        return Ok(());
    }
    dispatch_control_message(ControlMessage::audio_frame(&AudioFramePayload {
        timestamp_us: 0,
        sample_rate: 48_000,
        channels: 1,
        samples,
    }))
}

fn spawn_quic_rtt_poller() {
    thread::spawn(|| {
        loop {
            thread::sleep(Duration::from_secs(2));
            let rtt_ms = ENGINE
                .lock()
                .quic_connection
                .as_ref()
                .map(lumina_transport::quic::QuicConnection::rtt_ms)
                .unwrap_or(0.0);
            if rtt_ms > 0.0 {
                ENGINE.lock().latency_ms = rtt_ms;
            }
        }
    });
}

fn spawn_packet_pump<F>(
    stream: VideoStream,
    latency_ms: f64,
    metrics_callback: Option<Arc<dyn MetricsCallback>>,
    decryptor: Option<Decryptor>,
    on_packet: F,
)
where
    F: Fn(LuminaEncodedPacket) + Send + 'static,
{
    use lumina_transport::latest::LatestSlot;
    use lumina_transport::StreamMetricsSampler;

    let latest = Arc::new(LatestSlot::new());
    let latest_reader = latest.clone();

    thread::spawn(move || {
        let Ok(runtime) = tokio::runtime::Runtime::new() else {
            tracing::error!("failed to create viewer runtime for encoded frame pump");
            return;
        };
        let mut stream = stream;
        let decryptor = decryptor.clone();
        runtime.block_on(async move {
            loop {
                let mut packet = match stream.recv_packet().await {
                    Ok(packet) => packet,
                    Err(_) => break,
                };
                if let Some(decryptor) = decryptor.as_ref() {
                    if !viewer_pump::maybe_decrypt_packet(&mut packet, decryptor) {
                        continue;
                    }
                } else if packet.encrypted {
                    continue;
                }
                latest.publish(packet);
            }
        });
    });

    thread::spawn(move || {
        let mut sampler = StreamMetricsSampler::new(latency_ms);
        let mut last_timestamp = 0u64;

        loop {
            let packet = latest_reader.wait_take();
            if packet.timestamp_us <= last_timestamp {
                continue;
            }
            last_timestamp = packet.timestamp_us;
            sampler.set_latency_ms(ENGINE.lock().latency_ms);
            sampler.record_frame(packet.timestamp_us, packet.payload.len());
            on_packet(LuminaEncodedPacket {
                width: packet.width,
                height: packet.height,
                timestamp_us: packet.timestamp_us,
                keyframe: packet.keyframe,
                payload: packet.payload,
            });

            if let (Some(metrics_callback), Some(snapshot)) =
                (metrics_callback.as_ref(), sampler.maybe_snapshot(15))
            {
                metrics_callback.on_metrics(LuminaStreamMetrics {
                    latency_ms: snapshot.latency_ms,
                    fps: snapshot.fps,
                    bitrate_kbps: snapshot.bitrate_kbps,
                    packet_loss: snapshot.packet_loss,
                    jitter_ms: snapshot.jitter_ms,
                });
            }
        }
    });
}

#[uniffi::export]
pub fn start_encoded_frame_pump(callback: Box<dyn EncodedPacketCallback>) {
    let mut state = ENGINE.lock();
    if !state.connected {
        return;
    }
    if state.moq_active {
        let Some(packet_rx) = state.moq_packet_rx.clone() else {
            return;
        };
        let callback: Arc<dyn EncodedPacketCallback> = Arc::from(callback);
        let metrics_callback = state.metrics_callback.clone();
        let latency_ms = state.latency_ms;
        moq_transport::spawn_moq_encoded_packet_pump(
            packet_rx,
            latency_ms,
            metrics_callback,
            callback,
        );
        return;
    }
    let Some(stream) = state.video_stream.take() else { return };
    let callback: Arc<dyn EncodedPacketCallback> = Arc::from(callback);
    let metrics_callback = state.metrics_callback.clone();
    let latency_ms = state.latency_ms;
    let decryptor = ENGINE.lock().decryptor.clone();
    spawn_packet_pump(stream, latency_ms, metrics_callback, decryptor, move |packet| {
        callback.on_packet(packet);
    });
}

#[uniffi::export]
pub fn start_frame_pump(callback: Box<dyn FrameCallback>) {
    let mut state = ENGINE.lock();
    state.frame_callback = Some(Arc::from(callback));

    if !state.connected {
        return;
    }
    if state.moq_active {
        let Some(packet_rx) = state.moq_packet_rx.clone() else {
            return;
        };
        let Some(callback) = state.frame_callback.clone() else {
            return;
        };
        let metrics_callback = state.metrics_callback.clone();
        let latency_ms = state.latency_ms;
        moq_transport::spawn_moq_frame_pump(packet_rx, callback, metrics_callback, latency_ms);
        return;
    }
    let Some(stream) = state.video_stream.take() else { return };
    let Some(callback) = state.frame_callback.clone() else {
        tracing::warn!("start_frame_pump invoked without a registered callback");
        return;
    };
    let metrics_callback = state.metrics_callback.clone();
    let latency_ms = state.latency_ms;
    let decryptor = state.decryptor.clone();

    #[cfg(not(feature = "software-decode"))]
    {
        let _ = (stream, callback, metrics_callback, latency_ms, decryptor);
        tracing::warn!("start_frame_pump requires software-decode feature; use start_encoded_frame_pump");
        return;
    }

    #[cfg(feature = "software-decode")]
    thread::spawn(move || {
        let Ok(runtime) = tokio::runtime::Runtime::new() else {
            tracing::error!("failed to create viewer runtime for software decode pump");
            return;
        };
        let mut stream = stream;
        let negotiated_codec = ENGINE.lock().negotiated_caps.video_codec;
        let Ok(mut decoder) = VideoDecoder::try_new(negotiated_codec) else {
            tracing::error!("failed to create software {:?} decoder", negotiated_codec);
            return;
        };
        let mut pump_state = viewer_pump::DecodePumpState::new();

        runtime.block_on(async move {
            loop {
                let mut packet = match stream.recv_packet().await {
                    Ok(packet) => packet,
                    Err(_) => break,
                };
                viewer_pump::process_video_packet(
                    &mut packet,
                    decryptor.as_ref(),
                    &mut decoder,
                    &callback,
                    metrics_callback.as_ref(),
                    &mut pump_state,
                    latency_ms,
                );
            }
        });
    });
}

#[uniffi::export]
pub fn start_metrics_pump(callback: Box<dyn MetricsCallback>) {
    let mut state = ENGINE.lock();
    state.metrics_callback = Some(Arc::from(callback));
}

#[uniffi::export]
pub fn start_control_pump(
    clipboard_callback: Box<dyn ClipboardCallback>,
    file_callback: Box<dyn FileTransferCallback>,
    collab_callback: Box<dyn CollabCallback>,
    audio_callback: Box<dyn AudioCallback>,
) {
    let mut state = ENGINE.lock();
    state.clipboard_callback = Some(Arc::from(clipboard_callback));
    state.file_callback = Some(Arc::from(file_callback));
    state.collab_callback = Some(Arc::from(collab_callback));
    state.audio_callback = Some(Arc::from(audio_callback));

    let Some(control) = state.control_stream.clone() else { return };
    let clipboard = state.clipboard_callback.clone();
    let file = state.file_callback.clone();
    let collab = state.collab_callback.clone();
    let audio = state.audio_callback.clone();

    thread::spawn(move || {
        let Ok(runtime) = tokio::runtime::Runtime::new() else {
            tracing::error!("failed to create control-channel runtime");
            return;
        };
        runtime.block_on(async move {
            loop {
                let message = match control.lock().recv_message().await {
                    Ok(message) => message,
                    Err(_) => break,
                };

                match message.kind {
                    MSG_CLIPBOARD => {
                        if let (Some(callback), Ok(payload)) =
                            (clipboard.clone(), message.parse_clipboard())
                        {
                            dispatch_clipboard_payload(&callback, payload);
                        }
                    }
                    MSG_FILE_START => {
                        if let Ok(start) = message.parse_file_start() {
                            if let Err(error) = register_incoming_transfer(&start) {
                                tracing::warn!("viewer failed to register download: {error}");
                            } else if let Some(callback) = file.clone() {
                                callback.on_progress(start.transfer_id, 0, start.total_bytes);
                            }
                        }
                    }
                    MSG_FILE_ACK => {
                        if let (Some(callback), Ok(ack)) = (file.clone(), message.parse_file_ack()) {
                            let total = ENGINE
                                .lock()
                                .upload_totals
                                .get(&ack.transfer_id)
                                .copied()
                                .unwrap_or(ack.bytes_received);
                            callback.on_progress(
                                ack.transfer_id,
                                ack.bytes_received,
                                total,
                            );
                        }
                    }
                    MSG_DISPLAY_LIST => {
                        if let Ok(displays) = message.parse_display_list() {
                            let mut state = ENGINE.lock();
                            state.displays = displays.iter().map(to_lumina_display).collect();
                        }
                    }
                    MSG_FILE_CHUNK => {
                        if let Ok((transfer_id, offset, eof, data)) = message.parse_file_chunk() {
                            match write_incoming_chunk(&transfer_id, offset, &data) {
                                Ok(received) => {
                                    if let Some(callback) = file.clone() {
                                        let total = transfer_total_bytes(&transfer_id)
                                            .unwrap_or(received);
                                        callback.on_progress(transfer_id.clone(), received, total);
                                    }
                                    if eof {
                                        if let Some(path) = finish_transfer(&transfer_id) {
                                            tracing::info!(
                                                "viewer received file {transfer_id} -> {}",
                                                path.display()
                                            );
                                        }
                                    }
                                }
                                Err(error) => {
                                    tracing::warn!(
                                        "viewer failed to write file chunk for {transfer_id}: {error}"
                                    );
                                }
                            }
                        }
                    }
                    MSG_COLLAB_CURSOR => {
                        if let (Some(callback), Ok(payload)) =
                            (collab.clone(), message.parse_collab_cursor())
                        {
                            callback.on_cursor(
                                payload.participant_id,
                                payload.name,
                                payload.x,
                                payload.y,
                                payload.active,
                            );
                        }
                    }
                    MSG_COLLAB_PARTICIPANT => {
                        if let (Some(callback), Ok(payload)) =
                            (collab.clone(), message.parse_collab_participant())
                        {
                            callback.on_participant(
                                payload.participant_id,
                                payload.name,
                                payload.joined,
                            );
                        }
                    }
                    MSG_AUDIO_FRAME => {
                        if ENGINE.lock().audio_enabled {
                            if let (Some(callback), Ok(payload)) =
                                (audio.clone(), message.parse_audio_frame())
                            {
                                let samples = audio::decode_audio_payload(
                                    payload.sample_rate,
                                    payload.channels,
                                    &payload.samples,
                                )
                                .unwrap_or(payload.samples);
                                callback.on_audio_frame(
                                    payload.timestamp_us,
                                    payload.sample_rate,
                                    payload.channels,
                                    samples,
                                );
                            }
                        }
                    }
                    MSG_VIEWER_VIDEO => {}
                    _ => {}
                }
            }
        });
    });
}