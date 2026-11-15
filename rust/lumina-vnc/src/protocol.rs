use lumina_core::error::{LuminaError, Result};

pub const RFB_VERSION: &str = "RFB 003.008\n";
pub const SECURITY_NONE: u8 = 1;
pub const SECURITY_VNC_AUTH: u8 = 2;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum VncAuthMode {
    Auto,
    VncPassword,
    MacosLogin,
    None,
}

#[derive(Debug, Clone)]
pub struct SshTunnelOptions {
    pub host: String,
    pub port: u16,
    pub username: String,
    pub password: Option<String>,
    pub private_key_path: Option<String>,
    pub host_key_fingerprint: Option<String>,
    pub remote_host: Option<String>,
    pub remote_port: Option<u16>,
}

#[derive(Debug, Clone)]
pub struct VncConnectOptions {
    pub endpoint: VncEndpoint,
    pub password: Option<String>,
    pub username: Option<String>,
    pub auth_mode: VncAuthMode,
    pub ssh_tunnel: Option<SshTunnelOptions>,
    pub use_tls: bool,
    /// Trust-on-first-use pin: when set, the server certificate's SHA-256
    /// fingerprint must match exactly or the TLS upgrade is refused.
    pub pinned_fingerprint: Option<String>,
}

#[derive(Debug, Clone)]
pub struct VncEndpoint {
    pub host: String,
    pub port: u16,
    pub password: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PixelFormat {
    pub bits_per_pixel: u8,
    pub depth: u8,
    pub big_endian: bool,
    pub true_color: bool,
    pub red_max: u16,
    pub green_max: u16,
    pub blue_max: u16,
    pub red_shift: u8,
    pub green_shift: u8,
    pub blue_shift: u8,
}

impl PixelFormat {
    pub const RGBA_32: Self = Self {
        bits_per_pixel: 32,
        depth: 24,
        big_endian: false,
        true_color: true,
        red_max: 255,
        green_max: 255,
        blue_max: 255,
        red_shift: 16,
        green_shift: 8,
        blue_shift: 0,
    };
}

#[derive(Debug, Clone)]
pub struct ServerInfo {
    pub width: u16,
    pub height: u16,
    pub pixel_format: PixelFormat,
    pub name: String,
}

pub fn parse_vnc_endpoint(raw: &str, default_port: u16) -> Option<VncEndpoint> {
    let mut endpoint = raw.trim();
    if endpoint.is_empty() {
        return None;
    }
    let mut password = None;
    if let Some(stripped) = endpoint
        .strip_prefix("vnc://")
        .or_else(|| endpoint.strip_prefix("VNC://"))
    {
        endpoint = stripped;
    }
    if let Some((pass, rest)) = endpoint.rsplit_once('@')
        && !pass.is_empty()
    {
        password = Some(pass.to_string());
        endpoint = rest;
    }
    if let Some((host, port_str)) = endpoint.rsplit_once(':')
        && !host.is_empty()
    {
        let port = port_str.parse().ok()?;
        return Some(VncEndpoint {
            host: host.to_string(),
            port,
            password,
        });
    }
    Some(VncEndpoint {
        host: endpoint.to_string(),
        port: default_port,
        password,
    })
}

pub fn parse_server_init(payload: &[u8]) -> Result<ServerInfo> {
    if payload.len() < 24 {
        return Err(LuminaError::Other("ServerInit too short".into()));
    }
    let width = read_u16_be(payload, 0);
    let height = read_u16_be(payload, 2);
    let pixel_format = parse_pixel_format(payload, 4)?;
    let name_length = read_u32_be(payload, 20) as usize;
    if payload.len() < 24 + name_length {
        return Err(LuminaError::Other("ServerInit name truncated".into()));
    }
    let name = String::from_utf8_lossy(&payload[24..24 + name_length]).to_string();
    Ok(ServerInfo {
        width,
        height,
        pixel_format,
        name,
    })
}

pub fn parse_pixel_format(bytes: &[u8], offset: usize) -> Result<PixelFormat> {
    if bytes.len() < offset + 16 {
        return Err(LuminaError::Other("Pixel format too short".into()));
    }
    Ok(PixelFormat {
        bits_per_pixel: bytes[offset],
        depth: bytes[offset + 1],
        big_endian: bytes[offset + 2] != 0,
        true_color: bytes[offset + 3] != 0,
        red_max: read_u16_be(bytes, offset + 4),
        green_max: read_u16_be(bytes, offset + 6),
        blue_max: read_u16_be(bytes, offset + 8),
        red_shift: bytes[offset + 10],
        green_shift: bytes[offset + 11],
        blue_shift: bytes[offset + 12],
    })
}

pub fn encode_client_cut_text(text: &str) -> Vec<u8> {
    let bytes = text.as_bytes();
    let mut msg = vec![0u8; 8 + bytes.len()];
    msg[0] = 6;
    write_u32_be(&mut msg[4..8], bytes.len() as u32);
    msg[8..].copy_from_slice(bytes);
    msg
}

pub fn decode_cut_text(bytes: &[u8]) -> String {
    if bytes.is_empty() {
        return String::new();
    }
    let trimmed = if bytes.last() == Some(&0) {
        &bytes[..bytes.len() - 1]
    } else {
        bytes
    };
    String::from_utf8_lossy(trimmed).to_string()
}

pub fn read_u8(bytes: &[u8], offset: usize) -> u8 {
    bytes[offset]
}

pub fn read_u16_be(bytes: &[u8], offset: usize) -> u16 {
    u16::from_be_bytes([bytes[offset], bytes[offset + 1]])
}

pub fn read_u32_be(bytes: &[u8], offset: usize) -> u32 {
    u32::from_be_bytes([
        bytes[offset],
        bytes[offset + 1],
        bytes[offset + 2],
        bytes[offset + 3],
    ])
}

pub fn write_u16_be(out: &mut [u8], value: u16) {
    out.copy_from_slice(&value.to_be_bytes());
}

pub fn write_u32_be(out: &mut [u8], value: u32) {
    out.copy_from_slice(&value.to_be_bytes());
}
