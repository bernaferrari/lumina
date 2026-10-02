//! Bounded CPU pipeline profiler. Reports timings/packet counts, never pixels.
use clap::Parser;
use lumina_capture::{downscale_for_encode, CaptureConfig, CapturePipeline, FrameDiffer};
use lumina_core::capabilities::VideoCodec;
use lumina_encode::{
    compute_motion_diff,
    motion::MotionMetrics,
    video::{VideoEncoderBackend, VideoEncoderConfig},
    yuv::ColorMatrix,
};
use std::time::Instant;

#[derive(Parser)]
struct Args {
    #[arg(long, default_value_t = 60)]
    frames: usize,
    #[arg(long, default_value_t = 1280)]
    width: u32,
    #[arg(long, default_value_t = 720)]
    height: u32,
    #[arg(long, default_value = "vp9")]
    codec: String,
}
fn median(values: &mut [f64]) -> f64 {
    values.sort_by(f64::total_cmp);
    values[values.len() / 2]
}
fn main() -> anyhow::Result<()> {
    let args = Args::parse();
    anyhow::ensure!(
        (1..=300).contains(&args.frames),
        "frames must be between 1 and 300"
    );
    anyhow::ensure!(
        (2..=3840).contains(&args.width) && (2..=2160).contains(&args.height),
        "invalid size"
    );
    let codec = match args.codec.as_str() {
        "vp9" => VideoCodec::Vp9,
        "av1" => VideoCodec::Av1,
        "h264" => VideoCodec::H264,
        _ => anyhow::bail!("codec must be vp9, av1, or h264"),
    };
    let mut capture = CapturePipeline::new(CaptureConfig::default())?;
    let mut encoder = VideoEncoderBackend::open(VideoEncoderConfig {
        codec,
        target_bitrate_kbps: 2000,
        max_fps: 30,
        encode_width: args.width,
        encode_height: args.height,
        speed_preset: 10,
        color_matrix: ColorMatrix::Bt709,
    })?;
    let mut differ = FrameDiffer::new();
    let mut previous = None;
    let mut captures = Vec::new();
    let mut scales = Vec::new();
    let mut analyses = Vec::new();
    let mut encodes = Vec::new();
    let mut packets = Vec::new();
    let mut count = 0;
    let started = Instant::now();
    for index in 0..args.frames {
        let timer = Instant::now();
        let frame = capture.capture_frame()?;
        captures.push(timer.elapsed().as_secs_f64() * 1000.0);
        let timer = Instant::now();
        let frame = downscale_for_encode(frame, args.width, args.height)?;
        scales.push(timer.elapsed().as_secs_f64() * 1000.0);
        let timer = Instant::now();
        let dirty = differ.diff(&frame)?;
        let motion = previous
            .as_ref()
            .map(|prev| MotionMetrics::from_diff(&compute_motion_diff(prev, &frame)))
            .unwrap_or_default();
        analyses.push(timer.elapsed().as_secs_f64() * 1000.0);
        let timer = Instant::now();
        encoder.encode_into(&frame, index == 0, &motion, &dirty, &mut packets)?;
        encodes.push(timer.elapsed().as_secs_f64() * 1000.0);
        count += packets.len();
        previous = Some(frame);
    }
    anyhow::ensure!(count > 0, "encoder produced no packets");
    println!("native_pipeline codec={codec:?} frames={} packets={count} elapsed_ms={} capture_p50_ms={:.2} scale_p50_ms={:.2} analyse_p50_ms={:.2} encode_p50_ms={:.2}",args.frames,started.elapsed().as_millis(),median(&mut captures),median(&mut scales),median(&mut analyses),median(&mut encodes));
    Ok(())
}
