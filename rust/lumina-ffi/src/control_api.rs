//! Control-plane send helpers: input, clipboard, collab, audio, viewer video.

use std::sync::Arc;

use lumina_core::control::{
    AudioFramePayload, CollabCursorPayload, ControlMessage, StreamConfigPayload,
    ViewerVideoPayload,
};

use crate::engine::{dispatch_control_message, send_control_message, ENGINE};
use crate::errors::LuminaFfiError;
use crate::types::ClipboardCallback;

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

fn build_clipboard_payload(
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
