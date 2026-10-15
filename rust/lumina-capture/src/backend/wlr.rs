//! Direct CPU shared-memory wlroots/Hyprland capture.
//!
//! This path deliberately avoids the xcap portal implementation on Hyprland.
//! It is CPU backed today; the returned image is copied into the common frame
//! representation. DMA-BUF and GPU fallback are deliberately disabled.

use std::sync::{atomic::AtomicBool, Arc};

use super::wlr_shm::{CpuScreencopy, OutputInfo, Transform};
use lumina_core::control::DisplayInfo;
use lumina_core::error::{LuminaError, Result};

use crate::backend::output_identity::{
    matching_output_index, LinuxOutputIdentity, OutputCandidate,
};
use crate::backend::CaptureBackend;
use crate::frame::{CapturedFrame, PixelFormat};
use crate::pipeline::CaptureConfig;

fn sorted_outputs(connection: &CpuScreencopy) -> Vec<OutputInfo> {
    let mut outputs = connection.get_all_outputs().to_vec();
    outputs.sort_by(|left, right| {
        left.name
            .cmp(&right.name)
            .then(left.description.cmp(&right.description))
    });
    outputs
}

fn candidates(outputs: &[OutputInfo]) -> Vec<OutputCandidate> {
    outputs
        .iter()
        .enumerate()
        .filter_map(|(index, output)| {
            Some(OutputCandidate {
                identity: LinuxOutputIdentity::new(output.name.clone())?,
                index,
            })
        })
        .collect()
}

pub(crate) fn list_displays() -> Result<Vec<DisplayInfo>> {
    let connection = CpuScreencopy::new().map_err(map_wayshot)?;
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
    connection: CpuScreencopy,
    output: OutputInfo,
    output_identity: LinuxOutputIdentity,
    active_index: usize,
    show_cursor: bool,
    output_available: bool,
}

impl WlrBackend {
    pub(crate) fn new(config: &CaptureConfig, cancelled: Arc<AtomicBool>) -> Result<Self> {
        if config.region_x.is_some()
            || config.region_y.is_some()
            || config.region_width.is_some()
            || config.region_height.is_some()
        {
            return Err(LuminaError::Capture(
                "region capture is not yet supported by the Hyprland backend".into(),
            ));
        }
        let connection = CpuScreencopy::new_cancellable(Some(cancelled)).map_err(map_wayshot)?;
        let outputs = sorted_outputs(&connection);
        let index = match config.display_name.as_deref() {
            Some(name) => outputs.iter().position(|output| output.name == name),
            None => outputs
                .get(config.display_index)
                .map(|_| config.display_index),
        }
        .ok_or_else(|| {
            LuminaError::Capture(format!(
                "selected display {} is unavailable",
                config
                    .display_name
                    .as_deref()
                    .unwrap_or("at requested index"),
            ))
        })?;
        let output = outputs[index].clone();
        let output_identity = LinuxOutputIdentity::new(output.name.clone()).ok_or_else(|| {
            LuminaError::Capture(format!(
                "display {} has no safe compositor output identity",
                config.display_index
            ))
        })?;
        Ok(Self {
            connection,
            output,
            output_identity,
            active_index: index,
            show_cursor: config.show_cursor,
            output_available: true,
        })
    }

    /// Re-enumerate once after a failed screencopy and rebind by compositor
    /// identity. A missing output stays unavailable until it returns or the
    /// viewer explicitly selects another display; never expose a different one.
    fn recover_output(&mut self) -> Result<()> {
        self.connection.refresh_outputs().map_err(map_wayshot)?;
        let outputs = sorted_outputs(&self.connection);
        let output_candidates = candidates(&outputs);

        if let Some(index) = matching_output_index(&output_candidates, &self.output_identity) {
            self.output = outputs[index].clone();
            self.active_index = index;
            self.output_available = true;
            tracing::info!(
                output = self.output_identity.name(),
                index,
                "rebound Linux capture output after re-enumeration"
            );
            return Ok(());
        }

        self.output_available = false;
        Err(LuminaError::Capture(format!(
            "selected Linux output {} is unavailable; reconnect it or select another display",
            self.output_identity.name()
        )))
    }
}

impl CaptureBackend for WlrBackend {
    fn capture_frame(&mut self) -> Result<CapturedFrame> {
        let image = match self
            .connection
            .screenshot_single_output(&self.output, self.show_cursor)
        {
            Ok(image) => image,
            Err(first_error) => {
                let first_error = first_error.to_string();
                self.recover_output().map_err(|recovery_error| {
                    LuminaError::Capture(format!(
                        "wlroots capture failed: {first_error}; output recovery failed: {recovery_error}"
                    ))
                })?;
                self.connection
                    .screenshot_single_output(&self.output, self.show_cursor)
                    .map_err(|retry_error| {
                        LuminaError::Capture(format!(
                            "wlroots capture failed: {first_error}; retry after output recovery failed: {retry_error}"
                        ))
                    })?
            }
        };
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
            timestamp_us: now_micros()?,
            data: image.into_raw(),
            format: PixelFormat::Rgba,
            #[cfg(all(feature = "sck", target_os = "macos"))]
            pixel_buffer: None,
        })
    }

    fn active_output_name(&self) -> Option<&str> {
        Some(self.output_identity.name())
    }

    fn selected_output_available(&self) -> Option<bool> {
        Some(self.output_available)
    }

    fn active_display_index(&self) -> Option<usize> {
        Some(self.active_index)
    }
}

fn map_wayshot(error: impl std::fmt::Display) -> LuminaError {
    LuminaError::Capture(format!("wlroots capture: {error}"))
}

fn now_micros() -> Result<u64> {
    crate::capture_clock::now_micros()
}
