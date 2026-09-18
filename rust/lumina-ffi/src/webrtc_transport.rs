use lumina_core::control::{
    ControlMessage, FileStartPayload, MSG_AUDIO_FRAME, MSG_CHAT, MSG_CLIPBOARD, MSG_COLLAB_CURSOR,
    MSG_COLLAB_PARTICIPANT, MSG_DIR_LIST, MSG_DISPLAY_LIST, MSG_FILE_ACK, MSG_FILE_CHUNK,
    MSG_FILE_START,
};
use lumina_core::file_browser::{resolve_download_file, DirListPayload};
use lumina_core::file_transfer::{
    finish_transfer, register_incoming_transfer, transfer_total_bytes, write_incoming_chunk,
};
use lumina_crypto::{password_video_key, Decryptor, Encryptor, LABEL_VIDEO_S2C};
#[cfg(all(feature = "webrtc", not(feature = "str0m-webrtc")))]
use lumina_transport::server_handshake_webrtc;
#[cfg(feature = "str0m-webrtc")]
use lumina_transport::str0m_webrtc::{
    Str0mConfig as WebRtcConfig, Str0mConnection as WebRtcConnection,
};
// Both WebRTC backends reject data-channel sends above 64 KiB (SCTP
// max message size); video frames and file chunks must respect it.
#[cfg(any(feature = "webrtc", feature = "str0m-webrtc"))]
const MAX_SCTP_MESSAGE_SIZE: usize = 64 * 1024;
#[cfg(all(feature = "webrtc", not(feature = "str0m-webrtc")))]
use lumina_transport::webrtc::{WebRtcConfig, WebRtcConnection};
use parking_lot::Mutex;
use std::fs::File;
use std::io::Read;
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
}

/// RAII guard for the in-flight `connecting` flag: any early `?` failure
/// between the connect gate and publish clears it instead of bricking future
/// connects with `AlreadyConnected` (mirrors session_api::ConnectGuard).
struct WebRtcConnectGuard {
    disconnect_epoch: u64,
}

impl Drop for WebRtcConnectGuard {
    fn drop(&mut self) {
        WEBRTC.lock().connecting = false;
    }
}

static WEBRTC: Mutex<WebRtcEngineState> = Mutex::new(WebRtcEngineState {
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
});

pub(crate) fn is_connected() -> bool {
    WEBRTC.lock().connection.is_some()
}

pub(crate) fn get_displays() -> Vec<LuminaDisplay> {
    WEBRTC.lock().displays.clone()
}

pub(crate) fn send_control(message: ControlMessage) -> Result<(), LuminaFfiError> {
    // Clone the Arcs out under a short lock: holding WEBRTC across block_on
    // serializes every input event and clipboard dispatch behind one send.
    let payload = message.encode();
    let (connection, runtime, transport) = {
        let state = WEBRTC.lock();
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
    let response = {
        let mut state = WEBRTC.lock();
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
            WEBRTC.lock().pending_display_response.take();
            LuminaFfiError::Transport
        })?;
    WEBRTC.lock().displays = displays.clone();
    Ok(displays)
}

/// Viewer-side remote-finder request over the WebRTC control channel: the
/// control pump completes the reply slot when the MSG_DIR_LIST response
/// arrives (mirrors fetch_displays() above and the QUIC engine path).
pub(crate) fn fetch_remote_directory(
    path: String,
) -> Result<lumina_core::file_browser::DirListPayload, LuminaFfiError> {
    let response = {
        let mut state = WEBRTC.lock();
        if state.connection.is_none() {
            return Err(LuminaFfiError::NotInitialized);
        }
        let (sender, response) = std::sync::mpsc::channel();
        state.pending_directory_response = Some(sender);
        response
    };
    if let Err(error) = send_control(ControlMessage::list_dir(path)) {
        WEBRTC.lock().pending_directory_response = None;
        return Err(error);
    }
    response
        .recv_timeout(std::time::Duration::from_secs(3))
        .map_err(|_| {
            WEBRTC.lock().pending_directory_response.take();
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
    // Capture the disconnect epoch under the same hold that raises
    // `connecting`, mirroring session_api::begin_connect.
    let gate_epoch = {
        let mut state = WEBRTC.lock();
        if state.connection.is_some() || state.connecting {
            return Err(LuminaFfiError::AlreadyConnected);
        }
        state.connecting = true;
        state.disconnect_epoch
    };

    let _ = cert_path; // host auth comes from the relay session; E2EE key is credential-derived
    let session = crate::engine::ENGINE
        .lock()
        .current_session()
        .ok_or(LuminaFfiError::NotInitialized)?;
    let credential = crate::engine::ENGINE
        .lock()
        .viewer_credential
        .clone()
        .unwrap_or_default();

    let guard = WebRtcConnectGuard {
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
    let mut state = WEBRTC.lock();
    // Final re-validation under the same hold that publishes: a disconnect
    // that raced the handshake must win (mirrors session_api::connect).
    if state.disconnect_epoch != guard.disconnect_epoch {
        crate::engine::ENGINE.lock().close_transport(&transport);
        return Err(LuminaFfiError::ConnectionFailed);
    }
    state.connection = Some(Arc::clone(&connection));
    state.runtime = Some(runtime);
    state.decryptor = Some(Arc::new(Mutex::new(Decryptor::new(&session_key))));
    state.role = Some(WebRtcRole::Viewer);
    state.transport = Some(transport);
    state.displays.clear();
    state.connecting = false; // published: hand off to teardown
    std::mem::forget(guard);
    Ok(())
}

#[uniffi::export]
pub fn webrtc_connect_host(
    signaling_url: String,
    session_id: String,
    session_token: Option<String>,
    stun_url: Option<String>,
) -> Result<(), LuminaFfiError> {
    // Capture the disconnect epoch under the same hold that raises
    // `connecting`, mirroring session_api::begin_connect.
    let gate_epoch = {
        let mut state = WEBRTC.lock();
        if state.connection.is_some() || state.connecting {
            return Err(LuminaFfiError::AlreadyConnected);
        }
        state.connecting = true;
        state.disconnect_epoch
    };

    let guard = WebRtcConnectGuard {
        disconnect_epoch: gate_epoch,
    };
    let session = crate::engine::ENGINE
        .lock()
        .current_session()
        .ok_or(LuminaFfiError::NotInitialized)?;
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
        match runtime.block_on(server_handshake_webrtc(
            connection.as_ref(),
            &crate::host::host_session_credential(),
        )) {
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
    {
        let mut state = WEBRTC.lock();
        // Final re-validation under the same hold that publishes: a disconnect
        // that raced connect/handshake must win (mirrors session_api::connect).
        if state.disconnect_epoch != guard.disconnect_epoch {
            crate::engine::ENGINE.lock().close_transport(&transport);
            return Err(LuminaFfiError::ConnectionFailed);
        }
        state.connection = Some(connection.clone());
        state.runtime = Some(runtime.clone());
        state.decryptor = None;
        state.encryptor = Some(Arc::new(Mutex::new(Encryptor::new(&video_key))));
        state.role = Some(WebRtcRole::Host);
        state.transport = Some(transport.clone());
        state.displays.clear();
        state.connecting = false; // published: hand off to teardown
        std::mem::forget(guard);
    }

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
        if !crate::engine::transport_is_current(&transport) {
            break;
        }
        let payload = match connection.recv_control().await {
            Ok(bytes) => bytes,
            Err(_) => break,
        };
        let message = match ControlMessage::decode(&payload) {
            Ok(message) => message,
            Err(_) => continue,
        };

        match message.kind {
            MSG_LIST_DISPLAYS => {
                let displays = WEBRTC.lock().displays.clone();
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
                    if let Some(callback) = WEBRTC.lock().clipboard_callback.clone() {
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
            MSG_SELECT_DISPLAY => {
                if let Ok(index) = message.parse_select_display_index() {
                    tracing::info!("webrtc host display selected {index}");
                }
            }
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
    let (path, file_name, total_bytes) = match resolve_download_file(requested_path) {
        Ok(resolved) => resolved,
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

    let mut file = match File::open(&path) {
        Ok(file) => file,
        Err(error) => {
            tracing::warn!(
                "webrtc host download open failed {}: {error}",
                path.display()
            );
            return;
        }
    };
    let mut offset = 0u64;
    // A FILE_CHUNK message is 9 (frame) + ~14 id/offset/eof + data bytes; the
    // encoded message must stay under the SCTP max (webrtc-rs rejects larger
    // sends), so the raw chunk budget is smaller than the QUIC-path constant.
    let chunk_budget = 63 * 1024;
    let mut buffer = vec![0u8; chunk_budget];
    loop {
        match file.read(&mut buffer) {
            Ok(0) => break,
            Ok(read_len) => {
                let chunk = &buffer[..read_len];
                let chunk_len = u64::try_from(read_len).unwrap_or(u64::MAX);
                offset = offset.saturating_add(chunk_len);
                let eof = offset >= total_bytes;
                let _ = connection
                    .send_control(
                        &ControlMessage::file_chunk(
                            transfer_id,
                            offset.saturating_sub(chunk_len),
                            chunk,
                            eof,
                        )
                        .encode(),
                    )
                    .await;
                if eof {
                    break;
                }
            }
            Err(error) => {
                tracing::warn!(
                    "webrtc host download read failed {}: {error}",
                    path.display()
                );
                break;
            }
        }
    }
}

pub(crate) fn host_send_video(encoded: &[u8]) -> Result<(), LuminaFfiError> {
    // An oversized frame (typically a large keyframe) cannot traverse the data
    // channel's SCTP max message size. Skip it: the stream recovers at the next
    // keyframe, whereas surfacing an error would tear down the whole session.
    if encoded.len() > MAX_SCTP_MESSAGE_SIZE {
        tracing::warn!(
            "dropping {} byte video frame over WebRTC SCTP max",
            encoded.len()
        );
        return Ok(());
    }
    let (connection, runtime, transport) = {
        let state = WEBRTC.lock();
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
    let transport = {
        let mut state = WEBRTC.lock();
        // Invalidate any handshake still in flight so its late publish is refused.
        state.disconnect_epoch += 1;
        state.connection = None;
        state.runtime = None;
        state.decryptor = None;
        state.encryptor = None;
        state.role = None;
        state.displays.clear();
        state.pending_display_response = None;
        state.pending_directory_response = None;
        // A connect handshake racing this teardown fails its late publish via the
        // epoch re-check above; the guard's Drop clears `connecting` on any other
        // early failure path.
        state.connecting = false;
        state.transport.take()
    };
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
    let (connection, runtime, decryptor, transport) = {
        let state = WEBRTC.lock();
        (
            state.connection.clone(),
            state.runtime.clone(),
            state.decryptor.clone(),
            state.transport.clone(),
        )
    };
    let Some(connection) = connection else { return };
    let Some(runtime) = runtime else { return };
    let Some(transport) = transport else { return };
    let callback: Arc<dyn EncodedPacketCallback> = Arc::from(callback);
    let metrics_callback: Arc<dyn MetricsCallback> = Arc::from(metrics_callback);

    // Preserve encoded packet order. Replacing a pending interframe breaks the
    // decoder's reference chain, so use bounded backpressure instead.
    let (packet_tx, mut packet_rx) =
        mpsc::channel(lumina_transport::latest::ENCODED_QUEUE_CAPACITY);
    let video_connection = connection.clone();
    let metrics_connection = connection;
    let receive_transport = transport.clone();

    thread::spawn(move || {
        runtime.block_on(async move {
            let mut needs_keyframe = true;
            loop {
                if !crate::engine::transport_is_current(&receive_transport) {
                    break;
                }
                let encoded = match video_connection.recv_video().await {
                    Ok(bytes) => bytes,
                    Err(_) => break,
                };
                if !crate::engine::transport_is_current(&receive_transport) {
                    break;
                }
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
    let (connection, runtime, decryptor, transport) = {
        let state = WEBRTC.lock();
        (
            state.connection.clone(),
            state.runtime.clone(),
            state.decryptor.clone(),
            state.transport.clone(),
        )
    };
    let Some(connection) = connection else { return };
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
        );
        tracing::warn!("webrtc_start_frame_pump requires software-decode feature");
        return;
    }

    #[cfg(feature = "software-decode")]
    thread::spawn(move || {
        let negotiated_codec = crate::ENGINE.lock().negotiated_caps.video_codec;
        let Ok(mut decoder) = VideoDecoder::try_new(negotiated_codec) else {
            tracing::error!(
                "failed to create webrtc software {:?} decoder",
                negotiated_codec
            );
            return;
        };
        let mut pump_state = viewer_pump::DecodePumpState::for_session(transport.session());
        runtime.block_on(async move {
            loop {
                if !crate::engine::transport_is_current(&transport) {
                    break;
                }
                let encoded = match connection.recv_video().await {
                    Ok(bytes) => bytes,
                    Err(_) => break,
                };
                if !crate::engine::transport_is_current(&transport) {
                    break;
                }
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
    {
        let mut state = WEBRTC.lock();
        state.clipboard_callback = Some(Arc::from(clipboard_callback));
        state.file_callback = Some(Arc::from(file_callback));
        state.collab_callback = Some(Arc::from(collab_callback));
        state.audio_callback = Some(Arc::from(audio_callback));
        state.chat_callback = Some(Arc::from(chat_callback));
    }

    let (connection, runtime, transport) = {
        let state = WEBRTC.lock();
        (
            state.connection.clone(),
            state.runtime.clone(),
            state.transport.clone(),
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
                    let state = WEBRTC.lock();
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
                            let mut state = WEBRTC.lock();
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
                        if crate::ENGINE.lock().audio_enabled {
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
                                .upload_totals
                                .get(&ack.transfer_id)
                                .copied()
                                .unwrap_or(ack.bytes_received);
                            callback.on_progress(ack.transfer_id, ack.bytes_received, total);
                        }
                    }
                    MSG_DIR_LIST => {
                        if let Ok(listing) = message.parse_dir_list() {
                            if let Some(sender) =
                                WEBRTC.lock().pending_directory_response.take()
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
