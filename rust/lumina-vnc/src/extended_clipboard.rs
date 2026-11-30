//! RFB Extended Clipboard pseudo-encoding (0xC0A1E5CE).
//!
//! Enables native image clipboard on macOS Screen Sharing / TightVNC targets
//! without an SSH side channel. Servers that only implement legacy cut-text
//! continue to work via the positive-length code path.

use flate2::Compression;
use flate2::write::ZlibEncoder;
use image::{DynamicImage, ImageFormat};
use lumina_core::error::{LuminaError, Result};
use std::io::Write;

pub const PSEUDO_EXTENDED_CLIPBOARD: i32 = -0x3f5e1a32; // 0xC0A1E5CE

const FLAG_TEXT: u32 = 1 << 0;
const FLAG_DIB: u32 = 1 << 3;
const FLAG_CAPS: u32 = 1 << 24;
const FLAG_PROVIDE: u32 = 1 << 28;

pub(crate) const MAX_CLIPBOARD_BYTES: usize = 20 * 1024 * 1024;

#[derive(Debug, Default, Clone)]
pub struct ExtendedClipboardData {
    pub text: Option<String>,
    pub image_png: Option<Vec<u8>>,
}

pub fn client_capabilities_message() -> Result<Vec<u8>> {
    let flags = FLAG_CAPS | FLAG_TEXT | FLAG_DIB | FLAG_PROVIDE;
    let sizes = [MAX_CLIPBOARD_BYTES as u32, MAX_CLIPBOARD_BYTES as u32];
    let payload = encode_extended_payload(flags, &sizes, &[])?;
    encode_cut_text_message(&payload)
}

pub fn encode_text_provide(text: &str) -> Result<Vec<u8>> {
    let mut text_bytes = text.as_bytes().to_vec();
    text_bytes.push(0);
    let flags = FLAG_TEXT | FLAG_PROVIDE;
    let payload = encode_extended_payload(flags, &[], &[&text_bytes])?;
    encode_cut_text_message(&payload)
}

pub fn encode_image_provide(png_or_jpeg: &[u8], mime: Option<&str>) -> Result<Vec<u8>> {
    let dib = image_bytes_to_dib(png_or_jpeg, mime)?;
    let flags = FLAG_DIB | FLAG_PROVIDE;
    let payload = encode_extended_payload(flags, &[], &[&dib])?;
    encode_cut_text_message(&payload)
}

/// An extended ServerCutText payload that announces the server's capabilities.
pub fn is_capabilities(bytes: &[u8]) -> bool {
    bytes.len() >= 4
        && u32::from_be_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]) & FLAG_CAPS != 0
}

pub fn parse_server_cut_text(length: i32, bytes: &[u8]) -> Result<Option<ExtendedClipboardData>> {
    if length >= 0 {
        return Ok(None);
    }
    if bytes.is_empty() {
        return Ok(None);
    }
    if bytes.len() < 4 {
        return Err(LuminaError::Other(
            "extended clipboard header truncated".into(),
        ));
    }
    let flags = u32::from_be_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]);
    if flags & FLAG_CAPS != 0 || flags & FLAG_PROVIDE == 0 {
        return Ok(None);
    }

    let zlib_payload = &bytes[4..];
    let inflated =
        crate::encodings::capped_inflate(zlib_payload, MAX_CLIPBOARD_BYTES, "extended clipboard")?;

    let mut data = ExtendedClipboardData::default();
    let mut offset = 0usize;
    let mut format_bit = 0u32;
    while format_bit < 16 {
        if flags & (1 << format_bit) == 0 {
            format_bit += 1;
            continue;
        }
        if offset + 4 > inflated.len() {
            break;
        }
        let size = u32::from_be_bytes([
            inflated[offset],
            inflated[offset + 1],
            inflated[offset + 2],
            inflated[offset + 3],
        ]) as usize;
        offset += 4;
        if offset
            .checked_add(size)
            .is_none_or(|end| end > inflated.len())
        {
            return Err(LuminaError::Other(
                "extended clipboard payload truncated".into(),
            ));
        }
        let chunk = &inflated[offset..offset + size];
        offset += size;
        match format_bit {
            0 => {
                let trimmed = chunk.strip_suffix(&[0]).unwrap_or(chunk);
                data.text = Some(String::from_utf8_lossy(trimmed).to_string());
            }
            3 => {
                data.image_png = dib_to_png(chunk).ok();
            }
            _ => {}
        }
        format_bit += 1;
    }
    if data.text.is_none() && data.image_png.is_none() {
        Ok(None)
    } else {
        Ok(Some(data))
    }
}

fn encode_cut_text_message(payload: &[u8]) -> Result<Vec<u8>> {
    let payload_len = i32::try_from(payload.len()).map_err(|_| {
        LuminaError::Other("extended clipboard payload exceeds protocol length".into())
    })?;
    let length = -payload_len;
    let mut msg = vec![0u8; 8 + payload.len()];
    msg[0] = 6;
    msg[4..8].copy_from_slice(&length.to_be_bytes());
    msg[8..].copy_from_slice(payload);
    Ok(msg)
}

fn encode_extended_payload(flags: u32, sizes: &[u32], chunks: &[&[u8]]) -> Result<Vec<u8>> {
    let mut zlib_input = Vec::new();
    for chunk in chunks {
        let chunk_len = u32::try_from(chunk.len()).map_err(|_| {
            LuminaError::Other("extended clipboard chunk exceeds protocol length".into())
        })?;
        zlib_input.extend_from_slice(&chunk_len.to_be_bytes());
        zlib_input.extend_from_slice(chunk);
    }
    let mut encoder = ZlibEncoder::new(Vec::new(), Compression::default());
    if !zlib_input.is_empty() {
        encoder
            .write_all(&zlib_input)
            .map_err(|error| LuminaError::Other(error.to_string()))?;
    }
    let compressed = encoder
        .finish()
        .map_err(|error| LuminaError::Other(error.to_string()))?;

    let capacity = sizes
        .len()
        .checked_mul(4)
        .and_then(|sizes_bytes| sizes_bytes.checked_add(4))
        .and_then(|value| value.checked_add(compressed.len()))
        .ok_or_else(|| LuminaError::Other("extended clipboard size overflow".into()))?;
    let mut payload = Vec::with_capacity(capacity);
    payload.extend_from_slice(&flags.to_be_bytes());
    for size in sizes {
        payload.extend_from_slice(&size.to_be_bytes());
    }
    payload.extend_from_slice(&compressed);
    Ok(payload)
}

fn image_bytes_to_dib(bytes: &[u8], mime: Option<&str>) -> Result<Vec<u8>> {
    let format = match mime {
        Some(m) if m.contains("jpeg") || m.contains("jpg") => ImageFormat::Jpeg,
        Some(m) if m.contains("png") => ImageFormat::Png,
        _ => ImageFormat::Png,
    };
    let img = image::load_from_memory_with_format(bytes, format)
        .or_else(|_| image::load_from_memory(bytes))
        .map_err(|error| LuminaError::Other(error.to_string()))?;
    rgba_to_dib(&img)
}

fn dib_dimensions(width: u32, height: u32) -> Result<(usize, usize, usize)> {
    if width == 0 || height == 0 || width > 16_384 || height > 16_384 {
        return Err(LuminaError::Other("Unsupported DIB dimensions".into()));
    }
    let w = usize::try_from(width).map_err(|_| LuminaError::Other("DIB width overflow".into()))?;
    let h =
        usize::try_from(height).map_err(|_| LuminaError::Other("DIB height overflow".into()))?;
    let rgba_bytes = w
        .checked_mul(h)
        .and_then(|pixels| pixels.checked_mul(4))
        .ok_or_else(|| LuminaError::Other("DIB pixel size overflow".into()))?;
    if rgba_bytes > 64 * 1024 * 1024 {
        return Err(LuminaError::Other("DIB exceeds 64 MiB RGBA limit".into()));
    }
    let row_bytes = w
        .checked_mul(3)
        .and_then(|row| row.checked_add(3))
        .map(|row| row / 4 * 4)
        .ok_or_else(|| LuminaError::Other("DIB row size overflow".into()))?;
    Ok((w, h, row_bytes))
}

fn rgba_to_dib(img: &DynamicImage) -> Result<Vec<u8>> {
    let rgba = img.to_rgba8();
    let (w, h, row_bytes) = dib_dimensions(rgba.width(), rgba.height())?;
    let width = i32::try_from(w).map_err(|_| LuminaError::Other("DIB width overflow".into()))?;
    let height = i32::try_from(h).map_err(|_| LuminaError::Other("DIB height overflow".into()))?;
    let pixel_bytes = row_bytes
        .checked_mul(h)
        .ok_or_else(|| LuminaError::Other("DIB pixel size overflow".into()))?;
    let header_size = 40usize;
    let total = header_size
        .checked_add(pixel_bytes)
        .ok_or_else(|| LuminaError::Other("DIB size overflow".into()))?;
    let mut dib = vec![0u8; total];

    dib[0..4].copy_from_slice(&40i32.to_le_bytes());
    dib[4..8].copy_from_slice(&width.to_le_bytes());
    dib[8..12].copy_from_slice(&height.to_le_bytes());
    dib[12..14].copy_from_slice(&1u16.to_le_bytes());
    dib[14..16].copy_from_slice(&24u16.to_le_bytes());
    dib[20..24].copy_from_slice(
        &i32::try_from(pixel_bytes)
            .map_err(|_| LuminaError::Other("DIB pixel byte count overflow".into()))?
            .to_le_bytes(),
    );

    let pixels = rgba.as_raw();
    let mut offset = header_size;
    for y in (0..h).rev() {
        let row_start = y * w * 4;
        for x in 0..w {
            let i = row_start + x * 4;
            dib[offset] = pixels[i + 2];
            dib[offset + 1] = pixels[i + 1];
            dib[offset + 2] = pixels[i];
            offset += 3;
        }
        offset += row_bytes - w * 3;
    }
    Ok(dib)
}

fn dib_to_png(dib: &[u8]) -> Result<Vec<u8>> {
    if dib.len() < 40 {
        return Err(LuminaError::Other("DIB too small".into()));
    }
    let header = u32::from_le_bytes([dib[0], dib[1], dib[2], dib[3]]) as usize;
    if !(40..=dib.len()).contains(&header) {
        return Err(LuminaError::Other("Invalid DIB header size".into()));
    }
    let width = i32::from_le_bytes([dib[4], dib[5], dib[6], dib[7]]);
    let raw_height = i32::from_le_bytes([dib[8], dib[9], dib[10], dib[11]]);
    let planes = u16::from_le_bytes([dib[12], dib[13]]);
    let bpp = u16::from_le_bytes([dib[14], dib[15]]);
    let compression = u32::from_le_bytes([dib[16], dib[17], dib[18], dib[19]]);
    if width <= 0 || raw_height == 0 || raw_height == i32::MIN {
        return Err(LuminaError::Other("Unsupported DIB dimensions".into()));
    }
    if planes != 1 || compression != 0 || bpp != 24 {
        return Err(LuminaError::Other("Unsupported DIB format".into()));
    }
    let top_down = raw_height < 0;
    let height = raw_height.unsigned_abs();
    let (w, h, row_bytes) = dib_dimensions(width as u32, height)?;
    let needed = header
        .checked_add(
            row_bytes
                .checked_mul(h)
                .ok_or_else(|| LuminaError::Other("DIB pixel size overflow".into()))?,
        )
        .ok_or_else(|| LuminaError::Other("DIB size overflow".into()))?;
    if dib.len() < needed {
        return Err(LuminaError::Other("Truncated DIB".into()));
    }
    let mut rgba = vec![255u8; w * h * 4];
    for y in 0..h {
        let src_y = if top_down { y } else { h - 1 - y };
        let src_row = header + src_y * row_bytes;
        let dst_row = y * w * 4;
        for x in 0..w {
            let src = src_row + x * 3;
            let dst = dst_row + x * 4;
            rgba[dst] = dib[src + 2];
            rgba[dst + 1] = dib[src + 1];
            rgba[dst + 2] = dib[src];
        }
    }
    let img = image::RgbaImage::from_raw(width as u32, height, rgba)
        .ok_or_else(|| LuminaError::Other("Invalid DIB dimensions".into()))?;
    let mut out = Vec::new();
    DynamicImage::ImageRgba8(img)
        .write_to(&mut std::io::Cursor::new(&mut out), ImageFormat::Png)
        .map_err(|error| LuminaError::Other(error.to_string()))?;
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trip_text_provide() {
        let msg = encode_text_provide("hello").unwrap();
        let length = i32::from_be_bytes(msg[4..8].try_into().unwrap());
        assert!(length < 0);
        let parsed = parse_server_cut_text(length, &msg[8..]).unwrap().unwrap();
        assert_eq!(parsed.text.as_deref(), Some("hello"));
    }

    #[test]
    fn receive_enforces_advertised_clipboard_cap() {
        let flags = FLAG_TEXT | FLAG_PROVIDE;
        let text = vec![0u8; MAX_CLIPBOARD_BYTES + 1024];
        let mut zlib_input = (text.len() as u32).to_be_bytes().to_vec();
        zlib_input.extend_from_slice(&text);
        let mut encoder = ZlibEncoder::new(Vec::new(), Compression::default());
        encoder.write_all(&zlib_input).unwrap();
        let compressed = encoder.finish().unwrap();
        let mut payload = flags.to_be_bytes().to_vec();
        payload.extend_from_slice(&compressed);
        let length = -(payload.len() as i32);
        let error = parse_server_cut_text(length, &payload).unwrap_err();
        assert!(error.to_string().contains("exceeded"));
    }
    fn regression_dib(width: i32, raw_height: i32, header_size: u32, compression: u32) -> Vec<u8> {
        let mut dib = vec![0u8; header_size as usize + 8];
        dib[0..4].copy_from_slice(&header_size.to_le_bytes());
        dib[4..8].copy_from_slice(&width.to_le_bytes());
        dib[8..12].copy_from_slice(&raw_height.to_le_bytes());
        dib[12..14].copy_from_slice(&1u16.to_le_bytes());
        dib[14..16].copy_from_slice(&24u16.to_le_bytes());
        dib[16..20].copy_from_slice(&compression.to_le_bytes());
        dib
    }

    #[test]
    fn dib_rejects_overflow_dimensions_without_panicking() {
        let dib = regression_dib(715_827_883, i32::MIN, 40, 0);
        assert!(dib_to_png(&dib).is_err());
    }

    #[test]
    fn dib_rejects_nonzero_compression() {
        let dib = regression_dib(1, 1, 40, 1);
        assert!(dib_to_png(&dib).is_err());
    }

    #[test]
    fn top_down_dib_preserves_row_order() {
        let mut dib = regression_dib(1, -2, 40, 0);
        dib.truncate(48);
        // Rows are stored top-to-bottom for negative heights. First row red, second blue.
        dib[40..43].copy_from_slice(&[0, 0, 255]);
        dib[44..47].copy_from_slice(&[255, 0, 0]);
        let png = dib_to_png(&dib).unwrap();
        let image = image::load_from_memory(&png).unwrap().to_rgba8();
        assert_eq!(image.get_pixel(0, 0).0, [255, 0, 0, 255]);
        assert_eq!(image.get_pixel(0, 1).0, [0, 0, 255, 255]);
    }

    #[test]
    fn bitmap_v4_header_uses_header_size_as_pixel_offset() {
        let mut dib = regression_dib(1, 1, 108, 0);
        dib.truncate(112);
        dib[108..111].copy_from_slice(&[3, 2, 1]);
        let png = dib_to_png(&dib).unwrap();
        let image = image::load_from_memory(&png).unwrap().to_rgba8();
        assert_eq!(image.get_pixel(0, 0).0, [1, 2, 3, 255]);
    }
}
