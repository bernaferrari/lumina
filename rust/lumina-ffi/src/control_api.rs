//! Control-plane payload validation and dispatch helpers shared by owned
//! viewer sessions and receive pumps.

use std::sync::Arc;

use crate::errors::LuminaFfiError;
use crate::types::{ClipboardCallback, LuminaVideoFrame};

pub(crate) fn build_clipboard_payload(
    text: Option<String>,
    mime_type: Option<String>,
    image_data: Option<Vec<u8>>,
) -> Result<lumina_core::control::ClipboardPayload, LuminaFfiError> {
    use lumina_core::control::ClipboardPayload;

    let trimmed_text = text.unwrap_or_default().trim().to_owned();
    let image_bytes = image_data.filter(|bytes| !bytes.is_empty());
    let mime = mime_type.filter(|value| !value.is_empty());

    if let Some(bytes) = image_bytes.as_deref() {
        if let Some(payload) =
            ClipboardPayload::image(mime.unwrap_or_else(|| "image/png".into()), bytes)
        {
            if trimmed_text.is_empty() {
                return Ok(payload);
            }
            return Ok(ClipboardPayload {
                text: trimmed_text,
                mime_type: payload.mime_type,
                image_base64: payload.image_base64,
            });
        }
        return Err(LuminaFfiError::Transport);
    }

    if trimmed_text.is_empty() {
        return Err(LuminaFfiError::Transport);
    }

    Ok(ClipboardPayload::text_only(trimmed_text))
}

pub(crate) fn dispatch_clipboard_payload(
    callback: &Arc<dyn ClipboardCallback>,
    payload: lumina_core::control::ClipboardPayload,
) {
    if let Some(bytes) = payload.image_bytes()
        && !bytes.is_empty()
    {
        callback.on_clipboard_image(
            payload.mime_type.unwrap_or_else(|| "image/png".into()),
            bytes,
        );
    }
    if !payload.text.is_empty() {
        callback.on_clipboard(payload.text);
    }
}

pub(crate) fn validate_screenshot_frame(frame: &LuminaVideoFrame) -> Result<(), LuminaFfiError> {
    let row_bytes = frame
        .width
        .checked_mul(4)
        .ok_or(LuminaFfiError::NotInitialized)?;
    let required = (frame.stride as usize)
        .checked_mul(frame.height as usize)
        .ok_or(LuminaFfiError::NotInitialized)?;
    if frame.width == 0
        || frame.height == 0
        || frame.stride < row_bytes
        || frame.data.len() < required
    {
        return Err(LuminaFfiError::NotInitialized);
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn screenshot_layout_accepts_padded_rgba_and_rejects_incomplete_or_encoded_data() {
        let mut frame = LuminaVideoFrame {
            width: 2,
            height: 2,
            timestamp_us: 123,
            stride: 12,
            data: vec![17; 24],
        };
        assert!(validate_screenshot_frame(&frame).is_ok());
        frame.data.pop();
        assert!(validate_screenshot_frame(&frame).is_err());
        frame.data.push(17);
        frame.stride = 0;
        assert!(validate_screenshot_frame(&frame).is_err());
        frame.stride = 4;
        assert!(validate_screenshot_frame(&frame).is_err());
        frame.width = u32::MAX;
        assert!(validate_screenshot_frame(&frame).is_err());
    }

    #[test]
    fn clipboard_payload_text_is_trimmed() {
        let payload =
            build_clipboard_payload(Some("  hello ".into()), None, None).expect("payload");
        assert_eq!(payload.text, "hello");
        assert_eq!(payload.mime_type, None);
        assert_eq!(payload.image_base64, None);
    }

    #[test]
    fn clipboard_payload_rejects_empty_and_oversized_image() {
        assert!(build_clipboard_payload(None, None, None).is_err());
        assert!(build_clipboard_payload(Some("   ".into()), None, None).is_err());
        let oversized = vec![0u8; lumina_core::control::ClipboardPayload::MAX_IMAGE_BYTES + 1];
        assert!(build_clipboard_payload(None, Some("image/png".into()), Some(oversized)).is_err());
    }

    #[test]
    fn clipboard_payload_image_keeps_text_caption() {
        let png = vec![0x89u8, b'P', b'N', b'G'];
        let payload = build_clipboard_payload(Some("caption".into()), None, Some(png.clone()))
            .expect("payload");
        assert_eq!(payload.text, "caption");
        assert_eq!(payload.mime_type.as_deref(), Some("image/png"));
        assert_eq!(payload.image_bytes().as_deref(), Some(png.as_slice()));
    }
}
