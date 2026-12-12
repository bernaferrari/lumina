//! Direct QUIC host control loop and capture-control dispatch.

use std::sync::Arc;
use std::sync::atomic::Ordering;

use lumina_core::control::{
    AudioFramePayload, ControlMessage, DisplayInfo, MSG_AUDIO_FRAME, MSG_CLIPBOARD,
    MSG_COLLAB_CURSOR, MSG_COLLAB_PARTICIPANT, MSG_DISPLAY_LIST, MSG_INPUT, MSG_LIST_DISPLAYS,
    MSG_REQUEST_KEYFRAME, MSG_SELECT_DISPLAY, MSG_SELECT_DISPLAY_PROVEN, MSG_STREAM_CONFIG,
    MSG_SWITCH_SIDES, MSG_VIEWER_VIDEO,
};
use lumina_core::host_authorization::{EmbeddedControlRoute, embedded_control_scope};
use lumina_transport::quic::ControlStream;

use super::{
    HOST, HostGrantSnapshot, HostLifetime, display_selection_is_valid,
    host_forward_granted_control, host_grant_is_current, host_switched_sides,
};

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

pub(super) async fn run_host_control_loop(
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
                    let Some(scope) = embedded_control_scope(message.kind, EmbeddedControlRoute::Direct) else {
                        return Err(lumina_core::error::LuminaError::Auth("Unsupported host control.".into()));
                    };
                    if !host_grant_is_current(grant)
                        || !grant.allows(scope)
                        || HOST.lock().session_generation.load(Ordering::SeqCst) != session_generation
                    {
                        return Err(lumina_core::error::LuminaError::Auth("Host permission ended.".into()));
                    }
                    #[cfg(test)]
                    let _dispatch_guard = super::tests::pause_admitted_control(message.kind).await;
                    if files.try_submit(&message, grant.allows("file_transfer"))? {
                        continue;
                    }
                    dispatch_host_control_message(
                        stream,
                        displays,
                        &message,
                        session_generation,
                        grant,
                        session_lifetime,
                    )
                    .await?;
                }
            }
        }
    }
    .await;
    let cleanup = files.shutdown().await;
    result.and(cleanup)
}

async fn dispatch_host_control_message(
    stream: &mut ControlStream,
    displays: &[DisplayInfo],
    message: &ControlMessage,
    session_generation: u64,
    grant: &HostGrantSnapshot,
    session_lifetime: &Arc<HostLifetime>,
) -> lumina_core::error::Result<()> {
    match message.kind {
        MSG_LIST_DISPLAYS => {
            stream
                .send_message(&ControlMessage::display_list(displays))
                .await?;
        }
        MSG_CLIPBOARD => {
            if let Ok(text) = message.clipboard_text()
                && !text.is_empty()
            {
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
        MSG_SELECT_DISPLAY_PROVEN => {
            if let Ok(request) = message.parse_select_display()
                && let Some(reply) = ControlMessage::display_selection(&request, false)
            {
                stream.send_message(&reply).await?;
            }
        }
        MSG_SELECT_DISPLAY => match message.parse_select_display() {
            Ok(request) => {
                let index = request.index;
                let mut accepted = false;
                if display_selection_is_valid(index, displays.len()) {
                    let state = HOST.lock();
                    if state.owns_grant(grant)
                        && state.session_generation.load(Ordering::SeqCst) == session_generation
                    {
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
        MSG_REQUEST_KEYFRAME => {
            apply_direct_capture_control(grant, session_generation, session_lifetime, message.kind)?
        }
        MSG_STREAM_CONFIG => match message.parse_stream_config() {
            Ok(config) => {
                let state = HOST.lock();
                if state.owns_grant(grant)
                    && state.session_generation.load(Ordering::SeqCst) == session_generation
                    && state.session.as_ref().is_some_and(|session| {
                        !session.lifetime.stopped.load(Ordering::SeqCst)
                            && Arc::ptr_eq(&session.grant.stop, &grant.stop)
                    })
                {
                    state.apply_stream_config(
                        config.max_width,
                        config.max_height,
                        config.bitrate_kbps,
                        config.max_fps,
                    );
                }
            }
            Err(error) => tracing::warn!("invalid stream config on mobile host: {error}"),
        },
        MSG_INPUT => match message.parse_input_json() {
            Ok(json) => {
                // Reverse control active: stop injecting input locally.
                if !host_switched_sides() {
                    host_forward_granted_control(
                        json,
                        grant,
                        "input",
                        session_generation,
                        session_lifetime,
                    );
                }
            }
            Err(error) => tracing::warn!("invalid input on mobile host: {error}"),
        },
        MSG_SWITCH_SIDES => {
            apply_direct_capture_control(
                grant,
                session_generation,
                session_lifetime,
                message.kind,
            )?;
        }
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
    Ok(())
}
