use lumina_core::protocol::VideoPacket;
use lumina_crypto::{Decryptor, decrypt_video_payload};
use parking_lot::Mutex;

#[cfg(feature = "software-decode")]
use std::sync::Arc;
#[cfg(feature = "software-decode")]
use lumina_decode::VideoDecoder;

#[cfg(feature = "software-decode")]
use lumina_transport::StreamMetricsSampler;

#[cfg(feature = "software-decode")]
use crate::{FrameCallback, LuminaStreamMetrics, LuminaVideoFrame, MetricsCallback};

pub(crate) fn maybe_decrypt_packet(packet: &mut VideoPacket, decryptor: &Mutex<Decryptor>) -> bool {
    if !packet.encrypted {
        return true;
    }
    match decrypt_video_payload(&mut decryptor.lock(), &packet.payload) {
        Ok(plaintext) => {
            packet.payload = plaintext;
            packet.encrypted = false;
            true
        }
        Err(_) => false,
    }
}

#[cfg(feature = "software-decode")]
pub(crate) struct DecodePumpState {
    pub sampler: StreamMetricsSampler,
}

#[cfg(feature = "software-decode")]
impl DecodePumpState {
    pub fn new() -> Self {
        Self {
            sampler: StreamMetricsSampler::new(0.0),
        }
    }
}

#[cfg(feature = "software-decode")]
pub(crate) fn process_video_packet(
    packet: &mut VideoPacket,
    decryptor: Option<&Mutex<Decryptor>>,
    decoder: &mut VideoDecoder,
    frame_callback: &Arc<dyn FrameCallback>,
    metrics_callback: Option<&Arc<dyn MetricsCallback>>,
    state: &mut DecodePumpState,
    latency_ms: f64,
) {
    if let Some(decryptor) = decryptor {
        if !maybe_decrypt_packet(packet, decryptor) {
            tracing::debug!("skipping encrypted frame: decrypt failed");
            return;
        }
    } else if packet.encrypted {
        tracing::debug!("skipping encrypted frame: no session decryptor");
        return;
    }

    let Ok(Some(decoded)) = decoder.decode(
        &packet.payload,
        packet.timestamp_us,
        packet.width,
        packet.height,
        packet.keyframe,
    ) else {
        return;
    };

    let Some(stride) = decoded.width.checked_mul(4) else {
        tracing::warn!("decoded frame stride overflow for {}x{}", decoded.width, decoded.height);
        return;
    };

    state.sampler.set_latency_ms(latency_ms);
    state
        .sampler
        .record_frame(packet.timestamp_us, packet.payload.len());
    let frame = LuminaVideoFrame {
        width: decoded.width,
        height: decoded.height,
        timestamp_us: decoded.timestamp_us,
        data: decoded.rgba,
        stride,
    };
    // Keep the most recent decoded frame for `capture_screenshot`.
    crate::ENGINE.lock().last_frame = Some(frame.clone());
    frame_callback.on_frame(frame);

    let Some(metrics_callback) = metrics_callback else {
        return;
    };
    let Some(snapshot) = state.sampler.maybe_snapshot(15) else {
        return;
    };
    metrics_callback.on_metrics(LuminaStreamMetrics {
        latency_ms: snapshot.latency_ms,
        fps: snapshot.fps,
        bitrate_kbps: snapshot.bitrate_kbps,
        packet_loss: snapshot.packet_loss,
        jitter_ms: snapshot.jitter_ms,
    });
}