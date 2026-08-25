use lumina_core::control::{
    ControlMessage, MSG_AUDIO_FRAME, MSG_CHAT, MSG_CLIPBOARD, MSG_COLLAB_CURSOR,
    MSG_COLLAB_PARTICIPANT, MSG_DISPLAY_LIST,
};
use lumina_crypto::{password_video_key, Decryptor, Encryptor, LABEL_VIDEO_S2C};
#[cfg(all(feature = "webrtc", not(feature = "str0m-webrtc")))]
use lumina_transport::server_handshake_webrtc;
#[cfg(feature = "str0m-webrtc")]
use lumina_transport::str0m_webrtc::{
    Str0mConfig as WebRtcConfig, Str0mConnection as WebRtcConnection,
};
#[cfg(all(feature = "webrtc", not(feature = "str0m-webrtc")))]
use lumina_transport::webrtc::{WebRtcConfig, WebRtcConnection};
use parking_lot::Mutex;
use std::sync::Arc;
use std::thread;
use tokio::runtime::Runtime;

#[cfg(feature = "software-decode")]
use lumina_decode::VideoDecoder;

use lumina_transport::latest::LatestSlot;
use lumina_transport::StreamMetricsSampler;

use crate::viewer_pump;
use crate::{
    AudioCallback, ChatCallback, ClipboardCallback, CollabCallback, EncodedPacketCallback,
    FileTransferCallback, FrameCallback, LuminaDisplay, LuminaEncodedPacket, LuminaFfiError,
    LuminaStreamMetrics, MetricsCallback,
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
    clipboard_callback: Option<Arc<dyn ClipboardCallback>>,
    file_callback: Option<Arc<dyn FileTransferCallback>>,
    collab_callback: Option<Arc<dyn CollabCallback>>,
    audio_callback: Option<Arc<dyn AudioCallback>>,
    chat_callback: Option<Arc<dyn ChatCallback>>,
}

static WEBRTC: Mutex<WebRtcEngineState> = Mutex::new(WebRtcEngineState {
    connection: None,
    runtime: None,
    decryptor: None,
    encryptor: None,
    role: None,
    displays: Vec::new(),
    pending_display_response: None,
    connecting: false,
    clipboard_callback: None,
    file_callback: None,
    collab_callback: None,
    audio_callback: None,
    chat_callback: None,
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
    let (connection, runtime) = {
        let state = WEBRTC.lock();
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

#[uniffi::export]
pub fn webrtc_connect_viewer(
    signaling_url: String,
    session_id: String,
    session_token: Option<String>,
    cert_path: String,
    stun_url: Option<String>,
) -> Result<(), LuminaFfiError> {
    {
        let mut state = WEBRTC.lock();
        if state.connection.is_some() || state.connecting {
            return Err(LuminaFfiError::AlreadyConnected);
        }
        state.connecting = true;
    }

    let _ = cert_path; // host auth comes from the relay session; E2EE key is credential-derived
    let credential = crate::engine::ENGINE
        .lock()
        .viewer_credential
        .clone()
        .unwrap_or_default();
    let session_key = password_video_key(&credential);

    let runtime = Arc::new(Runtime::new().map_err(|_| LuminaFfiError::ConnectionFailed)?);
    let connection = runtime
        .block_on(WebRtcConnection::connect_viewer(WebRtcConfig {
            signaling_url,
            session_id,
            session_token,
            stun_url,
        }))
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;

    let mut state = WEBRTC.lock();
    state.connection = Some(Arc::new(connection));
    state.runtime = Some(runtime);
    state.decryptor = Some(Arc::new(Mutex::new(Decryptor::new(&session_key))));
    state.role = Some(WebRtcRole::Viewer);
    state.displays.clear();
    state.connecting = false; // published: hand off to teardown
    Ok(())
}

#[uniffi::export]
pub fn webrtc_connect_host(
    signaling_url: String,
    session_id: String,
    session_token: Option<String>,
    stun_url: Option<String>,
) -> Result<(), LuminaFfiError> {
    {
        let mut state = WEBRTC.lock();
        if state.connection.is_some() || state.connecting {
            return Err(LuminaFfiError::AlreadyConnected);
        }
        state.connecting = true;
    }

    let runtime = Arc::new(Runtime::new().map_err(|_| LuminaFfiError::ConnectionFailed)?);
    let rtc_config = WebRtcConfig {
        signaling_url,
        session_id,
        session_token,
        stun_url,
    };
    #[cfg(feature = "str0m-webrtc")]
    let connection = runtime
        .block_on(WebRtcConnection::connect_host(
            rtc_config,
            "0.0.0.0:0".parse().expect("valid socket addr"),
        ))
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    #[cfg(not(feature = "str0m-webrtc"))]
    let connection = runtime
        .block_on(WebRtcConnection::connect_host(rtc_config))
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;

    let connection = Arc::new(connection);
    {
        let mut state = WEBRTC.lock();
        state.connection = Some(connection.clone());
        state.runtime = Some(runtime.clone());
        state.decryptor = None;
        state.encryptor = None;
        state.role = Some(WebRtcRole::Host);
        state.displays.clear();
        state.connecting = false; // published: hand off to teardown
    }

    // Authenticated E2EE handshake before any control traffic is accepted:
    // an unauthenticated peer must never reach the input/file/clipboard loop
    // (mirrors relay_host.rs / the QUIC host in host.rs).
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

    // Encrypt outbound video with the per-session derived key so the webrtc
    // branch of host_send_video_packet actually carries protected frames.
    WEBRTC.lock().encryptor = Some(Arc::new(Mutex::new(Encryptor::new(&video_key))));

    thread::spawn(move || {
        runtime.block_on(run_webrtc_host_control_loop(connection));
    });
    Ok(())
}

async fn run_webrtc_host_control_loop(connection: Arc<WebRtcConnection>) {
    use lumina_core::control::{
        MSG_CLIPBOARD, MSG_CURTAIN, MSG_FILE_ACK, MSG_FILE_CHUNK, MSG_FILE_START, MSG_INPUT,
        MSG_LIST_DISPLAYS, MSG_SELECT_DISPLAY, MSG_STREAM_CONFIG, MSG_SWITCH_SIDES,
    };
    use lumina_core::file_transfer::{
        finish_transfer, register_incoming_transfer, write_incoming_chunk,
    };

    loop {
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
                    let bytes_received = match write_incoming_chunk(&transfer_id, offset, &data) {
                        Ok(received) => received,
                        Err(error) => {
                            tracing::warn!("webrtc relay host file chunk failed: {error}");
                            offset.saturating_add(u64::try_from(data.len()).unwrap_or(u64::MAX))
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
            _ => {}
        }
    }
}

pub(crate) fn host_send_video(encoded: &[u8]) -> Result<(), LuminaFfiError> {
    // Clone the Arcs out under a short lock: this runs per video frame, and
    // holding WEBRTC across block_on would stall every control-path caller.
    let (connection, runtime) = {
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
        (connection, runtime)
    };
    runtime
        .block_on(connection.send_video(encoded))
        .map_err(|_| LuminaFfiError::Transport)
}

#[uniffi::export]
pub fn webrtc_disconnect() {
    let mut state = WEBRTC.lock();
    state.connection = None;
    state.runtime = None;
    state.decryptor = None;
    state.encryptor = None;
    state.role = None;
    state.displays.clear();
    state.pending_display_response = None;
    // A connect handshake racing this teardown must fail its late publish.
    state.connecting = false;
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
    let callback: Arc<dyn EncodedPacketCallback> = Arc::from(callback);
    let metrics_callback: Arc<dyn MetricsCallback> = Arc::from(metrics_callback);

    let latest = Arc::new(LatestSlot::new());
    let latest_reader = latest.clone();
    let video_connection = connection.clone();
    let metrics_connection = connection;

    thread::spawn(move || {
        let producer = Arc::clone(&latest);
        runtime.block_on(async move {
            loop {
                let encoded = match video_connection.recv_video().await {
                    Ok(bytes) => bytes,
                    Err(_) => break,
                };
                let mut packet = match lumina_core::protocol::VideoPacket::decode(&encoded) {
                    Ok(packet) => packet,
                    Err(_) => continue,
                };
                if let Some(decryptor) = decryptor.as_ref() {
                    if !viewer_pump::maybe_decrypt_packet(&mut packet, decryptor) {
                        continue;
                    }
                } else if packet.encrypted {
                    continue;
                }
                producer.publish(packet);
            }
        });
        latest.close();
    });

    thread::spawn(move || {
        let mut sampler = StreamMetricsSampler::new(0.0);
        let mut last_timestamp = 0u64;

        while let Some(packet) = latest_reader.wait_take_or_closed() {
            if packet.timestamp_us <= last_timestamp {
                continue;
            }
            last_timestamp = packet.timestamp_us;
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
        let _ = (
            connection,
            runtime,
            decryptor,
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
        let mut pump_state = viewer_pump::DecodePumpState::new();
        runtime.block_on(async move {
            loop {
                let encoded = match connection.recv_video().await {
                    Ok(bytes) => bytes,
                    Err(_) => break,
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
    {
        let mut state = WEBRTC.lock();
        state.clipboard_callback = Some(Arc::from(clipboard_callback));
        state.file_callback = Some(Arc::from(file_callback));
        state.collab_callback = Some(Arc::from(collab_callback));
        state.audio_callback = Some(Arc::from(audio_callback));
        state.chat_callback = Some(Arc::from(chat_callback));
    }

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
                                let samples = crate::audio::decode_audio_payload(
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
                    _ => {
                        let _ = file;
                    }
                }
            }
        });
    });
}
