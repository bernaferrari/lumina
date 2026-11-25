//! PNG/JPEG ↔ Windows CF_DIB conversion for RDP CLIPRDR.

use image::{DynamicImage, ImageFormat};
use lumina_core::error::{LuminaError, Result};

pub fn encode_image_as_dib(bytes: &[u8], mime: Option<&str>) -> Result<Vec<u8>> {
    let format = match mime {
        Some(m) if m.contains("jpeg") || m.contains("jpg") => ImageFormat::Jpeg,
        Some(m) if m.contains("png") => ImageFormat::Png,
        _ => ImageFormat::Png,
    };
    let img = image::load_from_memory_with_format(bytes, format)
        .or_else(|_| image::load_from_memory(bytes))
        .map_err(|e| LuminaError::Other(e.to_string()))?;
    rgba_to_dib(&img)
}

pub fn decode_dib_to_png(dib: &[u8]) -> Result<Vec<u8>> {
    let img = dib_to_rgba(dib)?;
    let mut out = Vec::new();
    img.write_to(&mut std::io::Cursor::new(&mut out), ImageFormat::Png)
        .map_err(|e| LuminaError::Other(e.to_string()))?;
    Ok(out)
}

fn rgba_to_dib(img: &DynamicImage) -> Result<Vec<u8>> {
    let rgba = img.to_rgba8();
    let width = rgba.width() as i32;
    let height = rgba.height() as i32;
    let row_bytes = ((width * 3 + 3) / 4) * 4;
    let pixel_bytes = (row_bytes * height) as usize;
    let header_size = 40usize;
    let mut dib = vec![0u8; header_size + pixel_bytes];

    dib[0..4].copy_from_slice(&40i32.to_le_bytes());
    dib[4..8].copy_from_slice(&width.to_le_bytes());
    dib[8..12].copy_from_slice(&height.to_le_bytes());
    dib[12..14].copy_from_slice(&1u16.to_le_bytes());
    dib[14..16].copy_from_slice(&24u16.to_le_bytes());
    dib[20..24].copy_from_slice(&(pixel_bytes as i32).to_le_bytes());

    let pixels = rgba.as_raw();
    let mut offset = header_size;
    for y in (0..height as usize).rev() {
        let row_start = y * width as usize * 4;
        for x in 0..width as usize {
            let i = row_start + x * 4;
            dib[offset] = pixels[i + 2];
            dib[offset + 1] = pixels[i + 1];
            dib[offset + 2] = pixels[i];
            offset += 3;
        }
        let pad = row_bytes as usize - width as usize * 3;
        offset += pad;
    }
    Ok(dib)
}

fn dib_to_rgba(dib: &[u8]) -> Result<DynamicImage> {
    if dib.len() < 40 {
        return Err(LuminaError::Other("DIB too small".into()));
    }
    let width = i32::from_le_bytes(dib[4..8].try_into().unwrap());
    let height = i32::from_le_bytes(dib[8..12].try_into().unwrap()).unsigned_abs();
    let bpp = u16::from_le_bytes(dib[14..16].try_into().unwrap());
    if width <= 0 || height == 0 || bpp != 24 {
        return Err(LuminaError::Other("Unsupported DIB format".into()));
    }
    let row_bytes = ((width * 3 + 3) / 4) * 4;
    let header = 40usize;
    let needed = header + row_bytes as usize * height as usize;
    if dib.len() < needed {
        return Err(LuminaError::Other("Truncated DIB".into()));
    }
    let mut rgba = vec![255u8; width as usize * height as usize * 4];
    for y in 0..height as usize {
        let src_y = height as usize - 1 - y;
        let src_row = header + src_y * row_bytes as usize;
        let dst_row = y * width as usize * 4;
        for x in 0..width as usize {
            let si = src_row + x * 3;
            let di = dst_row + x * 4;
            rgba[di] = dib[si + 2];
            rgba[di + 1] = dib[si + 1];
            rgba[di + 2] = dib[si];
            rgba[di + 3] = 255;
        }
    }
    Ok(DynamicImage::ImageRgba8(
        image::RgbaImage::from_raw(width as u32, height, rgba)
            .ok_or_else(|| LuminaError::Other("Invalid DIB dimensions".into()))?,
    ))
}

#[cfg(test)]
mod tests {
    use super::*;
    use image::{ImageBuffer, Rgba};

    fn make_png(width: u32, height: u32) -> Vec<u8> {
        let img = ImageBuffer::from_fn(width, height, |x, y| {
            Rgba([
                ((x * 53 + 17) % 256) as u8,
                ((y * 97 + 31) % 256) as u8,
                (((x + y) * 41 + 7) % 256) as u8,
                255,
            ])
        });
        let mut out = Vec::new();
        DynamicImage::ImageRgba8(img)
            .write_to(&mut std::io::Cursor::new(&mut out), ImageFormat::Png)
            .unwrap();
        out
    }

    #[test]
    fn png_dib_png_round_trip_preserves_pixels_across_unaligned_and_aligned_widths() {
        for (width, height) in [(1, 1), (3, 2), (4, 2), (5, 3)] {
            let original_png = make_png(width, height);
            let dib = encode_image_as_dib(&original_png, Some("image/png")).unwrap();
            let row_bytes = (width as usize * 3).next_multiple_of(4);
            assert_eq!(dib.len(), 40 + row_bytes * height as usize);

            let round_tripped_png = decode_dib_to_png(&dib).unwrap();
            let before = image::load_from_memory(&original_png).unwrap().to_rgba8();
            let after = image::load_from_memory(&round_tripped_png)
                .unwrap()
                .to_rgba8();
            assert_eq!(before.dimensions(), after.dimensions());
            assert_eq!(
                before.as_raw(),
                after.as_raw(),
                "pixel mismatch for {width}x{height} image"
            );
        }
    }

    #[test]
    fn encodes_png_with_explicit_none_and_fallback_mime_and_rejects_invalid() {
        let png = make_png(4, 3);

        let dib_png = encode_image_as_dib(&png, Some("image/png")).unwrap();
        let dib_none = encode_image_as_dib(&png, None).unwrap();
        let dib_unknown_mime = encode_image_as_dib(&png, Some("application/octet-stream")).unwrap();
        // Mismatched MIME hint falls back to format sniffing from bytes.
        let dib_mismatched_mime = encode_image_as_dib(&png, Some("image/jpeg")).unwrap();
        assert_eq!(dib_png, dib_none);
        assert_eq!(dib_png, dib_unknown_mime);
        assert_eq!(dib_png, dib_mismatched_mime);
        assert!(decode_dib_to_png(&dib_png).is_ok());

        // Corrupt bytes return an error regardless of MIME hint.
        assert!(encode_image_as_dib(b"not an image", Some("image/png")).is_err());
        assert!(encode_image_as_dib(b"not an image", Some("image/jpeg")).is_err());
        assert!(encode_image_as_dib(b"not an image", None).is_err());
    }

    #[test]
    fn decode_dib_rejects_short_unsupported_and_truncated_inputs() {
        assert!(decode_dib_to_png(&[0u8; 39]).is_err());

        let make_header = |width: i32, height: i32, bpp: u16, extra: usize| {
            let mut dib = vec![0u8; 40 + extra];
            dib[0..4].copy_from_slice(&40i32.to_le_bytes());
            dib[4..8].copy_from_slice(&width.to_le_bytes());
            dib[8..12].copy_from_slice(&height.to_le_bytes());
            dib[12..14].copy_from_slice(&1u16.to_le_bytes());
            dib[14..16].copy_from_slice(&bpp.to_le_bytes());
            dib
        };

        // Zero or negative width, zero height, unsupported bpp
        assert!(decode_dib_to_png(&make_header(0, 2, 24, 16)).is_err());
        assert!(decode_dib_to_png(&make_header(-2, 2, 24, 16)).is_err());
        assert!(decode_dib_to_png(&make_header(2, 0, 24, 16)).is_err());
        assert!(decode_dib_to_png(&make_header(2, 2, 32, 32)).is_err());
        assert!(decode_dib_to_png(&make_header(2, 2, 8, 32)).is_err());

        // 3x2 at 24bpp requires row_bytes = 12, pixel_bytes = 24. 23 bytes is truncated.
        assert!(decode_dib_to_png(&make_header(3, 2, 24, 23)).is_err());
        assert!(decode_dib_to_png(&make_header(3, 2, 24, 24)).is_ok());
        // Negative height (top-down DIB) with valid pixel buffer decodes without panic.
        assert!(decode_dib_to_png(&make_header(3, -2, 24, 24)).is_ok());
    }
}
