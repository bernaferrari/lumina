//! In-process encode → decode stage probe.
//!
//! Prints JSON. This is NOT glass-to-glass and must not be compared to
//! AnyDesk/RustDesk in-app latency.

use lumina_capture::{CapturedFrame, PixelFormat};
use lumina_core::capabilities::VideoCodec;
use lumina_core::pipeline_latency::{self, PipelineSample};
use lumina_decode::VideoDecoder;
use lumina_encode::motion::MotionMetrics;
use lumina_encode::video::{VideoEncoder, VideoEncoderConfig};
use std::time::Instant;

fn main() {
    let samples: usize = std::env::args()
        .nth(1)
        .and_then(|value| value.parse().ok())
        .unwrap_or(20);
    let width = 320u32;
    let height = 180u32;
    let stride = width * 4;
    let mut rgba = vec![0u8; (stride * height) as usize];
    for (i, pixel) in rgba.as_chunks_mut::<4>().0.iter_mut().enumerate() {
        pixel[0] = (i % 256) as u8;
        pixel[1] = 80;
        pixel[2] = 160;
        pixel[3] = 255;
    }

    let mut encoder = VideoEncoder::new(VideoEncoderConfig {
        codec: VideoCodec::Av1,
        target_bitrate_kbps: 2_000,
        max_fps: 30,
        encode_width: width,
        encode_height: height,
        speed_preset: 10,
        ..Default::default()
    });
    let mut decoder = VideoDecoder::try_new(VideoCodec::Av1).expect("decoder");
    let motion = MotionMetrics::default();
    pipeline_latency::reset();

    for i in 0..samples {
        let capture_started = Instant::now();
        let frame = CapturedFrame::from_cpu_pixels(
            width,
            height,
            stride,
            (i as u64) * 33_333,
            rgba.clone(),
            PixelFormat::Rgba,
        );
        let capture_us = capture_started.elapsed().as_micros() as u64;

        let encode_started = Instant::now();
        let encoded = encoder.encode(&frame, i == 0, &motion).unwrap_or_default();
        let encode_us = encode_started.elapsed().as_micros() as u64;

        let send_started = Instant::now();
        let payload = encoded
            .first()
            .map(|packet| packet.data.clone())
            .unwrap_or_default();
        let send_queue_us = send_started.elapsed().as_micros() as u64;

        let decode_started = Instant::now();
        let decoded = if payload.is_empty() {
            None
        } else {
            decoder
                .decode(&payload, frame.timestamp_us, width, height, i == 0)
                .ok()
                .flatten()
        };
        let decode_us = decode_started.elapsed().as_micros() as u64;

        let present_started = Instant::now();
        let _ = decoded.as_ref().map(|frame| frame.rgba.len());
        let present_us = present_started.elapsed().as_micros() as u64;

        pipeline_latency::record_sample(PipelineSample {
            capture_us: Some(capture_us),
            encode_us: Some(encode_us),
            send_queue_us: Some(send_queue_us),
            transport_us: Some(0),
            decode_us: Some(decode_us),
            present_us: Some(present_us),
            capture_to_present_us: Some(
                capture_us + encode_us + send_queue_us + decode_us + present_us,
            ),
        });
    }

    let json = pipeline_latency::snapshot_json("in-process encode/decode loopback");
    println!("{json}");
}
