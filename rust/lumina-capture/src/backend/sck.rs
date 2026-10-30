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

        let format = pixel_format_from_cv(pixel_buffer.pixel_format());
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
    slot: Arc<FrameSlot>,
    output_identity: String,
    display_index: usize,
    stream: Option<SCStream>,
    fallback: Option<ScrapBackend>,
}

impl SckBackend {
    pub fn new(config: &CaptureConfig) -> Result<Self> {
        match Self::try_sck(config) {
            Ok(backend) => {
                info!(
                    "ScreenCaptureKit capture active for display {}",
                    config.display_index
                );
                Ok(backend)
            }
            Err(error) => {
                warn!("ScreenCaptureKit unavailable ({error}); falling back to scrap");
                Ok(Self {
                    slot: Arc::new(FrameSlot {
                        latest: Mutex::new(None),
                    }),
                    output_identity: String::new(),
                    display_index: config.display_index,
                    stream: None,
                    fallback: Some(ScrapBackend::new(config)?),
                })
            }
        }
    }

    fn stream_configuration(width: u32, height: u32, show_cursor: bool) -> SCStreamConfiguration {
        SCStreamConfiguration::new()
            .with_width(width)
            .with_height(height)
            .with_pixel_format(SckPixelFormat::YCbCr_420v)
            .with_shows_cursor(show_cursor)
    }

    fn try_sck(config: &CaptureConfig) -> Result<Self> {
        let content = SCShareableContent::get()
            .map_err(|error| LuminaError::Capture(format!("SCK shareable content: {error}")))?;
        let native = crate::native_geometry::list_native_displays()?;
        let selected = crate::native_geometry::selected_native_display(
            &native,
            config.display_name.as_deref(),
            config.display_index,
        )
        .ok_or_else(|| LuminaError::Capture("selected SCK display geometry unavailable".into()))?;
        let displays = content.displays();
        let display = displays
            .iter()
            .find(|display| format!("cgdisplay:{}", display.display_id()) == selected.identity)
            .ok_or_else(|| {
                LuminaError::Capture(format!(
                    "SCK selected output {} unavailable",
                    selected.identity
                ))
            })?;

        let output_identity = format!("cgdisplay:{}", display.display_id());
        let width = display.width();
        let height = display.height();
        let filter = SCContentFilter::create()
            .with_display(display)
            .with_excluding_windows(&[])
            .build()
            .map_err(|error| LuminaError::Capture(format!("SCK content filter: {error}")))?;

        let stream_config = Self::stream_configuration(width, height, config.show_cursor);

        let slot = Arc::new(FrameSlot {
            latest: Mutex::new(None),
        });
        let handler = SckFrameHandler { slot: slot.clone() };

        let mut stream = SCStream::new(&filter, &stream_config)
            .map_err(|error| LuminaError::Capture(format!("SCK stream: {error}")))?;
        stream
            .add_output_handler(handler, SCStreamOutputType::Screen)
            .map_err(|error| LuminaError::Capture(format!("SCK screen output: {error}")))?;
        if let Err(nv12_error) = stream.start_capture() {
            warn!("SCK NV12 capture failed ({nv12_error}); retrying with BGRA");
            let bgra_config = SCStreamConfiguration::new()
                .with_width(width)
                .with_height(height)
                .with_pixel_format(SckPixelFormat::BGRA)
                .with_shows_cursor(config.show_cursor);
            let bgra_handler = SckFrameHandler { slot: slot.clone() };
            let mut stream = SCStream::new(&filter, &bgra_config)
                .map_err(|error| LuminaError::Capture(format!("SCK BGRA stream: {error}")))?;
            stream
                .add_output_handler(bgra_handler, SCStreamOutputType::Screen)
                .map_err(|error| LuminaError::Capture(format!("SCK BGRA output: {error}")))?;
            stream
                .start_capture()
                .map_err(|error| LuminaError::Capture(format!("SCK start_capture: {error}")))?;
            info!("ScreenCaptureKit capture using BGRA fallback");
            return Ok(Self {
                slot,
                output_identity,
                display_index: selected.info.index,
                stream: Some(stream),
                fallback: None,
            });
        }
        info!("ScreenCaptureKit capture using NV12 (YCbCr 420v)");

        Ok(Self {
            slot,
            output_identity,
            display_index: selected.info.index,
            stream: Some(stream),
            fallback: None,
        })
    }
}

impl CaptureBackend for SckBackend {
    fn active_output_name(&self) -> Option<&str> {
        self.fallback
            .as_ref()
            .and_then(|fallback| fallback.active_output_name())
            .or(Some(&self.output_identity))
    }
    fn active_display_index(&self) -> Option<usize> {
        self.fallback
            .as_ref()
            .and_then(|fallback| fallback.active_display_index())
            .or(Some(self.display_index))
    }

    fn capture_frame(&mut self) -> Result<CapturedFrame> {
        if let Some(fallback) = self.fallback.as_mut() {
            return fallback.capture_frame();
        }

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

impl Drop for SckBackend {
    fn drop(&mut self) {
        if let Some(stream) = self.stream.as_mut() {
            let _ = stream.stop_capture();
        }
    }
}

fn cm_time_to_micros(value: i64, timescale: i32) -> u64 {
    if timescale <= 0 {
        return now_micros();
    }
    let micros = (value as f64 / f64::from(timescale)) * 1_000_000.0;
    u64::try_from(micros as i64).unwrap_or_else(|_| now_micros())
}

fn now_micros() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .expect("clock after epoch")
        .as_micros()
        .min(u64::MAX as u128) as u64
}
