//! Windows DXGI Desktop Duplication capture (via scrap).
//!
//! Explicit backend so Windows builds log the GPU capture path and can evolve
//! toward texture-handle zero-copy without changing the cross-platform API.

use lumina_core::error::Result;
use tracing::info;

use crate::frame::CapturedFrame;
use crate::pipeline::CaptureConfig;

use super::scrap::ScrapBackend;
use super::CaptureBackend;

pub struct DxgiBackend {
    inner: ScrapBackend,
}

impl DxgiBackend {
    pub fn new(config: &CaptureConfig) -> Result<Self> {
        let inner = ScrapBackend::new(config)?;
        info!(
            "DXGI Desktop Duplication capture active for display {}",
            config.display_index
        );
        Ok(Self { inner })
    }
}

impl CaptureBackend for DxgiBackend {
    fn capture_frame(&mut self) -> Result<CapturedFrame> {
        self.inner.capture_frame()
    }
}
