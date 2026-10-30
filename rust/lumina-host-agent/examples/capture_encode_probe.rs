//! Bounded capture/encoder comparison. Stage timings are not display latency.
use clap::Parser;
use lumina_capture::{CaptureConfig, CapturePipeline, FrameDiffer, downscale_for_encode};
use lumina_core::capabilities::VideoCodec;
use lumina_encode::{
    compute_motion_diff,
    motion::MotionMetrics,
    video::{EncoderPreference, VideoEncoderBackend, VideoEncoderConfig},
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
    #[arg(long, default_value_t = 60)]
    fps: u32,
    #[arg(long, default_value_t = 12000)]
    bitrate_kbps: u32,
    #[arg(long, default_value = "auto", value_parser = ["auto", "cpu", "gpu"])]
    encoder: String,
}
fn percentile(values: &mut [f64], percent: usize) -> f64 {
    values.sort_by(f64::total_cmp);
    values[(values.len() - 1) * percent / 100]
}
fn main() -> anyhow::Result<()> {
    let args = Args::parse();
    anyhow::ensure!(
        (10..=36000).contains(&args.frames),
        "frames must be between 10 and 36000"
    );
    anyhow::ensure!(
        (2..=3840).contains(&args.width) && (2..=2160).contains(&args.height),
        "invalid size"
    );
    anyhow::ensure!((1..=120).contains(&args.fps), "invalid fps");
    let preference = match args.encoder.as_str() {
        "cpu" => EncoderPreference::Cpu,
        "gpu" => EncoderPreference::Gpu,
        _ => EncoderPreference::Auto,
    };
    let codec = match args.codec.as_str() {
        "vp9" => VideoCodec::Vp9,
        "av1" => VideoCodec::Av1,
        "h264" => VideoCodec::H264,
        "hevc" => VideoCodec::H265,
        _ => anyhow::bail!("codec must be vp9, av1, h264, or hevc"),
    };
    let mut capture = CapturePipeline::new(CaptureConfig {
        target_fps: args.fps,
        show_cursor: false,
        ..Default::default()
    })?;
    let mut encoder = VideoEncoderBackend::open_with_preference(
        VideoEncoderConfig {
            codec,
            target_bitrate_kbps: args.bitrate_kbps,
            max_fps: args.fps,
            encode_width: args.width,
            encode_height: args.height,
            speed_preset: 10,
            color_matrix: ColorMatrix::Bt709,
        },
        preference,
    )?;
    let backend = encoder.runtime_name();
    let mut differ = FrameDiffer::new();
    let mut previous = None;
    let mut captures = Vec::new();
    let mut scales = Vec::new();
    let mut analyses = Vec::new();
    let mut encodes = Vec::new();
    let mut packets = Vec::new();
    let mut count = 0;
    let mut bytes = 0;
    let mut capture_source = Vec::new();
    let mut capture_queue = Vec::new();
    let interval = std::time::Duration::from_micros(1_000_000 / u64::from(args.fps));
    let started = Instant::now();
    for index in 0..args.frames {
        let iteration = Instant::now();
        let timer = Instant::now();
        let frame = capture.capture_frame()?;
        if let Some(timing) = capture.last_frame_timing() {
            capture_source.push(timing.source_us as f64 / 1000.0);
            capture_queue.push(timing.queue_us as f64 / 1000.0);
        }
        captures.push(timer.elapsed().as_secs_f64() * 1000.0);
        let timer = Instant::now();
        let frame = downscale_for_encode(frame, args.width, args.height)?;
        scales.push(timer.elapsed().as_secs_f64() * 1000.0);
        let timer = Instant::now();
        let dirty = differ.diff(&frame)?;
        let motion = if encoder.uses_motion_tuning() {
            previous
                .as_ref()
                .map(|prev| MotionMetrics::from_diff(&compute_motion_diff(prev, &frame)))
                .unwrap_or_default()
        } else {
            MotionMetrics::default()
        };
        analyses.push(timer.elapsed().as_secs_f64() * 1000.0);
        let timer = Instant::now();
        encoder.encode_into(
            &frame,
            index % args.fps as usize == 0,
            &motion,
            &dirty,
            &mut packets,
        )?;
        encodes.push(timer.elapsed().as_secs_f64() * 1000.0);
        count += packets.len();
        bytes += packets
            .iter()
            .map(|packet| packet.data.len())
            .sum::<usize>();
        previous = if encoder.uses_motion_tuning() {
            Some(frame)
        } else {
            None
        };
        std::thread::sleep(interval.saturating_sub(iteration.elapsed()));
    }
    anyhow::ensure!(count > 0, "encoder produced no packets");
    println!(
        "native_pipeline codec={codec:?} backend={backend} frames={} packets={count} elapsed_ms={} capture_p50_ms={:.2} capture_p95_ms={:.2} scale_p50_ms={:.2} analyse_p50_ms={:.2} encode_p50_ms={:.2} encode_p95_ms={:.2} payload_bytes={bytes}",
        args.frames,
        started.elapsed().as_millis(),
        percentile(&mut captures, 50),
        percentile(&mut captures, 95),
        percentile(&mut scales, 50),
        percentile(&mut analyses, 50),
        percentile(&mut encodes, 50),
        percentile(&mut encodes, 95)
    );
    if !capture_source.is_empty() {
        println!(
            "capture_source_p50_ms={:.2} capture_source_p95_ms={:.2} capture_queue_p50_ms={:.2} capture_queue_p95_ms={:.2}",
            percentile(&mut capture_source, 50),
            percentile(&mut capture_source, 95),
            percentile(&mut capture_queue, 50),
            percentile(&mut capture_queue, 95)
        );
    }
    Ok(())
}
