use std::io::Read;

use super::zrle::inflate_rectangle;
use super::*;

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
    validate_rectangle(framebuffer, x, y, w, h)?;
    let control = read_tight_u8(stream)?;
    for (index, decoder) in framebuffer.tight.iter_mut().enumerate() {
        if control & (1 << index) != 0 {
            decoder.reset(true);
        }
    }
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
    let decoder = usize::from((control >> 4) & 3);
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
            let data = read_tight_filtered_data(
                stream,
                &mut framebuffer.tight[decoder],
                expected,
                "Tight copy",
            )?;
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
            let indices = read_tight_filtered_data(
                stream,
                &mut framebuffer.tight[decoder],
                expected,
                "Tight palette",
            )?;
            let mut raw = Vec::with_capacity(w as usize * h as usize * framebuffer.bpp());
            for row in 0..h as usize {
                for col in 0..w as usize {
                    let index = if bits == 1 {
                        ((indices[row * row_bytes + col / 8] >> (7 - col % 8)) & 1) as usize
                    } else {
                        indices[row * row_bytes + col] as usize
                    };
                    if index >= color_count {
                        return Err(LuminaError::Other(
                            "Tight palette index is out of range".into(),
                        ));
                    }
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
            let mut data = read_tight_filtered_data(
                stream,
                &mut framebuffer.tight[decoder],
                expected,
                "Tight gradient",
            )?;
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
    decoder: &mut Decompress,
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
    let inflated = inflate_rectangle(decoder, &compressed, expected, what)?;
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
