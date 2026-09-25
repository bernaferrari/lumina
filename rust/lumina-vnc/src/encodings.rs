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

#[derive(Debug)]
pub struct Framebuffer {
    pub width: u16,
    pub height: u16,
    pub pixel_format: PixelFormat,
    pub data: Vec<u8>,
}

impl Framebuffer {
    pub fn new(width: u16, height: u16, pixel_format: PixelFormat) -> Result<Self> {
        let data = vec![0u8; checked_allocation_bytes(width, height, &pixel_format)?];
        Ok(Self {
            width,
            height,
            pixel_format,
            data,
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
            )))
        }
    }
    let bytes = width as usize * height as usize * (format.bits_per_pixel as usize / 8);
    if bytes > MAX_FRAMEBUFFER_BYTES {
        return Err(LuminaError::Other(format!(
            "framebuffer {width}x{height} exceeds {MAX_FRAMEBUFFER_BYTES} bytes"
        )));
    }
    Ok(bytes)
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
    let cap = crate::extended_clipboard::MAX_CLIPBOARD_BYTES
        .max(framebuffer.data.len() + 16 * 1024 * 1024);
    let inflated = capped_inflate(compressed, cap, "ZRLE")?;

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

/// Inflates zlib data with a hard output cap, erroring when the decompressed
/// size exceeds `cap` (zlib-bomb guard shared by ZRLE, Tight and clipboard).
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

/// Decodes one Tight-encoded rectangle, reading its framing from `stream`.
///
/// Layout (RFB "Tight Encoding"): a compression-control byte selects the
/// method; compressed payloads are preceded by a 1-3 byte compact length and
/// are read exactly, then inflated with the expected pixel count as a hard
/// output cap. Filtered data smaller than 12 bytes is sent uncompressed with
/// no length prefix.
pub fn decode_tight(
    framebuffer: &mut Framebuffer,
    x: u16,
    y: u16,
    w: u16,
    h: u16,
    stream: &mut impl Read,
) -> Result<()> {
    let control = read_tight_u8(stream)?;
    match control >> 4 {
        0x0..=0x7 => decode_tight_basic_compression(framebuffer, x, y, w, h, control, stream),
        0x8 => {
            // FillCompression: a single TPIXEL covers the whole rectangle.
            let tpixel = tpixel_size(&framebuffer.pixel_format);
            let mut pixel = vec![0u8; tpixel];
            stream
                .read_exact(&mut pixel)
                .map_err(|error| LuminaError::Transport(error.to_string()))?;
            let mut raw = Vec::with_capacity(w as usize * h as usize * framebuffer.bpp());
            for _ in 0..w as usize * h as usize {
                push_tpixel_pixel(&mut raw, &pixel, &framebuffer.pixel_format);
            }
            framebuffer.blit_raw(x, y, w, h, &raw);
            Ok(())
        }
        0x9 => {
            let length = read_tight_compact_length(stream)?;
            let mut jpeg = vec![0u8; length];
            stream
                .read_exact(&mut jpeg)
                .map_err(|error| LuminaError::Transport(error.to_string()))?;
            decode_tight_jpeg(framebuffer, x, y, w, h, &jpeg)
        }
        0xA | 0xE => Err(LuminaError::Other(
            "Tight without-zlib compression not advertised".into(),
        )),
        _ => Err(LuminaError::Other(format!(
            "invalid Tight compression control {control:#04x}"
        ))),
    }
}

fn decode_tight_basic_compression(
    framebuffer: &mut Framebuffer,
    x: u16,
    y: u16,
    w: u16,
    h: u16,
    control: u8,
    stream: &mut impl Read,
) -> Result<()> {
    // Bits 0-3 request zlib stream resets; each rect uses a fresh inflater,
    // so there is nothing to reset. Bits 5-4 select the stream id, likewise
    // irrelevant without persistent streams.
    let filter = if control & 0x40 != 0 {
        read_tight_u8(stream)?
    } else {
        0
    };
    let tpixel = tpixel_size(&framebuffer.pixel_format);
    match filter {
        0 => {
            // CopyFilter: one TPIXEL per pixel.
            let expected = w as usize * h as usize * tpixel;
            let data = read_tight_filtered_data(stream, expected, "Tight copy")?;
            blit_tpixes(framebuffer, x, y, w, h, &data, tpixel);
            Ok(())
        }
        1 => {
            // PaletteFilter: the palette itself is sent uncompressed.
            let color_count = read_tight_u8(stream)? as usize + 1;
            let mut palette = vec![0u8; color_count * tpixel];
            stream
                .read_exact(&mut palette)
                .map_err(|error| LuminaError::Transport(error.to_string()))?;
            let bits = if color_count <= 2 { 1usize } else { 8 };
            let row_bytes = (w as usize * bits).div_ceil(8);
            let expected = row_bytes * h as usize;
            let indices = read_tight_filtered_data(stream, expected, "Tight palette")?;
            let mut raw = Vec::with_capacity(w as usize * h as usize * framebuffer.bpp());
            for row in 0..h as usize {
                for col in 0..w as usize {
                    let index = if bits == 1 {
                        ((indices[row * row_bytes + col / 8] >> (7 - col % 8)) & 1) as usize
                    } else {
                        indices[row * row_bytes + col] as usize
                    }
                    .min(color_count - 1);
                    let color = &palette[index * tpixel..(index + 1) * tpixel];
                    push_tpixel_pixel(&mut raw, color, &framebuffer.pixel_format);
                }
            }
            framebuffer.blit_raw(x, y, w, h, &raw);
            Ok(())
        }
        2 => {
            // GradientFilter: undo the per-component delta prediction.
            let expected = w as usize * h as usize * tpixel;
            let mut data = read_tight_filtered_data(stream, expected, "Tight gradient")?;
            ungradient(&mut data, w as usize, h as usize, tpixel);
            blit_tpixes(framebuffer, x, y, w, h, &data, tpixel);
            Ok(())
        }
        other => Err(LuminaError::Other(format!("invalid Tight filter {other}"))),
    }
}

/// Reads filtered Tight data of exactly `expected` bytes: raw when the
/// payload is too small for compression, otherwise a compact length followed
/// by that many zlib bytes inflated against the expected size.
fn read_tight_filtered_data(
    stream: &mut impl Read,
    expected: usize,
    what: &str,
) -> Result<Vec<u8>> {
    if expected == 0 {
        return Ok(Vec::new());
    }
    if expected < 12 {
        let mut raw = vec![0u8; expected];
        stream
            .read_exact(&mut raw)
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        return Ok(raw);
    }
    let length = read_tight_compact_length(stream)?;
    let mut compressed = vec![0u8; length];
    stream
        .read_exact(&mut compressed)
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    let inflated = capped_inflate(&compressed, expected, what)?;
    if inflated.len() != expected {
        return Err(LuminaError::Other(format!("{what} data size mismatch")));
    }
    Ok(inflated)
}

/// 1-3 byte compact length: 7 bits per byte with MSB continuation on the
/// first two bytes, then a full final byte (max 2^22 - 1).
fn read_tight_compact_length(stream: &mut impl Read) -> Result<usize> {
    let mut length = 0usize;
    for index in 0..3 {
        let byte = read_tight_u8(stream)?;
        let bits = if index < 2 { byte & 0x7f } else { byte };
        length |= (bits as usize) << (7 * index);
        if index == 2 || byte & 0x80 == 0 {
            return Ok(length);
        }
    }
    unreachable!("the loop returns within three iterations");
}

fn read_tight_u8(stream: &mut impl Read) -> Result<u8> {
    let mut byte = [0u8; 1];
    stream
        .read_exact(&mut byte)
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    Ok(byte[0])
}

/// Size of a Tight TPIXEL: 3 bytes for true-colour 32bpp/depth-24 formats
/// with 8-bit channels, otherwise the full pixel size.
fn tpixel_size(format: &PixelFormat) -> usize {
    if format.true_color
        && format.bits_per_pixel == 32
        && format.depth == 24
        && format.red_max == 255
        && format.green_max == 255
        && format.blue_max == 255
    {
        3
    } else {
        format.bits_per_pixel as usize / 8
    }
}

/// Appends one framebuffer-format PIXEL converted from a TPIXEL.
fn push_tpixel_pixel(raw: &mut Vec<u8>, tpixel: &[u8], format: &PixelFormat) {
    let rgb = if tpixel.len() == 3 {
        [tpixel[0], tpixel[1], tpixel[2]]
    } else {
        read_pixel(tpixel, 0, format)
    };
    let bpp = (format.bits_per_pixel as usize / 8).min(4);
    let mut pixel = [0u8; 4];
    write_pixel_bytes(&mut pixel[..bpp], rgb, format);
    raw.extend_from_slice(&pixel[..bpp]);
}

/// Converts a run of TPIXELs into framebuffer pixels and blits them.
fn blit_tpixes(
    framebuffer: &mut Framebuffer,
    x: u16,
    y: u16,
    w: u16,
    h: u16,
    data: &[u8],
    tpixel: usize,
) {
    let mut raw = Vec::with_capacity(w as usize * h as usize * framebuffer.bpp());
    for index in 0..w as usize * h as usize {
        push_tpixel_pixel(
            &mut raw,
            &data[index * tpixel..(index + 1) * tpixel],
            &framebuffer.pixel_format,
        );
    }
    framebuffer.blit_raw(x, y, w, h, &raw);
}

/// Inverts the Tight gradient filter in place:
/// `V[i,j] = D[i,j] + clamp(V[i-1,j] + V[i,j-1] - V[i-1,j-1], 0, 255)`.
fn ungradient(data: &mut [u8], width: usize, height: usize, channels: usize) {
    // Intensities of the row above the current one (zero above the rect).
    let mut above = vec![0u16; width * channels];
    for row in 0..height {
        let mut left = vec![0u16; channels];
        for col in 0..width {
            for channel in 0..channels {
                let index = (row * width + col) * channels + channel;
                let above_value = above[col * channels + channel];
                let diag = if col > 0 {
                    above[(col - 1) * channels + channel]
                } else {
                    0
                };
                let predicted =
                    (left[channel] as i32 + above_value as i32 - diag as i32).clamp(0, 255) as u8;
                let value = data[index].wrapping_add(predicted);
                data[index] = value;
                left[channel] = value as u16;
                above[col * channels + channel] = value as u16;
            }
        }
    }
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

#[cfg(test)]
mod tests {
    use super::*;
    use flate2::write::ZlibEncoder;
    use flate2::Compression;
    use std::io::Write;

    fn rgba16() -> PixelFormat {
        PixelFormat {
            bits_per_pixel: 16,
            depth: 16,
            big_endian: false,
            true_color: true,
            red_max: 31,
            green_max: 63,
            blue_max: 31,
            red_shift: 11,
            green_shift: 5,
            blue_shift: 0,
        }
    }

    fn zlib_compress(data: &[u8]) -> Vec<u8> {
        let mut encoder = ZlibEncoder::new(Vec::new(), Compression::default());
        encoder.write_all(data).unwrap();
        encoder.finish().unwrap()
    }

    fn push_compact_length(out: &mut Vec<u8>, length: usize) {
        if length < 128 {
            out.push(length as u8);
        } else if length < 16384 {
            out.push(0x80 | (length & 0x7f) as u8);
            out.push(((length >> 7) & 0x7f) as u8);
        } else {
            out.push(0x80 | (length & 0x7f) as u8);
            out.push(0x80 | ((length >> 7) & 0x7f) as u8);
            out.push((length >> 14) as u8);
        }
    }

    #[test]
    fn framebuffer_set_pixel_format_reallocs() {
        let mut framebuffer = Framebuffer::new(2, 2, rgba16()).unwrap();
        assert_eq!(framebuffer.data.len(), 2 * 2 * 2);
        framebuffer.set_pixel_format(PixelFormat::RGBA_32).unwrap();
        assert_eq!(framebuffer.data.len(), 2 * 2 * 4);
        assert!(framebuffer.data.iter().all(|byte| *byte == 0));
        assert_eq!(framebuffer.bpp(), 4);
    }

    #[test]
    fn framebuffer_rejects_oversized_geometry() {
        let error = Framebuffer::new(65535, 65535, PixelFormat::RGBA_32).unwrap_err();
        assert!(error.to_string().contains("exceeds"));
        let mut tiny = Framebuffer::new(4, 4, rgba16()).unwrap();
        assert!(tiny.set_pixel_format(rgba16()).is_ok());
        let bogus = PixelFormat {
            bits_per_pixel: 24,
            ..rgba16()
        };
        assert!(Framebuffer::new(4, 4, bogus).is_err());
        assert!(tiny.resize(65535, 65535).is_err());
    }

    #[test]
    fn capped_inflate_rejects_bomb() {
        let bomb = zlib_compress(&vec![0u8; 5 * 1024 * 1024]);
        let error = capped_inflate(&bomb, 1024 * 1024, "test").unwrap_err();
        assert!(error.to_string().contains("exceeded"));
        let honest = zlib_compress(b"payload");
        assert_eq!(capped_inflate(&honest, 1024, "test").unwrap(), b"payload");
    }

    #[test]
    fn tight_fill_rect() {
        let mut framebuffer = Framebuffer::new(4, 2, PixelFormat::RGBA_32).unwrap();
        let data = [0x80, 0x10, 0x20, 0x30];
        let mut stream = std::io::Cursor::new(data.as_slice());
        decode_tight(&mut framebuffer, 0, 0, 4, 2, &mut stream).unwrap();
        for pixel in framebuffer.data.chunks(4) {
            assert_eq!(pixel, &[0x30, 0x20, 0x10, 0xFF]);
        }
    }

    #[test]
    fn tight_copy_filter_compressed() {
        let mut framebuffer = Framebuffer::new(4, 4, PixelFormat::RGBA_32).unwrap();
        let mut tpixes = Vec::new();
        for index in 0..4 * 4 {
            tpixes.extend_from_slice(&[index as u8, 0x40, 0x80]);
        }
        let compressed = zlib_compress(&tpixes);
        let mut data = vec![0x00];
        push_compact_length(&mut data, compressed.len());
        data.extend_from_slice(&compressed);
        let mut stream = std::io::Cursor::new(data.as_slice());
        decode_tight(&mut framebuffer, 0, 0, 4, 4, &mut stream).unwrap();
        for index in 0..4 * 4 {
            assert_eq!(
                &framebuffer.data[index * 4..index * 4 + 4],
                &[0x80, 0x40, index as u8, 0xFF]
            );
        }
    }

    #[test]
    fn tight_copy_filter_raw_small() {
        let mut framebuffer = Framebuffer::new(3, 1, PixelFormat::RGBA_32).unwrap();
        // 3 * 1 * 3 = 9 < 12 bytes: sent uncompressed with no length prefix.
        let data = [0x00, 0xAA, 0xBB, 0xCC, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06];
        let mut stream = std::io::Cursor::new(data.as_slice());
        decode_tight(&mut framebuffer, 0, 0, 3, 1, &mut stream).unwrap();
        assert_eq!(&framebuffer.data[0..4], &[0xCC, 0xBB, 0xAA, 0xFF]);
        assert_eq!(&framebuffer.data[4..8], &[0x03, 0x02, 0x01, 0xFF]);
        assert_eq!(&framebuffer.data[8..12], &[0x06, 0x05, 0x04, 0xFF]);
    }

    #[test]
    fn tight_palette_filter_compressed() {
        let mut framebuffer = Framebuffer::new(4, 4, PixelFormat::RGBA_32).unwrap();
        let mut data = vec![0x40, 0x01, 0x02]; // filter-id byte, 3 palette colors
        data.extend_from_slice(&[0x10, 0x20, 0x30]); // palette color 0
        data.extend_from_slice(&[0x40, 0x50, 0x60]); // palette color 1
        data.extend_from_slice(&[0x70, 0x80, 0x90]); // palette color 2
                                                     // 8-bit indices, 4 rows of 4 (>= 12 bytes, so zlib-compressed).
        let indices = [0u8, 1, 2, 0, 2, 1, 0, 2, 1, 0, 2, 1, 2, 0, 1, 2];
        let compressed = zlib_compress(&indices);
        push_compact_length(&mut data, compressed.len());
        data.extend_from_slice(&compressed);
        let mut stream = std::io::Cursor::new(data.as_slice());
        decode_tight(&mut framebuffer, 0, 0, 4, 4, &mut stream).unwrap();
        let expected_pixels = [
            [0x30u8, 0x20, 0x10, 0xFF],
            [0x60, 0x50, 0x40, 0xFF],
            [0x90, 0x80, 0x70, 0xFF],
        ];
        for (index, palette_index) in indices.iter().enumerate() {
            assert_eq!(
                &framebuffer.data[index * 4..index * 4 + 4],
                &expected_pixels[*palette_index as usize]
            );
        }
    }

    #[test]
    fn tight_gradient_filter_roundtrip() {
        let mut framebuffer = Framebuffer::new(2, 2, PixelFormat::RGBA_32).unwrap();
        let original: Vec<u8> = (0..2 * 2 * 3).map(|index| (index * 37) as u8).collect();
        // Apply the forward gradient filter: D = V - clamp(V[i-1,j] + V[i,j-1] - V[i-1,j-1]).
        let mut filtered = original.clone();
        let mut above = vec![0u16; 2 * 3];
        for row in 0..2usize {
            let mut left = vec![0u16; 3];
            for col in 0..2usize {
                for channel in 0..3usize {
                    let index = (row * 2 + col) * 3 + channel;
                    let diag = if col > 0 {
                        above[(col - 1) * 3 + channel]
                    } else {
                        0
                    };
                    let predicted = (left[channel] as i32 + above[col * 3 + channel] as i32
                        - diag as i32)
                        .clamp(0, 255) as u16;
                    let value = original[index] as u16;
                    filtered[index] = value.wrapping_sub(predicted) as u8;
                    left[channel] = value;
                    above[col * 3 + channel] = value;
                }
            }
        }
        let compressed = zlib_compress(&filtered);
        let mut data = vec![0x40, 0x02];
        push_compact_length(&mut data, compressed.len());
        data.extend_from_slice(&compressed);
        let mut stream = std::io::Cursor::new(data.as_slice());
        decode_tight(&mut framebuffer, 0, 0, 2, 2, &mut stream).unwrap();
        for (index, byte) in original.iter().enumerate() {
            let pixel = index / 3;
            let channel = index % 3;
            assert_eq!(framebuffer.data[pixel * 4 + 2 - channel], *byte);
        }
    }

    #[test]
    fn tight_rejects_inflate_overrun_and_bad_control() {
        let mut framebuffer = Framebuffer::new(4, 4, PixelFormat::RGBA_32).unwrap();
        let oversized = zlib_compress(&vec![7u8; 49]);
        let mut data = vec![0x00];
        push_compact_length(&mut data, oversized.len());
        data.extend_from_slice(&oversized);
        let mut stream = std::io::Cursor::new(data.as_slice());
        let error = decode_tight(&mut framebuffer, 0, 0, 4, 4, &mut stream).unwrap_err();
        assert!(error.to_string().contains("exceeded"));

        let mut stream = std::io::Cursor::new([0xC0u8, 0, 0, 0].as_slice());
        let error = decode_tight(&mut framebuffer, 0, 0, 4, 4, &mut stream).unwrap_err();
        assert!(error
            .to_string()
            .contains("invalid Tight compression control"));
    }

    #[test]
    fn rre_skips_out_of_bounds_subrects() {
        let mut framebuffer = Framebuffer::new(8, 8, PixelFormat::RGBA_32).unwrap();
        let mut data = Vec::new();
        data.extend_from_slice(&2u32.to_be_bytes());
        data.extend_from_slice(&[0, 0, 0, 0]); // background
        data.extend_from_slice(&[1, 2, 3, 4]); // foreground
        data.extend_from_slice(&60000u16.to_be_bytes()); // sx way out of bounds
        data.extend_from_slice(&0u16.to_be_bytes());
        data.extend_from_slice(&2u16.to_be_bytes());
        data.extend_from_slice(&2u16.to_be_bytes());
        data.extend_from_slice(&[9, 8, 7, 6]); // foreground
        data.extend_from_slice(&1u16.to_be_bytes());
        data.extend_from_slice(&1u16.to_be_bytes());
        data.extend_from_slice(&2u16.to_be_bytes());
        data.extend_from_slice(&1u16.to_be_bytes());
        decode_rre(&mut framebuffer, 0, 0, 8, 8, &data, 0).unwrap();
        // Background everywhere except the in-bounds subrect.
        assert_eq!(&framebuffer.data[0..4], &[0, 0, 0, 0]);
        assert_eq!(
            &framebuffer.data[(1 * 8 + 1) * 4..(1 * 8 + 1) * 4 + 4],
            &[9, 8, 7, 6]
        );
        assert_eq!(
            &framebuffer.data[(1 * 8 + 2) * 4..(1 * 8 + 2) * 4 + 4],
            &[9, 8, 7, 6]
        );
    }
}
