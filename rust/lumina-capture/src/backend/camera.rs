//! System camera capture source.
//!
//! The host can stream its camera instead of (or alongside) the screen. This
//! module owns the [`CameraBackend`] [`CaptureBackend`] implementation. The
//! actual frame acquisition is platform-specific:
//!
//! - macOS → AVFoundation
//! - Linux → V4L2
//! - Windows → Media Foundation
//! - Android → Camera2 NDK (the Android host service owns capture natively)
//!
//! The platform backends land behind per-target `cfg` arms inside
//! [`CameraBackend::new`] / [`CameraBackend::capture_frame`]. Until they do,
//! both return a clear [`LuminaError::Capture`] so a viewer that selects
//! `--source camera` fails loudly instead of silently hanging on a black
//! stream.

use lumina_core::error::{LuminaError, Result};

use crate::backend::CaptureBackend;
use crate::frame::CapturedFrame;

/// Camera capture configuration. Mirrors the screen [`CaptureConfig`](crate::CaptureConfig)
/// so the encode pipeline can treat screen and camera sources uniformly.
#[derive(Debug, Clone)]
pub struct CameraConfig {
    /// Index into the host camera list (0 = default camera).
    pub device_index: usize,
    /// Target capture framerate.
    pub target_fps: u32,
    /// Preferred frame width (`None` = device default).
    pub width: Option<u32>,
    /// Preferred frame height (`None` = device default).
    pub height: Option<u32>,
}

impl Default for CameraConfig {
    fn default() -> Self {
        Self {
            device_index: 0,
            target_fps: 30,
            width: None,
            height: None,
        }
    }
}

/// A [`CaptureBackend`] that reads frames from a system camera.
///
/// Construction probes the platform camera subsystem; once a platform backend
/// is wired in, [`CameraBackend::new`] opens the device and
/// [`CameraBackend::capture_frame`] yields BGRA frames.
pub struct CameraBackend {
    config: CameraConfig,
}

impl CameraBackend {
    /// Open the configured camera device.
    pub fn new(config: &CameraConfig) -> Result<Self> {
        // TODO(platform): wire AVFoundation (macOS), V4L2 (Linux),
        // Media Foundation (Windows), Camera2 NDK (Android).
        Err(LuminaError::Capture(format!(
            "no camera backend is compiled into this lumina-capture build \
             (requested device index {}). Build with a platform camera backend.",
            config.device_index
        )))
    }
}

impl CaptureBackend for CameraBackend {
    fn capture_frame(&mut self) -> Result<CapturedFrame> {
        // Defensive: if a future platform impl constructs a backend whose device
        // went away mid-session, surface a clear error rather than spinning.
        Err(LuminaError::Capture(format!(
            "camera backend produced no frame (device index {}); \
             the platform camera implementation is not available",
            self.config.device_index
        )))
    }
}
