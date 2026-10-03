use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::mpsc::SyncSender;
use std::sync::{Arc, LazyLock};
use std::time::Duration;

use crate::audio_playback;
use crate::audit;
use crate::clipboard_sync::{
    hash_bytes, read_host_clipboard_image, read_host_clipboard_text, set_host_clipboard,
    ClipboardSyncState,
};
use crate::file_ops;
use crate::input_injection;
use lumina_capture::list_displays;
use lumina_core::companion::CompanionActionKind;
use lumina_core::control::{
    ControlMessage, MSG_AUDIO_FRAME, MSG_CHAT, MSG_CLIPBOARD, MSG_COLLAB_CURSOR,
    MSG_COLLAB_PARTICIPANT, MSG_DIR_LIST, MSG_DISPLAY_LIST, MSG_FILE_ACK, MSG_FILE_CHUNK,
    MSG_FILE_DOWNLOAD_REQUEST, MSG_FILE_START, MSG_INPUT, MSG_LIST_DIR, MSG_LIST_DISPLAYS,
    MSG_POWER_ACTION, MSG_REQUEST_KEYFRAME, MSG_SELECT_DISPLAY, MSG_SESSION_TRANSFER,
    MSG_SET_SCROLL_DIR, MSG_STREAM_CONFIG, MSG_VIEWER_VIDEO, MSG_VPN_START, MSG_VPN_STOP,
    MSG_WHITEBOARD,
};
use lumina_core::file_browser::{list_directory, resolve_upload_directory};
use lumina_core::file_transfer::{
    finish_transfer, register_incoming_transfer_to, transfer_written_bytes, write_incoming_chunk,
};

static VIEWER_AUDIO_TX: LazyLock<SyncSender<(u32, u8, Vec<u8>)>> =
    LazyLock::new(audio_playback::spawn_viewer_audio_playback);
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

use lumina_core::error::Result;
use lumina_encode::EncodedAudioFrame;
use lumina_transport::quic::ControlStream;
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

#[allow(clippy::too_many_arguments)]
pub async fn run_control_loop(
    mut stream: ControlStream,
    connection: lumina_transport::quic::QuicConnection,
    display_index: Arc<AtomicUsize>,
    stream_config: Arc<StreamRuntimeConfig>,
    on_disconnect: DisconnectPowerAction,
    session_id: String,
    mut audio_rx: broadcast::Receiver<EncodedAudioFrame>,
    // Refreshed on every injected input message so the caller can enforce an
    // idle-timeout policy. Stored as UNIX-epoch milliseconds.
    last_input: Arc<AtomicU64>,
    // When false, viewer-requested power actions (reboot/shutdown/lock/logoff)
    // are denied and audited rather than executed. Sourced from the host
    // `--allow-power-actions` flag.
    allow_power_actions: bool,
    // Whether viewers may start a VPN tunnel (TUN/TAP over QUIC). Sourced from
    // the host `--enable-vpn` flag.
    enable_vpn: bool,
    permissions: HostPermissions,
    // The host-operator policy BEFORE the device-scope intersection, so
    // companion denials can distinguish "disabled on this computer" (operator
    // opt-in missing) from "not granted to this device" (pairing scopes).
    host_policy: HostPermissions,
    companion_media: Option<(tokio::sync::watch::Sender<bool>, bool)>,
    // UNIX-millis stamp of the capture loop's most recent deliberate
    // static-desktop skip, shared with the capture/encode worker (0 = never).
    desktop_idle_signal: Arc<AtomicU64>,
    mut cursor_rx: Option<
        tokio::sync::watch::Receiver<Option<lumina_core::remote_cursor::RemoteCursorUpdate>>,
    >,
) -> Result<()> {
    // The guard is intentionally created before the first fallible send so a
    // disconnect/cancellation on any exit path releases only this session's
    // companion control lease.
    let _lease_guard = companion_lease::SessionLeaseGuard::new(&session_id);
    let lease_registry = companion_lease::global_registry();

    if permissions.view {
        let displays = list_displays().unwrap_or_default();
        stream
            .send_message(&ControlMessage::display_list(&displays))
            .await?;
        info!("sent {} display(s) to viewer", displays.len());
    }

    let mut clipboard = ClipboardSyncState {
        last_host_text: None,
        last_viewer_text: None,
        last_host_image_hash: None,
        last_viewer_image_hash: None,
    };
    let mut clipboard_poll = time::interval(Duration::from_secs(1));
    clipboard_poll.set_missed_tick_behavior(time::MissedTickBehavior::Delay);
    // Relay gate for the capture loop's deliberate-skip signal: only sessions
    // whose viewer currently subscribes to video may carry the idle-but-
    // healthy statement. The watch mirrors the session-intent media policy
    // (and MSG_VIEWER_VIDEO toggles), exactly like the video pump's own
    // subscription.
    let mut media_watch = companion_media
        .as_ref()
        .map(|(sender, _)| sender.subscribe());
    // One idle statement per 2 s per subscribed session — well inside the
    // viewer-side idle-freshness budget while never approaching frame cadence.
    let mut idle_heartbeat = time::interval(Duration::from_secs(2));
    idle_heartbeat.set_missed_tick_behavior(time::MissedTickBehavior::Delay);

    // Active VPN tunnel handle, if the viewer has started one. Teared down on
    // MSG_VPN_STOP or when the control loop exits (handle dropped).
    let mut vpn: Option<crate::vpn_tunnel::VpnHandle> = None;
    // One native input handle per session. Drop releases held state on
    // cancellation or disconnect, in the task that owns the handle.
    let mut input = input_injection::InputInjector::new();
    stream_config.request_keyframe();
    // Control-only sessions still need the companion protocol for snapshots
    // and lease handoff. This sender is not connected to video; it only keeps
    // the existing session-media API uniform when no video sender exists.
    let (fallback_media, _fallback_media_rx) = tokio::sync::watch::channel(false);
    // Request replay protection is scoped to this authenticated control
    // process. Reconnects receive a new session id and a fresh cache.
    let mut companion_replay = crate::companion_replay::CompanionReplayCache::new(&session_id);
    // This connection's notification-content subscription. Every companion
    // request restates it (legacy absence = unsubscribed); that session's
    // snapshot responses carry titles/bodies/summaries only while true.
    let mut notification_content_subscribed = false;
    let mut snapshot_replies = crate::companion_snapshots::SnapshotReplies::default();

    // Audio is latency-tolerant bulk traffic on the SAME control stream
    // (MSG_AUDIO_FRAME records — a dedicated audio stream would be a
    // coordinated wire-protocol bump across every consumer: the browser
    // viewer via the web gateway, the Android FFI pumps, and the WebRTC
    // path all parse audio as control messages and drain only the control
    // stream). Isolation inside that wire, as guaranteed by the outbound
    // writer's two lanes: frames are enqueued — never awaited — on the
    // demoted, bounded, drop-oldest lane, so a stalled consumer can only
    // drop audio frames while the writer keeps draining queued control
    // messages (responses, lease acks) first, and any single demoted
    // record's write is itself capped at AUDIO_WRITE_TIMEOUT. A stall past
    // that bound fails the writer instead of freezing control forever: the
    // control loop's next send observes the dead writer, the session
    // unwinds, and held input is released — queued priority + bounded
    // stall → explicit failure.
    //
    // Session ownership cancels this relay even when the control loop is
    // aborted. Otherwise its receiver keeps speaker capture alive forever.
    let _audio_task = {
        let audio_outbound = stream.split_audio_sender();
        let audio_media = companion_media.as_ref().map(|(media, _)| media.clone());
        crate::session_media::SessionTask(tokio::spawn(async move {
            loop {
                match audio_rx.recv().await {
                    Ok(frame) => {
                        if audio_media.as_ref().is_some_and(|media| !*media.borrow()) {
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
    };

    // At most one clipboard-image payload may be writing at a time; while one
    // is in flight a newer poll result is skipped (superseded), never queued.
    let clipboard_image_in_flight = Arc::new(AtomicBool::new(false));

    let mut sent_shape = None;
    let mut sent_display = None;
    // A watch retains one latest state, including its complete image for late subscribers.
    let mut cursor_tick = time::interval(Duration::from_millis(16));
    cursor_tick.set_missed_tick_behavior(time::MissedTickBehavior::Skip);
    let mut cursor_initial = true;
    loop {
        tokio::select! {
                response = snapshot_replies.next() => {
                    if let Some(mut response) = response {
                        // Consent may have been withdrawn while the read ran.
                        // Check the connection's current subscription at send time.
                        if !notification_content_subscribed {
                            if let Some(snapshot) = response.snapshot.as_mut() {
                                crate::companion::strip_notification_content(snapshot);
                            }
                        }
                        send_companion_response(&mut stream, &response).await?;
                    }
                }
                _ = cursor_tick.tick(), if cursor_rx.is_some() => {
                    let rx = cursor_rx.as_mut().expect("guarded cursor receiver");
                    if !cursor_initial && !rx.has_changed().unwrap_or(false) { continue; }
                    cursor_initial = false;
                    let update = rx.borrow_and_update().clone();
                    let video_subscribed = media_watch.as_ref().is_some_and(|media| *media.borrow());
                    if !video_subscribed { sent_shape = None; cursor_initial = true; continue; }
                    let mut update = update.unwrap_or(lumina_core::remote_cursor::RemoteCursorUpdate { display_index: display_index.load(Ordering::Relaxed) as u32, visible: false, x: 0.0, y: 0.0, shape: None, reset: true });
                    if sent_display != Some(update.display_index) { sent_shape = None; sent_display = Some(update.display_index); }
                    if update.reset { sent_shape = None; }
                    else if sent_shape.as_ref() == update.shape.as_ref() { update.shape = None; }
                    else { sent_shape = update.shape.clone(); }
                    stream.send_message(&update.message()?).await?;
                }
                message_result = stream.recv_message() => {
                    let message = match message_result {
                        Ok(message) => message,
                        Err(error) => {
                            warn!("control stream closed: {error}");
                            power_action::execute(on_disconnect);
                            break;
                        }
                    };
                    if message.kind == lumina_core::control::MSG_COMPANION_REQUEST {
                        let (media, video_available) = companion_media
                            .as_ref()
                            .map(|(media, video_available)| (media, *video_available))
                            .unwrap_or((&fallback_media, false));
                        if let Some(queued) = snapshot_replies.try_queue(&message,
                            crate::companion_snapshots::SnapshotContext {
                                media: media.clone(), permissions, host_policy,
                                video_available, session_id: session_id.clone(),
                            }) {
                            notification_content_subscribed = queued.notification_content;
                            if let Some(response) = queued.immediate_response {
                                send_companion_response(&mut stream, &response).await?;
                            }
                            release_input_if_control_lease_lost(&mut input, lease_registry, &session_id);
                            continue;
                        }
                        let response = crate::session_media::handle_companion(
                            &message,
                            media,
                            permissions,
                            host_policy,
                            video_available,
                            &session_id,
                            lease_registry,
                            &mut companion_replay,
                            &mut input,
                            &mut notification_content_subscribed,
                        )
                        .await;
                        if let Some(response) = response {
                            if response.error.is_none() && permissions.input
                                && serde_json::from_slice::<lumina_core::companion::CompanionRequest>(&message.payload)
                                    .is_ok_and(|request| {
                                        request.action.kind() != CompanionActionKind::Snapshot
                                            && request.action.policy().permission.requires_input_lease()
                                    }) {
                                last_input.store(now_millis(), Ordering::Relaxed);
                            }
                            send_companion_response(&mut stream, &response).await?;
                        }
                        if let Some(event) = take_input_failure_message(&mut input) {
                            stream.send_message(&event).await?;
                        }
                        release_input_if_control_lease_lost(
                            &mut input,
                            lease_registry,
                            &session_id,
                        );
                        continue;
                    }
                    // Any injected input refreshes the idle-timeout clock. Checked
                    // before `message` is moved into the handler.
                    if message.kind == MSG_INPUT {
                        let owns_lease = lease_registry.can_mutate(&session_id, now_millis());
                        if !raw_input_authorized(permissions, owns_lease) {
                            if !owns_lease {
                                release_input_if_control_lease_lost(
                                    &mut input,
                                    lease_registry,
                                    &session_id,
                                );
                            }
                        // Keep the existing permission gate fail-closed and add
                        // ownership as a second requirement. In particular, a
                        // read-only session never reaches InputInjector.
                            warn!(session = %session_id, "raw input rejected: companion control lease is not owned");
                            continue;
                        }
                    }
                    if message.kind == MSG_INPUT && permissions.input {
                        last_input.store(now_millis(), Ordering::Relaxed);
                    }
                    if control_message_requires_lease(message.kind) && !(message.kind == MSG_STREAM_CONFIG && stream_config.viewer_owned()) {
                        let owns_lease = lease_registry.can_mutate(&session_id, now_millis());
                        if !owns_lease {
                            release_input_if_control_lease_lost(
                                &mut input,
                                lease_registry,
                                &session_id,
                            );
                            warn!(session = %session_id, kind = message.kind, "control mutation rejected: companion control lease is not owned");
                            continue;
                        }
                    }
                    if let Err(error) = handle_control_message(
                        &mut stream,
                        message,
                        &display_index,
                        &stream_config,
                        &mut clipboard,
                        &session_id,
                        allow_power_actions,
                        &connection,
                        enable_vpn,
                        permissions,
                        &mut vpn,
                        &mut input,
                    )
                    .await
                    {
                        warn!("control handler error: {error}");
                    }
                }
                _ = clipboard_poll.tick() => {
                    release_input_if_control_lease_lost(
                        &mut input,
                        lease_registry,
                        &session_id,
                    );
                    if let Some(event) = take_input_failure_message(&mut input) {
                        stream.send_message(&event).await?;
                    }
                    if permissions.clipboard {
                        if let Some(text) = read_host_clipboard_text() {
                        let already_synced = clipboard.last_host_text.as_deref() == Some(text.as_str())
                            || clipboard.last_viewer_text.as_deref() == Some(text.as_str());
                        if !already_synced {
                            let length = text.len();
                            clipboard.last_host_text = Some(text.clone());
                            if let Err(error) = stream
                                .send_message(&ControlMessage::clipboard(text))
                                .await
                            {
                                warn!("failed to push host clipboard to viewer: {error}");
                            } else {
                                info!("clipboard synced to viewer ({length} chars)");
                                audit::record_clipboard_sync(&session_id, "to_viewer");
                            }
                        }
                    } else if let Some(image_payload) = read_host_clipboard_image() {
                        let image_hash = image_payload
                            .image_bytes()
                            .as_deref()
                            .map(hash_bytes);
                        let already_synced = image_hash.is_some()
                            && (clipboard.last_host_image_hash == image_hash
                                || clipboard.last_viewer_image_hash == image_hash);
                        if !already_synced {
                            let byte_count = image_payload.image_bytes().map(|bytes| bytes.len()).unwrap_or(0);
                            clipboard.last_host_image_hash = image_hash;
                            // Clipboard images can be megabytes. Forward them on a
                            // spawned task and allow at most one payload in
                            // flight: while one is still writing, a newer poll
                            // result supersedes it and is skipped instead of
                            // queueing behind the control loop.
                            if clipboard_image_in_flight
                                .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
                                .is_ok()
                            {
                                let sender = stream.split_sender();
                                let in_flight = clipboard_image_in_flight.clone();
                                let audit_session = session_id.clone();
                                tokio::spawn(async move {
                                    let result = sender
                                        .send_message(&ControlMessage::clipboard_payload(&image_payload))
                                        .await;
                                    in_flight.store(false, Ordering::Release);
                                    match result {
                                        Ok(()) => {
                                            info!("clipboard image synced to viewer ({byte_count} bytes)");
                                            audit::record_clipboard_sync(&audit_session, "to_viewer");
                                        }
                                        Err(error) => {
                                            warn!("failed to push host clipboard image to viewer: {error}")
                                        }
                                    }
                                });
                            } else {
                                info!("clipboard image update skipped: previous payload still in flight");
                            }
                        }
                    }
                }
            }
                _ = idle_heartbeat.tick() => {
                    // Idle-but-healthy relay (static-desktop skip): the
                    // statement is host-originated production evidence, not
                    // connection activity — it is sent ONLY when the
                    // capture loop is actively taking deliberate-skip
                    // branches and this viewer subscribes to video.
                    let video_subscribed = media_watch
                        .as_mut()
                        .map(|watch| *watch.borrow_and_update())
                        .unwrap_or(false);
                    if should_relay_desktop_idle(
                        video_subscribed,
                        desktop_idle_signal.load(Ordering::Relaxed),
                        now_millis(),
                    ) {
                        if let Err(error) = stream
                            .send_message(&ControlMessage::desktop_idle_healthy())
                            .await
                        {
                            warn!("failed to relay desktop idle signal: {error}");
                        }
                    }
                }
        }
    }

    Ok(())
}

async fn send_companion_response(
    stream: &mut ControlStream,
    response: &lumina_core::companion::CompanionResponse,
) -> Result<()> {
    let payload = serde_json::to_vec(response)
        .map_err(|error| lumina_core::error::LuminaError::Transport(error.to_string()))?;
    stream
        .send_message(&ControlMessage {
            kind: lumina_core::control::MSG_COMPANION_RESPONSE,
            payload,
        })
        .await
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
    matches!(
        kind,
        MSG_SET_SCROLL_DIR | MSG_SELECT_DISPLAY | MSG_STREAM_CONFIG
    )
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

#[allow(clippy::too_many_arguments)]
#[cfg_attr(not(feature = "vpn"), allow(unused_variables))]
async fn handle_control_message(
    stream: &mut ControlStream,
    message: ControlMessage,
    display_index: &Arc<AtomicUsize>,
    stream_config: &Arc<StreamRuntimeConfig>,
    clipboard: &mut ClipboardSyncState,
    session_id: &str,
    allow_power_actions: bool,
    connection: &lumina_transport::quic::QuicConnection,
    enable_vpn: bool,
    permissions: HostPermissions,
    #[allow(unused_variables)] vpn: &mut Option<crate::vpn_tunnel::VpnHandle>,
    input: &mut input_injection::InputInjector,
) -> Result<()> {
    match message.kind {
        MSG_LIST_DISPLAYS if permissions.view => {
            let displays = list_displays().unwrap_or_default();
            stream
                .send_message(&ControlMessage::display_list(&displays))
                .await?;
        }
        MSG_CLIPBOARD if permissions.clipboard => match message.parse_clipboard() {
            Ok(payload) => {
                if !payload.text.is_empty() {
                    clipboard.last_viewer_text = Some(payload.text.clone());
                    clipboard.last_host_text = Some(payload.text.clone());
                    info!(
                        "clipboard updated from viewer ({} chars)",
                        payload.text.len()
                    );
                }
                if payload.has_image() {
                    let image_hash = payload.image_bytes().as_deref().map(hash_bytes);
                    clipboard.last_viewer_image_hash = image_hash;
                    clipboard.last_host_image_hash = image_hash;
                    let byte_count = payload.image_bytes().map(|bytes| bytes.len()).unwrap_or(0);
                    info!("clipboard image updated from viewer ({byte_count} bytes)");
                }
                set_host_clipboard(&payload);
                audit::record_clipboard_sync(session_id, "to_host");
            }
            Err(error) => warn!("invalid clipboard payload: {error}"),
        },
        MSG_SELECT_DISPLAY if permissions.view => match message.parse_select_display_index() {
            Ok(index) => {
                let display_count = list_displays().map(|d| d.len()).unwrap_or(0);
                if index < display_count {
                    display_index.store(index, Ordering::SeqCst);
                    info!("viewer selected display {index}");
                } else {
                    warn!(
                        "rejecting out-of-range display selection {index} (have {display_count})"
                    );
                }
            }
            Err(error) => warn!("invalid display selection: {error}"),
        },
        MSG_REQUEST_KEYFRAME if permissions.view && message.payload.is_empty() => {
            stream_config.request_keyframe();
        }
        MSG_STREAM_CONFIG if permissions.view => match message.parse_stream_config() {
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
        },
        MSG_LIST_DIR if permissions.files => match message.parse_list_dir() {
            Ok(request) => {
                let listing = list_directory(&request.path);
                stream
                    .send_message(&ControlMessage::dir_list(&listing))
                    .await?;
            }
            Err(error) => warn!("invalid list dir request: {error}"),
        },
        MSG_FILE_DOWNLOAD_REQUEST if permissions.files => {
            match message.parse_file_download_request() {
                Ok(request) => {
                    // Downloads stream for potentially a long time; run them in
                    // their own task owning a split send half so input,
                    // clipboard and dir-listing responses keep flowing while the
                    // transfer is in progress. The loop's recv half stays here;
                    // this task owns only outbound writes for the transfer.
                    let session_id = session_id.to_string();
                    let mut download_stream = stream.split_sender();
                    tokio::spawn(async move {
                        if let Err(error) = file_ops::send_file_to_viewer(
                            &mut download_stream,
                            &request.path,
                            &request.transfer_id,
                        )
                        .await
                        {
                            warn!("failed to send file {} to viewer: {error}", request.path);
                            return;
                        }
                        let size = std::fs::metadata(&request.path)
                            .map(|meta| meta.len())
                            .unwrap_or(0);
                        info!("sent remote file to viewer: {}", request.path);
                        audit::record_file_transfer(&session_id, "download", &request.path, size);
                    });
                }
                Err(error) => warn!("invalid file download request: {error}"),
            }
        }
        MSG_FILE_START if permissions.files => match message.parse_file_start() {
            Ok(start) => {
                let destination = start
                    .remote_path
                    .as_deref()
                    .and_then(|path| resolve_upload_directory(Some(path)).ok());
                match register_incoming_transfer_to(&start, destination.as_deref()) {
                    Ok(path) => {
                        info!(
                            "file transfer started: {} -> {} ({} bytes)",
                            start.transfer_id,
                            path.display(),
                            start.total_bytes
                        );
                        let name = start.remote_path.as_deref().unwrap_or(&start.transfer_id);
                        audit::record_file_transfer(session_id, "upload", name, start.total_bytes);
                    }
                    Err(error) => warn!("failed to register file transfer: {error}"),
                }
            }
            Err(error) => warn!("invalid file start: {error}"),
        },
        MSG_FILE_CHUNK if permissions.files => match message.parse_file_chunk() {
            Ok((transfer_id, offset, eof, data)) => {
                // ACK the durable offset only. On write failure we do NOT
                // fabricate progress — the sender keeps its real offset and
                // EOF completeness is enforced by finish_transfer.
                let bytes_received = match write_incoming_chunk(&transfer_id, offset, &data) {
                    Ok(received) => received,
                    Err(error) => {
                        warn!("failed to write file chunk: {error}");
                        transfer_written_bytes(&transfer_id).unwrap_or(0)
                    }
                };
                stream
                    .send_message(&ControlMessage::file_ack(&transfer_id, bytes_received))
                    .await?;
                if eof {
                    // finish_transfer refuses (returns None) unless every
                    // byte was durably written, so a truncated transfer is
                    // never reported as complete.
                    match finish_transfer(&transfer_id) {
                        Some(path) => {
                            info!("file transfer {transfer_id} complete -> {}", path.display())
                        }
                        None => warn!("file transfer {transfer_id} incomplete at eof"),
                    }
                }
            }
            Err(error) => warn!("invalid file chunk: {error}"),
        },
        MSG_COLLAB_CURSOR => match message.parse_collab_cursor() {
            Ok(cursor) => {
                info!(
                    "collab cursor {} ({}, {}) active={}",
                    cursor.name, cursor.x, cursor.y, cursor.active
                );
                stream
                    .send_message(&ControlMessage::collab_cursor(&cursor))
                    .await?;
            }
            Err(error) => warn!("invalid collab cursor: {error}"),
        },
        MSG_COLLAB_PARTICIPANT => match message.parse_collab_participant() {
            Ok(participant) => {
                info!(
                    "collab participant {} joined={}",
                    participant.name, participant.joined
                );
                stream
                    .send_message(&ControlMessage::collab_participant(&participant))
                    .await?;
            }
            Err(error) => warn!("invalid collab participant: {error}"),
        },
        MSG_AUDIO_FRAME => match message.parse_audio_frame() {
            Ok(frame) => {
                let _ =
                    VIEWER_AUDIO_TX.try_send((frame.sample_rate, frame.channels, frame.samples));
            }
            Err(error) => warn!("invalid audio frame: {error}"),
        },
        MSG_VIEWER_VIDEO => match message.parse_viewer_video() {
            Ok(video) => info!(
                "viewer video {}x{} keyframe={} ({} bytes)",
                video.width,
                video.height,
                video.keyframe,
                video.payload.len()
            ),
            Err(error) => warn!("invalid viewer video: {error}"),
        },
        // Coordinate contract: a `mouse_move` payload may carry its own
        // reference frame (`ref_width`/`ref_height`); the injector maps the
        // position FROM that carried frame into the selected display, and
        // falls back to the stream-config interpretation below only for
        // legacy payloads without the reference fields. The golden vectors
        // pinning both interpretations live in input_injection.rs tests.
        MSG_INPUT if permissions.input => match message.parse_input_json() {
            Ok(json) => {
                let display_idx = display_index.load(Ordering::SeqCst);
                let (stream_w, stream_h, _, _, _) = stream_config.snapshot();
                let (display_w, display_h, display_name) = list_displays()
                    .ok()
                    .and_then(|displays| {
                        displays
                            .into_iter()
                            .find(|d| d.index == display_idx)
                            .map(|d| (d.width, d.height, d.name))
                    })
                    .unwrap_or((stream_w, stream_h, String::from("legacy")));
                let _ = input.inject_input_for_output(
                    &json,
                    stream_w,
                    stream_h,
                    display_w,
                    display_h,
                    &display_name,
                );
                if let Some(event) = take_input_failure_message(input) {
                    stream.send_message(&event).await?;
                }
                audit::record_input_injection(session_id, classify_input_kind(&json));
            }
            Err(error) => warn!("invalid input payload: {error}"),
        },
        MSG_SET_SCROLL_DIR => match message.parse_scroll_dir() {
            Ok(reversed) => {
                input.set_reverse_scroll(reversed);
                if reversed {
                    info!("reverse scroll enabled — viewer scroll inverted on host");
                } else {
                    info!("reverse scroll disabled");
                }
            }
            Err(error) => warn!("invalid scroll-direction payload: {error}"),
        },
        MSG_FILE_ACK | MSG_DISPLAY_LIST | MSG_DIR_LIST => {}
        MSG_CHAT => match message.parse_chat() {
            Ok(chat) => info!(
                "chat from {}: {}",
                if chat.from_host { "host" } else { "viewer" },
                chat.text
            ),
            Err(error) => warn!("invalid chat payload: {error}"),
        },
        MSG_WHITEBOARD => match message.parse_whiteboard() {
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
        },
        MSG_POWER_ACTION if permissions.admin => match message.parse_power_action() {
            Ok(payload) => match RemotePowerAction::parse(&payload.action) {
                Some(action) => {
                    if !allow_power_actions {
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
                        let _ = stream
                                .send_message(&ControlMessage::chat(
                                    format!(
                                        "Power action '{}' denied — remote power actions are disabled on the host.",
                                        action.as_str()
                                    ),
                                    true,
                                ))
                                .await;
                    } else {
                        info!("viewer requested power action: {}", action.as_str());
                        // Send the confirmation before executing reboot/shutdown,
                        // which terminate the process before a later send could land.
                        let _ = stream
                            .send_message(&ControlMessage::chat(
                                format!("Executing remote {}…", action.as_str()),
                                true,
                            ))
                            .await;
                        let outcome = match tokio::task::spawn_blocking(move || {
                            power_action::execute_remote(action)
                        })
                        .await
                        {
                            Ok(inner) => inner,
                            Err(join_error) => {
                                Err(format!("power action task failed: {join_error}"))
                            }
                        };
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
                                audit::record_power_action(
                                    session_id,
                                    action.as_str(),
                                    false,
                                    &error,
                                );
                                let _ = stream
                                    .send_message(&ControlMessage::chat(
                                        format!(
                                            "Power action '{}' failed: {error}",
                                            action.as_str()
                                        ),
                                        true,
                                    ))
                                    .await;
                            }
                        }
                    }
                }
                None => warn!("unknown power action requested: {}", payload.action),
            },
            Err(error) => warn!("invalid power action payload: {error}"),
        },
        MSG_POWER_ACTION => {
            warn!("remote power action rejected: administration permission is not granted");
            audit::record_connection_rejected(session_id, "power_permission_denied");
        }
        MSG_SESSION_TRANSFER => match message.parse_session_transfer() {
            Ok(payload) => {
                info!(
                    "session transfer initiated: {} → {} (transfer {}){}",
                    payload.from_device,
                    payload.to_device,
                    payload.transfer_id,
                    payload
                        .message
                        .as_deref()
                        .map(|m| format!(" — {m}"))
                        .unwrap_or_default()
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
        },
        MSG_VPN_START if permissions.admin => match message.parse_vpn_config() {
            Ok(config) => {
                if !enable_vpn {
                    warn!("VPN start requested for {session_id} but --enable-vpn is not set");
                    audit::record_connection_rejected(session_id, "vpn_disabled");
                    let _ = stream
                        .send_message(&ControlMessage::chat(
                            "VPN tunneling is disabled on this host (requires --enable-vpn).",
                            true,
                        ))
                        .await;
                } else {
                    #[cfg(feature = "vpn")]
                    {
                        match crate::vpn_tunnel::start_vpn(
                            connection.clone(),
                            config.clone(),
                            session_id,
                        )
                        .await
                        {
                            Some(handle) => {
                                *vpn = Some(handle);
                                info!("VPN tunnel started for {session_id} on {}", config.subnet);
                                let _ = stream
                                    .send_message(&ControlMessage::chat(
                                        format!(
                                            "VPN tunnel up on {} (mtu {}).",
                                            config.subnet, config.mtu
                                        ),
                                        true,
                                    ))
                                    .await;
                            }
                            None => {
                                let _ = stream
                                        .send_message(&ControlMessage::chat(
                                            "VPN tunnel could not be created — the host needs root/admin privileges and the vpn feature.",
                                            true,
                                        ))
                                        .await;
                            }
                        }
                    }
                    #[cfg(not(feature = "vpn"))]
                    {
                        warn!(
                                "VPN start requested for {session_id} but the vpn feature is not compiled in"
                            );
                        let _ = stream
                            .send_message(&ControlMessage::chat(
                                "VPN tunneling is not available in this host build.",
                                true,
                            ))
                            .await;
                    }
                }
            }
            Err(error) => warn!("invalid VPN config payload: {error}"),
        },
        MSG_VPN_START => {
            warn!("VPN start rejected: administration permission is not granted");
            audit::record_connection_rejected(session_id, "vpn_permission_denied");
        }
        MSG_VPN_STOP if permissions.admin => {
            if let Some(handle) = vpn.take() {
                handle.stop();
                info!("VPN tunnel torn down for {session_id}");
            }
        }
        MSG_VPN_STOP => {
            warn!("VPN stop rejected: administration permission is not granted");
        }
        other => warn!("unexpected control message type: {other}"),
    }
    Ok(())
}

/// Coarse input category for audit logging: mouse, keyboard, or touch.
fn classify_input_kind(json: &str) -> &'static str {
    let kind = serde_json::from_str::<serde_json::Value>(json)
        .ok()
        .and_then(|value| {
            value
                .get("type")
                .and_then(|t| t.as_str())
                .map(str::to_owned)
        });
    match kind.as_deref() {
        Some("key") | Some("text") | Some("paste_text") => "keyboard",
        Some("touch") | Some("touch_start") | Some("touch_move") | Some("touch_end") => "touch",
        // mouse_move, mouse_button, mouse_scroll, and anything unrecognized.
        _ => "mouse",
    }
}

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
