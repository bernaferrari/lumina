use enigo::{Axis, Button, Coordinate, Direction, Enigo, Key, Keyboard, Mouse, Settings};
use tracing::warn;

pub(super) struct InputInjector {
    enigo: Option<Enigo>,
    held_keys: Vec<u32>,
    held_buttons: Vec<u32>,
}

impl InputInjector {
    pub(super) fn new() -> Self {
        Self {
            enigo: match Enigo::new(&Settings::default()) {
                Ok(enigo) => Some(enigo),
                Err(error) => {
                    warn!("native input initialization failed: {error}");
                    None
                }
            },
            held_keys: Vec::new(),
            held_buttons: Vec::new(),
        }
    }

    pub(super) fn move_mouse(&mut self, x: i32, y: i32, _w: u32, _h: u32) {
        if let Some(enigo) = self.enigo.as_mut() {
            if let Err(error) = enigo.move_mouse(x, y, Coordinate::Abs) {
                warn!("native mouse move failed: {error}");
            }
        }
    }

    pub(super) fn button(&mut self, button: u32, pressed: bool) {
        let btn = match button {
            1 => Button::Right,
            2 => Button::Middle,
            _ => Button::Left,
        };
        if let Some(enigo) = self.enigo.as_mut() {
            if let Err(error) = enigo.button(
                btn,
                if pressed {
                    Direction::Press
                } else {
                    Direction::Release
                },
            ) {
                warn!("native mouse button failed: {error}");
            } else if pressed {
                if !self.held_buttons.contains(&button) {
                    self.held_buttons.push(button);
                }
            } else {
                self.held_buttons.retain(|held| *held != button);
            }
        }
    }

    pub(super) fn scroll(&mut self, dx: i32, dy: i32) {
        if let Some(enigo) = self.enigo.as_mut() {
            if dx != 0 {
                if let Err(error) = enigo.scroll(dx, Axis::Horizontal) {
                    warn!("native horizontal scroll failed: {error}");
                }
            }
            if dy != 0 {
                if let Err(error) = enigo.scroll(dy, Axis::Vertical) {
                    warn!("native vertical scroll failed: {error}");
                }
            }
        }
    }

    pub(super) fn text(&mut self, text: &str) {
        let Some(enigo) = self.enigo.as_mut() else {
            return;
        };
        if enigo.text(text).is_ok() {
            return;
        }
        for ch in text.chars() {
            let key = match ch {
                '\n' | '\r' => Key::Return,
                '\t' => Key::Tab,
                ch => Key::Unicode(ch),
            };
            if let Err(error) = enigo.key(key, Direction::Click) {
                warn!("native text key failed: {error}");
            }
        }
    }

    pub(super) fn paste_text(&mut self, text: &str) {
        if set_host_clipboard(text) {
            self.paste_shortcut();
        } else {
            self.text(text);
        }
    }

    fn paste_shortcut(&mut self) {
        let Some(enigo) = self.enigo.as_mut() else {
            return;
        };
        #[cfg(target_os = "macos")]
        let modifier = Key::Meta;
        #[cfg(not(target_os = "macos"))]
        let modifier = Key::Control;
        if let Err(error) = enigo.key(modifier, Direction::Press) {
            warn!("native paste modifier failed: {error}");
        }
        if let Err(error) = enigo.key(Key::Unicode('v'), Direction::Click) {
            warn!("native paste key failed: {error}");
        }
        if let Err(error) = enigo.key(modifier, Direction::Release) {
            warn!("native paste release failed: {error}");
        }
    }

    pub(super) fn key(&mut self, code: u32, pressed: bool) {
        let Some(key) = map_key_code(code) else {
            return;
        };
        if let Some(enigo) = self.enigo.as_mut() {
            if let Err(error) = enigo.key(
                key,
                if pressed {
                    Direction::Press
                } else {
                    Direction::Release
                },
            ) {
                warn!("native key event failed: {error}");
            } else if pressed {
                if !self.held_keys.contains(&code) {
                    self.held_keys.push(code);
                }
            } else {
                self.held_keys.retain(|held| *held != code);
            }
        }
    }
}

impl Drop for InputInjector {
    fn drop(&mut self) {
        let keys = std::mem::take(&mut self.held_keys);
        let buttons = std::mem::take(&mut self.held_buttons);
        for code in keys {
            self.key(code, false);
        }
        for button in buttons {
            self.button(button, false);
        }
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
