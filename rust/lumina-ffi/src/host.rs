use std::collections::VecDeque;
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, AtomicUsize, Ordering};
use std::sync::mpsc::{sync_channel, TrySendError};
use std::sync::Arc;
use std::thread;

use lumina_core::control::{
    AudioFramePayload, ControlMessage, DisplayInfo, MSG_AUDIO_FRAME, MSG_CLIPBOARD,
    MSG_COLLAB_CURSOR, MSG_COLLAB_PARTICIPANT, MSG_CURTAIN, MSG_DISPLAY_LIST, MSG_FILE_ACK,
    MSG_FILE_CHUNK, MSG_FILE_START, MSG_INPUT, MSG_LIST_DISPLAYS, MSG_SELECT_DISPLAY,
    MSG_STREAM_CONFIG, MSG_SWITCH_SIDES, MSG_VIEWER_VIDEO,
};
use lumina_core::file_transfer::{
    finish_transfer, register_incoming_transfer, transfer_written_bytes, write_incoming_chunk,
};
use lumina_core::protocol::VideoPacket;
use lumina_crypto::{encrypt_video_payload, Encryptor, LABEL_VIDEO_S2C};
use lumina_transport::quic::{ControlStream, QuicConfig, QuicServer, VideoStream};
use lumina_transport::tls;
use parking_lot::Mutex;

use crate::server_handshake;
use crate::{LuminaEncodedPacket, LuminaFfiError};

#[uniffi::export(callback_interface)]
pub trait HostInputCallback: Send + Sync {
    fn on_input_json(&self, json: String);
}

/// Depth of the reversed-input marshal queue. Input events are high-rate
/// (pointer moves); the queue absorbs bursts while the Kotlin callback is
/// busy, and drops the *oldest* pending event (with a counter) at capacity so
/// the freshest gesture always reaches the host app next.
const HOST_INPUT_QUEUE_CAPACITY: usize = 256;

/// Bounded mailbox: one parking_lot mutex + condvar over a deque, with a
/// dropped-events counter. Producers only ever lock-push-notify (they never
/// block); the single drain thread waits on the condvar.
struct HostInputQueue {
    events: Mutex<VecDeque<String>>,
    ready: parking_lot::Condvar,
    dropped: AtomicU64,
}

impl HostInputQueue {
    fn push(&self, json: String) {
        let mut events = self.events.lock();
        if events.len() >= HOST_INPUT_QUEUE_CAPACITY {
            // Drop-oldest: the freshest gesture must be the next one the
            // host app sees, and the counter keeps the loss observable.
            events.pop_front();
            self.dropped.fetch_add(1, Ordering::Relaxed);
        }
        events.push_back(json);
        self.ready.notify_one();
    }

    fn pop(&self) -> String {
        let mut events = self.events.lock();
        loop {
            if let Some(json) = events.pop_front() {
                return json;
            }
            self.ready.wait(&mut events);
        }
    }

    fn take_dropped(&self) -> u64 {
        self.dropped.swap(0, Ordering::Relaxed)
    }
}

static HOST_INPUT_CALLBACK: std::sync::LazyLock<Mutex<Option<Arc<dyn HostInputCallback>>>> =
    std::sync::LazyLock::new(|| Mutex::new(None));

#[uniffi::export]
pub fn set_host_input_callback(callback: Box<dyn HostInputCallback>) {
    *HOST_INPUT_CALLBACK.lock() = Some(Arc::from(callback));
}

static HOST_INPUT_QUEUE: std::sync::LazyLock<Arc<HostInputQueue>> =
    std::sync::LazyLock::new(|| {
        Arc::new(HostInputQueue {
            events: Mutex::new(VecDeque::new()),
            ready: parking_lot::Condvar::new(),
            dropped: AtomicU64::new(0),
        })
    });

/// Guards the one-time spawn of the drain thread that owns callback
/// invocation. Started lazily on first reversed input so sessions that never
/// reverse control pay nothing.
static HOST_INPUT_DRAIN_STARTED: AtomicBool = AtomicBool::new(false);

fn ensure_host_input_drain_thread() {
    if HOST_INPUT_DRAIN_STARTED.swap(true, Ordering::SeqCst) {
        return;
    }
    let queue = Arc::clone(&HOST_INPUT_QUEUE);
    thread::spawn(move || loop {
        let json = queue.pop();
        let dropped = queue.take_dropped();
        if dropped > 0 {
            tracing::warn!(
                "host input callback lagged; dropped {dropped} oldest event(s) at capacity {}",
                HOST_INPUT_QUEUE_CAPACITY
            );
        }
        if let Some(callback) = HOST_INPUT_CALLBACK.lock().clone() {
            callback.on_input_json(json);
        } else {
            tracing::debug!("host input dropped (no injector registered)");
        }
    });
}

/// Set the host's expected E2EE credential (device password / access code).
/// `None` => ECDHE-only (attended / transport-authenticated direct sessions).
#[uniffi::export]
pub fn set_host_credential(credential: Option<String>) {
    HOST.lock().host_credential = credential.map(String::into_bytes);
}

/// Internal read of the expected E2EE credential for host-side handshakes
/// (webrtc_connect_host); empty slice => ECDHE-only session.
pub(crate) fn host_session_credential() -> Vec<u8> {
    HOST.lock().host_credential.clone().unwrap_or_default()
}

const PACKET_QUEUE_DEPTH: usize = 4;

struct HostSession {
    packet_tx: std::sync::mpsc::SyncSender<VideoPacket>,
    encryptor: Mutex<Encryptor>,
}

#[derive(Debug, Clone, Copy, uniffi::Record)]
pub struct HostStreamConfig {
    pub max_width: u32,
    pub max_height: u32,
    pub bitrate_kbps: u32,
    pub max_fps: u32,
}

struct HostEngineState {
    session: Option<HostSession>,
    encryptor: Option<Mutex<Encryptor>>,
    running: AtomicBool,
    curtain_enabled: AtomicBool,
    stream_max_width: AtomicU32,
    stream_max_height: AtomicU32,
    stream_bitrate_kbps: AtomicU32,
    stream_max_fps: AtomicU32,
    /// Expected E2EE credential (device password / access code).
    host_credential: Option<Vec<u8>>,
    /// Switch-sides flag: when true the host stops injecting incoming input
    /// locally (reverse control — the host is now the controller, not controlled).
    switched_sides: AtomicBool,
    /// Bumped every time a new viewer session is installed. Background tasks
    /// (control loop, packet sender) capture the value they were started with
    /// so stale teardown cannot clobber a newer session.
    session_generation: AtomicU64,
    /// Display index the viewer selected. The app-side capture loop polls
    /// [`host_selected_display`] (same convention as the stream-config
    /// getters) so MSG_SELECT_DISPLAY actually retargets capture on both the
    /// QUIC and WebRTC app-host paths.
    selected_display: AtomicUsize,
}

impl Default for HostEngineState {
    fn default() -> Self {
        Self {
            session: None,
            encryptor: None,
            running: AtomicBool::new(false),
            curtain_enabled: AtomicBool::new(false),
            stream_max_width: AtomicU32::new(1920),
            stream_max_height: AtomicU32::new(1080),
            stream_bitrate_kbps: AtomicU32::new(12_000),
            stream_max_fps: AtomicU32::new(60),
            host_credential: None,
            switched_sides: AtomicBool::new(false),
            session_generation: AtomicU64::new(0),
            selected_display: AtomicUsize::new(0),
        }
    }
}

impl HostEngineState {
    fn stream_config(&self) -> HostStreamConfig {
        HostStreamConfig {
            max_width: self.stream_max_width.load(Ordering::SeqCst),
            max_height: self.stream_max_height.load(Ordering::SeqCst),
            bitrate_kbps: self.stream_bitrate_kbps.load(Ordering::SeqCst),
            max_fps: self.stream_max_fps.load(Ordering::SeqCst),
        }
    }
    /// Clear the active session (and the audio sender) if `generation` is
    /// still current. Called when a control loop or packet sender ends so
    /// viewer disconnects are reflected in host_is_viewer_connected() even
    /// before stop_host().
    fn clear_session_if_current(&mut self, generation: u64) {
        if self.session_generation.load(Ordering::SeqCst) != generation {
            return;
        }
        self.session = None;
        *HOST_AUDIO_TX.lock() = None;
    }

    fn apply_stream_config(
        &self,
        max_width: u32,
        max_height: u32,
        bitrate_kbps: u32,
        max_fps: u32,
    ) {
        self.stream_max_width
            .store(max_width.max(320), Ordering::SeqCst);
        self.stream_max_height
            .store(max_height.max(240), Ordering::SeqCst);
        self.stream_bitrate_kbps
            .store(bitrate_kbps.max(1_000), Ordering::SeqCst);
        self.stream_max_fps.store(max_fps.max(1), Ordering::SeqCst);
    }
}

static HOST: std::sync::LazyLock<Mutex<HostEngineState>> =
    std::sync::LazyLock::new(|| Mutex::new(HostEngineState::default()));

static HOST_AUDIO_TX: std::sync::LazyLock<
    Mutex<Option<tokio::sync::mpsc::Sender<AudioFramePayload>>>,
> = std::sync::LazyLock::new(|| Mutex::new(None));

pub(crate) fn host_forward_input(json: String) {
    // The Kotlin callback may block arbitrarily (UI thread hops, gesture
    // coalescing). Network/pump threads must never call it synchronously:
    // they only enqueue here, and the dedicated drain thread invokes the
    // callback.
    ensure_host_input_drain_thread();
    HOST_INPUT_QUEUE.push(json);
}

pub(crate) fn host_apply_curtain(enabled: bool) {
    HOST.lock().curtain_enabled.store(enabled, Ordering::SeqCst);
    tracing::info!(
        "host privacy curtain {}",
        if enabled { "enabled" } else { "disabled" }
    );
}

/// Toggle the host's reverse-control flag and report the new state. When
/// active the host stops injecting incoming input locally (it becomes the
/// controller rather than the controlled).
pub(crate) fn host_apply_switch_sides() -> bool {
    let enabled = {
        let host = HOST.lock();
        let next = !host.switched_sides.load(Ordering::SeqCst);
        host.switched_sides.store(next, Ordering::SeqCst);
        next
    };
    tracing::info!(
        "host switch-sides: input reversed ({})",
        if enabled { "active" } else { "inactive" }
    );
    enabled
}

/// Whether reverse control is active on the host.
#[uniffi::export]
pub fn host_switched_sides() -> bool {
    HOST.lock().switched_sides.load(Ordering::SeqCst)
}

pub(crate) fn host_apply_stream_config(
    max_width: u32,
    max_height: u32,
    bitrate_kbps: u32,
    max_fps: u32,
    color_space: &str,
) {
    HOST.lock()
        .apply_stream_config(max_width, max_height, bitrate_kbps, max_fps);
    tracing::info!(
        "host stream config {max_width}x{max_height} {bitrate_kbps}kbps {max_fps}fps {color_space}"
    );
}

/// Validate a viewer display selection against the advertised display list.
/// An unknown count (0 — no list published, the usual app-host case) accepts:
/// the app-side capture applies the selection against its real displays.
pub(crate) fn display_selection_is_valid(index: usize, display_count: usize) -> bool {
    display_count == 0 || index < display_count
}

/// Apply a viewer's display selection to the shared host capture state.
pub(crate) fn host_apply_selected_display(index: usize) {
    HOST.lock().selected_display.store(index, Ordering::SeqCst);
    tracing::info!("host capture display set to {index}");
}

/// Index of the display the viewer selected for capture. The app-side capture
/// loop polls this (same convention as [`host_stream_config`]) so
/// MSG_SELECT_DISPLAY retargets the captured screen.
#[uniffi::export]
pub fn host_selected_display() -> u32 {
    u32::try_from(HOST.lock().selected_display.load(Ordering::SeqCst)).unwrap_or(u32::MAX)
}

async fn run_host_control_loop(
    mut stream: ControlStream,
    displays: Vec<DisplayInfo>,
    session_generation: u64,
) -> lumina_core::error::Result<()> {
    let (audio_tx, mut audio_rx) = tokio::sync::mpsc::channel(8);
    *HOST_AUDIO_TX.lock() = Some(audio_tx);

    // On ANY exit (send/recv error, or the audio channel closing), drop the
    // installed session so host_is_viewer_connected() reports false and
    // host_send_video_packet stops hitting a disconnected channel — unless a
    // newer viewer has already replaced this session.
    let result = run_host_control_loop_inner(&mut stream, &displays, &mut audio_rx).await;
    HOST.lock().clear_session_if_current(session_generation);
    result
}

async fn run_host_control_loop_inner(
    stream: &mut ControlStream,
    displays: &[DisplayInfo],
    audio_rx: &mut tokio::sync::mpsc::Receiver<AudioFramePayload>,
) -> lumina_core::error::Result<()> {
    stream
        .send_message(&ControlMessage::display_list(displays))
        .await?;

    loop {
        tokio::select! {
            audio = audio_rx.recv() => {
                match audio {
                    Some(frame) => {
                        stream
                            .send_message(&ControlMessage::audio_frame(&frame))
                            .await?;
                    }
                    None => return Ok(()),
                }
            }
            message_result = stream.recv_message() => {
                let message = message_result?;
                match message.kind {
            MSG_LIST_DISPLAYS => {
                stream
                    .send_message(&ControlMessage::display_list(displays))
                    .await?;
            }
            MSG_CLIPBOARD => {
                if let Ok(text) = message.clipboard_text() {
                    if !text.is_empty() {
                        tracing::info!("host clipboard from viewer ({} chars)", text.len());
                        host_forward_input(
                            serde_json::json!({ "type": "clipboard", "text": text }).to_string(),
                        );
                    }
                }
            }
            MSG_SELECT_DISPLAY => match message.parse_select_display_index() {
                Ok(index) => {
                    if display_selection_is_valid(index, displays.len()) {
                        host_apply_selected_display(index);
                    } else {
                        tracing::warn!(
                            "rejecting out-of-range display selection {index} (have {})",
                            displays.len()
                        );
                    }
                }
                Err(error) => {
                    tracing::warn!("invalid display selection on mobile host: {error}")
                }
            },
            MSG_STREAM_CONFIG => match message.parse_stream_config() {
                Ok(config) => host_apply_stream_config(
                    config.max_width,
                    config.max_height,
                    config.bitrate_kbps,
                    config.max_fps,
                    &config.color_space,
                ),
                Err(error) => tracing::warn!("invalid stream config on mobile host: {error}"),
            },
            MSG_INPUT => match message.parse_input_json() {
                Ok(json) => {
                    // Reverse control active: stop injecting input locally.
                    if !HOST.lock().switched_sides.load(Ordering::SeqCst) {
                        host_forward_input(json);
                    }
                }
                Err(error) => tracing::warn!("invalid input on mobile host: {error}"),
            },
            MSG_SWITCH_SIDES => {
                host_apply_switch_sides();
            },
            MSG_COLLAB_CURSOR => match message.parse_collab_cursor() {
                Ok(cursor) => {
                    stream
                        .send_message(&ControlMessage::collab_cursor(&cursor))
                        .await?;
                }
                Err(error) => tracing::warn!("invalid collab cursor on mobile host: {error}"),
            },
            MSG_COLLAB_PARTICIPANT => match message.parse_collab_participant() {
                Ok(participant) => {
                    stream
                        .send_message(&ControlMessage::collab_participant(&participant))
                        .await?;
                }
                Err(error) => tracing::warn!("invalid collab participant on mobile host: {error}"),
            },
            MSG_CURTAIN => match message.parse_curtain() {
                Ok(enabled) => host_apply_curtain(enabled),
                Err(error) => tracing::warn!("invalid curtain on mobile host: {error}"),
            },
            MSG_FILE_START => match message.parse_file_start() {
                Ok(start) => {
                    if let Ok(path) = register_incoming_transfer(&start) {
                        tracing::info!(
                            "mobile host receiving {} -> {} ({} bytes)",
                            start.transfer_id,
                            path.display(),
                            start.total_bytes
                        );
                    }
                }
                Err(error) => tracing::warn!("invalid file start on mobile host: {error}"),
            },
            MSG_FILE_CHUNK => match message.parse_file_chunk() {
                Ok((transfer_id, offset, eof, data)) => {
                    // ACK the durable offset only. On write failure we do
                    // NOT fabricate progress — the sender keeps its real
                    // offset and EOF completeness is enforced by finish_transfer.
                    let bytes_received = match write_incoming_chunk(&transfer_id, offset, &data) {
                        Ok(received) => received,
                        Err(error) => {
                            tracing::warn!("mobile host file chunk failed: {error}");
                            transfer_written_bytes(&transfer_id).unwrap_or(0)
                        }
                    };
                    stream
                        .send_message(&ControlMessage::file_ack(&transfer_id, bytes_received))
                        .await?;
                    if eof {
                        if let Some(path) = finish_transfer(&transfer_id) {
                            tracing::info!(
                                "mobile host file complete {transfer_id} -> {}",
                                path.display()
                            );
                        }
                    }
                }
                Err(error) => tracing::warn!("invalid file chunk on mobile host: {error}"),
            },
            MSG_AUDIO_FRAME | MSG_VIEWER_VIDEO => {
                tracing::trace!("host relayed control message {}", message.kind);
            }
            MSG_FILE_ACK | MSG_DISPLAY_LIST => {}
            other => tracing::warn!("host ignoring control message {other}"),
                }
            }
        }
    }
}

fn spawn_packet_sender(
    runtime: Arc<tokio::runtime::Runtime>,
    video_stream: VideoStream,
    packet_rx: std::sync::mpsc::Receiver<VideoPacket>,
) {
    runtime.spawn(async move {
        let mut stream = video_stream;
        while let Ok(packet) = packet_rx.recv() {
            if stream.send_packet(&packet).await.is_err() {
                break;
            }
        }
    });
}

#[uniffi::export]
pub fn start_host(bind_addr: String, cert_path: String, _fps: u32) -> Result<(), LuminaFfiError> {
    let state = HOST.lock();
    if state.running.load(Ordering::SeqCst) {
        return Err(LuminaFfiError::AlreadyConnected);
    }
    drop(state);

    let bind: SocketAddr = bind_addr
        .parse()
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let cert_path = PathBuf::from(cert_path);

    let server = QuicServer::new(QuicConfig {
        bind_addr: bind,
        ..Default::default()
    })
    .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    tls::write_certificate(&cert_path, server.identity())
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    {
        let host_state = HOST.lock();
        host_state.running.store(true, Ordering::SeqCst);
    }
    let running = Arc::new(AtomicBool::new(true));
    running.store(true, Ordering::SeqCst);

    thread::spawn(move || {
        let runtime = match tokio::runtime::Runtime::new() {
            Ok(runtime) => Arc::new(runtime),
            Err(error) => {
                tracing::error!("mobile host failed to create async runtime: {error}");
                HOST.lock().running.store(false, Ordering::SeqCst);
                return;
            }
        };
        let runtime_loop = runtime.clone();

        runtime.block_on(async move {
            while running.load(Ordering::SeqCst) {
                let connection = match server.accept().await {
                    Ok(connection) => connection,
                    Err(error) => {
                        tracing::warn!("host accept failed: {error}");
                        continue;
                    }
                };

                tracing::info!(
                    "viewer connected to mobile host from {}",
                    connection.remote_address()
                );

                let mut control_stream = match tokio::time::timeout(
                    std::time::Duration::from_secs(3),
                    connection.accept_control_stream(),
                )
                .await
                {
                    Ok(Ok(stream)) => stream,
                    Ok(Err(error)) => {
                        tracing::warn!("host control stream failed: {error}");
                        continue;
                    }
                    Err(_) => {
                        tracing::warn!("host control stream timed out");
                        continue;
                    }
                };

                // Authenticated E2EE handshake: refuse control (and continue)
                // if the viewer cannot prove it knows the host credential.
                let expected_credential = HOST.lock().host_credential.clone().unwrap_or_default();
                let video_key =
                    match server_handshake(&mut control_stream, &expected_credential).await {
                        Ok(secret) => secret.key(LABEL_VIDEO_S2C),
                        Err(error) => {
                            tracing::warn!("viewer E2EE handshake failed; dropping: {error}");
                            continue;
                        }
                    };
                match lumina_transport::session_intent::server(&mut control_stream).await {
                    Ok(true) => {}
                    Ok(false) => {
                        // The embedded host has no semantic desktop adapter yet.
                        connection.close(1, b"companion mode requires the Linux host agent");
                        continue;
                    }
                    Err(error) => {
                        tracing::warn!("session media negotiation failed: {error}");
                        connection.close(1, b"session negotiation failed");
                        continue;
                    }
                }
                let video_stream = match connection.open_video_stream().await {
                    Ok(stream) => stream,
                    Err(error) => {
                        tracing::warn!("host video stream failed: {error}");
                        continue;
                    }
                };

                let displays = vec![DisplayInfo {
                    index: 0,
                    width: 1080,
                    height: 1920,
                    name: "Android Screen".into(),
                    primary: true,
                }];

                let session_generation = {
                    let host_state = HOST.lock();
                    host_state.session_generation.fetch_add(1, Ordering::SeqCst);
                    host_state.session_generation.load(Ordering::SeqCst)
                };
                let control_clone = control_stream;
                tokio::spawn(async move {
                    if let Err(error) =
                        run_host_control_loop(control_clone, displays, session_generation).await
                    {
                        tracing::warn!("host control loop ended: {error}");
                    }
                });

                // Mobile hosting intentionally does not expose arbitrary TCP
                // tunnels. Unlike the desktop agent, this FFI surface has no
                // explicit host-side `allow_tunnels` policy or approval UI, so
                // accepting tunnel streams here would silently turn a phone
                // into a network proxy for every authenticated viewer.

                let (packet_tx, packet_rx) = sync_channel(PACKET_QUEUE_DEPTH);
                spawn_packet_sender(runtime_loop.clone(), video_stream, packet_rx);

                let mut host_state = HOST.lock();
                host_state.session = Some(HostSession {
                    packet_tx,
                    encryptor: Mutex::new(Encryptor::new(&video_key)),
                });
                drop(host_state);

                tracing::info!("host session ready (cert at {})", cert_path.display());
            }
        });
    });

    Ok(())
}

#[uniffi::export]
pub fn stop_host() -> Result<(), LuminaFfiError> {
    let mut state = HOST.lock();
    state.running.store(false, Ordering::SeqCst);
    state.session = None;
    state.encryptor = None;
    // The expected E2EE credential is session configuration, not engine
    // identity: drop it with the rest of the host mode so it cannot outlive
    // a stopped host.
    state.host_credential = None;
    #[cfg(feature = "webrtc")]
    crate::webrtc_transport::webrtc_disconnect();
    Ok(())
}

#[uniffi::export]
pub fn host_is_viewer_connected() -> bool {
    HOST.lock().session.is_some()
}

#[uniffi::export]
pub fn host_curtain_enabled() -> bool {
    HOST.lock().curtain_enabled.load(Ordering::SeqCst)
}

#[uniffi::export]
pub fn host_stream_config() -> HostStreamConfig {
    HOST.lock().stream_config()
}

#[uniffi::export]
pub fn host_send_video_packet(packet: LuminaEncodedPacket) -> Result<(), LuminaFfiError> {
    let mut state = HOST.lock();
    let mut payload = packet.payload;
    let encrypted = if let Some(encryptor) = state
        .session
        .as_ref()
        .map(|session| &session.encryptor)
        .or(state.encryptor.as_ref())
    {
        let ciphertext = encrypt_video_payload(&mut encryptor.lock(), &payload)
            .map_err(|_| LuminaFfiError::Transport)?;
        if !payload.is_empty() {
            payload = ciphertext;
        }
        !payload.is_empty()
    } else {
        return Err(LuminaFfiError::NotInitialized);
    };

    let video_packet = VideoPacket {
        width: packet.width,
        height: packet.height,
        timestamp_us: packet.timestamp_us,
        keyframe: packet.keyframe,
        encrypted,
        payload,
    };

    if let Some(session) = state.session.as_ref() {
        return match session.packet_tx.try_send(video_packet) {
            Ok(()) => Ok(()),
            Err(TrySendError::Full(_)) => Ok(()),
            Err(TrySendError::Disconnected(_)) => {
                // The viewer's packet sender is gone: drop the session (only
                // if no newer one was installed) so hostIsViewerConnected()
                // reports false instead of failing every frame forever.
                let generation = state.session_generation.load(Ordering::SeqCst);
                state.clear_session_if_current(generation);
                Err(LuminaFfiError::Transport)
            }
        };
    }

    #[cfg(feature = "webrtc")]
    {
        let encoded = video_packet.encode();
        crate::webrtc_transport::host_send_video(&encoded)
    }

    #[cfg(not(feature = "webrtc"))]
    {
        Err(LuminaFfiError::NotInitialized)
    }
}

#[uniffi::export]
pub fn host_send_audio(samples: Vec<u8>) -> Result<(), LuminaFfiError> {
    if samples.is_empty() {
        return Ok(());
    }
    let frame = AudioFramePayload {
        timestamp_us: std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|duration| duration.as_micros().min(u64::MAX as u128) as u64)
            .unwrap_or(0),
        sample_rate: 48_000,
        channels: 1,
        samples,
    };

    if let Some(tx) = HOST_AUDIO_TX.lock().clone() {
        let _ = tx.try_send(frame);
        return Ok(());
    }

    #[cfg(feature = "webrtc")]
    {
        crate::webrtc_transport::send_control(ControlMessage::audio_frame(&frame))
            .map_err(|_| LuminaFfiError::Transport)
    }

    #[cfg(not(feature = "webrtc"))]
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn display_selection_validation_matches_advertised_list() {
        assert!(display_selection_is_valid(0, 1));
        assert!(display_selection_is_valid(2, 3));
        assert!(!display_selection_is_valid(3, 3));
        // No published list (webrtc app-host): the app validates on apply.
        assert!(display_selection_is_valid(0, 0));
    }

    #[test]
    fn select_display_updates_shared_capture_state() {
        host_apply_selected_display(1);
        assert_eq!(host_selected_display(), 1);
        host_apply_selected_display(0);
        assert_eq!(host_selected_display(), 0);
    }
}
