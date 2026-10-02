use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;

use lumina_capture::list_displays;
use lumina_core::control::{
    ControlMessage, MSG_CLIPBOARD, MSG_CURTAIN, MSG_FILE_ACK, MSG_FILE_CHUNK,
    MSG_FILE_DOWNLOAD_REQUEST, MSG_FILE_START, MSG_INPUT, MSG_LIST_DIR, MSG_LIST_DISPLAYS,
    MSG_SELECT_DISPLAY, MSG_SET_SCROLL_DIR, MSG_STREAM_CONFIG,
};
use lumina_core::file_browser::list_directory;
use lumina_core::file_browser::resolve_upload_directory;
use lumina_core::file_transfer::{
    finish_transfer, register_incoming_transfer_to, transfer_written_bytes, write_incoming_chunk,
};
use lumina_encode::EncodedAudioFrame;
use lumina_transport::webrtc::WebRtcConnection;
use tokio::sync::broadcast;
use tokio::time::{self, MissedTickBehavior};
use tracing::{info, warn};

use crate::clipboard_sync::set_host_clipboard;
use crate::control::{
    control_message_requires_lease, release_input_if_control_lease_lost, HostPermissions,
};
use crate::file_ops;
use crate::input_injection;
use crate::session_media::companion_lease;
use crate::stream_runtime::StreamRuntimeConfig;

pub async fn run_webrtc_control_loop(
    connection: Arc<WebRtcConnection>,
    display_index: Arc<AtomicUsize>,
    stream_config: Arc<StreamRuntimeConfig>,
    mut audio_rx: broadcast::Receiver<EncodedAudioFrame>,
    session_id: String,
    permissions: HostPermissions,
) {
    let _lease_guard = companion_lease::SessionLeaseGuard::new(&session_id);
    let lease_registry = companion_lease::global_registry();
    if permissions.view {
        if let Ok(displays) = list_displays() {
            let payload = ControlMessage::display_list(&displays).encode();
            let _ = connection.send_control(&payload).await;
            info!("relay WebRTC host sent {} display(s)", displays.len());
        }
    }

    let mut input = input_injection::InputInjector::new();
    let mut input_status_poll = time::interval(std::time::Duration::from_millis(250));
    input_status_poll.set_missed_tick_behavior(MissedTickBehavior::Delay);
    stream_config.request_keyframe();

    loop {
        tokio::select! {
            audio_result = audio_rx.recv() => {
                match audio_result {
                    Ok(frame) => {
                        if !permissions.view {
                            continue;
                        }
                        let message = ControlMessage::audio_frame(
                            &lumina_core::control::AudioFramePayload {
                                timestamp_us: frame.timestamp_us,
                                sample_rate: frame.sample_rate,
                                channels: frame.channels,
                                samples: frame.data,
                            },
                        );
                        if let Err(error) = connection.send_control(&message.encode()).await {
                            warn!("failed to send relay host audio frame: {error}");
                            break;
                        }
                    }
                    Err(broadcast::error::RecvError::Lagged(_)) => {}
                    Err(broadcast::error::RecvError::Closed) => break,
                }
            }
            _ = input_status_poll.tick() => {
                release_input_if_control_lease_lost(&mut input, lease_registry, &session_id);
                if let Some(event) = input.take_failure() {
                    connection
                        .send_control(&ControlMessage::chat(event.wire_message(), true).encode())
                        .await
                        .unwrap_or_else(|error| warn!("failed to report input failure: {error}"));
                }
            }
            payload_result = connection.recv_control() => {
                let payload = match payload_result {
                    Ok(bytes) => bytes,
                    Err(error) => {
                        warn!("relay WebRTC control channel closed: {error}");
                        break;
                    }
                };
                let message = match ControlMessage::decode(&payload) {
                    Ok(message) => message,
                    Err(error) => {
                        warn!("invalid WebRTC control payload: {error}");
                        continue;
                    }
                };
                let download_connection = Arc::clone(&connection);
                if is_lease_mutation(message.kind) {
                    let owns_lease = lease_registry.can_mutate(&session_id, crate::now_millis());
                    if !owns_lease {
                        release_input_if_control_lease_lost(&mut input, lease_registry, &session_id);
                        warn!(session = %session_id, kind = message.kind, "relay WebRTC mutation rejected: companion control lease is not owned");
                        continue;
                    }
                }
                if let Err(error) = handle_message(
                    &connection,
                    message,
                    &display_index,
                    &stream_config,
                    permissions,
                    download_connection,
                    &mut input,
                )
                .await
                {
                    warn!("relay WebRTC control handler error: {error}");
                }
            }
        }
    }
}

async fn handle_message(
    connection: &WebRtcConnection,
    message: ControlMessage,
    display_index: &Arc<AtomicUsize>,
    stream_config: &Arc<StreamRuntimeConfig>,
    permissions: HostPermissions,
    download_connection: Arc<WebRtcConnection>,
    input: &mut input_injection::InputInjector,
) -> lumina_core::error::Result<()> {
    match message.kind {
        MSG_SET_SCROLL_DIR if permissions.input => match message.parse_scroll_dir() {
            Ok(reversed) => input.set_reverse_scroll(reversed),
            Err(error) => warn!("invalid scroll-direction payload: {error}"),
        },
        MSG_LIST_DISPLAYS if permissions.view => {
            let displays = list_displays().unwrap_or_default();
            connection
                .send_control(&ControlMessage::display_list(&displays).encode())
                .await?;
        }
        MSG_CLIPBOARD if permissions.clipboard => {
            if let Ok(payload) = message.parse_clipboard() {
                if payload.has_image() {
                    let byte_count = payload.image_bytes().map(|bytes| bytes.len()).unwrap_or(0);
                    info!("clipboard image updated from viewer ({byte_count} bytes)");
                }
                if !payload.text.is_empty() {
                    info!(
                        "clipboard updated from viewer ({} chars)",
                        payload.text.len()
                    );
                }
                set_host_clipboard(&payload);
            }
        }
        MSG_SELECT_DISPLAY if permissions.view => {
            if let Ok(index) = message.parse_select_display_index() {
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
        }
        MSG_STREAM_CONFIG => {
            if let Ok(config) = message.parse_stream_config() {
                stream_config.apply(
                    config.max_width,
                    config.max_height,
                    config.bitrate_kbps,
                    config.max_fps,
                    &config.color_space,
                );
            }
        }
        MSG_INPUT if permissions.input => {
            if let Ok(json) = message.parse_input_json() {
                let (max_w, max_h, _, _, _) = stream_config.snapshot();
                let displays = list_displays().unwrap_or_default();
                let index = display_index.load(Ordering::SeqCst);
                let (dw, dh) = displays
                    .get(index)
                    .map(|d| (d.width, d.height))
                    .unwrap_or((max_w, max_h));
                let _ = input.inject_input(&json, max_w, max_h, dw, dh);
                if let Some(event) = input.take_failure() {
                    connection
                        .send_control(&ControlMessage::chat(event.wire_message(), true).encode())
                        .await?;
                }
            }
        }
        MSG_CURTAIN if permissions.input => {
            connection
                .send_control(
                    &ControlMessage::chat("Privacy curtain is not supported by this host", true)
                        .encode(),
                )
                .await?;
        }
        MSG_LIST_DIR if permissions.files => {
            if let Ok(request) = message.parse_list_dir() {
                let listing = list_directory(&request.path);
                connection
                    .send_control(&ControlMessage::dir_list(&listing).encode())
                    .await?;
            }
        }
        MSG_FILE_DOWNLOAD_REQUEST if permissions.files => {
            if let Ok(request) = message.parse_file_download_request() {
                // Stream the transfer on its own task: the select loop must keep
                // servicing input, clipboard, uploads and audio while chunks flow
                // (same pattern as the QUIC path in control.rs).
                let task_connection = Arc::clone(&download_connection);
                let path = request.path;
                let transfer_id = request.transfer_id;
                tokio::spawn(async move {
                    let _ = file_ops::send_file_over_webrtc(&task_connection, &path, &transfer_id)
                        .await;
                });
            }
        }
        MSG_FILE_START if permissions.files => {
            if let Ok(start) = message.parse_file_start() {
                let destination = start
                    .remote_path
                    .as_deref()
                    .and_then(|path| resolve_upload_directory(Some(path)).ok());
                let _ = register_incoming_transfer_to(&start, destination.as_deref());
            }
        }
        MSG_FILE_CHUNK if permissions.files => {
            if let Ok((transfer_id, offset, eof, data)) = message.parse_file_chunk() {
                // ACK the durable offset only. On write failure we do NOT
                // fabricate progress (mirrors control.rs).
                let bytes_received = write_incoming_chunk(&transfer_id, offset, &data)
                    .unwrap_or_else(|error| {
                        warn!("failed to write file chunk: {error}");
                        transfer_written_bytes(&transfer_id).unwrap_or(0)
                    });
                connection
                    .send_control(&ControlMessage::file_ack(&transfer_id, bytes_received).encode())
                    .await?;
                if eof {
                    let _ = finish_transfer(&transfer_id);
                }
            }
        }
        MSG_FILE_ACK => {}
        other => {
            tracing::trace!("relay WebRTC host ignored control message {other}");
        }
    }
    Ok(())
}

fn is_lease_mutation(kind: u8) -> bool {
    kind == MSG_INPUT || control_message_requires_lease(kind)
}

#[cfg(test)]
mod tests {
    use super::is_lease_mutation;
    use lumina_core::control::{
        MSG_CLIPBOARD, MSG_CURTAIN, MSG_INPUT, MSG_SELECT_DISPLAY, MSG_SET_SCROLL_DIR,
        MSG_STREAM_CONFIG,
    };

    #[test]
    fn relay_mutations_share_the_control_lease_boundary() {
        assert!(is_lease_mutation(MSG_INPUT));
        assert!(is_lease_mutation(MSG_SET_SCROLL_DIR));
        assert!(is_lease_mutation(MSG_CURTAIN));
        assert!(is_lease_mutation(MSG_SELECT_DISPLAY));
        assert!(is_lease_mutation(MSG_STREAM_CONFIG));
        assert!(!is_lease_mutation(MSG_CLIPBOARD));
    }
}
