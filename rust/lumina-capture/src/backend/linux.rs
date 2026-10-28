//! Linux capture selection: direct screencopy on Hyprland, xcap elsewhere.
//!
//! Generic Wayland uses the local bounded xdg-desktop-portal ScreenCast path;
//! Xorg uses xcap's X11 recorder. The caller must not substitute the `scrap`
//! backend when Linux capture fails in a Wayland session: `scrap` is an X11
//! backend on Linux and cannot repair a portal or PipeWire failure.

use std::sync::mpsc::{Receiver, RecvTimeoutError};
use std::time::Duration;

use lumina_core::error::{LuminaError, Result};
use tracing::info;
use xcap::Frame;
use xcap::{Monitor, VideoRecorder};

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
    _recorder: VideoRecorder,
    output_identity: String,
    display_index: usize,
    receiver: Receiver<Frame>,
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
        let (recorder, receiver) = monitor.video_recorder().map_err(map_xcap)?;
        recorder.start().map_err(map_xcap)?;
        Ok(Self {
            _recorder: recorder,
            output_identity,
            display_index,
            receiver,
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
        for _ in 0..8 {
            match self.receiver.recv_timeout(Duration::from_millis(250)) {
                Ok(frame) => {
                    let width = frame.width.max(1);
                    let height = frame.height.max(1);
                    self.width = width;
                    self.height = height;
                    return Ok(CapturedFrame {
                        width,
                        height,
                        stride: width.saturating_mul(4),
                        timestamp_us: now_micros()?,
                        data: frame.raw,
                        format: PixelFormat::Rgba,
                        #[cfg(all(feature = "sck", target_os = "macos"))]
                        pixel_buffer: None,
                    });
                }
                Err(RecvTimeoutError::Timeout) => continue,
                Err(RecvTimeoutError::Disconnected) => {
                    return Err(LuminaError::Capture(
                        "linux capture stream disconnected".into(),
                    ));
                }
            }
        }
        Err(LuminaError::Capture(
            "timed out waiting for linux capture frame".into(),
        ))
    }
}

fn map_xcap(error: xcap::XCapError) -> LuminaError {
    LuminaError::Capture(error.to_string())
}

fn now_micros() -> Result<u64> {
    crate::capture_clock::now_micros()
}
