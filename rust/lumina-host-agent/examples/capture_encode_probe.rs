//! Bounded live capture/AV1 encoder check. Reports only timing and packet sizes.

use std::time::Instant;

use lumina_capture::{downscale_for_encode, CaptureConfig, CapturePipeline, DirtyRect};
use lumina_core::capabilities::VideoCodec;
use lumina_encode::{
    motion::MotionMetrics,
    video::{VideoEncoderBackend, VideoEncoderConfig},
    yuv::ColorMatrix,
};

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let mut capture = CapturePipeline::new(CaptureConfig::default())?;
    let frame = downscale_for_encode(capture.capture_frame()?, 640, 360)?;
    let mut encoder = VideoEncoderBackend::open(VideoEncoderConfig {
        codec: VideoCodec::Av1,
        target_bitrate_kbps: 3_000,
        max_fps: 30,
        encode_width: frame.width,
        encode_height: frame.height,
        speed_preset: 10,
        color_matrix: ColorMatrix::Bt709,
    })?;
    let dirty = [DirtyRect {
        x: 0,
        y: 0,
        width: frame.width,
        height: frame.height,
    }];
    let mut packets = Vec::new();
    let started = Instant::now();
    for attempt in 1..=64 {
        let frame_started = Instant::now();
        encoder.encode_into(
            &frame,
            attempt == 1,
            &MotionMetrics::default(),
            &dirty,
            &mut packets,
        )?;
        println!(
            "encode_input={attempt} packets={} keyframes={} elapsed_ms={} total_ms={}",
            packets.len(),
            packets.iter().filter(|packet| packet.is_keyframe).count(),
            frame_started.elapsed().as_millis(),
            started.elapsed().as_millis()
        );
        if !packets.is_empty() {
            break;
        }
    }
    if packets.is_empty() {
        return Err("AV1 encoder produced no packet within 64 inputs".into());
    }
    Ok(())
}
