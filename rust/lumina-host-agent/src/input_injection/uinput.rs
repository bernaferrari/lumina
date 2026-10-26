//! Linux uinput backend for Wayland compositors (including Hyprland).
//!
//! The process only needs write access to `/dev/uinput` (normally granted by
//! the distro's `input`/`uinput` group); no compositor or root process is
//! required. Windows virtual-key values are deliberately mapped to Linux
//! evdev key codes here instead of relying on the current keyboard layout.

use super::hyprland_pointer::{hyprland_socket, HyprlandPointer};
use super::wayland_pointer::WaylandPointer;
use evdev::{
    uinput::VirtualDevice, AbsInfo, AbsoluteAxisCode, AttributeSet, InputEvent, KeyCode,
    RelativeAxisCode, UinputAbsSetup,
};
use serde_json::Value;
use std::{
    fs::OpenOptions,
    io::{self, ErrorKind, Read, Write},
    os::unix::net::UnixStream,
    path::PathBuf,
    process::{Child, Command, Stdio},
    sync::atomic::{AtomicU64, Ordering},
    time::{Duration, Instant},
};

const ABS_MAX: i32 = 65_535;
const HYPRLAND_READY_TIMEOUT: Duration = Duration::from_secs(2);
static DEVICE_COUNTER: AtomicU64 = AtomicU64::new(1);
const TEXT_PROCESS_TIMEOUT: Duration = Duration::from_secs(2);

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum TextBackend {
    Wtype,
    WlCopy,
}

/// A virtual keyboard and pointer backed by one uinput device.
pub struct UInputBackend {
    device: VirtualDevice,
    held_keys: Vec<KeyCode>,
    held_buttons: Vec<KeyCode>,
    text_backend: Option<TextBackend>,
    has_absolute_position: bool,
    hyprland_pointer: Option<HyprlandPointer>,
    wayland_pointer: Option<WaylandPointer>,
}

impl UInputBackend {
    pub fn access_available() -> bool {
        OpenOptions::new().write(true).open("/dev/uinput").is_ok()
    }

    /// Create the virtual input device. Failure is returned, rather than
    /// silently falling back to an unreliable desktop clipboard or layout.
    pub fn new() -> io::Result<Self> {
        let device_name = format!(
            "lumina-remote-input-p{}-n{}",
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
        let hyprland_pointer = hyprland_socket().map(HyprlandPointer::new).transpose()?;
        if let Some(compositor) = &hyprland_pointer {
            compositor.configure_remote_keyboard(&device_name)?;
        }
        Ok(Self {
            device,
            held_keys: Vec::new(),
            held_buttons: Vec::new(),
            text_backend: select_text_backend(),
            has_absolute_position: false,
            hyprland_pointer,
            wayland_pointer: None,
        })
    }

    pub fn move_absolute(
        &mut self,
        x: i32,
        y: i32,
        display_width: u32,
        display_height: u32,
    ) -> io::Result<()> {
        if self.hyprland_pointer.is_some() {
            return Err(io::Error::new(
                ErrorKind::InvalidInput,
                "Hyprland absolute input requires selected output geometry",
            ));
        }
        let x = scale_absolute(x, display_width);
        let y = scale_absolute(y, display_height);
        if !self.has_absolute_position {
            // A new ABS device starts at zero; the kernel suppresses unchanged
            // axes, and Hyprland deduplicates motion by floored logical pixels.
            // Seed one axis across that boundary, then deliver the exact target
            // in a separate SYN frame before any click. Both reports are sent
            // together without delaying or changing the final position.
            self.emit(&[
                InputEvent::new(
                    evdev::EventType::ABSOLUTE.0,
                    AbsoluteAxisCode::ABS_X.0,
                    initial_absolute_seed(x, display_width),
                ),
                InputEvent::new(evdev::EventType::ABSOLUTE.0, AbsoluteAxisCode::ABS_Y.0, y),
            ])?;
        }
        self.emit(&[
            InputEvent::new(evdev::EventType::ABSOLUTE.0, AbsoluteAxisCode::ABS_X.0, x),
            InputEvent::new(evdev::EventType::ABSOLUTE.0, AbsoluteAxisCode::ABS_Y.0, y),
        ])?;
        self.has_absolute_position = true;
        Ok(())
    }

    /// Hyprland's ABS device normalization does not identify a selected output.
    /// Bind a virtual pointer to the validated output and emit real pointer
    /// motion/frame events; IPC warps leave GTK hover state uncommitted.
    pub fn move_on_output(
        &mut self,
        output: &str,
        point: crate::output_mapping::InputPoint,
    ) -> io::Result<()> {
        self.hyprland_pointer.as_ref().ok_or_else(|| {
            io::Error::new(
                ErrorKind::InvalidInput,
                "selected-output input requires a compositor connection",
            )
        })?;
        let catalog = crate::output_metadata::snapshot();
        if !catalog.monitors.as_ref().is_some_and(|monitors| {
            crate::output_mapping::validates_desktop_target(monitors, output, &point)
        }) {
            return Err(io::Error::new(
                ErrorKind::InvalidInput,
                "selected output geometry changed before input delivery",
            ));
        }
        if self.wayland_pointer.is_none() {
            self.wayland_pointer = Some(WaylandPointer::new()?);
        }
        self.wayland_pointer.as_mut().unwrap().move_on_output(
            output,
            point.x,
            point.y,
            point.width,
            point.height,
        )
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

    pub fn key_click(&mut self, windows_vk: u32) -> io::Result<()> {
        self.key(windows_vk, true)?;
        self.key(windows_vk, false)
    }

    pub fn text(&mut self, text: &str) -> io::Result<()> {
        self.inject_text(text)
    }

    pub fn paste_text(&mut self, text: &str) -> io::Result<()> {
        self.inject_text(text)
    }

    fn inject_text(&mut self, text: &str) -> io::Result<()> {
        let _payload = validate_text_payload(text)?;
        match self.text_backend {
            Some(TextBackend::Wtype) => run_wtype(text),
            Some(TextBackend::WlCopy) => self.paste_from_wayland_clipboard(text),
            None => Err(unsupported(
                "Unicode text requires wtype or wl-copy in the Wayland session",
            )),
        }
    }

    fn paste_from_wayland_clipboard(&mut self, text: &str) -> io::Result<()> {
        let mut clipboard = WaylandClipboard::new(text)?;
        let mut result = self.key(16, true);
        if result.is_ok() {
            result = self.key(45, true);
        }
        if result.is_ok() {
            result = self.key(45, false);
        } else {
            let _ = self.key(45, false);
        }
        let release_shift = self.key(16, false);
        if result.is_ok() {
            result = release_shift;
        }
        if result.is_ok() {
            result = clipboard.finish_paste();
        }
        result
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

fn validate_text_payload(text: &str) -> io::Result<&[u8]> {
    if super::validate_text(text) {
        Ok(text.as_bytes())
    } else {
        Err(io::Error::new(
            ErrorKind::InvalidInput,
            "text must be 1-16384 bytes without NUL characters",
        ))
    }
}

fn unsupported(message: impl Into<String>) -> io::Error {
    io::Error::new(ErrorKind::Unsupported, message.into())
}

fn select_text_backend() -> Option<TextBackend> {
    select_text_backend_from_commands(command_available("wtype"), command_available("wl-copy"))
}

fn select_text_backend_from_commands(
    wtype_available: bool,
    wl_copy_available: bool,
) -> Option<TextBackend> {
    if wtype_available {
        Some(TextBackend::Wtype)
    } else if wl_copy_available {
        Some(TextBackend::WlCopy)
    } else {
        None
    }
}

fn command_available(command: &str) -> bool {
    std::env::var_os("PATH")
        .map(|path| std::env::split_paths(&path).any(|directory| directory.join(command).is_file()))
        .unwrap_or(false)
}

fn run_wtype(text: &str) -> io::Result<()> {
    let mut child = Command::new("wtype")
        .arg("--")
        .arg(text)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()?;
    wait_for_child(&mut child)
}

struct WaylandClipboard {
    children: Vec<Child>,
}

impl WaylandClipboard {
    fn new(text: &str) -> io::Result<Self> {
        let mut clipboard = Self {
            children: Vec::with_capacity(2),
        };
        for primary in [false, true] {
            let mut command = Command::new("wl-copy");
            command
                .args(["--paste-once", "--type", "text/plain;charset=utf-8"])
                .stdin(Stdio::piped())
                .stdout(Stdio::null())
                .stderr(Stdio::null());
            if primary {
                command.arg("--primary");
            }
            let mut child = command.spawn()?;
            child
                .stdin
                .take()
                .ok_or_else(|| io::Error::new(ErrorKind::BrokenPipe, "wl-copy stdin unavailable"))?
                .write_all(text.as_bytes())?;
            if let Some(status) = child.try_wait()? {
                return Err(io::Error::new(
                    ErrorKind::BrokenPipe,
                    format!("wl-copy exited before paste with {status}"),
                ));
            }
            clipboard.children.push(child);
        }
        Ok(clipboard)
    }

    fn finish_paste(&mut self) -> io::Result<()> {
        let primary = self
            .children
            .get_mut(1)
            .ok_or_else(|| io::Error::new(ErrorKind::NotFound, "primary clipboard unavailable"))?;
        let deadline = Instant::now() + TEXT_PROCESS_TIMEOUT;
        loop {
            if let Some(status) = primary.try_wait()? {
                return if status.success() {
                    Ok(())
                } else {
                    Err(io::Error::other(format!(
                        "primary wl-copy exited with {status}"
                    )))
                };
            }
            if Instant::now() >= deadline {
                return Err(io::Error::new(
                    ErrorKind::TimedOut,
                    "Wayland clipboard paste was not consumed within 2 seconds",
                ));
            }
            std::thread::sleep(Duration::from_millis(10));
        }
    }
}

impl Drop for WaylandClipboard {
    fn drop(&mut self) {
        for child in &mut self.children {
            let _ = child.kill();
            let _ = child.wait();
        }
    }
}

fn wait_for_child(child: &mut Child) -> io::Result<()> {
    let deadline = Instant::now() + TEXT_PROCESS_TIMEOUT;
    loop {
        if let Some(status) = child.try_wait()? {
            return if status.success() {
                Ok(())
            } else {
                Err(io::Error::other(format!(
                    "text input helper exited with {status}"
                )))
            };
        }
        if Instant::now() >= deadline {
            let _ = child.kill();
            let _ = child.wait();
            return Err(io::Error::new(
                ErrorKind::TimedOut,
                "text input helper exceeded its 2 second limit",
            ));
        }
        std::thread::sleep(Duration::from_millis(10));
    }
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

fn initial_absolute_seed(target: i32, logical_width: u32) -> i32 {
    let step = (ABS_MAX as u32).div_ceil(logical_width.saturating_sub(1).max(1)) as i32;
    if target <= ABS_MAX - step {
        target + step
    } else {
        target - step
    }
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
        16 | 160 => KeyCode::KEY_LEFTSHIFT,
        161 => KeyCode::KEY_RIGHTSHIFT,
        17 | 162 => KeyCode::KEY_LEFTCTRL,
        163 => KeyCode::KEY_RIGHTCTRL,
        18 | 164 => KeyCode::KEY_LEFTALT,
        165 => KeyCode::KEY_RIGHTALT,
        19 => KeyCode::KEY_PAUSE,
        20 => KeyCode::KEY_CAPSLOCK,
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
        44 => KeyCode::KEY_SYSRQ,
        45 => KeyCode::KEY_INSERT,
        46 => KeyCode::KEY_DELETE,
        91 => KeyCode::KEY_LEFTMETA,
        92 => KeyCode::KEY_RIGHTMETA,
        93 => KeyCode::KEY_MENU,
        96..=105 => [
            KeyCode::KEY_KP0,
            KeyCode::KEY_KP1,
            KeyCode::KEY_KP2,
            KeyCode::KEY_KP3,
            KeyCode::KEY_KP4,
            KeyCode::KEY_KP5,
            KeyCode::KEY_KP6,
            KeyCode::KEY_KP7,
            KeyCode::KEY_KP8,
            KeyCode::KEY_KP9,
        ][(vk - 96) as usize],
        106 => KeyCode::KEY_KPASTERISK,
        107 => KeyCode::KEY_KPPLUS,
        108 => KeyCode::KEY_KPCOMMA,
        109 => KeyCode::KEY_KPMINUS,
        110 => KeyCode::KEY_KPDOT,
        111 => KeyCode::KEY_KPSLASH,
        144 => KeyCode::KEY_NUMLOCK,
        145 => KeyCode::KEY_SCROLLLOCK,
        112..=135 => [
            KeyCode::KEY_F1,
            KeyCode::KEY_F2,
            KeyCode::KEY_F3,
            KeyCode::KEY_F4,
            KeyCode::KEY_F5,
            KeyCode::KEY_F6,
            KeyCode::KEY_F7,
            KeyCode::KEY_F8,
            KeyCode::KEY_F9,
            KeyCode::KEY_F10,
            KeyCode::KEY_F11,
            KeyCode::KEY_F12,
            KeyCode::KEY_F13,
            KeyCode::KEY_F14,
            KeyCode::KEY_F15,
            KeyCode::KEY_F16,
            KeyCode::KEY_F17,
            KeyCode::KEY_F18,
            KeyCode::KEY_F19,
            KeyCode::KEY_F20,
            KeyCode::KEY_F21,
            KeyCode::KEY_F22,
            KeyCode::KEY_F23,
            KeyCode::KEY_F24,
        ][(vk - 112) as usize],
        65..=90 => [
            KeyCode::KEY_A,
            KeyCode::KEY_B,
            KeyCode::KEY_C,
            KeyCode::KEY_D,
            KeyCode::KEY_E,
            KeyCode::KEY_F,
            KeyCode::KEY_G,
            KeyCode::KEY_H,
            KeyCode::KEY_I,
            KeyCode::KEY_J,
            KeyCode::KEY_K,
            KeyCode::KEY_L,
            KeyCode::KEY_M,
            KeyCode::KEY_N,
            KeyCode::KEY_O,
            KeyCode::KEY_P,
            KeyCode::KEY_Q,
            KeyCode::KEY_R,
            KeyCode::KEY_S,
            KeyCode::KEY_T,
            KeyCode::KEY_U,
            KeyCode::KEY_V,
            KeyCode::KEY_W,
            KeyCode::KEY_X,
            KeyCode::KEY_Y,
            KeyCode::KEY_Z,
        ][(vk - 65) as usize],
        48 => KeyCode::KEY_0,
        49..=57 => KeyCode::new((vk - 49 + KeyCode::KEY_1.0 as u32) as u16),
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
    fn initial_motion_crosses_compositor_pixel_deduplication_at_edges_and_center() {
        for width in [320, 960, 1920, 3840, 7680] {
            for pixel in [0, width / 2, width - 1] {
                let target = scale_absolute(pixel as i32, width);
                let seed = initial_absolute_seed(target, width);
                assert!((0..=ABS_MAX).contains(&seed));
                let floored = |value: i32| value as i64 * width as i64 / ABS_MAX as i64;
                assert_ne!(
                    floored(seed),
                    floored(target),
                    "First motion must refocus even when the target is unchanged"
                );
            }
        }
    }
    #[test]
    fn alphabet_digits_and_extended_function_keys_use_evdev_positions() {
        // evdev codes follow keyboard positions, not alphabetic/VK order.
        for (vk, evdev) in [
            (66, 48),
            (90, 44),
            (48, 11),
            (49, 2),
            (57, 10),
            (122, 87),
            (123, 88),
            (135, 194),
        ] {
            assert_eq!(map_windows_vk(vk).map(|key| key.0), Some(evdev));
        }
    }
    #[test]
    fn maps_common_windows_keys() {
        assert_eq!(map_windows_vk(65), Some(KeyCode::KEY_A));
        assert_eq!(map_windows_vk(112), Some(KeyCode::KEY_F1));
        assert_eq!(map_windows_vk(186), Some(KeyCode::KEY_SEMICOLON));
        assert_eq!(map_windows_vk(999), None);
    }
    #[test]
    fn desktop_keypad_locks_and_sided_modifiers_have_physical_evdev_keys() {
        for (vk, code) in [
            (19, KeyCode::KEY_PAUSE),
            (20, KeyCode::KEY_CAPSLOCK),
            (44, KeyCode::KEY_SYSRQ),
            (96, KeyCode::KEY_KP0),
            (97, KeyCode::KEY_KP1),
            (105, KeyCode::KEY_KP9),
            (106, KeyCode::KEY_KPASTERISK),
            (107, KeyCode::KEY_KPPLUS),
            (108, KeyCode::KEY_KPCOMMA),
            (109, KeyCode::KEY_KPMINUS),
            (110, KeyCode::KEY_KPDOT),
            (111, KeyCode::KEY_KPSLASH),
            (144, KeyCode::KEY_NUMLOCK),
            (145, KeyCode::KEY_SCROLLLOCK),
            (160, KeyCode::KEY_LEFTSHIFT),
            (161, KeyCode::KEY_RIGHTSHIFT),
            (162, KeyCode::KEY_LEFTCTRL),
            (163, KeyCode::KEY_RIGHTCTRL),
            (164, KeyCode::KEY_LEFTALT),
            (165, KeyCode::KEY_RIGHTALT),
        ] {
            assert_eq!(map_windows_vk(vk), Some(code), "Windows key {vk}");
        }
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
    fn selects_layout_aware_backend_before_clipboard_fallback() {
        assert_eq!(
            select_text_backend_from_commands(true, true),
            Some(TextBackend::Wtype)
        );
        assert_eq!(
            select_text_backend_from_commands(false, true),
            Some(TextBackend::WlCopy)
        );
    }

    #[test]
    fn unicode_payload_preserves_accents() {
        let text = "café déjà";
        assert_eq!(validate_text_payload(text).unwrap(), text.as_bytes());
    }

    #[test]
    fn unicode_payload_preserves_emoji() {
        let text = "Olá 👋🏽🌍";
        assert_eq!(validate_text_payload(text).unwrap(), text.as_bytes());
    }

    #[test]
    fn unicode_payload_preserves_multiline_text() {
        let text = "linha 1\nlinha 2\r\n世界";
        assert_eq!(validate_text_payload(text).unwrap(), text.as_bytes());
    }

    #[test]
    fn unsupported_text_backend_is_explicit_and_bounded() {
        assert_eq!(select_text_backend_from_commands(false, false), None);
        assert_eq!(
            validate_text_payload(&"x".repeat(16 * 1024 + 1))
                .unwrap_err()
                .kind(),
            io::ErrorKind::InvalidInput
        );
        assert_eq!(
            unsupported("no text backend").kind(),
            io::ErrorKind::Unsupported
        );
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
            "mice": [{"name": "Lumina Remote Input-12-3-1"}],
            "keyboards": [{"name": "lumina-remote-input-12-3"}]
        });
        assert!(hyprland_device_present(
            &devices,
            "lumina-remote-input-12-3"
        ));
        assert!(!hyprland_device_present(
            &devices,
            "lumina-remote-input-12-4"
        ));
        assert!(!hyprland_device_present(
            &serde_json::json!({"mice": [{"name": "lumina-remote-input-12-3"}]}),
            "lumina-remote-input-12-3"
        ));
    }
}
