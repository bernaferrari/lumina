//! Linux capture selection: direct screencopy on Hyprland, xcap elsewhere.
//!
//! Generic Wayland uses the local bounded xdg-desktop-portal ScreenCast path;
//! Xorg uses xcap's X11 recorder. The caller must not substitute the `scrap`
//! backend when Linux capture fails in a Wayland session: `scrap` is an X11
//! backend on Linux and cannot repair a portal or PipeWire failure.

use lumina_core::error::{LuminaError, Result};
use tracing::info;
use xcap::Monitor;

use crate::frame::{CapturedFrame, PixelFormat};
use crate::pipeline::CaptureConfig;

use super::linux_session::{self, LinuxSession};
use super::CaptureBackend;

/// Detect Wayland conservatively so a custom socket never permits X11 fallback.
pub(crate) fn session_from_env() -> LinuxSession {
    linux_session::session_from_env()
}

pub(crate) fn is_wayland_session() -> bool {
    session_from_env() == LinuxSession::Wayland
}

/// Use direct screencopy on Hyprland. Generic Wayland uses the portal backend;
/// X11 uses xcap's recorder, with dirty regions found by the software tile
/// diff in [`crate::diff`].
pub fn create(config: &CaptureConfig) -> Result<Box<dyn CaptureBackend>> {
    if super::linux_session::is_hyprland_session() {
        info!("Linux capture via direct wlroots screencopy (Hyprland)");
        let config = config.clone();
        return super::latest::LatestCapture::open(config.target_fps, move |cancelled| {
            super::wlr::WlrBackend::new(&config, cancelled)
        })
        .map(|backend| Box::new(backend) as Box<dyn CaptureBackend>);
    }
    if is_wayland_session() {
        return super::wayland_portal::WaylandPortalBackend::new(config)
            .map(|backend| Box::new(backend) as Box<dyn CaptureBackend>);
    }
    LinuxBackend::new(config).map(|backend| Box::new(backend) as Box<dyn CaptureBackend>)
}

pub struct LinuxBackend {
    monitor: Monitor,
    output_identity: String,
    display_index: usize,
    width: u32,
    height: u32,
}

impl LinuxBackend {
    pub fn new(config: &CaptureConfig) -> Result<Self> {
        let monitors = Monitor::all().map_err(map_xcap)?;
        let (display_index, monitor) = match config.display_name.as_deref() {
            Some(identity) => monitors
                .into_iter()
                .enumerate()
                .find(|(_, monitor)| monitor.name().ok().as_deref() == Some(identity)),
            None => monitors.into_iter().enumerate().nth(config.display_index),
        }
        .ok_or_else(|| LuminaError::Capture("selected X11 capture output is unavailable".into()))?;
        let output_identity = monitor.name().map_err(map_xcap)?;
        let width = monitor.width().map_err(map_xcap)?;
        let height = monitor.height().map_err(map_xcap)?;
        let session = match session_from_env() {
            LinuxSession::Wayland => "Wayland (PipeWire portal)",
            LinuxSession::X11 => "X11",
        };
        info!(
            "Linux capture via xcap ({session}) display {} — {width}x{height}",
            config.display_index
        );
        Ok(Self {
            monitor,
            output_identity,
            display_index,
            width,
            height,
        })
    }
}

impl CaptureBackend for LinuxBackend {
    fn active_output_name(&self) -> Option<&str> {
        Some(&self.output_identity)
    }
    fn active_display_index(&self) -> Option<usize> {
        Some(self.display_index)
    }

    fn capture_frame(&mut self) -> Result<CapturedFrame> {
        let image = self.monitor.capture_image().map_err(map_xcap)?;
        self.width = image.width();
        self.height = image.height();
        Ok(CapturedFrame::from_cpu_pixels(
            self.width,
            self.height,
            self.width.saturating_mul(4),
            now_micros()?,
            image.into_raw(),
            PixelFormat::Rgba,
        ))
    }
}

fn map_xcap(error: xcap::XCapError) -> LuminaError {
    LuminaError::Capture(error.to_string())
}

fn now_micros() -> Result<u64> {
    crate::capture_clock::now_micros()
}
