//! Viewer frame / encoded-packet / metrics / control receive pumps.

use std::sync::Arc;
use std::thread;
use std::time::Duration;

use lumina_core::control::{
    MSG_AUDIO_FRAME, MSG_CHAT, MSG_CLIPBOARD, MSG_COLLAB_CURSOR, MSG_COLLAB_PARTICIPANT,
    MSG_COMPANION_RESPONSE, MSG_DESKTOP_IDLE, MSG_DIR_LIST, MSG_DISPLAY_LIST, MSG_FILE_ACK,
    MSG_FILE_CHUNK, MSG_FILE_START, MSG_INPUT, MSG_SWITCH_SIDES, MSG_VIEWER_VIDEO,
};
use lumina_core::file_transfer::{
    finish_transfer, register_incoming_transfer, transfer_total_bytes, write_incoming_chunk,
};
use lumina_crypto::Decryptor;
#[cfg(feature = "software-decode")]
use lumina_decode::VideoDecoder;
use lumina_transport::quic::{VideoEvent, VideoStream};
use parking_lot::Mutex;

use crate::control_api::dispatch_clipboard_payload;
use crate::engine::{to_lumina_display, SessionLease, ENGINE};
use crate::errors::LuminaFfiError;
use crate::transport_registry::{NativeTransportKind, TransportLease};
use crate::types::{
    AudioCallback, ChatCallback, ClipboardCallback, CollabCallback, EncodedPacketCallback,
    FileTransferCallback, FrameCallback, LuminaEncodedPacket, MetricsCallback,
};

/// Recovery never blocks the video reader and retains the current session lease.
fn request_video_recovery(
    transport: &TransportLease,
    last: &mut Option<std::time::Instant>,
    trace_owner: u64,
) {
    let trace = lumina_core::stage_trace::Span::start(
        lumina_core::stage_trace::Stage::RecoveryEnqueue,
        trace_owner,
        0,
    );
    if last.is_some_and(|time| time.elapsed() < Duration::from_millis(500)) {
        trace.finish(lumina_core::stage_trace::Outcome::Rejected, [1, 0, 0, 0]);
        return;
    }
    *last = Some(std::time::Instant::now());
    let session = transport.session();
    let sender = ENGINE
        .lock()
        .with_session(&session, |state| state.control_stream.clone())
        .flatten();
    if let Some(sender) = sender {
        trace.finish(lumina_core::stage_trace::Outcome::Success, [0; 4]);
        tokio::spawn(async move {
            let _ = tokio::time::timeout(Duration::from_millis(400), async {
                let mut sender = sender.lock().await;
                if session.is_active() {
                    sender
                        .send_message(&lumina_core::control::ControlMessage {
                            kind: lumina_core::control::MSG_REQUEST_KEYFRAME,
                            payload: Vec::new(),
                        })
                        .await
                } else {
                    Ok(())
                }
            })
            .await;
        });
    } else {
        trace.finish(lumina_core::stage_trace::Outcome::Rejected, [2, 0, 0, 0]);
    }
}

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

    thread::spawn(move || {
        let Ok(runtime) = tokio::runtime::Runtime::new() else {
            receive_queue.close();
            tracing::error!("failed to create viewer runtime for encoded frame pump");
            return;
        };
        let mut stream = stream;
        runtime.block_on(async move {
            let mut last_recovery_request = None;
            loop {
                let mut packet = match stream.recv_event().await {
                    Ok(VideoEvent::Packet(packet)) => packet,
                    Ok(VideoEvent::Discontinuity) => {
                        receive_queue.invalidate();
                        request_video_recovery(
                            &receive_transport,
                            &mut last_recovery_request,
                            trace_owner,
                        );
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
                if !(authenticated && receive_queue.push_traced(packet, keyframe, trace_owner, pts))
                {
                    request_video_recovery(
                        &receive_transport,
                        &mut last_recovery_request,
                        trace_owner,
                    );
                }
            }
            receive_queue.close();
        });
    });

    thread::spawn(move || {
        let mut sampler = StreamMetricsSampler::new(0.0);
        let mut last_timestamp = None;

        while let Some((packet, depth)) = queue.wait_take() {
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

#[uniffi::export]
pub fn start_encoded_frame_pump(callback: Box<dyn EncodedPacketCallback>) {
    let Some(session) = ENGINE.lock().current_session() else {
        return;
    };
    let _ = start_encoded_frame_pump_for(session, callback);
}

pub(crate) fn start_encoded_frame_pump_for(
    session: SessionLease,
    callback: Box<dyn EncodedPacketCallback>,
) -> Result<(), LuminaFfiError> {
    enum PumpSource {
        Moq {
            packet_rx: Arc<Mutex<tokio::sync::mpsc::Receiver<lumina_core::protocol::VideoPacket>>>,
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

#[uniffi::export]
pub fn start_frame_pump(callback: Box<dyn FrameCallback>) {
    let Some(session) = ENGINE.lock().current_session() else {
        return;
    };
    let _ = start_frame_pump_for(session, callback);
}

pub(crate) fn start_frame_pump_for(
    session: SessionLease,
    callback: Box<dyn FrameCallback>,
) -> Result<(), LuminaFfiError> {
    enum PumpSource {
        Moq {
            packet_rx: Arc<Mutex<tokio::sync::mpsc::Receiver<lumina_core::protocol::VideoPacket>>>,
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
        thread::spawn(move || {
            let Ok(runtime) = tokio::runtime::Runtime::new() else {
                receive_queue.close();
                tracing::error!("failed to create viewer runtime for video receive pump");
                return;
            };
            let mut stream = stream;
            runtime.block_on(async {
                let mut last_recovery_request = None;
                loop {
                    if !crate::engine::transport_is_current(&receive_transport) {
                        break;
                    }
                    let mut packet = match stream.recv_event().await {
                        Ok(VideoEvent::Packet(packet)) => packet,
                        Ok(VideoEvent::Discontinuity) => {
                            receive_queue.invalidate();
                            request_video_recovery(
                                &receive_transport,
                                &mut last_recovery_request,
                                trace_owner,
                            );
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
                        request_video_recovery(
                            &receive_transport,
                            &mut last_recovery_request,
                            trace_owner,
                        );
                    }
                }
            });
            receive_queue.close();
        });
        thread::spawn(move || {
            let Ok(mut decoder) = VideoDecoder::try_new(negotiated_codec) else {
                tracing::error!("failed to create software {:?} decoder", negotiated_codec);
                return;
            };
            let mut pump_state =
                crate::viewer_pump::DecodePumpState::for_session(transport.session());
            pump_state.trace_owner = trace_owner;
            while let Some((mut packet, depth)) = queue.wait_take() {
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
                crate::viewer_pump::process_video_packet(
                    &mut packet,
                    None,
                    &mut decoder,
                    &callback,
                    metrics_callback.as_ref(),
                    &mut pump_state,
                    None,
                );
            }
        });
    }
    Ok(())
}

#[uniffi::export]
pub fn start_metrics_pump(callback: Box<dyn MetricsCallback>) {
    let Some(session) = ENGINE.lock().current_session() else {
        return;
    };
    let _ = start_metrics_pump_for(session, callback);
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

#[uniffi::export]
pub fn start_control_pump(
    clipboard_callback: Box<dyn ClipboardCallback>,
    file_callback: Box<dyn FileTransferCallback>,
    collab_callback: Box<dyn CollabCallback>,
    audio_callback: Box<dyn AudioCallback>,
    chat_callback: Box<dyn ChatCallback>,
) {
    let Some(session) = ENGINE.lock().current_session() else {
        return;
    };
    let _ = start_control_pump_for(
        session,
        clipboard_callback,
        file_callback,
        collab_callback,
        audio_callback,
        chat_callback,
    );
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
    let pump_session = session.clone();

    thread::spawn(move || {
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
                        if let Ok(start) = message.parse_file_start() {
                            if let Err(error) = register_incoming_transfer(&start) {
                                tracing::warn!("viewer failed to register download: {error}");
                            } else if let Some(callback) = file.clone() {
                                callback.on_progress(start.transfer_id, 0, start.total_bytes);
                            }
                        }
                    }
                    MSG_FILE_ACK => {
                        if let (Some(callback), Ok(ack)) = (file.clone(), message.parse_file_ack())
                        {
                            let total = ENGINE
                                .lock()
                                .with_session(&pump_session, |state| {
                                    state.upload_totals.get(&ack.transfer_id).copied()
                                })
                                .flatten()
                                .unwrap_or(ack.bytes_received);
                            callback.on_progress(
                                ack.transfer_id,
                                ack.bytes_received,
                                total,
                            );
                        }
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
                    MSG_DIR_LIST => {
                        if let Ok(listing) = message.parse_dir_list() {
                            let _ = ENGINE.lock().with_session_mut(&pump_session, |state| {
                                if let Some(response) = state.pending_directory_response.take() {
                                    let _ = response.send(listing);
                                }
                            });
                        }
                    }
                    MSG_FILE_CHUNK => {
                        if let Ok((transfer_id, offset, eof, data)) = message.parse_file_chunk() {
                            match write_incoming_chunk(&transfer_id, offset, &data) {
                                Ok(received) => {
                                    if let Some(callback) = file.clone() {
                                        let total = transfer_total_bytes(&transfer_id)
                                            .unwrap_or(received);
                                        callback.on_progress(transfer_id.clone(), received, total);
                                    }
                                    if eof {
                                        if let Some(path) = finish_transfer(&transfer_id) {
                                            tracing::info!(
                                                "viewer received file {transfer_id} -> {}",
                                                path.display()
                                            );
                                        }
                                    }
                                }
                                Err(error) => {
                                    tracing::warn!(
                                        "viewer failed to write file chunk for {transfer_id}: {error}"
                                    );
                                }
                            }
                        }
                    }
                    lumina_core::control::MSG_REMOTE_CURSOR => {
                        let callback = ENGINE.lock().with_session(&pump_session, |state| {
                            if state.cursor_negotiated { state.cursor_callback.clone() } else { None }
                        }).flatten();
                        if let Some(callback) = callback {
                            match lumina_core::remote_cursor::RemoteCursorUpdate::parse(&message) {
                                Ok(update) => callback.on_remote_cursor(update.into()),
                                Err(error) => tracing::warn!("rejected cursor metadata: {error}"),
                            }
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
                        if audio_enabled {
                            if let (Some(callback), Ok(payload)) =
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
        });
    });
    Ok(())
}

#[uniffi::export]
pub fn start_cursor_pump(callback: Box<dyn crate::types::CursorCallback>) {
    let mut registry = ENGINE.lock();
    registry.cursor_callback = Some(Arc::from(callback));
}
