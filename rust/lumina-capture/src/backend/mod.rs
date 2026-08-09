#[cfg(all(not(target_os = "android"), feature = "sck", target_os = "macos"))]
mod sck;

#[cfg(all(target_os = "windows", not(target_os = "android")))]
mod dxgi;

#[cfg(all(target_os = "linux", not(target_os = "android")))]
mod linux;
#[cfg(all(target_os = "linux", feature = "xdamage"))]
mod linux_xdamage;

#[cfg(not(target_os = "android"))]
mod scrap;

#[cfg(feature = "camera")]
pub mod camera;

#[cfg(target_os = "android")]
use lumina_core::error::LuminaError;
use lumina_core::error::Result;

use crate::frame::CapturedFrame;
use crate::pipeline::CaptureConfig;

pub trait CaptureBackend {
    fn capture_frame(&mut self) -> Result<CapturedFrame>;
}

#[cfg(feature = "camera")]
pub use camera::{CameraBackend, CameraConfig};

pub fn create(config: &CaptureConfig) -> Result<Box<dyn CaptureBackend>> {
    #[cfg(target_os = "android")]
    {
        let _ = config;
        return Err(LuminaError::Capture(
            "native screen capture is owned by the Android host service, not lumina-capture".into(),
        ));
    }

    #[cfg(all(not(target_os = "android"), feature = "sck", target_os = "macos"))]
    {
        let backend = sck::SckBackend::new(config)?;
        Ok(Box::new(backend))
    }

    #[cfg(all(target_os = "windows", not(target_os = "android")))]
    {
        let backend = dxgi::DxgiBackend::new(config)?;
        Ok(Box::new(backend))
    }

    #[cfg(all(target_os = "linux", not(target_os = "android")))]
    {
        match linux::create(config) {
            Ok(backend) => return Ok(backend),
            Err(error) => {
                tracing::warn!("linux capture failed ({error}); falling back to X11 scrap");
            }
        }
    }

    #[cfg(all(
        not(target_os = "android"),
        not(target_os = "windows"),
        any(not(feature = "sck"), not(target_os = "macos"))
    ))]
    {
        let backend = scrap::ScrapBackend::new(config)?;
        Ok(Box::new(backend))
    }
}
