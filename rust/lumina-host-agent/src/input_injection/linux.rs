use super::{enigo_platform, uinput::UInputBackend};
use tracing::warn;

pub(super) enum InputInjector {
    X11(Box<enigo_platform::InputInjector>),
    Wayland(Option<UInputBackend>),
}
impl InputInjector {
    pub(super) fn new() -> Self {
        let wayland = std::env::var_os("WAYLAND_DISPLAY").is_some_and(|v| !v.is_empty())
            || std::env::var("XDG_SESSION_TYPE").is_ok_and(|v| v.eq_ignore_ascii_case("wayland"));
        if !wayland {
            return Self::X11(Box::new(enigo_platform::InputInjector::new()));
        }
        Self::Wayland(match UInputBackend::new() {
            Ok(backend) => Some(backend),
            Err(error) => {
                warn!("uinput initialization failed: {error}; run --doctor in the desktop session");
                None
            }
        })
    }
    pub(super) fn move_mouse(&mut self, x: i32, y: i32, w: u32, h: u32) {
        match self {
            Self::X11(backend) => backend.move_mouse(x, y, w, h),
            Self::Wayland(Some(backend)) => {
                if let Err(error) = backend.move_absolute(x, y, w, h) {
                    warn!("uinput move failed: {error}");
                }
            }
            Self::Wayland(None) => {}
        }
    }
    pub(super) fn button(&mut self, button: u32, pressed: bool) {
        match self {
            Self::X11(backend) => backend.button(button, pressed),
            Self::Wayland(Some(backend)) => {
                if let Err(error) = backend.button(button, pressed) {
                    warn!("uinput button failed: {error}");
                }
            }
            Self::Wayland(None) => {}
        }
    }
    pub(super) fn scroll(&mut self, dx: i32, dy: i32) {
        match self {
            Self::X11(backend) => backend.scroll(dx, dy),
            Self::Wayland(Some(backend)) => {
                if let Err(error) = backend.scroll(dx, dy) {
                    warn!("uinput scroll failed: {error}");
                }
            }
            Self::Wayland(None) => {}
        }
    }
    pub(super) fn key(&mut self, code: u32, pressed: bool) {
        match self {
            Self::X11(backend) => backend.key(code, pressed),
            Self::Wayland(Some(backend)) => {
                if let Err(error) = backend.key(code, pressed) {
                    warn!("uinput key failed: {error}");
                }
            }
            Self::Wayland(None) => {}
        }
    }
    pub(super) fn text(&mut self, text: &str) {
        match self {
            Self::X11(backend) => backend.text(text),
            Self::Wayland(Some(backend)) => {
                if let Err(error) = backend.text(text) {
                    warn!("uinput text failed: {error}");
                }
            }
            Self::Wayland(None) => {}
        }
    }
    pub(super) fn paste_text(&mut self, text: &str) {
        match self {
            Self::X11(backend) => backend.paste_text(text),
            Self::Wayland(Some(backend)) => {
                if let Err(error) = backend.paste_text(text) {
                    warn!("uinput paste failed: {error}");
                }
            }
            Self::Wayland(None) => {}
        }
    }
}
