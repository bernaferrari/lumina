//! Control-plane send helpers: input, clipboard, collab, audio, viewer video.

use std::sync::Arc;

use lumina_core::control::{
    AudioFramePayload, CollabCursorPayload, ControlMessage, SessionTransferPayload,
    StreamConfigPayload, ViewerVideoPayload,
};

use crate::engine::{dispatch_control_message, send_control_message, ENGINE};
use crate::errors::LuminaFfiError;
use crate::types::{ClipboardCallback, LuminaVideoFrame};

/// Send Unicode text to the remote host (virtual keyboard / IME).
#[uniffi::export]
pub fn send_text_input(text: String) -> Result<(), LuminaFfiError> {
    let payload = serde_json::json!({ "type": "text", "text": text }).to_string();
    send_input(payload)
}

#[uniffi::export]
pub fn send_input(serialized: String) -> Result<(), LuminaFfiError> {
    dispatch_control_message(ControlMessage::input(&serialized))
}

#[uniffi::export]
pub fn send_curtain(enabled: bool) -> Result<(), LuminaFfiError> {
    dispatch_control_message(ControlMessage::curtain(enabled))
}

/// Request a remote power action on the host. `action` is `"reboot"`,
/// `"shutdown"`, `"lock"`, or `"logoff"`. The host runs the matching system
/// command only when it was started with `--allow-power-actions`; otherwise the
/// request is denied, audited, and a denial is sent back over chat. Unknown
/// actions are dropped by the host.
#[uniffi::export]
pub fn send_power_action(action: String) -> Result<(), LuminaFfiError> {
    dispatch_control_message(ControlMessage::power_action(&action))
}

/// Notify the host that the active session is being transferred (handed off)
/// to another operator. The host surfaces a dialog to the current operator and
/// logs the handoff in its audit trail. The relay coordinates the actual
/// connection handoff via its pending-session mechanism; this message is the
/// in-band notification so the host/operator is aware in real time.
#[uniffi::export]
pub fn send_session_transfer(
    transfer_id: String,
    from_device: String,
    to_device: String,
    message: Option<String>,
) -> Result<(), LuminaFfiError> {
    dispatch_control_message(ControlMessage::session_transfer(&SessionTransferPayload {
        transfer_id,
        from_device,
        to_device,
        message,
    }))
}

/// Toggle reverse (natural) scroll direction on the remote host.
///
/// When enabled, the host negates vertical scroll delta before injecting, so a
/// viewer with natural scrolling can drive a host set to classic scroll (or
/// vice-versa) without the two feeling inverted.
#[uniffi::export]
pub fn set_reverse_scroll(enabled: bool) -> Result<(), LuminaFfiError> {
    dispatch_control_message(ControlMessage::set_scroll_dir(enabled))
}

#[uniffi::export]
pub fn send_stream_config(
    max_width: u32,
    max_height: u32,
    bitrate_kbps: u32,
    max_fps: u32,
    color_space: String,
) -> Result<(), LuminaFfiError> {
    dispatch_control_message(ControlMessage::stream_config(&StreamConfigPayload {
        max_width,
        max_height,
        bitrate_kbps,
        max_fps,
        color_space,
    }))
}

#[uniffi::export]
pub fn send_clipboard(text: String) -> Result<(), LuminaFfiError> {
    dispatch_control_message(ControlMessage::clipboard(text))
}

#[uniffi::export]
pub fn send_clipboard_payload(
    text: Option<String>,
    mime_type: Option<String>,
    image_data: Option<Vec<u8>>,
) -> Result<(), LuminaFfiError> {
    let payload = build_clipboard_payload(text, mime_type, image_data)?;
    dispatch_control_message(ControlMessage::clipboard_payload(&payload))
}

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
    if let Some(bytes) = payload.image_bytes() {
        if !bytes.is_empty() {
            callback.on_clipboard_image(
                payload.mime_type.unwrap_or_else(|| "image/png".into()),
                bytes,
            );
        }
    }
    if !payload.text.is_empty() {
        callback.on_clipboard(payload.text);
    }
}

#[uniffi::export]
pub fn send_collab_cursor(
    participant_id: String,
    name: String,
    x: f32,
    y: f32,
    active: bool,
) -> Result<(), LuminaFfiError> {
    dispatch_control_message(ControlMessage::collab_cursor(&CollabCursorPayload {
        participant_id,
        name,
        x,
        y,
        active,
    }))
}

#[uniffi::export]
pub fn send_viewer_video(
    width: u32,
    height: u32,
    timestamp_us: u64,
    keyframe: bool,
    payload: Vec<u8>,
) -> Result<(), LuminaFfiError> {
    let (runtime, control) = {
        let state = ENGINE.lock();
        let runtime = state
            .runtime
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let control = state
            .control_stream
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        (runtime, control)
    };
    send_control_message(
        &runtime,
        &control,
        ControlMessage::viewer_video(&ViewerVideoPayload {
            width,
            height,
            timestamp_us,
            keyframe,
            payload,
        }),
    )
}

#[uniffi::export]
pub fn start_audio() {
    ENGINE.lock().audio_enabled = true;
}

#[uniffi::export]
pub fn stop_audio() {
    ENGINE.lock().audio_enabled = false;
}

#[uniffi::export]
pub fn send_audio(samples: Vec<u8>) -> Result<(), LuminaFfiError> {
    if !ENGINE.lock().audio_enabled {
        return Ok(());
    }
    let timestamp_us = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|duration| duration.as_micros() as u64)
        .unwrap_or(0);
    dispatch_control_message(ControlMessage::audio_frame(&AudioFramePayload {
        timestamp_us,
        sample_rate: 48_000,
        channels: 1,
        samples,
    }))
}

/// Send an in-session chat message to the remote host.
///
/// `from_host` is `false` because the viewer originates the message; the host
/// flips it when relaying chat back so each side knows the sender.
#[uniffi::export]
pub fn send_chat(text: String) -> Result<(), LuminaFfiError> {
    dispatch_control_message(ControlMessage::chat(text, false))
}
/// Send whiteboard/annotation strokes to the remote host.
///
/// `paths_json` is a JSON array of `WhiteboardPath` objects produced by the
/// viewer overlay. It is parsed (validated) here so malformed strokes are
/// dropped at the FFI boundary; on success the host receives the message and
/// relays it to other viewers so annotations stay in sync across participants.
#[uniffi::export]
pub fn send_whiteboard(paths_json: String) -> Result<(), LuminaFfiError> {
    let paths: Vec<lumina_core::control::WhiteboardPath> =
        serde_json::from_str(&paths_json).map_err(|_| LuminaFfiError::Transport)?;
    dispatch_control_message(ControlMessage::whiteboard(&paths))
}

/// Request a switch of sides (reverse control).
///
/// Sends [`MSG_SWITCH_SIDES`] to the remote peer and, on success, flips this
/// viewer's input-direction flag so subsequent *incoming* input messages are
/// applied locally instead of being ignored. The host flips its own flag on
/// receipt and stops injecting input locally. Calling again flips both back.
#[uniffi::export]
pub fn request_switch_sides() -> Result<(), LuminaFfiError> {
    dispatch_control_message(ControlMessage::switch_sides())?;
    let mut state = ENGINE.lock();
    state.switched_sides = !state.switched_sides;
    Ok(())
}

/// Whether reverse control is currently active on this viewer — i.e. whether
/// incoming input is being applied locally. Mirrors the flag flipped by
/// [`request_switch_sides`] / [`MSG_SWITCH_SIDES`].
#[uniffi::export]
pub fn is_switched_sides() -> bool {
    ENGINE.lock().switched_sides
}

/// Capture the most recently decoded video frame as a screenshot.
///
/// Returns a [`LuminaVideoFrame`] whose `data` holds PNG-encoded bytes (with
/// `stride == 0` to denote compression) when the PNG encoder succeeds;
/// otherwise the raw RGBA buffer with `stride == width * 4`. Requires the
/// software-decode frame pump to have produced at least one frame — the
/// encoded-packet-only path has no decoded buffer to snapshot.
#[uniffi::export]
pub fn capture_screenshot() -> Result<LuminaVideoFrame, LuminaFfiError> {
    let frame = ENGINE
        .lock()
        .last_frame
        .as_ref()
        .map(|arc| (**arc).clone())
        .ok_or(LuminaFfiError::NotInitialized)?;
    if frame.data.is_empty() || frame.stride == 0 {
        return Err(LuminaFfiError::NotInitialized);
    }
    Ok(encode_screenshot_png(frame))
}

/// Encode an RGBA [`LuminaVideoFrame`] to PNG when its layout is a tight
/// `width * 4` stride; fall back to the raw frame on any mismatch.
fn encode_screenshot_png(frame: LuminaVideoFrame) -> LuminaVideoFrame {
    let tight_stride = frame.width.wrapping_mul(4);
    if frame.stride != tight_stride
        || frame.data.len() != (frame.width as usize) * (frame.height as usize) * 4
    {
        return frame;
    }
    let Some(image) = image::RgbaImage::from_raw(frame.width, frame.height, frame.data.clone())
    else {
        return frame;
    };
    let mut png = Vec::new();
    if image
        .write_to(&mut std::io::Cursor::new(&mut png), image::ImageFormat::Png)
        .is_err()
    {
        return frame;
    }
    LuminaVideoFrame {
        width: frame.width,
        height: frame.height,
        timestamp_us: frame.timestamp_us,
        data: png,
        stride: 0,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn encodes_rgba_frame_to_png() {
        // 2x2 opaque-red RGBA frame, tight stride (width * 4).
        let pixel = [0xff, 0x00, 0x00, 0xff];
        let data = pixel.repeat(4);
        let frame = LuminaVideoFrame {
            width: 2,
            height: 2,
            timestamp_us: 123,
            data: data.clone(),
            stride: 8,
        };
        let encoded = encode_screenshot_png(frame);
        assert_eq!(encoded.stride, 0, "PNG path sets stride sentinel to 0");
        assert_eq!(encoded.width, 2);
        assert_eq!(encoded.height, 2);
        assert_eq!(encoded.timestamp_us, 123);
        // PNG signature header.
        assert_eq!(&encoded.data[..8], b"\x89PNG\r\n\x1a\n");
        // Decode the PNG back and confirm pixels survive the round trip.
        let decoded = image::load_from_memory_with_format(&encoded.data, image::ImageFormat::Png)
            .expect("decode png")
            .to_rgba8();
        assert_eq!(decoded.dimensions(), (2, 2));
        assert_eq!(decoded.into_raw(), data);
    }

    #[test]
    fn falls_back_to_raw_rgba_on_stride_mismatch() {
        let frame = LuminaVideoFrame {
            width: 2,
            height: 2,
            timestamp_us: 0,
            data: vec![0u8; 16],
            stride: 12, // != width * 4
        };
        let out = encode_screenshot_png(frame.clone());
        assert_eq!(out.stride, 12);
        assert_eq!(out.data, frame.data);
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
