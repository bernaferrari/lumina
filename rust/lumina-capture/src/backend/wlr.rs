//! Direct wlroots/Hyprland capture through libwayshot.
//!
//! This path deliberately avoids the xcap portal implementation on Hyprland.
//! It is CPU backed today; the returned image is copied into the common frame
//! representation and can be replaced with a DMA-BUF path later.

use libwayshot_xcap::{output::OutputInfo, reexport::Transform, WayshotConnection};
use lumina_core::control::DisplayInfo;
use lumina_core::error::{LuminaError, Result};

use crate::backend::CaptureBackend;
use crate::frame::{CapturedFrame, PixelFormat};
use crate::pipeline::CaptureConfig;

fn sorted_outputs(connection: &WayshotConnection) -> Vec<OutputInfo> {
    let mut outputs = connection.get_all_outputs().to_vec();
    outputs.sort_by(|left, right| left.name.cmp(&right.name));
    outputs
}

pub(crate) fn list_displays() -> Result<Vec<DisplayInfo>> {
    let connection = WayshotConnection::new().map_err(map_wayshot)?;
    Ok(sorted_outputs(&connection)
        .into_iter()
        .enumerate()
        .map(|(index, output)| {
            let (width, height) = match output.transform {
                Transform::_90 | Transform::_270 | Transform::Flipped90 | Transform::Flipped270 => {
                    (output.physical_size.height, output.physical_size.width)
                }
                _ => (output.physical_size.width, output.physical_size.height),
            };
            DisplayInfo {
                index,
                width,
                height,
                name: output.name,
                primary: index == 0,
            }
        })
        .collect())
}

pub(crate) struct WlrBackend {
    connection: WayshotConnection,
    output: OutputInfo,
}

impl WlrBackend {
    pub(crate) fn new(config: &CaptureConfig) -> Result<Self> {
        if config.region_x.is_some()
            || config.region_y.is_some()
            || config.region_width.is_some()
            || config.region_height.is_some()
        {
            return Err(LuminaError::Capture(
                "region capture is not yet supported by the Hyprland backend".into(),
            ));
        }
        let connection = WayshotConnection::new().map_err(map_wayshot)?;
        let outputs = sorted_outputs(&connection);
        let output = outputs
            .into_iter()
            .nth(config.display_index)
            .ok_or_else(|| {
                LuminaError::Capture(format!("display {} not found", config.display_index))
            })?;
        Ok(Self { connection, output })
    }
}

impl CaptureBackend for WlrBackend {
    fn capture_frame(&mut self) -> Result<CapturedFrame> {
        let image = self
            .connection
            .screenshot_single_output(&self.output, true)
            .map_err(map_wayshot)?;
        // Single-output wayshot capture returns the raw buffer orientation.
        let image = match self.output.transform {
            Transform::_90 => image.rotate90(),
            Transform::_180 => image.rotate180(),
            Transform::_270 => image.rotate270(),
            Transform::Flipped => image.fliph(),
            Transform::Flipped90 => image.fliph().rotate90(),
            Transform::Flipped180 => image.fliph().rotate180(),
            Transform::Flipped270 => image.fliph().rotate270(),
            _ => image,
        }
        .into_rgba8();
        let width = image.width();
        let height = image.height();
        Ok(CapturedFrame {
            width,
            height,
            stride: width.saturating_mul(4),
            timestamp_us: now_micros(),
            data: image.into_raw(),
            format: PixelFormat::Rgba,
            #[cfg(all(feature = "sck", target_os = "macos"))]
            pixel_buffer: None,
        })
    }
}

fn map_wayshot(error: impl std::fmt::Display) -> LuminaError {
    LuminaError::Capture(format!("wlroots capture: {error}"))
}

fn now_micros() -> u64 {
    let micros = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .expect("clock after epoch")
        .as_micros();
    u64::try_from(micros).unwrap_or(u64::MAX)
}
