//! Capture a few frames without a network listener or saving desktop pixels.
//! Run from the graphical session: cargo run -p lumina-capture --example capture_display_probe -- 0
use lumina_capture::pipeline::{CaptureConfig, CapturePipeline};
use std::time::Instant;

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let display_index = std::env::args()
        .nth(1)
        .unwrap_or_else(|| "0".into())
        .parse()?;
    println!("Opening display {display_index}; approve the capture portal if prompted.");
    let start = Instant::now();
    let mut capture = CapturePipeline::new(CaptureConfig {
        display_index,
        ..CaptureConfig::default()
    })?;
    for index in 1..=3 {
        let frame = capture.capture_frame()?;
        let expected = (frame.stride as usize)
            .checked_mul(frame.height as usize)
            .ok_or("frame dimensions overflow")?;
        if frame.width == 0 || frame.height == 0 || frame.data.len() < expected {
            return Err("capture returned empty or truncated pixels".into());
        }
        println!(
            "frame={index} width={} height={} stride={} bytes={} elapsed_ms={}",
            frame.width,
            frame.height,
            frame.stride,
            frame.data.len(),
            start.elapsed().as_millis()
        );
    }
    Ok(())
}
