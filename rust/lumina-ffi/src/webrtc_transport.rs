use lumina_core::control::{
    ControlMessage, MSG_AUDIO_FRAME, MSG_CHAT, MSG_CLIPBOARD, MSG_COLLAB_CURSOR,
    MSG_COLLAB_PARTICIPANT, MSG_DIR_LIST, MSG_DISPLAY_LIST, MSG_FILE_ACK, MSG_FILE_CHUNK,
    MSG_FILE_START,
};
use lumina_core::file_browser::DirListPayload;

use lumina_crypto::{Decryptor, Encryptor, LABEL_VIDEO_S2C};
// The WebRTC data channel rejects sends above 64 KiB (SCTP max
// message size); file chunks must respect it. Video frames are fragmented by
// the transport itself (lumina_transport::video_fragment) and reassembled in
// the receive pumps below.
use lumina_transport::video_fragment::{FrameReassembler, ReassemblyOutcome};
use lumina_transport::webrtc::{WebRtcConfig, WebRtcConnection};
use parking_lot::Mutex;
use std::collections::HashMap;
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};
use tokio::runtime::Runtime;
use tokio::sync::mpsc;

#[cfg(feature = "software-decode")]
use lumina_decode::VideoDecoder;

use lumina_transport::StreamMetricsSampler;

use crate::transport_registry::{NativeTransportKind, TransportLease};
use crate::viewer_pump;
use crate::{
    AudioCallback, ChatCallback, ClipboardCallback, CollabCallback, EncodedPacketCallback,
    FileTransferCallback, FrameCallback, LuminaDisplay, LuminaEncodedPacket, LuminaFfiError,
    MetricsCallback,
};

mod host;
mod pumps;
pub(crate) use host::{
    webrtc_connect_host_for, webrtc_host_is_connected, webrtc_host_send_control,
    webrtc_host_send_video_packet,
};
pub(crate) use pumps::{
    webrtc_start_control_pump_for, webrtc_start_encoded_frame_pump_for, webrtc_start_frame_pump_for,
};

#[derive(Clone, Copy, PartialEq, Eq)]
enum WebRtcRole {
    Viewer,
    Host,
}

#[derive(Default)]
struct WebRtcPumpStop {
    stopped: std::sync::atomic::AtomicBool,
    wake: tokio::sync::Notify,
}

impl WebRtcPumpStop {
    fn stop(&self) {
        self.stopped
            .store(true, std::sync::atomic::Ordering::SeqCst);
        self.wake.notify_waiters();
    }

    fn is_stopped(&self) -> bool {
        self.stopped.load(std::sync::atomic::Ordering::SeqCst)
    }

    async fn cancelled(&self) {
        let notified = self.wake.notified();
        tokio::pin!(notified);
        notified.as_mut().enable();
        if self.is_stopped() {
            return;
        }
        notified.await;
    }
}

#[derive(Default)]
struct DisplayReplies(Option<PendingDisplayReply>);

struct PendingDisplayReply {
    request: Arc<DisplayRequest>,
    waiters: Vec<std::sync::mpsc::Sender<Vec<LuminaDisplay>>>,
}

struct DisplayRequest {
    deadline: Instant,
}

struct DisplayQuery {
    request: Arc<DisplayRequest>,
    response: std::sync::mpsc::Receiver<Vec<LuminaDisplay>>,
    send_request: bool,
}

impl DisplayReplies {
    fn join(&mut self) -> Result<DisplayQuery, LuminaFfiError> {
        const MAX_WAITERS: usize = 8;
        let (sender, response) = std::sync::mpsc::channel();
        let send_request = self.0.is_none();
        let pending = self.0.get_or_insert_with(|| PendingDisplayReply {
            request: Arc::new(DisplayRequest {
                deadline: Instant::now() + Duration::from_secs(3),
            }),
            waiters: Vec::new(),
        });
        if pending.waiters.len() == MAX_WAITERS {
            return Err(LuminaFfiError::AlreadyConnected);
        }
        pending.waiters.push(sender);
        Ok(DisplayQuery {
            request: pending.request.clone(),
            response,
            send_request,
        })
    }

    fn complete(&mut self, displays: &[LuminaDisplay]) {
        if let Some(pending) = self.0.take() {
            for waiter in pending.waiters {
                let _ = waiter.send(displays.to_vec());
            }
        }
    }

    fn cancel(&mut self, request: &Arc<DisplayRequest>) {
        if self
            .0
            .as_ref()
            .is_some_and(|pending| Arc::ptr_eq(&pending.request, request))
        {
            self.0 = None;
        }
    }
}

struct WebRtcEngineState {
    session: crate::engine::SessionLease,
    connection: Option<Arc<WebRtcConnection>>,
    runtime: Option<Arc<Runtime>>,
    decryptor: Option<Arc<Mutex<Decryptor>>>,
    /// Host-side video key: set from the authenticated handshake's derived
    /// secret so relay viewing of an app-host is encrypted, not plaintext.
    encryptor: Option<Arc<Mutex<Encryptor>>>,
    role: Option<WebRtcRole>,
    host_grant: Option<crate::host::HostGrantSnapshot>,
    displays: Vec<LuminaDisplay>,
    /// One catalog query is shared by the callers waiting on this transport.
    display_replies: DisplayReplies,
    /// In-flight connect guard: distinguishes "a connect handshake is running"
    /// from "connected" so concurrent connects cannot both pass the gate below.
    connecting: bool,
    /// Bumped by every [webrtc_disconnect] so a handshake still in flight
    /// refuses to publish stale state (mirrors ENGINE.disconnect_epoch).
    disconnect_epoch: u64,
    /// Viewer-side request/reply slot: the control pump completes it when the
    /// MSG_DIR_LIST reply to a fetch_remote_directory() request arrives.
    directory_replies: crate::file_api::DirectoryReplies,
    clipboard_callback: Option<Arc<dyn ClipboardCallback>>,
    file_callback: Option<Arc<dyn FileTransferCallback>>,
    collab_callback: Option<Arc<dyn CollabCallback>>,
    audio_callback: Option<Arc<dyn AudioCallback>>,
    chat_callback: Option<Arc<dyn ChatCallback>>,
    transport: Option<TransportLease>,
    /// Cancellation flag for the running encoded-frame pump, if any.
    /// `webrtc_stop_encoded_frame_pump` sets it; starting a pump again
    /// replaces it (retiring any straggler loop).
    encoded_pump_stop: Option<Arc<WebRtcPumpStop>>,
    /// Cancellation flag for the running control pump, if any.
    control_pump_stop: Option<Arc<WebRtcPumpStop>>,
}

impl WebRtcEngineState {
    fn for_session(session: crate::engine::SessionLease) -> Self {
        Self {
            session,
            connection: None,
            runtime: None,
            decryptor: None,
            encryptor: None,
            role: None,
            host_grant: None,
            displays: Vec::new(),
            display_replies: DisplayReplies::default(),
            directory_replies: Default::default(),
            connecting: false,
            disconnect_epoch: 0,
            clipboard_callback: None,
            file_callback: None,
            collab_callback: None,
            audio_callback: None,
            chat_callback: None,
            transport: None,
            encoded_pump_stop: None,
            control_pump_stop: None,
        }
    }

    fn disconnect(&mut self) -> Option<TransportLease> {
        self.disconnect_epoch = self.disconnect_epoch.wrapping_add(1);
        let connection = self.connection.take();
        let runtime = self.runtime.take();
        if let Some(connection) = connection {
            connection.retire();
            if let Some(runtime) = runtime {
                // This is an owner action: a control worker can retain another
                // Arc after registry removal. Close that exact transport and
                // keep its runtime alive until resets are sent. Dropping the
                // runtime on this ordinary thread also avoids Tokio's runtime
                // destruction restriction inside an async worker.
                thread::spawn(move || {
                    runtime.block_on(connection.close());
                });
            }
        }
        self.decryptor = None;
        self.encryptor = None;
        self.role = None;
        self.host_grant = None;
        self.displays.clear();
        self.display_replies = DisplayReplies::default();
        self.directory_replies = Default::default();
        self.clipboard_callback = None;
        self.file_callback = None;
        self.collab_callback = None;
        self.audio_callback = None;
        self.chat_callback = None;
        if let Some(stop) = self.encoded_pump_stop.take() {
            stop.stop();
        }
        if let Some(stop) = self.control_pump_stop.take() {
            stop.stop();
        }
        self.connecting = false;
        self.transport.take()
    }
}

#[derive(Default)]
struct WebRtcEngineRegistry {
    sessions: HashMap<u64, WebRtcEngineState>,
}

impl WebRtcEngineRegistry {
    fn state_for(&self, session: &crate::engine::SessionLease) -> Option<&WebRtcEngineState> {
        if !session.is_active() {
            return None;
        }
        self.sessions
            .get(&session.generation())
            .filter(|state| state.session.same_identity(session) && state.session.is_active())
    }

    fn state_for_mut(
        &mut self,
        session: &crate::engine::SessionLease,
    ) -> Option<&mut WebRtcEngineState> {
        if !session.is_active() {
            return None;
        }
        self.sessions
            .get_mut(&session.generation())
            .filter(|state| state.session.same_identity(session) && state.session.is_active())
    }

    fn ensure_state(
        &mut self,
        session: crate::engine::SessionLease,
    ) -> Option<&mut WebRtcEngineState> {
        if !session.is_active() {
            return None;
        }
        self.sessions.retain(|_, state| state.session.is_active());
        let state = self
            .sessions
            .entry(session.generation())
            .or_insert_with(|| WebRtcEngineState::for_session(session.clone()));
        state.session.same_identity(&session).then_some(state)
    }

    #[cfg(test)]
    fn remove(&mut self, session: &crate::engine::SessionLease) -> Option<WebRtcEngineState> {
        self.state_for(session)?;
        self.sessions.remove(&session.generation())
    }

    fn disconnect(&mut self, session: &crate::engine::SessionLease) -> Option<TransportLease> {
        self.state_for_mut(session)?.disconnect()
    }

    fn state_for_transport(&self, transport: &TransportLease) -> Option<&WebRtcEngineState> {
        let session = transport.session();
        self.state_for(&session).filter(|state| {
            state.transport.as_ref().is_some_and(|current| {
                current.generation() == transport.generation()
                    && current.session().same_identity(&session)
            })
        })
    }

    fn state_for_transport_mut(
        &mut self,
        transport: &TransportLease,
    ) -> Option<&mut WebRtcEngineState> {
        let session = transport.session();
        self.state_for_mut(&session).filter(|state| {
            state.transport.as_ref().is_some_and(|current| {
                current.generation() == transport.generation()
                    && current.session().same_identity(&session)
            })
        })
    }

    #[cfg(test)]
    fn insert(&mut self, session: crate::engine::SessionLease) {
        self.sessions.insert(
            session.generation(),
            WebRtcEngineState::for_session(session),
        );
    }
}

/// RAII guard for the in-flight `connecting` flag: any early `?` failure
/// between the connect gate and publish clears it instead of bricking future
/// connects with `AlreadyConnected` (mirrors session_api::ConnectGuard).
struct WebRtcConnectGuard {
    armed: bool,
    session: crate::engine::SessionLease,
    disconnect_epoch: u64,
}

impl WebRtcConnectGuard {
    fn complete(mut self) {
        self.armed = false;
    }
}

impl Drop for WebRtcConnectGuard {
    fn drop(&mut self) {
        if !self.armed {
            return;
        }
        if let Some(state) = WEBRTC.lock().state_for_mut(&self.session)
            && state.disconnect_epoch == self.disconnect_epoch
        {
            state.connecting = false;
        }
    }
}

/// Registry-owned WebRTC state. Exported functions resolve the active session
/// for legacy API compatibility; workers retain their own session/transport
/// lease and never resolve through whichever session is active later.
static WEBRTC: std::sync::LazyLock<Mutex<WebRtcEngineRegistry>> =
    std::sync::LazyLock::new(|| Mutex::new(WebRtcEngineRegistry::default()));

fn active_session() -> Result<crate::engine::SessionLease, LuminaFfiError> {
    crate::engine::ENGINE
        .lock()
        .current_session()
        .ok_or(LuminaFfiError::NotInitialized)
}

fn begin_connect_for(
    session: crate::engine::SessionLease,
) -> Result<(crate::engine::SessionLease, u64), LuminaFfiError> {
    if !crate::engine::ENGINE.lock().owns_session(&session) {
        return Err(LuminaFfiError::NotInitialized);
    }
    let disconnect_epoch = {
        let mut registry = WEBRTC.lock();
        let state = registry
            .ensure_state(session.clone())
            .ok_or(LuminaFfiError::NotInitialized)?;
        if state.connection.is_some() || state.connecting {
            return Err(LuminaFfiError::AlreadyConnected);
        }
        state.connecting = true;
        state.disconnect_epoch
    };
    Ok((session, disconnect_epoch))
}

pub(crate) fn is_connected() -> bool {
    let Ok(session) = active_session() else {
        return false;
    };
    is_connected_for(&session)
}

/// Resolve only the captured owner. Release WEBRTC before consulting ENGINE
/// so connection checks retain the same flat lock order as control sends.
pub(crate) fn is_connected_for(session: &crate::engine::SessionLease) -> bool {
    let snapshot =
        WEBRTC.lock().state_for(session).and_then(|state| {
            state.connection.as_ref().zip(state.transport.as_ref()).map(
                |(connection, transport)| {
                    (
                        connection.clone(),
                        transport.clone(),
                        state.role,
                        state.host_grant.clone(),
                    )
                },
            )
        });
    snapshot.is_some_and(|(connection, transport, role, grant)| {
        let open = !connection.is_closed();
        open && crate::engine::transport_is_current(&transport)
            && (role != Some(WebRtcRole::Host)
                || grant.is_some_and(|grant| crate::host::host_grant_is_current(&grant)))
    })
}

pub(crate) fn get_displays() -> Vec<LuminaDisplay> {
    let Ok(session) = active_session() else {
        return Vec::new();
    };
    get_displays_for(&session).unwrap_or_default()
}

pub(crate) fn get_displays_for(
    session: &crate::engine::SessionLease,
) -> Result<Vec<LuminaDisplay>, LuminaFfiError> {
    WEBRTC
        .lock()
        .state_for(session)
        .map(|state| state.displays.clone())
        .ok_or(LuminaFfiError::NotInitialized)
}

pub(crate) fn send_control(message: ControlMessage) -> Result<(), LuminaFfiError> {
    let session = active_session()?;
    send_control_for(&session, message)
}

pub(crate) struct WebRtcRecoverySender {
    connection: Arc<WebRtcConnection>,
}

impl WebRtcRecoverySender {
    pub(crate) async fn send(&self, message: &ControlMessage, transport: &TransportLease) {
        if crate::engine::transport_is_current(transport) {
            let _ = self.connection.send_control(&message.encode()).await;
        }
    }
}

pub(crate) fn video_recovery_sender_for(
    session: &crate::engine::SessionLease,
    transport: &TransportLease,
) -> Result<(Arc<Runtime>, WebRtcRecoverySender), LuminaFfiError> {
    let registry = WEBRTC.lock();
    let state = registry
        .state_for(session)
        .ok_or(LuminaFfiError::NotInitialized)?;
    if state.role == Some(WebRtcRole::Host)
        || state
            .transport
            .as_ref()
            .is_none_or(|current| current.generation() != transport.generation())
    {
        return Err(LuminaFfiError::NotInitialized);
    }
    Ok((
        state
            .runtime
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?,
        WebRtcRecoverySender {
            connection: state
                .connection
                .clone()
                .ok_or(LuminaFfiError::NotInitialized)?,
        },
    ))
}

pub(crate) struct WebRtcFileSender {
    connection: Arc<WebRtcConnection>,
}

impl WebRtcFileSender {
    pub(crate) async fn send(
        &self,
        message: &ControlMessage,
        transport: &TransportLease,
    ) -> Result<(), LuminaFfiError> {
        if !crate::engine::transport_is_current(transport) {
            return Err(LuminaFfiError::NotInitialized);
        }
        self.connection
            .send_control(&message.encode())
            .await
            .map_err(|_| LuminaFfiError::Transport)
    }
}

pub(crate) fn file_sender_for(
    session: &crate::engine::SessionLease,
    transport: &TransportLease,
) -> Result<(Arc<Runtime>, WebRtcFileSender), LuminaFfiError> {
    let registry = WEBRTC.lock();
    let state = registry
        .state_for(session)
        .ok_or(LuminaFfiError::NotInitialized)?;
    if state.role != Some(WebRtcRole::Viewer)
        || state
            .transport
            .as_ref()
            .is_none_or(|current| current.generation() != transport.generation())
    {
        return Err(LuminaFfiError::NotInitialized);
    }
    if !state
        .connection
        .as_ref()
        .is_some_and(|connection| connection.file_transfer_status_enabled())
    {
        return Err(LuminaFfiError::PeerUpdateRequired);
    }
    Ok((
        state
            .runtime
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?,
        WebRtcFileSender {
            connection: state
                .connection
                .clone()
                .ok_or(LuminaFfiError::NotInitialized)?,
        },
    ))
}

pub(crate) fn send_control_for(
    session: &crate::engine::SessionLease,
    message: ControlMessage,
) -> Result<(), LuminaFfiError> {
    let transport = WEBRTC
        .lock()
        .state_for(session)
        .and_then(|state| state.transport.clone())
        .ok_or(LuminaFfiError::NotInitialized)?;
    send_control_for_transport(&transport, message)
}

pub(crate) fn send_control_for_transport(
    transport: &TransportLease,
    message: ControlMessage,
) -> Result<(), LuminaFfiError> {
    // Clone the Arcs out under a short lock: holding WEBRTC across block_on
    // serializes every input event and clipboard dispatch behind one send.
    let payload = message.encode();
    let (connection, runtime) = {
        let registry = WEBRTC.lock();
        let state = registry
            .state_for_transport(transport)
            .ok_or(LuminaFfiError::NotInitialized)?;
        let connection = state
            .connection
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let runtime = state
            .runtime
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        (connection, runtime)
    };
    if !crate::engine::transport_is_current(transport) {
        return Err(LuminaFfiError::NotInitialized);
    }
    runtime
        .block_on(connection.send_control(&payload))
        .map_err(|_| LuminaFfiError::Transport)
}

/// The control pump is the sole consumer of recv_control(); this registers a
/// reply slot it fills when the MSG_DISPLAY_LIST response arrives (mirrors
/// the engine path's pending_display_response design in session_api.rs).
pub(crate) fn fetch_displays() -> Result<Vec<LuminaDisplay>, LuminaFfiError> {
    fetch_displays_for(&active_session()?)
}

pub(crate) fn fetch_displays_for(
    session: &crate::engine::SessionLease,
) -> Result<Vec<LuminaDisplay>, LuminaFfiError> {
    let query = {
        let mut registry = WEBRTC.lock();
        let state = registry
            .state_for_mut(session)
            .ok_or(LuminaFfiError::NotInitialized)?;
        if state.connection.is_none() {
            return Err(LuminaFfiError::NotInitialized);
        }
        state.display_replies.join()?
    };
    let cancel = || {
        if let Some(state) = WEBRTC.lock().state_for_mut(session) {
            state.display_replies.cancel(&query.request);
        }
    };
    if query.send_request
        && let Err(error) = send_control_for(session, ControlMessage::list_displays())
    {
        cancel();
        return Err(error);
    }
    let remaining = query
        .request
        .deadline
        .saturating_duration_since(Instant::now());
    let displays = query.response.recv_timeout(remaining).map_err(|_| {
        cancel();
        LuminaFfiError::Transport
    })?;
    if WEBRTC.lock().state_for_mut(session).is_none() {
        return Err(LuminaFfiError::NotInitialized);
    }
    Ok(displays)
}

/// Viewer-side remote-finder request over the WebRTC control channel: the
/// control pump completes the reply slot when the MSG_DIR_LIST response
/// arrives (mirrors fetch_displays() above and the QUIC engine path).
pub(crate) fn fetch_remote_directory_for(
    session: &crate::engine::SessionLease,
    path: String,
) -> Result<lumina_core::file_browser::DirListPayload, LuminaFfiError> {
    let (id, response) = {
        let mut registry = WEBRTC.lock();
        let state = registry
            .state_for_mut(session)
            .ok_or(LuminaFfiError::NotInitialized)?;
        if state.connection.is_none() {
            return Err(LuminaFfiError::NotInitialized);
        }
        state.directory_replies.start()?
    };
    let cancel = || {
        if let Some(state) = WEBRTC.lock().state_for_mut(session) {
            state.directory_replies.cancel(id);
        }
    };
    if let Err(error) = send_control_for(session, ControlMessage::list_dir_request(path, Some(id)))
    {
        cancel();
        return Err(error);
    }
    response
        .recv_timeout(std::time::Duration::from_secs(3))
        .map_err(|_| {
            cancel();
            LuminaFfiError::Transport
        })
}

pub(crate) fn webrtc_connect_viewer_for(
    owner: crate::engine::SessionLease,
    signaling_url: String,
    session_id: String,
    session_token: Option<String>,
    cert_path: String,
    stun_url: Option<String>,
) -> Result<(), LuminaFfiError> {
    let (session, gate_epoch) = begin_connect_for(owner)?;

    let host_pin = relay_host_pin(&cert_path)?;
    let credential = crate::engine::ENGINE
        .lock()
        .with_session(&session, |state| state.viewer_credential.clone())
        .flatten()
        .unwrap_or_default();

    let guard = WebRtcConnectGuard {
        armed: true,
        session: session.clone(),
        disconnect_epoch: gate_epoch,
    };
    if credential.is_empty() {
        return Err(LuminaFfiError::AuthFailed);
    }
    let runtime = Arc::new(Runtime::new().map_err(|_| LuminaFfiError::ConnectionFailed)?);
    let connection = Arc::new(
        runtime
            .block_on(WebRtcConnection::connect_viewer(WebRtcConfig {
                signaling_url,
                session_id,
                session_token,
                stun_url,
            }))
            .map_err(|_| LuminaFfiError::ConnectionFailed)?,
    );

    let session_key =
        relay_viewer_handshake(&runtime, &connection, host_pin.as_ref(), &credential)?;
    let (codec, cursor_negotiated, profile) =
        negotiate_relay_viewer_intent(&runtime, &connection, &session)?;
    crate::engine::ENGINE
        .lock()
        .with_session_mut(&session, |state| {
            state.negotiated_caps.video_codec = codec;
            state.negotiated_caps.max_width = profile.max_width;
            state.negotiated_caps.max_height = profile.max_height;
            state.negotiated_caps.max_fps = profile.max_fps;
            state.negotiated_caps.bitrate_kbps = profile.bitrate_kbps;
            state.cursor_negotiated = cursor_negotiated;
        })
        .ok_or(LuminaFfiError::NotInitialized)?;

    let transport = crate::engine::ENGINE
        .lock()
        .install_transport(&session, NativeTransportKind::WebRtc)
        .ok_or(LuminaFfiError::ConnectionFailed)?;
    let published = {
        let mut registry = WEBRTC.lock();
        if let Some(state) = registry.state_for_mut(&session) {
            // Final re-validation under the same hold that publishes: a disconnect
            // that raced the handshake must win (mirrors session_api::connect).
            if state.disconnect_epoch != guard.disconnect_epoch {
                false
            } else {
                state.connection = Some(Arc::clone(&connection));
                state.runtime = Some(runtime);
                state.decryptor = Some(Arc::new(Mutex::new(Decryptor::new(&session_key))));
                state.role = Some(WebRtcRole::Viewer);
                state.transport = Some(transport.clone());
                state.displays.clear();
                state.connecting = false; // published: hand off to teardown
                true
            }
        } else {
            false
        }
    };
    if !published {
        crate::engine::close_transport_and_files(&transport);
        return Err(LuminaFfiError::ConnectionFailed);
    }
    guard.complete();
    Ok(())
}

/// The pin from the local pairing authenticates the host behind the relay:
/// the bound handshake checks its certificate and signature and binds both
/// DTLS fingerprints. Only a pairing without a host identity (a browser
/// screen, whose host is a web page) passes an empty path and runs the
/// unbound handshake; a path that cannot be read fails closed.
fn relay_host_pin(cert_path: &str) -> Result<Option<lumina_transport::HostPin>, LuminaFfiError> {
    Ok(if cert_path.is_empty() {
        None
    } else {
        Some(lumina_transport::HostPin::from_file(std::path::Path::new(
            cert_path,
        ))?)
    })
}

/// No static or empty-secret downgrade is permitted for a relay session.
/// The supplied credential must come from a local pairing, not signaling.
/// Returns the per-session video key.
fn relay_viewer_handshake(
    runtime: &Runtime,
    connection: &Arc<WebRtcConnection>,
    host_pin: Option<&lumina_transport::HostPin>,
    credential: &[u8],
) -> Result<[u8; 32], LuminaFfiError> {
    // Real client handshake over the control data channel — same wire
    // format as the browser path (app/web/src/native-handshake.js):
    // X25519 ECDHE + credential-bound proofs, video key from the
    // derived session secret instead of password_video_key("").
    let handshake = async {
        match host_pin {
            Some(pin) => {
                lumina_transport::client_handshake_webrtc_pinned(
                    connection.as_ref(),
                    credential,
                    pin,
                )
                .await
            }
            None => {
                let mut io = lumina_transport::WebRtcHandshakeIo {
                    connection: connection.as_ref(),
                };
                lumina_transport::handshake::client_handshake_io(&mut io, credential).await
            }
        }
    };
    let secret = runtime.block_on(handshake).map_err(|error| {
        tracing::warn!("webrtc relay viewer: E2EE handshake rejected by host: {error}");
        LuminaFfiError::from(error)
    })?;
    Ok(secret.key(LABEL_VIDEO_S2C))
}

/// Agrees on codec, cursor and stream profile with the host, closing the
/// connection when no decodable agreement is reached.
fn negotiate_relay_viewer_intent(
    runtime: &Runtime,
    connection: &Arc<WebRtcConnection>,
    session: &crate::engine::SessionLease,
) -> Result<
    (
        lumina_core::capabilities::VideoCodec,
        bool,
        lumina_core::control::StreamConfigPayload,
    ),
    LuminaFfiError,
> {
    let requested = crate::engine::ENGINE
        .lock()
        .with_session(session, |state| {
            let caps = &state.negotiated_caps;
            lumina_core::control::StreamConfigPayload {
                max_width: caps.max_width,
                max_height: caps.max_height,
                bitrate_kbps: caps.bitrate_kbps,
                max_fps: caps.max_fps,
                color_space: "SRGB".into(),
            }
        })
        .ok_or(LuminaFfiError::NotInitialized)?;
    let mut io = lumina_transport::WebRtcHandshakeIo {
        connection: connection.as_ref(),
    };
    let (codec, cursor_negotiated, profile) = match runtime.block_on(
        lumina_transport::session_intent::client_with_cursor_codec_and_profile(&mut io, requested),
    ) {
        Ok(negotiated) => negotiated,
        Err(error) => {
            runtime.block_on(connection.close());
            return Err(LuminaFfiError::NegotiationFailed(error.to_string()));
        }
    };
    #[cfg(feature = "software-decode")]
    if let Err(error) = lumina_decode::VideoDecoder::try_new(codec) {
        runtime.block_on(connection.close());
        return Err(LuminaFfiError::NegotiationFailed(format!(
            "This viewer cannot decode the computer's selected {codec:?} encoder: {error}"
        )));
    }
    Ok((codec, cursor_negotiated, profile))
}

/// Tear down only the WebRTC state owned by one native viewer session. This is
/// called before the engine registry invalidates that lease; keeping the
/// operation lease-specific prevents replacement sessions from being closed.
pub(crate) fn disconnect_for_session(session: &crate::engine::SessionLease) {
    let transport = WEBRTC.lock().disconnect(session);
    if let Some(transport) = transport {
        crate::engine::close_transport_and_files(&transport);
    }
}

pub(crate) fn stop_pumps_for(session: &crate::engine::SessionLease) {
    let registry = WEBRTC.lock();
    if let Some(state) = registry.state_for(session) {
        if let Some(stop) = &state.encoded_pump_stop {
            stop.stop();
        }
        if let Some(stop) = &state.control_pump_stop {
            stop.stop();
        }
    }
}

#[cfg(test)]
mod tests;

#[cfg(test)]
mod display_reply_tests {
    use super::*;

    #[test]
    fn overlapping_calls_share_one_catalog_and_an_old_timeout_cannot_retire_a_new_query() {
        let mut replies = DisplayReplies::default();
        let first = replies.join().unwrap();
        let concurrent = replies.join().unwrap();
        assert!(first.send_request);
        assert!(!concurrent.send_request);
        assert!(Arc::ptr_eq(&first.request, &concurrent.request));

        let displays = vec![LuminaDisplay {
            index: 1,
            width: 640,
            height: 480,
            name: "Shared screen".into(),
            primary: true,
        }];
        replies.complete(&displays);
        assert_eq!(first.response.try_recv().unwrap()[0].name, "Shared screen");
        assert_eq!(concurrent.response.try_recv().unwrap()[0].width, 640);

        let replacement = replies.join().unwrap();
        replies.cancel(&first.request);
        replies.complete(&displays);
        assert!(replacement.send_request);
        assert_eq!(replacement.response.try_recv().unwrap()[0].index, 1);
    }
}
