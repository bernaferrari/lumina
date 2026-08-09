use std::io::ErrorKind;
use std::thread;
use std::time::Duration;

use lumina_core::error::{LuminaError, Result};
use scrap::{Capturer, Display};

use crate::frame::{CapturedFrame, PixelFormat};
use crate::pipeline::CaptureConfig;

use super::CaptureBackend;

pub struct ScrapBackend {
    capturer: Capturer,
    width: u32,
    height: u32,
    stride: u32,
}

impl ScrapBackend {
    pub fn new(config: &CaptureConfig) -> Result<Self> {
        let displays = Display::all().map_err(|error| LuminaError::Capture(error.to_string()))?;
        let display = displays
            .into_iter()
            .nth(config.display_index)
            .ok_or_else(|| {
                LuminaError::Capture(format!("display {} not found", config.display_index))
            })?;
        let capturer =
            Capturer::new(display).map_err(|error| LuminaError::Capture(error.to_string()))?;
        let width = u32::try_from(capturer.width())
            .map_err(|_| LuminaError::Capture("display width overflow".into()))?;
        let height = u32::try_from(capturer.height())
            .map_err(|_| LuminaError::Capture("display height overflow".into()))?;
        let stride = width.saturating_mul(4);
        Ok(Self {
            capturer,
            width,
            height,
            stride,
        })
    }
}

impl CaptureBackend for ScrapBackend {
    fn capture_frame(&mut self) -> Result<CapturedFrame> {
        for _ in 0..4 {
            match self.capturer.frame() {
                Ok(frame) => {
                    return Ok(CapturedFrame {
                        width: self.width,
                        height: self.height,
                        stride: self.stride,
                        timestamp_us: now_micros(),
                        data: frame.to_vec(),
                        format: PixelFormat::Bgra,
                        #[cfg(all(feature = "sck", target_os = "macos"))]
                        pixel_buffer: None,
                    });
                }
                Err(error) if error.kind() == ErrorKind::WouldBlock => {
                    thread::sleep(Duration::from_micros(250));
                }
                Err(error) => return Err(LuminaError::Capture(error.to_string())),
            }
        }
        Err(LuminaError::Capture("timed out waiting for frame".into()))
    }
}

fn now_micros() -> u64 {
    let micros = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .expect("clock after epoch")
        .as_micros();
    u64::try_from(micros).unwrap_or(u64::MAX)
}
