mod framebuffer;
mod io;
mod messages;

#[cfg(test)]
mod tests;

use std::io::{Read, Write};
use std::sync::Arc;
use std::time::{Duration, Instant};

use lumina_core::error::{LuminaError, Result};

use crate::encodings::{CLIENT_ENCODINGS, Framebuffer};
use crate::extended_clipboard::{ExtendedClipboardData, encode_image_provide, encode_text_provide};
use crate::handshake::{OpenedVnc, open_rfb};
use crate::input::{InputEvent, VncInputQueue};
use crate::protocol::{
    PixelFormat, ServerInfo, VncAuthMode, VncConnectOptions, encode_client_cut_text,
    parse_vnc_endpoint, write_u16_be, write_u32_be,
};
use crate::transport::{MESSAGE_READ_TIMEOUT, ReadTimeout, VncTransport, open_transport};
use crate::viewport::ViewportRefresh;

use io::{
    PointerBounds, VncMessageReader, flush_queued_input, is_read_retry, key_message,
    pointer_message, write_pixel_format,
};

pub const DEFAULT_PORT: u16 = 5900;

/// An incremental update request the server hasn't answered is sent again after this long;
/// until then a new request would only repeat it.
const UPDATE_REQUEST_REFRESH: Duration = Duration::from_secs(1);

#[derive(Debug, Clone)]
pub struct VncDisplay {
    pub id: u32,
    pub x: u16,
    pub y: u16,
    pub width: u16,
    pub height: u16,
    pub name: String,
    pub primary: bool,
    pub flags: u32,
}

#[derive(Debug, Clone)]
pub struct CursorState {
    pub width: u16,
    pub height: u16,
    pub hotspot_x: u16,
    pub hotspot_y: u16,
    pub rgba: Vec<u8>,
}

pub struct VncClient {
    stream: VncTransport,
    server: ServerInfo,
    framebuffer: Framebuffer,
    displays: Vec<VncDisplay>,
    selected_display: Option<u32>,
    needs_full_update: bool,
    viewport_x: u16,
    viewport_y: u16,
    viewport_w: u16,
    viewport_h: u16,
    // Revision 0 is reserved for callers using the legacy RFB API.
    viewport_revision: u64,
    viewport_refresh: Option<ViewportRefresh>,
    cursor: Option<CursorState>,
    cursor_revision: u64,
    input: Option<Arc<VncInputQueue>>,
    input_read_deadline: Option<Instant>,
    extended_clipboard_enabled: bool,
    /// Rectangles described in the debug log so far; only the first few are.
    logged_rects: u32,
    /// Shortens the socket's read timeout while waiting for a message to start.
    read_timeout: ReadTimeout,
    /// When the incremental update request the server hasn't answered yet went out.
    update_requested_at: Option<Instant>,
    /// SHA-256 fingerprint of the TLS peer certificate, set by VeNCrypt TLS
    /// upgrades so callers can persist it (trust-on-first-use).
    peer_fingerprint: Option<String>,
}

impl VncClient {
    pub fn connect(raw_endpoint: &str, password: Option<&str>) -> Result<Self> {
        let endpoint = parse_vnc_endpoint(raw_endpoint, DEFAULT_PORT)
            .ok_or_else(|| LuminaError::Other("invalid VNC endpoint".into()))?;
        Self::connect_options(&VncConnectOptions {
            endpoint,
            password: password.map(str::to_string),
            username: None,
            auth_mode: VncAuthMode::Auto,
            ssh_tunnel: None,
            use_tls: false,
            pinned_fingerprint: None,
        })
    }

    pub fn connect_options(options: &VncConnectOptions) -> Result<Self> {
        let stream = open_transport(&options.endpoint, options.ssh_tunnel.as_ref())?;
        Self::connect_transport(stream, options)
    }

    /// Fuzzing seam: run the complete client handshake against `stream`
    /// (server bytes in, client bytes out) instead of a TCP connection.
    #[cfg(feature = "fuzzing")]
    #[doc(hidden)]
    pub fn connect_stream_for_fuzzing(
        stream: impl Read + Write + Send + 'static,
        options: &VncConnectOptions,
    ) -> Result<Self> {
        Self::connect_transport(VncTransport::Memory(Box::new(stream)), options)
    }

    fn connect_transport(stream: VncTransport, options: &VncConnectOptions) -> Result<Self> {
        // Taken before a TLS upgrade wraps the socket out of reach.
        let read_timeout = ReadTimeout::for_transport(&stream)?;
        let OpenedVnc {
            stream,
            server,
            peer_fingerprint,
        } = open_rfb(stream, options)?;
        let framebuffer =
            Framebuffer::new(server.width, server.height, server.pixel_format.clone())?;
        let (viewport_w, viewport_h) = (server.width, server.height);
        tracing::debug!(
            "VNC server {}x{} '{}' format {:?}",
            server.width,
            server.height,
            server.name,
            server.pixel_format
        );
        let mut client = Self {
            stream,
            server,
            framebuffer,
            displays: Vec::new(),
            selected_display: None,
            needs_full_update: false,
            viewport_x: 0,
            viewport_y: 0,
            viewport_w,
            viewport_h,
            viewport_revision: 0,
            viewport_refresh: None,
            cursor: None,
            cursor_revision: 0,
            input: None,
            input_read_deadline: None,
            extended_clipboard_enabled: false,
            logged_rects: 0,
            read_timeout,
            update_requested_at: None,
            peer_fingerprint,
        };
        client.displays = vec![client.whole_desktop(viewport_w, viewport_h)];
        client.set_pixel_format(PixelFormat::RGBA_32)?;
        client.set_encodings(CLIENT_ENCODINGS)?;
        // Extended Clipboard starts when the server announces its capabilities.
        Ok(client)
    }

    pub fn width(&self) -> u16 {
        self.viewport_w
    }

    pub fn height(&self) -> u16 {
        self.viewport_h
    }

    pub fn desktop_name(&self) -> &str {
        &self.server.name
    }

    /// SHA-256 fingerprint of the TLS peer certificate when the connection was
    /// upgraded via VeNCrypt TLS; `None` for plaintext connections.
    pub fn peer_fingerprint(&self) -> Option<&str> {
        self.peer_fingerprint.as_deref()
    }

    pub fn displays(&self) -> &[VncDisplay] {
        &self.displays
    }

    pub fn viewport_revision(&self) -> u64 {
        self.viewport_revision
    }

    pub fn track_presented_viewport(&mut self) -> Result<()> {
        self.begin_viewport(
            self.viewport_x,
            self.viewport_y,
            self.viewport_w,
            self.viewport_h,
        )
    }

    pub fn select_display(&mut self, index: usize) -> Result<()> {
        let display = self
            .displays
            .get(index)
            .ok_or_else(|| LuminaError::Other(format!("invalid display index {index}")))?;
        let (id, x, y, width, height) = (
            display.id,
            display.x,
            display.y,
            display.width,
            display.height,
        );
        if self.viewport_revision == 0 {
            (
                self.viewport_x,
                self.viewport_y,
                self.viewport_w,
                self.viewport_h,
            ) = (x, y, width, height);
        } else {
            self.begin_viewport(x, y, width, height)?;
        }
        self.selected_display = Some(id);
        self.request_framebuffer_update(false)
    }

    fn begin_viewport(&mut self, x: u16, y: u16, width: u16, height: u16) -> Result<()> {
        let revision = self
            .viewport_revision
            .checked_add(1)
            .ok_or_else(|| LuminaError::Other("VNC viewport revision exhausted".into()))?;
        if let Some(input) = &self.input {
            let bounds = self.pointer_bounds();
            for release in input.change_viewport(revision) {
                let result = match release {
                    InputEvent::Pointer { x, y, buttons, .. } => self
                        .stream
                        .write_all(&pointer_message(bounds, x, y, buttons)),
                    InputEvent::Key(symbol, pressed) => {
                        self.stream.write_all(&key_message(symbol, pressed))
                    }
                };
                result.map_err(|error| LuminaError::Transport(error.to_string()))?;
            }
        }
        self.viewport_revision = revision;
        self.viewport_refresh = Some(ViewportRefresh::new(x, y, width, height));
        self.needs_full_update = true;
        self.update_requested_at = None;
        (
            self.viewport_x,
            self.viewport_y,
            self.viewport_w,
            self.viewport_h,
        ) = (x, y, width, height);
        Ok(())
    }

    pub fn send_client_cut_text(&mut self, text: &str) -> Result<()> {
        if self.extended_clipboard_enabled {
            let message = encode_text_provide(text)?;
            self.stream
                .write_all(&message)
                .map_err(|error| LuminaError::Transport(error.to_string()))
        } else {
            self.stream
                .write_all(&encode_client_cut_text(text))
                .map_err(|error| LuminaError::Transport(error.to_string()))
        }
    }

    pub fn send_client_clipboard_image(&mut self, bytes: &[u8], mime: Option<&str>) -> Result<()> {
        if !self.extended_clipboard_enabled {
            return Err(LuminaError::Other(
                "VNC image clipboard requires Extended Clipboard (no SSH tunnel)".into(),
            ));
        }
        let message = encode_image_provide(bytes, mime)?;
        self.stream
            .write_all(&message)
            .map_err(|error| LuminaError::Transport(error.to_string()))
    }

    pub fn send_pointer_event(&mut self, x: u16, y: u16, button_mask: u8) -> Result<()> {
        let msg = pointer_message(self.pointer_bounds(), x, y, button_mask);
        self.stream
            .write_all(&msg)
            .map_err(|error| LuminaError::Transport(error.to_string()))
    }

    pub fn send_key_event(&mut self, key_sym: u32, pressed: bool) -> Result<()> {
        let msg = key_message(key_sym, pressed);
        self.stream
            .write_all(&msg)
            .map_err(|error| LuminaError::Transport(error.to_string()))
    }

    /// Asks for the screen. An incremental request while the previous one is still unanswered
    /// is skipped, so polling often doesn't pile requests up at the server.
    pub fn request_framebuffer_update(&mut self, incremental: bool) -> Result<()> {
        if incremental
            && !self.needs_full_update
            && self
                .update_requested_at
                .is_some_and(|at| at.elapsed() < UPDATE_REQUEST_REFRESH)
        {
            return Ok(());
        }
        let incremental = incremental && !self.needs_full_update && self.viewport_refresh.is_none();
        let mut msg = [0u8; 10];
        msg[0] = 3;
        msg[1] = u8::from(incremental);
        write_u16_be(&mut msg[2..4], self.viewport_x);
        write_u16_be(&mut msg[4..6], self.viewport_y);
        write_u16_be(&mut msg[6..8], self.viewport_w);
        write_u16_be(&mut msg[8..10], self.viewport_h);
        self.stream
            .write_all(&msg)
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        self.update_requested_at = Some(Instant::now());
        self.needs_full_update = false;
        Ok(())
    }

    /// Reads one server message, waiting for it as long as the stream allows.
    pub fn read_server_message(
        &mut self,
        on_frame: &mut dyn FnMut(&[u8], u16, u16),
        on_clipboard: &mut dyn FnMut(ExtendedClipboardData),
    ) -> Result<()> {
        let mut header = [0u8; 1];
        self.read_fully(&mut header)?;
        self.handle_server_message(header[0], on_frame, on_clipboard)
    }

    /// Reads one server message if it starts within `wait`, and returns whether one did. A quiet
    /// server is not an error: an unchanged screen sends nothing. Once a message has started it
    /// is always read to the end, with the usual timeout.
    pub fn poll_server_message(
        &mut self,
        wait: Duration,
        on_frame: &mut dyn FnMut(&[u8], u16, u16),
        on_clipboard: &mut dyn FnMut(ExtendedClipboardData),
    ) -> Result<bool> {
        self.flush_input()?;
        let mut header = [0u8; 1];
        let transport = |error: std::io::Error| LuminaError::Transport(error.to_string());
        self.read_timeout.set(Some(wait)).map_err(transport)?;
        let started = self.stream.read(&mut header);
        let result = match started {
            Ok(0) => Err(LuminaError::Transport(
                "the server closed the connection".into(),
            )),
            Ok(_) => {
                self.input_read_deadline = Some(Instant::now() + MESSAGE_READ_TIMEOUT);
                self.handle_server_message(header[0], on_frame, on_clipboard)
                    .map(|()| true)
            }
            Err(error) if is_read_retry(&error) => Ok(false),
            Err(error) => Err(transport(error)),
        };
        self.input_read_deadline = None;
        self.read_timeout.set(None).map_err(transport)?;
        let started = result?;
        self.flush_input()?;
        Ok(started)
    }

    pub fn attach_input_queue(&mut self) -> Arc<VncInputQueue> {
        let queue = Arc::new(VncInputQueue::default());
        self.input = Some(queue.clone());
        queue
    }

    pub fn flush_input(&mut self) -> Result<()> {
        let bounds = self.pointer_bounds();
        flush_queued_input(&mut self.stream, self.input.as_deref(), bounds)
            .map_err(|error| LuminaError::Transport(error.to_string()))
    }

    fn pointer_bounds(&self) -> PointerBounds {
        PointerBounds {
            offset_x: self.viewport_x,
            offset_y: self.viewport_y,
            width: self.viewport_w,
            height: self.viewport_h,
        }
    }

    pub fn cursor_revision(&self) -> u64 {
        self.cursor_revision
    }

    pub fn cursor_state(&self) -> Option<&CursorState> {
        self.cursor.as_ref()
    }

    fn set_pixel_format(&mut self, format: PixelFormat) -> Result<()> {
        let mut msg = [0u8; 20];
        msg[0] = 0;
        write_pixel_format(&mut msg[4..20], &format);
        self.stream
            .write_all(&msg)
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        self.framebuffer.set_pixel_format(format)?;
        Ok(())
    }

    fn set_encodings(&mut self, encodings: &[i32]) -> Result<()> {
        let mut msg = vec![0u8; 4 + encodings.len() * 4];
        msg[0] = 2;
        write_u16_be(&mut msg[2..4], encodings.len() as u16);
        for (index, encoding) in encodings.iter().enumerate() {
            write_u32_be(&mut msg[4 + index * 4..8 + index * 4], *encoding as u32);
        }
        self.stream
            .write_all(&msg)
            .map_err(|error| LuminaError::Transport(error.to_string()))
    }

    fn read_fully(&mut self, buffer: &mut [u8]) -> Result<()> {
        let bounds = self.pointer_bounds();
        VncMessageReader {
            stream: &mut self.stream,
            input: self.input.as_deref(),
            bounds,
            deadline: self.input_read_deadline,
        }
        .read_exact(buffer)
        .map_err(|error| LuminaError::Transport(error.to_string()))
    }
}
