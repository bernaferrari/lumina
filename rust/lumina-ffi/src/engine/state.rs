//! Per-session mutable viewer state owned by [`super::EngineRegistry`].

use std::collections::HashMap;
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::Arc;

use lumina_core::capabilities::CapabilitySet;
use lumina_core::control::DisplayInfo;
use lumina_core::session::{SessionManager, SessionState};
use lumina_core::viewer_lifecycle::{ConnectionPhase, SessionLease};
use lumina_crypto::Decryptor;
use lumina_transport::quic::{ControlRecvHalf, ControlSendHalf, VideoStream};
use parking_lot::Mutex;

use super::retire_runtime;
use crate::transport_registry::{NativeTransportKind, TransportLease, TransportRegistry};
use crate::types::{
    AudioCallback, ChatCallback, ClipboardCallback, CollabCallback, FileTransferCallback,
    FrameCallback, LuminaDisplay, LuminaVideoFrame, MetricsCallback,
};

pub(crate) struct EngineState {
    /// The lease for this state. `EngineState` is a session-owned value;
    /// asynchronous work validates against the registry by this lease.
    session: SessionLease,
    pub(crate) transport_registry: TransportRegistry,
    pub(crate) transport_leases: HashMap<NativeTransportKind, TransportLease>,
    pub(crate) session_manager: SessionManager,
    pub(crate) session_id: Option<String>,
    pub(crate) host_addr: Option<SocketAddr>,
    pub(crate) host_endpoint: Option<String>,
    pub(crate) host_candidates: Vec<String>,
    pub(crate) cert_path: PathBuf,
    pub(crate) connection: ConnectionPhase,
    pub(crate) runtime: Option<Arc<tokio::runtime::Runtime>>,
    pub(crate) video_stream: Option<VideoStream>,
    /// Outbound control half behind the async `SharedControlSender` mutex.
    /// Holding the parking_lot engine lock across a network await is
    /// forbidden; this tokio mutex is the seam that lets sends queue as
    /// runtime tasks under a bounded timeout instead.
    pub(crate) control_stream: Option<Arc<tokio::sync::Mutex<ControlSendHalf>>>,
    pub(crate) control_transport: Option<TransportLease>,
    pub(crate) control_receiver: Option<ControlRecvHalf>,
    /// Opt-in fixture captures the actual thread; normal builds keep existing behavior.
    #[cfg(test)]
    pub(crate) test_control_pump_join: Option<Arc<Mutex<Option<std::thread::JoinHandle<()>>>>>,
    /// Opt-in fixture owns the actual existing bounded endpoint drain worker.
    #[cfg(test)]
    pub(crate) test_endpoint_drain_join: Option<Arc<Mutex<Option<std::thread::JoinHandle<()>>>>>,
    /// Opt-in acceptance fixture joins the actual existing upload source worker.
    #[cfg(test)]
    pub(crate) test_upload_worker_joins: Option<Arc<Mutex<Vec<std::thread::JoinHandle<()>>>>>,
    /// Identifies the published control stream so an old receive pump cannot
    /// clear requests belonging to a replacement session.
    pub(crate) control_generation: u64,
    pub(crate) pending_display_response: Option<std::sync::mpsc::Sender<Vec<DisplayInfo>>>,
    pub(crate) display_selection_replies: crate::display_selection_api::DisplaySelectionReplies,
    pub(crate) directory_replies: crate::file_api::DirectoryReplies,
    pub(crate) pending_companion: HashMap<String, std::sync::mpsc::Sender<String>>,
    pub(crate) quic_connection: Option<lumina_transport::quic::QuicConnection>,
    pub(crate) displays: Vec<LuminaDisplay>,
    pub(crate) latency_ms: f64,
    pub(crate) cursor_callback: Option<Arc<dyn crate::types::CursorCallback>>,
    pub(crate) cursor_negotiated: bool,
    pub(crate) frame_callback: Option<Arc<dyn FrameCallback>>,
    /// Latest decoded frame for screenshots (`Arc` so capture can clone the
    /// handle without copying the RGBA plane again).
    pub(crate) last_frame: Option<Arc<LuminaVideoFrame>>,
    /// Desktop draws directly from this session's native pixels; callbacks carry metadata only.
    pub(crate) native_frame_delivery: bool,
    pub(crate) metrics_callback: Option<Arc<dyn MetricsCallback>>,
    pub(crate) clipboard_callback: Option<Arc<dyn ClipboardCallback>>,
    pub(crate) file_callback: Option<Arc<dyn FileTransferCallback>>,
    pub(crate) collab_callback: Option<Arc<dyn CollabCallback>>,
    pub(crate) audio_callback: Option<Arc<dyn AudioCallback>>,
    pub(crate) chat_callback: Option<Arc<dyn ChatCallback>>,
    pub(crate) audio_enabled: bool,
    pub(crate) file_tasks: Arc<crate::file_tasks::FileTasks>,
    pub(crate) negotiated_caps: CapabilitySet,
    pub(crate) companion_mode: bool,
    pub(crate) moq_active: bool,
    pub(crate) moq_packet_rx: Option<crate::moq_transport::MoqPacketReceiver>,
    pub(crate) decryptor: Option<Arc<Mutex<Decryptor>>>,
    /// Shared E2EE credential (device password / access code) supplied by the
    /// viewer. Empty/None => ECDHE-only (transport-authenticated direct path).
    pub(crate) viewer_credential: Option<Vec<u8>>,
    pub(super) credential_generation: Option<u64>,
    /// Bumped by every [`disconnect`](crate::session_api::disconnect) so an
    /// in-flight connect can detect that its session was torn down mid-handshake
    /// and refuse to publish stale state.
    pub(crate) disconnect_epoch: u64,
    /// True when roles have been swapped via `MSG_SWITCH_SIDES`.
    pub(crate) switched_sides: bool,
}

impl Default for EngineState {
    fn default() -> Self {
        Self {
            session: SessionLease::detached(0),
            transport_registry: TransportRegistry::default(),
            transport_leases: HashMap::new(),
            session_manager: SessionManager::new(),
            session_id: None,
            host_addr: None,
            host_endpoint: None,
            host_candidates: Vec::new(),
            cert_path: PathBuf::from("config/host-cert.der"),
            connection: ConnectionPhase::Disconnected,
            runtime: None,
            video_stream: None,
            control_stream: None,
            control_transport: None,
            control_receiver: None,
            #[cfg(test)]
            test_control_pump_join: None,
            #[cfg(test)]
            test_endpoint_drain_join: None,
            #[cfg(test)]
            test_upload_worker_joins: None,
            control_generation: 0,
            pending_display_response: None,
            display_selection_replies: Default::default(),
            directory_replies: Default::default(),
            pending_companion: HashMap::new(),
            quic_connection: None,
            displays: Vec::new(),
            latency_ms: 0.0,
            cursor_callback: None,
            cursor_negotiated: false,
            frame_callback: None,
            last_frame: None,
            native_frame_delivery: false,
            metrics_callback: None,
            clipboard_callback: None,
            file_callback: None,
            collab_callback: None,
            audio_callback: None,
            chat_callback: None,
            audio_enabled: false,
            file_tasks: Arc::new(crate::file_tasks::FileTasks::default()),
            negotiated_caps: CapabilitySet::default(),
            companion_mode: false,
            moq_packet_rx: None,
            disconnect_epoch: 0,
            moq_active: false,
            decryptor: None,
            viewer_credential: None,
            credential_generation: None,
            switched_sides: false,
        }
    }
}

impl EngineState {
    pub(super) fn for_session(session: SessionLease) -> Self {
        Self {
            session,
            ..Self::default()
        }
    }

    pub(crate) fn lease(&self) -> SessionLease {
        self.session.clone()
    }

    /// Replace the current viewer session and tear down all state that must
    /// never be observed by its successor. The old lease is invalidated
    /// before any fields are cleared, so a late worker cannot republish stale
    /// data while teardown is in progress.
    #[cfg(test)]
    pub(crate) fn replace_session(&mut self) -> SessionLease {
        let previous = self.session.clone();
        previous.invalidate();
        self.transport_registry.invalidate_session(&previous);
        if let Some(id) = self.session_id.clone() {
            let _ = self
                .session_manager
                .set_state(&id, SessionState::Disconnected);
        }
        let generation = self.session.generation().wrapping_add(1).max(1);
        let lease = SessionLease::new(generation);
        self.disconnect_epoch = self.disconnect_epoch.wrapping_add(1);
        self.clear_session_resources();
        self.session = lease.clone();
        self.control_generation = lease.generation();
        lease
    }

    /// Invalidate a disconnected session even when no replacement is being
    /// initialized yet. Advancing the generation ensures an old control pump
    /// cannot match the generation of a later pending request.
    pub(crate) fn invalidate_session(&mut self) {
        let previous = self.session.clone();
        previous.invalidate();
        self.transport_registry.invalidate_session(&previous);
        let generation = previous.generation().wrapping_add(1).max(1);
        self.disconnect_epoch = self.disconnect_epoch.wrapping_add(1);
        if let Some(id) = self.session_id.clone() {
            let _ = self
                .session_manager
                .set_state(&id, SessionState::Disconnected);
        }
        self.clear_session_resources();
        self.session = SessionLease::detached(generation);
        self.control_generation = generation;
    }

    #[cfg(any(test, feature = "software-decode"))]
    pub(crate) fn current_session(&self) -> Option<SessionLease> {
        self.session.is_active().then(|| self.session.clone())
    }

    pub(crate) fn current_generation(&self) -> u64 {
        self.session.generation()
    }

    pub(crate) fn owns_session(&self, lease: &SessionLease) -> bool {
        self.session.same_identity(lease) && self.session.is_active() && lease.is_active()
    }

    pub(crate) fn install_transport(
        &mut self,
        session: &SessionLease,
        kind: NativeTransportKind,
    ) -> Option<TransportLease> {
        if !self.owns_session(session) {
            return None;
        }
        let lease = self.transport_registry.open(session.clone(), kind)?;
        self.transport_leases.insert(kind, lease.clone());
        Some(lease)
    }

    pub(crate) fn transport_lease(&self, kind: NativeTransportKind) -> Option<TransportLease> {
        self.transport_leases.get(&kind).cloned()
    }

    pub(crate) fn owns_transport(&self, lease: &TransportLease) -> bool {
        self.transport_registry.accepts(lease)
    }

    pub(crate) fn close_transport(&mut self, lease: &TransportLease) {
        let _ = self.transport_registry.close(lease);
        self.display_selection_replies.retire(lease.generation());
        self.transport_leases
            .retain(|_, current| current.generation() != lease.generation());
    }

    pub(crate) fn credential_for(&self, lease: &SessionLease) -> Option<Vec<u8>> {
        (self.owns_session(lease) && self.credential_generation == Some(lease.generation()))
            .then(|| self.viewer_credential.clone())
            .flatten()
    }

    pub(crate) fn set_credential(&mut self, credential: Option<Vec<u8>>) {
        self.viewer_credential = credential;
        self.credential_generation = Some(self.current_generation());
    }

    #[cfg(feature = "software-decode")]
    pub(crate) fn publish_frame(&mut self, lease: &SessionLease, frame: LuminaVideoFrame) -> bool {
        if !self.owns_session(lease) {
            return false;
        }
        self.last_frame = Some(Arc::new(frame));
        true
    }

    pub(super) fn clear_session_resources(&mut self) {
        self.file_tasks.retire_received_owner();
        self.connection = ConnectionPhase::Disconnected;
        self.clear_streams_and_replies();
        self.drain_quic_connection();
        self.clear_callbacks_and_media();
        // Never Runtime::drop here: it waits for blocking tasks while the
        // caller holds ENGINE. shutdown_background returns immediately.
        retire_runtime(self.runtime.take());
        self.viewer_credential = None;
        self.credential_generation = None;
        self.switched_sides = false;
        self.transport_leases.clear();
    }

    fn clear_streams_and_replies(&mut self) {
        self.video_stream = None;
        self.control_stream = None;
        self.control_transport = None;
        self.control_receiver = None;
        self.pending_display_response = None;
        self.display_selection_replies = Default::default();
        self.directory_replies = Default::default();
        self.pending_companion.clear();
    }

    fn clear_callbacks_and_media(&mut self) {
        self.displays.clear();
        self.latency_ms = 0.0;
        self.cursor_callback = None;
        self.cursor_negotiated = false;
        self.frame_callback = None;
        self.last_frame = None;
        self.native_frame_delivery = false;
        self.metrics_callback = None;
        self.clipboard_callback = None;
        self.file_callback = None;
        self.collab_callback = None;
        self.audio_callback = None;
        self.chat_callback = None;
        self.audio_enabled = false;
        self.moq_active = false;
        self.moq_packet_rx = None;
        self.decryptor = None;
    }

    fn drain_quic_connection(&mut self) {
        let Some(connection) = self.quic_connection.take() else {
            return;
        };
        connection.close(0, b"viewer session replaced");
        let Some(runtime) = self.runtime.take() else {
            return;
        };
        // close() queues a packet on the reactor. Dropping the reactor here can
        // cancel that packet and strand host control ownership until the idle
        // timeout. Drain outside ENGINE's mutex, bounded so an unreachable peer
        // never retains a reactor forever.
        #[cfg(test)]
        let test_drain_join = self.test_endpoint_drain_join.clone();
        let _endpoint_drain = std::thread::spawn(move || {
            runtime.block_on(async {
                let _ = tokio::time::timeout(
                    std::time::Duration::from_millis(500),
                    connection.drain_client_endpoint(),
                )
                .await;
            });
            drop(connection);
            if let Ok(runtime) = Arc::try_unwrap(runtime) {
                runtime.shutdown_background();
            }
        });
        #[cfg(test)]
        if let Some(join) = test_drain_join {
            *join.lock() = Some(_endpoint_drain);
        }
    }
}
