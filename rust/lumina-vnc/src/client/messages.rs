use std::io::Write;

use lumina_core::error::{LuminaError, Result};

use crate::extended_clipboard::{self, ExtendedClipboardData};
use crate::handshake::MAX_TEXT_BYTES;
use crate::protocol::decode_cut_text;

use super::{VncClient, VncDisplay};

impl VncClient {
    pub(super) fn handle_server_message(
        &mut self,
        message_type: u8,
        on_frame: &mut dyn FnMut(&[u8], u16, u16),
        on_clipboard: &mut dyn FnMut(ExtendedClipboardData),
    ) -> Result<()> {
        match message_type {
            0 => self.handle_framebuffer_update(on_frame)?,
            1 => self.skip_color_map_entries()?,
            2 => {}
            3 => {
                if let Some(data) = self.read_server_cut_text()? {
                    on_clipboard(data);
                }
            }
            other => return Err(LuminaError::Other(format!("unknown RFB message {other}"))),
        }
        Ok(())
    }

    pub(super) fn decode_extended_desktop_size(
        &mut self,
        reason: u16,
        status: u16,
        width: u16,
        height: u16,
    ) -> Result<()> {
        let mut header = [0u8; 4];
        self.read_fully(&mut header)?;
        let number_of_screens = crate::protocol::read_u8(&header, 0) as usize;
        let mut displays = Vec::with_capacity(number_of_screens);
        for index in 0..number_of_screens {
            let mut screen = [0u8; 16];
            self.read_fully(&mut screen)?;
            let id = crate::protocol::read_u32_be(&screen, 0);
            let sx = crate::protocol::read_u16_be(&screen, 4);
            let sy = crate::protocol::read_u16_be(&screen, 6);
            let sw = crate::protocol::read_u16_be(&screen, 8);
            let sh = crate::protocol::read_u16_be(&screen, 10);
            let flags = crate::protocol::read_u32_be(&screen, 12);
            displays.push(VncDisplay {
                id,
                x: sx,
                y: sy,
                width: sw,
                height: sh,
                name: format!("Display {id}"),
                primary: index == 0,
                flags,
            });
        }
        if reason == 1 && status != 0 {
            return Ok(());
        }
        // The pseudo rectangle gives the framebuffer extent, which may leave
        // unused space around or between its screens.
        if displays.is_empty() {
            displays.push(self.whole_desktop(width, height));
        }
        let mut ids = std::collections::HashSet::new();
        if displays.iter().any(|screen| {
            screen.width == 0
                || screen.height == 0
                || u32::from(screen.x) + u32::from(screen.width) > u32::from(width)
                || u32::from(screen.y) + u32::from(screen.height) > u32::from(height)
                || !ids.insert(screen.id)
        }) {
            return Err(LuminaError::Other("VNC screen layout is invalid".into()));
        }
        self.update_layout(width, height, displays)
    }

    pub(super) fn whole_desktop(&self, width: u16, height: u16) -> VncDisplay {
        VncDisplay {
            id: 0,
            x: 0,
            y: 0,
            width,
            height,
            name: self.server.name.clone(),
            primary: true,
            flags: 0,
        }
    }

    pub(super) fn update_layout(
        &mut self,
        width: u16,
        height: u16,
        displays: Vec<VncDisplay>,
    ) -> Result<()> {
        let resize = (self.framebuffer.width, self.framebuffer.height) != (width, height);
        if resize {
            self.framebuffer.resize(width, height)?;
        }
        self.server.width = width;
        self.server.height = height;
        let selected = self
            .selected_display
            .and_then(|id| displays.iter().find(|screen| screen.id == id));
        self.selected_display = selected.map(|screen| screen.id);
        let viewport = selected.map_or((0, 0, width, height), |screen| {
            (screen.x, screen.y, screen.width, screen.height)
        });
        let current = (
            self.viewport_x,
            self.viewport_y,
            self.viewport_w,
            self.viewport_h,
        );
        if resize || viewport != current {
            if self.viewport_revision != 0 {
                self.begin_viewport(viewport.0, viewport.1, viewport.2, viewport.3)?;
            } else {
                self.needs_full_update = true;
                (
                    self.viewport_x,
                    self.viewport_y,
                    self.viewport_w,
                    self.viewport_h,
                ) = viewport;
            }
        }
        self.displays = displays;
        Ok(())
    }

    fn skip_color_map_entries(&mut self) -> Result<()> {
        let mut header = [0u8; 5];
        self.read_fully(&mut header)?;
        let count = crate::protocol::read_u16_be(&header, 3) as usize;
        let mut bytes = vec![0u8; count * 6];
        self.read_fully(&mut bytes)?;
        Ok(())
    }

    pub(super) fn read_server_cut_text(&mut self) -> Result<Option<ExtendedClipboardData>> {
        let mut header = [0u8; 7];
        self.read_fully(&mut header)?;
        let length = i32::from_be_bytes([header[3], header[4], header[5], header[6]]);
        if length == 0 {
            return Ok(None);
        }
        if length > 0 {
            if length as usize > MAX_TEXT_BYTES {
                return Err(LuminaError::Other(format!(
                    "cut text length {length} exceeds limit"
                )));
            }
            let mut bytes = vec![0u8; length as usize];
            self.read_fully(&mut bytes)?;
            return Ok(Some(ExtendedClipboardData {
                text: Some(decode_cut_text(&bytes)),
                image_png: None,
            }));
        }
        let size = length.unsigned_abs() as usize;
        if size > MAX_TEXT_BYTES {
            return Err(LuminaError::Other(format!(
                "cut text length {size} exceeds limit"
            )));
        }
        let mut bytes = vec![0u8; size];
        self.read_fully(&mut bytes)?;
        if extended_clipboard::is_capabilities(&bytes) {
            // The server speaks Extended Clipboard: answer with ours, once, and use it from now on.
            if !self.extended_clipboard_enabled {
                self.extended_clipboard_enabled = true;
                self.stream
                    .write_all(&extended_clipboard::client_capabilities_message()?)
                    .map_err(|error| LuminaError::Transport(error.to_string()))?;
            }
            return Ok(None);
        }
        extended_clipboard::parse_server_cut_text(length, &bytes)
    }
}
