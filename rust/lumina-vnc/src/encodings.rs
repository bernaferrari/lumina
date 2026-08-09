use std::io::Read;

use flate2::read::ZlibDecoder;
use lumina_core::error::{LuminaError, Result};

use crate::protocol::{read_u16_be, read_u32_be, PixelFormat};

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

pub struct Framebuffer {
    pub width: u16,
    pub height: u16,
    pub pixel_format: PixelFormat,
    pub data: Vec<u8>,
}

impl Framebuffer {
    pub fn new(width: u16, height: u16, pixel_format: PixelFormat) -> Self {
        let bpp = pixel_format.bits_per_pixel as usize;
        Self {
            width,
            height,
            pixel_format,
            data: vec![0u8; width as usize * height as usize * bpp],
        }
    }

    pub fn resize(&mut self, width: u16, height: u16) {
        self.width = width;
        self.height = height;
        let bpp = self.pixel_format.bits_per_pixel as usize;
        self.data.resize(width as usize * height as usize * bpp, 0);
    }

    pub fn bpp(&self) -> usize {
        self.pixel_format.bits_per_pixel as usize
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
        for row in (0..h as usize).rev() {
            let src = (src_y as usize + row) * stride + src_x as usize * bpp;
            let dst = (dst_y as usize + row) * stride + dst_x as usize * bpp;
            let len = w as usize * bpp;
            if src + len <= self.data.len() && dst + len <= self.data.len() && src != dst {
                let row_buf = self.data[src..src + len].to_vec();
                self.data[dst..dst + len].copy_from_slice(&row_buf);
            }
        }
    }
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
        framebuffer.blit_raw(x + sx, y + sy, sw, sh, &expand_pixel(fg, sw, sh, bpp));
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
                        framebuffer.blit_raw(
                            tx + sx,
                            ty + sy,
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

pub fn decode_zrle(
    framebuffer: &mut Framebuffer,
    x: u16,
    y: u16,
    w: u16,
    h: u16,
    data: &[u8],
) -> Result<()> {
    if data.len() < 4 {
        return Err(LuminaError::Other("ZRLE length missing".into()));
    }
    let length = read_u32_be(data, 0) as usize;
    if data.len() < 4 + length {
        return Err(LuminaError::Other("ZRLE payload truncated".into()));
    }
    let compressed = &data[4..4 + length];
    let mut decoder = ZlibDecoder::new(compressed);
    let mut inflated = Vec::new();
    decoder
        .read_to_end(&mut inflated)
        .map_err(|error| LuminaError::Other(format!("ZRLE inflate failed: {error}")))?;

    let bpp = framebuffer.bpp();
    let mut offset = 0usize;
    const TILE: u16 = 64;
    let mut ty = y;
    while ty < y + h {
        let th = TILE.min(y + h - ty);
        let mut tx = x;
        while tx < x + w {
            let tw = TILE.min(x + w - tx);
            if offset >= inflated.len() {
                return Err(LuminaError::Other("ZRLE tile truncated".into()));
            }
            let subencoding = inflated[offset];
            offset += 1;
            offset = decode_zrle_tile(
                framebuffer,
                tx,
                ty,
                tw,
                th,
                bpp,
                subencoding,
                &inflated,
                offset,
            )?;
            tx += tw;
        }
        ty += th;
    }
    Ok(())
}

// Eight positional fields mirror the ZRLE tile layout; a builder/struct would not aid clarity here.
#[allow(clippy::too_many_arguments)]
fn decode_zrle_tile(
    framebuffer: &mut Framebuffer,
    x: u16,
    y: u16,
    w: u16,
    h: u16,
    bpp: usize,
    subencoding: u8,
    data: &[u8],
    mut offset: usize,
) -> Result<usize> {
    match subencoding {
        0 => {
            let bytes = w as usize * h as usize * bpp;
            if data.len() < offset + bytes {
                return Err(LuminaError::Other("ZRLE raw tile truncated".into()));
            }
            framebuffer.blit_raw(x, y, w, h, &data[offset..offset + bytes]);
            Ok(offset + bytes)
        }
        1 => {
            if data.len() < offset + bpp {
                return Err(LuminaError::Other("ZRLE solid tile truncated".into()));
            }
            let pixel = &data[offset..offset + bpp];
            offset += bpp;
            framebuffer.blit_raw(x, y, w, h, &expand_pixel(pixel, w, h, bpp));
            Ok(offset)
        }
        2..=16 => {
            let palette_size = subencoding as usize;
            if data.len() < offset + palette_size * bpp {
                return Err(LuminaError::Other("ZRLE palette truncated".into()));
            }
            let palette: Vec<Vec<u8>> = (0..palette_size)
                .map(|index| data[offset + index * bpp..offset + (index + 1) * bpp].to_vec())
                .collect();
            offset += palette_size * bpp;
            let bits_per_pixel = match palette_size {
                2 => 1,
                3 | 4 => 2,
                // palette_size is bounded to 2..=16 by the outer `2..=16` match arm.
                _ => 4,
            };
            let row_bytes = (w as usize * bits_per_pixel).div_ceil(8) * h as usize;
            if data.len() < offset + row_bytes {
                return Err(LuminaError::Other("ZRLE packed tile truncated".into()));
            }
            let packed = &data[offset..offset + row_bytes];
            offset += row_bytes;
            let mut tile = vec![0u8; w as usize * h as usize * bpp];
            let mut bit_offset = 0usize;
            for row in 0..h as usize {
                for col in 0..w as usize {
                    let palette_index = read_packed_bits(packed, bit_offset, bits_per_pixel);
                    bit_offset += bits_per_pixel;
                    let pixel = &palette[palette_index];
                    let out = (row * w as usize + col) * bpp;
                    tile[out..out + bpp].copy_from_slice(pixel);
                }
            }
            framebuffer.blit_raw(x, y, w, h, &tile);
            Ok(offset)
        }
        128 => {
            if data.len() < offset + bpp {
                return Err(LuminaError::Other("ZRLE RLE color truncated".into()));
            }
            let pixel = data[offset..offset + bpp].to_vec();
            offset += bpp;
            let mut tile = vec![0u8; w as usize * h as usize * bpp];
            let mut index = 0usize;
            while index < (w as usize * h as usize) && offset < data.len() {
                let run_length = data[offset] as usize + 1;
                offset += 1;
                for _ in 0..run_length {
                    if index >= w as usize * h as usize {
                        break;
                    }
                    let out = index * bpp;
                    tile[out..out + bpp].copy_from_slice(&pixel);
                    index += 1;
                }
            }
            framebuffer.blit_raw(x, y, w, h, &tile);
            Ok(offset)
        }
        130 => {
            if data.len() < offset + bpp {
                return Err(LuminaError::Other("ZRLE palette RLE truncated".into()));
            }
            let palette_len = data[offset] as usize + 1;
            offset += 1;
            if data.len() < offset + palette_len * bpp {
                return Err(LuminaError::Other(
                    "ZRLE palette RLE colors truncated".into(),
                ));
            }
            let palette: Vec<Vec<u8>> = (0..palette_len)
                .map(|index| data[offset + index * bpp..offset + (index + 1) * bpp].to_vec())
                .collect();
            offset += palette_len * bpp;
            let bits_per_pixel = if palette_len <= 2 {
                1
            } else if palette_len <= 4 {
                2
            } else {
                4
            };
            let mut tile = vec![0u8; w as usize * h as usize * bpp];
            let mut index = 0usize;
            while index < w as usize * h as usize && offset < data.len() {
                let run_length = data[offset] as usize + 1;
                offset += 1;
                if offset >= data.len() {
                    break;
                }
                let palette_index = read_packed_bits(&data[offset..], 0, bits_per_pixel);
                offset += 1;
                let pixel = &palette[palette_index.min(palette.len().saturating_sub(1))];
                for _ in 0..run_length {
                    if index >= w as usize * h as usize {
                        break;
                    }
                    let out = index * bpp;
                    tile[out..out + bpp].copy_from_slice(pixel);
                    index += 1;
                }
            }
            framebuffer.blit_raw(x, y, w, h, &tile);
            Ok(offset)
        }
        other => Err(LuminaError::Other(format!(
            "unsupported ZRLE subencoding {other}"
        ))),
    }
}

fn read_packed_bits(data: &[u8], mut bit_offset: usize, bits: usize) -> usize {
    let mut value = 0usize;
    for _bit in 0..bits {
        let byte = data[bit_offset / 8];
        let shift = 7 - (bit_offset % 8);
        value = (value << 1) | ((byte >> shift) & 1) as usize;
        bit_offset += 1;
    }
    value
}

pub fn decode_tight_basic(
    framebuffer: &mut Framebuffer,
    x: u16,
    y: u16,
    w: u16,
    h: u16,
    data: &[u8],
    mut offset: usize,
) -> Result<usize> {
    if data.is_empty() {
        return Err(LuminaError::Other("Tight encoding empty".into()));
    }
    let control = data[offset];
    offset += 1;
    let mut length = 0usize;
    loop {
        if offset >= data.len() {
            return Err(LuminaError::Other("Tight length truncated".into()));
        }
        let byte = data[offset];
        offset += 1;
        length = (length << 7) | (byte as usize & 0x7f);
        if byte & 0x80 == 0 {
            break;
        }
    }
    if data.len() < offset + length {
        return Err(LuminaError::Other("Tight payload truncated".into()));
    }
    let payload = &data[offset..offset + length];
    offset += length;
    if control & 0x08 != 0 {
        decode_tight_jpeg(framebuffer, x, y, w, h, payload)?;
    } else {
        let _stream_id = control & 0x03;
        let mut decoder = ZlibDecoder::new(payload);
        let bpp = framebuffer.bpp();
        let bytes = w as usize * h as usize * bpp;
        let mut raw = vec![0u8; bytes];
        decoder
            .read_exact(&mut raw)
            .map_err(|error| LuminaError::Other(format!("Tight inflate failed: {error}")))?;
        framebuffer.blit_raw(x, y, w, h, &raw);
    }
    Ok(offset)
}

fn decode_tight_jpeg(
    framebuffer: &mut Framebuffer,
    x: u16,
    y: u16,
    w: u16,
    h: u16,
    jpeg: &[u8],
) -> Result<()> {
    let mut decoder = jpeg_decoder::Decoder::new(jpeg);
    let pixels = decoder
        .decode()
        .map_err(|error| LuminaError::Other(format!("Tight JPEG decode failed: {error}")))?;
    let info = decoder
        .info()
        .ok_or_else(|| LuminaError::Other("JPEG missing info".into()))?;
    let bpp = framebuffer.bpp();
    let mut raw = vec![0u8; w as usize * h as usize * bpp];
    match info.pixel_format {
        jpeg_decoder::PixelFormat::RGB24 => {
            for row in 0..h as usize {
                for col in 0..w as usize {
                    let src = (row * info.width as usize + col) * 3;
                    if src + 3 > pixels.len() {
                        continue;
                    }
                    let dst = (row * w as usize + col) * bpp;
                    raw[dst] = pixels[src];
                    raw[dst + 1] = pixels[src + 1];
                    raw[dst + 2] = pixels[src + 2];
                    if bpp == 4 {
                        raw[dst + 3] = 255;
                    }
                }
            }
        }
        jpeg_decoder::PixelFormat::L8
        | jpeg_decoder::PixelFormat::L16
        | jpeg_decoder::PixelFormat::CMYK32 => {
            for row in 0..h as usize {
                for col in 0..w as usize {
                    let src = row * info.width as usize + col;
                    if src >= pixels.len() {
                        continue;
                    }
                    let value = pixels[src];
                    let dst = (row * w as usize + col) * bpp;
                    raw[dst] = value;
                    raw[dst + 1] = value;
                    raw[dst + 2] = value;
                    if bpp == 4 {
                        raw[dst + 3] = 255;
                    }
                }
            }
        }
    }
    framebuffer.blit_raw(x, y, w, h, &raw);
    Ok(())
}
