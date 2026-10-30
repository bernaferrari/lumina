#[cfg(not(target_os = "windows"))]
use enigo::Coordinate;
use enigo::{Axis, Button, Direction, Enigo, Key, Keyboard, Mouse, Settings};
use std::io::{self, ErrorKind};
use tracing::warn;

use super::InputBackend;

pub(super) struct InputInjector {
    enigo: Option<Enigo>,
    held_keys: Vec<u32>,
    held_buttons: Vec<u32>,
}

impl InputInjector {
    pub(super) fn new() -> io::Result<Self> {
        let enigo = Enigo::new(&Settings::default()).map_err(|error| {
            warn!("native input initialization failed: {error}");
            io::Error::new(ErrorKind::NotFound, error.to_string())
        })?;
        Ok(Self {
            enigo: Some(enigo),
            held_keys: Vec::new(),
            held_buttons: Vec::new(),
        })
    }

    #[cfg(any(target_os = "macos", target_os = "windows"))]
    pub(super) fn remote_navigation_available() -> bool {
        false
    }

    fn type_text(&mut self, text: &str) -> io::Result<()> {
        let Some(enigo) = self.enigo.as_mut() else {
            return Err(io::Error::new(
                ErrorKind::Unsupported,
                "native keyboard backend unavailable",
            ));
        };
        if enigo.text(text).is_ok() {
            return Ok(());
        }
        // Key errors can name the typed character, so neither the log nor the
        // returned error carries their detail.
        let mut failed = 0usize;
        for ch in text.chars() {
            let key = match ch {
                '\n' | '\r' => Key::Return,
                '\t' => Key::Tab,
                ch => Key::Unicode(ch),
            };
            if enigo.key(key, Direction::Click).is_err() {
                failed += 1;
            }
        }
        if failed == 0 {
            return Ok(());
        }
        warn!("native text input failed for {failed} key(s)");
        Err(io::Error::other(format!(
            "native text input failed for {failed} key(s)"
        )))
    }

    fn paste_shortcut(&mut self) -> io::Result<()> {
        let Some(enigo) = self.enigo.as_mut() else {
            return Err(io::Error::new(
                ErrorKind::Unsupported,
                "native keyboard backend unavailable",
            ));
        };
        #[cfg(target_os = "macos")]
        let modifier = Key::Meta;
        #[cfg(not(target_os = "macos"))]
        let modifier = Key::Control;
        let mut error = None;
        if let Err(value) = enigo.key(modifier, Direction::Press) {
            error = Some(value.to_string());
        }
        if let Err(value) = enigo.key(Key::Unicode('v'), Direction::Click) {
            error.get_or_insert_with(|| value.to_string());
        }
        if let Err(value) = enigo.key(modifier, Direction::Release) {
            error.get_or_insert_with(|| value.to_string());
        }
        error.map_or(Ok(()), |value| Err(io::Error::other(value)))
    }
}

impl InputBackend for InputInjector {
    fn move_mouse(&mut self, x: i32, y: i32, _w: u32, _h: u32) -> io::Result<()> {
        if self.enigo.is_none() {
            return Err(io::Error::other("native mouse backend unavailable"));
        }
        #[cfg(target_os = "windows")]
        {
            #[link(name = "user32")]
            unsafe extern "system" {
                fn SetPhysicalCursorPos(x: i32, y: i32) -> i32;
            }
            // SAFETY: the call accepts signed physical desktop coordinates,
            // including negative secondary-display origins, and no pointers.
            // Enigo 0.6 normalizes Abs against the primary display only.
            if unsafe { SetPhysicalCursorPos(x, y) } == 0 {
                return Err(io::Error::last_os_error());
            }
            Ok(())
        }
        #[cfg(not(target_os = "windows"))]
        self.enigo
            .as_mut()
            .expect("backend checked above")
            .move_mouse(x, y, Coordinate::Abs)
            .map_err(|error| io::Error::other(error.to_string()))
    }

    fn cancel_gesture(&mut self) -> io::Result<()> {
        for key in self.held_keys.clone() {
            self.key(key, false)?;
        }
        for button in self.held_buttons.clone() {
            self.button(button, false)?;
        }
        Ok(())
    }

    fn button(&mut self, button: u32, pressed: bool) -> io::Result<()> {
        let btn = match button {
            1 => Button::Right,
            2 => Button::Middle,
            _ => Button::Left,
        };
        let Some(enigo) = self.enigo.as_mut() else {
            return Err(io::Error::other("native mouse backend unavailable"));
        };
        enigo
            .button(
                btn,
                if pressed {
                    Direction::Press
                } else {
                    Direction::Release
                },
            )
            .map_err(|error| io::Error::other(error.to_string()))?;
        if pressed {
            if !self.held_buttons.contains(&button) {
                self.held_buttons.push(button);
            }
        } else {
            self.held_buttons.retain(|held| *held != button);
        }
        Ok(())
    }

    fn scroll(&mut self, dx: i32, dy: i32) -> io::Result<()> {
        let Some(enigo) = self.enigo.as_mut() else {
            return Err(io::Error::other("native mouse backend unavailable"));
        };
        if dx != 0 {
            enigo
                .scroll(dx, Axis::Horizontal)
                .map_err(|error| io::Error::other(error.to_string()))?;
        }
        if dy != 0 {
            enigo
                .scroll(dy, Axis::Vertical)
                .map_err(|error| io::Error::other(error.to_string()))?;
        }
        Ok(())
    }

    fn key(&mut self, code: u32, pressed: bool) -> io::Result<()> {
        let Some(key) = map_key_code(code) else {
            // Unrepresentable on this backend: droppable, not a device
            // failure.
            return Err(io::Error::new(
                ErrorKind::Unsupported,
                format!("unmapped key code {code}"),
            ));
        };
        let Some(enigo) = self.enigo.as_mut() else {
            return Err(io::Error::other("native keyboard backend unavailable"));
        };
        enigo
            .key(
                key,
                if pressed {
                    Direction::Press
                } else {
                    Direction::Release
                },
            )
            .map_err(|error| io::Error::other(error.to_string()))?;
        if pressed {
            if !self.held_keys.contains(&code) {
                self.held_keys.push(code);
            }
        } else {
            self.held_keys.retain(|held| *held != code);
        }
        Ok(())
    }

    fn key_click(&mut self, code: u32) -> io::Result<()> {
        let Some(key) = map_key_code(code) else {
            return Err(io::Error::new(
                ErrorKind::Unsupported,
                "unsupported navigation key",
            ));
        };
        let Some(enigo) = self.enigo.as_mut() else {
            return Err(io::Error::new(
                ErrorKind::Unsupported,
                "native keyboard backend unavailable",
            ));
        };
        enigo
            .key(key, Direction::Press)
            .map_err(|error| io::Error::other(error.to_string()))?;
        enigo
            .key(key, Direction::Release)
            .map_err(|error| io::Error::other(error.to_string()))
    }

    fn text(&mut self, text: &str) -> io::Result<()> {
        #[cfg(target_os = "linux")]
        if set_host_clipboard(text).is_ok() {
            if self.paste_shortcut().is_ok() {
                return Ok(());
            }
            warn!("native clipboard shortcut failed; trying layout text fallback");
        }
        self.type_text(text)
    }

    fn paste_text(&mut self, text: &str) -> io::Result<()> {
        match set_host_clipboard(text).and_then(|_| self.paste_shortcut()) {
            Ok(()) => Ok(()),
            Err(error) => {
                warn!("native clipboard paste failed: {error}");
                self.type_text(text)
            }
        }
    }
}

impl Drop for InputInjector {
    fn drop(&mut self) {
        let keys = std::mem::take(&mut self.held_keys);
        let buttons = std::mem::take(&mut self.held_buttons);
        for code in keys {
            let _ = self.key(code, false);
        }
        for button in buttons {
            let _ = self.button(button, false);
        }
    }
}

fn set_host_clipboard(text: &str) -> io::Result<()> {
    match arboard::Clipboard::new() {
        Ok(mut clipboard) => clipboard
            .set_text(text.to_owned())
            .map_err(|error| io::Error::other(error.to_string())),
        Err(error) => {
            warn!("clipboard unavailable for paste: {error}");
            Err(io::Error::new(ErrorKind::NotFound, error.to_string()))
        }
    }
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
