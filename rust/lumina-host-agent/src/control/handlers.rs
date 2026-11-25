use std::sync::LazyLock;
use std::sync::mpsc::SyncSender;

use lumina_core::control::{
    ControlMessage, MSG_AUDIO_FRAME, MSG_CHAT, MSG_CLIPBOARD, MSG_COLLAB_CURSOR,
    MSG_COLLAB_PARTICIPANT, MSG_DIR_LIST, MSG_DISPLAY_LIST, MSG_FILE_ACK, MSG_INPUT, MSG_LIST_DIR,
    MSG_LIST_DISPLAYS, MSG_POWER_ACTION, MSG_REQUEST_KEYFRAME, MSG_SELECT_DISPLAY,
    MSG_SELECT_DISPLAY_PROVEN, MSG_SESSION_TRANSFER, MSG_SET_SCROLL_DIR, MSG_STREAM_CONFIG,
    MSG_VIEWER_VIDEO, MSG_VPN_START, MSG_VPN_STOP,
};
use lumina_core::error::Result;
use lumina_core::file_browser::list_directory;
use tracing::{info, warn};

use crate::audio_playback;
use crate::audit;
use crate::clipboard_sync::apply_viewer_clipboard;
use crate::control_transport::ControlTransport;
use crate::input_injection;
use crate::stream_runtime::StreamRuntimeConfig;

use super::companion_outbound;
use super::control_displays::available_displays;
use super::power_vpn::{handle_power_action, start_vpn, stop_vpn};
use super::session_loop::SessionLoop;
use super::{DispatchContext, take_input_failure_message};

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

/// Directory listings one session may have running on the blocking pool.
pub(super) const MAX_PENDING_DIR_LISTINGS: usize = 4;

/// Runs on the blocking pool only.
fn list_directory_blocking(path: &str) -> lumina_core::file_browser::DirListPayload {
    #[cfg(test)]
    dir_listing_gate::wait(path);
    list_directory(path)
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

impl SessionLoop {
    /// Handle one admitted, non-companion control message by its family.
    pub(super) async fn handle_control_message<T: ControlTransport>(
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
                let video_subscribed = self
                    .media_watch
                    .as_ref()
                    .is_some_and(|media| *media.borrow());
                if self.displays.select(
                    &message,
                    context,
                    &mut self.input,
                    &self.companion_outbound,
                    video_subscribed,
                )? {
                    self.cursor_initial = true;
                }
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

/// Coarse input category for audit logging: mouse, keyboard, or touch.
fn classify_input_kind(kind: Option<&str>) -> &'static str {
    match kind {
        Some("key") | Some("text") | Some("paste_text") => "keyboard",
        Some("touch") | Some("touch_start") | Some("touch_move") | Some("touch_end") => "touch",
        // mouse_move, mouse_button, mouse_scroll, and anything unrecognized.
        _ => "mouse",
    }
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
