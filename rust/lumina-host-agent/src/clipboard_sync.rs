use std::borrow::Cow;
use std::collections::hash_map::DefaultHasher;
use std::hash::{Hash, Hasher};
use std::io::Cursor;

use arboard::{Clipboard, ImageData};
use image::{DynamicImage, ImageFormat};
use lumina_core::control::ClipboardPayload;
use tracing::warn;

pub(crate) struct ClipboardSyncState {
    pub last_host_text: Option<String>,
    pub last_viewer_text: Option<String>,
    pub last_host_image_hash: Option<u64>,
    pub last_viewer_image_hash: Option<u64>,
}

pub(crate) fn hash_bytes(bytes: &[u8]) -> u64 {
    let mut hasher = DefaultHasher::new();
    bytes.hash(&mut hasher);
    hasher.finish()
}

pub(crate) fn read_host_clipboard_text() -> Option<String> {
    match Clipboard::new() {
        Ok(mut clipboard) => clipboard
            .get_text()
            .ok()
            .map(|text| text.trim().to_owned())
            .filter(|text| !text.is_empty()),
        Err(error) => {
            warn!("clipboard unavailable: {error}");
            None
        }
    }
}

pub(crate) fn read_host_clipboard_image() -> Option<ClipboardPayload> {
    let mut clipboard = Clipboard::new().ok()?;
    let image = clipboard.get_image().ok()?;
    let png = rgba_to_png(&image)?;
    match ClipboardPayload::image("image/png", &png) {
        Some(payload) => Some(payload),
        None => {
            warn!(
                size_bytes = png.len(),
                max = ClipboardPayload::MAX_IMAGE_BYTES,
                "host clipboard image too large for control channel; skipping"
            );
            None
        }
    }
}

pub(crate) fn set_host_clipboard(payload: &ClipboardPayload) {
    if let Some(bytes) = payload.image_bytes() {
        if let Some(mime) = payload.mime_type.as_deref() {
            set_host_clipboard_image(mime, &bytes);
        }
    }
    if !payload.text.is_empty() {
        set_host_clipboard_text(&payload.text);
    }
}

pub(crate) fn set_host_clipboard_text(text: &str) {
    match Clipboard::new() {
        Ok(mut clipboard) => {
            if let Err(error) = clipboard.set_text(text.to_owned()) {
                warn!("failed to set host clipboard text: {error}");
            }
        }
        Err(error) => warn!("clipboard unavailable: {error}"),
    }
}

fn set_host_clipboard_image(mime_type: &str, bytes: &[u8]) {
    let Some(image_data) = decode_image_for_clipboard(mime_type, bytes) else {
        warn!("unsupported clipboard image mime type: {mime_type}");
        return;
    };
    match Clipboard::new() {
        Ok(mut clipboard) => {
            if let Err(error) = clipboard.set_image(image_data) {
                warn!("failed to set host clipboard image: {error}");
            }
        }
        Err(error) => warn!("clipboard unavailable: {error}"),
    }
}

fn rgba_to_png(image: &ImageData) -> Option<Vec<u8>> {
    let dynamic = DynamicImage::ImageRgba8(image::RgbaImage::from_raw(
        image.width as u32,
        image.height as u32,
        image.bytes.to_vec(),
    )?);
    let mut output = Vec::new();
    dynamic
        .write_to(&mut Cursor::new(&mut output), ImageFormat::Png)
        .ok()?;
    Some(output)
}

fn decode_image_for_clipboard(mime_type: &str, bytes: &[u8]) -> Option<ImageData<'static>> {
    let dynamic = match mime_type {
        "image/png" => image::load_from_memory_with_format(bytes, ImageFormat::Png).ok(),
        "image/jpeg" | "image/jpg" => {
            image::load_from_memory_with_format(bytes, ImageFormat::Jpeg).ok()
        }
        "image/gif" => image::load_from_memory_with_format(bytes, ImageFormat::Gif).ok(),
        "image/webp" => image::load_from_memory_with_format(bytes, ImageFormat::WebP).ok(),
        _ => image::load_from_memory(bytes).ok(),
    }?;
    let rgba = dynamic.to_rgba8();
    Some(ImageData {
        width: rgba.width() as usize,
        height: rgba.height() as usize,
        bytes: Cow::Owned(rgba.into_raw()),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Deterministic RGBA fixture: distinct channels per pixel with alpha
    /// sweeping the full 0..=255 range, at odd (non-power-of-two) sizes.
    fn sample_image(width: usize, height: usize) -> ImageData<'static> {
        let mut bytes = Vec::with_capacity(width * height * 4);
        for y in 0..height {
            for x in 0..width {
                let index = (y * width + x) * 4;
                bytes.extend_from_slice(&[
                    (x * 37 + 1) as u8,
                    (y * 53 + 2) as u8,
                    ((x + y) * 11 + 3) as u8,
                    (index % 256) as u8,
                ]);
            }
        }
        ImageData {
            width,
            height,
            bytes: Cow::Owned(bytes),
        }
    }

    #[test]
    fn rgba_to_png_round_trips_pixel_exact() {
        let image = sample_image(7, 5);
        let png = rgba_to_png(&image).expect("rgba encodes to png");

        // Real PNG bytes: magic header, then decodable back to identical RGBA.
        assert_eq!(&png[..8], &[0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A]);
        let decoded = image::load_from_memory(&png)
            .expect("png decodes")
            .to_rgba8();
        assert_eq!(decoded.width() as usize, image.width);
        assert_eq!(decoded.height() as usize, image.height);
        assert_eq!(decoded.into_raw().as_slice(), image.bytes.as_ref());
    }

    #[test]
    fn clipboard_decode_restores_the_host_png() {
        let image = sample_image(3, 4);
        let png = rgba_to_png(&image).expect("rgba encodes to png");

        // Viewer side: set_host_clipboard_image decodes by mime type.
        let restored = decode_image_for_clipboard("image/png", &png).expect("png decodes");
        assert_eq!(restored.width, image.width);
        assert_eq!(restored.height, image.height);
        assert_eq!(restored.bytes.as_ref(), image.bytes.as_ref());

        // Unknown mimes fall back to format sniffing, which still finds the PNG.
        let sniffed =
            decode_image_for_clipboard("application/octet-stream", &png).expect("sniffed png");
        assert_eq!(sniffed.bytes.as_ref(), image.bytes.as_ref());
    }

    #[test]
    fn rgba_to_png_rejects_mismatched_buffers() {
        // Buffer shorter than width*height*4 cannot form an image.
        let image = ImageData {
            width: 2,
            height: 2,
            bytes: Cow::Owned(vec![0u8; 3]),
        };
        assert!(rgba_to_png(&image).is_none());
    }

    #[test]
    fn clipboard_decode_rejects_garbage_bytes() {
        assert!(decode_image_for_clipboard("image/png", b"definitely not a png").is_none());
    }
}
