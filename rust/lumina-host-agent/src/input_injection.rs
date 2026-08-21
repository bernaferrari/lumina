use serde_json::Value;
use tracing::warn;

use std::sync::atomic::{AtomicBool, Ordering};

/// Session-level reverse-scroll flag set from the viewer via
/// `MSG_SET_SCROLL_DIR`. When true, vertical scroll delta is negated before
/// being injected into the host OS.
static REVERSE_SCROLL: AtomicBool = AtomicBool::new(false);

/// Update the reverse-scroll preference (called from the control loop).
pub fn set_reverse_scroll(enabled: bool) {
    REVERSE_SCROLL.store(enabled, Ordering::Relaxed);
}

/// Negate vertical scroll delta when reverse-scroll is requested. Kept as a
/// free function so the inversion logic is unit-testable without the OS
/// injection layer.
pub(crate) fn resolve_scroll_dy(raw_dy: i32, reversed: bool) -> i32 {
    if reversed {
        raw_dy.saturating_neg()
    } else {
        raw_dy
    }
}

#[cfg(any(target_os = "macos", target_os = "windows", target_os = "linux"))]
use platform::{inject_paste_text, inject_text};

/// Inject a remote input event (JSON from the viewer) into the host OS.
/// Coordinates are in stream space and scaled to native display resolution.
pub fn inject_input(
    json: &str,
    stream_width: u32,
    stream_height: u32,
    display_width: u32,
    display_height: u32,
) {
    let Ok(value) = serde_json::from_str::<Value>(json) else {
        warn!("invalid input JSON");
        return;
    };
    let Some(kind) = value.get("type").and_then(|v| v.as_str()) else {
        return;
    };

    let scale_x = if stream_width > 0 {
        display_width as f64 / stream_width as f64
    } else {
        1.0
    };
    let scale_y = if stream_height > 0 {
        display_height as f64 / stream_height as f64
    } else {
        1.0
    };

    match kind {
        "mouse_move" => {
            let x = value.get("x").and_then(|v| v.as_i64()).unwrap_or(0);
            let y = value.get("y").and_then(|v| v.as_i64()).unwrap_or(0);
            inject_mouse_move(
                (x as f64 * scale_x).round() as i32,
                (y as f64 * scale_y).round() as i32,
            );
        }
        "mouse_button" => {
            let button = value.get("button").and_then(|v| v.as_i64()).unwrap_or(0) as u32;
            let pressed = value
                .get("pressed")
                .and_then(|v| v.as_bool())
                .unwrap_or(false);
            inject_mouse_button(button, pressed);
        }
        "mouse_scroll" => {
            let raw_dx = value.get("dx").and_then(|v| v.as_i64()).unwrap_or(0) as i32;
            let raw_dy = value.get("dy").and_then(|v| v.as_i64()).unwrap_or(0) as i32;
            let dy = resolve_scroll_dy(raw_dy, REVERSE_SCROLL.load(Ordering::Relaxed));
            inject_mouse_scroll_xy(raw_dx, dy);
        }
        "key" => {
            let code = value.get("code").and_then(|v| v.as_i64()).unwrap_or(0) as u32;
            let pressed = value
                .get("pressed")
                .and_then(|v| v.as_bool())
                .unwrap_or(false);
            inject_key(code, pressed);
        }
        "text" => {
            if let Some(text) = value.get("text").and_then(|v| v.as_str()) {
                inject_text(text);
            }
        }
        "paste_text" => {
            if let Some(text) = value.get("text").and_then(|v| v.as_str()) {
                inject_paste_text(text);
            }
        }
        other => warn!("unsupported input type: {other}"),
    }
}

#[cfg(any(target_os = "macos", target_os = "windows", target_os = "linux"))]
mod platform {
    use enigo::{Axis, Button, Coordinate, Direction, Enigo, Key, Keyboard, Mouse, Settings};
    use tracing::warn;

    fn with_enigo(action: impl FnOnce(&mut Enigo)) {
        if let Ok(mut enigo) = Enigo::new(&Settings::default()) {
            action(&mut enigo);
        }
    }

    pub(super) fn inject_mouse_move(x: i32, y: i32) {
        with_enigo(|enigo| {
            let _ = enigo.move_mouse(x, y, Coordinate::Abs);
        });
    }

    pub(super) fn inject_mouse_button(button: u32, pressed: bool) {
        with_enigo(|enigo| {
            let btn = match button {
                1 => Button::Right,
                2 => Button::Middle,
                _ => Button::Left,
            };
            if pressed {
                let _ = enigo.button(btn, Direction::Press);
            } else {
                let _ = enigo.button(btn, Direction::Release);
            }
        });
    }

    pub(super) fn inject_mouse_scroll_xy(dx: i32, dy: i32) {
        with_enigo(|enigo| {
            if dx != 0 {
                let _ = enigo.scroll(dx, Axis::Horizontal);
            }
            if dy != 0 {
                let _ = enigo.scroll(dy, Axis::Vertical);
            }
        });
    }

    pub(super) fn inject_text(text: &str) {
        with_enigo(|enigo| {
            if enigo.text(text).is_ok() {
                return;
            }
            for ch in text.chars() {
                let key = match ch {
                    '\n' | '\r' => Key::Return,
                    '\t' => Key::Tab,
                    ch => Key::Unicode(ch),
                };
                let _ = enigo.key(key, Direction::Click);
            }
        });
    }

    pub(super) fn inject_paste_text(text: &str) {
        if set_host_clipboard(text) {
            inject_paste_shortcut();
        } else {
            inject_text(text);
        }
    }

    fn set_host_clipboard(text: &str) -> bool {
        match arboard::Clipboard::new() {
            Ok(mut clipboard) => clipboard.set_text(text.to_owned()).is_ok(),
            Err(error) => {
                warn!("clipboard unavailable for paste: {error}");
                false
            }
        }
    }

    fn inject_paste_shortcut() {
        with_enigo(|enigo| {
            #[cfg(target_os = "macos")]
            let modifier = Key::Meta;
            #[cfg(not(target_os = "macos"))]
            let modifier = Key::Control;

            let _ = enigo.key(modifier, Direction::Press);
            let _ = enigo.key(Key::Unicode('v'), Direction::Click);
            let _ = enigo.key(modifier, Direction::Release);
        });
    }

    pub(super) fn inject_key(code: u32, pressed: bool) {
        let Some(key) = map_key_code(code) else {
            return;
        };
        with_enigo(|enigo| {
            if pressed {
                let _ = enigo.key(key, Direction::Press);
            } else {
                let _ = enigo.key(key, Direction::Release);
            }
        });
    }

    fn map_key_code(code: u32) -> Option<Key> {
        Some(match code {
            8 => Key::Backspace,
            9 => Key::Tab,
            13 => Key::Return,
            16 => Key::Shift,
            17 => Key::Control,
            18 => Key::Alt,
            27 => Key::Escape,
            32 => Key::Space,
            33 => Key::PageUp,
            34 => Key::PageDown,
            35 => Key::End,
            36 => Key::Home,
            37 => Key::LeftArrow,
            38 => Key::UpArrow,
            39 => Key::RightArrow,
            40 => Key::DownArrow,
            46 => Key::Delete,
            91..=93 => Key::Meta,
            112 => Key::F1,
            113 => Key::F2,
            114 => Key::F3,
            115 => Key::F4,
            116 => Key::F5,
            117 => Key::F6,
            118 => Key::F7,
            119 => Key::F8,
            120 => Key::F9,
            121 => Key::F10,
            122 => Key::F11,
            123 => Key::F12,
            65..=90 => Key::Unicode(char::from_u32(code)?.to_ascii_lowercase()),
            48..=57 => Key::Unicode(char::from_u32(code)?),
            // OEM punctuation (Windows VK codes forwarded by the web viewer).
            186 => Key::Unicode(';'),
            187 => Key::Unicode('='),
            188 => Key::Unicode(','),
            189 => Key::Unicode('-'),
            190 => Key::Unicode('.'),
            191 => Key::Unicode('/'),
            192 => Key::Unicode('`'),
            219 => Key::Unicode('['),
            220 => Key::Unicode('\\'),
            221 => Key::Unicode(']'),
            222 => Key::Unicode('\''),
            _ => return None,
        })
    }
}

#[cfg(any(target_os = "macos", target_os = "windows", target_os = "linux"))]
use platform::{inject_key, inject_mouse_button, inject_mouse_move, inject_mouse_scroll_xy};

#[cfg(not(any(target_os = "macos", target_os = "windows", target_os = "linux")))]
fn inject_mouse_move(_x: i32, _y: i32) {}

#[cfg(not(any(target_os = "macos", target_os = "windows", target_os = "linux")))]
fn inject_mouse_button(_button: u32, _pressed: bool) {}

#[cfg(not(any(target_os = "macos", target_os = "windows", target_os = "linux")))]
fn inject_mouse_scroll_xy(_dx: i32, _dy: i32) {}

#[cfg(not(any(target_os = "macos", target_os = "windows", target_os = "linux")))]
fn inject_key(_code: u32, _pressed: bool) {}

#[cfg(not(any(target_os = "macos", target_os = "windows", target_os = "linux")))]
fn inject_text(_text: &str) {}

#[cfg(not(any(target_os = "macos", target_os = "windows", target_os = "linux")))]
fn inject_paste_text(text: &str) {
    inject_text(text);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn scroll_dy_is_negated_when_reversed() {
        assert_eq!(resolve_scroll_dy(3, false), 3);
        assert_eq!(resolve_scroll_dy(3, true), -3);
        assert_eq!(resolve_scroll_dy(0, true), 0);
        // -i32::MIN overflows; saturating_neg clamps to i32::MAX (no panic).
        assert_eq!(resolve_scroll_dy(i32::MIN, true), i32::MAX);
    }

    #[test]
    fn set_reverse_scroll_persists_flag() {
        set_reverse_scroll(true);
        assert!(REVERSE_SCROLL.load(Ordering::Relaxed));
        set_reverse_scroll(false);
        assert!(!REVERSE_SCROLL.load(Ordering::Relaxed));
    }
}
