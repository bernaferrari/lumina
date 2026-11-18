use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::path::PathBuf;
use std::sync::Arc;

use lumina_core::capabilities::CapabilitySet;
use lumina_core::control::{ControlMessage, DisplayInfo};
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

use lumina_core::viewer_lifecycle::ConnectionPhase;
pub(crate) use lumina_core::viewer_lifecycle::SessionLease;

pub(crate) struct EngineState {
    /// The lease for this state.  `EngineState` is now a session-owned value;
    /// the compatibility `ENGINE` facade selects one of these values for
    /// legacy exported functions, while asynchronous work validates against
    /// the registry by this lease.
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
    credential_generation: Option<u64>,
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
            // A detached state is used only as the legacy facade's empty
            // fallback and by unit tests that exercise one state directly.
            // Live states are created by EngineRegistry::create_session.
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
    fn for_session(session: SessionLease) -> Self {
        Self {
            session,
            ..Self::default()
        }
    }

    pub(crate) fn lease(&self) -> SessionLease {
        self.session.clone()
    }

    /// Replace the current viewer session and tear down all state that must
    /// never be observed by its successor.  The old lease is invalidated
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
    /// initialized yet.  Advancing the generation is important: an old
    /// control pump must not match the generation of a later pending request.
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

    fn clear_session_resources(&mut self) {
        self.file_tasks.retire_received_owner();
        self.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Disconnected;
        self.video_stream = None;
        self.control_stream = None;
        self.control_transport = None;
        self.control_receiver = None;
        self.pending_display_response = None;
        self.display_selection_replies = Default::default();
        self.directory_replies = Default::default();
        self.pending_companion.clear();
        if let Some(connection) = self.quic_connection.take() {
            connection.close(0, b"viewer session replaced");
            if let Some(runtime) = self.runtime.take() {
                // close() queues a packet on the reactor. Dropping the reactor
                // here can cancel that packet and strand host control ownership
                // until the idle timeout. Drain outside ENGINE's mutex, with a
                // bound so an unreachable peer never retains a reactor forever.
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
                    // A blocking helper must not make this retirement worker
                    // wait indefinitely after the network drainage budget.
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
        // Never Runtime::drop here: it waits for blocking tasks while the
        // caller holds ENGINE. shutdown_background returns immediately.
        retire_runtime(self.runtime.take());
        self.viewer_credential = None;
        self.credential_generation = None;
        self.switched_sides = false;
        self.transport_leases.clear();
    }
}

/// Release a session runtime without blocking: the last owner shuts it down
/// in the background (Runtime::drop would wait for every blocking task, which
/// stalls disconnect when it runs under the ENGINE lock); shared owners just
/// drop their reference.
pub(crate) fn retire_runtime(runtime: Option<Arc<tokio::runtime::Runtime>>) {
    if let Some(runtime) = runtime
        && let Ok(runtime) = Arc::try_unwrap(runtime)
    {
        runtime.shutdown_background();
    }
}

#[cfg(test)]
mod runtime_retire_tests {
    use super::*;

    #[test]
    fn retiring_a_runtime_never_waits_for_its_blocking_tasks() {
        let runtime = Arc::new(tokio::runtime::Runtime::new().unwrap());
        let (started_tx, started_rx) = std::sync::mpsc::channel();
        let (release_tx, release_rx) = std::sync::mpsc::channel::<()>();
        runtime.spawn_blocking(move || {
            started_tx.send(()).unwrap();
            // Parked until the test releases it (a stuck DNS/IO worker).
            let _ = release_rx.recv();
        });
        started_rx.recv().unwrap();
        let started = std::time::Instant::now();
        retire_runtime(Some(runtime));
        assert!(
            started.elapsed() < std::time::Duration::from_millis(500),
            "retiring must not wait for a parked blocking task"
        );
        drop(release_tx);
    }
}

/// Owns all native viewer session instances.
///
/// The exported UniFFI API predates session handles and therefore still
/// addresses the active session through the `ENGINE` compatibility facade.
/// The mutable resources themselves now live in this registry's per-session
/// `EngineState` values.  New internal callers can retain a `SessionLease` and
/// target that state directly without depending on whichever session happens
/// to be active for the legacy API.
#[derive(Default)]
pub(crate) struct EngineRegistry {
    next_generation: u64,
    active_generation: Option<u64>,
    sessions: HashMap<u64, EngineState>,
    empty_state: EngineState,
}

impl EngineRegistry {
    fn allocate_generation(&mut self) -> u64 {
        loop {
            self.next_generation = self.next_generation.wrapping_add(1);
            if self.next_generation != 0 && !self.sessions.contains_key(&self.next_generation) {
                return self.next_generation;
            }
        }
    }

    /// Create an independent session without changing the legacy active
    /// session. This is the internal ownership seam used by future handle
    /// based APIs and by coexistence tests.
    pub(crate) fn create_session(&mut self) -> SessionLease {
        let lease = SessionLease::new(self.allocate_generation());
        self.sessions
            .insert(lease.generation(), EngineState::for_session(lease.clone()));
        lease
    }

    pub(crate) fn activate_session(&mut self, session: &SessionLease) -> bool {
        let Some(state) = self.sessions.get(&session.generation()) else {
            return false;
        };
        if !state.owns_session(session) {
            return false;
        }
        self.active_generation = Some(session.generation());
        true
    }

    /// Close exactly the supplied session. A stale or foreign lease cannot
    /// remove a replacement that reused the same numeric generation.
    pub(crate) fn close_session(&mut self, session: &SessionLease) -> bool {
        let Some(state) = self.sessions.get(&session.generation()) else {
            return false;
        };
        if !state.owns_session(session) {
            return false;
        }
        let mut state = self
            .sessions
            .remove(&session.generation())
            .expect("session checked above");
        state.invalidate_session();
        if self.active_generation == Some(session.generation()) {
            self.active_generation = None;
        }
        true
    }

    /// Replace only the legacy active session. Other registry-owned sessions
    /// remain alive and retain their callbacks, credentials and requests.
    pub(crate) fn replace_session(&mut self) -> SessionLease {
        if let Some(generation) = self.active_generation {
            if let Some(session) = self
                .sessions
                .get(&generation)
                .and_then(|state| state.current_session())
            {
                let _ = self.close_session(&session);
            } else {
                self.sessions.remove(&generation);
                self.active_generation = None;
            }
        }
        let lease = self.create_session();
        self.active_generation = Some(lease.generation());
        lease
    }

    /// Invalidate and remove the active session without disturbing any other
    /// registry-owned session.
    pub(crate) fn invalidate_session(&mut self) {
        if let Some(generation) = self.active_generation {
            if let Some(session) = self
                .sessions
                .get(&generation)
                .and_then(|state| state.current_session())
            {
                let _ = self.close_session(&session);
            } else {
                self.sessions.remove(&generation);
                self.active_generation = None;
            }
        }
    }

    pub(crate) fn current_session(&self) -> Option<SessionLease> {
        self.active_state().current_session()
    }

    #[cfg(any(test, feature = "software-decode"))]
    pub(crate) fn session_by_generation(&self, generation: u64) -> Option<SessionLease> {
        self.sessions
            .get(&generation)
            .and_then(EngineState::current_session)
    }

    pub(crate) fn current_generation(&self) -> u64 {
        self.active_state()
            .current_session()
            .map(|session| session.generation())
            .unwrap_or(self.next_generation)
    }

    pub(crate) fn owns_session(&self, lease: &SessionLease) -> bool {
        self.sessions
            .get(&lease.generation())
            .is_some_and(|state| state.owns_session(lease))
    }

    pub(crate) fn with_session_mut<R>(
        &mut self,
        lease: &SessionLease,
        operation: impl FnOnce(&mut EngineState) -> R,
    ) -> Option<R> {
        let state = self.sessions.get_mut(&lease.generation())?;
        state.owns_session(lease).then(|| operation(state))
    }

    pub(crate) fn with_session<R>(
        &self,
        lease: &SessionLease,
        operation: impl FnOnce(&EngineState) -> R,
    ) -> Option<R> {
        let state = self.sessions.get(&lease.generation())?;
        state.owns_session(lease).then(|| operation(state))
    }

    /// Video workers sample their own live transport, independently of the
    /// compatibility facade's selected session. Retired leases have no fallback.
    pub(crate) fn viewer_latency_ms(&self, lease: &SessionLease) -> Option<f64> {
        self.with_session(lease, |state| {
            state
                .quic_connection
                .as_ref()
                .map(lumina_transport::quic::QuicConnection::rtt_ms)
                .unwrap_or(state.latency_ms)
        })
    }

    /// Resolve the live session lease whose configured session id matches.
    /// Returns `None` for unknown or already-closed ids.
    #[cfg(all(test, feature = "webrtc"))]
    pub(crate) fn session_by_id(&self, session_id: &str) -> Option<SessionLease> {
        self.sessions
            .values()
            .find(|state| state.session_id.as_deref() == Some(session_id))
            .and_then(|state| state.current_session())
    }

    pub(crate) fn session_is_current(&self, lease: &SessionLease, epoch: u64) -> bool {
        self.with_session(lease, |state| state.disconnect_epoch == epoch)
            .unwrap_or(false)
    }

    pub(crate) fn arm_empty_connect(&mut self) -> u64 {
        self.empty_state.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Connecting;
        self.empty_state.disconnect_epoch
    }

    pub(crate) fn clear_connecting_for(&mut self, lease: &SessionLease, epoch: u64) {
        if self
            .with_session_mut(lease, |state| {
                if state.disconnect_epoch == epoch {
                    state.connection.cancel_connect();
                }
            })
            .is_some()
        {
            return;
        }
        // Preserve the old pre-initialize behavior: a failed exported
        // connect still arms a compatibility gate on the empty facade, but it
        // must not clear a newly activated session's gate when it drops.
        if !lease.is_active() && self.empty_state.disconnect_epoch == epoch {
            self.empty_state.connection.cancel_connect();
        }
    }

    #[cfg(any(test, feature = "webrtc"))]
    pub(crate) fn install_transport(
        &mut self,
        session: &SessionLease,
        kind: NativeTransportKind,
    ) -> Option<TransportLease> {
        self.sessions
            .get_mut(&session.generation())
            .and_then(|state| state.install_transport(session, kind))
    }

    pub(crate) fn owns_transport(&self, lease: &TransportLease) -> bool {
        self.sessions
            .get(&lease.session().generation())
            .is_some_and(|state| state.owns_transport(lease))
    }

    #[cfg(feature = "webrtc")]
    pub(crate) fn close_transport(&mut self, lease: &TransportLease) {
        if let Some(state) = self.sessions.get_mut(&lease.session().generation()) {
            state.close_transport(lease);
        }
    }

    pub(crate) fn credential_for(&self, lease: &SessionLease) -> Option<Vec<u8>> {
        self.sessions
            .get(&lease.generation())
            .and_then(|state| state.credential_for(lease))
    }

    pub(crate) fn set_credential(&mut self, credential: Option<Vec<u8>>) {
        self.active_state_mut().set_credential(credential);
    }

    #[cfg(feature = "software-decode")]
    pub(crate) fn publish_frame(&mut self, lease: &SessionLease, frame: LuminaVideoFrame) -> bool {
        self.sessions
            .get_mut(&lease.generation())
            .is_some_and(|state| state.publish_frame(lease, frame))
    }

    fn active_state(&self) -> &EngineState {
        self.active_generation
            .and_then(|generation| self.sessions.get(&generation))
            .unwrap_or(&self.empty_state)
    }

    fn active_state_mut(&mut self) -> &mut EngineState {
        if let Some(generation) = self.active_generation
            && self.sessions.contains_key(&generation)
        {
            return self
                .sessions
                .get_mut(&generation)
                .expect("session presence checked above");
        }
        &mut self.empty_state
    }
}

impl std::ops::Deref for EngineRegistry {
    type Target = EngineState;

    fn deref(&self) -> &Self::Target {
        self.active_state()
    }
}

impl std::ops::DerefMut for EngineRegistry {
    fn deref_mut(&mut self) -> &mut Self::Target {
        self.active_state_mut()
    }
}

/// Retire a mandatory control channel only if its captured resources are still installed.
/// Foreign callbacks and QUIC close run after the registry lock is released.
pub(crate) fn retire_closed_control_for(
    session: &SessionLease,
    transport: &TransportLease,
    control_generation: u64,
) -> bool {
    let retired = ENGINE
        .lock()
        .with_session_mut(session, |state| {
            if !state.owns_transport(transport)
                || state.control_generation != control_generation
                || state
                    .control_transport
                    .as_ref()
                    .is_none_or(|bound| bound.generation() != transport.generation())
            {
                return None;
            }
            let _ = state.transport_registry.close(transport);
            state
                .transport_leases
                .retain(|_, current| current.generation() != transport.generation());
            state.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Disconnected;
            state.control_stream = None;
            state.control_transport = None;
            state.pending_display_response = None;
            state.directory_replies = Default::default();
            state.pending_companion.clear();
            Some((state.quic_connection.take(), state.file_tasks.clone()))
        })
        .flatten();
    let Some((connection, tasks)) = retired else {
        return false;
    };
    if let Some(connection) = connection {
        connection.close(0, b"mandatory control stream closed");
    }
    tasks.interrupt_transport(transport.generation());
    tasks.notify();
    true
}

/// Retire the captured WebRTC transport under ENGINE, then clean its file tasks without ENGINE.
#[cfg(feature = "webrtc")]
pub(crate) fn close_transport_and_files(transport: &TransportLease) {
    let tasks = {
        let mut registry = ENGINE.lock();
        let tasks = registry
            .with_session(&transport.session(), |state| {
                state
                    .owns_transport(transport)
                    .then(|| state.file_tasks.clone())
            })
            .flatten();
        if tasks.is_some() {
            registry.close_transport(transport);
        }
        tasks
    };
    if let Some(tasks) = tasks {
        tasks.interrupt_transport(transport.generation());
        tasks.notify();
    }
}

pub(crate) fn transport_is_current(lease: &TransportLease) -> bool {
    ENGINE.lock().owns_transport(lease)
}

/// Upper bound for one legacy control send, including time spent waiting
/// behind another in-flight send on the shared sender. A stalled peer must
/// surface as an FFI error, not wedge every caller on a lock.
pub(crate) const CONTROL_SEND_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(5);

pub(crate) static ENGINE: std::sync::LazyLock<Mutex<EngineRegistry>> =
    std::sync::LazyLock::new(|| Mutex::new(EngineRegistry::default()));

/// The FFI keeps one process-global registry for API compatibility. Legacy
/// exported functions dereference its active session, while internal workers
/// use their captured lease to resolve the owning state. Tests that exercise
/// exported lifecycle or companion functions therefore need one shared,
/// crate-wide critical section; a per-module lock is insufficient.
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

/// Send one control message through the shared async sender with a bounded
/// wait. The lock is the `SharedControlSender` seam (a tokio mutex), so a
/// slow QUIC write parks a runtime task rather than blocking an OS thread,
/// and a transport that stalls longer than [`CONTROL_SEND_TIMEOUT`] returns
/// an error instead of holding every subsequent FFI caller hostage.
pub(crate) fn send_control_message(
    runtime: &Arc<tokio::runtime::Runtime>,
    control: &Arc<tokio::sync::Mutex<ControlSendHalf>>,
    message: ControlMessage,
) -> Result<(), LuminaFfiError> {
    runtime.block_on(async {
        let deadline = tokio::time::Instant::now() + CONTROL_SEND_TIMEOUT;
        let timed_out = || {
            LuminaFfiError::Timeout(
                "control send stalled for more than 5s (transport busy or peer stalled)".to_owned(),
            )
        };
        let mut writer = tokio::time::timeout_at(deadline, control.lock())
            .await
            .map_err(|_| timed_out())?;
        match tokio::time::timeout_at(deadline, writer.send_message(&message)).await {
            Ok(result) => result.map_err(|_| LuminaFfiError::Transport),
            Err(_) => {
                // Admission used part of the same send budget. This deadline
                // can interrupt a record before its own transport deadline.
                // Reset only the captured writer while its guard is held.
                writer.abort_pending_record();
                Err(timed_out())
            }
        }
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

/// Send a control message through one captured native session. This is the
/// session-owned counterpart to the legacy active-session helper above; it
/// intentionally does not fall back to whichever session is currently active.
pub(crate) fn dispatch_control_message_for(
    session: &SessionLease,
    message: ControlMessage,
) -> Result<(), LuminaFfiError> {
    #[cfg(feature = "webrtc")]
    if crate::webrtc_transport::is_connected_for(session) {
        // send_control_for revalidates the captured transport after cloning
        // its resources, so retirement during this check cannot select a
        // replacement owner or fall through to the active facade.
        return crate::webrtc_transport::send_control_for(session, message);
    }
    let (runtime, control) = {
        let state = ENGINE.lock();
        state
            .with_session(session, |session| {
                let runtime = session
                    .runtime
                    .clone()
                    .ok_or(LuminaFfiError::NotInitialized)?;
                let control = session
                    .control_stream
                    .clone()
                    .ok_or(LuminaFfiError::NotInitialized)?;
                Ok::<_, LuminaFfiError>((runtime, control))
            })
            .ok_or(LuminaFfiError::NotInitialized)??
    };
    send_control_message(&runtime, &control, message)
}

pub(crate) fn dispatch_control_message_for_transport(
    transport: &TransportLease,
    message: ControlMessage,
) -> Result<(), LuminaFfiError> {
    #[cfg(feature = "webrtc")]
    if transport.kind() == NativeTransportKind::WebRtc {
        return crate::webrtc_transport::send_control_for_transport(transport, message);
    }
    let (runtime, control) = ENGINE
        .lock()
        .with_session(&transport.session(), |state| {
            if !state.owns_transport(transport)
                || state
                    .control_transport
                    .as_ref()
                    .is_none_or(|current| current.generation() != transport.generation())
            {
                return None;
            }
            Some((state.runtime.clone()?, state.control_stream.clone()?))
        })
        .flatten()
        .ok_or(LuminaFfiError::NotInitialized)?;
    send_control_message(&runtime, &control, message)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn disconnect_reaches_peer_before_retiring_a_busy_reactor() {
        use lumina_core::control::ControlMessage;
        use lumina_transport::quic::{QuicClient, QuicConfig, QuicServer};
        use std::time::{Duration, Instant};

        let server_runtime = tokio::runtime::Runtime::new().unwrap();
        let server = {
            let _entered = server_runtime.enter();
            QuicServer::new(QuicConfig {
                bind_addr: "127.0.0.1:0".parse().unwrap(),
                ..QuicConfig::default()
            })
            .unwrap()
        };
        let address = server.local_addr().unwrap();
        let identity = server.identity().clone();
        let (done_tx, done_rx) = std::sync::mpsc::channel();
        server_runtime.spawn(async move {
            let connection = server.accept().await.unwrap();
            let mut control = connection.accept_control_stream().await.unwrap();
            // Fixture keys: authenticated kinds never travel in plaintext.
            control.enable_crypto(&[0x22; 32], &[0x11; 32]);
            control.recv_message().await.unwrap();
            let result = tokio::time::timeout(Duration::from_secs(1), control.recv_message()).await;
            done_tx.send(matches!(result, Ok(Err(_)))).unwrap();
        });
        let runtime = Arc::new(
            tokio::runtime::Builder::new_multi_thread()
                .worker_threads(1)
                .enable_all()
                .build()
                .unwrap(),
        );
        let client = {
            let _entered = runtime.enter();
            QuicClient::new(QuicConfig::client_for(address), &identity).unwrap()
        };
        let connection = runtime.block_on(client.connect(address)).unwrap();
        let mut control = runtime.block_on(connection.open_control_stream()).unwrap();
        control.enable_crypto(&[0x11; 32], &[0x22; 32]);
        runtime
            .block_on(control.send_message(&ControlMessage {
                kind: lumina_core::control::MSG_CLIPBOARD,
                payload: Vec::new(),
            }))
            .unwrap();
        // Make a close packet wait behind a busy reactor, as it can under
        // load. Immediate Runtime::drop cancels the endpoint before that
        // packet is sent. The UI must not wait for this reactor either.
        let (busy_tx, busy_rx) = std::sync::mpsc::channel();
        runtime.spawn(async move {
            busy_tx.send(()).unwrap();
            std::thread::sleep(Duration::from_millis(100));
        });
        busy_rx.recv().unwrap();
        let mut state = EngineState {
            runtime: Some(runtime),
            quic_connection: Some(connection),
            ..EngineState::default()
        };
        let started = Instant::now();
        state.clear_session_resources();
        assert!(
            started.elapsed() < Duration::from_millis(50),
            "Disconnect must not block the engine mutex on reactor shutdown"
        );
        assert!(
            done_rx.recv_timeout(Duration::from_secs(2)).unwrap(),
            "The peer must receive closure before its 30-second idle timeout"
        );
        drop(control);
    }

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

    #[test]
    fn registry_keeps_two_session_handles_and_their_mutable_state_separate() {
        let mut registry = EngineRegistry::default();
        let first = registry.create_session();
        let second = registry.create_session();

        registry
            .with_session_mut(&first, |state| {
                state.viewer_credential = Some(b"first-secret".to_vec());
                state
                    .pending_companion
                    .insert("first-request".into(), std::sync::mpsc::channel().0);
            })
            .expect("first session must be registry-owned");
        registry
            .with_session_mut(&second, |state| {
                state.viewer_credential = Some(b"second-secret".to_vec());
                state
                    .pending_companion
                    .insert("second-request".into(), std::sync::mpsc::channel().0);
            })
            .expect("second session must be registry-owned");

        assert_ne!(first.generation(), second.generation());
        assert!(registry.owns_session(&first));
        assert!(registry.owns_session(&second));
        assert_eq!(
            registry
                .with_session_mut(&first, |state| state.viewer_credential.clone())
                .flatten(),
            Some(b"first-secret".to_vec())
        );
        assert_eq!(
            registry
                .with_session_mut(&second, |state| state.viewer_credential.clone())
                .flatten(),
            Some(b"second-secret".to_vec())
        );

        assert!(registry.activate_session(&first));
        assert_eq!(
            registry.viewer_credential.as_deref(),
            Some(b"first-secret".as_slice())
        );
        assert!(registry.activate_session(&second));
        assert_eq!(
            registry.viewer_credential.as_deref(),
            Some(b"second-secret".as_slice())
        );
    }

    #[test]
    fn reconnect_and_close_only_invalidate_the_target_session() {
        let mut registry = EngineRegistry::default();
        let first = registry.replace_session();
        let survivor = registry.create_session();
        registry
            .with_session_mut(&survivor, |state| {
                state.viewer_credential = Some(b"survivor".to_vec());
                state.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Connected;
            })
            .unwrap();

        let replacement = registry.replace_session();
        assert!(!registry.owns_session(&first));
        assert!(registry.owns_session(&replacement));
        assert!(registry.owns_session(&survivor));
        assert_eq!(
            registry.with_session_mut(&survivor, |state| {
                (
                    state.viewer_credential.clone(),
                    state.connection.is_connected(),
                )
            }),
            Some((Some(b"survivor".to_vec()), true))
        );

        assert!(registry.close_session(&replacement));
        assert!(!registry.owns_session(&replacement));
        assert!(registry.owns_session(&survivor));
        assert!(registry.close_session(&survivor));
        assert!(!registry.owns_session(&survivor));
        assert!(!registry.close_session(&survivor));
    }

    #[test]
    fn stale_session_callback_is_rejected_after_replacement() {
        let mut registry = EngineRegistry::default();
        let retired = registry.replace_session();
        let current = registry.replace_session();

        assert!(!registry.owns_session(&retired));
        assert!(registry.owns_session(&current));

        #[cfg(feature = "software-decode")]
        assert!(!registry.publish_frame(
            &retired,
            LuminaVideoFrame {
                width: 1,
                height: 1,
                timestamp_us: 1,
                data: vec![0, 0, 0, 255],
                stride: 4,
            }
        ));
        assert!(registry.with_session_mut(&retired, |_state| ()).is_none());
    }
}

#[cfg(test)]
#[path = "control_deadline_tests.rs"]
mod control_deadline_tests;
