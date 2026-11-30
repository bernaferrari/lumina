use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;

use lumina_core::control::{ControlMessage, MSG_INPUT};
use lumina_core::error::Result;
use lumina_encode::EncodedAudioFrame;
use tokio::sync::broadcast;
use tokio::time;
use tracing::warn;

use crate::clipboard_sync::{ClipboardWorker, HostClipboardChange, HostClipboardRelay};
use crate::control_transport::ControlTransport;
use crate::input_injection;
use crate::power_action;
use crate::stream_runtime::StreamRuntimeConfig;

use super::companion_outbound;
use super::control_displays::DisplayControl;
use super::{
    DispatchContext, HostPermissions, admit_control_message, now_millis,
    release_input_if_control_lease_lost, should_relay_desktop_idle, take_input_failure_message,
};

/// Lease and input-failure housekeeping cadence.
const INPUT_STATUS_INTERVAL: Duration = Duration::from_millis(250);

pub(super) struct CompanionActionResult {
    pub(super) response: Option<lumina_core::companion::CompanionResponse>,
    pub(super) replay: crate::companion_replay::CompanionReplayCache,
    pub(super) record_input: bool,
}

pub(super) struct CompanionActionLane {
    pub(super) active: Arc<std::sync::atomic::AtomicBool>,
    pub(super) work: tokio::task::JoinSet<CompanionActionResult>,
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
pub(super) struct SessionLoop {
    pub(super) displays: DisplayControl,
    cursor_logged: bool,
    pub(super) cursor_initial: bool,
    cursor_tick: time::Interval,
    clipboard_relay: HostClipboardRelay,
    _audio_task: crate::session_media::SessionTask,
    pub(super) companion_outbound: companion_outbound::CompanionOutbound,
    // This connection's notification-content subscription. Every companion
    // request restates it (legacy absence = unsubscribed); that session's
    // snapshot responses carry titles/bodies/summaries only while true.
    pub(super) notification_content_subscribed: bool,
    pub(super) companion_replay: crate::companion_replay::CompanionReplayCache,
    pub(super) companion_actions: CompanionActionLane,
    _fallback_media_rx: tokio::sync::watch::Receiver<bool>,
    pub(super) fallback_media: tokio::sync::watch::Sender<bool>,
    // One native input handle per session. Drop releases held state on
    // cancellation or disconnect, in the task that owns the handle.
    pub(super) input: input_injection::InputInjector,
    // Active VPN tunnel handle, if the viewer has started one. Teared down on
    // MSG_VPN_STOP or when the control loop exits (handle dropped).
    pub(super) vpn: Option<crate::vpn_tunnel::VpnHandle>,
    idle_heartbeat: time::Interval,
    pub(super) media_watch: Option<tokio::sync::watch::Receiver<bool>>,
    input_status_poll: time::Interval,
    pub(super) background: tokio::task::JoinSet<ControlMessage>,
    pub(super) clipboard: Option<ClipboardWorker>,
}

impl SessionLoop {
    /// Starts this session's workers, in the order the dispatcher has always
    /// created them.
    #[allow(clippy::too_many_arguments)]
    pub(super) fn start<T: ControlTransport>(
        transport: &mut T,
        session_id: &str,
        permissions: HostPermissions,
        stream_config: &StreamRuntimeConfig,
        companion_media: Option<&(tokio::sync::watch::Sender<bool>, bool)>,
        desktop_idle_signal: &Arc<AtomicU64>,
        audio_rx: broadcast::Receiver<EncodedAudioFrame>,
        clipboard_override: Option<ClipboardWorker>,
    ) -> Self {
        // Host clipboard reads and PNG encoding run on this session's own
        // clipboard thread; the loop only receives changes.
        let clipboard = if permissions.clipboard {
            Some(clipboard_override.unwrap_or_else(ClipboardWorker::spawn))
        } else {
            drop(clipboard_override);
            None
        };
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
            displays: DisplayControl::default(),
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
    pub(super) async fn run<T: ControlTransport>(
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
                biased;
                result = wait_files_finished(files.as_deref_mut()) => { result?; break; }
                failure = self.companion_outbound.failed() => {
                    failure?;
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
                    let Some(result) = result else {
                        continue;
                    };
                    let result = result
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
                response = snapshot_replies.next() => {
                    if let Some(response) = response {
                        self.companion_outbound.enqueue(response)?;
                    }
                }
                _ = self.cursor_tick.tick(), if cursor_rx.is_some() => {
                    let Some(rx) = cursor_rx.as_mut() else {
                        continue;
                    };
                    self.relay_cursor(rx, context.display_index);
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
        self.displays
            .poll(context.display_index, &self.companion_outbound)?;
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
