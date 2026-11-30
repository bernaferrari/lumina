use flate2::{FlushDecompress, Status};

use super::*;

pub fn decode_zrle(
    framebuffer: &mut Framebuffer,
    x: u16,
    y: u16,
    w: u16,
    h: u16,
    data: &[u8],
) -> Result<()> {
    validate_rectangle(framebuffer, x, y, w, h)?;
    if data.len() < 4 {
        return Err(LuminaError::Other("ZRLE length missing".into()));
    }
    let length = read_u32_be(data, 0) as usize;
    let end = 4usize
        .checked_add(length)
        .ok_or_else(|| LuminaError::Other("ZRLE length overflow".into()))?;
    if data.len() < end {
        return Err(LuminaError::Other("ZRLE payload truncated".into()));
    }
    let compressed = &data[4..end];
    // A plain RLE tile can take one extra length byte per pixel plus
    // a mode byte per tile. Keep the bound local to the validated rectangle.
    let pixel = ZrlePixel::from_format(&framebuffer.pixel_format);
    let tile_count = usize::from(w)
        .div_ceil(64)
        .checked_mul(usize::from(h).div_ceil(64))
        .ok_or_else(|| LuminaError::Other("ZRLE size overflow".into()))?;
    let cap = usize::from(w)
        .checked_mul(usize::from(h))
        .and_then(|pixels| pixels.checked_mul(pixel.size + 1))
        .and_then(|bytes| bytes.checked_add(tile_count))
        .ok_or_else(|| LuminaError::Other("ZRLE size overflow".into()))?;
    // Palette RLE can also carry unused palette entries, even in an edge tile.
    let cap = tile_count
        .checked_mul(127)
        .and_then(|count| count.checked_mul(pixel.size))
        .and_then(|palette| cap.checked_add(palette))
        .ok_or_else(|| LuminaError::Other("ZRLE size overflow".into()))?;
    if cap > MAX_FRAMEBUFFER_BYTES {
        return Err(LuminaError::Other(
            "ZRLE rectangle exceeds framebuffer limit".into(),
        ));
    }
    let inflated = inflate_rectangle(&mut framebuffer.zrle, compressed, cap, "ZRLE")?;
    let mut remaining = inflated.as_slice();
    for dy in (0..h).step_by(64) {
        for dx in (0..w).step_by(64) {
            let width = (w - dx).min(64);
            let height = (h - dy).min(64);
            let tile = decode_zrle_tile(&mut remaining, width, height, pixel)?;
            framebuffer.blit_raw(x + dx, y + dy, width, height, &tile);
        }
    }
    if !remaining.is_empty() {
        return Err(LuminaError::Other("Trailing ZRLE tile data".into()));
    }
    Ok(())
}

#[derive(Clone, Copy)]
struct ZrlePixel {
    size: usize,
    bpp: usize,
    offset: usize,
}

impl ZrlePixel {
    fn from_format(format: &PixelFormat) -> Self {
        let bpp = usize::from(format.bits_per_pixel / 8);
        let mut pixel = Self {
            size: bpp,
            bpp,
            offset: 0,
        };
        if bpp == 4 && format.true_color && format.depth <= 24 {
            let mask = (u64::from(format.red_max) << (format.red_shift & 31))
                | (u64::from(format.green_max) << (format.green_shift & 31))
                | (u64::from(format.blue_max) << (format.blue_shift & 31));
            if mask <= 0x00ff_ffff {
                pixel.size = 3;
                pixel.offset = usize::from(format.big_endian);
            } else if mask & 0xff == 0 {
                pixel.size = 3;
                pixel.offset = usize::from(!format.big_endian);
            }
        }
        pixel
    }

    fn read(self, input: &mut &[u8]) -> Result<[u8; 4]> {
        let mut pixel = [0; 4];
        pixel[self.offset..self.offset + self.size].copy_from_slice(take_zrle(input, self.size)?);
        Ok(pixel)
    }
}

fn take_zrle<'a>(input: &mut &'a [u8], size: usize) -> Result<&'a [u8]> {
    let (bytes, rest) = input
        .split_at_checked(size)
        .ok_or_else(|| LuminaError::Other("Truncated ZRLE tile".into()))?;
    *input = rest;
    Ok(bytes)
}

fn zrle_run_length(input: &mut &[u8], remaining: usize) -> Result<usize> {
    let mut count = 1;
    loop {
        let part = take_zrle(input, 1)?[0];
        count += usize::from(part);
        if count > remaining {
            return Err(LuminaError::Other("ZRLE run exceeds tile bounds".into()));
        }
        if part != 255 {
            return Ok(count);
        }
    }
}

fn decode_zrle_tile(
    input: &mut &[u8],
    width: u16,
    height: u16,
    pixel: ZrlePixel,
) -> Result<Vec<u8>> {
    let mode = take_zrle(input, 1)?[0];
    let count = usize::from(width) * usize::from(height);
    let mut tile = Vec::with_capacity(count * pixel.bpp);
    let palette_size = match mode {
        0 | 128 => 0,
        1..=16 => usize::from(mode),
        130..=255 => usize::from(mode - 128),
        _ => {
            return Err(LuminaError::Other(format!(
                "Unsupported ZRLE tile mode {mode}"
            )));
        }
    };
    let palette = (0..palette_size)
        .map(|_| pixel.read(input))
        .collect::<Result<Vec<_>>>()?;
    let palette_pixel = |index: usize| {
        palette
            .get(index)
            .map(|color| &color[..pixel.bpp])
            .ok_or_else(|| LuminaError::Other("ZRLE palette index is out of range".into()))
    };
    match mode {
        0 => {
            for _ in 0..count {
                tile.extend_from_slice(&pixel.read(input)?[..pixel.bpp]);
            }
        }
        1 => {
            let color = palette_pixel(0)?;
            for _ in 0..count {
                tile.extend_from_slice(color);
            }
        }
        2..=16 => {
            let bits = match palette_size {
                2 => 1,
                3 | 4 => 2,
                _ => 4,
            };
            let row_bytes = (usize::from(width) * bits).div_ceil(8);
            for _ in 0..height {
                let row = take_zrle(input, row_bytes)?;
                for column in 0..usize::from(width) {
                    tile.extend_from_slice(palette_pixel(read_packed_bits(
                        row,
                        column * bits,
                        bits,
                    ))?);
                }
            }
        }
        _ => {
            let mut remaining = count;
            while remaining > 0 {
                let raw_color;
                let (color, run) = if mode == 128 {
                    raw_color = pixel.read(input)?;
                    (&raw_color[..pixel.bpp], zrle_run_length(input, remaining)?)
                } else {
                    let index = take_zrle(input, 1)?[0];
                    let color = palette_pixel(usize::from(index & 0x7f))?;
                    let run = if index & 0x80 == 0 {
                        1
                    } else {
                        zrle_run_length(input, remaining)?
                    };
                    (color, run)
                };
                for _ in 0..run {
                    tile.extend_from_slice(color);
                }
                remaining -= run;
            }
        }
    }
    Ok(tile)
}

/// Rectangles end at a flush boundary, so preserve the zlib dictionary between
/// calls. Bound the output even when a peer supplies a malformed rectangle.
pub(super) fn inflate_rectangle(
    decoder: &mut Decompress,
    mut input: &[u8],
    cap: usize,
    what: &str,
) -> Result<Vec<u8>> {
    let mut output = Vec::new();
    let mut buffer = [0u8; 8192];
    loop {
        let before_in = decoder.total_in();
        let before_out = decoder.total_out();
        let available = buffer.len().min(cap - output.len() + 1);
        let status = decoder
            .decompress(input, &mut buffer[..available], FlushDecompress::Sync)
            .map_err(|error| LuminaError::Other(format!("{what} inflate failed: {error}")))?;
        let consumed = (decoder.total_in() - before_in) as usize;
        let produced = (decoder.total_out() - before_out) as usize;
        input = &input[consumed..];
        if produced > cap - output.len() {
            return Err(LuminaError::Other(format!(
                "{what} inflate exceeded {cap} bytes"
            )));
        }
        output.extend_from_slice(&buffer[..produced]);
        if status == Status::StreamEnd {
            if !input.is_empty() {
                return Err(LuminaError::Other(format!(
                    "Trailing {what} compressed data"
                )));
            }
            decoder.reset(true);
            return Ok(output);
        }
        if input.is_empty() && produced < available {
            return Ok(output);
        }
        if consumed == 0 && produced == 0 {
            return Err(LuminaError::Other(format!(
                "Incomplete {what} compressed data"
            )));
        }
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
