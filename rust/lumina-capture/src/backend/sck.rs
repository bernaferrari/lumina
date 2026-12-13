//! macOS ScreenCaptureKit backend (feature `sck`).
//!
//! GPU-accelerated display capture via Apple's ScreenCaptureKit. Falls back to
//! scrap when permission is denied or the stream fails to start.

use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use lumina_core::error::{LuminaError, Result};
use parking_lot::{Condvar, Mutex};
use screencapturekit::SCFrameStatus;
use screencapturekit::prelude::*;
use screencapturekit::stream::configuration::pixel_format::PixelFormat as SckPixelFormat;
use tracing::{info, warn};

use crate::frame::{CapturedFrame, PixelFormat, pixel_format_from_cv};
use crate::pipeline::CaptureConfig;

use super::CaptureBackend;
use super::scrap::ScrapBackend;

#[derive(Default)]
struct FrameSlot {
    state: Mutex<FrameState>,
    changed: Condvar,
}

#[derive(Default)]
enum FrameState {
    #[default]
    Waiting,
    Ready {
        frame: CapturedFrame,
        observed: Instant,
        fresh: bool,
    },
    Stopped(String),
}

impl FrameSlot {
    fn publish(&self, frame: CapturedFrame) {
        let mut state = self.state.lock();
        if !matches!(*state, FrameState::Stopped(_)) {
            *state = FrameState::Ready {
                frame,
                observed: Instant::now(),
                fresh: true,
            };
            self.changed.notify_one();
        }
    }

    fn stop(&self, reason: String) {
        *self.state.lock() = FrameState::Stopped(reason);
        self.changed.notify_one();
    }

    fn handle_status(&self, status: SCFrameStatus) -> bool {
        match status {
            SCFrameStatus::Complete | SCFrameStatus::Started => return true,
            SCFrameStatus::Idle => {
                // An idle sample is a heartbeat, often without a pixel buffer.
                if let FrameState::Ready { observed, .. } = &mut *self.state.lock() {
                    *observed = Instant::now();
                }
            }
            SCFrameStatus::Stopped => self.stop("ScreenCaptureKit stream stopped".into()),
            _ => {
                // Never replay the previous desktop while blanked or suspended.
                let mut state = self.state.lock();
                if !matches!(*state, FrameState::Stopped(_)) {
                    *state = FrameState::Waiting;
                }
            }
        }
        false
    }

    fn capture(&self, first_wait: Duration, next_wait: Duration) -> Result<CapturedFrame> {
        let mut state = self.state.lock();
        let wait = if matches!(*state, FrameState::Waiting) {
            first_wait
        } else {
            next_wait
        };
        let deadline = Instant::now() + wait;
        loop {
            match &mut *state {
                FrameState::Stopped(reason) => return Err(LuminaError::Capture(reason.clone())),
                FrameState::Ready {
                    frame,
                    observed,
                    fresh,
                } if *fresh || Instant::now() >= deadline => {
                    // A silent callback queue is different from explicit idle samples.
                    if observed.elapsed() >= Duration::from_secs(5) {
                        return Err(LuminaError::Capture(
                            "ScreenCaptureKit callbacks stalled".into(),
                        ));
                    }
                    if !*fresh {
                        // Keep duplicate PTS ordered on the native sample timeline.
                        frame.timestamp_us = frame.timestamp_us.saturating_add(1);
                    }
                    *fresh = false;
                    return Ok(frame.clone());
                }
                FrameState::Waiting if Instant::now() >= deadline => {
                    return Err(LuminaError::Capture(
                        "timed out waiting for ScreenCaptureKit frame".into(),
                    ));
                }
                _ => {
                    self.changed.wait_until(&mut state, deadline);
                }
            }
        }
    }
}

struct SckFrameHandler {
    slot: Arc<FrameSlot>,
}

impl SCStreamOutputTrait for SckFrameHandler {
    fn did_output_sample_buffer(&self, sample: CMSampleBuffer, of_type: SCStreamOutputType) {
        if of_type != SCStreamOutputType::Screen {
            return;
        }
        if let Some(status) = sample.frame_status()
            && !self.slot.handle_status(status)
        {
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

        self.slot.publish(CapturedFrame {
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
        let slot = Arc::new(FrameSlot::default());
        let stopped = slot.clone();
        let delegate = ErrorHandler::new(move |error| {
            stopped.stop(format!("ScreenCaptureKit stream stopped: {error}"));
        });
        let handler = SckFrameHandler { slot: slot.clone() };
        let mut stream = SCStream::new_with_delegate(filter, config, delegate)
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
        self.slot
            .capture(Duration::from_millis(750), Duration::from_millis(80))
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
    use super::*;

    fn frame(timestamp: u64) -> CapturedFrame {
        CapturedFrame::from_cpu_pixels(1, 1, 4, timestamp, vec![0; 4], PixelFormat::Bgra)
    }

    fn read(slot: &FrameSlot) -> Result<CapturedFrame> {
        slot.capture(Duration::ZERO, Duration::ZERO)
    }

    #[test]
    fn idle_requires_real_pixels_and_reuses_them_until_a_new_frame() {
        let slot = FrameSlot::default();
        assert!(!slot.handle_status(SCFrameStatus::Idle));
        assert!(read(&slot).is_err());
        slot.publish(frame(100));
        assert_eq!(read(&slot).unwrap().timestamp_us, 100);
        assert!(!slot.handle_status(SCFrameStatus::Idle));
        assert_eq!(read(&slot).unwrap().timestamp_us, 101);
        slot.publish(frame(500));
        assert_eq!(read(&slot).unwrap().timestamp_us, 500);
    }

    #[test]
    fn blank_and_suspended_discard_pixels_and_stop_is_terminal() {
        let slot = FrameSlot::default();
        for status in [
            SCFrameStatus::Blank,
            SCFrameStatus::Suspended,
            SCFrameStatus::Stopped,
        ] {
            slot.publish(frame(100));
            assert!(read(&slot).is_ok());
            assert!(!slot.handle_status(status));
            assert!(read(&slot).is_err());
        }
        slot.publish(frame(500));
        assert!(read(&slot).unwrap_err().to_string().contains("stopped"));
    }

    #[test]
    fn stream_error_interrupts_the_first_frame_wait() {
        let slot = Arc::new(FrameSlot::default());
        let reader = slot.clone();
        let (send, receive) = std::sync::mpsc::channel();
        let worker = std::thread::spawn(move || {
            let result = reader.capture(Duration::from_secs(5), Duration::ZERO);
            let _ = send.send(result);
        });
        std::thread::sleep(Duration::from_millis(10));
        slot.stop("screen disconnected".into());
        let error = receive
            .recv_timeout(Duration::from_secs(1))
            .unwrap()
            .unwrap_err();
        assert!(error.to_string().contains("screen disconnected"));
        worker.join().unwrap();
    }

    #[test]
    fn silent_callbacks_expire_but_idle_heartbeats_are_healthy() {
        let slot = FrameSlot::default();
        slot.publish(frame(100));
        if let FrameState::Ready { observed, .. } = &mut *slot.state.lock() {
            *observed -= Duration::from_secs(6);
        }
        assert!(read(&slot).is_err());
        slot.handle_status(SCFrameStatus::Idle);
        assert!(read(&slot).is_ok());
        slot.stop("permission revoked".into());
        assert!(
            read(&slot)
                .unwrap_err()
                .to_string()
                .contains("permission revoked")
        );
    }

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
