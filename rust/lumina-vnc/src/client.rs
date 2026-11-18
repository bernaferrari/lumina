use std::io::{self, Read, Write};
use std::sync::Arc;
use std::time::{Duration, Instant};

use lumina_core::error::{LuminaError, Result};

use crate::encodings::{
    CLIENT_ENCODINGS, ENCODING_COPY_RECT, ENCODING_HEXTILE, ENCODING_RAW, ENCODING_RRE,
    ENCODING_TIGHT, ENCODING_ZRLE, Framebuffer, PSEUDO_CURSOR, PSEUDO_DESKTOP_SIZE,
    PSEUDO_EXTENDED_DESKTOP_SIZE, PSEUDO_LAST_RECT, decode_hextile, decode_rre, decode_tight,
    decode_zrle, read_pixel,
};
use crate::extended_clipboard::{
    self, ExtendedClipboardData, encode_image_provide, encode_text_provide,
};
use crate::handshake::{MAX_TEXT_BYTES, OpenedVnc, open_rfb};
use crate::input::{InputEvent, VncInputQueue};
use crate::protocol::{
    PixelFormat, ServerInfo, VncAuthMode, VncConnectOptions, decode_cut_text,
    encode_client_cut_text, parse_vnc_endpoint, write_u16_be, write_u32_be,
};
use crate::transport::{MESSAGE_READ_TIMEOUT, ReadTimeout, VncTransport, open_transport};
use crate::viewport::ViewportRefresh;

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

/// Upper bound for a single ZRLE compressed payload.
const MAX_ZRLE_BYTES: usize = 512 * 1024 * 1024;
/// Upper bound for cursor pixel data (pixels plus bitmask).
const MAX_CURSOR_BYTES: usize = 64 * 1024 * 1024;
/// Upper bound for RRE subrectangles in one rectangle.
const MAX_RRE_SUBRECTS: usize = 1 << 20;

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

#[derive(Clone, Copy)]
struct PointerBounds {
    offset_x: u16,
    offset_y: u16,
    width: u16,
    height: u16,
}

fn pointer_message(bounds: PointerBounds, x: u16, y: u16, buttons: u8) -> [u8; 6] {
    let mut message = [5, buttons, 0, 0, 0, 0];
    let x = bounds
        .offset_x
        .saturating_add(x.min(bounds.width.saturating_sub(1)));
    let y = bounds
        .offset_y
        .saturating_add(y.min(bounds.height.saturating_sub(1)));
    write_u16_be(&mut message[2..4], x);
    write_u16_be(&mut message[4..6], y);
    message
}

fn key_message(symbol: u32, pressed: bool) -> [u8; 8] {
    let mut message = [4, u8::from(pressed), 0, 0, 0, 0, 0, 0];
    write_u32_be(&mut message[4..8], symbol);
    message
}

fn flush_queued_input(
    stream: &mut VncTransport,
    queue: Option<&VncInputQueue>,
    bounds: PointerBounds,
) -> io::Result<()> {
    let Some(queue) = queue.filter(|queue| queue.has_work()) else {
        return Ok(());
    };
    for _ in 0..32 {
        match queue.pop().map_err(io::Error::other)? {
            Some(InputEvent::Pointer { x, y, buttons, .. }) => {
                stream.write_all(&pointer_message(bounds, x, y, buttons))?
            }
            Some(InputEvent::Key(symbol, pressed)) => {
                stream.write_all(&key_message(symbol, pressed))?
            }
            None => break,
        }
    }
    Ok(())
}

/// Reader for all server message bodies, including streaming decoders such as Tight.
struct VncMessageReader<'a> {
    stream: &'a mut VncTransport,
    input: Option<&'a VncInputQueue>,
    bounds: PointerBounds,
    deadline: Option<Instant>,
}

impl Read for VncMessageReader<'_> {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        let Some(deadline) = self.deadline else {
            return self.stream.read(buffer);
        };
        let chunk = buffer.len().min(64 * 1024);
        loop {
            if Instant::now() >= deadline {
                return Err(io::Error::new(
                    io::ErrorKind::TimedOut,
                    "VNC message read timed out",
                ));
            }
            flush_queued_input(self.stream, self.input, self.bounds)?;
            match self.stream.read(&mut buffer[..chunk]) {
                Err(error) if is_read_retry(&error) => continue,
                result => return result,
            }
        }
    }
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
            let message = encode_text_provide(text);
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

    fn handle_server_message(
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

    pub fn cursor_revision(&self) -> u64 {
        self.cursor_revision
    }

    pub fn cursor_state(&self) -> Option<&CursorState> {
        self.cursor.as_ref()
    }

    pub fn copy_framebuffer_rgba(&self) -> Vec<u8> {
        let width = self.viewport_w as usize;
        let height = self.viewport_h as usize;
        let mut rgba = vec![0u8; width * height * 4];
        let bpp = self.framebuffer.bpp();
        let stride = self.framebuffer.stride();
        let format = &self.framebuffer.pixel_format;
        let visible_width = width.min(usize::from(
            self.framebuffer.width.saturating_sub(self.viewport_x),
        ));
        let visible_height = height.min(usize::from(
            self.framebuffer.height.saturating_sub(self.viewport_y),
        ));
        if *format == PixelFormat::RGBA_32 && visible_width > 0 {
            for y in 0..visible_height {
                let src =
                    (usize::from(self.viewport_y) + y) * stride + usize::from(self.viewport_x) * 4;
                let dest = y * width * 4;
                let (source_pixels, _) =
                    self.framebuffer.data[src..src + visible_width * 4].as_chunks::<4>();
                let (destination_pixels, _) =
                    rgba[dest..dest + visible_width * 4].as_chunks_mut::<4>();
                for (src, dst) in source_pixels.iter().zip(destination_pixels) {
                    *dst = [src[2], src[1], src[0], 255];
                }
            }
            return rgba;
        }
        for y in 0..height {
            for x in 0..width {
                let src_y = self.viewport_y as usize + y;
                let src_x = self.viewport_x as usize + x;
                let out = (y * width + x) * 4;
                if src_x >= self.framebuffer.width as usize
                    || src_y >= self.framebuffer.height as usize
                {
                    // Viewport outside the framebuffer: leave the pixel black.
                    continue;
                }
                let offset = src_y * stride + src_x * bpp;
                let pixel = read_pixel(&self.framebuffer.data, offset, format);
                rgba[out] = pixel[0];
                rgba[out + 1] = pixel[1];
                rgba[out + 2] = pixel[2];
                rgba[out + 3] = 255;
            }
        }
        rgba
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

    fn handle_framebuffer_update(
        &mut self,
        on_frame: &mut dyn FnMut(&[u8], u16, u16),
    ) -> Result<()> {
        let mut header = [0u8; 3];
        self.read_fully(&mut header)?;
        let rect_count = crate::protocol::read_u16_be(&header, 1);
        let mut changed = false;
        for _ in 0..rect_count {
            let mut rect = [0u8; 12];
            self.read_fully(&mut rect)?;
            let x = crate::protocol::read_u16_be(&rect, 0);
            let y = crate::protocol::read_u16_be(&rect, 2);
            let w = crate::protocol::read_u16_be(&rect, 4);
            let h = crate::protocol::read_u16_be(&rect, 6);
            let encoding = crate::protocol::read_u32_be(&rect, 8) as i32;
            if encoding == PSEUDO_LAST_RECT {
                break;
            }
            if self.logged_rects < 40 {
                self.logged_rects += 1;
                tracing::debug!("VNC rect {x},{y} {w}x{h} encoding {encoding}");
            }
            if let Err(error) = self.decode_rectangle(x, y, w, h, encoding) {
                tracing::debug!("VNC rect {x},{y} {w}x{h} encoding {encoding} failed: {error}");
                return Err(error);
            }
            changed |= encoding >= 0;
            if encoding >= 0
                && encoding != ENCODING_COPY_RECT
                && let Some(refresh) = self.viewport_refresh.as_mut()
            {
                refresh.include(x, y, w, h);
            }
        }
        if changed
            && self
                .viewport_refresh
                .as_ref()
                .is_none_or(ViewportRefresh::complete)
        {
            self.viewport_refresh = None;
            on_frame(&self.framebuffer.data, self.viewport_w, self.viewport_h);
        }
        self.update_requested_at = None;
        Ok(())
    }

    fn decode_rectangle(&mut self, x: u16, y: u16, w: u16, h: u16, encoding: i32) -> Result<()> {
        match encoding {
            ENCODING_RAW | ENCODING_COPY_RECT | ENCODING_RRE | ENCODING_HEXTILE | ENCODING_ZRLE
            | ENCODING_TIGHT => self.validate_rect(x, y, w, h)?,
            _ => {}
        }
        match encoding {
            ENCODING_RAW => {
                let bytes = w as usize * h as usize * self.framebuffer.bpp();
                let mut raw = vec![0u8; bytes];
                self.read_fully(&mut raw)?;
                self.framebuffer.blit_raw(x, y, w, h, &raw);
            }
            ENCODING_COPY_RECT => {
                let mut coords = [0u8; 4];
                self.read_fully(&mut coords)?;
                let src_x = crate::protocol::read_u16_be(&coords, 0);
                let src_y = crate::protocol::read_u16_be(&coords, 2);
                self.validate_rect(src_x, src_y, w, h)?;
                self.framebuffer.copy_rect(src_x, src_y, x, y, w, h);
            }
            ENCODING_RRE => {
                let bpp = self.framebuffer.bpp();
                let mut header = vec![0u8; 4 + bpp];
                self.read_fully(&mut header)?;
                let subrect_count = crate::protocol::read_u32_be(&header, 0) as usize;
                if subrect_count > MAX_RRE_SUBRECTS {
                    return Err(LuminaError::Other(format!(
                        "RRE subrect count {subrect_count} exceeds limit"
                    )));
                }
                let mut data = header;
                data.reserve(subrect_count * (bpp + 8));
                for _ in 0..subrect_count {
                    let mut chunk = vec![0u8; bpp + 8];
                    self.read_fully(&mut chunk)?;
                    data.extend_from_slice(&chunk);
                }
                decode_rre(&mut self.framebuffer, x, y, w, h, &data, 0)?;
            }
            ENCODING_HEXTILE => {
                let bpp = self.framebuffer.bpp();
                let mut data = Vec::new();
                self.read_hextile_data(x, y, w, h, bpp, &mut data)?;
                decode_hextile(&mut self.framebuffer, x, y, w, h, &data, 0)?;
            }
            ENCODING_ZRLE => {
                let mut len_buf = [0u8; 4];
                self.read_fully(&mut len_buf)?;
                let length = crate::protocol::read_u32_be(&len_buf, 0) as usize;
                if length > MAX_ZRLE_BYTES {
                    return Err(LuminaError::Other(format!(
                        "ZRLE payload length {length} exceeds limit"
                    )));
                }
                let mut data = vec![0u8; 4 + length];
                data[..4].copy_from_slice(&len_buf);
                self.read_fully(&mut data[4..])?;
                decode_zrle(&mut self.framebuffer, x, y, w, h, &data)?;
            }
            ENCODING_TIGHT => {
                let bounds = self.pointer_bounds();
                let mut reader = VncMessageReader {
                    stream: &mut self.stream,
                    input: self.input.as_deref(),
                    bounds,
                    deadline: self.input_read_deadline,
                };
                decode_tight(&mut self.framebuffer, x, y, w, h, &mut reader)?;
            }
            PSEUDO_DESKTOP_SIZE => {
                self.update_layout(w, h, vec![self.whole_desktop(w, h)])?;
            }
            PSEUDO_EXTENDED_DESKTOP_SIZE => {
                self.decode_extended_desktop_size(x, y, w, h)?;
            }
            PSEUDO_CURSOR => {
                self.decode_cursor(x, y, w, h)?;
            }
            other => {
                return Err(LuminaError::Other(format!(
                    "unsupported VNC encoding {other}"
                )));
            }
        }
        Ok(())
    }

    /// Rejects rectangles that do not fit inside the framebuffer before any
    /// payload is read, so allocation sizes stay bounded by the framebuffer.
    fn validate_rect(&self, x: u16, y: u16, w: u16, h: u16) -> Result<()> {
        if x as u32 + w as u32 > self.framebuffer.width as u32
            || y as u32 + h as u32 > self.framebuffer.height as u32
        {
            return Err(LuminaError::Other(format!(
                "rectangle {x},{y} {w}x{h} exceeds framebuffer {}x{}",
                self.framebuffer.width, self.framebuffer.height
            )));
        }
        Ok(())
    }

    fn decode_extended_desktop_size(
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

    fn whole_desktop(&self, width: u16, height: u16) -> VncDisplay {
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

    fn update_layout(&mut self, width: u16, height: u16, displays: Vec<VncDisplay>) -> Result<()> {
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

    fn read_server_cut_text(&mut self) -> Result<Option<ExtendedClipboardData>> {
        let mut header = [0u8; 7];
        self.read_fully(&mut header)?;
        let length = i32::from_be_bytes(header[3..7].try_into().expect("length"));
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
                    .write_all(&extended_clipboard::client_capabilities_message())
                    .map_err(|error| LuminaError::Transport(error.to_string()))?;
            }
            return Ok(None);
        }
        extended_clipboard::parse_server_cut_text(length, &bytes)
    }

    fn read_hextile_data(
        &mut self,
        x: u16,
        y: u16,
        w: u16,
        h: u16,
        bpp: usize,
        out: &mut Vec<u8>,
    ) -> Result<()> {
        const TILE: u16 = 16;
        let mut ty = y;
        while ty < y + h {
            let th = TILE.min(y + h - ty);
            let mut tx = x;
            while tx < x + w {
                let tw = TILE.min(x + w - tx);
                let mut mask_buf = [0u8; 1];
                self.read_fully(&mut mask_buf)?;
                out.extend_from_slice(&mask_buf);
                let mask = mask_buf[0];
                if mask & 0x01 != 0 {
                    let bytes = tw as usize * th as usize * bpp;
                    let mut raw = vec![0u8; bytes];
                    self.read_fully(&mut raw)?;
                    out.extend_from_slice(&raw);
                } else {
                    if mask & 0x02 != 0 {
                        let mut bg = vec![0u8; bpp];
                        self.read_fully(&mut bg)?;
                        out.extend_from_slice(&bg);
                    }
                    if mask & 0x04 != 0 {
                        let mut fg = vec![0u8; bpp];
                        self.read_fully(&mut fg)?;
                        out.extend_from_slice(&fg);
                    }
                    if mask & 0x08 != 0 {
                        let mut count_buf = [0u8; 1];
                        self.read_fully(&mut count_buf)?;
                        out.extend_from_slice(&count_buf);
                        let subrect_count = count_buf[0] as usize;
                        for _ in 0..subrect_count {
                            if mask & 0x10 != 0 {
                                let mut color = vec![0u8; bpp];
                                self.read_fully(&mut color)?;
                                out.extend_from_slice(&color);
                            }
                            let mut xy = [0u8; 1];
                            self.read_fully(&mut xy)?;
                            out.extend_from_slice(&xy);
                            let mut wh = [0u8; 1];
                            self.read_fully(&mut wh)?;
                            out.extend_from_slice(&wh);
                        }
                    }
                }
                tx += tw;
            }
            ty += th;
        }
        Ok(())
    }

    fn decode_cursor(&mut self, hotspot_x: u16, hotspot_y: u16, w: u16, h: u16) -> Result<()> {
        if w == 0 || h == 0 {
            if self.cursor.take().is_some() {
                self.cursor_revision = self.cursor_revision.wrapping_add(1);
            }
            return Ok(());
        }
        let bpp = self.framebuffer.bpp();
        let pixel_bytes = w as usize * h as usize * bpp;
        let mask_stride = (w as usize).div_ceil(8);
        let mask_bytes = mask_stride * h as usize;
        if pixel_bytes + mask_bytes > MAX_CURSOR_BYTES {
            return Err(LuminaError::Other(format!("cursor {w}x{h} exceeds limit")));
        }
        let mut pixels = vec![0u8; pixel_bytes];
        self.read_fully(&mut pixels)?;
        let mut mask = vec![0u8; mask_bytes];
        self.read_fully(&mut mask)?;
        let format = &self.framebuffer.pixel_format;
        let mut rgba = vec![0u8; w as usize * h as usize * 4];
        for row in 0..h as usize {
            for col in 0..w as usize {
                let mask_bit = (mask[row * mask_stride + col / 8] >> (7 - col % 8)) & 1;
                let offset = row * w as usize * bpp + col * bpp;
                let rgb = read_pixel(&pixels, offset, format);
                let out = (row * w as usize + col) * 4;
                rgba[out] = rgb[0];
                rgba[out + 1] = rgb[1];
                rgba[out + 2] = rgb[2];
                rgba[out + 3] = if mask_bit != 0 { 255 } else { 0 };
            }
        }
        self.cursor_revision = self.cursor_revision.wrapping_add(1);
        self.cursor = Some(CursorState {
            width: w,
            height: h,
            hotspot_x,
            hotspot_y,
            rgba,
        });
        Ok(())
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

fn is_read_retry(error: &std::io::Error) -> bool {
    matches!(
        error.kind(),
        std::io::ErrorKind::WouldBlock
            | std::io::ErrorKind::TimedOut
            | std::io::ErrorKind::Interrupted
    )
}

fn write_pixel_format(out: &mut [u8], format: &PixelFormat) {
    out[0] = format.bits_per_pixel;
    out[1] = format.depth;
    out[2] = u8::from(format.big_endian);
    out[3] = u8::from(format.true_color);
    write_u16_be(&mut out[4..6], format.red_max);
    write_u16_be(&mut out[6..8], format.green_max);
    write_u16_be(&mut out[8..10], format.blue_max);
    out[10] = format.red_shift;
    out[11] = format.green_shift;
    out[12] = format.blue_shift;
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::handshake::pick_security_type;
    use crate::protocol::{SECURITY_NONE, SECURITY_VNC_AUTH};
    use crate::vencrypt::SECURITY_VENCRYPT;
    use std::net::TcpListener;
    use std::net::TcpStream;

    /// Builds a client around a loopback socket pair so rect decoding can be
    /// exercised against crafted server bytes without a real server.
    fn loopback_client(width: u16, height: u16) -> (VncClient, TcpStream) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let server_end = TcpStream::connect(addr).unwrap();
        let client_end = listener.accept().unwrap().0;
        let read_timeout = ReadTimeout::Tcp(client_end.try_clone().unwrap());
        let client = VncClient {
            stream: VncTransport::Tcp(client_end),
            server: ServerInfo {
                width,
                height,
                pixel_format: PixelFormat::RGBA_32,
                name: "test".to_string(),
            },
            framebuffer: Framebuffer::new(width, height, PixelFormat::RGBA_32).unwrap(),
            displays: Vec::new(),
            selected_display: None,
            needs_full_update: false,
            viewport_x: 0,
            viewport_y: 0,
            viewport_w: width,
            viewport_h: height,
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
            peer_fingerprint: None,
        };
        (client, server_end)
    }

    fn send(server_end: &mut TcpStream, bytes: &[u8]) {
        server_end.write_all(bytes).unwrap();
        server_end.flush().unwrap();
    }

    #[test]
    fn changing_screens_releases_old_input_and_waits_for_the_new_picture() {
        let (mut client, mut server) = loopback_client(8, 2);
        server
            .set_read_timeout(Some(Duration::from_secs(2)))
            .unwrap();
        client.displays = vec![
            VncDisplay {
                id: 1,
                x: 0,
                y: 0,
                width: 4,
                height: 2,
                name: "Left".into(),
                primary: true,
                flags: 0,
            },
            VncDisplay {
                id: 2,
                x: 4,
                y: 0,
                width: 4,
                height: 2,
                name: "Right".into(),
                primary: false,
                flags: 0,
            },
        ];
        let input = client.attach_input_queue();
        client.track_presented_viewport().unwrap();
        input.pointer_at(1, 2, 1, 1).unwrap();
        input.key_at(1, 0xffe3, true).unwrap();
        client.flush_input().unwrap();
        let mut initial = [0; 14];
        server.read_exact(&mut initial).unwrap();
        assert_eq!(&initial[..6], &[5, 1, 0, 2, 0, 1]);

        input.pointer_at(1, 3, 0, 1).unwrap(); // This queued movement never reaches the server.
        client.select_display(1).unwrap();
        let mut change = [0; 24];
        server.read_exact(&mut change).unwrap();
        assert_eq!(&change[..8], &key_message(0xffe3, false));
        assert_eq!(&change[8..14], &[5, 0, 0, 2, 0, 1]); // release at the old coordinates
        assert_eq!(&change[14..], &[3, 0, 0, 4, 0, 0, 0, 4, 0, 2]);
        assert!(input.pointer_at(1, 1, 1, 1).is_err());

        let update = |x: u16| {
            let mut bytes = vec![0, 0, 0, 1];
            for component in [x, 0, 4, 2] {
                bytes.extend(component.to_be_bytes());
            }
            bytes.extend(ENCODING_RAW.to_be_bytes());
            bytes.resize(bytes.len() + 32, x as u8);
            bytes
        };
        let mut displayed = None;
        send(&mut server, &update(0));
        client
            .read_server_message(&mut |_, w, h| displayed = Some((w, h)), &mut |_| {})
            .unwrap();
        assert_eq!(
            displayed, None,
            "a late update from the old viewport is not a new picture"
        );
        send(&mut server, &update(4));
        client
            .read_server_message(&mut |_, w, h| displayed = Some((w, h)), &mut |_| {})
            .unwrap();
        assert_eq!(displayed, Some((4, 2)));

        input
            .pointer_at(client.viewport_revision(), 1, 1, 1)
            .unwrap();
        client.flush_input().unwrap();
        let mut pointer = [0; 6];
        server.read_exact(&mut pointer).unwrap();
        assert_eq!(pointer, [5, 1, 0, 5, 0, 1]);
    }

    #[test]
    fn pointer_is_sent_before_a_partial_rectangle_finishes() {
        for (encoding, tail) in [
            (ENCODING_RAW, [0, 0, 0, 0]),
            (ENCODING_TIGHT, [0x80, 10, 20, 30]),
        ] {
            verify_paced_rectangle(encoding, tail);
        }
    }

    fn verify_paced_rectangle(encoding: i32, tail: [u8; 4]) {
        let (mut client, mut server) = loopback_client(10, 10);
        let input = client.attach_input_queue();
        // One 1×1 rectangle whose data arrives separately from its header.
        let mut message = vec![0, 0, 0, 1, 0, 0, 0, 0, 0, 1, 0, 1];
        message.extend_from_slice(&encoding.to_be_bytes());
        send(&mut server, &message);
        server
            .set_read_timeout(Some(Duration::from_secs(2)))
            .unwrap();
        let peer = std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(40));
            input.pointer(9, 7, 1).unwrap();
            let mut event = [0; 6];
            let result = server.read_exact(&mut event);
            send(&mut server, &tail);
            result.unwrap();
            assert_eq!(event, [5, 1, 0, 9, 0, 7]);
        });
        let mut frames = 0;
        assert!(
            client
                .poll_server_message(
                    Duration::from_millis(10),
                    &mut |_, _, _| frames += 1,
                    &mut |_| {}
                )
                .unwrap()
        );
        peer.join().unwrap();
        assert_eq!(frames, 1);
    }

    #[test]
    fn extended_desktop_uses_fixed_screen_records_and_reads_the_following_graphics() {
        let (mut client, mut server) = loopback_client(4, 2);
        let mut message = vec![0, 0, 0, 2, 0, 0, 0, 0, 0, 8, 0, 2];
        message.extend_from_slice(&PSEUDO_EXTENDED_DESKTOP_SIZE.to_be_bytes());
        message.extend_from_slice(&[2, 0, 0, 0]);
        for (id, x, flags) in [(17u32, 0u16, 0u32), (90, 4, 4)] {
            message.extend_from_slice(&id.to_be_bytes());
            for component in [x, 0, 4, 2] {
                message.extend_from_slice(&component.to_be_bytes());
            }
            message.extend_from_slice(&flags.to_be_bytes());
        }
        // Color the rightmost pixel of the expanded desktop.
        message.extend_from_slice(&[0, 7, 0, 0, 0, 1, 0, 1]);
        message.extend_from_slice(&ENCODING_RAW.to_be_bytes());
        message.extend_from_slice(&[21, 22, 23, 0]);
        send(&mut server, &message);
        client
            .read_server_message(
                &mut |_, width, height| assert_eq!((width, height), (8, 2)),
                &mut |_| {},
            )
            .unwrap();
        assert_eq!(client.displays()[1].id, 90);
        assert_eq!(client.displays()[1].x, 4);
        assert_eq!(client.displays()[1].flags, 4);
        assert_eq!(&client.copy_framebuffer_rgba()[28..32], &[23, 22, 21, 255]);
    }

    #[test]
    fn full_viewport_grows_and_shrinks_with_desktop_size() {
        let (mut client, mut server) = loopback_client(3, 2);
        for (width, height) in [(6, 4), (2, 1)] {
            let mut message = vec![0, 0, 0, 1, 0, 0, 0, 0, 0, width, 0, height];
            message.extend_from_slice(&PSEUDO_DESKTOP_SIZE.to_be_bytes());
            send(&mut server, &message);
            client
                .read_server_message(
                    &mut |_, _, _| panic!("layout-only update has no pixels"),
                    &mut |_| {},
                )
                .unwrap();
            assert_eq!(
                (client.width(), client.height()),
                (u16::from(width), u16::from(height))
            );
            client.request_framebuffer_update(true).unwrap();
            let mut request = [0; 10];
            server.read_exact(&mut request).unwrap();
            assert_eq!(request, [3, 0, 0, 0, 0, 0, 0, width, 0, height]);
        }
    }

    #[test]
    fn last_rect_leaves_the_next_server_message_unread() {
        let (mut client, mut server_end) = loopback_client(1, 1);
        client.update_requested_at = Some(Instant::now());
        let mut messages = vec![0, 0, 0xff, 0xff];
        messages.extend_from_slice(&[0; 8]);
        messages.extend_from_slice(&PSEUDO_LAST_RECT.to_be_bytes());
        messages.push(2); // Bell
        send(&mut server_end, &messages);
        drop(server_end);

        let mut unexpected_frame = |_: &[u8], _, _| panic!("unexpected framebuffer");
        client
            .read_server_message(&mut unexpected_frame, &mut |_| {})
            .unwrap();
        assert!(client.update_requested_at.is_none());
        client
            .read_server_message(&mut unexpected_frame, &mut |_| {})
            .unwrap();
    }

    #[test]
    fn required_tls_only_selects_vencrypt() {
        let choose = |types: &[u8]| pick_security_type(types, VncAuthMode::Auto, None, None, true);
        assert_eq!(
            choose(&[SECURITY_NONE, SECURITY_VENCRYPT]).unwrap(),
            SECURITY_VENCRYPT
        );
        assert!(choose(&[SECURITY_NONE, SECURITY_VNC_AUTH]).is_err());
    }

    #[test]
    fn raw_rect_oversized_rejected() {
        let (mut client, _server_end) = loopback_client(100, 100);
        let error = client
            .decode_rectangle(0, 0, 200, 200, ENCODING_RAW)
            .unwrap_err();
        assert!(error.to_string().contains("exceeds framebuffer"));
    }

    #[test]
    fn zrle_length_bomb_rejected() {
        let (mut client, mut server_end) = loopback_client(64, 64);
        send(&mut server_end, &0x2000_0001u32.to_be_bytes());
        let error = client
            .decode_rectangle(0, 0, 64, 64, ENCODING_ZRLE)
            .unwrap_err();
        assert!(error.to_string().contains("exceeds limit"));
    }

    #[test]
    fn rre_subrect_bomb_rejected() {
        let (mut client, mut server_end) = loopback_client(64, 64);
        let header = (MAX_RRE_SUBRECTS + 1) as u32;
        let mut bytes = header.to_be_bytes().to_vec();
        bytes.extend_from_slice(&[0, 0, 0, 0]);
        send(&mut server_end, &bytes);
        let error = client
            .decode_rectangle(0, 0, 64, 64, ENCODING_RRE)
            .unwrap_err();
        assert!(error.to_string().contains("exceeds limit"));
    }

    #[test]
    fn cut_text_oversize_rejected() {
        let (mut client, mut server_end) = loopback_client(4, 4);
        let mut header = [0u8; 7];
        header[3..7].copy_from_slice(&0x0500_0000u32.to_be_bytes());
        send(&mut server_end, &header);
        let error = client.read_server_cut_text().unwrap_err();
        assert!(error.to_string().contains("exceeds limit"));
    }

    #[test]
    fn cursor_oversize_rejected() {
        let (mut client, _server_end) = loopback_client(4, 4);
        let error = client
            .decode_rectangle(0, 0, 65535, 65535, PSEUDO_CURSOR)
            .unwrap_err();
        assert!(error.to_string().contains("exceeds limit"));
    }

    #[test]
    fn set_pixel_format_reallocates_framebuffer() {
        let (mut client, _server_end) = loopback_client(3, 2);
        let rgba16 = PixelFormat {
            bits_per_pixel: 16,
            ..PixelFormat::RGBA_32
        };
        client.set_pixel_format(rgba16).unwrap();
        assert_eq!(client.framebuffer.data.len(), 3 * 2 * 2);
        client.set_pixel_format(PixelFormat::RGBA_32).unwrap();
        assert_eq!(client.framebuffer.data.len(), 3 * 2 * 4);
    }

    #[test]
    fn tight_minimal_rect_roundtrip() {
        let (mut client, mut server_end) = loopback_client(4, 4);
        let mut tpixes = Vec::new();
        for index in 0..4u8 * 4 {
            tpixes.extend_from_slice(&[index, 0x40, 0x80]);
        }
        let mut encoder =
            flate2::write::ZlibEncoder::new(Vec::new(), flate2::Compression::default());
        encoder.write_all(&tpixes).unwrap();
        let compressed = encoder.finish().unwrap();
        let mut message = vec![0x00u8];
        message.push(compressed.len() as u8); // compact length, single byte
        message.extend_from_slice(&compressed);
        send(&mut server_end, &message);
        client.decode_rectangle(0, 0, 4, 4, ENCODING_TIGHT).unwrap();
        assert_eq!(&client.framebuffer.data[0..4], &[0x80, 0x40, 0, 0xFF]);
        assert_eq!(&client.framebuffer.data[4..8], &[0x80, 0x40, 1, 0xFF]);
    }

    #[test]
    fn extended_clipboard_waits_for_the_server_to_announce_it() {
        let (mut client, mut server_end) = loopback_client(4, 4);
        assert!(
            !client.extended_clipboard_enabled,
            "Nothing is sent or assumed unasked"
        );
        // The server's capabilities: ServerCutText with a negative length and the caps flag.
        let caps = (1u32 << 24 | 1).to_be_bytes();
        let mut message = vec![0u8; 3];
        message.extend_from_slice(&(-(caps.len() as i32)).to_be_bytes());
        message.extend_from_slice(&caps);
        send(&mut server_end, &message);
        assert!(client.read_server_cut_text().unwrap().is_none());
        assert!(client.extended_clipboard_enabled);
        // Our capabilities go back exactly once, as a ClientCutText (type 6).
        server_end
            .set_read_timeout(Some(std::time::Duration::from_secs(2)))
            .unwrap();
        let mut reply = [0u8; 1];
        server_end.read_exact(&mut reply).unwrap();
        assert_eq!(reply[0], 6);
    }

    fn no_frame(_: &[u8], _: u16, _: u16) {}
    fn no_clipboard(_: ExtendedClipboardData) {}

    #[test]
    fn a_quiet_server_is_no_message_and_not_a_lost_session() {
        let (mut client, mut server_end) = loopback_client(4, 4);
        let wait = Duration::from_millis(20);
        let started = Instant::now();
        let polled = client.poll_server_message(wait, &mut no_frame, &mut no_clipboard);
        assert!(!polled.unwrap(), "Nothing arrived, so nothing was read");
        assert!(
            started.elapsed() < Duration::from_secs(2),
            "The poll gives up after its short wait, not the 30 s message timeout"
        );
        // The session is still usable: the next message is read in full.
        send(&mut server_end, &[2]);
        let polled =
            client.poll_server_message(Duration::from_secs(2), &mut no_frame, &mut no_clipboard);
        assert!(polled.unwrap());
    }

    #[test]
    fn a_message_that_started_is_read_to_the_end_past_the_short_wait() {
        let (mut client, mut server_end) = loopback_client(4, 4);
        // ServerCutText "hi", with a pause after the type byte longer than the poll's wait.
        send(&mut server_end, &[3]);
        let writer = std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(150));
            send(&mut server_end, &[0, 0, 0, 0, 0, 0, 2, b'h', b'i']);
            server_end
        });
        // A plain-text cut is not reported through on_clipboard, but it must be consumed whole.
        let polled =
            client.poll_server_message(Duration::from_millis(20), &mut no_frame, &mut no_clipboard);
        assert!(polled.unwrap());
        let mut server_end = writer.join().unwrap();
        send(&mut server_end, &[2]);
        let polled =
            client.poll_server_message(Duration::from_secs(2), &mut no_frame, &mut no_clipboard);
        assert!(
            polled.unwrap(),
            "The stream is still aligned on message boundaries"
        );
    }

    #[test]
    fn an_unanswered_incremental_request_is_not_repeated() {
        let (mut client, mut server_end) = loopback_client(4, 4);
        client.request_framebuffer_update(true).unwrap();
        client.request_framebuffer_update(true).unwrap();
        // Answer with an empty FramebufferUpdate; the next request goes out again.
        send(&mut server_end, &[0, 0, 0, 0]);
        assert!(
            client
                .poll_server_message(Duration::from_secs(2), &mut no_frame, &mut no_clipboard)
                .unwrap()
        );
        client.request_framebuffer_update(true).unwrap();
        server_end
            .set_read_timeout(Some(Duration::from_millis(300)))
            .unwrap();
        let mut received = Vec::new();
        let mut buffer = [0u8; 64];
        while let Ok(read) = server_end.read(&mut buffer) {
            if read == 0 {
                break;
            }
            received.extend_from_slice(&buffer[..read]);
        }
        assert_eq!(received.len(), 20, "Two requests of 10 bytes, not three");
    }
}
