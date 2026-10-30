//! Bounded Linux capture check. Reports timings and dimensions, never pixels.

use lumina_capture::{CaptureConfig, CapturePipeline};
use std::time::{Duration, Instant};

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let count: usize = std::env::args().nth(1).as_deref().unwrap_or("1").parse()?;
    if !(1..=900).contains(&count) {
        return Err("frame count must be between 1 and 900".into());
    }
    let opened_at = Instant::now();
    let mut capture = CapturePipeline::new(CaptureConfig::default())?;
    let open_ms = opened_at.elapsed().as_millis();
    let mut timings = Vec::with_capacity(count);
    let mut size = (0, 0);
    for _ in 0..count {
        let started = Instant::now();
        let frame = capture.capture_frame()?;
        size = (frame.width, frame.height);
        timings.push(started.elapsed().as_secs_f64() * 1_000.0);
        std::thread::sleep(Duration::from_millis(16).saturating_sub(started.elapsed()));
    }
    timings.sort_by(f64::total_cmp);
    println!(
        "capture_probe frames={count} size={}x{} open_ms={open_ms} capture_p50_ms={:.2} capture_p95_ms={:.2} total_ms={}",
        size.0,
        size.1,
        timings[count / 2],
        timings[(count - 1) * 95 / 100],
        opened_at.elapsed().as_millis()
    );
    Ok(())
}
