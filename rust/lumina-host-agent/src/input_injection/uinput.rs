//! Linux uinput backend for Wayland compositors (including Hyprland).
//!
//! The process only needs write access to `/dev/uinput` (normally granted by
//! the distro's `input`/`uinput` group); no compositor or root process is
//! required. Windows virtual-key values are deliberately mapped to Linux
//! evdev key codes here instead of relying on the current keyboard layout.

use evdev::{
    uinput::VirtualDevice, AbsInfo, AbsoluteAxisCode, AttributeSet, InputEvent, KeyCode,
    RelativeAxisCode, UinputAbsSetup,
};
use serde_json::Value;
use std::{
    io::{self, ErrorKind, Read, Write},
    os::unix::net::UnixStream,
    path::PathBuf,
    sync::atomic::{AtomicU64, Ordering},
    time::{Duration, Instant},
};

const ABS_MAX: i32 = 65_535;
const HYPRLAND_READY_TIMEOUT: Duration = Duration::from_secs(2);
static DEVICE_COUNTER: AtomicU64 = AtomicU64::new(1);

/// A virtual keyboard and pointer backed by one uinput device.
pub struct UInputBackend {
    device: VirtualDevice,
    held_keys: Vec<KeyCode>,
    held_buttons: Vec<KeyCode>,
}

impl UInputBackend {
    /// Create the virtual input device. Failure is returned, rather than
    /// silently falling back to an unreliable desktop clipboard or layout.
    pub fn new() -> io::Result<Self> {
        let device_name = format!(
            "luminaflex-remote-input-p{}-n{}",
            std::process::id(),
            DEVICE_COUNTER.fetch_add(1, Ordering::Relaxed)
        );
        let keys: AttributeSet<KeyCode> = (0..256)
            .filter_map(map_windows_vk)
            .chain([KeyCode::BTN_LEFT, KeyCode::BTN_RIGHT, KeyCode::BTN_MIDDLE])
            .collect();
        let relative: AttributeSet<RelativeAxisCode> =
            [RelativeAxisCode::REL_HWHEEL, RelativeAxisCode::REL_WHEEL]
                .into_iter()
                .collect();
        let pointer_x = UinputAbsSetup::new(
            AbsoluteAxisCode::ABS_X,
            AbsInfo::new(0, 0, ABS_MAX, 0, 0, 0),
        );
        let pointer_y = UinputAbsSetup::new(
            AbsoluteAxisCode::ABS_Y,
            AbsInfo::new(0, 0, ABS_MAX, 0, 0, 0),
        );
        let device = VirtualDevice::builder()?
            .name(device_name.as_bytes())
            .with_keys(&keys)?
            .with_relative_axes(&relative)?
            .with_absolute_axis(&pointer_x)?
            .with_absolute_axis(&pointer_y)?
            .build()?;
        wait_for_hyprland_device(&device_name)?;
        Ok(Self {
            device,
            held_keys: Vec::new(),
            held_buttons: Vec::new(),
        })
    }

    pub fn move_absolute(
        &mut self,
        x: i32,
        y: i32,
        display_width: u32,
        display_height: u32,
    ) -> io::Result<()> {
        let x = scale_absolute(x, display_width);
        let y = scale_absolute(y, display_height);
        self.emit(&[
            InputEvent::new(evdev::EventType::ABSOLUTE.0, AbsoluteAxisCode::ABS_X.0, x),
            InputEvent::new(evdev::EventType::ABSOLUTE.0, AbsoluteAxisCode::ABS_Y.0, y),
        ])
    }

    pub fn button(&mut self, button: u32, pressed: bool) -> io::Result<()> {
        let code = match button {
            0 => KeyCode::BTN_LEFT,
            1 => KeyCode::BTN_RIGHT,
            2 => KeyCode::BTN_MIDDLE,
            _ => return Err(unsupported(format!("mouse button {button}"))),
        };
        self.emit(&[InputEvent::new(
            evdev::EventType::KEY.0,
            code.0,
            pressed as i32,
        )])?;
        track(&mut self.held_buttons, code, pressed);
        Ok(())
    }

    pub fn scroll(&mut self, dx: i32, dy: i32) -> io::Result<()> {
        let mut events = Vec::with_capacity(2);
        if dx != 0 {
            events.push(InputEvent::new(
                evdev::EventType::RELATIVE.0,
                RelativeAxisCode::REL_HWHEEL.0,
                dx,
            ));
        }
        if dy != 0 {
            events.push(InputEvent::new(
                evdev::EventType::RELATIVE.0,
                RelativeAxisCode::REL_WHEEL.0,
                // Enigo's positive vertical delta means down. evdev's
                // REL_WHEEL convention is positive up, so invert it here.
                wheel_delta(dy),
            ));
        }
        if events.is_empty() {
            Ok(())
        } else {
            self.emit(&events)
        }
    }

    pub fn key(&mut self, windows_vk: u32, pressed: bool) -> io::Result<()> {
        let code = map_windows_vk(windows_vk)
            .ok_or_else(|| unsupported(format!("Windows virtual key {windows_vk}")))?;
        let value = key_event_value(&self.held_keys, code, pressed);
        self.emit(&[InputEvent::new(evdev::EventType::KEY.0, code.0, value)])?;
        track(&mut self.held_keys, code, pressed);
        Ok(())
    }

    pub fn text(&mut self, _text: &str) -> io::Result<()> {
        Err(unsupported(
            "Unicode text injection requires a layout-aware backend",
        ))
    }

    pub fn paste_text(&mut self, _text: &str) -> io::Result<()> {
        Err(unsupported(
            "clipboard paste is unavailable in the uinput backend",
        ))
    }

    fn emit(&mut self, events: &[InputEvent]) -> io::Result<()> {
        self.device.emit(events)
    }
}

/// Wait for Hyprland to register the uinput node before allowing the first
/// event through. This is conditional on the Hyprland instance environment;
/// other Wayland compositors retain the normal uinput behavior.
fn wait_for_hyprland_device(name: &str) -> io::Result<()> {
    let Some(signature) = std::env::var_os("HYPRLAND_INSTANCE_SIGNATURE").filter(|s| !s.is_empty())
    else {
        if std::env::var("XDG_CURRENT_DESKTOP").is_ok_and(|desktop| {
            desktop
                .split(':')
                .any(|name| name.eq_ignore_ascii_case("hyprland"))
        }) {
            return Err(io::Error::new(
                ErrorKind::NotFound,
                "Hyprland input requires HYPRLAND_INSTANCE_SIGNATURE from the desktop session",
            ));
        }
        return Ok(());
    };
    let runtime = std::env::var_os("XDG_RUNTIME_DIR").ok_or_else(|| {
        io::Error::new(
            ErrorKind::NotFound,
            "Hyprland uinput readiness requires XDG_RUNTIME_DIR",
        )
    })?;
    let socket = PathBuf::from(runtime)
        .join("hypr")
        .join(signature)
        .join(".socket.sock");
    let deadline = Instant::now() + HYPRLAND_READY_TIMEOUT;
    let mut last_error = None;
    while Instant::now() < deadline {
        match hyprland_has_device(&socket, name) {
            Ok(true) => return Ok(()),
            Ok(false) => {}
            Err(error) => last_error = Some(error),
        }
        std::thread::sleep(Duration::from_millis(25));
    }
    Err(last_error.unwrap_or_else(|| {
        io::Error::new(
            ErrorKind::TimedOut,
            format!("Hyprland did not register uinput device {name} within 2 seconds"),
        )
    }))
}

fn hyprland_has_device(socket: &std::path::Path, name: &str) -> io::Result<bool> {
    let mut stream = UnixStream::connect(socket)?;
    stream.set_read_timeout(Some(Duration::from_millis(100)))?;
    stream.set_write_timeout(Some(Duration::from_millis(100)))?;
    stream.write_all(b"j/devices")?;
    let mut response = Vec::new();
    let mut chunk = [0u8; 4096];
    let deadline = Instant::now() + Duration::from_millis(100);
    loop {
        if Instant::now() >= deadline || response.len() >= 1_048_576 {
            return Err(io::Error::new(
                ErrorKind::TimedOut,
                "Hyprland device response exceeded its time or size limit",
            ));
        }
        match stream.read(&mut chunk) {
            Ok(0) => break,
            Ok(size) => response.extend_from_slice(&chunk[..size]),
            Err(error)
                if error.kind() == ErrorKind::WouldBlock || error.kind() == ErrorKind::TimedOut =>
            {
                break
            }
            Err(error) => return Err(error),
        }
    }
    let devices: Value = serde_json::from_slice(&response).map_err(|error| {
        io::Error::new(
            ErrorKind::InvalidData,
            format!("invalid Hyprland devices response: {error}"),
        )
    })?;
    Ok(hyprland_device_present(&devices, name))
}

fn hyprland_device_present(devices: &Value, normalized_name: &str) -> bool {
    let keyboard_present = devices
        .get("keyboards")
        .and_then(Value::as_array)
        .is_some_and(|items| {
            items.iter().any(|item| {
                item.get("name")
                    .and_then(Value::as_str)
                    .is_some_and(|name| normalize_device_name(name) == normalized_name)
            })
        });
    // Hyprland currently appends "-1" to the mouse half of a combined
    // uinput device while leaving the keyboard half unchanged.
    let mouse_name_with_quirk = format!("{normalized_name}-1");
    let mouse_present = devices
        .get("mice")
        .and_then(Value::as_array)
        .is_some_and(|items| {
            items.iter().any(|item| {
                item.get("name")
                    .and_then(Value::as_str)
                    .is_some_and(|name| {
                        let name = normalize_device_name(name);
                        name == normalized_name || name == mouse_name_with_quirk
                    })
            })
        });
    keyboard_present && mouse_present
}

fn normalize_device_name(name: &str) -> String {
    name.trim().to_ascii_lowercase().replace([' ', '_'], "-")
}

impl Drop for UInputBackend {
    fn drop(&mut self) {
        // Best effort: release state before uinput destroys the device.
        let held_keys = std::mem::take(&mut self.held_keys);
        for code in held_keys {
            let _ = self.emit(&[InputEvent::new(evdev::EventType::KEY.0, code.0, 0)]);
        }
        let held_buttons = std::mem::take(&mut self.held_buttons);
        for code in held_buttons {
            let _ = self.emit(&[InputEvent::new(evdev::EventType::KEY.0, code.0, 0)]);
        }
    }
}

fn unsupported(message: impl Into<String>) -> io::Error {
    io::Error::new(ErrorKind::Unsupported, message.into())
}

fn track(held: &mut Vec<KeyCode>, code: KeyCode, pressed: bool) {
    if pressed {
        if !held.contains(&code) {
            held.push(code);
        }
    } else {
        held.retain(|held_code| *held_code != code);
    }
}

/// Linux uses value 2 for an auto-repeat event. Preserve that distinction for
/// duplicate press messages so a held key is not treated as a fresh press.
fn key_event_value(held: &[KeyCode], code: KeyCode, pressed: bool) -> i32 {
    if !pressed {
        0
    } else if held.contains(&code) {
        2
    } else {
        1
    }
}

/// Normalize display-space coordinates into the ABS_X/ABS_Y uinput range.
pub(crate) fn scale_absolute(value: i32, display_size: u32) -> i32 {
    if display_size <= 1 {
        return 0;
    }
    let value = (value as i64).clamp(0, display_size as i64 - 1);
    ((value * ABS_MAX as i64) / (display_size as i64 - 1)) as i32
}

fn wheel_delta(enigo_delta: i32) -> i32 {
    enigo_delta.saturating_neg()
}

/// Map the Windows VK values sent by the viewer to Linux evdev key codes.
pub(crate) fn map_windows_vk(vk: u32) -> Option<KeyCode> {
    Some(match vk {
        8 => KeyCode::KEY_BACKSPACE,
        9 => KeyCode::KEY_TAB,
        13 => KeyCode::KEY_ENTER,
        16 => KeyCode::KEY_LEFTSHIFT,
        17 => KeyCode::KEY_LEFTCTRL,
        18 => KeyCode::KEY_LEFTALT,
        27 => KeyCode::KEY_ESC,
        32 => KeyCode::KEY_SPACE,
        33 => KeyCode::KEY_PAGEUP,
        34 => KeyCode::KEY_PAGEDOWN,
        35 => KeyCode::KEY_END,
        36 => KeyCode::KEY_HOME,
        37 => KeyCode::KEY_LEFT,
        38 => KeyCode::KEY_UP,
        39 => KeyCode::KEY_RIGHT,
        40 => KeyCode::KEY_DOWN,
        45 => KeyCode::KEY_INSERT,
        46 => KeyCode::KEY_DELETE,
        91 => KeyCode::KEY_LEFTMETA,
        92 => KeyCode::KEY_RIGHTMETA,
        93 => KeyCode::KEY_MENU,
        112..=123 => KeyCode::new((vk - 112 + 59) as u16),
        65..=90 => KeyCode::new((vk - 65 + KeyCode::KEY_A.0 as u32) as u16),
        48..=57 => KeyCode::new((vk - 48 + KeyCode::KEY_0.0 as u32) as u16),
        186 => KeyCode::KEY_SEMICOLON,
        187 => KeyCode::KEY_EQUAL,
        188 => KeyCode::KEY_COMMA,
        189 => KeyCode::KEY_MINUS,
        190 => KeyCode::KEY_DOT,
        191 => KeyCode::KEY_SLASH,
        192 => KeyCode::KEY_GRAVE,
        219 => KeyCode::KEY_LEFTBRACE,
        220 => KeyCode::KEY_BACKSLASH,
        221 => KeyCode::KEY_RIGHTBRACE,
        222 => KeyCode::KEY_APOSTROPHE,
        _ => return None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn maps_common_windows_keys() {
        assert_eq!(map_windows_vk(65), Some(KeyCode::KEY_A));
        assert_eq!(map_windows_vk(112), Some(KeyCode::KEY_F1));
        assert_eq!(map_windows_vk(186), Some(KeyCode::KEY_SEMICOLON));
        assert_eq!(map_windows_vk(999), None);
    }
    #[test]
    fn scales_and_clamps_display_coordinates() {
        assert_eq!(scale_absolute(0, 1920), 0);
        assert_eq!(scale_absolute(1919, 1920), ABS_MAX);
        assert_eq!(scale_absolute(960, 1920), 32784);
        assert_eq!(scale_absolute(-20, 1920), 0);
        assert_eq!(scale_absolute(2000, 1920), ABS_MAX);
        // `value` is an i32, so the largest representable coordinate is the
        // midpoint of a u32-sized display; this must remain panic-free.
        assert_eq!(scale_absolute(i32::MAX, u32::MAX), 32_767);
        assert_eq!(scale_absolute(0, u32::MAX), 0);
    }

    #[test]
    fn converts_enigo_vertical_scroll_sign_to_evdev() {
        assert_eq!(wheel_delta(3), -3);
        assert_eq!(wheel_delta(-3), 3);
        assert_eq!(wheel_delta(i32::MIN), i32::MAX);
    }

    #[test]
    fn repeated_key_press_emits_linux_repeat_value() {
        let held = [KeyCode::KEY_A];
        assert_eq!(key_event_value(&held, KeyCode::KEY_A, true), 2);
        assert_eq!(key_event_value(&held, KeyCode::KEY_A, false), 0);
        assert_eq!(key_event_value(&held, KeyCode::KEY_B, true), 1);
    }

    #[test]
    fn readiness_requires_exact_name_in_both_device_classes() {
        let devices: Value = serde_json::json!({
            "mice": [{"name": "LuminaFlex Remote Input-12-3-1"}],
            "keyboards": [{"name": "luminaflex-remote-input-12-3"}]
        });
        assert!(hyprland_device_present(
            &devices,
            "luminaflex-remote-input-12-3"
        ));
        assert!(!hyprland_device_present(
            &devices,
            "luminaflex-remote-input-12-4"
        ));
        assert!(!hyprland_device_present(
            &serde_json::json!({"mice": [{"name": "luminaflex-remote-input-12-3"}]}),
            "luminaflex-remote-input-12-3"
        ));
    }
}
