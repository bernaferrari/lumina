use lumina_core::control::{
    ControlMessage, FileStartPayload, MSG_AUDIO_FRAME, MSG_CHAT, MSG_CLIPBOARD, MSG_COLLAB_CURSOR,
    MSG_COLLAB_PARTICIPANT, MSG_DIR_LIST, MSG_DISPLAY_LIST, MSG_FILE_ACK, MSG_FILE_CHUNK,
    MSG_FILE_START,
};
use lumina_core::file_browser::{open_download_file, DirListPayload};
use lumina_core::file_transfer::{
    finish_transfer, register_incoming_transfer, transfer_total_bytes, write_incoming_chunk,
    FileChunker,
};
use lumina_crypto::{password_video_key, Decryptor, Encryptor, LABEL_VIDEO_S2C};
#[cfg(all(feature = "webrtc", not(feature = "str0m-webrtc")))]
use lumina_transport::server_handshake_webrtc;
#[cfg(feature = "str0m-webrtc")]
use lumina_transport::str0m_webrtc::{
    Str0mConfig as WebRtcConfig, Str0mConnection as WebRtcConnection,
};
// Both WebRTC backends reject data-channel sends above 64 KiB (SCTP max
// message size); file chunks must respect it. Video frames are fragmented by
// the transport itself (lumina_transport::video_fragment) and reassembled in
// the receive pumps below.
use lumina_transport::video_fragment::FrameReassembler;
#[cfg(all(feature = "webrtc", not(feature = "str0m-webrtc")))]
use lumina_transport::webrtc::{WebRtcConfig, WebRtcConnection};
use parking_lot::Mutex;
use std::collections::HashMap;
use std::sync::Arc;
use std::thread;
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

#[derive(Clone, Copy, PartialEq, Eq)]
enum WebRtcRole {
    Viewer,
    Host,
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
    displays: Vec<LuminaDisplay>,
    /// Viewer-side request/reply slot: the control pump completes it when the
    /// MSG_DISPLAY_LIST reply to a fetch_displays() request arrives.
    pending_display_response: Option<std::sync::mpsc::Sender<Vec<LuminaDisplay>>>,
    /// In-flight connect guard: distinguishes "a connect handshake is running"
    /// from "connected" so concurrent connects cannot both pass the gate below.
    connecting: bool,
    /// Bumped by every [webrtc_disconnect] so a handshake still in flight
    /// refuses to publish stale state (mirrors ENGINE.disconnect_epoch).
    disconnect_epoch: u64,
    /// Viewer-side request/reply slot: the control pump completes it when the
    /// MSG_DIR_LIST reply to a fetch_remote_directory() request arrives.
    pending_directory_response: Option<std::sync::mpsc::Sender<DirListPayload>>,
    clipboard_callback: Option<Arc<dyn ClipboardCallback>>,
    file_callback: Option<Arc<dyn FileTransferCallback>>,
    collab_callback: Option<Arc<dyn CollabCallback>>,
    audio_callback: Option<Arc<dyn AudioCallback>>,
    chat_callback: Option<Arc<dyn ChatCallback>>,
    transport: Option<TransportLease>,
    /// Cancellation flag for the running encoded-frame pump, if any.
    /// `webrtc_stop_encoded_frame_pump` sets it; starting a pump again
    /// replaces it (retiring any straggler loop).
    encoded_pump_stop: Option<Arc<std::sync::atomic::AtomicBool>>,
    /// Cancellation flag for the running control pump, if any.
    control_pump_stop: Option<Arc<std::sync::atomic::AtomicBool>>,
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
            displays: Vec::new(),
            pending_display_response: None,
            pending_directory_response: None,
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
        self.connection = None;
        self.runtime = None;
        self.decryptor = None;
        self.encryptor = None;
        self.role = None;
        self.displays.clear();
        self.pending_display_response = None;
        self.pending_directory_response = None;
        self.clipboard_callback = None;
        self.file_callback = None;
        self.collab_callback = None;
        self.audio_callback = None;
        self.chat_callback = None;
        self.encoded_pump_stop = None;
        self.control_pump_stop = None;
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
    session: crate::engine::SessionLease,
    disconnect_epoch: u64,
}

impl Drop for WebRtcConnectGuard {
    fn drop(&mut self) {
        if let Some(state) = WEBRTC.lock().state_for_mut(&self.session) {
            if state.disconnect_epoch == self.disconnect_epoch {
                state.connecting = false;
            }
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

fn begin_connect() -> Result<(crate::engine::SessionLease, u64), LuminaFfiError> {
    let session = active_session()?;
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
    let transport = WEBRTC
        .lock()
        .state_for(&session)
        .and_then(|state| state.connection.as_ref().zip(state.transport.as_ref()))
        .map(|(_, transport)| transport.clone());
    transport.is_some_and(|transport| crate::engine::transport_is_current(&transport))
}

pub(crate) fn get_displays() -> Vec<LuminaDisplay> {
    let Ok(session) = active_session() else {
        return Vec::new();
    };
    WEBRTC
        .lock()
        .state_for(&session)
        .map(|state| state.displays.clone())
        .unwrap_or_default()
}

pub(crate) fn send_control(message: ControlMessage) -> Result<(), LuminaFfiError> {
    let session = active_session()?;
    send_control_for(&session, message)
}

fn send_control_for(
    session: &crate::engine::SessionLease,
    message: ControlMessage,
) -> Result<(), LuminaFfiError> {
    // Clone the Arcs out under a short lock: holding WEBRTC across block_on
    // serializes every input event and clipboard dispatch behind one send.
    let payload = message.encode();
    let (connection, runtime, transport) = {
        let registry = WEBRTC.lock();
        let state = registry
            .state_for(session)
            .ok_or(LuminaFfiError::NotInitialized)?;
        let connection = state
            .connection
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let runtime = state
            .runtime
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let transport = state
            .transport
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        (connection, runtime, transport)
    };
    if !crate::engine::transport_is_current(&transport) {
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
    let session = active_session()?;
    let response = {
        let mut registry = WEBRTC.lock();
        let state = registry
            .state_for_mut(&session)
            .ok_or(LuminaFfiError::NotInitialized)?;
        if state.connection.is_none() {
            return Err(LuminaFfiError::NotInitialized);
        }
        let (sender, response) = std::sync::mpsc::channel();
        state.pending_display_response = Some(sender);
        response
    };
    let displays = response
        .recv_timeout(std::time::Duration::from_secs(3))
        .map_err(|_| {
            if let Some(state) = WEBRTC.lock().state_for_mut(&session) {
                state.pending_display_response.take();
            }
            LuminaFfiError::Transport
        })?;
    if let Some(state) = WEBRTC.lock().state_for_mut(&session) {
        state.displays = displays.clone();
    }
    Ok(displays)
}

/// Viewer-side remote-finder request over the WebRTC control channel: the
/// control pump completes the reply slot when the MSG_DIR_LIST response
/// arrives (mirrors fetch_displays() above and the QUIC engine path).
pub(crate) fn fetch_remote_directory(
    path: String,
) -> Result<lumina_core::file_browser::DirListPayload, LuminaFfiError> {
    let session = active_session()?;
    let response = {
        let mut registry = WEBRTC.lock();
        let state = registry
            .state_for_mut(&session)
            .ok_or(LuminaFfiError::NotInitialized)?;
        if state.connection.is_none() {
            return Err(LuminaFfiError::NotInitialized);
        }
        let (sender, response) = std::sync::mpsc::channel();
        state.pending_directory_response = Some(sender);
        response
    };
    if let Err(error) = send_control_for(&session, ControlMessage::list_dir(path)) {
        if let Some(state) = WEBRTC.lock().state_for_mut(&session) {
            state.pending_directory_response = None;
        }
        return Err(error);
    }
    response
        .recv_timeout(std::time::Duration::from_secs(3))
        .map_err(|_| {
            if let Some(state) = WEBRTC.lock().state_for_mut(&session) {
                state.pending_directory_response.take();
            }
            LuminaFfiError::Transport
        })
}

#[uniffi::export]
pub fn webrtc_connect_viewer(
    signaling_url: String,
    session_id: String,
    session_token: Option<String>,
    cert_path: String,
    stun_url: Option<String>,
) -> Result<(), LuminaFfiError> {
    let (session, gate_epoch) = begin_connect()?;

    let _ = cert_path; // host auth comes from the relay session; E2EE key is credential-derived
    let credential = crate::engine::ENGINE
        .lock()
        .with_session(&session, |state| state.viewer_credential.clone())
        .flatten()
        .unwrap_or_default();

    let guard = WebRtcConnectGuard {
        session: session.clone(),
        disconnect_epoch: gate_epoch,
    };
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

    // Authenticated E2EE handshake when a viewer credential is present (same
    // wire format as the browser path in app/web/src/native-handshake.js);
    // the static password-video-key fallback applies ONLY when no credential
    // was provided (documented ECDHE-only / direct-LAN degradation).
    let session_key = if credential.is_empty() {
        // Legacy/static fallback: only when the caller never provided a
        // credential (documented direct/LAN degradation).
        password_video_key(&credential)
    } else {
        #[cfg(feature = "str0m-webrtc")]
        {
            // str0m backend has no HandshakeIo adapter yet: fail closed rather
            // than silently downgrade an authenticated session to the static
            // password key (mirrors webrtc_connect_host).
            let _ = &connection;
            tracing::warn!("webrtc relay viewer: E2EE handshake unsupported on str0m backend");
            return Err(LuminaFfiError::AuthFailed);
        }
        #[cfg(all(feature = "webrtc", not(feature = "str0m-webrtc")))]
        {
            // Real client handshake over the control data channel — same wire
            // format as the browser path (app/web/src/native-handshake.js):
            // X25519 ECDHE + credential-bound proofs, video key from the
            // derived session secret instead of password_video_key("").
            let mut io = lumina_transport::WebRtcHandshakeIo {
                connection: connection.as_ref(),
            };
            let secret = runtime
                .block_on(lumina_transport::handshake::client_handshake_io(
                    &mut io,
                    &credential,
                ))
                .map_err(|error| {
                    tracing::warn!("webrtc relay viewer: E2EE handshake rejected by host: {error}");
                    LuminaFfiError::AuthFailed
                })?;
            secret.key(LABEL_VIDEO_S2C)
        }
    };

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
        crate::engine::ENGINE.lock().close_transport(&transport);
        return Err(LuminaFfiError::ConnectionFailed);
    }
    std::mem::forget(guard);
    Ok(())
}

// A versioned envelope keeps this ABI stable while keeping host credentials
// connection-local. Plain signaling tokens retain legacy behavior.
#[derive(serde::Deserialize)]
#[serde(rename_all = "camelCase")]
struct HostSessionAuthorization {
    lumina_host_auth: u8,
    session_token: Option<String>,
    credential: String,
}

fn host_session_authorization(
    token: Option<String>,
) -> Result<(Option<String>, Vec<u8>), LuminaFfiError> {
    if let Some(encoded) = token.as_deref().filter(|value| value.starts_with('{')) {
        let auth: HostSessionAuthorization =
            serde_json::from_str(encoded).map_err(|_| LuminaFfiError::AuthFailed)?;
        if auth.lumina_host_auth != 1 || auth.credential.is_empty() {
            return Err(LuminaFfiError::AuthFailed);
        }
        Ok((auth.session_token, auth.credential.into_bytes()))
    } else {
        Ok((token, crate::host::host_session_credential()))
    }
}

#[uniffi::export]
pub fn webrtc_connect_host(
    signaling_url: String,
    session_id: String,
    session_token: Option<String>,
    stun_url: Option<String>,
) -> Result<(), LuminaFfiError> {
    let (session_token, credential) = host_session_authorization(session_token)?;
    let (session, gate_epoch) = begin_connect()?;

    let guard = WebRtcConnectGuard {
        session: session.clone(),
        disconnect_epoch: gate_epoch,
    };
    let runtime = Arc::new(Runtime::new().map_err(|_| LuminaFfiError::ConnectionFailed)?);
    let rtc_config = WebRtcConfig {
        signaling_url,
        session_id,
        session_token,
        stun_url,
    };
    #[cfg(feature = "str0m-webrtc")]
    let connection = Arc::new(
        runtime
            .block_on(WebRtcConnection::connect_host(
                rtc_config,
                "0.0.0.0:0".parse().expect("valid socket addr"),
            ))
            .map_err(|_| LuminaFfiError::ConnectionFailed)?,
    );
    #[cfg(not(feature = "str0m-webrtc"))]
    let connection = Arc::new(
        runtime
            .block_on(WebRtcConnection::connect_host(rtc_config))
            .map_err(|_| LuminaFfiError::ConnectionFailed)?,
    );

    // Authenticated E2EE handshake before any control traffic is accepted:
    // an unauthenticated peer must never reach the input/file/clipboard loop
    // (mirrors relay_host.rs / the QUIC host in host.rs). The connection is
    // published only AFTER the handshake succeeds so a rejection cannot leave
    // a stale "connected" WEBRTC state behind.
    let video_key = {
        #[cfg(feature = "str0m-webrtc")]
        {
            // str0m backend has no HandshakeIo adapter yet: fail closed rather
            // than run the control loop unauthenticated.
            tracing::warn!("webrtc relay host: handshake unsupported on str0m backend");
            return Err(LuminaFfiError::AuthFailed);
        }
        #[cfg(all(feature = "webrtc", not(feature = "str0m-webrtc")))]
        match runtime.block_on(server_handshake_webrtc(connection.as_ref(), &credential)) {
            Ok(secret) => secret.key(LABEL_VIDEO_S2C),
            Err(_) => {
                tracing::warn!("webrtc relay host: E2EE handshake rejected viewer");
                return Err(LuminaFfiError::AuthFailed);
            }
        }
    };

    let transport = crate::engine::ENGINE
        .lock()
        .install_transport(&session, NativeTransportKind::WebRtc)
        .ok_or(LuminaFfiError::ConnectionFailed)?;
    let published = {
        let mut registry = WEBRTC.lock();
        if let Some(state) = registry.state_for_mut(&session) {
            // Final re-validation under the same hold that publishes: a disconnect
            // that raced connect/handshake must win (mirrors session_api::connect).
            if state.disconnect_epoch != guard.disconnect_epoch {
                false
            } else {
                state.connection = Some(connection.clone());
                state.runtime = Some(runtime.clone());
                state.decryptor = None;
                state.encryptor = Some(Arc::new(Mutex::new(Encryptor::new(&video_key))));
                state.role = Some(WebRtcRole::Host);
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
        crate::engine::ENGINE.lock().close_transport(&transport);
        return Err(LuminaFfiError::ConnectionFailed);
    }
    std::mem::forget(guard);

    thread::spawn(move || {
        runtime.block_on(run_webrtc_host_control_loop(connection, transport));
    });
    Ok(())
}

async fn run_webrtc_host_control_loop(
    connection: Arc<WebRtcConnection>,
    transport: TransportLease,
) {
    use lumina_core::control::{
        MSG_CLIPBOARD, MSG_CURTAIN, MSG_FILE_ACK, MSG_FILE_CHUNK, MSG_FILE_DOWNLOAD_REQUEST,
        MSG_FILE_START, MSG_INPUT, MSG_LIST_DIR, MSG_LIST_DISPLAYS, MSG_SELECT_DISPLAY,
        MSG_STREAM_CONFIG, MSG_SWITCH_SIDES,
    };
    use lumina_core::file_transfer::{
        finish_transfer, register_incoming_transfer, transfer_written_bytes, write_incoming_chunk,
    };
    loop {
        if !crate::engine::transport_is_current(&transport)
            || WEBRTC.lock().state_for_transport(&transport).is_none()
        {
            break;
        }
        let payload = match connection.recv_control().await {
            Ok(bytes) => bytes,
            Err(_) => break,
        };
        if !crate::engine::transport_is_current(&transport)
            || WEBRTC.lock().state_for_transport(&transport).is_none()
        {
            break;
        }
        let message = match ControlMessage::decode(&payload) {
            Ok(message) => message,
            Err(_) => continue,
        };

        match message.kind {
            MSG_LIST_DISPLAYS => {
                let displays = WEBRTC
                    .lock()
                    .state_for_transport(&transport)
                    .map(|state| state.displays.clone())
                    .unwrap_or_default();
                if !displays.is_empty() {
                    let converted = displays
                        .iter()
                        .map(|display| lumina_core::control::DisplayInfo {
                            index: usize::try_from(display.index).unwrap_or(0),
                            width: display.width,
                            height: display.height,
                            name: display.name.clone(),
                            primary: display.primary,
                        })
                        .collect::<Vec<_>>();
                    let _ = connection
                        .send_control(&ControlMessage::display_list(&converted).encode())
                        .await;
                }
            }
            MSG_CLIPBOARD => {
                if let Ok(payload) = message.parse_clipboard() {
                    if let Some(callback) = WEBRTC
                        .lock()
                        .state_for_transport(&transport)
                        .and_then(|state| state.clipboard_callback.clone())
                    {
                        crate::dispatch_clipboard_payload(&callback, payload);
                    }
                }
            }
            MSG_INPUT => {
                if let Ok(json) = message.parse_input_json() {
                    // Reverse control active: stop injecting input locally.
                    if !crate::host::host_switched_sides() {
                        crate::host::host_forward_input(json);
                    }
                }
            }
            MSG_SWITCH_SIDES => {
                crate::host::host_apply_switch_sides();
            }
            MSG_SELECT_DISPLAY => match message.parse_select_display_index() {
                Ok(index) => {
                    // Same shared app-host capture state as the QUIC host
                    // path: the app-side capture loop polls
                    // host_selected_display() and retargets its screen.
                    // Without a published display list (the usual app-host
                    // case) the app validates the index against its real
                    // displays when it applies the selection.
                    let display_count = WEBRTC
                        .lock()
                        .state_for_transport(&transport)
                        .map(|state| state.displays.len())
                        .unwrap_or(0);
                    if crate::host::display_selection_is_valid(index, display_count) {
                        crate::host::host_apply_selected_display(index);
                    } else {
                        tracing::warn!(
                            "rejecting out-of-range display selection {index} (have {display_count})"
                        );
                    }
                }
                Err(_) => tracing::warn!("invalid display selection on webrtc host"),
            },
            MSG_STREAM_CONFIG => {
                if let Ok(config) = message.parse_stream_config() {
                    crate::host::host_apply_stream_config(
                        config.max_width,
                        config.max_height,
                        config.bitrate_kbps,
                        config.max_fps,
                        &config.color_space,
                    );
                }
            }
            MSG_CURTAIN => {
                if let Ok(enabled) = message.parse_curtain() {
                    crate::host::host_apply_curtain(enabled);
                }
            }
            MSG_FILE_START => {
                if let Ok(start) = message.parse_file_start() {
                    if let Ok(path) = register_incoming_transfer(&start) {
                        tracing::info!(
                            "webrtc relay host receiving {} -> {}",
                            start.transfer_id,
                            path.display()
                        );
                    }
                }
            }
            MSG_FILE_CHUNK => {
                if let Ok((transfer_id, offset, eof, data)) = message.parse_file_chunk() {
                    // ACK the durable offset only. On write failure we do
                    // NOT fabricate progress — the sender keeps its real
                    // offset and EOF completeness is enforced by finish_transfer.
                    let bytes_received = match write_incoming_chunk(&transfer_id, offset, &data) {
                        Ok(received) => received,
                        Err(error) => {
                            tracing::warn!("webrtc relay host file chunk failed: {error}");
                            transfer_written_bytes(&transfer_id).unwrap_or(0)
                        }
                    };
                    let _ = connection
                        .send_control(
                            &ControlMessage::file_ack(&transfer_id, bytes_received).encode(),
                        )
                        .await;
                    if eof {
                        if let Some(path) = finish_transfer(&transfer_id) {
                            tracing::info!(
                                "webrtc relay host file complete {transfer_id} -> {}",
                                path.display()
                            );
                        }
                    }
                }
            }
            MSG_FILE_ACK => {}
            MSG_LIST_DIR => {
                if let Ok(request) = message.parse_list_dir() {
                    let listing = lumina_core::file_browser::list_directory(&request.path);
                    let _ = connection
                        .send_control(&ControlMessage::dir_list(&listing).encode())
                        .await;
                }
            }
            MSG_FILE_DOWNLOAD_REQUEST => {
                if let Ok(request) = message.parse_file_download_request() {
                    tracing::info!("webrtc relay host serving download {}", request.path);
                    // Stream the transfer on its own task: the control loop must
                    // keep servicing input/clipboard/dir-lists while chunks flow.
                    // Chunks serialize on the connection's internal send lock, so
                    // interleaved control messages stay well-formed.
                    let task_connection = Arc::clone(&connection);
                    let path = request.path;
                    let transfer_id = request.transfer_id;
                    tokio::spawn(async move {
                        webrtc_send_file_download(&task_connection, &path, &transfer_id).await;
                    });
                }
            }
            _ => {}
        }
    }
}

/// Serves a viewer-initiated download over the WebRTC control channel:
/// announces FILE_START then streams FILE_CHUNK payloads until EOF
/// (mirrors host-agent file_ops::send_file_over_webrtc). The viewer side
/// registers via register_incoming_transfer and ACKs the durable written
/// offset, so EOF completeness is enforced by finish_transfer there.
async fn webrtc_send_file_download(
    connection: &WebRtcConnection,
    requested_path: &str,
    transfer_id: &str,
) {
    let (mut file, file_name, total_bytes) = match open_download_file(requested_path) {
        Ok(opened) => opened,
        Err(error) => {
            tracing::warn!("webrtc host download rejected {requested_path}: {error}");
            return;
        }
    };
    let _ = connection
        .send_control(
            &ControlMessage::file_start(&FileStartPayload {
                transfer_id: transfer_id.to_string(),
                file_name,
                total_bytes,
                direction: "DOWNLOAD".to_string(),
                remote_path: None,
            })
            .encode(),
        )
        .await;

    // eof is read-driven (one chunk of lookahead inside FileChunker), never
    // derived from `total_bytes`, so a file that grew or shrank after open
    // can neither truncate a "complete" transfer nor end without an eof
    // chunk. A FILE_CHUNK message is 9 (frame) + ~14 id/offset/eof + data
    // bytes; the encoded message must stay under the SCTP max (webrtc-rs
    // rejects larger sends), so the raw chunk budget is smaller than the
    // QUIC-path constant.
    let mut chunker = FileChunker::new(63 * 1024);
    loop {
        let (offset, eof, chunk) = match chunker.next_chunk(&mut file) {
            Ok(Some(chunk)) => chunk,
            Ok(None) => break,
            Err(error) => {
                tracing::warn!("webrtc host download read failed: {error}");
                break;
            }
        };
        let _ = connection
            .send_control(&ControlMessage::file_chunk(transfer_id, offset, chunk, eof).encode())
            .await;
    }
}

pub(crate) fn host_send_video(encoded: &[u8]) -> Result<(), LuminaFfiError> {
    // Oversized frames (large keyframes) are fragmented inside
    // WebRtcConnection::send_video, so no frame is dropped for size anymore.
    let session = active_session()?;
    let (connection, runtime, transport) = {
        let registry = WEBRTC.lock();
        let state = registry
            .state_for(&session)
            .ok_or(LuminaFfiError::NotInitialized)?;
        if state.role != Some(WebRtcRole::Host) {
            return Err(LuminaFfiError::NotInitialized);
        }
        let connection = state
            .connection
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let runtime = state
            .runtime
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let transport = state
            .transport
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        (connection, runtime, transport)
    };
    if !crate::engine::transport_is_current(&transport) {
        return Err(LuminaFfiError::NotInitialized);
    }
    runtime
        .block_on(connection.send_video(encoded))
        .map_err(|_| LuminaFfiError::Transport)
}

#[uniffi::export]
pub fn webrtc_disconnect() {
    let Ok(session) = active_session() else {
        return;
    };
    disconnect_for_session(&session);
}

/// Tear down only the WebRTC state owned by one native viewer session. This is
/// called before the engine registry invalidates that lease; keeping the
/// operation lease-specific prevents replacement sessions from being closed.
pub(crate) fn disconnect_for_session(session: &crate::engine::SessionLease) {
    let transport = WEBRTC.lock().disconnect(session);
    if let Some(transport) = transport {
        crate::engine::ENGINE.lock().close_transport(&transport);
    }
}

#[uniffi::export]
pub fn webrtc_is_connected() -> bool {
    is_connected()
}

#[uniffi::export]
pub fn webrtc_send_input(serialized: String) -> Result<(), LuminaFfiError> {
    send_control(ControlMessage::input(&serialized))
}

#[uniffi::export]
pub fn webrtc_start_encoded_frame_pump(
    callback: Box<dyn EncodedPacketCallback>,
    metrics_callback: Box<dyn MetricsCallback>,
) {
    let Ok(session) = active_session() else {
        return;
    };
    let (connection, runtime, decryptor, transport, stop, video_rx) = {
        let mut registry = WEBRTC.lock();
        let Some(state) = registry.state_for_mut(&session) else {
            return;
        };
        let Some(connection) = state.connection.clone() else {
            return;
        };
        // Single active consumer: claim the connection's video receiver
        // before installing a new stop flag, so a rejected second start
        // cannot orphan the running pump's cancellation flag.
        let video_rx = match connection.take_video_receiver() {
            Ok(receiver) => receiver,
            Err(error) => {
                tracing::warn!("webrtc encoded-frame pump not started: {error}");
                return;
            }
        };
        let stop = Arc::new(std::sync::atomic::AtomicBool::new(false));
        state.encoded_pump_stop = Some(Arc::clone(&stop));
        (
            connection,
            state.runtime.clone(),
            state.decryptor.clone(),
            state.transport.clone(),
            stop,
            video_rx,
        )
    };
    let Some(runtime) = runtime else { return };
    let Some(transport) = transport else { return };
    let callback: Arc<dyn EncodedPacketCallback> = Arc::from(callback);
    let metrics_callback: Arc<dyn MetricsCallback> = Arc::from(metrics_callback);

    // Preserve encoded packet order. Replacing a pending interframe breaks the
    // decoder's reference chain, so use bounded backpressure instead.
    let (packet_tx, mut packet_rx) =
        mpsc::channel(lumina_transport::latest::ENCODED_QUEUE_CAPACITY);
    let metrics_connection = connection;
    let receive_transport = transport.clone();

    thread::spawn(move || {
        let mut video_rx = video_rx;
        // Oversized frames arrive as SCTP-sized chunks; stitch them back
        // together before decoding so the decoder sees whole packets.
        let mut reassembler = FrameReassembler::default();
        runtime.block_on(async move {
            let mut needs_keyframe = true;
            loop {
                if stop.load(std::sync::atomic::Ordering::SeqCst) {
                    tracing::info!("webrtc encoded-frame pump stopped by request");
                    break;
                }
                if !crate::engine::transport_is_current(&receive_transport) {
                    break;
                }
                let encoded = match video_rx.recv().await {
                    Some(bytes) => bytes,
                    None => break,
                };
                if !crate::engine::transport_is_current(&receive_transport) {
                    break;
                }
                let encoded = match reassembler.push(encoded) {
                    Some(frame) => frame,
                    None => continue,
                };
                let mut packet = match lumina_core::protocol::VideoPacket::decode(&encoded) {
                    Ok(packet) => packet,
                    Err(_) => {
                        needs_keyframe = true;
                        continue;
                    }
                };
                if let Some(decryptor) = decryptor.as_ref() {
                    if !viewer_pump::maybe_decrypt_packet(&mut packet, decryptor) {
                        needs_keyframe = true;
                        continue;
                    }
                } else if packet.encrypted {
                    needs_keyframe = true;
                    continue;
                }
                if !lumina_transport::latest::accept_encoded_frame(
                    &mut needs_keyframe,
                    packet.keyframe,
                ) {
                    continue;
                }
                if packet_tx.send(packet).await.is_err() {
                    break;
                }
            }
        });
    });

    thread::spawn(move || {
        let mut sampler = StreamMetricsSampler::new(0.0);
        let mut last_timestamp = None;

        while let Some(packet) = packet_rx.blocking_recv() {
            if !crate::engine::transport_is_current(&transport) {
                break;
            }
            sampler.record_queue_depth(
                packet_rx.len(),
                lumina_transport::latest::ENCODED_QUEUE_CAPACITY,
            );
            if last_timestamp.is_some_and(|last| packet.timestamp_us <= last) {
                continue;
            }
            last_timestamp = Some(packet.timestamp_us);
            sampler.set_latency_ms(metrics_connection.rtt_ms());
            sampler.record_frame(packet.timestamp_us, packet.payload.len());
            callback.on_packet(LuminaEncodedPacket {
                width: packet.width,
                height: packet.height,
                timestamp_us: packet.timestamp_us,
                keyframe: packet.keyframe,
                payload: packet.payload,
            });

            if let Some(snapshot) = sampler.maybe_snapshot(15) {
                metrics_callback.on_metrics(snapshot.into());
            }
        }
    });
}

#[uniffi::export]
pub fn webrtc_start_frame_pump(
    frame_callback: Box<dyn FrameCallback>,
    metrics_callback: Box<dyn MetricsCallback>,
) {
    let Ok(session) = active_session() else {
        return;
    };
    let (connection, runtime, decryptor, transport, stop, video_rx) = {
        let mut registry = WEBRTC.lock();
        let Some(state) = registry.state_for_mut(&session) else {
            return;
        };
        let Some(connection) = state.connection.clone() else {
            return;
        };
        // Single active consumer (see webrtc_start_encoded_frame_pump): the
        // receiver is claimed before anything is published so a rejected
        // second start leaves the running pump untouched.
        let video_rx = match connection.take_video_receiver() {
            Ok(receiver) => receiver,
            Err(error) => {
                tracing::warn!("webrtc frame pump not started: {error}");
                return;
            }
        };
        let stop = Arc::new(std::sync::atomic::AtomicBool::new(false));
        state.encoded_pump_stop = Some(Arc::clone(&stop));
        (
            connection,
            state.runtime.clone(),
            state.decryptor.clone(),
            state.transport.clone(),
            stop,
            video_rx,
        )
    };
    let Some(runtime) = runtime else { return };
    let Some(transport) = transport else { return };
    let frame_callback: Arc<dyn FrameCallback> = Arc::from(frame_callback);
    let metrics_callback: Arc<dyn MetricsCallback> = Arc::from(metrics_callback);

    #[cfg(not(feature = "software-decode"))]
    {
        let _ = (
            connection,
            runtime,
            decryptor,
            transport,
            frame_callback,
            metrics_callback,
            video_rx,
            stop,
        );
        tracing::warn!("webrtc_start_frame_pump requires software-decode feature");
        return;
    }

    #[cfg(feature = "software-decode")]
    thread::spawn(move || {
        let Some(negotiated_codec) = crate::ENGINE
            .lock()
            .with_session(&session, |state| state.negotiated_caps.video_codec)
        else {
            return;
        };
        let Ok(mut decoder) = VideoDecoder::try_new(negotiated_codec) else {
            tracing::error!(
                "failed to create webrtc software {:?} decoder",
                negotiated_codec
            );
            return;
        };
        let mut pump_state = viewer_pump::DecodePumpState::for_session(transport.session());
        let mut video_rx = video_rx;
        // Reassemble SCTP-sized chunks back into whole frames before decode
        // (mirrors the encoded-frame pump above).
        let mut reassembler = FrameReassembler::default();
        runtime.block_on(async move {
            loop {
                if stop.load(std::sync::atomic::Ordering::SeqCst) {
                    tracing::info!("webrtc frame pump stopped by request");
                    break;
                }
                if !crate::engine::transport_is_current(&transport) {
                    break;
                }
                let encoded = match video_rx.recv().await {
                    Some(bytes) => bytes,
                    None => break,
                };
                if !crate::engine::transport_is_current(&transport) {
                    break;
                }
                let encoded = match reassembler.push(encoded) {
                    Some(frame) => frame,
                    None => continue,
                };
                let mut packet = match lumina_core::protocol::VideoPacket::decode(&encoded) {
                    Ok(packet) => packet,
                    Err(_) => continue,
                };
                viewer_pump::process_video_packet(
                    &mut packet,
                    decryptor.as_deref(),
                    &mut decoder,
                    &frame_callback,
                    Some(&metrics_callback),
                    &mut pump_state,
                    connection.rtt_ms(),
                );
            }
        });
    });
}

#[uniffi::export]
pub fn webrtc_start_control_pump(
    clipboard_callback: Box<dyn ClipboardCallback>,
    file_callback: Box<dyn FileTransferCallback>,
    collab_callback: Box<dyn CollabCallback>,
    audio_callback: Box<dyn AudioCallback>,
    chat_callback: Box<dyn ChatCallback>,
) {
    let Ok(session) = active_session() else {
        return;
    };
    let clipboard_callback: Arc<dyn ClipboardCallback> = Arc::from(clipboard_callback);
    let file_callback: Arc<dyn FileTransferCallback> = Arc::from(file_callback);
    let collab_callback: Arc<dyn CollabCallback> = Arc::from(collab_callback);
    let audio_callback: Arc<dyn AudioCallback> = Arc::from(audio_callback);
    let chat_callback: Arc<dyn ChatCallback> = Arc::from(chat_callback);
    let (connection, runtime, transport, stop) = {
        let mut registry = WEBRTC.lock();
        let Some(state) = registry.state_for_mut(&session) else {
            return;
        };
        state.clipboard_callback = Some(clipboard_callback);
        state.file_callback = Some(file_callback);
        state.collab_callback = Some(collab_callback);
        state.audio_callback = Some(audio_callback);
        state.chat_callback = Some(chat_callback);
        let stop = Arc::new(std::sync::atomic::AtomicBool::new(false));
        state.control_pump_stop = Some(Arc::clone(&stop));
        (
            state.connection.clone(),
            state.runtime.clone(),
            state.transport.clone(),
            stop,
        )
    };
    let Some(connection) = connection else { return };
    let Some(runtime) = runtime else { return };
    let Some(transport) = transport else { return };

    thread::spawn(move || {
        runtime.block_on(async move {
            #[cfg(feature = "audio-encode")]
            let mut audio_decoder = crate::audio::SessionAudioDecoder::default();

            loop {
                if stop.load(std::sync::atomic::Ordering::SeqCst) {
                    tracing::info!("webrtc control pump stopped by request");
                    break;
                }
                if !crate::engine::transport_is_current(&transport) {
                    break;
                }
                let payload = match connection.recv_control().await {
                    Ok(bytes) => bytes,
                    Err(_) => break,
                };
                // A data-channel receive can complete after disconnect. The
                // transport lease, not the process-global WEBRTC callback
                // slots, decides whether this message is still admissible.
                if !crate::engine::transport_is_current(&transport) {
                    break;
                }
                let message = match ControlMessage::decode(&payload) {
                    Ok(message) => message,
                    Err(_) => continue,
                };

                let (clipboard, file, collab, audio, chat) = {
                    let registry = WEBRTC.lock();
                    let Some(state) = registry.state_for_transport(&transport) else {
                        break;
                    };
                    (
                        state.clipboard_callback.clone(),
                        state.file_callback.clone(),
                        state.collab_callback.clone(),
                        state.audio_callback.clone(),
                        state.chat_callback.clone(),
                    )
                };

                match message.kind {
                    MSG_CLIPBOARD => {
                        if let (Some(callback), Ok(payload)) =
                            (clipboard, message.parse_clipboard())
                        {
                            crate::dispatch_clipboard_payload(&callback, payload);
                        }
                    }
                    MSG_DISPLAY_LIST => {
                        if let Ok(displays) = message.parse_display_list() {
                            let converted = displays.iter().map(crate::to_lumina_display).collect();
                            let mut registry = WEBRTC.lock();
                            let Some(state) = registry.state_for_transport_mut(&transport) else {
                                break;
                            };
                            state.displays = converted;
                            // Complete a pending fetch_displays() request.
                            if let Some(sender) = state.pending_display_response.take() {
                                let _ = sender.send(state.displays.clone());
                            }
                        }
                    }
                    MSG_COLLAB_CURSOR => {
                        if let (Some(callback), Ok(payload)) =
                            (collab, message.parse_collab_cursor())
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
                            (collab, message.parse_collab_participant())
                        {
                            callback.on_participant(
                                payload.participant_id,
                                payload.name,
                                payload.joined,
                            );
                        }
                    }
                    MSG_AUDIO_FRAME => {
                        let audio_enabled = crate::ENGINE
                            .lock()
                            .with_session(&session, |state| state.audio_enabled)
                            .unwrap_or(false);
                        if audio_enabled {
                            if let (Some(callback), Ok(payload)) =
                                (audio, message.parse_audio_frame())
                            {
                                #[cfg(feature = "audio-encode")]
                                let samples = audio_decoder.decode(
                                    payload.sample_rate,
                                    payload.channels,
                                    &payload.samples,
                                )
                                .unwrap_or(payload.samples);
                                #[cfg(not(feature = "audio-encode"))]
                                let samples = payload.samples.clone();
                                callback.on_audio_frame(
                                    payload.timestamp_us,
                                    payload.sample_rate,
                                    payload.channels,
                                    samples,
                                );
                            }
                        }
                    }
                    MSG_CHAT => {
                        if let (Some(callback), Ok(payload)) = (chat, message.parse_chat()) {
                            callback.on_chat(payload.text, payload.from_host, payload.timestamp_us);
                        }
                    }
                    MSG_FILE_START => {
                        if let Ok(start) = message.parse_file_start() {
                            if let Err(error) = register_incoming_transfer(&start) {
                                tracing::warn!(
                                    "webrtc viewer failed to register download: {error}"
                                );
                            } else if let Some(callback) = &file {
                                callback.on_progress(start.transfer_id, 0, start.total_bytes);
                            }
                        }
                    }
                    MSG_FILE_CHUNK => {
                        if let Ok((transfer_id, offset, eof, data)) = message.parse_file_chunk() {
                            match write_incoming_chunk(&transfer_id, offset, &data) {
                                Ok(received) => {
                                    if let Some(callback) = &file {
                                        let total =
                                            transfer_total_bytes(&transfer_id).unwrap_or(received);
                                        callback.on_progress(transfer_id.clone(), received, total);
                                    }
                                    if eof {
                                        if let Some(path) = finish_transfer(&transfer_id) {
                                            tracing::info!(
                                                "webrtc viewer received file {transfer_id} -> {}",
                                                path.display()
                                            );
                                        }
                                    }
                                }
                                Err(error) => {
                                    tracing::warn!(
                                        "webrtc viewer failed to write file chunk for {transfer_id}: {error}"
                                    );
                                }
                            }
                        }
                    }
                    MSG_FILE_ACK => {
                        if let (Some(callback), Ok(ack)) = (&file, message.parse_file_ack()) {
                            let total = crate::engine::ENGINE
                                .lock()
                                .with_session(&session, |state| {
                                    state.upload_totals.get(&ack.transfer_id).copied()
                                })
                                .flatten()
                                .unwrap_or(ack.bytes_received);
                            callback.on_progress(ack.transfer_id, ack.bytes_received, total);
                        }
                    }
                    MSG_DIR_LIST => {
                        if let Ok(listing) = message.parse_dir_list() {
                            if let Some(sender) = WEBRTC
                                .lock()
                                .state_for_transport_mut(&transport)
                                .and_then(|state| state.pending_directory_response.take())
                            {
                                let _ = sender.send(listing);
                            }
                        }
                    }
                    _ => {
                        let _ = file;
                    }
                }
            }
        });
    });
}

/// Set one session's pump stop flag. Idempotent and no-op-safe: an unknown
/// session id or an absent flag (no pump running) is silently ignored, so
/// stopping an already-stopped pump is never an error. The running pump
/// observes the flag at its next loop check and exits; callbacks stop firing
/// afterwards.
fn stop_webrtc_pump(
    session_id: &str,
    select: fn(&WebRtcEngineState) -> Option<Arc<std::sync::atomic::AtomicBool>>,
) {
    let Some(session) = crate::engine::session_lease_for_id(session_id) else {
        return;
    };
    let Some(flag) = WEBRTC.lock().state_for(&session).and_then(select) else {
        return;
    };
    flag.store(true, std::sync::atomic::Ordering::SeqCst);
}

/// Stop the encoded-frame pump started by [`webrtc_start_encoded_frame_pump`]
/// for the session identified by `session_id`.
#[uniffi::export]
pub fn webrtc_stop_encoded_frame_pump(session_id: String) {
    stop_webrtc_pump(&session_id, |state| state.encoded_pump_stop.clone());
}

/// Stop the control pump started by [`webrtc_start_control_pump`] for the
/// session identified by `session_id`.
#[uniffi::export]
pub fn webrtc_stop_control_pump(session_id: String) {
    stop_webrtc_pump(&session_id, |state| state.control_pump_stop.clone());
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn explicit_host_authorization_is_connection_local_and_never_overwrites_host_credential() {
        let original = crate::host::host_session_credential();
        let encoded = r#"{"luminaHostAuth":1,"sessionToken":"signaling-token","credential":"support-secret"}"#;
        let (token, credential) = host_session_authorization(Some(encoded.into())).unwrap();
        assert_eq!(token.as_deref(), Some("signaling-token"));
        assert_eq!(credential, b"support-secret");
        assert_eq!(crate::host::host_session_credential(), original);
        let (token, credential) = host_session_authorization(Some("normal-token".into())).unwrap();
        assert_eq!(token.as_deref(), Some("normal-token"));
        assert_eq!(credential, original);
        assert!(host_session_authorization(Some(
            r#"{"luminaHostAuth":2,"credential":"secret"}"#.into()
        ))
        .is_err());
        assert!(
            host_session_authorization(Some(r#"{"luminaHostAuth":1,"credential":42}"#.into()))
                .is_err()
        );
        assert!(host_session_authorization(Some("{".into())).is_err());
        assert!(
            host_session_authorization(Some(r#"{"luminaHostAuth":1,"credential":""}"#.into()))
                .is_err()
        );
    }

    fn session(generation: u64) -> crate::engine::SessionLease {
        crate::engine::SessionLease::new(generation)
    }

    #[test]
    fn stale_session_cannot_resolve_into_replacement_state() {
        let old = session(101);
        let replacement = session(102);
        let mut registry = WebRtcEngineRegistry::default();
        registry.insert(old.clone());
        registry.insert(replacement.clone());

        registry
            .state_for_mut(&replacement)
            .expect("replacement state")
            .displays = vec![LuminaDisplay {
            index: 7,
            width: 1920,
            height: 1080,
            name: "replacement".into(),
            primary: true,
        }];
        old.invalidate();

        assert!(registry.state_for(&old).is_none());
        assert!(registry.state_for_mut(&old).is_none());
        assert_eq!(
            registry
                .state_for(&replacement)
                .expect("replacement must remain isolated")
                .displays[0]
                .name,
            "replacement"
        );
    }

    #[test]
    fn disconnecting_one_session_does_not_remove_another_session_state() {
        let first = session(201);
        let second = session(202);
        let mut registry = WebRtcEngineRegistry::default();
        registry.insert(first.clone());
        registry.insert(second.clone());

        assert!(registry.remove(&first).is_some());
        assert!(registry.state_for(&first).is_none());
        assert!(registry.state_for(&second).is_some());
    }

    #[test]
    fn same_generation_with_a_foreign_lease_cannot_mutate_state() {
        let owner = session(301);
        let foreign = session(301);
        let mut registry = WebRtcEngineRegistry::default();
        registry.insert(owner.clone());

        assert!(registry.state_for(&foreign).is_none());
        assert!(registry.state_for_mut(&foreign).is_none());
        assert!(registry.state_for(&owner).is_some());
    }
}
