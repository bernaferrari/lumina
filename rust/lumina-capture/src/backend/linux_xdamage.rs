//! X11 XDamage dirty-region capture for Linux.
//!
//! XDamage is an X11 extension that lets the X server track which regions of a
//! window changed since the last query — for free, at the protocol level —
//! avoiding the per-frame software tile diff in [`crate::diff`]. This module is
//! the integration seam: [`XDamageBackend`] probes for an X11 session and, when
//! one is present, would create a Damage object on the root window and harvest
//! the changed rectangles via `xcb_get_image`.
//!
//! Wayland portals do not expose damage, so this backend is X11-only. The xcb
//! FFI surface (`xcb_damage_create` / `xcb_damage_subtract` /
//! `xcb_xfixes_fetch_region`) lands next; for now [`XDamageBackend::new`]
//! reports the probe result and returns `Err`, letting [`super`] fall back to
//! the xcap recorder transparently.
//!
//! Gate: Linux + `xdamage` feature.

use lumina_core::error::{LuminaError, Result};

use crate::backend::CaptureBackend;
use crate::frame::CapturedFrame;
use crate::pipeline::CaptureConfig;

/// Whether an X11 session — the only session type XDamage works on — is active.
///
/// XDamage is meaningless under Wayland: Wayland portals do not expose damage,
/// and a Wayland compositor does not run an X server the client can attach a
/// Damage object to (XWayland is a separate, per-app server without root-window
/// damage semantics). So we require `DISPLAY` and reject explicit Wayland.
pub fn probe() -> bool {
    let has_display = std::env::var_os("DISPLAY").is_some();
    // Share xcap's session detection so XDG_SESSION_TYPE=wayland cannot be
    // misclassified as X11 merely because the compositor uses a custom socket.
    let is_wayland =
        super::linux_session::session_from_env() == super::linux_session::LinuxSession::Wayland;
    let x11 = has_display && !is_wayland;
    tracing::info!(
        "XDamage probe: {}",
        if x11 {
            "X11 session detected"
        } else {
            "no X11 session (Wayland or headless)"
        }
    );
    x11
}

/// Screen capture backed by the X11 XDamage + XFixes extensions.
///
/// Constructed from [`super::linux`] when an X11 session is detected. Until the
/// xcb FFI is wired in, [`XDamageBackend::new`] returns `Err` so the caller
/// falls back to the xcap recorder.
pub struct XDamageBackend;

impl XDamageBackend {
    pub fn new(config: &CaptureConfig) -> Result<Self> {
        if !probe() {
            return Err(LuminaError::Capture(
                "XDamage backend unavailable: no X11 session".into(),
            ));
        }
        let _ = config;
        // TODO(xdamage): xcb_connect, xcb_damage_query_version,
        // xcb_xfixes_query_version, xcb_damage_create on the root window.
        tracing::warn!(
            "X11 session present but xcb damage tracking is not yet implemented; \
             falling back to xcap"
        );
        Err(LuminaError::Capture(
            "XDamage capture not yet implemented; falling back to xcap".into(),
        ))
    }
}

impl CaptureBackend for XDamageBackend {
    fn capture_frame(&mut self) -> Result<CapturedFrame> {
        // Unreachable while `new` returns Err; kept for the real implementation.
        Err(LuminaError::Capture(
            "XDamage capture_frame called before initialization".into(),
        ))
    }
}
