//! Encoded video packet receive/delivery pump (used by hardware mobile decoders).

use std::sync::Arc;

use lumina_crypto::Decryptor;
use lumina_transport::StreamMetricsSampler;
use lumina_transport::quic::VideoStream;
use parking_lot::Mutex;

use super::spawn_quic_video_receiver;
use crate::engine::{ENGINE, SessionLease};
use crate::errors::LuminaFfiError;
use crate::transport_registry::{NativeTransportKind, TransportLease};
use crate::types::{EncodedPacketCallback, LuminaEncodedPacket, MetricsCallback};

fn spawn_packet_pump<F>(
    stream: VideoStream,
    transport: TransportLease,
    metrics_callback: Option<Arc<dyn MetricsCallback>>,
    decryptor: Option<Arc<Mutex<Decryptor>>>,
    on_packet: F,
) where
    F: Fn(LuminaEncodedPacket) + Send + 'static,
{
    let trace_owner = stream.trace_owner();
    let queue = Arc::new(lumina_transport::latest::EncodedQueue::default());
    let recovery = crate::reference_chain::ChainRecovery::new(transport.clone(), trace_owner);

    spawn_quic_video_receiver(
        "encoded-receive",
        stream,
        transport.clone(),
        decryptor,
        Arc::clone(&queue),
        recovery,
        trace_owner,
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
