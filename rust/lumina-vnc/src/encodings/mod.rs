use std::io::Read;

use flate2::Decompress;
use flate2::read::ZlibDecoder;
use lumina_core::error::{LuminaError, Result};

mod tight;
mod zrle;

pub use tight::decode_tight;
pub use zrle::decode_zrle;

#[cfg(test)]
mod tests;
use crate::protocol::{PixelFormat, read_u16_be, read_u32_be};

pub const ENCODING_RAW: i32 = 0;
pub const ENCODING_COPY_RECT: i32 = 1;
pub const ENCODING_RRE: i32 = 2;
pub const ENCODING_HEXTILE: i32 = 5;
pub const ENCODING_TIGHT: i32 = 7;
pub const ENCODING_ZRLE: i32 = 16;

pub const PSEUDO_DESKTOP_SIZE: i32 = -223;
pub const PSEUDO_LAST_RECT: i32 = -224;
pub const PSEUDO_CURSOR: i32 = -239;
pub const PSEUDO_EXTENDED_DESKTOP_SIZE: i32 = -308;

/// Preferred client encodings (best first). Pseudo-encodings are negative.
pub const CLIENT_ENCODINGS: &[i32] = &[
    crate::extended_clipboard::PSEUDO_EXTENDED_CLIPBOARD,
    PSEUDO_EXTENDED_DESKTOP_SIZE,
    PSEUDO_DESKTOP_SIZE,
    PSEUDO_LAST_RECT,
    PSEUDO_CURSOR,
    ENCODING_ZRLE,
    ENCODING_TIGHT,
    ENCODING_HEXTILE,
    ENCODING_RRE,
    ENCODING_COPY_RECT,
    ENCODING_RAW,
];

#[derive(Debug)]
pub struct Framebuffer {
    pub width: u16,
    pub height: u16,
    pub pixel_format: PixelFormat,
    pub data: Vec<u8>,
    zrle: Decompress,
    tight: [Decompress; 4],
}

impl Framebuffer {
    pub fn new(width: u16, height: u16, pixel_format: PixelFormat) -> Result<Self> {
        let data = vec![0u8; checked_allocation_bytes(width, height, &pixel_format)?];
        Ok(Self {
            width,
            height,
            pixel_format,
            data,
            zrle: Decompress::new(true),
            tight: std::array::from_fn(|_| Decompress::new(true)),
        })
    }

    pub fn resize(&mut self, width: u16, height: u16) -> Result<()> {
        let bytes = checked_allocation_bytes(width, height, &self.pixel_format)?;
        self.width = width;
        self.height = height;
        self.data.resize(bytes, 0);
        Ok(())
    }

    /// Reallocates the backing store for a new pixel format (the layout of
    /// every stored pixel changes with `bits_per_pixel`).
    pub fn set_pixel_format(&mut self, pixel_format: PixelFormat) -> Result<()> {
        let bytes = checked_allocation_bytes(self.width, self.height, &pixel_format)?;
        self.pixel_format = pixel_format;
        self.data.resize(bytes, 0);
        Ok(())
    }

    /// Bytes per pixel; every supported format is 8, 16 or 32 bits wide.
    pub fn bpp(&self) -> usize {
        (self.pixel_format.bits_per_pixel / 8) as usize
    }

    pub fn stride(&self) -> usize {
        self.width as usize * self.bpp()
    }

    pub fn blit_raw(&mut self, x: u16, y: u16, w: u16, h: u16, raw: &[u8]) {
        let bpp = self.bpp();
        let stride = self.stride();
        for row in 0..h as usize {
            let src = row * w as usize * bpp;
            let dst = (y as usize + row) * stride + x as usize * bpp;
            let len = w as usize * bpp;
            if dst + len <= self.data.len() && src + len <= raw.len() {
                self.data[dst..dst + len].copy_from_slice(&raw[src..src + len]);
            }
        }
    }

    pub fn copy_rect(&mut self, src_x: u16, src_y: u16, dst_x: u16, dst_y: u16, w: u16, h: u16) {
        let bpp = self.bpp();
        let stride = self.stride();
        let height = usize::from(h);
        for step in 0..height {
            let row = if dst_y > src_y {
                height - 1 - step
            } else {
                step
            };
            let src = (src_y as usize + row) * stride + src_x as usize * bpp;
            let dst = (dst_y as usize + row) * stride + dst_x as usize * bpp;
            let len = w as usize * bpp;
            if src + len <= self.data.len() && dst + len <= self.data.len() && src != dst {
                self.data.copy_within(src..src + len, dst);
            }
        }
    }
}

/// Upper bound for framebuffer allocations driven by server geometry, so a
/// hostile ServerInit or desktop-size message cannot trigger huge allocations.
const MAX_FRAMEBUFFER_BYTES: usize = 256 * 1024 * 1024;

/// Validated byte length of a `width x height` framebuffer in `format`.
fn checked_allocation_bytes(width: u16, height: u16, format: &PixelFormat) -> Result<usize> {
    match format.bits_per_pixel {
        8 | 16 | 32 => {}
        other => {
            return Err(LuminaError::Other(format!(
                "unsupported bits per pixel {other}"
            )));
        }
    }
    let bytes = usize::from(width)
        .checked_mul(usize::from(height))
        .and_then(|pixels| pixels.checked_mul(format.bits_per_pixel as usize / 8))
        .ok_or_else(|| LuminaError::Other("framebuffer size overflow".into()))?;
    if bytes > MAX_FRAMEBUFFER_BYTES {
        return Err(LuminaError::Other(format!(
            "framebuffer {width}x{height} exceeds {MAX_FRAMEBUFFER_BYTES} bytes"
        )));
    }
    Ok(bytes)
}

fn validate_rectangle(framebuffer: &Framebuffer, x: u16, y: u16, w: u16, h: u16) -> Result<()> {
    if u32::from(x) + u32::from(w) > u32::from(framebuffer.width)
        || u32::from(y) + u32::from(h) > u32::from(framebuffer.height)
    {
        return Err(LuminaError::Other(format!(
            "rectangle {x},{y} {w}x{h} is outside framebuffer"
        )));
    }
    Ok(())
}

pub fn decode_rre(
    framebuffer: &mut Framebuffer,
    x: u16,
    y: u16,
    w: u16,
    h: u16,
    data: &[u8],
    mut offset: usize,
) -> Result<usize> {
    let bpp = framebuffer.bpp();
    if data.len() < offset + 4 + bpp {
        return Err(LuminaError::Other("RRE header too short".into()));
    }
    let subrect_count = read_u32_be(data, offset) as usize;
    offset += 4;
    let bg = &data[offset..offset + bpp];
    offset += bpp;
    framebuffer.blit_raw(x, y, w, h, &expand_pixel(bg, w, h, bpp));
    for _ in 0..subrect_count {
        if data.len() < offset + bpp + 8 {
            return Err(LuminaError::Other("RRE subrect truncated".into()));
        }
        let fg = &data[offset..offset + bpp];
        offset += bpp;
        let sx = read_u16_be(data, offset);
        let sy = read_u16_be(data, offset + 2);
        let sw = read_u16_be(data, offset + 4);
        let sh = read_u16_be(data, offset + 6);
        offset += 8;
        let sub_x = x as u32 + sx as u32;
        let sub_y = y as u32 + sy as u32;
        if sub_x + sw as u32 > framebuffer.width as u32
            || sub_y + sh as u32 > framebuffer.height as u32
        {
            // Subrect outside the framebuffer: skip rather than overflow the
            // u16 rectangle arithmetic or panic.
            continue;
        }
        framebuffer.blit_raw(
            sub_x as u16,
            sub_y as u16,
            sw,
            sh,
            &expand_pixel(fg, sw, sh, bpp),
        );
    }
    Ok(offset)
}

fn expand_pixel(pixel: &[u8], w: u16, h: u16, bpp: usize) -> Vec<u8> {
    let count = w as usize * h as usize;
    let mut out = Vec::with_capacity(count * bpp);
    for _ in 0..count {
        out.extend_from_slice(pixel);
    }
    out
}

pub fn decode_hextile(
    framebuffer: &mut Framebuffer,
    x: u16,
    y: u16,
    w: u16,
    h: u16,
    data: &[u8],
    mut offset: usize,
) -> Result<usize> {
    const TILE: u16 = 16;
    let bpp = framebuffer.bpp();
    let mut background = vec![0u8; bpp];
    let mut foreground = vec![0u8; bpp];

    let mut ty = y;
    while ty < y + h {
        let th = TILE.min(y + h - ty);
        let mut tx = x;
        while tx < x + w {
            let tw = TILE.min(x + w - tx);
            if data.len() <= offset {
                return Err(LuminaError::Other("Hextile truncated".into()));
            }
            let mask = data[offset];
            offset += 1;

            if mask & 0x01 != 0 {
                if data.len() < offset + tw as usize * th as usize * bpp {
                    return Err(LuminaError::Other("Hextile raw tile truncated".into()));
                }
                let bytes = tw as usize * th as usize * bpp;
                framebuffer.blit_raw(tx, ty, tw, th, &data[offset..offset + bytes]);
                offset += bytes;
            } else {
                if mask & 0x02 != 0 {
                    if data.len() < offset + bpp {
                        return Err(LuminaError::Other("Hextile background truncated".into()));
                    }
                    background.copy_from_slice(&data[offset..offset + bpp]);
                    offset += bpp;
                }
                if mask & 0x04 != 0 {
                    if data.len() < offset + bpp {
                        return Err(LuminaError::Other("Hextile foreground truncated".into()));
                    }
                    foreground.copy_from_slice(&data[offset..offset + bpp]);
                    offset += bpp;
                }
                framebuffer.blit_raw(tx, ty, tw, th, &expand_pixel(&background, tw, th, bpp));

                if mask & 0x08 != 0 {
                    if data.len() < offset + 1 {
                        return Err(LuminaError::Other("Hextile subrect count truncated".into()));
                    }
                    let subrect_count = data[offset] as usize;
                    offset += 1;
                    for _ in 0..subrect_count {
                        let color = if mask & 0x10 != 0 {
                            if data.len() < offset + bpp {
                                return Err(LuminaError::Other(
                                    "Hextile subrect color truncated".into(),
                                ));
                            }
                            let c = data[offset..offset + bpp].to_vec();
                            offset += bpp;
                            c
                        } else {
                            foreground.clone()
                        };
                        if data.len() < offset + 2 {
                            return Err(LuminaError::Other("Hextile subrect xy truncated".into()));
                        }
                        let sx = (data[offset] >> 4) as u16;
                        let sy = (data[offset] & 0x0f) as u16;
                        offset += 1;
                        if data.len() < offset + 1 {
                            return Err(LuminaError::Other("Hextile subrect wh truncated".into()));
                        }
                        let sw = ((data[offset] >> 4) + 1) as u16;
                        let sh = ((data[offset] & 0x0f) + 1) as u16;
                        offset += 1;
                        let sub_x = tx as u32 + sx as u32;
                        let sub_y = ty as u32 + sy as u32;
                        if sub_x + sw as u32 > framebuffer.width as u32
                            || sub_y + sh as u32 > framebuffer.height as u32
                        {
                            continue;
                        }
                        framebuffer.blit_raw(
                            sub_x as u16,
                            sub_y as u16,
                            sw,
                            sh,
                            &expand_pixel(&color, sw, sh, bpp),
                        );
                    }
                }
            }
            tx += tw;
        }
        ty += th;
    }
    Ok(offset)
}

pub(crate) fn capped_inflate(compressed: &[u8], cap: usize, what: &str) -> Result<Vec<u8>> {
    let mut decoder = ZlibDecoder::new(compressed).take(cap as u64 + 1);
    let mut inflated = Vec::new();
    decoder
        .read_to_end(&mut inflated)
        .map_err(|error| LuminaError::Other(format!("{what} inflate failed: {error}")))?;
    if inflated.len() > cap {
        return Err(LuminaError::Other(format!(
            "{what} inflate exceeded {cap} bytes"
        )));
    }
    Ok(inflated)
}

/// Decodes PIXEL bytes at `offset` into scaled RGB; out-of-bounds reads yield
/// black instead of panicking.
pub(crate) fn read_pixel(data: &[u8], offset: usize, format: &PixelFormat) -> [u8; 3] {
    let value = match format.bits_per_pixel {
        32 if data.len() >= offset + 4 => {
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
        16 if data.len() >= offset + 2 => crate::protocol::read_u16_be(data, offset) as u32,
        8 if offset < data.len() => data[offset] as u32,
        _ => return [0, 0, 0],
    };
    let r = scale_channel(
        (value >> (format.red_shift & 31)) & format.red_max as u32,
        format.red_max,
    );
    let g = scale_channel(
        (value >> (format.green_shift & 31)) & format.green_max as u32,
        format.green_max,
    );
    let b = scale_channel(
        (value >> (format.blue_shift & 31)) & format.blue_max as u32,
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

/// Encodes RGB into PIXEL bytes for `format`.
pub(crate) fn write_pixel_bytes(out: &mut [u8], rgb: [u8; 3], format: &PixelFormat) {
    let scale = |value: u8, max: u16| -> u32 {
        if max == 0 {
            0
        } else {
            (value as u32 * max as u32) / 255
        }
    };
    let value = (scale(rgb[0], format.red_max) << (format.red_shift & 31))
        | (scale(rgb[1], format.green_max) << (format.green_shift & 31))
        | (scale(rgb[2], format.blue_max) << (format.blue_shift & 31));
    match format.bits_per_pixel {
        32 => {
            // 32-bit pixels carry an explicit alpha byte; keep it opaque.
            let value = value | (0xFF << 24);
            let bytes = if format.big_endian {
                value.to_be_bytes()
            } else {
                value.to_le_bytes()
            };
            out.copy_from_slice(&bytes);
        }
        16 => {
            let bytes = if format.big_endian {
                (value as u16).to_be_bytes()
            } else {
                (value as u16).to_le_bytes()
            };
            out.copy_from_slice(&bytes);
        }
        8 => out[0] = value as u8,
        _ => {}
    }
}
