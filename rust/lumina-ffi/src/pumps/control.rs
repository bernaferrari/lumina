//! Viewer control-channel receive pump and message dispatcher.

use std::sync::Arc;

use lumina_core::control::{
    ControlMessage, MSG_AUDIO_FRAME, MSG_CHAT, MSG_CLIPBOARD, MSG_COLLAB_CURSOR,
    MSG_COLLAB_PARTICIPANT, MSG_COMPANION_RESPONSE, MSG_DESKTOP_IDLE, MSG_DIR_LIST,
    MSG_DISPLAY_LIST, MSG_FILE_ACK, MSG_FILE_CHUNK, MSG_FILE_START, MSG_INPUT, MSG_SWITCH_SIDES,
    MSG_VIEWER_VIDEO,
};

use crate::control_api::dispatch_clipboard_payload;
use crate::engine::{ENGINE, SessionLease, to_lumina_display};
use crate::errors::LuminaFfiError;
use crate::transport_registry::{NativeTransportKind, TransportLease};
use crate::types::{
    AudioCallback, ChatCallback, ClipboardCallback, CollabCallback, FileTransferCallback,
};

struct ControlCallbacks {
    clipboard: Option<Arc<dyn ClipboardCallback>>,
    collab: Option<Arc<dyn CollabCallback>>,
    audio: Option<Arc<dyn AudioCallback>>,
    chat: Option<Arc<dyn ChatCallback>>,
}

pub(crate) fn start_control_pump_for(
    session: SessionLease,
    clipboard_callback: Box<dyn ClipboardCallback>,
    file_callback: Box<dyn FileTransferCallback>,
    collab_callback: Box<dyn CollabCallback>,
    audio_callback: Box<dyn AudioCallback>,
    chat_callback: Box<dyn ChatCallback>,
) -> Result<(), LuminaFfiError> {
    let (transport, control_generation, mut control, file, callbacks) = {
        let mut registry = ENGINE.lock();
        registry
            .with_session_mut(&session, |state| {
                if !state.connection.is_connected() {
                    return Err(LuminaFfiError::NotInitialized);
                }
                let transport_kind = if state.moq_active {
                    NativeTransportKind::Moq
                } else {
                    NativeTransportKind::Quic
                };
                let transport = state
                    .transport_lease(transport_kind)
                    .ok_or(LuminaFfiError::NotInitialized)?;
                let control_generation = state.control_generation;
                state.clipboard_callback = Some(Arc::from(clipboard_callback));
                state.file_callback = Some(Arc::from(file_callback));
                state.collab_callback = Some(Arc::from(collab_callback));
                state.audio_callback = Some(Arc::from(audio_callback));
                state.chat_callback = Some(Arc::from(chat_callback));

                let control = state
                    .control_receiver
                    .take()
                    .ok_or(LuminaFfiError::NotInitialized)?;
                let callbacks = ControlCallbacks {
                    clipboard: state.clipboard_callback.clone(),
                    collab: state.collab_callback.clone(),
                    audio: state.audio_callback.clone(),
                    chat: state.chat_callback.clone(),
                };
                Ok((
                    transport,
                    control_generation,
                    control,
                    state.file_callback.clone(),
                    callbacks,
                ))
            })
            .ok_or(LuminaFfiError::NotInitialized)??
    };
    let file_tasks = ENGINE
        .lock()
        .with_session(&session, |state| state.file_tasks.clone())
        .ok_or(LuminaFfiError::NotInitialized)?;
    if let Some(callback) = file {
        file_tasks.set_callback(callback);
    }
    let file_sender = crate::file_api::FileControlSender::capture(&session).ok();
    let pump_session = session.clone();

    #[cfg(test)]
    let test_join = ENGINE
        .lock()
        .with_session(&session, |state| state.test_control_pump_join.clone())
        .flatten();
    let _control_pump =
        crate::pump_guard::spawn_pump("control", Some(transport.clone()), move || {
            let Ok(runtime) = tokio::runtime::Runtime::new() else {
                tracing::error!("failed to create control-channel runtime");
                return;
            };
            runtime.block_on(async move {
                #[cfg(feature = "audio-encode")]
                let mut audio_decoder = crate::audio::SessionAudioDecoder::default();

                loop {
                    if !crate::engine::transport_is_current(&transport) {
                        break;
                    }
                    let message = match control.recv_message().await {
                        Ok(message) => message,
                        Err(error) => {
                            tracing::warn!("control channel closed: {error}");
                            crate::engine::retire_closed_control_for(
                                &pump_session,
                                &transport,
                                control_generation,
                            );
                            crate::companion_api::clear_pending_companion_for_session(
                                &pump_session,
                                control_generation,
                                "control stream disconnected",
                            );
                            break;
                        }
                    };
                    if !crate::engine::transport_is_current(&transport) {
                        break;
                    }
                    if !dispatch_control_event(
                        &pump_session,
                        &transport,
                        &file_tasks,
                        file_sender.as_ref(),
                        &callbacks,
                        #[cfg(feature = "audio-encode")]
                        &mut audio_decoder,
                        &message,
                    )
                    .await
                    {
                        break;
                    }
                }
                crate::engine::retire_closed_control_for(
                    &pump_session,
                    &transport,
                    control_generation,
                );
                #[cfg(unix)]
                if file_tasks
                    .retire_folder_transport(transport.generation())
                    .await
                    .is_err()
                {
                    tracing::warn!(
                        "Owned folder cleanup is still finishing after control retirement"
                    );
                }
            });
        });
    #[cfg(test)]
    if let Some(join) = test_join {
        *join.lock() = _control_pump;
    }
    Ok(())
}

/// Dispatch one inbound control message. Returns `false` if sending a required
/// file-transfer acknowledgement failed and the pump loop should stop.
async fn dispatch_control_event(
    pump_session: &SessionLease,
    transport: &TransportLease,
    file_tasks: &Arc<crate::file_tasks::FileTasks>,
    file_sender: Option<&crate::file_api::FileControlSender>,
    callbacks: &ControlCallbacks,
    #[cfg(feature = "audio-encode")] audio_decoder: &mut crate::audio::SessionAudioDecoder,
    message: &ControlMessage,
) -> bool {
    #[cfg(unix)]
    if let Some(result) = file_tasks.route_folder_message(transport, message).await {
        return result.is_ok();
    }
    match message.kind {
        MSG_COMPANION_RESPONSE => {
            if let Ok(response) = message.parse_companion_response() {
                crate::companion_api::complete_companion_response_for(pump_session, response);
            }
        }
        MSG_CLIPBOARD => {
            if let (Some(callback), Ok(payload)) =
                (callbacks.clipboard.clone(), message.parse_clipboard())
            {
                dispatch_clipboard_payload(&callback, payload);
            }
        }
        MSG_FILE_START => {
            if let (Some(sender), Ok(start)) = (file_sender, message.parse_file_start()) {
                let response = file_tasks.receive_start(transport, &start);
                return send_file_response(sender, &response).await;
            }
        }
        MSG_FILE_ACK => {
            if let Ok(response) = message.parse_file_transfer_response() {
                file_tasks.response(transport, response);
            }
        }
        MSG_DISPLAY_LIST => {
            if let Ok(displays) = message.parse_display_list() {
                let _ = ENGINE.lock().with_session_mut(pump_session, |state| {
                    state.displays = displays.iter().map(to_lumina_display).collect();
                    if let Some(response) = state.pending_display_response.take() {
                        let _ = response.send(displays);
                    }
                });
            }
        }
        lumina_core::control::MSG_DISPLAY_SELECTION => {
            crate::display_selection_api::complete(transport, message);
        }
        MSG_DIR_LIST => {
            let listing = message.parse_dir_list().unwrap_or_else(|_| {
                lumina_core::file_browser::DirListPayload::unreadable_response()
            });
            let response = ENGINE
                .lock()
                .with_session_mut(pump_session, |state| {
                    state.directory_replies.take_response(listing.request_id)
                })
                .flatten();
            if let Some(response) = response {
                #[cfg(unix)]
                file_tasks.observe_folder_capability(transport, listing.folder_transfer.clone());
                let _ = response.send(listing);
            }
        }
        MSG_FILE_CHUNK => {
            if let (Some(sender), Ok((id, offset, eof, data))) =
                (file_sender, message.parse_file_chunk())
            {
                let response = file_tasks.receive_chunk(transport, &id, offset, eof, &data);
                return send_file_response(sender, &response).await;
            }
        }
        lumina_core::control::MSG_FILE_CANCEL => {
            if let (Some(sender), Ok(cancel)) = (file_sender, message.parse_file_transfer_cancel())
            {
                let response = file_tasks.receive_cancel(transport, &cancel.transfer_id);
                return send_file_response(sender, &response).await;
            }
        }
        lumina_core::control::MSG_REMOTE_CURSOR => dispatch_remote_cursor(pump_session, message),
        MSG_COLLAB_CURSOR => {
            if let (Some(callback), Ok(payload)) =
                (callbacks.collab.clone(), message.parse_collab_cursor())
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
                (callbacks.collab.clone(), message.parse_collab_participant())
            {
                callback.on_participant(payload.participant_id, payload.name, payload.joined);
            }
        }
        MSG_AUDIO_FRAME => {
            let audio_enabled = ENGINE
                .lock()
                .with_session(pump_session, |state| state.audio_enabled)
                .unwrap_or(false);
            if audio_enabled
                && let (Some(callback), Ok(payload)) =
                    (callbacks.audio.clone(), message.parse_audio_frame())
            {
                #[cfg(feature = "audio-encode")]
                let samples = audio_decoder
                    .decode(payload.sample_rate, payload.channels, &payload.samples)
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
        MSG_DESKTOP_IDLE => {
            let callback = ENGINE
                .lock()
                .with_session(pump_session, |state| state.metrics_callback.clone())
                .flatten();
            if let Some(callback) = callback {
                callback.on_metrics(
                    lumina_transport::StreamMetricsSnapshot::desktop_idle_healthy_heartbeat()
                        .into(),
                );
            }
        }
        MSG_VIEWER_VIDEO => {}
        MSG_SWITCH_SIDES => {
            if let Some(switched_sides) = ENGINE.lock().with_session_mut(pump_session, |state| {
                state.switched_sides = !state.switched_sides;
                state.switched_sides
            }) {
                tracing::info!(
                    "viewer switch-sides: input reversed ({}active)",
                    if switched_sides { "" } else { "in" }
                );
            }
        }
        MSG_INPUT => {
            let switched_sides = ENGINE
                .lock()
                .with_session(pump_session, |state| state.switched_sides)
                .unwrap_or(false);
            if switched_sides {
                match message.parse_input_json() {
                    Ok(json) => {
                        crate::host::host_forward_viewer_input(json, transport.clone());
                    }
                    Err(error) => {
                        tracing::warn!("invalid reversed input on viewer: {error}")
                    }
                }
            }
        }
        MSG_CHAT => {
            if let (Some(callback), Ok(payload)) = (callbacks.chat.clone(), message.parse_chat()) {
                callback.on_chat(payload.text, payload.from_host, payload.timestamp_us);
            }
        }
        _ => {}
    }
    true
}

async fn send_file_response(
    sender: &crate::file_api::FileControlSender,
    response: &lumina_core::control::FileTransferResponse,
) -> bool {
    sender
        .send_async(ControlMessage::file_transfer_response(response))
        .await
        .is_ok()
}

fn dispatch_remote_cursor(session: &SessionLease, message: &ControlMessage) {
    // Registration may happen after the pump starts. Resolve the owner on each
    // update and release the registry lock before calling into the viewer.
    let callback = ENGINE
        .lock()
        .with_session(session, |state| state.cursor_callback.clone())
        .flatten();
    if let Some(callback) = callback
        && let Ok(update) = lumina_core::remote_cursor::RemoteCursorUpdate::parse(message)
    {
        callback.on_remote_cursor(update.into());
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::types::{CursorCallback, LuminaRemoteCursor};
    use lumina_core::remote_cursor::RemoteCursorUpdate;
    use std::sync::mpsc;

    struct CursorRecorder(mpsc::Sender<u32>);

    impl CursorCallback for CursorRecorder {
        fn on_remote_cursor(&self, cursor: LuminaRemoteCursor) {
            self.0.send(cursor.display_index).unwrap();
        }
    }

    #[test]
    fn remote_cursor_never_falls_back_to_another_active_viewer() {
        let _serial = crate::engine::lock_engine_tests();
        let (active_tx, active_rx) = mpsc::channel();
        let (other_tx, other_rx) = mpsc::channel();
        let (previous, active, other) = {
            let mut registry = ENGINE.lock();
            let previous = registry.current_session();
            let active = registry.create_session();
            let other = registry.create_session();
            assert!(registry.activate_session(&active));
            registry.cursor_callback = Some(Arc::new(CursorRecorder(active_tx)));
            (previous, active, other)
        };
        let send = |session: &SessionLease, display_index| {
            let message = RemoteCursorUpdate {
                display_index,
                visible: true,
                x: 0.25,
                y: 0.75,
                shape: None,
                reset: false,
            }
            .message()
            .unwrap();
            dispatch_remote_cursor(session, &message);
        };

        send(&other, 1); // No callback registered yet.
        ENGINE
            .lock()
            .with_session_mut(&other, |state| {
                state.cursor_callback = Some(Arc::new(CursorRecorder(other_tx)));
            })
            .unwrap();
        send(&other, 2);
        send(&active, 3);
        assert!(ENGINE.lock().close_session(&other));
        send(&other, 4); // A late update from the retired pump.

        let mut registry = ENGINE.lock();
        assert!(registry.close_session(&active));
        if let Some(previous) = previous {
            assert!(registry.activate_session(&previous));
        }
        drop(registry);
        assert_eq!(active_rx.try_iter().collect::<Vec<_>>(), [3]);
        assert_eq!(other_rx.try_iter().collect::<Vec<_>>(), [2]);
    }
}
