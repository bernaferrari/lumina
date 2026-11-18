#[path = "companion_outbound.rs"]
mod companion_outbound;

#[cfg(test)]
use std::sync::atomic::AtomicBool;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc::SyncSender;
use std::sync::{Arc, LazyLock};
use std::time::Duration;

use crate::audio_playback;
use crate::audit;
use crate::clipboard_sync::{ClipboardWorker, HostClipboardChange, HostClipboardRelay};
use crate::input_injection;

use lumina_core::companion::CompanionActionKind;
use lumina_core::control::{
    ControlMessage, MSG_AUDIO_FRAME, MSG_CHAT, MSG_CLIPBOARD, MSG_COLLAB_CURSOR,
    MSG_COLLAB_PARTICIPANT, MSG_DIR_LIST, MSG_DISPLAY_LIST, MSG_FILE_ACK, MSG_INPUT, MSG_LIST_DIR,
    MSG_LIST_DISPLAYS, MSG_POWER_ACTION, MSG_REQUEST_KEYFRAME, MSG_SELECT_DISPLAY,
    MSG_SELECT_DISPLAY_PROVEN, MSG_SESSION_TRANSFER, MSG_SET_SCROLL_DIR, MSG_STREAM_CONFIG,
    MSG_VIEWER_VIDEO, MSG_VPN_START, MSG_VPN_STOP, MSG_WHITEBOARD, SelectDisplayPayload,
};
use lumina_core::file_browser::list_directory;

static VIEWER_AUDIO_TX: LazyLock<SyncSender<(u32, u8, Vec<u8>)>> =
    LazyLock::new(audio_playback::spawn_viewer_audio_playback);

/// Tests count admitted viewer audio instead of opening an output device.
#[cfg(test)]
pub(crate) static VIEWER_AUDIO_PLAYED: std::sync::atomic::AtomicUsize =
    std::sync::atomic::AtomicUsize::new(0);

#[cfg(test)]
fn count_viewer_audio_in_tests() -> bool {
    VIEWER_AUDIO_PLAYED.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
    true
}

fn play_viewer_audio(frame: lumina_core::control::AudioFramePayload) {
    #[cfg(test)]
    if count_viewer_audio_in_tests() {
        return;
    }
    let _ = VIEWER_AUDIO_TX.try_send((frame.sample_rate, frame.channels, frame.samples));
}
use crate::power_action::{self, DisconnectPowerAction, RemotePowerAction};
use crate::session_media::companion_lease;
use crate::stream_runtime::StreamRuntimeConfig;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct HostPermissions {
    pub view: bool,
    pub input: bool,
    pub clipboard: bool,
    pub files: bool,
    pub app_launch: bool,
    pub theme: bool,
    pub system: bool,
    pub admin: bool,
}

/// Map a paired device's scopes to the permission set it requests.
///
/// Private to this module on purpose: it is only ever called through
/// [`effective_permissions`], so no caller can turn device scopes into
/// session permissions without intersecting them with host policy.
fn permissions_for_scopes(scopes: &[String]) -> HostPermissions {
    HostPermissions {
        view: scopes.iter().any(|scope| scope == "view"),
        input: scopes.iter().any(|scope| scope == "input"),
        clipboard: scopes.iter().any(|scope| scope == "clipboard"),
        files: scopes
            .iter()
            .any(|scope| matches!(scope.as_str(), "file_transfer" | "files" | "file_access")),
        app_launch: scopes.iter().any(|scope| scope == "app_launch"),
        theme: scopes.iter().any(|scope| scope == "theme"),
        system: scopes.iter().any(|scope| scope == "system"),
        admin: scopes.iter().any(|scope| scope == "admin"),
    }
}

/// The only constructor of per-session permissions: the bitwise AND of what
/// the host was started with (CLI flags), what the paired device's scopes
/// grant, and what the host can currently provide.
///
/// A matched device's scopes can never widen a host restriction, and a host
/// restriction can never silently grant a scope the device was not paired
/// with. Callers that authenticate without device scopes (anonymous mode,
/// relay/MOQ sessions) use the host permission set directly, which already
/// reflects host policy.
pub(crate) fn effective_permissions(
    host: &HostPermissions,
    device_scopes: &[String],
    available: &HostPermissions,
) -> HostPermissions {
    let device = permissions_for_scopes(device_scopes);
    HostPermissions {
        view: host.view && device.view && available.view,
        input: host.input && device.input && available.input,
        clipboard: host.clipboard && device.clipboard && available.clipboard,
        files: host.files && device.files && available.files,
        app_launch: host.app_launch && device.app_launch && available.app_launch,
        theme: host.theme && device.theme && available.theme,
        system: host.system && device.system && available.system,
        admin: host.admin && device.admin && available.admin,
    }
}

use crate::control_transport::{ControlTransport, SendNow};
use crate::session_limits::SessionLimits;
use lumina_core::error::Result;
use lumina_encode::EncodedAudioFrame;
use tokio::sync::broadcast;
use tokio::time;
use tracing::{info, warn};

/// UNIX-epoch milliseconds, used for idle-timeout bookkeeping.
fn now_millis() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|duration| duration.as_millis() as u64)
        .unwrap_or(0)
}

/// Freshness window for relaying the capture loop's deliberate-skip stamp:
/// the skip branches run at frame cadence (≤ ~33 ms apart), so "a skip
/// within the last 2 s" means the loop is ACTIVELY skipping on an unchanged
/// desktop — anything staler is an encode path, a failure path, or a dead
/// worker, none of which may claim idle-but-healthy.
pub(crate) const DESKTOP_IDLE_SIGNAL_FRESHNESS_MS: u64 = 2_000;

/// Whether this session's control loop should relay the host's idle-but-
/// healthy production statement (`MSG_DESKTOP_IDLE`) on this tick: the
/// viewer subscribed to video AND the capture loop deliberately skipped an
/// unchanged desktop within the freshness window. Bounded to one message
/// per relay tick per subscribed session.
pub(crate) fn should_relay_desktop_idle(
    video_subscribed: bool,
    last_deliberate_skip_ms: u64,
    now_ms: u64,
) -> bool {
    video_subscribed
        && last_deliberate_skip_ms > 0
        && now_ms.saturating_sub(last_deliberate_skip_ms) <= DESKTOP_IDLE_SIGNAL_FRESHNESS_MS
}

/// Everything one session's dispatcher needs besides its transport. The
/// same struct drives direct QUIC, MoQ control-only and relay WebRTC
/// sessions, so limits, input activity, permissions, leases and
/// input-failure reporting cannot drift between transports.
pub(crate) struct ControlSession {
    pub display_index: Arc<crate::display_selection::DisplaySelection>,
    pub stream_config: Arc<StreamRuntimeConfig>,
    pub on_disconnect: DisconnectPowerAction,
    pub session_id: String,
    /// The paired device this session authenticated as, if it proved one;
    /// lets its own newer session take over a stale control lease.
    pub device: Option<companion_lease::DeviceClaim>,
    pub audio_rx: broadcast::Receiver<EncodedAudioFrame>,
    /// `--max-session` / `--idle-timeout` clocks. Every injected input (and
    /// every input-lease companion mutation) refreshes the idle clock.
    pub limits: SessionLimits,
    /// When false, viewer-requested power actions (reboot/shutdown/lock/
    /// logoff) are denied and audited. Sourced from `--allow-power-actions`.
    pub allow_power_actions: bool,
    /// Whether viewers may start a VPN tunnel (`--enable-vpn`); also requires
    /// a transport that can carry one.
    pub enable_vpn: bool,
    pub permissions: HostPermissions,
    /// The host-operator policy BEFORE the device-scope intersection, so
    /// companion denials can distinguish "disabled on this computer"
    /// (operator opt-in missing) from "not granted to this device".
    pub host_policy: HostPermissions,
    /// This session's video subscription and whether video is available.
    pub companion_media: Option<(tokio::sync::watch::Sender<bool>, bool)>,
    /// UNIX-millis stamp of the capture loop's most recent deliberate
    /// static-desktop skip, shared with the capture/encode worker (0 = never).
    pub desktop_idle_signal: Arc<AtomicU64>,
    pub cursor_rx: Option<
        tokio::sync::watch::Receiver<Option<lumina_core::remote_cursor::RemoteCursorUpdate>>,
    >,
}

/// The one control dispatcher shared by every transport.
pub(crate) async fn run_control_loop<T: ControlTransport>(
    transport: T,
    session: ControlSession,
) -> Result<()> {
    run_control_loop_with_replies(
        transport,
        session,
        crate::companion_snapshots::SnapshotReplies::default(),
    )
    .await
}

/// Production dispatch with its owned read lane supplied explicitly. Tests
/// can complete that lane without running compositor queries; input handlers,
/// authenticated stream ownership and outbound ordering remain the same.
async fn run_control_loop_with_replies<T: ControlTransport>(
    mut transport: T,
    session: ControlSession,
    snapshot_replies: crate::companion_snapshots::SnapshotReplies,
) -> Result<()> {
    let supported_files = transport.file_transfer_status_enabled();
    let files = transport.file_sender().map(|sender| {
        lumina_transport::file_transfers::FileTransferSession::new(sender, supported_files)
            .with_completion_callback(crate::audit::file_transfer_completion_callback(
                session.session_id.clone(),
            ))
    });
    run_control_loop_with_file_session(transport, session, snapshot_replies, files).await
}

async fn run_control_loop_with_file_session<T: ControlTransport>(
    mut transport: T,
    session: ControlSession,
    mut snapshot_replies: crate::companion_snapshots::SnapshotReplies,
    files: Option<lumina_transport::file_transfers::FileTransferSession>,
) -> Result<()> {
    let ControlSession {
        display_index,
        stream_config,
        on_disconnect,
        session_id,
        device,
        audio_rx,
        limits,
        allow_power_actions,
        enable_vpn,
        permissions,
        host_policy,
        companion_media,
        desktop_idle_signal,
        mut cursor_rx,
    } = session;
    let mut files = files.map(lumina_transport::file_transfers::FileTransferActor::new);
    // Session limits are enforced on their own task through the transport's
    // closer, so they fire even while this loop is parked in a handler.
    let _limits = limits.supervise(&session_id, transport.closer());
    let result = async {
        // The guard is intentionally created before the first fallible send so a
        // disconnect/cancellation on any exit path releases only this session's
        // companion control lease.
        let _lease_guard = companion_lease::SessionLeaseGuard::new(&session_id, device);
        let lease_registry = companion_lease::global_registry();

        let announced_displays = if permissions.view {
            let displays = available_displays();
            transport
                .send_now(&ControlMessage::display_list(&displays))
                .await?;
            info!("sent {} display(s) to viewer", displays.len());
            displays
        } else {
            Vec::new()
        };

        let mut session_loop = SessionLoop::start(
            &mut transport,
            &session_id,
            permissions,
            &stream_config,
            companion_media.as_ref(),
            &desktop_idle_signal,
            audio_rx,
        );
        session_loop.legacy_display_catalog = announced_displays;
        let context = DispatchContext {
            display_index: &display_index,
            stream_config: &stream_config,
            session_id: &session_id,
            allow_power_actions,
            enable_vpn,
            permissions,
            host_policy,
            limits: &limits,
            lease_registry,
            companion_media: companion_media.as_ref(),
            on_disconnect,
            desktop_idle_signal: &desktop_idle_signal,
        };
        session_loop
            .run(
                &context,
                &mut transport,
                files.as_mut(),
                &mut snapshot_replies,
                &mut cursor_rx,
            )
            .await
    }
    .await;
    let cleanup = match files {
        Some(mut files) => files.shutdown().await,
        None => Ok(()),
    };
    result.and(cleanup)
}

struct CompanionActionResult {
    response: Option<lumina_core::companion::CompanionResponse>,
    replay: crate::companion_replay::CompanionReplayCache,
    record_input: bool,
}

struct CompanionActionLane {
    active: Arc<std::sync::atomic::AtomicBool>,
    work: tokio::task::JoinSet<CompanionActionResult>,
}

impl Drop for CompanionActionLane {
    fn drop(&mut self) {
        self.active.store(false, Ordering::Release);
    }
}

/// The workers and per-session state one control loop owns while it runs.
///
/// Field order is drop order: it mirrors the reverse of the order in which
/// [`SessionLoop::start`] creates them, so teardown (audio relay, outbound
/// replies, the input owner, the VPN tunnel, background listings, the
/// clipboard worker) happens in the same sequence as when they were locals.
struct SessionLoop {
    legacy_display_catalog: Vec<lumina_core::control::DisplayInfo>,
    display_presentation: Option<PendingDisplayPresentation>,
    cursor_logged: bool,
    cursor_initial: bool,
    cursor_tick: time::Interval,
    clipboard_relay: HostClipboardRelay,
    _audio_task: crate::session_media::SessionTask,
    companion_outbound: companion_outbound::CompanionOutbound,
    // This connection's notification-content subscription. Every companion
    // request restates it (legacy absence = unsubscribed); that session's
    // snapshot responses carry titles/bodies/summaries only while true.
    notification_content_subscribed: bool,
    companion_replay: crate::companion_replay::CompanionReplayCache,
    companion_actions: CompanionActionLane,
    _fallback_media_rx: tokio::sync::watch::Receiver<bool>,
    fallback_media: tokio::sync::watch::Sender<bool>,
    // One native input handle per session. Drop releases held state on
    // cancellation or disconnect, in the task that owns the handle.
    input: input_injection::InputInjector,
    // Active VPN tunnel handle, if the viewer has started one. Teared down on
    // MSG_VPN_STOP or when the control loop exits (handle dropped).
    vpn: Option<crate::vpn_tunnel::VpnHandle>,
    idle_heartbeat: time::Interval,
    media_watch: Option<tokio::sync::watch::Receiver<bool>>,
    input_status_poll: time::Interval,
    background: tokio::task::JoinSet<ControlMessage>,
    clipboard: Option<ClipboardWorker>,
}

struct PendingDisplayPresentation {
    request: SelectDisplayPayload,
    generation: u64,
    deadline: time::Instant,
}

impl SessionLoop {
    /// Starts this session's workers, in the order the dispatcher has always
    /// created them.
    fn start<T: ControlTransport>(
        transport: &mut T,
        session_id: &str,
        permissions: HostPermissions,
        stream_config: &StreamRuntimeConfig,
        companion_media: Option<&(tokio::sync::watch::Sender<bool>, bool)>,
        desktop_idle_signal: &Arc<AtomicU64>,
        audio_rx: broadcast::Receiver<EncodedAudioFrame>,
    ) -> Self {
        // Host clipboard reads and PNG encoding run on this session's own
        // clipboard thread; the loop only receives changes.
        let clipboard = permissions.clipboard.then(ClipboardWorker::spawn);
        // Blocking filesystem work (directory listings) runs on the blocking
        // pool; its replies are enqueued from here as they complete.
        let background: tokio::task::JoinSet<ControlMessage> = tokio::task::JoinSet::new();
        // Lease and input-failure housekeeping runs on its own short tick so a
        // lost lease releases held keys promptly on every transport.
        let mut input_status_poll = time::interval(INPUT_STATUS_INTERVAL);
        input_status_poll.set_missed_tick_behavior(time::MissedTickBehavior::Delay);
        // Relay gate for the capture loop's deliberate-skip signal: only sessions
        // whose viewer currently subscribes to video may carry the idle-but-
        // healthy statement. The watch mirrors the session-intent media policy
        // (and MSG_VIEWER_VIDEO toggles), exactly like the video pump's own
        // subscription.
        let media_watch = companion_media.map(|(sender, _)| sender.subscribe());
        // One idle statement per 2 s per subscribed session — well inside the
        // viewer-side idle-freshness budget while never approaching frame cadence.
        let mut idle_heartbeat = time::interval(Duration::from_secs(2));
        idle_heartbeat.set_missed_tick_behavior(time::MissedTickBehavior::Delay);

        let vpn: Option<crate::vpn_tunnel::VpnHandle> = None;
        let input = input_injection::InputInjector::new_for_session(session_id);
        stream_config.request_keyframe();
        // Control-only sessions still need the companion protocol for snapshots
        // and lease handoff. This sender is not connected to video; it only keeps
        // the existing session-media API uniform when no video sender exists.
        let (fallback_media, _fallback_media_rx) = tokio::sync::watch::channel(false);
        // Request replay protection is scoped to this authenticated control
        // process. Reconnects receive a new session id and a fresh cache.
        let companion_replay = crate::companion_replay::CompanionReplayCache::new(session_id);
        let notification_content_subscribed = false;
        let reply_sink = transport.reply_sink();
        let companion_outbound = companion_outbound::CompanionOutbound::new(
            reply_sink.clone(),
            media_watch.clone(),
            desktop_idle_signal.clone(),
        );
        let _audio_task = spawn_audio_relay(
            transport.audio_lane(),
            companion_media.map(|(media, _)| media.clone()),
            permissions.view,
            audio_rx,
        );

        let clipboard_relay =
            HostClipboardRelay::new(reply_sink, transport.closer(), session_id.to_owned());

        // A watch retains one latest state, including its complete image for late subscribers.
        let mut cursor_tick = time::interval(Duration::from_millis(16));
        cursor_tick.set_missed_tick_behavior(time::MissedTickBehavior::Skip);
        Self {
            legacy_display_catalog: Vec::new(),
            display_presentation: None,
            cursor_logged: false,
            cursor_initial: true,
            cursor_tick,
            clipboard_relay,
            _audio_task,
            companion_outbound,
            notification_content_subscribed,
            companion_replay,
            companion_actions: CompanionActionLane {
                active: Arc::new(std::sync::atomic::AtomicBool::new(true)),
                work: tokio::task::JoinSet::new(),
            },
            _fallback_media_rx,
            fallback_media,
            input,
            vpn,
            idle_heartbeat,
            media_watch,
            input_status_poll,
            background,
            clipboard,
        }
    }

    /// The dispatcher proper: one `select!` over every event source of the
    /// session until the viewer disconnects or a file transfer ends it.
    async fn run<T: ControlTransport>(
        &mut self,
        context: &DispatchContext<'_>,
        transport: &mut T,
        mut files: Option<&mut lumina_transport::file_transfers::FileTransferActor>,
        snapshot_replies: &mut crate::companion_snapshots::SnapshotReplies,
        cursor_rx: &mut Option<
            tokio::sync::watch::Receiver<Option<lumina_core::remote_cursor::RemoteCursorUpdate>>,
        >,
    ) -> Result<()> {
        loop {
            tokio::select! {
                result = wait_files_finished(files.as_deref_mut()) => { result?; break; }
                failure = self.companion_outbound.failed() => {
                    failure?;
                }
                response = snapshot_replies.next() => {
                    if let Some(response) = response {
                        self.companion_outbound.enqueue(response)?;
                    }
                }
                _ = self.cursor_tick.tick(), if cursor_rx.is_some() => {
                    let rx = cursor_rx.as_mut().expect("guarded cursor receiver");
                    self.relay_cursor(rx, context.display_index);
                }
                message_result = transport.recv_message() => {
                    let message = match message_result {
                        Ok(message) => message,
                        Err(error) => {
                            warn!("control channel closed: {error}");
                            power_action::execute(context.on_disconnect);
                            break;
                        }
                    };
                    self.dispatch_message(
                        context,
                        transport,
                        files.as_deref_mut(),
                        snapshot_replies,
                        message,
                    )
                    .await?;
                }
                _ = self.input_status_poll.tick() => self.poll_input_status(context)?,
                result = self.companion_actions.work.join_next(), if !self.companion_actions.work.is_empty() => {
                    let result = result.expect("active companion action")
                        .map_err(|error| lumina_core::error::LuminaError::Other(error.to_string()))?;
                    self.companion_replay = result.replay;
                    if let Some(mut response) = result.response {
                        if !self.notification_content_subscribed && let Some(snapshot) = response.snapshot.as_mut() {
                            crate::companion::strip_notification_content(snapshot);
                        }
                        if result.record_input && response.error.is_none() {
                            context.limits.record_input();
                        }
                        self.companion_outbound.enqueue(response)?;
                    }
                }
                change = next_clipboard_change(&mut self.clipboard) => {
                    self.forward_clipboard_change(change);
                }
                listing = self.background.join_next(), if !self.background.is_empty() => {
                    match listing {
                        Some(Ok(reply)) => self.companion_outbound.enqueue_message(reply)?,
                        Some(Err(error)) => warn!("directory listing task failed: {error}"),
                        None => {}
                    }
                }
                _ = self.idle_heartbeat.tick() => self.relay_idle_health(context.desktop_idle_signal),
            }
        }
        Ok(())
    }

    /// Forward the latest host cursor state to a video-subscribed viewer.
    fn relay_cursor(
        &mut self,
        rx: &mut tokio::sync::watch::Receiver<
            Option<lumina_core::remote_cursor::RemoteCursorUpdate>,
        >,
        display_index: &crate::display_selection::DisplaySelection,
    ) {
        if !self.cursor_initial && !rx.has_changed().unwrap_or(false) {
            return;
        }
        self.cursor_initial = false;
        let update = rx
            .borrow_and_update()
            .clone()
            .filter(|update| update.display_index as usize == display_index.index());
        let video_subscribed = self
            .media_watch
            .as_ref()
            .is_some_and(|media| *media.borrow());
        if !self.cursor_logged {
            self.cursor_logged = true;
            tracing::info!(
                video_subscribed,
                has_watch = self.media_watch.is_some(),
                "cursor stream: first tick"
            );
        }
        if !video_subscribed {
            self.cursor_initial = true;
            return;
        }
        let update = update.unwrap_or(lumina_core::remote_cursor::RemoteCursorUpdate {
            display_index: display_index.index() as u32,
            visible: false,
            x: 0.0,
            y: 0.0,
            shape: None,
            reset: true,
        });
        self.companion_outbound.update_cursor(update);
    }

    /// Route one received message: companion requests go to the companion
    /// protocol, everything else through the admission gate to its handler.
    async fn dispatch_message<T: ControlTransport>(
        &mut self,
        context: &DispatchContext<'_>,
        transport: &mut T,
        files: Option<&mut lumina_transport::file_transfers::FileTransferActor>,
        snapshot_replies: &mut crate::companion_snapshots::SnapshotReplies,
        message: ControlMessage,
    ) -> Result<()> {
        if message.kind == lumina_core::control::MSG_COMPANION_REQUEST {
            return self
                .handle_companion_request(context, snapshot_replies, &message)
                .await;
        }
        if !admit_control_message(
            &message,
            context.permissions,
            context.stream_config,
            context.lease_registry,
            context.session_id,
            &mut self.input,
        ) {
            return Ok(());
        }
        // Any admitted injected input refreshes the idle-timeout clock.
        if message.kind == MSG_INPUT {
            context.limits.record_input();
        }
        if let Some(files) = files
            && files.try_submit(&message, context.permissions.files)?
        {
            return Ok(());
        }
        self.handle_control_message(context, transport, message)
            .await
    }

    async fn handle_companion_request(
        &mut self,
        context: &DispatchContext<'_>,
        snapshot_replies: &mut crate::companion_snapshots::SnapshotReplies,
        message: &ControlMessage,
    ) -> Result<()> {
        let DispatchContext {
            session_id,
            permissions,
            host_policy,
            lease_registry,
            ..
        } = *context;
        let (media, video_available) = context
            .companion_media
            .map(|(media, video_available)| (media, *video_available))
            .unwrap_or((&self.fallback_media, false));
        if let Some(queued) = snapshot_replies.try_queue(
            message,
            crate::companion_snapshots::SnapshotContext {
                media: media.clone(),
                permissions,
                host_policy,
                video_available,
                session_id: session_id.to_owned(),
            },
        ) {
            self.notification_content_subscribed = queued.notification_content;
            self.companion_outbound
                .set_notification_content(self.notification_content_subscribed);
            if let Some(response) = queued.immediate_response {
                self.companion_outbound.enqueue(response)?;
            }
            release_input_if_control_lease_lost(&mut self.input, lease_registry, session_id);
            return Ok(());
        }
        // RemoteKey uses the same input owner as the low-level input stream.
        // Other desktop actions can run with no access to that owner.
        if message.payload.len() <= lumina_core::companion::COMPANION_MAX_REQUEST_BYTES
            && let Ok(request) =
                serde_json::from_slice::<lumina_core::companion::CompanionRequest>(&message.payload)
            && request.correlation_id().is_ok()
            && request.action.validate_wire().is_ok()
            && request
                .control_lease_command()
                .is_ok_and(|command| command.is_none())
            && request.action.action_type != crate::device_activity::VIEWER_NAME_ACTION
            && request.action.action_type != "video_intent"
        {
            self.notification_content_subscribed =
                request.action.subscribes_to_notification_content();
            self.companion_outbound
                .set_notification_content(self.notification_content_subscribed);
            if !self.companion_actions.work.is_empty() {
                self.companion_outbound.enqueue(
                    lumina_core::companion::CompanionResponse::rejected(
                        request.request_id,
                        "another desktop action is still running",
                    ),
                )?;
                return Ok(());
            }
            if request.action.kind() != CompanionActionKind::RemoteKey {
                let mut notification_content = self.notification_content_subscribed;
                let mut replay = std::mem::replace(
                    &mut self.companion_replay,
                    crate::companion_replay::CompanionReplayCache::new(session_id),
                );
                let record_input =
                    permissions.input && request.action.policy().permission.requires_input_lease();
                let requires_lease =
                    crate::session_media::companion_mutation_requires_control_lease(&request);
                let session_id = session_id.to_owned();
                let active = self.companion_actions.active.clone();
                let media = media.clone();
                let message = message.clone();
                self.companion_actions.work.spawn(async move {
                    let mut unused_input =
                        input_injection::InputInjector::new_for_session(&session_id);
                    let owner = session_id.clone();
                    let response = crate::session_media::handle_companion_guarded(
                        &message,
                        &media,
                        permissions,
                        host_policy,
                        video_available,
                        &session_id,
                        lease_registry,
                        &mut replay,
                        &mut unused_input,
                        &mut notification_content,
                        Some(Box::new(move || {
                            active.load(Ordering::Acquire)
                                && (!requires_lease
                                    || lease_registry.can_mutate(&owner, crate::now_millis()))
                        })),
                    )
                    .await;
                    CompanionActionResult {
                        response,
                        replay,
                        record_input,
                    }
                });
                return Ok(());
            }
        }
        let response = crate::session_media::handle_companion(
            message,
            media,
            permissions,
            host_policy,
            video_available,
            session_id,
            lease_registry,
            &mut self.companion_replay,
            &mut self.input,
            &mut self.notification_content_subscribed,
        )
        .await;
        self.companion_outbound
            .set_notification_content(self.notification_content_subscribed);
        if let Some(response) = response {
            if response.error.is_none()
                && permissions.input
                && serde_json::from_slice::<lumina_core::companion::CompanionRequest>(
                    &message.payload,
                )
                .is_ok_and(|request| {
                    request.action.kind() != CompanionActionKind::Snapshot
                        && request.action.policy().permission.requires_input_lease()
                })
            {
                context.limits.record_input();
            }
            self.companion_outbound.enqueue(response)?;
        }
        if let Some(event) = take_input_failure_message(&mut self.input) {
            self.companion_outbound.enqueue_message(event)?;
        }
        release_input_if_control_lease_lost(&mut self.input, lease_registry, session_id);
        Ok(())
    }

    /// Lease and input-failure housekeeping on its own short tick.
    fn poll_input_status(&mut self, context: &DispatchContext<'_>) -> Result<()> {
        if context.display_index.current_output().is_none() {
            self.input.release_owner();
        }
        release_input_if_control_lease_lost(
            &mut self.input,
            context.lease_registry,
            context.session_id,
        );
        if let Some(event) = take_input_failure_message(&mut self.input) {
            self.companion_outbound.enqueue_message(event)?;
        }
        if let Some(pending) = &self.display_presentation {
            let frame = context.display_index.first_frame_for(pending.generation);
            if frame.is_some() || time::Instant::now() >= pending.deadline {
                let pending = self
                    .display_presentation
                    .take()
                    .expect("pending display presentation");
                if let Some(reply) =
                    ControlMessage::display_selection_with_frame(&pending.request, true, frame)
                {
                    self.companion_outbound.enqueue_message(reply)?;
                }
            }
        }
        Ok(())
    }

    fn forward_clipboard_change(&mut self, change: Option<HostClipboardChange>) {
        match change {
            None => {
                warn!("host clipboard worker stopped; clipboard sync to the viewer is off");
                self.clipboard = None;
            }
            Some(change) => self.clipboard_relay.publish(change),
        }
    }

    fn request_display_selection(
        &mut self,
        message: &ControlMessage,
        context: &DispatchContext<'_>,
    ) -> Result<()> {
        let request = match message.parse_select_display() {
            Ok(request) => request,
            Err(error) => {
                warn!("invalid display selection: {error}");
                return Ok(());
            }
        };
        let needs_presentation = message.kind == MSG_SELECT_DISPLAY_PROVEN;
        let can_confirm = !needs_presentation
            || (request.request_id.is_some_and(|id| id != 0)
                && request.display_name.is_some()
                && self
                    .media_watch
                    .as_ref()
                    .is_some_and(|media| *media.borrow()));
        let accepted = can_confirm
            && select_display(
                &request,
                context,
                &self.legacy_display_catalog,
                needs_presentation,
            );
        if accepted {
            self.cursor_initial = true;
            self.input.release_owner();
            context.stream_config.request_keyframe();
            if let Some(previous) = self.display_presentation.take()
                && let Some(reply) = ControlMessage::display_selection(&previous.request, false)
            {
                self.companion_outbound.enqueue_message(reply)?;
            }
            if needs_presentation {
                self.display_presentation = Some(PendingDisplayPresentation {
                    request,
                    generation: context.display_index.request().generation,
                    deadline: time::Instant::now() + Duration::from_secs(4),
                });
                return Ok(());
            }
        }
        if let Some(reply) = ControlMessage::display_selection(&request, accepted) {
            self.companion_outbound.enqueue_message(reply)?;
        }
        Ok(())
    }

    fn relay_idle_health(&mut self, desktop_idle_signal: &AtomicU64) {
        // Idle-but-healthy relay (static-desktop skip): the
        // statement is host-originated production evidence, not
        // connection activity — it is sent ONLY when the
        // capture loop is actively taking deliberate-skip
        // branches and this viewer subscribes to video.
        let video_subscribed = self
            .media_watch
            .as_mut()
            .map(|watch| *watch.borrow_and_update())
            .unwrap_or(false);
        if should_relay_desktop_idle(
            video_subscribed,
            desktop_idle_signal.load(Ordering::Relaxed),
            now_millis(),
        ) {
            self.companion_outbound.update_idle_health();
        }
    }
}

/// Audio is latency-tolerant bulk traffic on the SAME control channel
/// (MSG_AUDIO_FRAME records — a dedicated audio stream would be a
/// coordinated wire-protocol bump across every consumer: the browser
/// viewer via the web gateway, the Android FFI pumps, and the WebRTC
/// path all parse audio as control messages and drain only the control
/// channel). Isolation inside that wire: frames are enqueued — never
/// awaited — on the transport's bounded, drop-oldest audio lane, so a
/// stalled consumer can only drop audio frames while queued control
/// messages (responses, lease acks) keep flowing.
///
/// Session ownership cancels this relay even when the control loop is
/// aborted. Otherwise its receiver keeps speaker capture alive forever.
fn spawn_audio_relay(
    audio_outbound: crate::control_transport::AudioLane,
    audio_media: Option<tokio::sync::watch::Sender<bool>>,
    view: bool,
    mut audio_rx: broadcast::Receiver<EncodedAudioFrame>,
) -> crate::session_media::SessionTask {
    crate::session_media::SessionTask(tokio::spawn(async move {
        loop {
            match audio_rx.recv().await {
                Ok(frame) => {
                    if !view || audio_media.as_ref().is_some_and(|media| !*media.borrow()) {
                        continue;
                    }
                    audio_outbound.try_send(ControlMessage::audio_frame(
                        &lumina_core::control::AudioFramePayload {
                            timestamp_us: frame.timestamp_us,
                            sample_rate: frame.sample_rate,
                            channels: frame.channels,
                            samples: frame.data,
                        },
                    ));
                }
                Err(broadcast::error::RecvError::Lagged(_)) => {}
                Err(broadcast::error::RecvError::Closed) => break,
            }
        }
    }))
}

/// Resolves when the session's file-transfer actor finishes; never without one.
async fn wait_files_finished(
    files: Option<&mut lumina_transport::file_transfers::FileTransferActor>,
) -> Result<()> {
    match files {
        Some(files) => files.wait_finished().await,
        None => std::future::pending().await,
    }
}

/// The next host clipboard change; never resolves once the worker is gone.
async fn next_clipboard_change(
    clipboard: &mut Option<ClipboardWorker>,
) -> Option<HostClipboardChange> {
    match clipboard.as_mut() {
        Some(worker) => worker.next_change().await,
        None => std::future::pending().await,
    }
}

/// Directory listings one session may have running on the blocking pool.
const MAX_PENDING_DIR_LISTINGS: usize = 4;

/// Runs on the blocking pool only.
fn list_directory_blocking(path: &str) -> lumina_core::file_browser::DirListPayload {
    #[cfg(test)]
    dir_listing_gate::wait(path);
    list_directory(path)
}

/// Test seam: holds listings of `held-listing*` paths, standing in for a
/// slow filesystem, so tests can prove the dispatcher keeps running.
#[cfg(test)]
pub(crate) mod dir_listing_gate {
    use std::sync::{Condvar, Mutex};

    static HELD: Mutex<bool> = Mutex::new(false);
    static RELEASED: Condvar = Condvar::new();

    pub(crate) fn hold() {
        *HELD.lock().unwrap() = true;
    }

    pub(crate) fn release() {
        *HELD.lock().unwrap() = false;
        RELEASED.notify_all();
    }

    pub(super) fn wait(path: &str) {
        if !path.starts_with("held-listing") {
            return;
        }
        let mut held = HELD.lock().unwrap();
        while *held {
            held = RELEASED.wait(held).unwrap();
        }
    }
}

fn failed_listing(path: &str, error: String) -> lumina_core::file_browser::DirListPayload {
    lumina_core::file_browser::DirListPayload {
        request_id: None,
        folder_transfer: None,
        current_path: path.to_owned(),
        parent_path: None,
        entries: Vec::new(),
        shortcuts: Vec::new(),
        error: Some(error),
        truncated: false,
    }
}

/// Lease and input-failure housekeeping cadence.
const INPUT_STATUS_INTERVAL: Duration = Duration::from_millis(250);

/// Per-session values every message handler reads.
struct DispatchContext<'a> {
    display_index: &'a Arc<crate::display_selection::DisplaySelection>,
    stream_config: &'a Arc<StreamRuntimeConfig>,
    session_id: &'a str,
    allow_power_actions: bool,
    enable_vpn: bool,
    permissions: HostPermissions,
    host_policy: HostPermissions,
    limits: &'a SessionLimits,
    lease_registry: &'static companion_lease::CompanionLeaseRegistry,
    /// This session's video subscription and whether video is available.
    companion_media: Option<&'a (tokio::sync::watch::Sender<bool>, bool)>,
    on_disconnect: DisconnectPowerAction,
    desktop_idle_signal: &'a AtomicU64,
}

/// The admission gate every non-companion message passes, on every
/// transport: raw input needs the input permission AND the control lease;
/// shared desktop/video mutations need the lease. Returns false (after
/// releasing held input when the lease is gone) for a rejected message.
pub(crate) fn admit_control_message(
    message: &ControlMessage,
    permissions: HostPermissions,
    stream_config: &StreamRuntimeConfig,
    leases: &companion_lease::CompanionLeaseRegistry,
    session_id: &str,
    input: &mut input_injection::InputInjector,
) -> bool {
    if message.kind == MSG_INPUT {
        let owns_lease = leases.can_mutate(session_id, now_millis());
        if !raw_input_authorized(permissions, owns_lease) {
            if !owns_lease {
                release_input_if_control_lease_lost(input, leases, session_id);
            }
            // Keep the permission gate fail-closed and add ownership as a
            // second requirement: a read-only session never reaches InputInjector.
            warn!(session = %session_id, "raw input rejected: input permission and companion control lease are required");
            return false;
        }
    }
    if control_message_requires_lease(message.kind)
        && !(message.kind == MSG_STREAM_CONFIG && stream_config.viewer_owned())
        && !leases.can_mutate(session_id, now_millis())
    {
        release_input_if_control_lease_lost(input, leases, session_id);
        warn!(session = %session_id, kind = message.kind, "control mutation rejected: companion control lease is not owned");
        return false;
    }
    true
}

#[cfg(test)]
mod desktop_idle_tests {
    use super::*;

    #[test]
    fn active_deliberate_skip_relayed_only_to_video_subscribers() {
        let now = 10_000u64;
        // Fresh deliberate skip + subscribed viewer: relay.
        assert!(should_relay_desktop_idle(true, now - 500, now));
        // Same fresh skip, but the viewer turned video off: never relay —
        // an unsubscribed session must not consume idle statements.
        assert!(!should_relay_desktop_idle(false, now - 500, now));
    }

    #[test]
    fn stale_or_absent_skip_stamp_never_relayed() {
        let now = 10_000u64;
        // The capture loop stopped skipping (encoding, failed, or dead):
        // past the freshness window the statement must go quiet, so the
        // viewer's health policy can fall back to Interrupted.
        assert!(!should_relay_desktop_idle(
            true,
            now - DESKTOP_IDLE_SIGNAL_FRESHNESS_MS - 1,
            now
        ));
        // Exactly at the window edge is still fresh.
        assert!(should_relay_desktop_idle(
            true,
            now - DESKTOP_IDLE_SIGNAL_FRESHNESS_MS,
            now
        ));
        // Never skipped (0) — e.g. companion-only host without a worker.
        assert!(!should_relay_desktop_idle(true, 0, now));
    }
}

pub(crate) fn raw_input_authorized(permissions: HostPermissions, owns_lease: bool) -> bool {
    permissions.input && owns_lease
}

pub(crate) fn take_input_failure_message(
    input: &mut input_injection::InputInjector,
) -> Option<ControlMessage> {
    input
        .take_failure()
        .map(|event| ControlMessage::chat(event.wire_message(), true))
}

/// Mutations that affect shared desktop/video control state must be issued by
/// the current companion controller on every transport. File and clipboard
/// permissions remain separate capabilities and do not grant desktop control.
pub(crate) fn control_message_requires_lease(kind: u8) -> bool {
    matches!(kind, MSG_SET_SCROLL_DIR | MSG_STREAM_CONFIG)
}

pub(crate) fn release_input_if_control_lease_lost(
    input: &mut input_injection::InputInjector,
    leases: &companion_lease::CompanionLeaseRegistry,
    session_id: &str,
) {
    if !leases.can_mutate(session_id, now_millis()) {
        // Dropping the per-session owner invokes worker-owned cleanup and
        // releases every held key/button, including when the lease expired
        // without a new input packet. Do not recreate an owner for observers.
        input.release_owner();
    }
}

impl SessionLoop {
    /// Handle one admitted, non-companion control message by its family.
    async fn handle_control_message<T: ControlTransport>(
        &mut self,
        context: &DispatchContext<'_>,
        transport: &mut T,
        message: ControlMessage,
    ) -> Result<()> {
        let permissions = context.permissions;
        let session_id = context.session_id;
        match message.kind {
            MSG_LIST_DISPLAYS if permissions.view => {
                let displays = available_displays();
                self.companion_outbound
                    .enqueue_message(ControlMessage::display_list(&displays))?;
                if message.requests_display_selection()
                    && !lumina_capture::portal_view_only()
                    && let Some(active) = context.display_index.current_output()
                {
                    self.companion_outbound
                        .enqueue_message(ControlMessage::observed_display(active.index))?;
                }
            }
            MSG_CLIPBOARD if permissions.clipboard => {
                apply_viewer_clipboard(&message, self.clipboard.as_ref(), session_id)
            }
            MSG_SELECT_DISPLAY | MSG_SELECT_DISPLAY_PROVEN if permissions.view => {
                self.request_display_selection(&message, context)?;
            }
            MSG_REQUEST_KEYFRAME if permissions.view && message.payload.is_empty() => {
                context.stream_config.request_keyframe();
            }
            MSG_STREAM_CONFIG if permissions.view => {
                apply_stream_config(&message, context.stream_config)
            }
            MSG_LIST_DIR if permissions.files => {
                list_directory_in_background(
                    &message,
                    &mut self.background,
                    &self.companion_outbound,
                )?;
            }
            MSG_COLLAB_CURSOR => relay_collab_cursor(&message, &self.companion_outbound)?,
            MSG_COLLAB_PARTICIPANT => relay_collab_participant(&message, &self.companion_outbound)?,
            // Viewer audio plays on the host's speakers: it acts on the host like
            // input does, so a view-only session is never heard.
            MSG_AUDIO_FRAME if permissions.input => match message.parse_audio_frame() {
                Ok(frame) => play_viewer_audio(frame),
                Err(error) => warn!("invalid audio frame: {error}"),
            },
            MSG_AUDIO_FRAME => {
                tracing::debug!("viewer audio dropped: input permission is not granted");
            }
            MSG_VIEWER_VIDEO => log_viewer_video(&message),
            // Coordinate contract: see `inject_viewer_input`.
            MSG_INPUT if permissions.input => {
                inject_viewer_input(&message, context, &mut self.input, &self.companion_outbound)?
            }
            MSG_SET_SCROLL_DIR if permissions.input => {
                set_scroll_direction(&message, &mut self.input)
            }
            MSG_FILE_ACK | MSG_DISPLAY_LIST | MSG_DIR_LIST => {}
            MSG_CHAT => log_chat(&message),
            MSG_WHITEBOARD => log_whiteboard(&message),
            MSG_POWER_ACTION if permissions.admin => {
                handle_power_action(&message, context, transport, &self.companion_outbound).await?
            }
            MSG_POWER_ACTION => {
                warn!("remote power action rejected: administration permission is not granted");
                audit::record_connection_rejected(session_id, "power_permission_denied");
            }
            MSG_SESSION_TRANSFER if permissions.view => {
                record_session_transfer(&message, session_id)
            }
            MSG_SET_SCROLL_DIR | MSG_SESSION_TRANSFER => {
                warn!(
                    "control message {} rejected: permission is not granted",
                    message.kind
                );
            }
            MSG_VPN_START if permissions.admin => {
                start_vpn(
                    &message,
                    context,
                    transport,
                    &mut self.vpn,
                    &self.companion_outbound,
                )
                .await?
            }
            MSG_VPN_START => {
                warn!("VPN start rejected: administration permission is not granted");
                audit::record_connection_rejected(session_id, "vpn_permission_denied");
            }
            MSG_VPN_STOP if permissions.admin => stop_vpn(&mut self.vpn, session_id),
            MSG_VPN_STOP => {
                warn!("VPN stop rejected: administration permission is not granted");
            }
            other => warn!("unexpected control message type: {other}"),
        }
        Ok(())
    }
}

fn stop_vpn(vpn: &mut Option<crate::vpn_tunnel::VpnHandle>, session_id: &str) {
    if let Some(handle) = vpn.take() {
        handle.stop();
        info!("VPN tunnel torn down for {session_id}");
    }
}

fn apply_viewer_clipboard(
    message: &ControlMessage,
    clipboard: Option<&ClipboardWorker>,
    session_id: &str,
) {
    match message.parse_clipboard() {
        Ok(payload) => {
            if !payload.text.is_empty() {
                info!(
                    "clipboard updated from viewer ({} chars)",
                    payload.text.len()
                );
            }
            if payload.has_image() {
                let byte_count = payload.image_bytes().map(|bytes| bytes.len()).unwrap_or(0);
                info!("clipboard image updated from viewer ({byte_count} bytes)");
            }
            // Decoding and the clipboard write happen on the worker,
            // which also remembers the update so it is not echoed back.
            if let Some(worker) = clipboard {
                worker.apply_from_viewer(payload);
            }
            audit::record_clipboard_sync(session_id, "to_host");
        }
        Err(error) => warn!("invalid clipboard payload: {error}"),
    }
}

fn available_displays() -> Vec<lumina_core::control::DisplayInfo> {
    if lumina_capture::portal_view_only() {
        return Vec::new();
    }
    crate::output_metadata::snapshot().displays.clone()
}

fn select_display(
    request: &SelectDisplayPayload,
    context: &DispatchContext<'_>,
    legacy_display_catalog: &[lumina_core::control::DisplayInfo],
    require_unique_name: bool,
) -> bool {
    let index = request.index;
    let catalog = crate::output_metadata::snapshot();
    let expected_name = request.display_name.as_deref().or_else(|| {
        legacy_display_catalog
            .iter()
            .find(|display| display.index == index)
            .map(|display| display.name.as_str())
    });
    let accepted = request.frame_proof
        && !lumina_capture::portal_view_only()
        && expected_name.is_some_and(|name| {
            let mut matches = catalog
                .displays
                .iter()
                .filter(|display| display.name == name);
            if name.is_empty() {
                false
            } else if require_unique_name {
                matches.next().is_some_and(|display| display.index == index)
                    && matches.next().is_none()
            } else {
                matches.any(|display| display.index == index)
            }
        })
        && context.display_index.select_from_catalog(index, &catalog);
    if accepted {
        info!("viewer selected display {index}");
    } else {
        warn!("rejecting unavailable display selection {index}");
    }
    accepted
}

fn apply_stream_config(message: &ControlMessage, stream_config: &StreamRuntimeConfig) {
    match message.parse_stream_config() {
        Ok(config) => {
            stream_config.apply(
                config.max_width,
                config.max_height,
                config.bitrate_kbps,
                config.max_fps,
                &config.color_space,
            );
            info!(
                "viewer stream config: {}x{} {}kbps {}fps {}",
                config.max_width,
                config.max_height,
                config.bitrate_kbps,
                config.max_fps,
                config.color_space
            );
        }
        Err(error) => warn!("invalid stream config: {error}"),
    }
}

fn list_directory_in_background(
    message: &ControlMessage,
    background: &mut tokio::task::JoinSet<ControlMessage>,
    companion_outbound: &companion_outbound::CompanionOutbound,
) -> Result<()> {
    match message.parse_list_dir() {
        // Listing a directory is blocking filesystem work (slow disks,
        // network mounts): run it on the blocking pool, never here.
        Ok(request) if background.len() < MAX_PENDING_DIR_LISTINGS => {
            background.spawn(async move {
                let path = request.path.clone();
                let mut listing =
                    tokio::task::spawn_blocking(move || list_directory_blocking(&path))
                        .await
                        .unwrap_or_else(|error| {
                            failed_listing(&request.path, format!("Listing failed: {error}"))
                        });
                listing.request_id = request.request_id;
                ControlMessage::dir_list(&listing)
            });
        }
        Ok(request) => {
            warn!("directory listing rejected: too many listings in flight");
            let mut listing = failed_listing(
                &request.path,
                "The computer is still listing other folders. Try again.".into(),
            );
            listing.request_id = request.request_id;
            companion_outbound.enqueue_message(ControlMessage::dir_list(&listing))?;
        }
        Err(error) => warn!("invalid list dir request: {error}"),
    }
    Ok(())
}

fn relay_collab_cursor(
    message: &ControlMessage,
    companion_outbound: &companion_outbound::CompanionOutbound,
) -> Result<()> {
    match message.parse_collab_cursor() {
        Ok(cursor) => {
            info!(
                "collab cursor {} ({}, {}) active={}",
                cursor.name, cursor.x, cursor.y, cursor.active
            );
            companion_outbound.enqueue_message(ControlMessage::collab_cursor(&cursor))?;
        }
        Err(error) => warn!("invalid collab cursor: {error}"),
    }
    Ok(())
}

fn relay_collab_participant(
    message: &ControlMessage,
    companion_outbound: &companion_outbound::CompanionOutbound,
) -> Result<()> {
    match message.parse_collab_participant() {
        Ok(participant) => {
            info!(
                "collab participant {} joined={}",
                participant.name, participant.joined
            );
            companion_outbound.enqueue_message(ControlMessage::collab_participant(&participant))?;
        }
        Err(error) => warn!("invalid collab participant: {error}"),
    }
    Ok(())
}

fn log_viewer_video(message: &ControlMessage) {
    match message.parse_viewer_video() {
        Ok(video) => info!(
            "viewer video {}x{} keyframe={} ({} bytes)",
            video.width,
            video.height,
            video.keyframe,
            video.payload.len()
        ),
        Err(error) => warn!("invalid viewer video: {error}"),
    }
}

/// Coordinate contract: a `mouse_move` payload may carry its own
/// reference frame (`ref_width`/`ref_height`); the injector maps the
/// position FROM that carried frame into the selected display, and
/// falls back to the stream-config interpretation below only for
/// legacy payloads without the reference fields. The golden vectors
/// pinning both interpretations live in input_injection.rs tests.
fn inject_viewer_input(
    message: &ControlMessage,
    context: &DispatchContext<'_>,
    input: &mut input_injection::InputInjector,
    companion_outbound: &companion_outbound::CompanionOutbound,
) -> Result<()> {
    match message.parse_input_json() {
        Ok(json) => {
            let Ok(value) = serde_json::from_str::<serde_json::Value>(&json) else {
                return Ok(());
            };
            let timestamp = value["presented_frame_us"].as_u64();
            if !context.display_index.permits_input(timestamp) {
                // Selection already releases the previous owner. Never replay
                // stale presses or coordinate updates on the replacement screen.
                return Ok(());
            }
            let Some(display) = context.display_index.current_output() else {
                input.release_owner();
                return Ok(());
            };
            let (stream_w, stream_h, _, _, _) = context.stream_config.snapshot();
            let (display_w, display_h, display_name) =
                (display.width, display.height, display.name);
            let kind = value["type"].as_str();
            if (kind == Some("mouse_scroll")
                || (kind == Some("mouse_button") && value["pressed"].as_bool() == Some(true)))
                && !context.display_index.permits_pointer_action()
            {
                return Ok(());
            }
            let status = input.inject_input_for_output(
                &value,
                stream_w,
                stream_h,
                display_w,
                display_h,
                &display_name,
            );
            if kind == Some("mouse_move") {
                context
                    .display_index
                    .note_pointer_move(status == input_injection::InputStatus::Accepted);
            }
            if let Some(event) = take_input_failure_message(input) {
                companion_outbound.enqueue_message(event)?;
            }
            audit::record_input_injection(context.session_id, classify_input_kind(kind));
        }
        Err(error) => warn!("invalid input payload: {error}"),
    }
    Ok(())
}

fn set_scroll_direction(message: &ControlMessage, input: &mut input_injection::InputInjector) {
    match message.parse_scroll_dir() {
        Ok(reversed) => {
            input.set_reverse_scroll(reversed);
            if reversed {
                info!("reverse scroll enabled — viewer scroll inverted on host");
            } else {
                info!("reverse scroll disabled");
            }
        }
        Err(error) => warn!("invalid scroll-direction payload: {error}"),
    }
}

fn log_chat(message: &ControlMessage) {
    match message.parse_chat() {
        // Chat is free text (people paste secrets); log only its size.
        Ok(chat) => info!(
            "chat from {}: {} chars",
            if chat.from_host { "host" } else { "viewer" },
            chat.text.chars().count()
        ),
        Err(error) => warn!("invalid chat payload: {error}"),
    }
}

fn log_whiteboard(message: &ControlMessage) {
    match message.parse_whiteboard() {
        Ok(paths) => {
            if paths.iter().any(|path| path.clear) {
                info!("whiteboard cleared by viewer");
            } else {
                let strokes = paths.len();
                let points: usize = paths.iter().map(|path| path.points.len()).sum();
                info!("whiteboard annotation: {strokes} stroke(s), {points} point(s)");
            }
        }
        Err(error) => warn!("invalid whiteboard payload: {error}"),
    }
}

async fn handle_power_action<T: ControlTransport>(
    message: &ControlMessage,
    context: &DispatchContext<'_>,
    transport: &mut T,
    companion_outbound: &companion_outbound::CompanionOutbound,
) -> Result<()> {
    let session_id = context.session_id;
    match message.parse_power_action() {
        Ok(payload) => match RemotePowerAction::parse(&payload.action) {
            Some(action) => {
                if !context.allow_power_actions {
                    warn!(
                        "power action {} requested but power actions are disabled",
                        action.as_str()
                    );
                    audit::record_power_action(
                        session_id,
                        action.as_str(),
                        false,
                        "denied: power actions disabled",
                    );
                    companion_outbound.enqueue_message(ControlMessage::chat(
                        format!(
                            "Power action '{}' denied — remote power actions are disabled on the host.",
                            action.as_str()
                        ),
                        true,
                    ))?;
                } else {
                    info!("viewer requested power action: {}", action.as_str());
                    // Send the confirmation before executing reboot/shutdown,
                    // which terminate the process before a later send could land.
                    let outcome = execute_confirmed_power_action(
                        transport,
                        action,
                        power_action::execute_remote,
                    )
                    .await?;
                    match outcome {
                        Ok(()) => {
                            audit::record_power_action(
                                session_id,
                                action.as_str(),
                                true,
                                "executed",
                            );
                        }
                        Err(error) => {
                            warn!("power action {} failed: {error}", action.as_str());
                            audit::record_power_action(session_id, action.as_str(), false, &error);
                            companion_outbound.enqueue_message(ControlMessage::chat(
                                format!("Power action '{}' failed: {error}", action.as_str()),
                                true,
                            ))?;
                        }
                    }
                }
            }
            None => warn!("unknown power action requested: {}", payload.action),
        },
        Err(error) => warn!("invalid power action payload: {error}"),
    }
    Ok(())
}

fn record_session_transfer(message: &ControlMessage, session_id: &str) {
    match message.parse_session_transfer() {
        Ok(payload) => {
            // The handoff note is free text; it is not logged.
            info!(
                "session transfer initiated: {} → {} (transfer {}{})",
                payload.from_device,
                payload.to_device,
                payload.transfer_id,
                if payload.message.is_some() {
                    ", with note"
                } else {
                    ""
                }
            );
            audit::record_session_transfer(
                session_id,
                &payload.transfer_id,
                &payload.from_device,
                &payload.to_device,
                "initiated",
                payload.message.as_deref(),
            );
        }
        Err(error) => warn!("invalid session-transfer payload: {error}"),
    }
}

async fn start_vpn<T: ControlTransport>(
    message: &ControlMessage,
    context: &DispatchContext<'_>,
    transport: &mut T,
    vpn: &mut Option<crate::vpn_tunnel::VpnHandle>,
    companion_outbound: &companion_outbound::CompanionOutbound,
) -> Result<()> {
    let session_id = context.session_id;
    match message.parse_vpn_config() {
        Ok(config) => {
            if !context.enable_vpn {
                warn!("VPN start requested for {session_id} but --enable-vpn is not set");
                audit::record_connection_rejected(session_id, "vpn_disabled");
                companion_outbound.enqueue_message(ControlMessage::chat(
                    "VPN tunneling is disabled on this host (requires --enable-vpn).",
                    true,
                ))?;
            } else {
                #[cfg(feature = "vpn")]
                if let Some(connection) = transport.vpn_connection() {
                    match crate::vpn_tunnel::start_vpn(connection, config.clone(), session_id).await
                    {
                        Some(handle) => {
                            *vpn = Some(handle);
                            info!("VPN tunnel started for {session_id} on {}", config.subnet);
                            companion_outbound.enqueue_message(ControlMessage::chat(
                                format!("VPN tunnel up on {} (mtu {}).", config.subnet, config.mtu),
                                true,
                            ))?;
                        }
                        None => {
                            companion_outbound.enqueue_message(ControlMessage::chat(
                                        "VPN tunnel could not be created — the host needs root/admin privileges and the vpn feature.",
                                        true,
                                    ))?;
                        }
                    }
                } else {
                    companion_outbound.enqueue_message(ControlMessage::chat(
                        "VPN tunneling is not available on this connection type.",
                        true,
                    ))?;
                }
                #[cfg(not(feature = "vpn"))]
                {
                    let _ = (&config, &vpn, &transport);
                    warn!(
                        "VPN start requested for {session_id} but the vpn feature is not compiled in"
                    );
                    companion_outbound.enqueue_message(ControlMessage::chat(
                        "VPN tunneling is not available in this host build.",
                        true,
                    ))?;
                }
            }
        }
        Err(error) => warn!("invalid VPN config payload: {error}"),
    }
    Ok(())
}

/// A failed confirmation must never reach the operating-system executor.
/// The injected function keeps this safety boundary testable without rebooting
/// or locking the machine running the authenticated QUIC regression.
async fn execute_confirmed_power_action<S, F>(
    stream: &mut S,
    action: RemotePowerAction,
    execute: F,
) -> Result<std::result::Result<(), String>>
where
    S: SendNow + ?Sized,
    F: FnOnce(RemotePowerAction) -> std::result::Result<(), String> + Send + 'static,
{
    stream
        .send_now(&ControlMessage::chat(
            format!("Executing remote {}…", action.as_str()),
            true,
        ))
        .await?;
    Ok(
        match tokio::task::spawn_blocking(move || execute(action)).await {
            Ok(outcome) => outcome,
            Err(error) => Err(format!("power action task failed: {error}")),
        },
    )
}

/// Coarse input category for audit logging: mouse, keyboard, or touch.
fn classify_input_kind(kind: Option<&str>) -> &'static str {
    match kind {
        Some("key") | Some("text") | Some("paste_text") => "keyboard",
        Some("touch") | Some("touch_start") | Some("touch_move") | Some("touch_end") => "touch",
        // mouse_move, mouse_button, mouse_scroll, and anything unrecognized.
        _ => "mouse",
    }
}

#[cfg(test)]
#[path = "control/outbound_responsiveness_tests.rs"]
mod outbound_responsiveness_tests;

#[cfg(test)]
mod lease_tests {
    use super::*;

    #[test]
    fn raw_input_requires_both_existing_permission_and_control_ownership() {
        assert!(raw_input_authorized(
            HostPermissions {
                view: true,
                input: true,
                clipboard: false,
                files: false,
                app_launch: false,
                theme: false,
                system: false,
                admin: false,
            },
            true,
        ));
        assert!(!raw_input_authorized(
            HostPermissions {
                view: true,
                input: true,
                clipboard: false,
                files: false,
                app_launch: false,
                theme: false,
                system: false,
                admin: false,
            },
            false,
        ));
        assert!(!raw_input_authorized(
            HostPermissions {
                view: true,
                input: false,
                clipboard: true,
                files: true,
                app_launch: false,
                theme: false,
                system: false,
                admin: false,
            },
            true,
        ));
    }

    #[test]
    fn input_failure_is_emitted_as_one_actionable_host_event() {
        let mut input = input_injection::InputInjector::failed(
            input_injection::InputFailureReason::QueueOverflow,
        );
        let message = take_input_failure_message(&mut input).expect("failure event");
        assert_eq!(message.kind, lumina_core::control::MSG_CHAT);
        let chat = message.parse_chat().expect("chat payload");
        assert!(chat.from_host);
        assert_eq!(
            chat.text,
            "input_failed code=queue_overflow recoverable=true message=Remote input stopped: the host input queue overflowed. Reconnect to resume control."
        );
        assert!(take_input_failure_message(&mut input).is_none());
    }
}

#[cfg(test)]
mod permission_tests {
    use super::*;

    fn all() -> HostPermissions {
        HostPermissions {
            view: true,
            input: true,
            clipboard: true,
            files: true,
            app_launch: true,
            theme: true,
            system: true,
            admin: true,
        }
    }

    fn none() -> HostPermissions {
        HostPermissions {
            view: false,
            input: false,
            clipboard: false,
            files: false,
            app_launch: false,
            theme: false,
            system: false,
            admin: false,
        }
    }

    fn scopes(values: &[&str]) -> Vec<String> {
        values.iter().map(|value| (*value).to_owned()).collect()
    }

    #[test]
    fn legacy_scopes_do_not_gain_new_privileged_permissions() {
        let permissions =
            permissions_for_scopes(&scopes(&["view", "input", "clipboard", "file_transfer"]));
        assert!(permissions.view);
        assert!(permissions.input);
        assert!(permissions.clipboard);
        assert!(permissions.files);
        assert!(!permissions.app_launch);
        assert!(!permissions.theme);
        assert!(!permissions.system);
        assert!(!permissions.admin);
    }

    #[test]
    fn privileged_scopes_are_independently_mapped() {
        let permissions =
            permissions_for_scopes(&scopes(&["view", "app_launch", "theme", "system", "admin"]));
        assert!(permissions.view);
        assert!(!permissions.input);
        assert!(!permissions.files);
        assert!(permissions.app_launch);
        assert!(permissions.theme);
        assert!(permissions.system);
        assert!(permissions.admin);
    }

    #[test]
    fn watch_only_host_denies_input_despite_device_scope() {
        // Host started with --watch-only; the paired device was granted
        // [view, input]. The intersection must keep input denied.
        let mut host = all();
        host.input = false;
        let permissions = effective_permissions(&host, &scopes(&["view", "input"]), &all());
        assert!(permissions.view);
        assert!(!permissions.input);
    }

    #[test]
    fn view_only_device_denies_input_on_broad_host() {
        // Broad host policy, but the device was only paired for viewing.
        let permissions = effective_permissions(&all(), &scopes(&["view"]), &all());
        assert!(permissions.view);
        assert!(!permissions.input);
        assert!(!permissions.clipboard);
        assert!(!permissions.files);
    }

    #[test]
    fn broad_host_and_device_grant_full_permissions() {
        let permissions = effective_permissions(
            &all(),
            &scopes(&[
                "view",
                "input",
                "clipboard",
                "file_transfer",
                "app_launch",
                "theme",
                "system",
                "admin",
            ]),
            &all(),
        );
        assert_eq!(permissions, all());
    }

    #[test]
    fn capability_constraint_narrows_the_intersection() {
        // The third input must be able to revoke what both host and device
        // granted (runtime capability availability).
        let mut available = all();
        available.input = false;
        available.view = false;
        let permissions = effective_permissions(&all(), &scopes(&["view", "input"]), &available);
        assert!(!permissions.view);
        assert!(!permissions.input);
    }

    #[test]
    fn host_admin_flag_bounds_device_admin_scope() {
        // Default CLI flags leave admin off; an enrolled admin scope must
        // not promote the session (the pre-fix escalation path).
        let mut host = all();
        host.admin = false;
        let permissions = effective_permissions(&host, &scopes(&["view", "admin"]), &all());
        assert!(permissions.view);
        assert!(!permissions.admin);
    }

    #[test]
    fn no_scope_grants_nothing_even_on_an_all_host() {
        assert_eq!(effective_permissions(&all(), &scopes(&[]), &all()), none());
    }
}
