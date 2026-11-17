use std::collections::VecDeque;
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, AtomicUsize, Ordering};
use std::sync::mpsc::{TrySendError, sync_channel};
use std::thread;
use std::time::Instant;

use lumina_core::control::{
    AudioFramePayload, ControlMessage, DisplayInfo, MSG_AUDIO_FRAME, MSG_CLIPBOARD,
    MSG_COLLAB_CURSOR, MSG_COLLAB_PARTICIPANT, MSG_DISPLAY_LIST, MSG_FILE_ACK, MSG_FILE_CHUNK,
    MSG_FILE_START, MSG_INPUT, MSG_LIST_DISPLAYS, MSG_REQUEST_KEYFRAME, MSG_SELECT_DISPLAY,
    MSG_STREAM_CONFIG, MSG_SWITCH_SIDES, MSG_VIEWER_VIDEO,
};
use lumina_core::protocol::VideoPacket;
use lumina_crypto::{Encryptor, LABEL_VIDEO_S2C, encrypt_video_packet};
use lumina_transport::quic::{ControlStream, QuicConfig, QuicServer, VideoStream};
use lumina_transport::tls;
use parking_lot::Mutex;

use crate::{LuminaEncodedPacket, LuminaFfiError};

#[uniffi::export(callback_interface)]
pub trait HostInputCallback: Send + Sync {
    fn on_input_json(&self, json: String, admission: Arc<NativeHostInputAdmission>);
}

/// Depth of the reversed-input marshal queue. Input events are high-rate
/// (pointer moves); the queue absorbs bursts while the Kotlin callback is
/// busy, and drops the *oldest* pending event (with a counter) at capacity so
/// the freshest gesture always reaches the host app next.
const HOST_INPUT_QUEUE_CAPACITY: usize = 256;
const HOST_INPUT_QUEUE_BYTES: usize = 8 * 1024 * 1024;

/// Bounded mailbox: one parking_lot mutex + condvar over a deque, with a
/// dropped-events counter. Producers only ever lock-push-notify (they never
/// block); the single drain thread waits on the condvar.
struct HostInputQueue {
    events: Mutex<VecDeque<HostInputEvent>>,
    ready: parking_lot::Condvar,
    dropped: AtomicU64,
    queued_bytes: AtomicUsize,
}

impl HostInputQueue {
    fn push(&self, event: HostInputEvent) {
        let mut events = self.events.lock();
        if event.json.len() > HOST_INPUT_QUEUE_BYTES {
            return;
        }
        while events.len() >= HOST_INPUT_QUEUE_CAPACITY
            || self
                .queued_bytes
                .load(Ordering::Relaxed)
                .saturating_add(event.json.len())
                > HOST_INPUT_QUEUE_BYTES
        {
            // Drop-oldest: the freshest gesture must be the next one the
            // host app sees, and the counter keeps the loss observable.
            if let Some(old) = events.pop_front() {
                self.queued_bytes
                    .fetch_sub(old.json.len(), Ordering::Relaxed);
                self.dropped.fetch_add(1, Ordering::Relaxed);
            }
        }
        self.queued_bytes
            .fetch_add(event.json.len(), Ordering::Relaxed);
        events.push_back(event);
        self.ready.notify_one();
    }

    fn pop(&self) -> HostInputEvent {
        let mut events = self.events.lock();
        loop {
            if let Some(event) = events.pop_front() {
                self.queued_bytes
                    .fetch_sub(event.json.len(), Ordering::Relaxed);
                return event;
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
            queued_bytes: AtomicUsize::new(0),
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
    thread::spawn(move || {
        loop {
            let event = queue.pop();
            let dropped = queue.take_dropped();
            if dropped > 0 {
                tracing::warn!(
                    "host input callback lagged; dropped {dropped} oldest event(s) at capacity {}",
                    HOST_INPUT_QUEUE_CAPACITY
                );
            }
            let callback = HOST_INPUT_CALLBACK.lock().clone();
            match callback.filter(|_| event.authority.is_current()) {
                Some(callback) => {
                    callback.on_input_json(
                        event.json,
                        Arc::new(NativeHostInputAdmission {
                            authority: event.authority,
                        }),
                    );
                }
                _ => {
                    tracing::debug!("host input dropped (no injector registered)");
                }
            }
        }
    });
}

mod input_admission;
mod media;
pub(crate) mod private_paths;
pub use input_admission::NativeHostInputAdmission;
use media::HostVideoReady;
pub use media::configure_host_video;
#[cfg(feature = "webrtc")]
pub(crate) use media::{host_apply_granted_stream_config, host_video_readiness};
mod grants;
#[cfg(feature = "webrtc")]
pub(crate) use grants::host_identity;
#[cfg(any(test, feature = "webrtc"))]
pub(crate) use grants::resolve_host_grant;
pub(crate) use grants::{HostGrantSnapshot, host_grant_is_current};
use grants::{HostLifetime, current_host_grant, revoke_grant_locked};
pub use grants::{create_host_invitation, host_relay_authorization, revoke_host_invitation};

const PACKET_QUEUE_DEPTH: usize = 4;

struct HostSession {
    connection: lumina_transport::quic::QuicConnection,
    grant: HostGrantSnapshot,
    lifetime: Arc<HostLifetime>,
    packets: crate::host_packets::HostPackets,
    encryptor: Mutex<Encryptor>,
    /// Input direction belongs to this admitted peer and ends with it.
    switched_sides: AtomicBool,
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
    running: AtomicBool,
    stream_max_width: AtomicU32,
    stream_max_height: AtomicU32,
    stream_bitrate_kbps: AtomicU32,
    stream_max_fps: AtomicU32,
    host_grant: Option<HostGrantSnapshot>,
    host_certificate: Option<Vec<u8>>,
    /// The listener's certificate and key; signs version 3 handshakes on
    /// both the QUIC listener and relay sessions.
    host_identity: Option<Arc<lumina_transport::HostIdentity>>,
    video_ready: Option<HostVideoReady>,
    listener_lifetime: Option<Arc<HostLifetime>>,
    /// Bumped every time a new viewer session is installed. Background tasks
    /// (control loop, packet sender) capture the value they were started with
    /// so stale teardown cannot clobber a newer session.
    session_generation: AtomicU64,
    /// Display index the viewer selected. The app-side capture loop polls
    /// [`host_selected_display`] (same convention as the stream-config
    /// getters) so MSG_SELECT_DISPLAY actually retargets capture on both the
    /// QUIC and WebRTC app-host paths.
    selected_display: AtomicUsize,
    keyframe_requested: AtomicBool,
}

impl Default for HostEngineState {
    fn default() -> Self {
        Self {
            session: None,
            running: AtomicBool::new(false),
            stream_max_width: AtomicU32::new(1920),
            stream_max_height: AtomicU32::new(1080),
            stream_bitrate_kbps: AtomicU32::new(12_000),
            stream_max_fps: AtomicU32::new(60),
            host_grant: None,
            host_certificate: None,
            host_identity: None,
            video_ready: None,
            listener_lifetime: None,
            session_generation: AtomicU64::new(0),
            selected_display: AtomicUsize::new(0),
            keyframe_requested: AtomicBool::new(false),
        }
    }
}

impl HostEngineState {
    fn owns_grant(&self, grant: &HostGrantSnapshot) -> bool {
        self.running.load(Ordering::SeqCst)
            && !grant.stop.stopped.load(Ordering::SeqCst)
            && Instant::now() < grant.deadline
            && grant.allows("view")
            && self.host_grant.as_ref().is_some_and(|current| {
                current.id == grant.id && Arc::ptr_eq(&current.stop, &grant.stop)
            })
    }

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
        if let Some(session) = self.session.take() {
            session.lifetime.stop();
            session.connection.close(0, b"host session ended");
        }
        *HOST_AUDIO_TX.lock() = None;
    }

    fn apply_stream_config(
        &self,
        max_width: u32,
        max_height: u32,
        bitrate_kbps: u32,
        max_fps: u32,
    ) {
        let limit = self
            .video_ready
            .map(|ready| ready.limits)
            .unwrap_or(HostStreamConfig {
                max_width: 1920,
                max_height: 1080,
                bitrate_kbps: 12_000,
                max_fps: 60,
            });
        self.stream_max_width
            .store(max_width.clamp(320, limit.max_width), Ordering::SeqCst);
        self.stream_max_height
            .store(max_height.clamp(240, limit.max_height), Ordering::SeqCst);
        self.stream_bitrate_kbps.store(
            bitrate_kbps.clamp(1_000, limit.bitrate_kbps),
            Ordering::SeqCst,
        );
        self.stream_max_fps
            .store(max_fps.clamp(1, limit.max_fps), Ordering::SeqCst);
    }
}

static HOST: std::sync::LazyLock<Mutex<HostEngineState>> =
    std::sync::LazyLock::new(|| Mutex::new(HostEngineState::default()));

static HOST_AUDIO_TX: std::sync::LazyLock<
    Mutex<Option<tokio::sync::mpsc::Sender<AudioFramePayload>>>,
> = std::sync::LazyLock::new(|| Mutex::new(None));

struct HostInputEvent {
    json: String,
    authority: HostInputAuthority,
}

enum HostInputAuthority {
    Grant {
        grant: HostGrantSnapshot,
        scope: &'static str,
        connection: HostInputConnection,
    },
    ViewerTransport(crate::transport_registry::TransportLease),
}

enum HostInputConnection {
    Direct {
        generation: u64,
        lifetime: Arc<HostLifetime>,
    },
    #[cfg(feature = "webrtc")]
    Transport(crate::transport_registry::TransportLease),
}

impl HostInputConnection {
    fn is_current(&self, scope: &str) -> bool {
        match self {
            Self::Direct {
                generation,
                lifetime,
            } => {
                let host = HOST.lock();
                !lifetime.stopped.load(Ordering::SeqCst)
                    && host.session_generation.load(Ordering::SeqCst) == *generation
                    && host.session.as_ref().is_some_and(|session| {
                        Arc::ptr_eq(&session.lifetime, lifetime)
                            && (scope != "input" || !session.switched_sides.load(Ordering::SeqCst))
                    })
            }
            #[cfg(feature = "webrtc")]
            Self::Transport(transport) => crate::engine::transport_is_current(transport),
        }
    }
}

impl HostInputAuthority {
    fn permits_json(&self, json: &str) -> bool {
        if json.len() > lumina_core::control::MAX_CONTROL_PAYLOAD_BYTES {
            return false;
        }
        let Ok(value) = serde_json::from_str::<serde_json::Value>(json) else {
            return false;
        };
        let Some(kind) = value.get("type").and_then(serde_json::Value::as_str) else {
            return false;
        };
        if matches!(
            self,
            Self::Grant {
                scope: "clipboard",
                ..
            }
        ) {
            return kind == "clipboard";
        }
        match kind {
            "mouse_move" | "mouse_button" | "mouse_scroll" | "key" | "touch" | "stylus" => {
                json.len() <= 64 * 1024
            }
            "text" | "paste_text" => value
                .get("text")
                .and_then(serde_json::Value::as_str)
                .is_some_and(|text| {
                    !text.is_empty() && text.len() <= 16 * 1024 && !text.contains('\0')
                }),
            _ => false,
        }
    }

    fn is_current(&self) -> bool {
        match self {
            Self::Grant {
                grant,
                scope,
                connection,
            } => {
                grant.allows(scope) && host_grant_is_current(grant) && connection.is_current(scope)
            }
            Self::ViewerTransport(transport) => crate::engine::transport_is_current(transport),
        }
    }
}

fn enqueue_host_input(json: String, authority: HostInputAuthority) {
    // Recheck at callback delivery: queued controls must not outlive the
    // invitation or authenticated reverse-control transport that accepted them.
    if authority.is_current() && authority.permits_json(&json) {
        ensure_host_input_drain_thread();
        HOST_INPUT_QUEUE.push(HostInputEvent { json, authority });
    }
}

#[cfg(feature = "webrtc")]
pub(crate) fn host_forward_granted_transport_input(
    json: String,
    grant: &HostGrantSnapshot,
    transport: crate::transport_registry::TransportLease,
) {
    enqueue_host_input(
        json,
        HostInputAuthority::Grant {
            grant: grant.clone(),
            scope: "input",
            connection: HostInputConnection::Transport(transport),
        },
    );
}

#[cfg(feature = "webrtc")]
pub(crate) fn host_forward_granted_transport_clipboard(
    text: String,
    grant: &HostGrantSnapshot,
    transport: crate::transport_registry::TransportLease,
) {
    enqueue_host_input(
        serde_json::json!({"type":"clipboard", "text":text}).to_string(),
        HostInputAuthority::Grant {
            grant: grant.clone(),
            scope: "clipboard",
            connection: HostInputConnection::Transport(transport),
        },
    );
}

fn host_forward_granted_control(
    json: String,
    grant: &HostGrantSnapshot,
    scope: &'static str,
    generation: u64,
    lifetime: &Arc<HostLifetime>,
) {
    enqueue_host_input(
        json,
        HostInputAuthority::Grant {
            grant: grant.clone(),
            scope,
            connection: HostInputConnection::Direct {
                generation,
                lifetime: lifetime.clone(),
            },
        },
    );
}

pub(crate) fn host_forward_viewer_input(
    json: String,
    transport: crate::transport_registry::TransportLease,
) {
    enqueue_host_input(json, HostInputAuthority::ViewerTransport(transport));
}

fn apply_direct_capture_control(
    grant: &HostGrantSnapshot,
    generation: u64,
    lifetime: &Arc<HostLifetime>,
    kind: u8,
) -> lumina_core::error::Result<()> {
    let host = HOST.lock();
    let session = host
        .session
        .as_ref()
        .ok_or_else(|| lumina_core::error::LuminaError::Auth("Host permission ended.".into()))?;
    let scope = if kind == MSG_SWITCH_SIDES {
        "input"
    } else {
        "view"
    };
    if !host.owns_grant(grant)
        || !grant.allows(scope)
        || host.session_generation.load(Ordering::SeqCst) != generation
        || lifetime.stopped.load(Ordering::SeqCst)
        || !Arc::ptr_eq(&session.lifetime, lifetime)
    {
        return Err(lumina_core::error::LuminaError::Auth(
            "Host permission ended.".into(),
        ));
    }
    match kind {
        MSG_SWITCH_SIDES => {
            let enabled = !session.switched_sides.load(Ordering::SeqCst);
            session.switched_sides.store(enabled, Ordering::SeqCst);
            tracing::info!(
                "host switch-sides: input reversed ({})",
                if enabled { "active" } else { "inactive" }
            );
        }
        MSG_REQUEST_KEYFRAME => host.keyframe_requested.store(true, Ordering::SeqCst),
        _ => unreachable!("only direct capture mutations are dispatched here"),
    }
    Ok(())
}

/// Whether reverse control is active on the host.
#[uniffi::export]
pub fn host_switched_sides() -> bool {
    HOST.lock().session.as_ref().is_some_and(|session| {
        !session.lifetime.stopped.load(Ordering::SeqCst)
            && session.switched_sides.load(Ordering::SeqCst)
    })
}

/// Validate a viewer display selection against the advertised display list.
/// An unknown count (0 — no list published, the usual app-host case) accepts:
/// the app-side capture applies the selection against its real displays.
pub(crate) fn display_selection_is_valid(index: usize, display_count: usize) -> bool {
    display_count == 0 || index < display_count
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
    grant: HostGrantSnapshot,
    mut audio_rx: tokio::sync::mpsc::Receiver<AudioFramePayload>,
    session_lifetime: Arc<HostLifetime>,
) -> lumina_core::error::Result<()> {
    // On ANY exit (send/recv error, or the audio channel closing), drop the
    // installed session so host_is_viewer_connected() reports false and
    // host_send_video_packet stops hitting a disconnected channel — unless a
    // newer viewer has already replaced this session.
    let result = run_host_control_loop_inner(
        &mut stream,
        &displays,
        &mut audio_rx,
        session_generation,
        &grant,
        &session_lifetime,
    )
    .await;
    HOST.lock().clear_session_if_current(session_generation);
    result
}

async fn run_host_control_loop_inner(
    stream: &mut ControlStream,
    displays: &[DisplayInfo],
    audio_rx: &mut tokio::sync::mpsc::Receiver<AudioFramePayload>,
    session_generation: u64,
    grant: &HostGrantSnapshot,
    session_lifetime: &Arc<HostLifetime>,
) -> lumina_core::error::Result<()> {
    stream
        .send_message(&ControlMessage::display_list(displays))
        .await?;

    let supported_files = stream.file_transfer_status_enabled();
    let file_grant = grant.clone();
    let file_lifetime = session_lifetime.clone();
    let files = lumina_transport::file_transfers::FileTransferSession::new(
        lumina_transport::file_transfers::FileTransferSender::Quic(stream.split_sender()),
        supported_files,
    )
    .with_admission_guard(Arc::new(move || {
        let state = HOST.lock();
        state.owns_grant(&file_grant)
            && file_grant.allows("file_transfer")
            && !file_lifetime.stopped.load(Ordering::SeqCst)
            && state.session_generation.load(Ordering::SeqCst) == session_generation
            && state
                .session
                .as_ref()
                .is_some_and(|session| Arc::ptr_eq(&session.lifetime, &file_lifetime))
    }));
    let mut files = lumina_transport::file_transfers::FileTransferActor::new(files);
    let result = async {
    loop {
        tokio::select! {
            biased;
            result = files.wait_finished() => { result?; return Ok(()); }
            _ = grant.cancelled() => return Err(lumina_core::error::LuminaError::Auth("Host permission ended.".into())),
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
                let scope = match message.kind {
                    MSG_INPUT | MSG_SWITCH_SIDES => "input",
                    MSG_CLIPBOARD => "clipboard",
                    MSG_FILE_START | MSG_FILE_CHUNK | MSG_FILE_ACK | lumina_core::control::MSG_FILE_CANCEL | lumina_core::control::MSG_FILE_DOWNLOAD_REQUEST => "file_transfer",
                    #[cfg(unix)]
                    lumina_core::control::MSG_FOLDER_REQUEST => "file_transfer",
                    lumina_core::control::MSG_LIST_DIR => "file_transfer",
                    MSG_LIST_DISPLAYS | MSG_SELECT_DISPLAY | MSG_STREAM_CONFIG | MSG_DISPLAY_LIST |
                    MSG_COLLAB_CURSOR | MSG_COLLAB_PARTICIPANT | MSG_AUDIO_FRAME | MSG_VIEWER_VIDEO | MSG_REQUEST_KEYFRAME => "view",
                    _ => return Err(lumina_core::error::LuminaError::Auth("Unsupported host control.".into())),
                };
                if !host_grant_is_current(grant) || !grant.allows(scope) ||
                    HOST.lock().session_generation.load(Ordering::SeqCst) != session_generation {
                    return Err(lumina_core::error::LuminaError::Auth("Host permission ended.".into()));
                }
                #[cfg(test)]
                let _dispatch_guard = tests::pause_admitted_control(message.kind).await;
                if files.try_submit(&message, grant.allows("file_transfer"))? { continue; }
                match message.kind {
            MSG_LIST_DISPLAYS => {
                stream
                    .send_message(&ControlMessage::display_list(displays))
                    .await?;
            }
            MSG_CLIPBOARD => {
                if let Ok(text) = message.clipboard_text()
                    && !text.is_empty() {
                        tracing::info!("host clipboard from viewer ({} chars)", text.len());
                        host_forward_granted_control(
                            serde_json::json!({ "type": "clipboard", "text": text }).to_string(),
                            grant,
                            "clipboard",
                            session_generation,
                            session_lifetime,
                        );
                    }
            }
            MSG_SELECT_DISPLAY => match message.parse_select_display() {
                Ok(request) => {
                    let index = request.index;
                    let mut accepted = false;
                    if display_selection_is_valid(index, displays.len()) {
                        let state = HOST.lock();
                        if state.owns_grant(grant) && state.session_generation.load(Ordering::SeqCst) == session_generation {
                            state.selected_display.store(index, Ordering::SeqCst);
                            accepted = true;
                        }
                    } else {
                        tracing::warn!(
                            "rejecting out-of-range display selection {index} (have {})",
                            displays.len()
                        );
                    }
                    if let Some(reply) = ControlMessage::display_selection(&request, accepted) {
                        stream.send_message(&reply).await?;
                    }
                }
                Err(error) => {
                    tracing::warn!("invalid display selection on mobile host: {error}")
                }
            },
            MSG_REQUEST_KEYFRAME => apply_direct_capture_control(grant, session_generation, session_lifetime, message.kind)?,
            MSG_STREAM_CONFIG => match message.parse_stream_config() {
                Ok(config) => {
                    let state = HOST.lock();
                    if state.owns_grant(grant) && state.session_generation.load(Ordering::SeqCst) == session_generation
                        && state.session.as_ref().is_some_and(|session|
                            !session.lifetime.stopped.load(Ordering::SeqCst)
                            && Arc::ptr_eq(&session.grant.stop, &grant.stop))
                    {
                        state.apply_stream_config(config.max_width, config.max_height, config.bitrate_kbps, config.max_fps);
                    }
                },
                Err(error) => tracing::warn!("invalid stream config on mobile host: {error}"),
            },
            MSG_INPUT => match message.parse_input_json() {
                Ok(json) => {
                    // Reverse control active: stop injecting input locally.
                    if !host_switched_sides() {
                        host_forward_granted_control(json, grant, "input", session_generation, session_lifetime);
                    }
                }
                Err(error) => tracing::warn!("invalid input on mobile host: {error}"),
            },
            MSG_SWITCH_SIDES => {
                apply_direct_capture_control(grant, session_generation, session_lifetime, message.kind)?;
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
            MSG_AUDIO_FRAME | MSG_VIEWER_VIDEO => {
                tracing::trace!("host relayed control message {}", message.kind);
            }
            MSG_DISPLAY_LIST => {}
            other => tracing::warn!("host ignoring control message {other}"),
                }
            }
        }
    }
    }.await;
    let cleanup = files.shutdown().await;
    result.and(cleanup)
}

mod listener;

#[uniffi::export]
pub fn start_host(bind_addr: String, cert_path: String, _fps: u32) -> Result<(), LuminaFfiError> {
    let bind: SocketAddr = bind_addr
        .parse()
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let cert_path = PathBuf::from(cert_path);
    // Serialize listener creation with stop/restart, including the certificate write.
    let mut state = HOST.lock();
    if state.running.load(Ordering::SeqCst) {
        return Err(LuminaFfiError::AlreadyConnected);
    }
    let runtime =
        Arc::new(tokio::runtime::Runtime::new().map_err(|_| LuminaFfiError::ConnectionFailed)?);
    let server = {
        let _entered = runtime.enter();
        QuicServer::new(QuicConfig {
            bind_addr: bind,
            ..Default::default()
        })
        .map_err(|_| LuminaFfiError::ConnectionFailed)?
    };
    tls::write_certificate(&cert_path, server.identity())
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let host_identity = Arc::new(
        lumina_transport::HostIdentity::new(server.identity())
            .map_err(|_| LuminaFfiError::ConnectionFailed)?,
    );
    // Before the listener accepts anyone: viewers must never read or replace
    // the pinned certificate or the app's credential key through file access.
    private_paths::protect(Some(&cert_path));
    let lifetime = Arc::new(HostLifetime::default());
    #[cfg(test)]
    let _ = lifetime.listener_runtime.set(Arc::downgrade(&runtime));
    state.host_certificate = Some(server.identity().cert().as_ref().to_vec());
    state.host_identity = Some(host_identity.clone());
    state.listener_lifetime = Some(lifetime.clone());
    state.running.store(true, Ordering::SeqCst);
    drop(state);
    listener::spawn_listener(runtime, server, host_identity, lifetime);
    Ok(())
}

#[uniffi::export]
pub fn stop_host() -> Result<(), LuminaFfiError> {
    let mut state = HOST.lock();
    state.running.store(false, Ordering::SeqCst);
    revoke_grant_locked(&mut state);
    if let Some(lifetime) = state.listener_lifetime.take() {
        lifetime.stop();
    }
    state.host_certificate = None;
    state.host_identity = None;
    state.video_ready = None;
    state.keyframe_requested.store(false, Ordering::SeqCst);
    Ok(())
}

#[uniffi::export]
pub fn host_is_viewer_connected() -> bool {
    let direct_connected = HOST.lock().session.as_ref().is_some_and(|session| {
        !session.lifetime.stopped.load(Ordering::SeqCst)
            && !session.grant.stop.stopped.load(Ordering::SeqCst)
            && Instant::now() < session.grant.deadline
            && session.grant.allows("view")
    });
    #[cfg(feature = "webrtc")]
    {
        direct_connected || crate::webrtc_transport::webrtc_host_is_connected()
    }
    #[cfg(not(feature = "webrtc"))]
    {
        direct_connected
    }
}

#[uniffi::export]
pub fn host_stream_config() -> HostStreamConfig {
    HOST.lock().stream_config()
}

#[uniffi::export]
pub fn host_send_video_packet(packet: LuminaEncodedPacket) -> Result<(), LuminaFfiError> {
    let mut state = HOST.lock();
    if !state.running.load(Ordering::SeqCst) {
        return Err(LuminaFfiError::NotInitialized);
    }
    let mut video_packet = VideoPacket {
        width: packet.width,
        height: packet.height,
        timestamp_us: packet.timestamp_us,
        keyframe: packet.keyframe,
        encrypted: false,
        payload: packet.payload,
    };
    if let Some(session) = state.session.as_mut() {
        if session.lifetime.stopped.load(Ordering::SeqCst)
            || session.grant.stop.stopped.load(Ordering::SeqCst)
            || Instant::now() >= session.grant.deadline
            || !session.grant.allows("view")
        {
            // Capture remains active while invitations or viewers change.
            return Ok(());
        }
        encrypt_video_packet(&mut session.encryptor.lock(), &mut video_packet, &[])
            .map_err(|_| LuminaFfiError::Transport)?;
        return match session.packets.send(video_packet) {
            Ok(()) | Err(TrySendError::Full(_)) => Ok(()),
            Err(TrySendError::Disconnected(_)) => {
                let generation = state.session_generation.load(Ordering::SeqCst);
                state.clear_session_if_current(generation);
                Err(LuminaFfiError::Transport)
            }
        };
    }
    drop(state);
    #[cfg(feature = "webrtc")]
    {
        capture_publication_result(crate::webrtc_transport::webrtc_host_send_video_packet(
            video_packet,
        ))
    }
    #[cfg(not(feature = "webrtc"))]
    Ok(())
}

// No admitted peer is an expected capture state. Keep encoding and transport
// failures visible; only an absent or retired authority drops this packet.
#[cfg(feature = "webrtc")]
fn capture_publication_result(result: Result<(), LuminaFfiError>) -> Result<(), LuminaFfiError> {
    match result {
        Err(LuminaFfiError::NotInitialized | LuminaFfiError::AuthFailed)
            if HOST.lock().running.load(Ordering::SeqCst) =>
        {
            Ok(())
        }
        result => result,
    }
}

#[uniffi::export]
pub fn host_send_audio(samples: Vec<u8>) -> Result<(), LuminaFfiError> {
    if samples.is_empty() {
        return Ok(());
    }
    if !HOST.lock().running.load(Ordering::SeqCst) {
        return Err(LuminaFfiError::NotInitialized);
    }
    let Some(grant) = current_host_grant() else {
        return Ok(());
    };
    if !grant.allows("view") {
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
        capture_publication_result(crate::webrtc_transport::webrtc_host_send_control(
            &ControlMessage::audio_frame(&frame),
        ))
    }

    #[cfg(not(feature = "webrtc"))]
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    mod grants_tests;

    struct ControlDispatchPause {
        entered: tokio::sync::Semaphore,
        resume: tokio::sync::Semaphore,
        finished: tokio::sync::Semaphore,
    }
    pub(super) struct ControlDispatchGuard(Arc<ControlDispatchPause>);
    impl Drop for ControlDispatchGuard {
        fn drop(&mut self) {
            self.0.finished.add_permits(1);
        }
    }
    static CONTROL_DISPATCH_PAUSE: Mutex<Option<(u8, Arc<ControlDispatchPause>)>> =
        Mutex::new(None);

    pub(super) async fn pause_admitted_control(kind: u8) -> Option<ControlDispatchGuard> {
        let pause = {
            let mut pending = CONTROL_DISPATCH_PAUSE.lock();
            if pending.as_ref().is_some_and(|(wanted, _)| *wanted == kind) {
                pending.take().map(|(_, pause)| pause)
            } else {
                None
            }
        };
        if let Some(pause) = pause {
            pause.entered.add_permits(1);
            let permit = pause.resume.acquire().await.unwrap();
            permit.forget();
            return Some(ControlDispatchGuard(pause));
        }
        None
    }

    #[test]
    fn display_selection_validation_matches_advertised_list() {
        assert!(display_selection_is_valid(0, 1));
        assert!(display_selection_is_valid(2, 3));
        assert!(!display_selection_is_valid(3, 3));
        // No published list (webrtc app-host): the app validates on apply.
        assert!(display_selection_is_valid(0, 0));
    }

    #[test]
    fn host_without_owner_invitation_rejects_direct_handshake() {
        const CHILD: &str = "LUMINA_EMBEDDED_HOST_GRANT_CHILD";
        if std::env::var_os(CHILD).is_none() {
            let output = std::process::Command::new(std::env::current_exe().unwrap())
                .args([
                    "--exact",
                    "host::tests::host_without_owner_invitation_rejects_direct_handshake",
                    "--nocapture",
                ])
                .env(CHILD, "1")
                .output()
                .unwrap();
            assert!(
                output.status.success(),
                "actual embedded host child failed: {}\n{}",
                String::from_utf8_lossy(&output.stdout),
                String::from_utf8_lossy(&output.stderr)
            );
            return;
        }
        let reserve = std::net::UdpSocket::bind("127.0.0.1:0").unwrap();
        let address = reserve.local_addr().unwrap();
        drop(reserve);
        let cert = std::env::temp_dir().join(format!(
            "lumina-embedded-host-grant-{}.der",
            std::process::id()
        ));
        let runtime = tokio::runtime::Runtime::new().unwrap();
        start_host(address.to_string(), cert.to_string_lossy().into_owned(), 60).unwrap();
        let authenticated_without_invitation = runtime.block_on(async {
            let client = lumina_transport::quic::QuicClient::with_trusted_cert(
                QuicConfig {
                    bind_addr: "127.0.0.1:0".parse().unwrap(),
                    ..QuicConfig::default()
                },
                &tls::load_certificate(&cert).unwrap(),
            )
            .unwrap();
            let connection = client.connect(address).await.unwrap();
            let Ok(mut control) = connection.open_control_stream().await else {
                return false;
            };
            tokio::time::timeout(
                std::time::Duration::from_secs(4),
                lumina_transport::client_handshake(&mut control, &[]),
            )
            .await
            .is_ok_and(|result| result.is_ok())
        });
        let _ = stop_host();
        let _ = std::fs::remove_file(cert);
        assert!(
            !authenticated_without_invitation,
            "Embedded host authenticated a viewer without an owner-created invitation"
        );
    }
}

/// Capture consumes a recovery request only from the current host authority.
#[uniffi::export]
pub fn host_take_keyframe_request() -> bool {
    let state = HOST.lock();
    let active = state.running.load(Ordering::SeqCst)
        && state.host_grant.as_ref().is_some_and(|grant| {
            !grant.stop.stopped.load(Ordering::SeqCst)
                && Instant::now() < grant.deadline
                && grant.allows("view")
        });
    active && state.keyframe_requested.swap(false, Ordering::SeqCst)
}

#[cfg(feature = "webrtc")]
pub(crate) fn host_request_granted_keyframe(
    grant: &HostGrantSnapshot,
) -> Result<(), LuminaFfiError> {
    let state = HOST.lock();
    if !state.owns_grant(grant) {
        return Err(LuminaFfiError::AuthFailed);
    }
    state.keyframe_requested.store(true, Ordering::SeqCst);
    Ok(())
}

#[cfg(feature = "webrtc")]
pub(crate) fn host_granted_selected_display(grant: &HostGrantSnapshot) -> Option<usize> {
    let state = HOST.lock();
    state
        .owns_grant(grant)
        .then(|| state.selected_display.load(Ordering::SeqCst))
}

#[cfg(feature = "webrtc")]
pub(crate) fn host_apply_granted_selected_display(
    grant: &HostGrantSnapshot,
    index: usize,
) -> Result<(), LuminaFfiError> {
    let state = HOST.lock();
    if !state.owns_grant(grant) {
        return Err(LuminaFfiError::AuthFailed);
    }
    state.selected_display.store(index, Ordering::SeqCst);
    Ok(())
}
