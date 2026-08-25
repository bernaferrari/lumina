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
    last_screenshot_store_us: u64,
    /// Consecutive hardware decodes that yielded no output before the
    /// GPU→software stall fallback engages.
    consecutive_no_output: u32,
}

/// Screenshot cache interval (~2 Hz). Readback is off the present hot path.
#[cfg(feature = "software-decode")]
const SCREENSHOT_CACHE_MIN_INTERVAL_US: u64 = 500_000;

/// Consecutive hardware decodes with neither output nor error (~1 s at 60 fps)
/// before the pump assumes the VT session is wedged and switches to software.
#[cfg(feature = "software-decode")]
const HW_STALL_NO_OUTPUT_LIMIT: u32 = 60;

#[cfg(feature = "software-decode")]
impl DecodePumpState {
    pub fn new() -> Self {
        Self {
            sampler: StreamMetricsSampler::new(0.0),
            last_screenshot_store_us: 0,
            consecutive_no_output: 0,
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
        match decoder.decode_zero_copy(
            &packet.payload,
            packet.timestamp_us,
            packet.width,
            packet.height,
            packet.keyframe,
        ) {
            Ok(Some(decoded)) => {
                state.consecutive_no_output = 0;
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
                if presented {
                    maybe_cache_gpu_screenshot(width, height, timestamp_us, pixel_buffer, state);
                    lumina_decode::release_pixel_buffer(pixel_buffer);
                    let present_us = present_started.elapsed().as_micros() as u64;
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
                } else {
                    lumina_decode::release_pixel_buffer(pixel_buffer);
                }
                // VT already consumed this AU — never call decode() on the same packet.
                return;
            }
            Ok(None) if decoder.uses_hardware_decode() => {
                state.consecutive_no_output = state.consecutive_no_output.saturating_add(1);
                if state.consecutive_no_output >= HW_STALL_NO_OUTPUT_LIMIT
                    && decoder.stall_fallback_supported()
                {
                    match decoder.swap_to_software_after_stall() {
                        Ok(()) => {}
                        Err(error) => tracing::debug!(
                            "no software {:?} fallback available: {error}",
                            decoder.codec()
                        ),
                    }
                    state.consecutive_no_output = 0;
                }
                // AU submitted; no output this tick.
                return;
            }
            Err(error) if decoder.uses_hardware_decode() => {
                // The AU was never submitted (backend (re)creation failed before any
                // VT submission), so re-decoding it through the software path is safe.
                // This engages VideoDecoder's existing keyframe HW→SW swap instead of
                // silently dropping every access unit behind a black screen.
                tracing::warn!(
                    "hardware zero-copy decode failed ({error}); falling back to software"
                );
            }
            _ => {}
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
    // Empty RGBA tells Compose to skip Skia; screenshot pixels live in last_frame.
    frame_callback.on_frame(LuminaVideoFrame {
        width,
        height,
        timestamp_us,
        data: Vec::new(),
        stride: 0,
    });
}

#[cfg(feature = "software-decode")]
fn maybe_cache_gpu_screenshot(
    _width: u32,
    _height: u32,
    timestamp_us: u64,
    pixel_buffer: *mut std::ffi::c_void,
    state: &mut DecodePumpState,
) {
    if state.last_screenshot_store_us != 0
        && timestamp_us.saturating_sub(state.last_screenshot_store_us)
            < SCREENSHOT_CACHE_MIN_INTERVAL_US
    {
        return;
    }
    let Some((copy_w, copy_h, rgba)) = lumina_decode::copy_pixel_buffer_rgba(pixel_buffer) else {
        return;
    };
    let Some(stride) = copy_w.checked_mul(4) else {
        return;
    };
    crate::ENGINE.lock().last_frame = Some(std::sync::Arc::new(LuminaVideoFrame {
        width: copy_w,
        height: copy_h,
        timestamp_us,
        data: rgba,
        stride,
    }));
    state.last_screenshot_store_us = timestamp_us;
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
