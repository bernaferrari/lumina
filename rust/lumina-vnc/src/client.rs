use std::io::{Read, Write};
use std::net::{SocketAddr, TcpStream};
use std::time::Duration;

use lumina_core::error::{LuminaError, Result};

use crate::auth::encrypt_challenge;
use crate::protocol::{
    decode_cut_text, encode_client_cut_text, parse_server_init, parse_vnc_endpoint,
    write_u16_be, write_u32_be, PixelFormat, RFB_VERSION, SECURITY_NONE, SECURITY_VNC_AUTH, ServerInfo,
    VncEndpoint,
};

pub const DEFAULT_PORT: u16 = 5900;

pub struct VncClient {
    stream: TcpStream,
    server: ServerInfo,
    pixel_format: PixelFormat,
    framebuffer: Vec<u8>,
}

impl VncClient {
    pub fn connect(raw_endpoint: &str, password: Option<&str>) -> Result<Self> {
        let endpoint = parse_vnc_endpoint(raw_endpoint, DEFAULT_PORT)
            .ok_or_else(|| LuminaError::Other("invalid VNC endpoint".into()))?;
        Self::connect_endpoint(&endpoint, password)
    }

    pub fn connect_endpoint(endpoint: &VncEndpoint, password: Option<&str>) -> Result<Self> {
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
        let mut client = Self {
            stream,
            server: ServerInfo {
                width: 0,
                height: 0,
                pixel_format: PixelFormat::RGBA_32,
                name: String::new(),
            },
            pixel_format: PixelFormat::RGBA_32,
            framebuffer: Vec::new(),
        };
        client.handshake(password.or(endpoint.password.as_deref()))?;
        Ok(client)
    }

    pub fn width(&self) -> u16 {
        self.server.width
    }

    pub fn height(&self) -> u16 {
        self.server.height
    }

    pub fn desktop_name(&self) -> &str {
        &self.server.name
    }

    pub fn send_client_cut_text(&mut self, text: &str) -> Result<()> {
        self.stream
            .write_all(&encode_client_cut_text(text))
            .map_err(|error| LuminaError::Transport(error.to_string()))
    }

    pub fn send_pointer_event(&mut self, x: u16, y: u16, button_mask: u8) -> Result<()> {
        let mut msg = [0u8; 6];
        msg[0] = 5;
        msg[1] = button_mask;
        write_u16_be(&mut msg[2..4], x.min(self.server.width));
        write_u16_be(&mut msg[4..6], y.min(self.server.height));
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
        write_u16_be(&mut msg[6..8], self.server.width);
        write_u16_be(&mut msg[8..10], self.server.height);
        self.stream
            .write_all(&msg)
            .map_err(|error| LuminaError::Transport(error.to_string()))
    }

    pub fn read_server_message(
        &mut self,
        on_frame: &mut dyn FnMut(&[u8], u16, u16),
        on_clipboard: &mut dyn FnMut(&str),
    ) -> Result<()> {
        let mut header = [0u8; 1];
        self.read_fully(&mut header)?;
        match header[0] {
            0 => self.handle_framebuffer_update(on_frame)?,
            1 => self.skip_color_map_entries()?,
            2 => {}
            3 => {
                if let Some(text) = self.read_server_cut_text()? {
                    on_clipboard(&text);
                }
            }
            other => return Err(LuminaError::Other(format!("unknown RFB message {other}"))),
        }
        Ok(())
    }

    pub fn copy_framebuffer_rgba(&self) -> Vec<u8> {
        let width = self.server.width as usize;
        let height = self.server.height as usize;
        let mut rgba = vec![0u8; width * height * 4];
        let bpp = self.pixel_format.bits_per_pixel as usize;
        let stride = width * bpp;
        for y in 0..height {
            for x in 0..width {
                let offset = y * stride + x * bpp;
                let pixel = read_pixel(&self.framebuffer, offset, &self.pixel_format);
                let out = (y * width + x) * 4;
                rgba[out] = pixel[0];
                rgba[out + 1] = pixel[1];
                rgba[out + 2] = pixel[2];
                rgba[out + 3] = 255;
            }
        }
        rgba
    }

    fn handshake(&mut self, password: Option<&str>) -> Result<()> {
        let mut server_version = [0u8; 12];
        self.read_fully(&mut server_version)?;
        let version = String::from_utf8_lossy(&server_version);
        if !version.starts_with("RFB ") {
            return Err(LuminaError::Other(format!("invalid RFB version: {version}")));
        }
        self.stream
            .write_all(RFB_VERSION.as_bytes())
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        self.negotiate_security(password)?;
        self.stream
            .write_all(&[1])
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        let mut init = [0u8; 24];
        self.read_fully(&mut init)?;
        let name_length = crate::protocol::read_u32_be(&init, 20) as usize;
        let mut name_bytes = vec![0u8; name_length];
        self.read_fully(&mut name_bytes)?;
        let mut payload = init.to_vec();
        payload.extend_from_slice(&name_bytes);
        self.server = parse_server_init(&payload)?;
        self.pixel_format = self.server.pixel_format.clone();
        let bpp = self.pixel_format.bits_per_pixel as usize;
        self.framebuffer = vec![0u8; self.server.width as usize * self.server.height as usize * bpp];
        self.set_pixel_format(PixelFormat::RGBA_32)?;
        self.set_encodings(&[0])?;
        Ok(())
    }

    fn negotiate_security(&mut self, password: Option<&str>) -> Result<()> {
        let mut count_buf = [0u8; 1];
        self.read_fully(&mut count_buf)?;
        let count = count_buf[0] as usize;
        if count == 0 {
            return Err(LuminaError::Other("server rejected all security types".into()));
        }
        let mut types = vec![0u8; count];
        self.read_fully(&mut types)?;
        let selected = if types.contains(&SECURITY_NONE) {
            SECURITY_NONE
        } else if types.contains(&SECURITY_VNC_AUTH) {
            SECURITY_VNC_AUTH
        } else {
            return Err(LuminaError::Other(format!(
                "unsupported security types: {types:?}"
            )));
        };
        self.stream
            .write_all(&[selected])
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        match selected {
            SECURITY_NONE => self.verify_security_result(),
            SECURITY_VNC_AUTH => {
                let mut challenge = [0u8; 16];
                self.read_fully(&mut challenge)?;
                let response = encrypt_challenge(password.unwrap_or(""), &challenge)?;
                self.stream
                    .write_all(&response)
                    .map_err(|error| LuminaError::Transport(error.to_string()))?;
                self.verify_security_result()
            }
            _ => unreachable!(),
        }
    }

    fn verify_security_result(&mut self) -> Result<()> {
        let mut result = [0u8; 4];
        self.read_fully(&mut result)?;
        let status = crate::protocol::read_u32_be(&result, 0);
        if status != 0 {
            let reason = self.read_security_reason()?;
            return Err(LuminaError::Other(format!(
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
        self.pixel_format = format;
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

    fn handle_framebuffer_update(&mut self, on_frame: &mut dyn FnMut(&[u8], u16, u16)) -> Result<()> {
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
            let encoding = crate::protocol::read_u32_be(&rect, 8);
            if encoding != 0 {
                return Err(LuminaError::Other(format!(
                    "unsupported VNC encoding {encoding}"
                )));
            }
            let bytes = w as usize * h as usize * self.pixel_format.bits_per_pixel as usize;
            let mut raw = vec![0u8; bytes];
            self.read_fully(&mut raw)?;
            self.blit_raw(x, y, w, h, &raw);
            on_frame(&self.framebuffer, self.server.width, self.server.height);
        }
        Ok(())
    }

    fn blit_raw(&mut self, x: u16, y: u16, w: u16, h: u16, raw: &[u8]) {
        let bpp = self.pixel_format.bits_per_pixel as usize;
        let stride = self.server.width as usize * bpp;
        for row in 0..h as usize {
            let src = row * w as usize * bpp;
            let dst = (y as usize + row) * stride + x as usize * bpp;
            let len = w as usize * bpp;
            self.framebuffer[dst..dst + len].copy_from_slice(&raw[src..src + len]);
        }
    }

    fn skip_color_map_entries(&mut self) -> Result<()> {
        let mut header = [0u8; 5];
        self.read_fully(&mut header)?;
        let count = crate::protocol::read_u16_be(&header, 3) as usize;
        let mut bytes = vec![0u8; count * 6];
        self.read_fully(&mut bytes)?;
        Ok(())
    }

    fn read_server_cut_text(&mut self) -> Result<Option<String>> {
        let mut header = [0u8; 7];
        self.read_fully(&mut header)?;
        let length = crate::protocol::read_u32_be(&header, 3) as usize;
        if length == 0 {
            return Ok(None);
        }
        let mut bytes = vec![0u8; length];
        self.read_fully(&mut bytes)?;
        Ok(Some(decode_cut_text(&bytes)))
    }

    fn read_fully(&mut self, buffer: &mut [u8]) -> Result<()> {
        self.stream
            .read_exact(buffer)
            .map_err(|error| LuminaError::Transport(error.to_string()))
    }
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

fn read_pixel(data: &[u8], offset: usize, format: &PixelFormat) -> [u8; 3] {
    let value = match format.bits_per_pixel {
        32 => {
            if format.big_endian {
                crate::protocol::read_u32_be(data, offset)
            } else {
                u32::from_le_bytes([
                    data[offset],
                    data[offset + 1],
                    data[offset + 2],
                    data[offset + 3],
                ])
            }
        }
        16 => crate::protocol::read_u16_be(data, offset) as u32,
        8 => data[offset] as u32,
        _ => 0,
    };
    let r = scale_channel((value >> format.red_shift) & format.red_max as u32, format.red_max);
    let g = scale_channel(
        (value >> format.green_shift) & format.green_max as u32,
        format.green_max,
    );
    let b = scale_channel(
        (value >> format.blue_shift) & format.blue_max as u32,
        format.blue_max,
    );
    [r, g, b]
}

fn scale_channel(value: u32, max: u16) -> u8 {
    if max == 0 {
        0
    } else {
        ((value * 255) / max as u32).min(255) as u8
    }
}