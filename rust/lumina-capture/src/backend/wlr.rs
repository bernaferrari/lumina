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
    fallback_output_index, matching_output_index, LinuxOutputIdentity, OutputCandidate,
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
        let output = outputs.get(config.display_index).cloned().ok_or_else(|| {
            LuminaError::Capture(format!("display {} not found", config.display_index))
        })?;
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
            active_index: config.display_index,
            show_cursor: config.show_cursor,
        })
    }

    /// Re-enumerate once after a failed screencopy and rebind by compositor
    /// identity.  If the requested output is gone, bind the deterministic
    /// first output so the host can continue with an explicitly updated index.
    fn recover_output(&mut self) -> Result<()> {
        self.connection.refresh_outputs().map_err(map_wayshot)?;
        let outputs = sorted_outputs(&self.connection);
        let output_candidates = candidates(&outputs);

        if let Some(index) = matching_output_index(&output_candidates, &self.output_identity) {
            self.output = outputs[index].clone();
            self.active_index = index;
            tracing::info!(
                output = self.output_identity.name(),
                index,
                "rebound Linux capture output after re-enumeration"
            );
            return Ok(());
        }

        let index = fallback_output_index(&output_candidates).ok_or_else(|| {
            LuminaError::Capture("no named Linux outputs remain after re-enumeration".into())
        })?;
        let output = outputs[index].clone();
        let fallback_identity = LinuxOutputIdentity::new(output.name.clone()).ok_or_else(|| {
            LuminaError::Capture("re-enumerated Linux output has no safe identity".into())
        })?;
        tracing::warn!(
            requested = self.output_identity.name(),
            fallback = fallback_identity.name(),
            index,
            "requested Linux capture output disappeared; using first re-enumerated output"
        );
        self.output = output;
        self.output_identity = fallback_identity;
        self.active_index = index;
        Ok(())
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
            timestamp_us: now_micros(),
            data: image.into_raw(),
            format: PixelFormat::Rgba,
            #[cfg(all(feature = "sck", target_os = "macos"))]
            pixel_buffer: None,
        })
    }

    fn active_display_index(&self) -> Option<usize> {
        Some(self.active_index)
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
