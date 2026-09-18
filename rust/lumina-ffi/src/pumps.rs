//! Viewer frame / encoded-packet / metrics / control receive pumps.

use std::sync::Arc;
use std::thread;
use std::time::Duration;

use lumina_core::control::{
    MSG_AUDIO_FRAME, MSG_CHAT, MSG_CLIPBOARD, MSG_COLLAB_CURSOR, MSG_COLLAB_PARTICIPANT,
    MSG_COMPANION_RESPONSE, MSG_DIR_LIST, MSG_DISPLAY_LIST, MSG_FILE_ACK, MSG_FILE_CHUNK,
    MSG_FILE_START, MSG_INPUT, MSG_SWITCH_SIDES, MSG_VIEWER_VIDEO,
};
use lumina_core::file_transfer::{
    finish_transfer, register_incoming_transfer, transfer_total_bytes, write_incoming_chunk,
};
use lumina_crypto::Decryptor;
#[cfg(feature = "software-decode")]
use lumina_decode::VideoDecoder;
use lumina_transport::quic::VideoStream;
use parking_lot::Mutex;

use crate::control_api::dispatch_clipboard_payload;
use crate::engine::{to_lumina_display, ENGINE};
use crate::transport_registry::{NativeTransportKind, TransportLease};
use crate::types::{
    AudioCallback, ChatCallback, ClipboardCallback, CollabCallback, EncodedPacketCallback,
    FileTransferCallback, FrameCallback, LuminaEncodedPacket, MetricsCallback,
};

pub(crate) fn spawn_quic_rtt_poller(alive: Arc<std::sync::atomic::AtomicBool>) {
    // Only one poller at a time; the previous one reset the flag when it exited
    // (it terminates as soon as `connected` becomes false), so reconnects no
    // longer leak a permanent thread each.
    if alive.swap(true, std::sync::atomic::Ordering::SeqCst) {
        return;
    }
    thread::spawn(move || {
        loop {
            thread::sleep(Duration::from_secs(2));
            let stop = {
                let mut state = ENGINE.lock();
                if !state.connected {
                    true
                } else {
                    let rtt_ms = state
                        .quic_connection
                        .as_ref()
                        .map(lumina_transport::quic::QuicConnection::rtt_ms)
                        .unwrap_or(0.0);
                    if rtt_ms > 0.0 {
                        state.latency_ms = rtt_ms;
                    }
                    false
                }
            };
            if stop {
                break;
            }
        }
        alive.store(false, std::sync::atomic::Ordering::SeqCst);
    });
}

fn spawn_packet_pump<F>(
    stream: VideoStream,
    transport: TransportLease,
    latency_ms: f64,
    metrics_callback: Option<Arc<dyn MetricsCallback>>,
    decryptor: Option<Arc<Mutex<Decryptor>>>,
    on_packet: F,
) where
    F: Fn(LuminaEncodedPacket) + Send + 'static,
{
    use lumina_transport::StreamMetricsSampler;

    // Encoded access units are reference chained. A latest-value slot is safe
    // for decoded presentation frames, but dropping an interframe here leaves
    // the downstream decoder without a reference. Keep a bounded FIFO instead;
    // backpressure the network reader when the callback is slower than decode.
    let (packet_tx, mut packet_rx) =
        tokio::sync::mpsc::channel(lumina_transport::latest::ENCODED_QUEUE_CAPACITY);
    let receive_transport = transport.clone();

    thread::spawn(move || {
        let Ok(runtime) = tokio::runtime::Runtime::new() else {
            tracing::error!("failed to create viewer runtime for encoded frame pump");
            return;
        };
        let mut stream = stream;
        let decryptor = decryptor.clone();
        runtime.block_on(async move {
            let mut needs_keyframe = true;
            loop {
                let mut packet = match stream.recv_packet().await {
                    Ok(packet) => packet,
                    Err(_) => break,
                };
                if !crate::engine::transport_is_current(&receive_transport) {
                    break;
                }
                if let Some(decryptor) = decryptor.as_ref() {
                    if !crate::viewer_pump::maybe_decrypt_packet(&mut packet, decryptor) {
                        needs_keyframe = true;
                        continue;
                    }
                } else if packet.encrypted {
                    needs_keyframe = true;
                    continue;
                }
                if !lumina_transport::latest::accept_encoded_frame(
                    &mut needs_keyframe,
                    packet.keyframe,
                ) {
                    continue;
                }
                if packet_tx.send(packet).await.is_err() {
                    break;
                }
            }
        });
    });

    thread::spawn(move || {
        let mut sampler = StreamMetricsSampler::new(latency_ms);
        let mut last_timestamp = None;

        while let Some(packet) = packet_rx.blocking_recv() {
            if !crate::engine::transport_is_current(&transport) {
                break;
            }
            sampler.record_queue_depth(
                packet_rx.len(),
                lumina_transport::latest::ENCODED_QUEUE_CAPACITY,
            );
            if last_timestamp.is_some_and(|last| packet.timestamp_us <= last) {
                continue;
            }
            last_timestamp = Some(packet.timestamp_us);
            sampler.set_latency_ms(ENGINE.lock().latency_ms);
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

    let (source, callback, metrics_callback, latency_ms) = {
        let mut state = ENGINE.lock();
        if !state.connected {
            return;
        }
        let source = if state.moq_active {
            let Some(packet_rx) = state.moq_packet_rx.clone() else {
                return;
            };
            let Some(transport) = state.transport_lease(NativeTransportKind::Moq) else {
                return;
            };
            PumpSource::Moq {
                packet_rx,
                transport,
                decryptor: state.decryptor.clone(),
            }
        } else {
            let Some(stream) = state.video_stream.take() else {
                return;
            };
            let Some(transport) = state.transport_lease(NativeTransportKind::Quic) else {
                return;
            };
            PumpSource::Quic {
                stream,
                decryptor: state.decryptor.clone(),
                transport,
            }
        };
        let callback: Arc<dyn EncodedPacketCallback> = Arc::from(callback);
        let metrics_callback = state.metrics_callback.clone();
        let latency_ms = state.latency_ms;
        (source, callback, metrics_callback, latency_ms)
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
                latency_ms,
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
                latency_ms,
                metrics_callback,
                decryptor,
                move |packet| {
                    callback.on_packet(packet);
                },
            );
        }
    }
}

#[uniffi::export]
pub fn start_frame_pump(callback: Box<dyn FrameCallback>) {
    let mut state = ENGINE.lock();
    let transport_kind = if state.moq_active {
        NativeTransportKind::Moq
    } else {
        NativeTransportKind::Quic
    };
    let Some(transport) = state.transport_lease(transport_kind) else {
        return;
    };
    state.frame_callback = Some(Arc::from(callback));

    if !state.connected {
        return;
    }
    if state.moq_active {
        let Some(packet_rx) = state.moq_packet_rx.clone() else {
            return;
        };
        let Some(callback) = state.frame_callback.clone() else {
            return;
        };
        let metrics_callback = state.metrics_callback.clone();
        let latency_ms = state.latency_ms;
        crate::moq_transport::spawn_moq_frame_pump(
            packet_rx,
            transport,
            state.decryptor.clone(),
            state.negotiated_caps.video_codec,
            callback,
            metrics_callback,
            latency_ms,
        );
        return;
    }
    let Some(stream) = state.video_stream.take() else {
        return;
    };
    let Some(callback) = state.frame_callback.clone() else {
        tracing::warn!("start_frame_pump invoked without a registered callback");
        return;
    };
    let metrics_callback = state.metrics_callback.clone();
    let latency_ms = state.latency_ms;
    let decryptor = state.decryptor.clone();

    #[cfg(not(feature = "software-decode"))]
    {
        let _ = (
            stream,
            transport,
            callback,
            metrics_callback,
            latency_ms,
            decryptor,
        );
        tracing::warn!(
            "start_frame_pump requires software-decode feature; use start_encoded_frame_pump"
        );
        return;
    }

    #[cfg(feature = "software-decode")]
    thread::spawn(move || {
        let Ok(runtime) = tokio::runtime::Runtime::new() else {
            tracing::error!("failed to create viewer runtime for software decode pump");
            return;
        };
        let mut stream = stream;
        let negotiated_codec = ENGINE.lock().negotiated_caps.video_codec;
        let Ok(mut decoder) = VideoDecoder::try_new(negotiated_codec) else {
            tracing::error!("failed to create software {:?} decoder", negotiated_codec);
            return;
        };
        let mut pump_state = crate::viewer_pump::DecodePumpState::for_session(transport.session());

        runtime.block_on(async move {
            loop {
                if !crate::engine::transport_is_current(&transport) {
                    break;
                }
                let mut packet = match stream.recv_packet().await {
                    Ok(packet) => packet,
                    Err(_) => break,
                };
                if !crate::engine::transport_is_current(&transport) {
                    break;
                }
                crate::viewer_pump::process_video_packet(
                    &mut packet,
                    decryptor.as_deref(),
                    &mut decoder,
                    &callback,
                    metrics_callback.as_ref(),
                    &mut pump_state,
                    latency_ms,
                );
            }
        });
    });
}

#[uniffi::export]
pub fn start_metrics_pump(callback: Box<dyn MetricsCallback>) {
    let mut state = ENGINE.lock();
    state.metrics_callback = Some(Arc::from(callback));
}

#[uniffi::export]
pub fn start_control_pump(
    clipboard_callback: Box<dyn ClipboardCallback>,
    file_callback: Box<dyn FileTransferCallback>,
    collab_callback: Box<dyn CollabCallback>,
    audio_callback: Box<dyn AudioCallback>,
    chat_callback: Box<dyn ChatCallback>,
) {
    let mut state = ENGINE.lock();
    let transport_kind = if state.moq_active {
        NativeTransportKind::Moq
    } else {
        NativeTransportKind::Quic
    };
    let Some(transport) = state.transport_lease(transport_kind) else {
        return;
    };
    let control_generation = state.control_generation;
    state.clipboard_callback = Some(Arc::from(clipboard_callback));
    state.file_callback = Some(Arc::from(file_callback));
    state.collab_callback = Some(Arc::from(collab_callback));
    state.audio_callback = Some(Arc::from(audio_callback));
    state.chat_callback = Some(Arc::from(chat_callback));

    let Some(mut control) = state.control_receiver.take() else {
        return;
    };
    let clipboard = state.clipboard_callback.clone();
    let file = state.file_callback.clone();
    let collab = state.collab_callback.clone();
    let audio = state.audio_callback.clone();
    let chat = state.chat_callback.clone();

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
                        crate::companion_api::clear_pending_companion_for_generation(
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
                            crate::companion_api::complete_companion_response(response);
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
                                .upload_totals
                                .get(&ack.transfer_id)
                                .copied()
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
                            let mut state = ENGINE.lock();
                            state.displays = displays.iter().map(to_lumina_display).collect();
                            if let Some(response) = state.pending_display_response.take() {
                                let _ = response.send(displays);
                            }
                        }
                    }
                    MSG_DIR_LIST => {
                        if let Ok(listing) = message.parse_dir_list() {
                            if let Some(response) =
                                ENGINE.lock().pending_directory_response.take()
                            {
                                let _ = response.send(listing);
                            }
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
                        if ENGINE.lock().audio_enabled {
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
                    MSG_VIEWER_VIDEO => {}
                    MSG_SWITCH_SIDES => {
                        // Reverse control: flip this viewer's input-direction flag.
                        let mut state = ENGINE.lock();
                        state.switched_sides = !state.switched_sides;
                        tracing::info!(
                            "viewer switch-sides: input reversed ({}active)",
                            if state.switched_sides { "" } else { "in" }
                        );
                    }
                    MSG_INPUT => {
                        // Only apply remote input locally when reverse control is active.
                        if ENGINE.lock().switched_sides {
                            match message.parse_input_json() {
                                Ok(json) => crate::host::host_forward_input(json),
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
}
