use std::io::{Read, Write};
use std::net::{SocketAddr, TcpStream};
use std::time::Duration;

use lumina_core::error::{LuminaError, Result};

use crate::auth::encrypt_challenge;
use crate::auth_ard::{authenticate_ard, SECURITY_ARD};
use crate::encodings::{
    decode_hextile, decode_rre, decode_tight, decode_zrle, read_pixel, Framebuffer,
    CLIENT_ENCODINGS, ENCODING_COPY_RECT, ENCODING_HEXTILE, ENCODING_RAW, ENCODING_RRE,
    ENCODING_TIGHT, ENCODING_ZRLE, PSEUDO_CURSOR, PSEUDO_DESKTOP_SIZE,
    PSEUDO_EXTENDED_DESKTOP_SIZE,
};
use crate::extended_clipboard::{
    self, encode_image_provide, encode_text_provide, ExtendedClipboardData,
};
use crate::protocol::{
    decode_cut_text, encode_client_cut_text, parse_server_init, parse_vnc_endpoint, write_u16_be,
    write_u32_be, PixelFormat, ServerInfo, VncAuthMode, VncConnectOptions, VncEndpoint,
    RFB_VERSION, SECURITY_NONE, SECURITY_VNC_AUTH,
};
use crate::tls_stream::TlsVncStream;
use crate::vencrypt::{negotiate_vencrypt, SECURITY_VENCRYPT};

#[cfg(feature = "ssh-tunnel")]
use crate::tunnel::{SshTunnel, SshTunnelConfig};

pub const DEFAULT_PORT: u16 = 5900;

#[derive(Debug, Clone)]
pub struct VncDisplay {
    pub id: u32,
    pub x: u16,
    pub y: u16,
    pub width: u16,
    pub height: u16,
    pub name: String,
    pub primary: bool,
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
    selected_display: usize,
    viewport_x: u16,
    viewport_y: u16,
    viewport_w: u16,
    viewport_h: u16,
    cursor: Option<CursorState>,
    extended_clipboard_enabled: bool,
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
            selected_display: 0,
            viewport_x: 0,
            viewport_y: 0,
            viewport_w: 0,
            viewport_h: 0,
            cursor: None,
            extended_clipboard_enabled: false,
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

    pub fn select_display(&mut self, index: usize) -> Result<()> {
        let display = self
            .displays
            .get(index)
            .ok_or_else(|| LuminaError::Other(format!("invalid display index {index}")))?;
        self.selected_display = index;
        self.viewport_x = display.x;
        self.viewport_y = display.y;
        self.viewport_w = display.width;
        self.viewport_h = display.height;
        self.request_framebuffer_update(false)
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
        let mut msg = [0u8; 6];
        msg[0] = 5;
        msg[1] = button_mask;
        write_u16_be(
            &mut msg[2..4],
            x.saturating_add(self.viewport_x).min(self.server.width),
        );
        write_u16_be(
            &mut msg[4..6],
            y.saturating_add(self.viewport_y).min(self.server.height),
        );
        self.stream
            .write_all(&msg)
            .map_err(|error| LuminaError::Transport(error.to_string()))
    }

    pub fn send_key_event(&mut self, key_sym: u32, pressed: bool) -> Result<()> {
        let mut msg = [0u8; 8];
        msg[0] = 4;
        msg[1] = u8::from(pressed);
        write_u32_be(&mut msg[4..8], key_sym);
        self.stream
            .write_all(&msg)
            .map_err(|error| LuminaError::Transport(error.to_string()))
    }

    pub fn request_framebuffer_update(&mut self, incremental: bool) -> Result<()> {
        let mut msg = [0u8; 10];
        msg[0] = 3;
        msg[1] = u8::from(incremental);
        write_u16_be(&mut msg[2..4], self.viewport_x);
        write_u16_be(&mut msg[4..6], self.viewport_y);
        write_u16_be(&mut msg[6..8], self.viewport_w);
        write_u16_be(&mut msg[8..10], self.viewport_h);
        self.stream
            .write_all(&msg)
            .map_err(|error| LuminaError::Transport(error.to_string()))
    }

    pub fn read_server_message(
        &mut self,
        on_frame: &mut dyn FnMut(&[u8], u16, u16),
        on_clipboard: &mut dyn FnMut(ExtendedClipboardData),
    ) -> Result<()> {
        let mut header = [0u8; 1];
        self.read_fully(&mut header)?;
        match header[0] {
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
        if self.negotiate_security(password, username, auth_mode, use_tls, pinned_fingerprint)? {
            self.exchange_protocol_version()?;
            self.negotiate_security(password, username, auth_mode, false, None)?;
        }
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
        self.framebuffer = Framebuffer::new(
            self.server.width,
            self.server.height,
            self.server.pixel_format.clone(),
        )?;
        self.viewport_w = self.server.width;
        self.viewport_h = self.server.height;
        self.displays = vec![VncDisplay {
            id: 0,
            x: 0,
            y: 0,
            width: self.server.width,
            height: self.server.height,
            name: self.server.name.clone(),
            primary: true,
        }];
        self.set_pixel_format(PixelFormat::RGBA_32)?;
        self.set_encodings(CLIENT_ENCODINGS)?;
        self.extended_clipboard_enabled = true;
        self.stream
            .write_all(&extended_clipboard::client_capabilities_message())
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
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

    /// Returns true when VeNCrypt upgraded the stream and handshake must restart.
    fn negotiate_security(
        &mut self,
        password: Option<&str>,
        username: Option<&str>,
        auth_mode: VncAuthMode,
        use_tls: bool,
        pinned_fingerprint: Option<&str>,
    ) -> Result<bool> {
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
        let selected = pick_security_type(&types, auth_mode, username, password, use_tls)?;
        self.stream
            .write_all(&[selected])
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        match selected {
            SECURITY_VENCRYPT => {
                negotiate_vencrypt(&mut self.stream)?;
                self.upgrade_stream_to_tls(pinned_fingerprint)?;
                Ok(true)
            }
            SECURITY_NONE => {
                self.verify_security_result()?;
                Ok(false)
            }
            SECURITY_VNC_AUTH => {
                let mut challenge = [0u8; 16];
                self.read_fully(&mut challenge)?;
                let response = encrypt_challenge(password.unwrap_or(""), &challenge)?;
                self.stream
                    .write_all(&response)
                    .map_err(|error| LuminaError::Transport(error.to_string()))?;
                self.verify_security_result()?;
                Ok(false)
            }
            SECURITY_ARD => {
                authenticate_ard(
                    &mut self.stream,
                    username.unwrap_or(""),
                    password.unwrap_or(""),
                )?;
                self.verify_security_result()?;
                Ok(false)
            }
            other => Err(LuminaError::Other(format!(
                "unsupported security type {other}"
            ))),
        }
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
                    ))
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
        for _ in 0..rect_count {
            let mut rect = [0u8; 12];
            self.read_fully(&mut rect)?;
            let x = crate::protocol::read_u16_be(&rect, 0);
            let y = crate::protocol::read_u16_be(&rect, 2);
            let w = crate::protocol::read_u16_be(&rect, 4);
            let h = crate::protocol::read_u16_be(&rect, 6);
            let encoding = crate::protocol::read_u32_be(&rect, 8) as i32;
            self.decode_rectangle(x, y, w, h, encoding)?;
            on_frame(&self.framebuffer.data, self.viewport_w, self.viewport_h);
        }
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
                decode_tight(&mut self.framebuffer, x, y, w, h, &mut self.stream)?;
            }
            PSEUDO_DESKTOP_SIZE => {
                self.server.width = w;
                self.server.height = h;
                self.framebuffer.resize(w, h)?;
                if self.displays.len() == 1 {
                    self.displays[0].width = w;
                    self.displays[0].height = h;
                }
                self.viewport_w = self.viewport_w.min(w);
                self.viewport_h = self.viewport_h.min(h);
            }
            PSEUDO_EXTENDED_DESKTOP_SIZE => {
                self.decode_extended_desktop_size(w, h)?;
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

    fn decode_extended_desktop_size(&mut self, _w: u16, _h: u16) -> Result<()> {
        let mut header = [0u8; 4];
        self.read_fully(&mut header)?;
        let number_of_screens = crate::protocol::read_u8(&header, 0) as usize;
        self.displays.clear();
        for index in 0..number_of_screens {
            let mut screen = [0u8; 16];
            self.read_fully(&mut screen)?;
            let id = crate::protocol::read_u32_be(&screen, 0);
            let sx = crate::protocol::read_u16_be(&screen, 4);
            let sy = crate::protocol::read_u16_be(&screen, 6);
            let sw = crate::protocol::read_u16_be(&screen, 8);
            let sh = crate::protocol::read_u16_be(&screen, 10);
            let flags = crate::protocol::read_u32_be(&screen, 12);
            let mut name_len_buf = [0u8; 4];
            self.read_fully(&mut name_len_buf)?;
            let name_len = crate::protocol::read_u32_be(&name_len_buf, 0) as usize;
            if name_len > MAX_TEXT_BYTES {
                return Err(LuminaError::Other(format!(
                    "screen name length {name_len} exceeds limit"
                )));
            }
            let mut name_bytes = vec![0u8; name_len];
            if name_len > 0 {
                self.read_fully(&mut name_bytes)?;
            }
            let name = String::from_utf8_lossy(&name_bytes).to_string();
            self.displays.push(VncDisplay {
                id,
                x: sx,
                y: sy,
                width: sw,
                height: sh,
                name: if name.is_empty() {
                    format!("Display {}", index + 1)
                } else {
                    name
                },
                primary: flags & 1 != 0,
            });
        }
        if self.displays.is_empty() {
            self.displays.push(VncDisplay {
                id: 0,
                x: 0,
                y: 0,
                width: self.server.width,
                height: self.server.height,
                name: self.server.name.clone(),
                primary: true,
            });
        }

        // Grow the framebuffer to the union of all screens so rectangles on
        // any display stay in bounds (spec-friendlier than rejecting).
        let union_w = self
            .displays
            .iter()
            .map(|display| display.x as u32 + display.width as u32)
            .max()
            .unwrap_or(0);
        let union_h = self
            .displays
            .iter()
            .map(|display| display.y as u32 + display.height as u32)
            .max()
            .unwrap_or(0);
        if union_w > 0 && union_h > 0 {
            self.server.width = union_w.min(u16::MAX as u32) as u16;
            self.server.height = union_h.min(u16::MAX as u32) as u16;
            self.framebuffer
                .resize(self.server.width, self.server.height)?;
            self.viewport_w = self.viewport_w.min(self.server.width);
            self.viewport_h = self.viewport_h.min(self.server.height);
        }
        if let Some(primary) = self.displays.iter().position(|display| display.primary) {
            self.select_display(primary)?;
        }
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
            self.cursor = None;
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
                let mask_bit = (mask[row * mask_stride + col / 8] >> (col % 8)) & 1;
                let offset = row * w as usize * bpp + col * bpp;
                let rgb = read_pixel(&pixels, offset, format);
                let out = (row * w as usize + col) * 4;
                rgba[out] = rgb[0];
                rgba[out + 1] = rgb[1];
                rgba[out + 2] = rgb[2];
                rgba[out + 3] = if mask_bit != 0 { 255 } else { 0 };
            }
        }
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
        self.stream
            .read_exact(buffer)
            .map_err(|error| LuminaError::Transport(error.to_string()))
    }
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
    if use_tls && has_vencrypt {
        return Ok(SECURITY_VENCRYPT);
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

    let addr: SocketAddr = format!("{}:{}", endpoint.host, endpoint.port)
        .parse::<SocketAddr>()
        .map_err(|error: std::net::AddrParseError| LuminaError::Transport(error.to_string()))?;
    let stream = TcpStream::connect_timeout(&addr, Duration::from_secs(10))
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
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
            selected_display: 0,
            viewport_x: 0,
            viewport_y: 0,
            viewport_w: width,
            viewport_h: height,
            cursor: None,
            extended_clipboard_enabled: false,
            peer_fingerprint: None,
        };
        (client, server_end)
    }

    fn send(server_end: &mut TcpStream, bytes: &[u8]) {
        server_end.write_all(bytes).unwrap();
        server_end.flush().unwrap();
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

    /// Runs security negotiation for macOS login against a loopback server
    /// thread that implements the ARD server side and then sends `result`.
    fn ard_negotiation(result: Vec<u8>) -> (Result<bool>, (String, String)) {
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
        assert!(!outcome.unwrap(), "no TLS upgrade");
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
