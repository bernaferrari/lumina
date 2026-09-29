//! Bounded Linux capture check. Reports timings and dimensions, never pixels.

use std::time::Instant;

use lumina_capture::{CaptureConfig, CapturePipeline};

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let opened_at = Instant::now();
    eprintln!("capture_probe opening display 0");
    let mut capture = CapturePipeline::new(CaptureConfig::default())?;
    eprintln!(
        "capture_probe opened in {}ms",
        opened_at.elapsed().as_millis()
    );
    let frame_at = Instant::now();
    eprintln!("capture_probe requesting frame");
    let frame = capture.capture_frame()?;
    println!(
        "capture_probe frame={}x{} bytes={} elapsed_ms={}",
        frame.width,
        frame.height,
        frame.data.len(),
        frame_at.elapsed().as_millis()
    );
    Ok(())
}
