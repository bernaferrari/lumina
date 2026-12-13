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
    last_frame: Option<CapturedFrame>,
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
        let capturer = NativeScrap::open(selected, config.show_cursor)
            .map_err(|error| LuminaError::Capture(error.to_string()))?;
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
            last_frame: None,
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
        for _ in 0..1000 {
            match self.capturer.frame_bytes() {
                Ok(frame) => {
                    let stride = native_row_pitch(frame.len(), self.height, self.stride)?;
                    let captured = CapturedFrame {
                        width: self.width,
                        height: self.height,
                        stride,
                        timestamp_us: now_micros()?,
                        data: frame,
                        format: PixelFormat::Bgra,
                        #[cfg(all(feature = "sck", target_os = "macos"))]
                        pixel_buffer: None,
                    };
                    self.last_frame = Some(captured.clone());
                    return Ok(captured);
                }
                Err(error) if error.kind() == ErrorKind::WouldBlock => {
                    if let Some(frame) = &self.last_frame {
                        let mut frame = frame.clone();
                        frame.timestamp_us = now_micros()?;
                        return Ok(frame);
                    }
                    thread::sleep(Duration::from_millis(1));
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

fn native_row_pitch(bytes: usize, height: u32, minimum: u32) -> Result<u32> {
    if height == 0 || !bytes.is_multiple_of(height as usize) {
        return Err(LuminaError::Capture("invalid native frame size".into()));
    }
    u32::try_from(bytes / height as usize)
        .ok()
        .filter(|pitch| *pitch >= minimum)
        .ok_or_else(|| LuminaError::Capture("invalid native row pitch".into()))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn retains_padded_native_rows_and_rejects_truncation() {
        assert_eq!(native_row_pitch(256 * 10, 10, 240).unwrap(), 256);
        assert_eq!(native_row_pitch(240 * 10, 10, 240).unwrap(), 240);
        assert!(native_row_pitch(239 * 10, 10, 240).is_err());
        assert!(native_row_pitch(256 * 10 - 1, 10, 240).is_err());
    }
}
