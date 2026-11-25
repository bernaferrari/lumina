//! Viewer frame / encoded-packet / metrics / control receive pumps.

use std::sync::Arc;

use lumina_core::control::{
    ControlMessage, MSG_AUDIO_FRAME, MSG_CHAT, MSG_CLIPBOARD, MSG_COLLAB_CURSOR,
    MSG_COLLAB_PARTICIPANT, MSG_COMPANION_RESPONSE, MSG_DESKTOP_IDLE, MSG_DIR_LIST,
    MSG_DISPLAY_LIST, MSG_FILE_ACK, MSG_FILE_CHUNK, MSG_FILE_START, MSG_INPUT, MSG_SWITCH_SIDES,
    MSG_VIEWER_VIDEO,
};

use lumina_crypto::Decryptor;
#[cfg(feature = "software-decode")]
use lumina_decode::VideoDecoder;
use lumina_transport::quic::{VideoEvent, VideoStream};
use parking_lot::Mutex;

use crate::control_api::dispatch_clipboard_payload;
use crate::engine::{ENGINE, SessionLease, to_lumina_display};
use crate::errors::LuminaFfiError;
use crate::transport_registry::{NativeTransportKind, TransportLease};
use crate::types::{
    AudioCallback, ChatCallback, ClipboardCallback, CollabCallback, EncodedPacketCallback,
    FileTransferCallback, FrameCallback, LuminaEncodedPacket, MetricsCallback,
};

#[cfg(all(test, feature = "software-decode"))]
#[path = "pumps/recovery_tests.rs"]
mod recovery_tests;

fn spawn_packet_pump<F>(
    stream: VideoStream,
    transport: TransportLease,
    metrics_callback: Option<Arc<dyn MetricsCallback>>,
    decryptor: Option<Arc<Mutex<Decryptor>>>,
    on_packet: F,
) where
    F: Fn(LuminaEncodedPacket) + Send + 'static,
{
    use lumina_transport::StreamMetricsSampler;

    let trace_owner = stream.trace_owner();
    let queue = Arc::new(lumina_transport::latest::EncodedQueue::default());
    let receive_queue = queue.clone();
    let receive_transport = transport.clone();
    let recovery = crate::reference_chain::ChainRecovery::new(transport.clone(), trace_owner);

    crate::pump_guard::spawn_pump(
        "encoded-receive",
        Some(receive_transport.clone()),
        move || {
            let Ok(runtime) = tokio::runtime::Builder::new_current_thread()
                .enable_all()
                .build()
            else {
                receive_queue.close();
                tracing::error!("failed to create viewer runtime for encoded frame pump");
                return;
            };
            let mut stream = stream;
            runtime.block_on(async move {
                loop {
                    if !crate::engine::transport_is_current(&receive_transport) {
                        break;
                    }
                    let mut packet = match stream.recv_event().await {
                        Ok(VideoEvent::Packet(packet)) => packet,
                        Ok(VideoEvent::Discontinuity) => {
                            receive_queue.invalidate();
                            recovery.broken(receive_queue.epoch());
                            continue;
                        }
                        Err(error) => {
                            tracing::warn!("encoded video stream receive ended: {error}");
                            break;
                        }
                    };
                    if !crate::engine::transport_is_current(&receive_transport) {
                        break;
                    }
                    let decrypt_trace = lumina_core::stage_trace::Span::start(
                        lumina_core::stage_trace::Stage::Decrypt,
                        trace_owner,
                        packet.timestamp_us,
                    );
                    let authenticated = if let Some(decryptor) = decryptor.as_ref() {
                        crate::viewer_pump::maybe_decrypt_packet(&mut packet, decryptor)
                    } else {
                        !packet.encrypted
                    };
                    decrypt_trace.finish(
                        if authenticated {
                            lumina_core::stage_trace::Outcome::Success
                        } else {
                            lumina_core::stage_trace::Outcome::Rejected
                        },
                        [0; 4],
                    );
                    if !authenticated {
                        receive_queue.invalidate();
                    }
                    let keyframe = packet.keyframe;
                    let pts = packet.timestamp_us;
                    if !(authenticated
                        && receive_queue.push_traced(packet, keyframe, trace_owner, pts))
                    {
                        recovery.broken(receive_queue.epoch());
                    }
                }
                receive_queue.close();
            });
        },
    );

    crate::pump_guard::spawn_pump("encoded-delivery", Some(transport.clone()), move || {
        let mut sampler = StreamMetricsSampler::new(0.0);
        let mut last_timestamp = None;

        while let Some((packet, depth, _)) = queue.wait_take() {
            lumina_core::stage_trace::Span::start(
                lumina_core::stage_trace::Stage::QueuePop,
                trace_owner,
                packet.timestamp_us,
            )
            .finish(
                lumina_core::stage_trace::Outcome::Success,
                [depth as u64, 0, 0, 0],
            );
            if !crate::engine::transport_is_current(&transport) {
                break;
            }
            sampler.record_queue_depth(depth, lumina_transport::latest::ENCODED_QUEUE_CAPACITY);
            if last_timestamp.is_some_and(|last| packet.timestamp_us <= last) {
                continue;
            }
            last_timestamp = Some(packet.timestamp_us);
            let Some(current_latency) = ENGINE.lock().viewer_latency_ms(&transport.session())
            else {
                break;
            };
            sampler.set_latency_ms(current_latency);
            sampler.record_frame(packet.timestamp_us, packet.payload.len());
            if !crate::engine::transport_is_current(&transport) {
                break;
            }
            on_packet(LuminaEncodedPacket {
                width: packet.width,
                height: packet.height,
                timestamp_us: packet.timestamp_us,
                keyframe: packet.keyframe,
                payload: packet.payload,
            });

            if let (Some(metrics_callback), Some(snapshot)) =
                (metrics_callback.as_ref(), sampler.maybe_snapshot(15))
            {
                metrics_callback.on_metrics(snapshot.into());
            }
        }
    });
}

pub(crate) fn start_encoded_frame_pump_for(
    session: SessionLease,
    callback: Box<dyn EncodedPacketCallback>,
) -> Result<(), LuminaFfiError> {
    enum PumpSource {
        Moq {
            packet_rx: crate::moq_transport::MoqPacketReceiver,
            transport: TransportLease,
            decryptor: Option<Arc<Mutex<Decryptor>>>,
        },
        Quic {
            stream: VideoStream,
            decryptor: Option<Arc<Mutex<Decryptor>>>,
            transport: TransportLease,
        },
    }

    let (source, callback, metrics_callback) = {
        let mut registry = ENGINE.lock();
        registry
            .with_session_mut(&session, |state| {
                if !state.connection.is_connected() {
                    return Err(LuminaFfiError::NotInitialized);
                }
                let source = if state.moq_active {
                    // Single-consumer: take (not clone) the receiver. A
                    // second pump start finds `None` and fails with a clear
                    // NotInitialized error instead of interleaving two
                    // consumers on one encoded packet stream; the transport
                    // lease captured below is the generation check that
                    // retires this pump when the session is replaced.
                    let packet_rx = state
                        .moq_packet_rx
                        .take()
                        .ok_or(LuminaFfiError::NotInitialized)?;
                    let transport = state
                        .transport_lease(NativeTransportKind::Moq)
                        .ok_or(LuminaFfiError::NotInitialized)?;
                    PumpSource::Moq {
                        packet_rx,
                        transport,
                        decryptor: state.decryptor.clone(),
                    }
                } else {
                    let stream = state
                        .video_stream
                        .take()
                        .ok_or(LuminaFfiError::NotInitialized)?;
                    let transport = state
                        .transport_lease(NativeTransportKind::Quic)
                        .ok_or(LuminaFfiError::NotInitialized)?;
                    PumpSource::Quic {
                        stream,
                        decryptor: state.decryptor.clone(),
                        transport,
                    }
                };
                let callback: Arc<dyn EncodedPacketCallback> = Arc::from(callback);
                let metrics_callback = state.metrics_callback.clone();
                Ok((source, callback, metrics_callback))
            })
            .ok_or(LuminaFfiError::NotInitialized)??
    };

    match source {
        PumpSource::Moq {
            packet_rx,
            transport,
            decryptor,
        } => {
            crate::moq_transport::spawn_moq_encoded_packet_pump(
                packet_rx,
                transport,
                decryptor,
                metrics_callback,
                callback,
            );
        }
        PumpSource::Quic {
            stream,
            decryptor,
            transport,
        } => {
            spawn_packet_pump(
                stream,
                transport,
                metrics_callback,
                decryptor,
                move |packet| {
                    callback.on_packet(packet);
                },
            );
        }
    }
    Ok(())
}

pub(crate) fn start_frame_pump_for(
    session: SessionLease,
    callback: Box<dyn FrameCallback>,
) -> Result<(), LuminaFfiError> {
    enum PumpSource {
        Moq {
            packet_rx: crate::moq_transport::MoqPacketReceiver,
            transport: TransportLease,
            decryptor: Option<Arc<Mutex<Decryptor>>>,
            negotiated_codec: lumina_core::capabilities::VideoCodec,
        },
        Quic {
            stream: VideoStream,
            transport: TransportLease,
            decryptor: Option<Arc<Mutex<Decryptor>>>,
            negotiated_codec: lumina_core::capabilities::VideoCodec,
        },
    }

    let source = {
        let mut registry = ENGINE.lock();
        registry
            .with_session_mut(&session, |state| {
                state.frame_callback = Some(Arc::from(callback));
                if !state.connection.is_connected() {
                    return Err(LuminaFfiError::NotInitialized);
                }
                let negotiated_codec = state.negotiated_caps.video_codec;
                if state.moq_active {
                    // Single-consumer take; see start_encoded_frame_pump_for.
                    let packet_rx = state
                        .moq_packet_rx
                        .take()
                        .ok_or(LuminaFfiError::NotInitialized)?;
                    let transport = state
                        .transport_lease(NativeTransportKind::Moq)
                        .ok_or(LuminaFfiError::NotInitialized)?;
                    Ok(PumpSource::Moq {
                        packet_rx,
                        transport,
                        decryptor: state.decryptor.clone(),
                        negotiated_codec,
                    })
                } else {
                    let stream = state
                        .video_stream
                        .take()
                        .ok_or(LuminaFfiError::NotInitialized)?;
                    let transport = state
                        .transport_lease(NativeTransportKind::Quic)
                        .ok_or(LuminaFfiError::NotInitialized)?;
                    Ok(PumpSource::Quic {
                        stream,
                        transport,
                        decryptor: state.decryptor.clone(),
                        negotiated_codec,
                    })
                }
            })
            .ok_or(LuminaFfiError::NotInitialized)??
    };

    let state = ENGINE.lock();
    let metrics_callback = state
        .with_session(&session, |state| state.metrics_callback.clone())
        .ok_or(LuminaFfiError::NotInitialized)?;
    drop(state);

    let (stream, transport, callback, decryptor, negotiated_codec) = match source {
        PumpSource::Moq {
            packet_rx,
            transport,
            decryptor,
            negotiated_codec,
        } => {
            let Some(callback) = ENGINE
                .lock()
                .with_session(&session, |state| state.frame_callback.clone())
                .flatten()
            else {
                return Err(LuminaFfiError::NotInitialized);
            };
            crate::moq_transport::spawn_moq_frame_pump(
                packet_rx,
                transport,
                decryptor,
                negotiated_codec,
                callback,
                metrics_callback,
            );
            return Ok(());
        }
        PumpSource::Quic {
            stream,
            transport,
            decryptor,
            negotiated_codec,
        } => {
            let Some(callback) = ENGINE
                .lock()
                .with_session(&session, |state| state.frame_callback.clone())
                .flatten()
            else {
                return Err(LuminaFfiError::NotInitialized);
            };
            (stream, transport, callback, decryptor, negotiated_codec)
        }
    };

    #[cfg(not(feature = "software-decode"))]
    {
        let _ = (stream, transport, callback, decryptor, negotiated_codec);
        tracing::warn!(
            "start_frame_pump requires software-decode feature; use start_encoded_frame_pump"
        );
    }

    #[cfg(feature = "software-decode")]
    {
        let trace_owner = stream.trace_owner();
        let queue = Arc::new(lumina_transport::latest::EncodedQueue::default());
        let receive_queue = Arc::clone(&queue);
        let receive_transport = transport.clone();
        let recovery = crate::reference_chain::ChainRecovery::new(transport.clone(), trace_owner);
        let receive_recovery = Arc::clone(&recovery);
        crate::pump_guard::spawn_pump(
            "video-receive",
            Some(receive_transport.clone()),
            move || {
                let Ok(runtime) = tokio::runtime::Runtime::new() else {
                    receive_queue.close();
                    tracing::error!("failed to create viewer runtime for video receive pump");
                    return;
                };
                let mut stream = stream;
                runtime.block_on(async {
                    loop {
                        if !crate::engine::transport_is_current(&receive_transport) {
                            break;
                        }
                        let mut packet = match stream.recv_event().await {
                            Ok(VideoEvent::Packet(packet)) => packet,
                            Ok(VideoEvent::Discontinuity) => {
                                receive_queue.invalidate();
                                receive_recovery.broken(receive_queue.epoch());
                                continue;
                            }
                            Err(_) => break,
                        };
                        if !crate::engine::transport_is_current(&receive_transport) {
                            break;
                        }
                        let decrypt_trace = lumina_core::stage_trace::Span::start(
                            lumina_core::stage_trace::Stage::Decrypt,
                            trace_owner,
                            packet.timestamp_us,
                        );
                        let authenticated = if let Some(decryptor) = decryptor.as_deref() {
                            crate::viewer_pump::maybe_decrypt_packet(&mut packet, decryptor)
                        } else {
                            !packet.encrypted
                        };
                        decrypt_trace.finish(
                            if authenticated {
                                lumina_core::stage_trace::Outcome::Success
                            } else {
                                lumina_core::stage_trace::Outcome::Rejected
                            },
                            [0; 4],
                        );
                        if !authenticated {
                            receive_queue.invalidate();
                        }
                        let keyframe = packet.keyframe;
                        let pts = packet.timestamp_us;
                        if !(authenticated
                            && receive_queue.push_traced(packet, keyframe, trace_owner, pts))
                        {
                            receive_recovery.broken(receive_queue.epoch());
                        }
                    }
                });
                receive_queue.close();
            },
        );
        crate::pump_guard::spawn_pump("video-decode", Some(transport.clone()), move || {
            let Ok(mut decoder) = VideoDecoder::try_new(negotiated_codec) else {
                tracing::error!("failed to create software {:?} decoder", negotiated_codec);
                return;
            };
            let mut pump_state =
                crate::viewer_pump::DecodePumpState::for_session(transport.session());
            pump_state.trace_owner = trace_owner;
            while let Some((mut packet, depth, epoch)) = queue.wait_take() {
                lumina_core::stage_trace::Span::start(
                    lumina_core::stage_trace::Stage::QueuePop,
                    trace_owner,
                    packet.timestamp_us,
                )
                .finish(
                    lumina_core::stage_trace::Outcome::Success,
                    [depth as u64, 0, 0, 0],
                );
                if !crate::engine::transport_is_current(&transport) {
                    break;
                }
                pump_state
                    .sampler
                    .record_queue_depth(depth, lumina_transport::latest::ENCODED_QUEUE_CAPACITY);
                let _ = decode_owned_video_packet(
                    DecodePacketContext {
                        epoch,
                        transport_latency_ms: None,
                    },
                    &mut packet,
                    &mut decoder,
                    &callback,
                    metrics_callback.as_ref(),
                    &mut pump_state,
                    &recovery,
                );
            }
        });
    }
    Ok(())
}

pub(crate) fn start_metrics_pump_for(
    session: SessionLease,
    callback: Box<dyn MetricsCallback>,
) -> Result<(), LuminaFfiError> {
    ENGINE
        .lock()
        .with_session_mut(&session, |state| {
            state.metrics_callback = Some(Arc::from(callback));
        })
        .ok_or(LuminaFfiError::NotInitialized)
}

pub(crate) fn start_control_pump_for(
    session: SessionLease,
    clipboard_callback: Box<dyn ClipboardCallback>,
    file_callback: Box<dyn FileTransferCallback>,
    collab_callback: Box<dyn CollabCallback>,
    audio_callback: Box<dyn AudioCallback>,
    chat_callback: Box<dyn ChatCallback>,
) -> Result<(), LuminaFfiError> {
    let (transport, control_generation, mut control, clipboard, file, collab, audio, chat) = {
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
                Ok((
                    transport,
                    control_generation,
                    control,
                    state.clipboard_callback.clone(),
                    state.file_callback.clone(),
                    state.collab_callback.clone(),
                    state.audio_callback.clone(),
                    state.chat_callback.clone(),
                ))
            })
            .ok_or(LuminaFfiError::NotInitialized)??
    };
    let file_tasks = ENGINE
        .lock()
        .with_session(&session, |state| state.file_tasks.clone())
        .ok_or(LuminaFfiError::NotInitialized)?;
    if let Some(callback) = file.clone() {
        file_tasks.set_callback(callback);
    }
    let file_sender = crate::file_api::FileControlSender::capture(&session).ok();
    let pump_session = session.clone();

    #[cfg(test)]
    let test_join = ENGINE
        .lock()
        .with_session(&session, |state| state.test_control_pump_join.clone())
        .flatten();
    let _control_pump = crate::pump_guard::spawn_pump(
        "control",
        Some(transport.clone()),
        move || {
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
                        // Wake synchronous companion callers immediately when
                        // the host disappears. Leaving their receivers parked
                        // until the request timeout keeps the Kotlin session
                        // falsely connected and delays reconnect recovery.
                        tracing::warn!("control channel closed: {error}");
                        crate::engine::retire_closed_control_for(&pump_session, &transport, control_generation);
                        crate::companion_api::clear_pending_companion_for_session(
                            &pump_session,
                            control_generation,
                            "control stream disconnected",
                        );
                        break;
                    }
                };
                // The receive future may complete at the same instant a
                // reconnect invalidates this worker. Never route that delayed
                // message into replacement-session callbacks or reply slots.
                if !crate::engine::transport_is_current(&transport) {
                    break;
                }

                #[cfg(unix)]
                if let Some(result) = file_tasks.route_folder_message(&transport, &message).await {
                    if result.is_err() { break; }
                    continue;
                }
                match message.kind {
                    MSG_COMPANION_RESPONSE => {
                        if let Ok(response) = message.parse_companion_response() {
                            crate::companion_api::complete_companion_response_for(
                                &pump_session,
                                response,
                            );
                        }
                    }
                    MSG_CLIPBOARD => {
                        if let (Some(callback), Ok(payload)) =
                            (clipboard.clone(), message.parse_clipboard())
                        {
                            dispatch_clipboard_payload(&callback, payload);
                        }
                    }
                    MSG_FILE_START => {
                        if let (Some(sender), Ok(start)) = (file_sender.as_ref(), message.parse_file_start()) {
                            let response = file_tasks.receive_start(&transport, &start);
                            if sender.send_async(ControlMessage::file_transfer_response(&response)).await.is_err() { break; }
                        }
                    }
                    MSG_FILE_ACK => {
                        if let Ok(response) = message.parse_file_transfer_response() { file_tasks.response(&transport, response); }
                    }
                    MSG_DISPLAY_LIST => {
                        if let Ok(displays) = message.parse_display_list() {
                            let _ = ENGINE.lock().with_session_mut(&pump_session, |state| {
                                state.displays = displays.iter().map(to_lumina_display).collect();
                                if let Some(response) = state.pending_display_response.take() {
                                    let _ = response.send(displays);
                                }
                            });
                        }
                    }
                    lumina_core::control::MSG_DISPLAY_SELECTION => {
                        crate::display_selection_api::complete(&transport, &message);
                    }
                    MSG_DIR_LIST => {
                        let listing = message.parse_dir_list().unwrap_or_else(|_| lumina_core::file_browser::DirListPayload::unreadable_response());
                        let response = ENGINE.lock().with_session_mut(&pump_session, |state| {
                            state.directory_replies.take_response(listing.request_id)
                        }).flatten();
                        if let Some(response) = response {
                            #[cfg(unix)]
                            file_tasks.observe_folder_capability(&transport, listing.folder_transfer.clone());
                            let _ = response.send(listing);
                        }
                    }
                    MSG_FILE_CHUNK => {
                        if let (Some(sender), Ok((id, offset, eof, data))) = (file_sender.as_ref(), message.parse_file_chunk()) {
                            let response = file_tasks.receive_chunk(&transport, &id, offset, eof, &data);
                            if sender.send_async(ControlMessage::file_transfer_response(&response)).await.is_err() { break; }
                        }
                    }
                    lumina_core::control::MSG_FILE_CANCEL => {
                        if let (Some(sender), Ok(cancel)) = (file_sender.as_ref(), message.parse_file_transfer_cancel()) {
                            let response = file_tasks.receive_cancel(&transport, &cancel.transfer_id);
                            if sender.send_async(ControlMessage::file_transfer_response(&response)).await.is_err() { break; }
                        }
                    }
                    // The host's own pointer (cursor-mode local): its image and where it is, so
                    // the viewer draws the real pointer and follows the computer's own mouse.
                    lumina_core::control::MSG_REMOTE_CURSOR => {
                        let callback = {
                            let engine = crate::engine::ENGINE.lock();
                            engine
                                .with_session(&pump_session, |state| state.cursor_callback.clone())
                                .flatten()
                                .or_else(|| engine.cursor_callback.clone())
                        };
                        if let (Some(callback), Ok(update)) = (
                            callback,
                            lumina_core::remote_cursor::RemoteCursorUpdate::parse(&message),
                        ) {
                            callback.on_remote_cursor(update.into());
                        }
                    }
                    MSG_COLLAB_CURSOR => {
                        if let (Some(callback), Ok(payload)) =
                            (collab.clone(), message.parse_collab_cursor())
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
                            (collab.clone(), message.parse_collab_participant())
                        {
                            callback.on_participant(
                                payload.participant_id,
                                payload.name,
                                payload.joined,
                            );
                        }
                    }
                    MSG_AUDIO_FRAME => {
                        let audio_enabled = ENGINE
                            .lock()
                            .with_session(&pump_session, |state| state.audio_enabled)
                            .unwrap_or(false);
                        if audio_enabled
                            && let (Some(callback), Ok(payload)) =
                                (audio.clone(), message.parse_audio_frame())
                            {
                                #[cfg(feature = "audio-encode")]
                                let samples = audio_decoder.decode(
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
                    MSG_DESKTOP_IDLE => {
                        // The host's explicit production statement: capture
                        // succeeded, the desktop was unchanged, and the
                        // encode was deliberately skipped. Relayed through
                        // the metrics callback because that is the one
                        // channel the session already drains for stream
                        // signals — but it is NOT a measurement: the
                        // snapshot carries only the idle-healthy flag, and
                        // the Kotlin health policy must never read any other
                        // field of it (generic metrics never prove the
                        // picture healthy).
                        let callback = ENGINE
                            .lock()
                            .with_session(&pump_session, |state| state.metrics_callback.clone())
                            .flatten();
                        if let Some(callback) = callback {
                            callback.on_metrics(
                                lumina_transport::StreamMetricsSnapshot::desktop_idle_healthy_heartbeat().into(),
                            );
                        }
                    }
                    MSG_VIEWER_VIDEO => {}
                    MSG_SWITCH_SIDES => {
                        // Reverse control: flip this viewer's input-direction flag.
                        if let Some(switched_sides) = ENGINE
                            .lock()
                            .with_session_mut(&pump_session, |state| {
                                state.switched_sides = !state.switched_sides;
                                state.switched_sides
                            })
                        {
                            tracing::info!(
                                "viewer switch-sides: input reversed ({}active)",
                                if switched_sides { "" } else { "in" }
                            );
                        }
                    }
                    MSG_INPUT => {
                        // Only apply remote input locally when reverse control is active.
                        let switched_sides = ENGINE
                            .lock()
                            .with_session(&pump_session, |state| state.switched_sides)
                            .unwrap_or(false);
                        if switched_sides {
                            match message.parse_input_json() {
                                Ok(json) => crate::host::host_forward_viewer_input(
                                    json,
                                    transport.clone(),
                                ),
                                Err(error) => {
                                    tracing::warn!("invalid reversed input on viewer: {error}")
                                }
                            }
                        }
                    }
                    MSG_CHAT => {
                        if let (Some(callback), Ok(payload)) =
                            (chat.clone(), message.parse_chat())
                        {
                            callback.on_chat(payload.text, payload.from_host, payload.timestamp_us);
                        }
                    }
                    _ => {}
                }
            }
            crate::engine::retire_closed_control_for(&pump_session, &transport, control_generation);
            #[cfg(unix)]
            if file_tasks.retire_folder_transport(transport.generation()).await.is_err() {
                tracing::warn!("Owned folder cleanup is still finishing after control retirement");
            }
        });
        },
    );
    #[cfg(test)]
    if let Some(join) = test_join {
        *join.lock() = _control_pump;
    }
    Ok(())
}

#[cfg(feature = "software-decode")]
pub(crate) struct DecodePacketContext {
    pub(crate) epoch: u64,
    pub(crate) transport_latency_ms: Option<f64>,
}

#[cfg(feature = "software-decode")]
pub(crate) fn decode_owned_video_packet(
    context: DecodePacketContext,
    packet: &mut lumina_core::protocol::VideoPacket,
    decoder: &mut VideoDecoder,
    callback: &Arc<dyn FrameCallback>,
    metrics: Option<&Arc<dyn MetricsCallback>>,
    pump_state: &mut crate::viewer_pump::DecodePumpState,
    recovery: &Arc<crate::reference_chain::ChainRecovery>,
) -> Option<crate::viewer_pump::DecodedPicture> {
    recovery.synchronize_decoder(decoder.reference_identity());
    let picture = crate::viewer_pump::process_video_packet(
        packet,
        None,
        decoder,
        callback,
        metrics,
        pump_state,
        context.transport_latency_ms,
    );
    let reference = decoder.reference_identity();
    recovery.synchronize_decoder(reference);
    if reference.is_some() && pump_state.submitted_reference == reference {
        // A stall fallback consumed the AU in the retired hardware backend.
        // Never register it as an input to the newly installed software decoder.
        recovery.submitted_input(context.epoch, packet.timestamp_us, packet.keyframe);
    }
    if let Some(picture) = picture.as_ref() {
        recovery.decoded(picture);
    }
    recovery.tick();
    picture
}

#[cfg(test)]
mod encoded_pump_tests {
    use super::*;
    use lumina_core::protocol::VideoPacket;
    use lumina_crypto::{Encryptor, encrypt_video_packet};
    use lumina_transport::quic::{QuicClient, QuicConfig, QuicServer};
    use std::sync::mpsc;
    use std::time::Duration;

    struct SlowCallback {
        delivered: mpsc::Sender<(u64, bool)>,
        delay: Duration,
    }

    impl EncodedPacketCallback for SlowCallback {
        fn on_packet(&self, packet: LuminaEncodedPacket) {
            if !self.delay.is_zero() {
                std::thread::sleep(self.delay);
            }
            let _ = self.delivered.send((packet.timestamp_us, packet.keyframe));
        }
    }

    struct PanicOnKeyframeCallback;

    impl EncodedPacketCallback for PanicOnKeyframeCallback {
        fn on_packet(&self, _packet: LuminaEncodedPacket) {
            panic!("simulated foreign callback failure on first keyframe");
        }
    }

    fn setup_receipted_encoded_session(
        name: &str,
        key: [u8; 32],
    ) -> (
        Arc<crate::NativeViewerSession>,
        Arc<tokio::runtime::Runtime>,
        lumina_transport::quic::VideoStream,
        Encryptor,
        tokio::task::JoinHandle<()>,
    ) {
        let runtime = Arc::new(
            tokio::runtime::Builder::new_multi_thread()
                .worker_threads(2)
                .enable_all()
                .build()
                .unwrap(),
        );
        let (client_conn, client_video, host_video, encryptor, control_keepalive) = runtime
            .block_on(async {
                let server = QuicServer::new(QuicConfig {
                    bind_addr: "127.0.0.1:0".parse().unwrap(),
                    ..QuicConfig::default()
                })
                .unwrap();
                let addr = server.local_addr().unwrap();
                let client =
                    QuicClient::new(QuicConfig::client_for(addr), server.identity()).unwrap();

                let host_task = tokio::spawn(async move {
                    let conn = server.accept().await.unwrap();
                    let mut control = conn.accept_control_stream().await.unwrap();
                    control.enable_crypto(&[0x22; 32], &[0x11; 32]);
                    let want_video = lumina_transport::session_intent::server(&mut control)
                        .await
                        .unwrap();
                    assert!(want_video);
                    let mut video = conn.open_video_stream().await.unwrap();
                    // QUIC bi-streams surface to accept_video_stream once the host writes
                    // the opening keyframe, matching live host startup.
                    let mut encryptor = Encryptor::new(&key);
                    let mut keyframe = VideoPacket {
                        timestamp_us: 16_667,
                        width: 64,
                        height: 64,
                        keyframe: true,
                        encrypted: false,
                        payload: vec![0xAA; 256],
                    };
                    encrypt_video_packet(&mut encryptor, &mut keyframe, &[]).unwrap();
                    assert!(video.send_packet(&keyframe).await.unwrap());
                    (conn, control, video, encryptor)
                });

                let client_conn = client.connect(addr).await.unwrap();
                let mut client_control = client_conn.open_control_stream().await.unwrap();
                client_control.enable_crypto(&[0x11; 32], &[0x22; 32]);
                lumina_transport::session_intent::client(&mut client_control, true)
                    .await
                    .unwrap();
                let client_video = client_conn.accept_video_stream().await.unwrap();
                let (host_conn, host_control, host_video, encryptor) = host_task.await.unwrap();
                let keepalive = tokio::spawn(async move {
                    let _keep = (host_conn, host_control, client_control);
                    std::future::pending::<()>().await;
                });
                (client_conn, client_video, host_video, encryptor, keepalive)
            });

        let owner = crate::NativeViewerSession::open(name.into(), None, "{}".into()).unwrap();
        let mut registry = ENGINE.lock();
        let lease = registry.session_by_generation(owner.generation()).unwrap();
        let transport = registry
            .install_transport(&lease, NativeTransportKind::Quic)
            .unwrap();
        registry
            .with_session_mut(&lease, |state| {
                state.runtime = Some(runtime.clone());
                state.quic_connection = Some(client_conn);
                state.video_stream = Some(client_video);
                state.control_transport = Some(transport);
                state.decryptor = Some(Arc::new(Mutex::new(Decryptor::new(&key))));
                state.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Connected;
            })
            .unwrap();
        drop(registry);
        (owner, runtime, host_video, encryptor, control_keepalive)
    }

    #[test]
    fn encoded_frame_pump_acknowledges_stream_past_receipt_window_while_decode_runs() {
        let _serial = crate::engine::lock_engine_tests();
        let key = [0x42; 32];
        let (owner, runtime, mut host_video, mut encryptor, keepalive) =
            setup_receipted_encoded_session("ios-encoded-receipts", key);

        let (tx, rx) = mpsc::channel();
        owner
            .start_encoded_frame_pump(Box::new(SlowCallback {
                delivered: tx,
                delay: Duration::from_millis(15),
            }))
            .unwrap();

        runtime.block_on(async {
            for index in 1u64..16 {
                host_video
                    .ready_for_packet()
                    .await
                    .expect("viewer must keep acknowledging video receipts past the window");
                let mut packet = VideoPacket {
                    timestamp_us: (index + 1) * 16_667,
                    width: 64,
                    height: 64,
                    keyframe: false,
                    encrypted: false,
                    payload: vec![0xAA; 256],
                };
                encrypt_video_packet(&mut encryptor, &mut packet, &[]).unwrap();
                assert!(host_video.send_packet(&packet).await.unwrap());
            }
        });

        let (first_ts, first_keyframe) = rx
            .recv_timeout(Duration::from_secs(2))
            .expect("first keyframe must be delivered to foreign callback");
        assert_eq!(first_ts, 16_667);
        assert!(first_keyframe);

        keepalive.abort();
        owner.disconnect().unwrap();
    }

    #[test]
    fn encoded_frame_pump_panic_retires_transport_instead_of_stalling_receipts() {
        let _serial = crate::engine::lock_engine_tests();
        let key = [0x55; 32];
        let (owner, runtime, mut host_video, mut encryptor, keepalive) =
            setup_receipted_encoded_session("ios-encoded-panic", key);

        owner
            .start_encoded_frame_pump(Box::new(PanicOnKeyframeCallback))
            .unwrap();

        let host_result: lumina_core::error::Result<()> = runtime.block_on(async {
            for index in 1u64..12 {
                host_video.ready_for_packet().await?;
                let mut packet = VideoPacket {
                    timestamp_us: (index + 1) * 16_667,
                    width: 64,
                    height: 64,
                    keyframe: false,
                    encrypted: false,
                    payload: vec![0xBB; 128],
                };
                encrypt_video_packet(&mut encryptor, &mut packet, &[]).unwrap();
                host_video.send_packet(&packet).await?;
                tokio::time::sleep(Duration::from_millis(20)).await;
            }
            Ok(())
        });

        let error = host_result
            .expect_err("panicking callback must close transport quickly")
            .to_string();
        assert!(
            !error.contains("viewer stopped reading video"),
            "host should observe closed connection instead of 5s receipt timeout: {error}"
        );
        assert!(!owner.is_connected());

        keepalive.abort();
        owner.disconnect().unwrap();
    }
}
