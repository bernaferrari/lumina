#[cfg(all(not(target_os = "android"), feature = "sck", target_os = "macos"))]
mod sck;

#[cfg(all(target_os = "windows", not(target_os = "android")))]
mod dxgi;

#[cfg(any(target_os = "linux", test))]
mod latest;
#[cfg(all(target_os = "linux", not(target_os = "android")))]
mod linux;
#[cfg(any(target_os = "linux", test))]
pub(crate) mod linux_session;
#[cfg(any(target_os = "linux", test))]
pub(crate) mod output_identity;
#[cfg(all(target_os = "linux", not(target_os = "android")))]
mod wayland_portal;
#[cfg(all(target_os = "linux", not(target_os = "android")))]
pub(crate) mod wlr;
#[cfg(all(target_os = "linux", not(target_os = "android")))]
mod wlr_shm;

#[cfg(not(any(target_os = "android", target_os = "ios")))]
mod native_scrap;
#[cfg(not(any(target_os = "android", target_os = "ios")))]
mod scrap;

#[cfg(feature = "test-pattern")]
pub mod test_pattern;

#[cfg(any(target_os = "android", target_os = "ios"))]
use lumina_core::error::LuminaError;
use lumina_core::error::Result;

use crate::frame::CapturedFrame;
use crate::pipeline::CaptureConfig;

#[derive(Clone, Copy, Debug)]
pub struct CaptureTiming {
    pub source_us: u64,
    pub queue_us: u64,
}

pub trait CaptureBackend {
    fn capture_frame(&mut self) -> Result<CapturedFrame>;

    /// Park any producer and discard pending pixels when no viewer needs them.
    fn pause(&mut self) {}

    /// Timings belonging to the last returned frame, when capture overlaps
    /// its consumer. Synchronous backends use the caller's elapsed time.
    fn last_frame_timing(&self) -> Option<CaptureTiming> {
        None
    }

    /// Return the current native display index when the backend can observe
    /// that output re-enumeration changed it.  Most backends are index-bound
    /// and therefore have no recovery metadata to report.
    fn active_display_index(&self) -> Option<usize> {
        None
    }

    fn active_output_name(&self) -> Option<&str> {
        None
    }

    fn selected_output_available(&self) -> Option<bool> {
        None
    }
}

#[cfg(feature = "test-pattern")]
pub use test_pattern::{TestPattern, TestPatternBackend};

pub fn create(config: &CaptureConfig) -> Result<Box<dyn CaptureBackend>> {
    #[cfg(any(target_os = "android", target_os = "ios"))]
    {
        let _ = config;
        return Err(LuminaError::Capture(
            "native screen capture is owned by the platform host service, not lumina-capture"
                .into(),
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
                // `scrap` uses the X11 capture path on Linux. Falling back to it
                // from a Wayland session hides the actual portal/PipeWire error
                // and can hang or fail while trying to connect to XWayland.
                if linux_session::session_from_env() == linux_session::LinuxSession::Wayland
                    || linux_session::is_hyprland_session()
                {
                    tracing::error!("Wayland capture failed; refusing X11 fallback: {error}");
                    return Err(error);
                }
                tracing::warn!("X11 capture failed ({error}); falling back to scrap");
            }
        }
    }

    #[cfg(all(
        not(any(target_os = "android", target_os = "ios")),
        not(target_os = "windows"),
        any(not(feature = "sck"), not(target_os = "macos"))
    ))]
    {
        let backend = scrap::ScrapBackend::new(config)?;
        Ok(Box::new(backend))
    }
}
