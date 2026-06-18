use lumina_core::protocol::VideoPacket;
use lumina_crypto::{decrypt_video_payload, Decryptor};

#[cfg(feature = "software-decode")]
use std::sync::Arc;
#[cfg(feature = "software-decode")]
use std::time::Instant;

#[cfg(feature = "software-decode")]
use lumina_decode::VideoDecoder;

#[cfg(feature = "software-decode")]
use crate::{FrameCallback, LuminaStreamMetrics, LuminaVideoFrame, MetricsCallback};

pub(crate) fn maybe_decrypt_packet(packet: &mut VideoPacket, decryptor: &Decryptor) -> bool {
    if !packet.encrypted {
        return true;
    }
    match decrypt_video_payload(decryptor, &packet.payload) {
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
    pub started: Instant,
    pub frames: u64,
    pub bytes: u64,
}

#[cfg(feature = "software-decode")]
impl DecodePumpState {
    pub fn new() -> Self {
        Self {
            started: Instant::now(),
            frames: 0,
            bytes: 0,
        }
    }
}

#[cfg(feature = "software-decode")]
pub(crate) fn process_video_packet(
    packet: &mut VideoPacket,
    decryptor: Option<&Decryptor>,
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

    state.bytes = state
        .bytes
        .saturating_add(u64::try_from(packet.payload.len()).unwrap_or(u64::MAX));

    let Ok(Some(decoded)) = decoder.decode(&packet.payload, packet.timestamp_us) else {
        return;
    };

    let Some(stride) = decoded.width.checked_mul(4) else {
        tracing::warn!("decoded frame stride overflow for {}x{}", decoded.width, decoded.height);
        return;
    };

    state.frames += 1;
    frame_callback.on_frame(LuminaVideoFrame {
        width: decoded.width,
        height: decoded.height,
        timestamp_us: decoded.timestamp_us,
        data: decoded.rgba,
        stride,
    });

    if !state.frames.is_multiple_of(15) {
        return;
    }
    let Some(metrics_callback) = metrics_callback else {
        return;
    };
    let elapsed_secs = state.started.elapsed().as_secs_f64().max(0.001);
    metrics_callback.on_metrics(LuminaStreamMetrics {
        latency_ms,
        fps: state.frames as f64 / elapsed_secs,
        bitrate_kbps: (state.bytes as f64 * 8.0) / elapsed_secs / 1000.0,
        packet_loss: 0.0,
        jitter_ms: 1.0,
    });
}