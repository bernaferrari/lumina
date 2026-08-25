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
