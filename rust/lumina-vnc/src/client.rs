use std::io::{self, Read, Write};
use std::net::{TcpStream, ToSocketAddrs};
use std::sync::Arc;
use std::time::{Duration, Instant};

use lumina_core::error::{LuminaError, Result};

use crate::auth::encrypt_challenge;
use crate::auth_ard::{SECURITY_ARD, authenticate_ard};
use crate::encodings::{
    CLIENT_ENCODINGS, ENCODING_COPY_RECT, ENCODING_HEXTILE, ENCODING_RAW, ENCODING_RRE,
    ENCODING_TIGHT, ENCODING_ZRLE, Framebuffer, PSEUDO_CURSOR, PSEUDO_DESKTOP_SIZE,
    PSEUDO_EXTENDED_DESKTOP_SIZE, PSEUDO_LAST_RECT, decode_hextile, decode_rre, decode_tight,
    decode_zrle, read_pixel,
};
use crate::extended_clipboard::{
    self, ExtendedClipboardData, encode_image_provide, encode_text_provide,
};
use crate::input::{InputEvent, VncInputQueue};
use crate::protocol::{
    PixelFormat, RFB_VERSION, SECURITY_NONE, SECURITY_VNC_AUTH, ServerInfo, VncAuthMode,
    VncConnectOptions, VncEndpoint, decode_cut_text, encode_client_cut_text, parse_server_init,
    parse_vnc_endpoint, write_u16_be, write_u32_be,
};
use crate::tls_stream::TlsVncStream;
use crate::vencrypt::{CertificateAuth, SECURITY_VENCRYPT, negotiate_vencrypt};
use crate::viewport::ViewportRefresh;

#[cfg(feature = "ssh-tunnel")]
use crate::tunnel::{SshTunnel, SshTunnelConfig};

pub const DEFAULT_PORT: u16 = 5900;

/// Time allowed to finish an already-started server message.
const MESSAGE_READ_TIMEOUT: Duration = Duration::from_secs(30);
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

/// Upper bound for server-provided text (desktop name, clipboard, reason
/// strings) checked before any allocation.
const MAX_TEXT_BYTES: usize = 64 * 1024 * 1024;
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
    tls_host: String,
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

// Intentionally kept flat: boxing the TLS stream would add a heap indirection on every transport read/write.
#[allow(clippy::large_enum_variant)]
enum VncTransport {
    Tcp(TcpStream),
    Tls(TlsVncStream),
    #[cfg(feature = "ssh-tunnel")]
    Ssh(SshTunnel),
    /// In-memory server bytes for rust/fuzz; never constructed by products.
    #[cfg(feature = "fuzzing")]
    Memory(Box<dyn MemoryStream>),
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

/// A second handle on the socket under the transport (also under TLS), for changing how long
/// a read may block.
enum ReadTimeout {
    Tcp(TcpStream),
    #[cfg(feature = "ssh-tunnel")]
    Ssh(ssh2::Session),
    /// Reads block for as long as the stream does.
    Unavailable,
}

impl ReadTimeout {
    fn for_transport(transport: &VncTransport) -> Result<Self> {
        Ok(match transport {
            VncTransport::Tcp(stream) => Self::Tcp(
                stream
                    .try_clone()
                    .map_err(|error| LuminaError::Transport(error.to_string()))?,
            ),
            VncTransport::Tls(_) => Self::Unavailable,
            #[cfg(feature = "ssh-tunnel")]
            VncTransport::Ssh(tunnel) => Self::Ssh(tunnel.session()),
            #[cfg(feature = "fuzzing")]
            VncTransport::Memory(_) => Self::Unavailable,
        })
    }

    /// `None` restores the timeout used inside a message.
    fn set(&self, wait: Option<Duration>) -> std::io::Result<()> {
        match self {
            Self::Tcp(stream) => {
                stream.set_read_timeout(Some(wait.unwrap_or(MESSAGE_READ_TIMEOUT)))
            }
            #[cfg(feature = "ssh-tunnel")]
            Self::Ssh(session) => {
                session.set_timeout(wait.unwrap_or(MESSAGE_READ_TIMEOUT).as_millis().max(1) as u32);
                Ok(())
            }
            Self::Unavailable => Ok(()),
        }
    }
}

#[cfg(feature = "fuzzing")]
trait MemoryStream: Read + Write + Send {}
#[cfg(feature = "fuzzing")]
impl<T: Read + Write + Send> MemoryStream for T {}

impl Read for VncTransport {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        match self {
            Self::Tcp(stream) => stream.read(buf),
            Self::Tls(stream) => stream.read(buf),
            #[cfg(feature = "ssh-tunnel")]
            Self::Ssh(tunnel) => tunnel.read(buf),
            #[cfg(feature = "fuzzing")]
            Self::Memory(stream) => stream.read(buf),
        }
    }
}

impl Write for VncTransport {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        match self {
            Self::Tcp(stream) => stream.write(buf),
            Self::Tls(stream) => stream.write(buf),
            #[cfg(feature = "ssh-tunnel")]
            Self::Ssh(tunnel) => tunnel.write(buf),
            #[cfg(feature = "fuzzing")]
            Self::Memory(stream) => stream.write(buf),
        }
    }

    fn flush(&mut self) -> std::io::Result<()> {
        match self {
            Self::Tcp(stream) => stream.flush(),
            Self::Tls(stream) => stream.flush(),
            #[cfg(feature = "ssh-tunnel")]
            Self::Ssh(tunnel) => tunnel.flush(),
            #[cfg(feature = "fuzzing")]
            Self::Memory(stream) => stream.flush(),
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
        let endpoint = &options.endpoint;
        // Taken before a TLS upgrade wraps the socket out of reach.
        let read_timeout = ReadTimeout::for_transport(&stream)?;
        let mut client = Self {
            stream,
            tls_host: endpoint.host.clone(),
            server: ServerInfo {
                width: 0,
                height: 0,
                pixel_format: PixelFormat::RGBA_32,
                name: String::new(),
            },
            framebuffer: Framebuffer::new(0, 0, PixelFormat::RGBA_32)?,
            displays: Vec::new(),
            selected_display: None,
            needs_full_update: false,
            viewport_x: 0,
            viewport_y: 0,
            viewport_w: 0,
            viewport_h: 0,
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
        let password = options.password.as_deref().or(endpoint.password.as_deref());
        client.handshake(
            password,
            options.username.as_deref(),
            options.auth_mode,
            options.use_tls,
            options.pinned_fingerprint.as_deref(),
        )?;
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

    fn handshake(
        &mut self,
        password: Option<&str>,
        username: Option<&str>,
        auth_mode: VncAuthMode,
        use_tls: bool,
        pinned_fingerprint: Option<&str>,
    ) -> Result<()> {
        self.exchange_protocol_version()?;
        self.negotiate_security(password, username, auth_mode, use_tls, pinned_fingerprint)?;
        self.stream
            .write_all(&[1])
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        let mut init = [0u8; 24];
        self.read_fully(&mut init)?;
        let name_length = crate::protocol::read_u32_be(&init, 20) as usize;
        if name_length > MAX_TEXT_BYTES {
            return Err(LuminaError::Other(format!(
                "server name length {name_length} exceeds limit"
            )));
        }
        let mut name_bytes = vec![0u8; name_length];
        self.read_fully(&mut name_bytes)?;
        let mut payload = init.to_vec();
        payload.extend_from_slice(&name_bytes);
        self.server = parse_server_init(&payload)?;
        tracing::debug!(
            "VNC server {}x{} '{}' format {:?}",
            self.server.width,
            self.server.height,
            self.server.name,
            self.server.pixel_format
        );
        self.framebuffer = Framebuffer::new(
            self.server.width,
            self.server.height,
            self.server.pixel_format.clone(),
        )?;
        self.viewport_w = self.server.width;
        self.viewport_h = self.server.height;
        self.displays = vec![self.whole_desktop(self.server.width, self.server.height)];
        self.set_pixel_format(PixelFormat::RGBA_32)?;
        self.set_encodings(CLIENT_ENCODINGS)?;
        // Extended Clipboard starts when the server announces it (its capabilities arrive as a
        // ServerCutText; see read_server_cut_text). Sending ours unasked is a message servers
        // without it, Apple's Screen Sharing among them, don't understand, and they hang up.
        Ok(())
    }

    fn exchange_protocol_version(&mut self) -> Result<()> {
        let mut server_version = [0u8; 12];
        self.read_fully(&mut server_version)?;
        let version = String::from_utf8_lossy(&server_version);
        if !version.starts_with("RFB ") {
            return Err(LuminaError::Other(format!(
                "invalid RFB version: {version}"
            )));
        }
        self.stream
            .write_all(RFB_VERSION.as_bytes())
            .map_err(|error| LuminaError::Transport(error.to_string()))
    }

    fn negotiate_security(
        &mut self,
        password: Option<&str>,
        username: Option<&str>,
        auth_mode: VncAuthMode,
        use_tls: bool,
        pinned_fingerprint: Option<&str>,
    ) -> Result<()> {
        let mut count_buf = [0u8; 1];
        self.read_fully(&mut count_buf)?;
        let count = count_buf[0] as usize;
        if count == 0 {
            return Err(LuminaError::Other(
                "server rejected all security types".into(),
            ));
        }
        let mut types = vec![0u8; count];
        self.read_fully(&mut types)?;
        let selected = pick_security_type(
            &types,
            auth_mode,
            username,
            password,
            use_tls || pinned_fingerprint.is_some(),
        )?;
        self.stream
            .write_all(&[selected])
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        match selected {
            SECURITY_VENCRYPT => {
                let methods = match (auth_mode, username.is_some(), password.is_some()) {
                    (VncAuthMode::None, _, _) => &[CertificateAuth::None][..],
                    (VncAuthMode::VncPassword, _, _) => &[CertificateAuth::VncPassword],
                    (VncAuthMode::Auto, true, true) => &[
                        CertificateAuth::UsernamePassword,
                        CertificateAuth::VncPassword,
                        CertificateAuth::None,
                    ],
                    (VncAuthMode::Auto, _, true) => {
                        &[CertificateAuth::VncPassword, CertificateAuth::None]
                    }
                    (VncAuthMode::Auto, _, _) => &[CertificateAuth::None],
                    (VncAuthMode::MacosLogin, _, _) => &[],
                };
                let method = negotiate_vencrypt(&mut self.stream, methods)?;
                self.upgrade_stream_to_tls(pinned_fingerprint)?;
                match method {
                    CertificateAuth::None => self.verify_security_result(),
                    CertificateAuth::VncPassword => self.authenticate_vnc_password(password),
                    CertificateAuth::UsernamePassword => {
                        let username = username.unwrap_or_default().as_bytes();
                        let password = password.unwrap_or_default().as_bytes();
                        let user_len = u32::try_from(username.len())
                            .map_err(|_| LuminaError::Config("VNC username is too long".into()))?;
                        let pass_len = u32::try_from(password.len())
                            .map_err(|_| LuminaError::Config("VNC password is too long".into()))?;
                        self.stream.write_all(&user_len.to_be_bytes())?;
                        self.stream.write_all(&pass_len.to_be_bytes())?;
                        self.stream.write_all(username)?;
                        self.stream.write_all(password)?;
                        self.stream.flush()?;
                        self.verify_security_result()
                    }
                }
            }
            SECURITY_NONE => self.verify_security_result(),
            SECURITY_VNC_AUTH => self.authenticate_vnc_password(password),
            SECURITY_ARD => {
                authenticate_ard(
                    &mut self.stream,
                    username.unwrap_or(""),
                    password.unwrap_or(""),
                )?;
                self.verify_security_result()
            }
            other => Err(LuminaError::Other(format!(
                "unsupported security type {other}"
            ))),
        }
    }

    fn authenticate_vnc_password(&mut self, password: Option<&str>) -> Result<()> {
        let mut challenge = [0u8; 16];
        self.read_fully(&mut challenge)?;
        let response = encrypt_challenge(password.unwrap_or_default(), &challenge)?;
        self.stream.write_all(&response)?;
        self.stream.flush()?;
        self.verify_security_result()
    }

    fn upgrade_stream_to_tls(&mut self, pinned_fingerprint: Option<&str>) -> Result<()> {
        let host = self.tls_host.clone();
        let transport = std::mem::replace(
            &mut self.stream,
            VncTransport::Tcp(placeholder_tcp_stream()?),
        );
        self.stream =
            match transport {
                VncTransport::Tcp(stream) => VncTransport::Tls(
                    TlsVncStream::connect_with_fingerprint(&host, stream, pinned_fingerprint)?,
                ),
                #[cfg(feature = "ssh-tunnel")]
                VncTransport::Ssh(tunnel) => VncTransport::Tls(
                    TlsVncStream::connect_with_fingerprint(&host, tunnel, pinned_fingerprint)?,
                ),
                VncTransport::Tls(tls) => {
                    self.stream = VncTransport::Tls(tls);
                    return Ok(());
                }
                #[cfg(feature = "fuzzing")]
                VncTransport::Memory(_) => {
                    return Err(LuminaError::Transport(
                        "TLS is not available on an in-memory stream".into(),
                    ));
                }
            };
        if let VncTransport::Tls(tls) = &self.stream {
            self.peer_fingerprint = tls.peer_fingerprint();
        }
        Ok(())
    }

    fn verify_security_result(&mut self) -> Result<()> {
        let mut result = [0u8; 4];
        self.read_fully(&mut result)?;
        let status = crate::protocol::read_u32_be(&result, 0);
        if status != 0 {
            let reason = self.read_security_reason()?;
            // The server checked the credentials and said no: a sign-in failure, so the
            // viewer asks again rather than retrying the same credentials.
            return Err(LuminaError::Auth(format!(
                "VNC authentication failed: {reason}"
            )));
        }
        Ok(())
    }

    fn read_security_reason(&mut self) -> Result<String> {
        let mut len_buf = [0u8; 4];
        self.read_fully(&mut len_buf)?;
        let length = crate::protocol::read_u32_be(&len_buf, 0) as usize;
        if length == 0 {
            return Ok("unknown".to_string());
        }
        if length > MAX_TEXT_BYTES {
            return Err(LuminaError::Other(format!(
                "security reason length {length} exceeds limit"
            )));
        }
        let mut bytes = vec![0u8; length];
        self.read_fully(&mut bytes)?;
        Ok(String::from_utf8_lossy(&bytes).to_string())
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

fn pick_security_type(
    types: &[u8],
    auth_mode: VncAuthMode,
    username: Option<&str>,
    password: Option<&str>,
    use_tls: bool,
) -> Result<u8> {
    let has_vencrypt = types.contains(&SECURITY_VENCRYPT);
    let has_ard = types.contains(&SECURITY_ARD);
    let has_vnc = types.contains(&SECURITY_VNC_AUTH);
    let has_none = types.contains(&SECURITY_NONE);
    if use_tls {
        return if has_vencrypt {
            Ok(SECURITY_VENCRYPT)
        } else {
            Err(LuminaError::Config(
                "This VNC server does not offer the required TLS security type".into(),
            ))
        };
    }
    match auth_mode {
        VncAuthMode::None if has_none => Ok(SECURITY_NONE),
        VncAuthMode::VncPassword if has_vnc => Ok(SECURITY_VNC_AUTH),
        VncAuthMode::MacosLogin if has_ard => {
            if username.is_none() || password.is_none() {
                return Err(LuminaError::Other(
                    "macOS login requires username and password".into(),
                ));
            }
            Ok(SECURITY_ARD)
        }
        VncAuthMode::Auto => {
            if has_ard && username.is_some() && password.is_some() {
                Ok(SECURITY_ARD)
            } else if has_vnc && password.is_some() {
                Ok(SECURITY_VNC_AUTH)
            } else if has_none {
                Ok(SECURITY_NONE)
            } else if has_vnc {
                Ok(SECURITY_VNC_AUTH)
            } else if has_ard {
                Ok(SECURITY_ARD)
            } else {
                Err(LuminaError::Other(format!(
                    "unsupported security types: {types:?}"
                )))
            }
        }
        _ => Err(LuminaError::Other(format!(
            "unsupported security types: {types:?}"
        ))),
    }
}

fn open_transport(
    endpoint: &VncEndpoint,
    ssh_tunnel: Option<&crate::protocol::SshTunnelOptions>,
) -> Result<VncTransport> {
    if let Some(ssh) = ssh_tunnel {
        #[cfg(feature = "ssh-tunnel")]
        {
            let config = SshTunnelConfig {
                host: ssh.host.clone(),
                port: ssh.port,
                username: ssh.username.clone(),
                password: ssh.password.clone(),
                private_key_path: ssh.private_key_path.clone(),
                host_key_fingerprint: ssh.host_key_fingerprint.clone(),
                remote_host: ssh
                    .remote_host
                    .clone()
                    .unwrap_or_else(|| endpoint.host.clone()),
                remote_port: ssh.remote_port.unwrap_or(endpoint.port),
            };
            let tunnel = SshTunnel::connect(&config)?;
            return Ok(VncTransport::Ssh(tunnel));
        }
        #[cfg(not(feature = "ssh-tunnel"))]
        {
            let _ = ssh;
            return Err(LuminaError::Other("SSH tunnel support not compiled".into()));
        }
    }

    let host = endpoint.host.trim_start_matches('[').trim_end_matches(']');
    let addresses: Vec<_> = (host, endpoint.port).to_socket_addrs()?.take(8).collect();
    let deadline = Instant::now() + Duration::from_secs(10);
    let mut last_error = LuminaError::Transport("VNC host did not resolve to an address".into());
    let mut connected = None;
    for (index, address) in addresses.iter().enumerate() {
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            break;
        }
        let attempt_budget = remaining / (addresses.len() - index) as u32;
        match TcpStream::connect_timeout(address, attempt_budget) {
            Ok(stream) => {
                connected = Some(stream);
                break;
            }
            Err(error) => last_error = LuminaError::Transport(error.to_string()),
        }
    }
    let stream = connected.ok_or(last_error)?;
    stream
        .set_read_timeout(Some(Duration::from_secs(30)))
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    stream
        .set_write_timeout(Some(Duration::from_secs(10)))
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    stream
        .set_nodelay(true)
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    Ok(VncTransport::Tcp(stream))
}

fn placeholder_tcp_stream() -> Result<TcpStream> {
    TcpStream::connect_timeout(
        &"127.0.0.1:9"
            .parse()
            .map_err(|error: std::net::AddrParseError| LuminaError::Transport(error.to_string()))?,
        Duration::from_millis(1),
    )
    .or_else(|_| {
        let listener = std::net::TcpListener::bind("127.0.0.1:0")
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        let addr = listener
            .local_addr()
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        TcpStream::connect_timeout(&addr, Duration::from_millis(100))
            .map_err(|error| LuminaError::Transport(error.to_string()))
    })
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
    use std::net::TcpListener;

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
            tls_host: "test".to_string(),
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

    #[test]
    fn vencrypt_uses_the_selected_auth_after_verifying_the_tls_certificate() {
        use rustls::pki_types::{PrivateKeyDer, PrivatePkcs8KeyDer};
        let _ = rustls::crypto::ring::default_provider().install_default();
        let identity = rcgen::generate_simple_self_signed(vec!["test".into()]).unwrap();
        let pin = crate::tls_stream::cert_fingerprint_hex(identity.cert.der().as_ref());
        let config = rustls::ServerConfig::builder()
            .with_no_client_auth()
            .with_single_cert(
                vec![identity.cert.der().clone()],
                PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(
                    identity.signing_key.serialize_der(),
                )),
            )
            .unwrap();
        let (mut client, mut server_end) = loopback_client(4, 4);
        client
            .read_timeout
            .set(Some(Duration::from_secs(2)))
            .unwrap();
        server_end
            .set_read_timeout(Some(Duration::from_secs(2)))
            .unwrap();
        let challenge = [5; 16];
        let server = std::thread::spawn(move || {
            send(&mut server_end, &[1, SECURITY_VENCRYPT, 0, 2]);
            let mut choice = [0u8; 3];
            server_end.read_exact(&mut choice).unwrap();
            assert_eq!(choice, [SECURITY_VENCRYPT, 0, 2]);
            send(&mut server_end, &[0, 1]);
            send(
                &mut server_end,
                &(CertificateAuth::VncPassword as u32).to_be_bytes(),
            );
            let mut subtype = [0; 4];
            server_end.read_exact(&mut subtype).unwrap();
            assert_eq!(
                u32::from_be_bytes(subtype),
                CertificateAuth::VncPassword as u32
            );
            send(&mut server_end, &[1]);
            let mut tls = rustls::StreamOwned::new(
                rustls::ServerConnection::new(std::sync::Arc::new(config)).unwrap(),
                server_end,
            );
            tls.write_all(&challenge).unwrap();
            tls.flush().unwrap();
            let mut response = [0; 16];
            tls.read_exact(&mut response).unwrap();
            assert_eq!(response, encrypt_challenge("fixture", &challenge).unwrap());
            tls.write_all(&[0; 4]).unwrap();
            tls.flush().unwrap();
        });
        client
            .negotiate_security(
                Some("fixture"),
                None,
                VncAuthMode::VncPassword,
                true,
                Some(&pin),
            )
            .unwrap();
        server.join().unwrap();
    }

    /// Runs security negotiation for macOS login against a loopback server
    /// thread that implements the ARD server side and then sends `result`.
    fn ard_negotiation(result: Vec<u8>) -> (Result<()>, (String, String)) {
        let (mut client, mut server_end) = loopback_client(4, 4);
        let server = std::thread::spawn(move || {
            let ard = crate::auth_ard::tests::TestServer::oakley();
            send(&mut server_end, &[1, SECURITY_ARD]);
            let mut selected = [0u8; 1];
            server_end.read_exact(&mut selected).unwrap();
            assert_eq!(selected[0], SECURITY_ARD);
            send(&mut server_end, &ard.challenge());
            let mut response = vec![0u8; ard.response_len()];
            server_end.read_exact(&mut response).unwrap();
            send(&mut server_end, &result);
            ard.credentials(&response)
        });
        let outcome = client.negotiate_security(
            Some("hunter2"),
            Some("alice"),
            VncAuthMode::MacosLogin,
            false,
            None,
        );
        (outcome, server.join().unwrap())
    }

    #[test]
    fn ard_login_sends_credentials_and_reads_security_result() {
        let (outcome, credentials) = ard_negotiation(vec![0, 0, 0, 0]);
        outcome.unwrap();
        assert_eq!(credentials, ("alice".to_string(), "hunter2".to_string()));
    }

    #[test]
    fn ard_login_failure_reports_server_reason() {
        let mut result = vec![0, 0, 0, 1, 0, 0, 0, 13];
        result.extend_from_slice(b"wrong account");
        let (outcome, credentials) = ard_negotiation(result);
        let error = outcome.unwrap_err();
        assert!(error.to_string().contains("wrong account"), "{error}");
        assert_eq!(credentials, ("alice".to_string(), "hunter2".to_string()));
    }
}
