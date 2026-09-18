use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Arc;

use lumina_core::capabilities::CapabilitySet;
use lumina_core::control::{ControlMessage, DisplayInfo};
use lumina_core::file_browser::DirListPayload;
use lumina_core::session::{SessionManager, SessionState};
use lumina_crypto::Decryptor;
use lumina_transport::quic::{ControlRecvHalf, ControlSendHalf, VideoStream};
use parking_lot::Mutex;

use crate::errors::LuminaFfiError;
use crate::transport_registry::{NativeTransportKind, TransportLease, TransportRegistry};
use crate::types::{
    AudioCallback, ChatCallback, ClipboardCallback, CollabCallback, FileTransferCallback,
    FrameCallback, LuminaDisplay, LuminaVideoFrame, MetricsCallback,
};

pub(crate) const DEFAULT_HOST: SocketAddr =
    SocketAddr::new(IpAddr::V4(Ipv4Addr::new(127, 0, 0, 1)), 4433);

/// A capability that identifies one native viewer session instance.
///
/// The exported API historically exposed one process-global `ENGINE`, so a
/// reconnect can leave workers from the previous connection alive for a short
/// time.  Workers retain this lease and must prove that it is still the
/// current lease before publishing frames or calling back into the host.
/// Replacing a session flips the lease's cancellation bit; this is
/// intentionally independent of the lifetime of the Tokio streams it owns.
#[derive(Clone, Debug)]
pub(crate) struct SessionLease {
    generation: u64,
    active: Arc<AtomicBool>,
}

impl SessionLease {
    pub(crate) fn new(generation: u64) -> Self {
        Self {
            generation,
            active: Arc::new(AtomicBool::new(true)),
        }
    }

    pub(crate) fn detached(generation: u64) -> Self {
        let lease = Self::new(generation);
        lease.invalidate();
        lease
    }

    pub(crate) fn generation(&self) -> u64 {
        self.generation
    }

    pub(crate) fn is_active(&self) -> bool {
        self.active.load(Ordering::Acquire)
    }

    pub(crate) fn invalidate(&self) {
        self.active.store(false, Ordering::Release);
    }

    pub(crate) fn same_identity(&self, other: &Self) -> bool {
        self.generation == other.generation && Arc::ptr_eq(&self.active, &other.active)
    }
}

#[derive(Debug)]
struct SessionRegistry {
    next_generation: AtomicU64,
    active: Option<SessionLease>,
}

impl Default for SessionRegistry {
    fn default() -> Self {
        Self {
            next_generation: AtomicU64::new(0),
            active: None,
        }
    }
}

impl SessionRegistry {
    fn replace(&mut self) -> SessionLease {
        if let Some(previous) = self.active.take() {
            previous.invalidate();
        }
        let generation = self
            .next_generation
            .fetch_add(1, Ordering::Relaxed)
            .wrapping_add(1);
        let lease = SessionLease::new(generation);
        self.active = Some(lease.clone());
        lease
    }

    fn invalidate(&mut self) -> u64 {
        if let Some(previous) = self.active.take() {
            previous.invalidate();
        }
        self.next_generation
            .fetch_add(1, Ordering::Relaxed)
            .wrapping_add(1)
    }

    fn current(&self) -> Option<SessionLease> {
        self.active.clone()
    }

    fn current_generation(&self) -> u64 {
        self.active
            .as_ref()
            .map(SessionLease::generation)
            .unwrap_or_else(|| self.next_generation.load(Ordering::Relaxed))
    }

    fn owns(&self, lease: &SessionLease) -> bool {
        self.active.as_ref().is_some_and(|current| {
            current.generation == lease.generation
                && Arc::ptr_eq(&current.active, &lease.active)
                && current.is_active()
        })
    }
}

pub(crate) struct EngineState {
    /// The only live viewer lease.  All asynchronous native work must retain
    /// a clone and validate it before publishing into this state.
    session_registry: SessionRegistry,
    pub(crate) transport_registry: TransportRegistry,
    pub(crate) transport_leases: HashMap<NativeTransportKind, TransportLease>,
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
    credential_generation: Option<u64>,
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
            session_registry: SessionRegistry::default(),
            transport_registry: TransportRegistry::default(),
            transport_leases: HashMap::new(),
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
            credential_generation: None,
            rtt_poller_alive: Arc::new(AtomicBool::new(false)),
            switched_sides: false,
        }
    }
}

impl EngineState {
    /// Replace the current viewer session and tear down all state that must
    /// never be observed by its successor.  The old lease is invalidated
    /// before any fields are cleared, so a late worker cannot republish stale
    /// data while teardown is in progress.
    pub(crate) fn replace_session(&mut self) -> SessionLease {
        if let Some(previous) = self.session_registry.current() {
            self.transport_registry.invalidate_session(&previous);
        }
        if let Some(id) = self.session_id.clone() {
            let _ = self
                .session_manager
                .set_state(&id, SessionState::Disconnected);
        }
        let lease = self.session_registry.replace();
        self.disconnect_epoch = self.disconnect_epoch.wrapping_add(1);
        self.clear_session_resources();
        self.control_generation = lease.generation();
        lease
    }

    /// Invalidate a disconnected session even when no replacement is being
    /// initialized yet.  Advancing the generation is important: an old
    /// control pump must not match the generation of a later pending request.
    pub(crate) fn invalidate_session(&mut self) {
        if let Some(previous) = self.session_registry.current() {
            self.transport_registry.invalidate_session(&previous);
        }
        let generation = self.session_registry.invalidate();
        self.disconnect_epoch = self.disconnect_epoch.wrapping_add(1);
        if let Some(id) = self.session_id.clone() {
            let _ = self
                .session_manager
                .set_state(&id, SessionState::Disconnected);
        }
        self.clear_session_resources();
        self.control_generation = generation;
    }

    pub(crate) fn current_session(&self) -> Option<SessionLease> {
        self.session_registry.current()
    }

    pub(crate) fn current_generation(&self) -> u64 {
        self.session_registry.current_generation()
    }

    pub(crate) fn owns_session(&self, lease: &SessionLease) -> bool {
        self.session_registry.owns(lease)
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

    #[cfg(feature = "webrtc")]
    pub(crate) fn close_transport(&mut self, lease: &TransportLease) {
        let _ = self.transport_registry.close(lease);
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

    fn clear_session_resources(&mut self) {
        self.connected = false;
        self.connecting = false;
        self.video_stream = None;
        self.control_stream = None;
        self.control_receiver = None;
        self.pending_display_response = None;
        self.pending_directory_response = None;
        self.pending_companion.clear();
        self.quic_connection.take().map(|connection| {
            connection.close(0, b"viewer session replaced");
        });
        self.displays.clear();
        self.latency_ms = 0.0;
        self.frame_callback = None;
        self.last_frame = None;
        self.metrics_callback = None;
        self.clipboard_callback = None;
        self.file_callback = None;
        self.collab_callback = None;
        self.audio_callback = None;
        self.chat_callback = None;
        self.audio_enabled = false;
        self.next_transfer_id = 1;
        self.upload_totals.clear();
        self.moq_active = false;
        self.moq_packet_rx = None;
        self.decryptor = None;
        self.runtime = None;
        self.viewer_credential = None;
        self.credential_generation = None;
        self.rtt_poller_alive
            .store(false, std::sync::atomic::Ordering::Release);
        self.switched_sides = false;
        self.transport_leases.clear();
    }
}

pub(crate) fn transport_is_current(lease: &TransportLease) -> bool {
    ENGINE.lock().owns_transport(lease)
}

pub(crate) static ENGINE: std::sync::LazyLock<Mutex<EngineState>> =
    std::sync::LazyLock::new(|| Mutex::new(EngineState::default()));

/// The FFI keeps one process-global engine for API compatibility.  Tests that
/// exercise exported lifecycle or companion functions therefore need one
/// shared, crate-wide critical section; a per-module lock is insufficient.
#[cfg(test)]
pub(crate) static ENGINE_TEST_GUARD: std::sync::LazyLock<Mutex<()>> =
    std::sync::LazyLock::new(|| Mutex::new(()));

#[cfg(test)]
pub(crate) fn lock_engine_tests() -> parking_lot::MutexGuard<'static, ()> {
    ENGINE_TEST_GUARD.lock()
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn replacing_a_session_invalidates_the_old_lease_and_clears_owned_state() {
        let mut state = EngineState::default();
        let old = state.replace_session();
        state.viewer_credential = Some(b"old-secret".to_vec());
        state.credential_generation = Some(old.generation());
        state.displays.push(LuminaDisplay {
            index: 0,
            width: 1920,
            height: 1080,
            name: "old".into(),
            primary: true,
        });
        state
            .pending_companion
            .insert("old-request".into(), std::sync::mpsc::channel::<String>().0);

        let current = state.replace_session();

        assert!(!old.is_active());
        assert!(!state.owns_session(&old));
        assert!(state.owns_session(&current));
        assert!(state.viewer_credential.is_none());
        assert!(state.displays.is_empty());
        assert!(state.pending_companion.is_empty());
        assert!(state.last_frame.is_none());
        assert_eq!(state.control_generation, current.generation());
    }

    #[test]
    fn disconnected_generation_cannot_be_reactivated_by_a_late_worker() {
        let mut state = EngineState::default();
        let old = state.replace_session();
        let old_generation = old.generation();
        state.invalidate_session();

        assert!(!old.is_active());
        assert!(!state.owns_session(&old));
        assert!(state.current_session().is_none());
        assert!(state.control_generation > old_generation);
    }
}
