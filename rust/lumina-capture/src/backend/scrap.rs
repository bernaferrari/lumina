use std::io::ErrorKind;
use std::thread;
use std::time::Duration;

use super::native_scrap::NativeScrap;
use lumina_core::error::{LuminaError, Result};

use crate::frame::{CapturedFrame, PixelFormat};
use crate::pipeline::CaptureConfig;

use super::CaptureBackend;

pub struct ScrapBackend {
    capturer: NativeScrap,
    output_identity: String,
    display_index: usize,
    width: u32,
    height: u32,
    stride: u32,
}

impl ScrapBackend {
    pub fn new(config: &CaptureConfig) -> Result<Self> {
        let native = crate::native_geometry::list_native_displays()?;
        let selected = crate::native_geometry::selected_native_display(
            &native,
            config.display_name.as_deref(),
            config.display_index,
        )
        .ok_or_else(|| LuminaError::Capture("selected display geometry unavailable".into()))?;
        let capturer =
            NativeScrap::open(selected).map_err(|error| LuminaError::Capture(error.to_string()))?;
        let output_identity = capturer.identity.clone();
        let display_index = selected.info.index;
        let width = capturer.width;
        let height = capturer.height;
        let stride = width.saturating_mul(4);
        Ok(Self {
            capturer,
            output_identity,
            display_index,
            width,
            height,
            stride,
        })
    }
}

impl CaptureBackend for ScrapBackend {
    fn active_output_name(&self) -> Option<&str> {
        Some(&self.output_identity)
    }
    fn active_display_index(&self) -> Option<usize> {
        Some(self.display_index)
    }

    fn capture_frame(&mut self) -> Result<CapturedFrame> {
        for _ in 0..4 {
            match self.capturer.frame_bytes() {
                Ok(frame) => {
                    return Ok(CapturedFrame {
                        width: self.width,
                        height: self.height,
                        stride: self.stride,
                        timestamp_us: now_micros()?,
                        data: frame,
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

fn now_micros() -> Result<u64> {
    crate::capture_clock::now_micros()
}
