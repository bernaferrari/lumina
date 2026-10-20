//! Control channel: the `LMNC` frame decoder, the post-AEAD record decode
//! (including the bounded companion-reply inflate), and every typed payload
//! parser a peer can reach by choosing the message kind.
#![no_main]

use libfuzzer_sys::fuzz_target;
use lumina_core::control::{ControlMessage, ControlPhase};

fuzz_target!(|data: &[u8]| {
    if let Ok(message) = ControlMessage::decode(data) {
        // Framing is canonical: a decoded frame re-encodes byte for byte.
        assert_eq!(message.encode(), data);
        exercise(&message);
    }
    // Phase-checked decode: anything it accepts is a frame of that phase,
    // within that phase's size limit.
    for phase in [ControlPhase::PreAuthentication, ControlPhase::Authenticated] {
        if let Ok(message) = ControlMessage::decode_in(data, phase) {
            assert!(phase.permits(message.kind));
            assert!(message.payload.len() <= phase.max_payload());
        }
    }
    for companion_deflate in [false, true] {
        if let Ok(message) = lumina_transport::decode_control_plaintext(data, companion_deflate) {
            exercise(&message);
        }
    }
    // Unframed: first byte is the kind, the rest is the payload, so the typed
    // parsers see payload bytes without the fuzzer having to forge a header.
    if let Some((&kind, payload)) = data.split_first() {
        exercise(&ControlMessage {
            kind,
            payload: payload.to_vec(),
        });
    }
});

/// Every typed parser runs regardless of kind: hosts and viewers dispatch on
/// the kind byte, which the peer controls.
fn exercise(message: &ControlMessage) {
    if let Ok(clipboard) = message.parse_clipboard() {
        let _ = clipboard.image_bytes();
        let _ = clipboard.has_image();
    }
    let _ = message.parse_companion_response();
    let _ = message.parse_display_list();
    let _ = message.parse_select_display_index();
    let _ = message.parse_file_start();
    let _ = message.parse_file_ack();
    let _ = message.parse_collab_cursor();
    let _ = message.parse_collab_participant();
    let _ = message.parse_audio_frame();
    let _ = message.parse_viewer_video();
    let _ = message.parse_stream_config();
    let _ = message.parse_input_json();
    let _ = message.parse_scroll_dir();
    let _ = message.parse_power_action();
    let _ = message.parse_chat();
    let _ = message.parse_whiteboard();
    let _ = message.parse_list_dir();
    let _ = message.parse_dir_list();
    let _ = message.parse_file_download_request();
    let _ = message.parse_file_chunk();
    let _ = message.parse_viewer_waiting();
    let _ = message.parse_permission_request();
    let _ = message.parse_permission_response();
    let _ = message.parse_session_transfer();
    let _ = message.parse_vpn_config();
    if let Ok(response) = message.parse_file_transfer_response() {
        let _ = response.is_terminal();
    }
    let _ = message.parse_file_transfer_cancel();
    let _ = message.parse_folder_request();
    let _ = message.parse_folder_response();
}
