//! Bounded analysis-only A/B/A benchmark on complete 1920x1080 CPU frames.
//! No capture device, codec, transport or display is involved. Run with:
//! cargo run -p lumina-capture --example frame_analysis_bench -- 128
use std::{hint::black_box, sync::Arc, time::Instant};

use lumina_capture::{CapturedFrame, FrameDiffer, PixelFormat, SharedFrameDiffer};

fn frame(data: Vec<u8>) -> Arc<CapturedFrame> {
    Arc::new(CapturedFrame::from_cpu_pixels(
        1920,
        1080,
        1920 * 4,
        1,
        data,
        PixelFormat::Bgra,
    ))
}

fn measure(
    mut changed: impl FnMut(&Arc<CapturedFrame>) -> bool,
    frames: &[Arc<CapturedFrame>],
    iterations: usize,
) -> (f64, f64) {
    for i in 0..8 {
        black_box(changed(black_box(&frames[i % frames.len()])));
    }
    let mut samples = Vec::with_capacity(iterations);
    for i in 0..iterations {
        let started = Instant::now();
        black_box(changed(black_box(&frames[i % frames.len()])));
        samples.push(started.elapsed().as_secs_f64() * 1_000_000.0);
    }
    samples.sort_by(f64::total_cmp);
    (
        samples[samples.len() / 2],
        samples[samples.len() * 95 / 100],
    )
}

fn main() {
    let iterations = std::env::args()
        .nth(1)
        .map_or(128, |s| s.parse::<usize>().expect("integer iterations"));
    assert!(
        (16..=512).contains(&iterations),
        "iterations must be 16..512"
    );
    let pixels: Vec<u8> = (0..1920 * 1080 * 4)
        .map(|i| (i * 13 / 4096 % 256) as u8)
        .collect();
    let original = frame(pixels.clone());
    let mut edge = pixels.clone();
    let last_pixel_blue = edge.len() - 4;
    edge[last_pixel_blue] ^= 0xff;
    let mut marker = pixels.clone();
    for y in 150..170 {
        marker[(y * 1920 + 288) * 4..(y * 1920 + 320) * 4].fill(173);
    }
    let inverted = pixels.iter().map(|b| b ^ 0xff).collect();
    let cases = [
        ("static", vec![original.clone(), frame(pixels.clone())]),
        ("last_pixel", vec![original.clone(), frame(edge)]),
        ("moving_marker", vec![original.clone(), frame(marker)]),
        ("full_change", vec![original, frame(inverted)]),
    ];
    let profile = if cfg!(debug_assertions) {
        "dev"
    } else {
        "release"
    };
    for (case, frames) in cases {
        // Verify exact changed/unchanged parity before timing either algorithm.
        let mut old = FrameDiffer::new();
        let mut new = SharedFrameDiffer::default();
        for frame in frames.iter().cycle().take(8) {
            assert_eq!(
                !old.diff(frame).unwrap().is_empty(),
                new.changed(frame).unwrap()
            );
        }
        for trial in ["old_a", "shared_b", "old_a2"] {
            let mut old = FrameDiffer::new();
            let mut new = SharedFrameDiffer::default();
            let (p50_us, p95_us) = measure(
                |frame| {
                    if trial == "shared_b" {
                        new.changed(frame).unwrap()
                    } else {
                        !old.diff(frame).unwrap().is_empty()
                    }
                },
                &frames,
                iterations,
            );
            println!(
                "{{\"case\":\"{case}\",\"trial\":\"{trial}\",\"profile\":\"{profile}\",\"width\":1920,\"height\":1080,\"samples\":{iterations},\"p50_us\":{p50_us:.3},\"p95_us\":{p95_us:.3},\"claim\":\"analysis_only_no_stream_latency\"}}"
            );
        }
    }
}
