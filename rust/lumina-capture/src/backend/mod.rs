#[cfg(not(target_os = "android"))]
mod scrap;

use lumina_core::error::{LuminaError, Result};

use crate::frame::CapturedFrame;
use crate::pipeline::CaptureConfig;

pub trait CaptureBackend {
    fn capture_frame(&mut self) -> Result<CapturedFrame>;
}

pub fn create(config: &CaptureConfig) -> Result<Box<dyn CaptureBackend>> {
    #[cfg(not(target_os = "android"))]
    {
        let backend = scrap::ScrapBackend::new(config)?;
        return Ok(Box::new(backend));
    }
    #[cfg(target_os = "android")]
    {
        let _ = config;
        Err(LuminaError::Capture(
            "native screen capture is owned by the Android host service, not lumina-capture".into(),
        ))
    }
}