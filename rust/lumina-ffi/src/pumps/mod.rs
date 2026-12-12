//! Viewer frame, encoded-packet, metrics and control receive pumps.

mod control;
mod encoded;
mod frame;

#[cfg(test)]
mod encoded_pump_tests;
#[cfg(all(test, feature = "software-decode"))]
mod recovery_tests;

use std::sync::Arc;

use lumina_crypto::Decryptor;
use lumina_transport::quic::{VideoEvent, VideoStream};
use parking_lot::Mutex;

use crate::engine::{ENGINE, SessionLease};
use crate::errors::LuminaFfiError;
use crate::transport_registry::TransportLease;
use crate::types::MetricsCallback;

pub(crate) use control::start_control_pump_for;
pub(crate) use encoded::start_encoded_frame_pump_for;
pub(crate) use frame::start_frame_pump_for;
#[cfg(feature = "software-decode")]
pub(crate) use frame::{DecodePacketContext, decode_owned_video_packet};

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

/// Shared QUIC video receive + decrypt + queue-admission worker used by both
/// the encoded-packet pump (mobile hardware decode) and the software frame pump.
pub(super) fn spawn_quic_video_receiver(
    pump_name: &'static str,
    stream: VideoStream,
    transport: TransportLease,
    decryptor: Option<Arc<Mutex<Decryptor>>>,
    queue: Arc<lumina_transport::latest::EncodedQueue<lumina_core::protocol::VideoPacket>>,
    recovery: Arc<crate::reference_chain::ChainRecovery>,
    trace_owner: u64,
) {
    crate::pump_guard::spawn_pump(pump_name, Some(transport.clone()), move || {
        let Ok(runtime) = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
        else {
            queue.close();
            tracing::error!("failed to create viewer runtime for {pump_name} pump");
            return;
        };
        let mut stream = stream;
        runtime.block_on(async move {
            loop {
                if !crate::engine::transport_is_current(&transport) {
                    break;
                }
                let mut packet = match stream.recv_event().await {
                    Ok(VideoEvent::Packet(packet)) => packet,
                    Ok(VideoEvent::Discontinuity) => {
                        queue.invalidate();
                        recovery.broken(queue.epoch());
                        continue;
                    }
                    Err(error) => {
                        tracing::warn!("{pump_name} stream receive ended: {error}");
                        break;
                    }
                };
                if !crate::engine::transport_is_current(&transport) {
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
                    queue.invalidate();
                }
                let keyframe = packet.keyframe;
                let pts = packet.timestamp_us;
                if !(authenticated && queue.push_traced(packet, keyframe, trace_owner, pts)) {
                    recovery.broken(queue.epoch());
                }
            }
            queue.close();
        });
    });
}
