//! macOS ScreenCaptureKit backend (feature `sck`).
//!
//! GPU-accelerated display capture via Apple's ScreenCaptureKit. Falls back to
//! scrap when permission is denied or the stream fails to start.

use std::sync::Arc;
use std::thread;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use lumina_core::error::{LuminaError, Result};
use parking_lot::Mutex;
use screencapturekit::prelude::*;
use screencapturekit::stream::configuration::pixel_format::PixelFormat as SckPixelFormat;
use tracing::{info, warn};

use crate::frame::{CapturedFrame, PixelFormat, pixel_format_from_cv};
use crate::pipeline::CaptureConfig;

use super::CaptureBackend;
use super::scrap::ScrapBackend;

struct FrameSlot {
    latest: Mutex<Option<CapturedFrame>>,
}

struct SckFrameHandler {
    slot: Arc<FrameSlot>,
}

impl SCStreamOutputTrait for SckFrameHandler {
    fn did_output_sample_buffer(&self, sample: CMSampleBuffer, of_type: SCStreamOutputType) {
        if of_type != SCStreamOutputType::Screen {
            return;
        }
        let Some(pixel_buffer) = sample.pixel_buffer() else {
            return;
        };

        let width = u32::try_from(pixel_buffer.width()).unwrap_or(0);
        let height = u32::try_from(pixel_buffer.height()).unwrap_or(0);
        if width == 0 || height == 0 {
            return;
        }

        let Some(format) = pixel_format_from_cv(pixel_buffer.pixel_format()) else {
            return;
        };
        let stride = if format == PixelFormat::Nv12 {
            u32::try_from(pixel_buffer.bytes_per_row_of_plane(0)).unwrap_or(width)
        } else {
            u32::try_from(pixel_buffer.bytes_per_row()).unwrap_or(width.saturating_mul(4))
        };
        let timing = sample.presentation_timestamp();
        let timestamp_us = cm_time_to_micros(timing.value, timing.timescale);

        *self.slot.latest.lock() = Some(CapturedFrame {
            width,
            height,
            stride,
            timestamp_us,
            data: Vec::new(),
            format,
            pixel_buffer: Some(pixel_buffer),
        });
    }
}

pub struct SckBackend {
    config: CaptureConfig,
    source: Option<CaptureSource>,
}

enum CaptureSource {
    Screen(SckStream),
    Scrap(ScrapBackend),
}

struct SckStream {
    slot: Arc<FrameSlot>,
    stream: SCStream,
}

impl SckBackend {
    pub fn new(config: &CaptureConfig) -> Result<Self> {
        // Bind the display identity before parking the producer. A later
        // re-enumeration must not silently move capture to a different display.
        let native = crate::native_geometry::list_native_displays()?;
        let selected = crate::native_geometry::selected_native_display(
            &native,
            config.display_name.as_deref(),
            config.display_index,
        )
        .ok_or_else(|| LuminaError::Capture("selected SCK display geometry unavailable".into()))?;
        let mut config = config.clone();
        config.display_name = Some(selected.identity.clone());
        config.display_index = selected.info.index;
        Ok(Self {
            config,
            source: None,
        })
    }

    fn open_source(&self) -> Result<CaptureSource> {
        match self.open_screen() {
            Ok(screen) => Ok(CaptureSource::Screen(screen)),
            Err(error) => {
                warn!("ScreenCaptureKit unavailable ({error}); falling back to scrap");
                Ok(CaptureSource::Scrap(ScrapBackend::new(&self.config)?))
            }
        }
    }

    fn open_screen(&self) -> Result<SckStream> {
        let content = SCShareableContent::get()
            .map_err(|error| LuminaError::Capture(format!("SCK shareable content: {error}")))?;
        let display_id = self
            .config
            .display_name
            .as_deref()
            .and_then(|name| name.strip_prefix("cgdisplay:"))
            .and_then(|id| id.parse::<u32>().ok())
            .ok_or_else(|| {
                LuminaError::Capture("invalid ScreenCaptureKit display identity".into())
            })?;
        let displays = content.displays();
        let display = displays
            .iter()
            .find(|display| display.display_id() == display_id)
            .ok_or_else(|| LuminaError::Capture("selected SCK display unavailable".into()))?;
        let filter = SCContentFilter::create()
            .with_display(display)
            .with_excluding_windows(&[])
            .build()
            .map_err(|error| LuminaError::Capture(format!("SCK content filter: {error}")))?;

        let config = |format| {
            SCStreamConfiguration::new()
                .with_width(display.width())
                .with_height(display.height())
                .with_pixel_format(format)
                .with_shows_cursor(self.config.show_cursor)
        };
        match SckStream::start(&filter, &config(SckPixelFormat::YCbCr_420v)) {
            Ok(stream) => {
                info!("ScreenCaptureKit capture using NV12 (YCbCr 420v)");
                Ok(stream)
            }
            Err(error) => {
                warn!("SCK NV12 capture failed ({error}); retrying with BGRA");
                let stream = SckStream::start(&filter, &config(SckPixelFormat::BGRA))?;
                info!("ScreenCaptureKit capture using BGRA fallback");
                Ok(stream)
            }
        }
    }
}

impl SckStream {
    fn start(filter: &SCContentFilter, config: &SCStreamConfiguration) -> Result<Self> {
        let slot = Arc::new(FrameSlot {
            latest: Mutex::new(None),
        });
        let handler = SckFrameHandler { slot: slot.clone() };
        let mut stream = SCStream::new(filter, config)
            .map_err(|error| LuminaError::Capture(format!("SCK stream: {error}")))?;
        stream
            .add_output_handler(handler, SCStreamOutputType::Screen)
            .map_err(|error| LuminaError::Capture(format!("SCK screen output: {error}")))?;
        stream
            .start_capture()
            .map_err(|error| LuminaError::Capture(format!("SCK start_capture: {error}")))?;
        Ok(Self { slot, stream })
    }

    fn capture_frame(&mut self) -> Result<CapturedFrame> {
        for _ in 0..80 {
            if let Some(frame) = self.slot.latest.lock().take() {
                return Ok(frame);
            }
            thread::sleep(Duration::from_millis(1));
        }
        Err(LuminaError::Capture(
            "timed out waiting for ScreenCaptureKit frame".into(),
        ))
    }
}

impl Drop for SckStream {
    fn drop(&mut self) {
        if let Err(error) = self.stream.stop_capture() {
            warn!("ScreenCaptureKit capture did not stop cleanly: {error}");
        }
    }
}

impl CaptureBackend for SckBackend {
    fn active_output_name(&self) -> Option<&str> {
        self.config.display_name.as_deref()
    }

    fn active_display_index(&self) -> Option<usize> {
        match &self.source {
            Some(CaptureSource::Scrap(fallback)) => fallback.active_display_index(),
            _ => Some(self.config.display_index),
        }
    }

    fn capture_frame(&mut self) -> Result<CapturedFrame> {
        let source = match self.source.as_mut() {
            Some(source) => source,
            None => self.source.insert(self.open_source()?),
        };
        match source {
            CaptureSource::Screen(screen) => screen.capture_frame(),
            CaptureSource::Scrap(fallback) => fallback.capture_frame(),
        }
    }

    fn pause(&mut self) {
        // Dropping the stream stops capture and detaches its frame slot. Even
        // a callback already in flight cannot publish into the resumed stream.
        self.source = None;
    }
}

fn cm_time_to_micros(value: i64, timescale: i32) -> u64 {
    if value < 0 || timescale <= 0 {
        return now_micros();
    }
    let micros = (value as f64 / f64::from(timescale)) * 1_000_000.0;
    if !micros.is_finite() || micros >= u64::MAX as f64 {
        return now_micros();
    }
    micros as u64
}

fn now_micros() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_micros()
        .min(u64::MAX as u128) as u64
}

#[cfg(test)]
mod tests {
    use super::{cm_time_to_micros, now_micros};

    #[test]
    fn cm_time_to_micros_converts_valid_core_media_times() {
        assert_eq!(cm_time_to_micros(1_500, 600), 2_500_000);
        assert_eq!(cm_time_to_micros(0, 600), 0);
    }

    #[test]
    fn cm_time_to_micros_falls_back_for_invalid_or_out_of_range_times() {
        for (value, timescale) in [(-1, 600), (1, 0), (1, -600), (i64::MAX, 1)] {
            let before = now_micros().saturating_sub(1_000);
            let converted = cm_time_to_micros(value, timescale);
            let after = now_micros().saturating_add(1_000);
            assert!(
                (before..=after).contains(&converted),
                "{value}/{timescale} did not fall back near now: {converted} not in {before}..={after}"
            );
        }
    }

    #[test]
    fn now_micros_returns_a_unix_timestamp_without_panicking() {
        assert!(now_micros() > 0);
    }
}
