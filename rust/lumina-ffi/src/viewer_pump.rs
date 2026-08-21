use lumina_core::protocol::VideoPacket;
use lumina_crypto::{decrypt_video_payload, Decryptor};
use parking_lot::Mutex;

#[cfg(feature = "software-decode")]
use lumina_decode::VideoDecoder;
#[cfg(feature = "software-decode")]
use std::sync::Arc;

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
    /// Timestamp (µs) of the last frame stored for `capture_screenshot`.
    /// Throttled so we do not memcpy a full RGBA plane on every decoded frame.
    last_screenshot_store_us: u64,
}

/// Minimum interval between screenshot-cache updates (~2 Hz). Screenshots may
/// be up to this stale; decode no longer pays ~8 MiB clone × 60 fps.
#[cfg(feature = "software-decode")]
const SCREENSHOT_CACHE_MIN_INTERVAL_US: u64 = 500_000;

#[cfg(feature = "software-decode")]
impl DecodePumpState {
    pub fn new() -> Self {
        Self {
            sampler: StreamMetricsSampler::new(0.0),
            last_screenshot_store_us: 0,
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

    let decode_started = std::time::Instant::now();
    let transport_us = (latency_ms * 1000.0).max(0.0) as u64;
    let now_us = unix_now_us();

    if lumina_decode::present::is_active() {
        if let Ok(Some(decoded)) = decoder.decode_zero_copy(
            &packet.payload,
            packet.timestamp_us,
            packet.width,
            packet.height,
            packet.keyframe,
        ) {
            let decode_us = decode_started.elapsed().as_micros() as u64;
            let present_started = std::time::Instant::now();
            let width = decoded.width;
            let height = decoded.height;
            let timestamp_us = decoded.timestamp_us;
            let pixel_buffer = decoded.take_pixel_buffer_ptr();
            let presented = lumina_decode::present::enqueue(
                pixel_buffer,
                i64::try_from(timestamp_us).unwrap_or(i64::MAX),
            );
            lumina_decode::release_pixel_buffer(pixel_buffer);
            let present_us = present_started.elapsed().as_micros() as u64;
            if presented {
                record_pipeline_sample(
                    packet.timestamp_us,
                    now_us,
                    decode_us,
                    present_us,
                    transport_us,
                );
                emit_gpu_frame(
                    width,
                    height,
                    timestamp_us,
                    packet.payload.len(),
                    latency_ms,
                    frame_callback,
                    state,
                );
                emit_metrics(metrics_callback, state);
                return;
            }
        }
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
    let decode_us = decode_started.elapsed().as_micros() as u64;

    let Some(stride) = decoded.width.checked_mul(4) else {
        tracing::warn!(
            "decoded frame stride overflow for {}x{}",
            decoded.width,
            decoded.height
        );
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
    // Cache at most ~2 Hz for screenshots. Store Arc so capture_screenshot can
    // clone the handle without a second full RGBA memcpy of the cached frame.
    if frame
        .timestamp_us
        .saturating_sub(state.last_screenshot_store_us)
        >= SCREENSHOT_CACHE_MIN_INTERVAL_US
        || state.last_screenshot_store_us == 0
    {
        crate::ENGINE.lock().last_frame = Some(std::sync::Arc::new(frame.clone()));
        state.last_screenshot_store_us = frame.timestamp_us;
    }
    let present_us = 0;
    record_pipeline_sample(
        packet.timestamp_us,
        now_us,
        decode_us,
        present_us,
        transport_us,
    );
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

#[cfg(feature = "software-decode")]
fn emit_gpu_frame(
    width: u32,
    height: u32,
    timestamp_us: u64,
    payload_len: usize,
    latency_ms: f64,
    frame_callback: &Arc<dyn FrameCallback>,
    state: &mut DecodePumpState,
) {
    state.sampler.set_latency_ms(latency_ms);
    state.sampler.record_frame(timestamp_us, payload_len);
    let frame = LuminaVideoFrame {
        width,
        height,
        timestamp_us,
        data: Vec::new(),
        stride: 0,
    };
    if timestamp_us.saturating_sub(state.last_screenshot_store_us)
        >= SCREENSHOT_CACHE_MIN_INTERVAL_US
        || state.last_screenshot_store_us == 0
    {
        crate::ENGINE.lock().last_frame = Some(std::sync::Arc::new(frame.clone()));
        state.last_screenshot_store_us = timestamp_us;
    }
    frame_callback.on_frame(frame);
}

#[cfg(feature = "software-decode")]
fn emit_metrics(metrics_callback: Option<&Arc<dyn MetricsCallback>>, state: &mut DecodePumpState) {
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

#[cfg(feature = "software-decode")]
fn record_pipeline_sample(
    capture_timestamp_us: u64,
    now_us: u64,
    decode_us: u64,
    present_us: u64,
    transport_us: u64,
) {
    lumina_core::pipeline_latency::record_sample(lumina_core::pipeline_latency::PipelineSample {
        capture_us: 0,
        encode_us: 0,
        send_queue_us: 0,
        transport_us,
        decode_us,
        present_us,
        capture_to_present_us: now_us.saturating_sub(capture_timestamp_us),
    });
}

#[cfg(feature = "software-decode")]
fn unix_now_us() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_micros() as u64)
        .unwrap_or(0)
}
