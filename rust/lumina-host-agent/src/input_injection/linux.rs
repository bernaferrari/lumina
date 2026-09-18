use super::{enigo_platform, uinput::UInputBackend};
use std::io;
use tracing::warn;

pub(super) enum InputInjector {
    X11(Box<enigo_platform::InputInjector>),
    Wayland(UInputBackend),
}
impl InputInjector {
    pub(super) fn new() -> io::Result<Self> {
        let wayland = std::env::var_os("WAYLAND_DISPLAY").is_some_and(|v| !v.is_empty())
            || std::env::var("XDG_SESSION_TYPE").is_ok_and(|v| v.eq_ignore_ascii_case("wayland"));
        if !wayland {
            return Ok(Self::X11(Box::new(enigo_platform::InputInjector::new()?)));
        }
        UInputBackend::new().map(Self::Wayland).map_err(|error| {
            warn!("uinput initialization failed: {error}; run --doctor in the desktop session");
            error
        })
    }
    pub(super) fn move_mouse(&mut self, x: i32, y: i32, w: u32, h: u32) {
        match self {
            Self::X11(backend) => backend.move_mouse(x, y, w, h),
            Self::Wayland(backend) => {
                if let Err(error) = backend.move_absolute(x, y, w, h) {
                    warn!("uinput move failed: {error}");
                }
            }
        }
    }
    pub(super) fn button(&mut self, button: u32, pressed: bool) {
        match self {
            Self::X11(backend) => backend.button(button, pressed),
            Self::Wayland(backend) => {
                if let Err(error) = backend.button(button, pressed) {
                    warn!("uinput button failed: {error}");
                }
            }
        }
    }
    pub(super) fn scroll(&mut self, dx: i32, dy: i32) {
        match self {
            Self::X11(backend) => backend.scroll(dx, dy),
            Self::Wayland(backend) => {
                if let Err(error) = backend.scroll(dx, dy) {
                    warn!("uinput scroll failed: {error}");
                }
            }
        }
    }
    pub(super) fn key(&mut self, code: u32, pressed: bool) {
        match self {
            Self::X11(backend) => backend.key(code, pressed),
            Self::Wayland(backend) => {
                if let Err(error) = backend.key(code, pressed) {
                    warn!("uinput key failed: {error}");
                }
            }
        }
    }
    pub(super) fn key_click(&mut self, code: u32) -> io::Result<()> {
        match self {
            Self::X11(_) => Err(io::Error::new(
                io::ErrorKind::Unsupported,
                "uinput navigation requires a Wayland session",
            )),
            Self::Wayland(backend) => backend.key_click(code),
        }
    }
    pub(super) fn remote_navigation_available() -> bool {
        let wayland = std::env::var_os("WAYLAND_DISPLAY").is_some_and(|value| !value.is_empty())
            || std::env::var("XDG_SESSION_TYPE")
                .is_ok_and(|value| value.eq_ignore_ascii_case("wayland"));
        let hyprland = std::env::var_os("HYPRLAND_INSTANCE_SIGNATURE")
            .is_some_and(|value| !value.is_empty())
            || std::env::var("XDG_CURRENT_DESKTOP").is_ok_and(|desktop| {
                desktop
                    .split(':')
                    .any(|name| name.eq_ignore_ascii_case("hyprland"))
            });
        let hyprland_environment_ready = !hyprland
            || (std::env::var_os("HYPRLAND_INSTANCE_SIGNATURE")
                .is_some_and(|value| !value.is_empty())
                && std::env::var_os("XDG_RUNTIME_DIR").is_some_and(|value| !value.is_empty()));
        wayland && hyprland_environment_ready && UInputBackend::access_available()
    }
    pub(super) fn text(&mut self, text: &str) -> io::Result<()> {
        match self {
            Self::X11(backend) => backend.text(text),
            Self::Wayland(backend) => backend.text(text),
        }
    }
    pub(super) fn paste_text(&mut self, text: &str) -> io::Result<()> {
        match self {
            Self::X11(backend) => backend.paste_text(text),
            Self::Wayland(backend) => backend.paste_text(text),
        }
    }
}
