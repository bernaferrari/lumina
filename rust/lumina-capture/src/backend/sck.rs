//! macOS ScreenCaptureKit backend (feature `sck`).
//!
//! Full SCK stream wiring lands here; today we delegate to scrap so hosts keep working
//! while the HW capture path is built out behind the same `CaptureBackend` trait.

use lumina_core::error::Result;

use crate::frame::CapturedFrame;
use crate::pipeline::CaptureConfig;

use super::scrap::ScrapBackend;
use super::CaptureBackend;

pub struct SckBackend {
    fallback: ScrapBackend,
}

impl SckBackend {
    pub fn new(config: &CaptureConfig) -> Result<Self> {
        Ok(Self {
            fallback: ScrapBackend::new(config)?,
        })
    }
}

impl CaptureBackend for SckBackend {
    fn capture_frame(&mut self) -> Result<CapturedFrame> {
        self.fallback.capture_frame()
    }
}