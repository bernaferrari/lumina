use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::path::PathBuf;
use std::sync::atomic::AtomicBool;
use std::sync::Arc;

use lumina_core::capabilities::CapabilitySet;
use lumina_core::control::{ControlMessage, DisplayInfo};
use lumina_core::file_browser::DirListPayload;
use lumina_core::session::SessionManager;
use lumina_crypto::Decryptor;
use lumina_transport::quic::{ControlRecvHalf, ControlSendHalf, VideoStream};
use parking_lot::Mutex;

use crate::errors::LuminaFfiError;
use crate::types::{
    AudioCallback, ChatCallback, ClipboardCallback, CollabCallback, FileTransferCallback,
    FrameCallback, LuminaDisplay, LuminaVideoFrame, MetricsCallback,
};

pub(crate) const DEFAULT_HOST: SocketAddr =
    SocketAddr::new(IpAddr::V4(Ipv4Addr::new(127, 0, 0, 1)), 4433);

pub(crate) struct EngineState {
    pub(crate) session_manager: SessionManager,
    pub(crate) session_id: Option<String>,
    pub(crate) host_addr: Option<SocketAddr>,
    pub(crate) host_endpoint: Option<String>,
    pub(crate) cert_path: PathBuf,
    pub(crate) connected: bool,
    pub(crate) runtime: Option<Arc<tokio::runtime::Runtime>>,
    pub(crate) video_stream: Option<VideoStream>,
    pub(crate) control_stream: Option<Arc<Mutex<ControlSendHalf>>>,
    pub(crate) control_receiver: Option<ControlRecvHalf>,
    /// Identifies the published control stream so an old receive pump cannot
    /// clear requests belonging to a replacement session.
    pub(crate) control_generation: u64,
    pub(crate) pending_display_response: Option<std::sync::mpsc::Sender<Vec<DisplayInfo>>>,
    pub(crate) pending_directory_response: Option<std::sync::mpsc::Sender<DirListPayload>>,
    pub(crate) pending_companion: HashMap<String, std::sync::mpsc::Sender<String>>,
    pub(crate) quic_connection: Option<lumina_transport::quic::QuicConnection>,
    pub(crate) displays: Vec<LuminaDisplay>,
    pub(crate) latency_ms: f64,
    pub(crate) frame_callback: Option<Arc<dyn FrameCallback>>,
    /// Latest decoded frame for screenshots (`Arc` so capture can clone the
    /// handle without copying the RGBA plane again).
    pub(crate) last_frame: Option<Arc<LuminaVideoFrame>>,
    pub(crate) metrics_callback: Option<Arc<dyn MetricsCallback>>,
    pub(crate) clipboard_callback: Option<Arc<dyn ClipboardCallback>>,
    pub(crate) file_callback: Option<Arc<dyn FileTransferCallback>>,
    pub(crate) collab_callback: Option<Arc<dyn CollabCallback>>,
    pub(crate) audio_callback: Option<Arc<dyn AudioCallback>>,
    pub(crate) chat_callback: Option<Arc<dyn ChatCallback>>,
    pub(crate) audio_enabled: bool,
    pub(crate) next_transfer_id: u64,
    pub(crate) upload_totals: HashMap<String, u64>,
    pub(crate) negotiated_caps: CapabilitySet,
    pub(crate) companion_mode: bool,
    pub(crate) moq_active: bool,
    pub(crate) moq_packet_rx:
        Option<Arc<Mutex<tokio::sync::mpsc::Receiver<lumina_core::protocol::VideoPacket>>>>,
    pub(crate) decryptor: Option<Arc<Mutex<Decryptor>>>,
    /// Shared E2EE credential (device password / access code) supplied by the
    /// viewer. Empty/None => ECDHE-only (transport-authenticated direct path).
    pub(crate) viewer_credential: Option<Vec<u8>>,
    /// Guards a single RTT poller thread across reconnects (fixes the per-connect
    /// thread leak). The poller exits when `connected` becomes false.
    pub(crate) rtt_poller_alive: Arc<AtomicBool>,
    /// In-flight connect guard: set synchronously under the ENGINE lock by a
    /// connect entry point before any network work, cleared on teardown/failure
    /// (see [`crate::session_api::ConnectGuard`]). Prevents concurrent connects
    /// from racing past the `connected` check.
    pub(crate) connecting: bool,
    /// Bumped by every [`disconnect`](crate::session_api::disconnect) so an
    /// in-flight connect can detect that its session was torn down mid-handshake
    /// and refuse to publish stale state.
    pub(crate) disconnect_epoch: u64,
    /// control) instead of originating it. Toggled on send and on receipt of
    /// [`lumina_core::control::MSG_SWITCH_SIDES`].
    pub(crate) switched_sides: bool,
}

impl Default for EngineState {
    fn default() -> Self {
        Self {
            session_manager: SessionManager::new(),
            session_id: None,
            host_addr: None,
            host_endpoint: None,
            cert_path: PathBuf::from("config/host-cert.der"),
            connected: false,
            runtime: None,
            video_stream: None,
            control_stream: None,
            control_receiver: None,
            control_generation: 0,
            pending_display_response: None,
            pending_directory_response: None,
            pending_companion: HashMap::new(),
            quic_connection: None,
            displays: Vec::new(),
            latency_ms: 0.0,
            frame_callback: None,
            last_frame: None,
            metrics_callback: None,
            clipboard_callback: None,
            file_callback: None,
            collab_callback: None,
            audio_callback: None,
            chat_callback: None,
            audio_enabled: false,
            next_transfer_id: 1,
            upload_totals: HashMap::new(),
            negotiated_caps: CapabilitySet::default(),
            companion_mode: false,
            moq_packet_rx: None,
            connecting: false,
            disconnect_epoch: 0,
            moq_active: false,
            decryptor: None,
            viewer_credential: None,
            rtt_poller_alive: Arc::new(AtomicBool::new(false)),
            switched_sides: false,
        }
    }
}

pub(crate) static ENGINE: std::sync::LazyLock<Mutex<EngineState>> =
    std::sync::LazyLock::new(|| Mutex::new(EngineState::default()));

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
    control: &Arc<Mutex<ControlSendHalf>>,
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

pub(crate) fn dispatch_control_message(message: ControlMessage) -> Result<(), LuminaFfiError> {
    #[cfg(feature = "webrtc")]
    if crate::webrtc_transport::is_connected() {
        return crate::webrtc_transport::send_control(message);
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
