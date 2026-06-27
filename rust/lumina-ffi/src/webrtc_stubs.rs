//! WebRTC no-op stubs when the `webrtc` feature is disabled.

use crate::errors::LuminaFfiError;
use crate::types::{
    AudioCallback, ChatCallback, ClipboardCallback, CollabCallback, EncodedPacketCallback,
    FileTransferCallback, FrameCallback, MetricsCallback,
};

#[uniffi::export]
fn webrtc_connect_host(
    _signaling_url: String,
    _session_id: String,
    _session_token: Option<String>,
    _stun_url: Option<String>,
) -> Result<(), LuminaFfiError> {
    Err(LuminaFfiError::Transport)
}

#[uniffi::export]
fn webrtc_connect_viewer(
    _signaling_url: String,
    _session_id: String,
    _session_token: Option<String>,
    _cert_path: String,
    _stun_url: Option<String>,
) -> Result<(), LuminaFfiError> {
    Err(LuminaFfiError::Transport)
}

#[uniffi::export]
fn webrtc_disconnect() {}

#[uniffi::export]
fn webrtc_is_connected() -> bool {
    false
}

#[uniffi::export]
fn webrtc_send_input(_serialized: String) -> Result<(), LuminaFfiError> {
    Err(LuminaFfiError::Transport)
}

#[uniffi::export]
fn webrtc_start_frame_pump(
    _frame_callback: Box<dyn FrameCallback>,
    _metrics_callback: Box<dyn MetricsCallback>,
) {
}

#[uniffi::export]
fn webrtc_start_encoded_frame_pump(
    _callback: Box<dyn EncodedPacketCallback>,
    _metrics_callback: Box<dyn MetricsCallback>,
) {
}

#[uniffi::export]
fn webrtc_start_control_pump(
    _clipboard_callback: Box<dyn ClipboardCallback>,
    _file_callback: Box<dyn FileTransferCallback>,
    _collab_callback: Box<dyn CollabCallback>,
    _audio_callback: Box<dyn AudioCallback>,
    _chat_callback: Box<dyn ChatCallback>,
) {
}
