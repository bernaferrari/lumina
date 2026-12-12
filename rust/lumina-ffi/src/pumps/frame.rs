//! Decoded video frame pump (software / desktop decode path).

use std::sync::Arc;

use lumina_crypto::Decryptor;
#[cfg(feature = "software-decode")]
use lumina_decode::VideoDecoder;
use lumina_transport::quic::VideoStream;
use parking_lot::Mutex;

#[cfg(feature = "software-decode")]
use super::spawn_quic_video_receiver;
use crate::engine::{ENGINE, SessionLease};
use crate::errors::LuminaFfiError;
use crate::transport_registry::{NativeTransportKind, TransportLease};
use crate::types::FrameCallback;
#[cfg(feature = "software-decode")]
use crate::types::MetricsCallback;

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
        let recovery = crate::reference_chain::ChainRecovery::new(transport.clone(), trace_owner);
        spawn_quic_video_receiver(
            "video-receive",
            stream,
            transport.clone(),
            decryptor,
            Arc::clone(&queue),
            Arc::clone(&recovery),
            trace_owner,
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
