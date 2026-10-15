//! QUIC control-only session while video is published over MoQT.

use std::future::Future;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::Duration;

use tracing::{info, warn};

use crate::audit;
use crate::control;
use crate::power_action::{self, DisconnectPowerAction};
use crate::stream_runtime::StreamRuntimeConfig;
use crate::{check_session_timeouts, now_millis};

pub struct MoqControlSession {
    pub display_index: Arc<crate::display_selection::DisplaySelection>,
    pub stream_config: Arc<StreamRuntimeConfig>,
    pub on_disconnect: DisconnectPowerAction,
    pub session_id: String,
    pub audio_rx: tokio::sync::broadcast::Receiver<lumina_encode::EncodedAudioFrame>,
    pub max_session_millis: Option<u64>,
    pub idle_timeout_millis: Option<u64>,
    pub allow_power_actions: bool,
    pub permissions: control::HostPermissions,
    pub host_policy: control::HostPermissions,
}

/// Viewer opened only the Lumina control bidi stream (MOQ video on relay).
pub async fn stream_moq_control_only(
    connection: lumina_transport::quic::QuicConnection,
    session: MoqControlSession,
) -> lumina_core::error::Result<()> {
    let MoqControlSession {
        display_index,
        stream_config,
        on_disconnect,
        session_id,
        audio_rx,
        max_session_millis,
        idle_timeout_millis,
        allow_power_actions,
        permissions,
        host_policy,
    } = session;
    let control_stream = connection.accept_control_stream().await?;
    info!(
        "MOQ control channel from {} (video on MoQT relay)",
        connection.remote_address()
    );

    let session_start_millis = now_millis();
    // Shared with the control loop: every injected input refreshes this so the
    // idle-timeout policy measures real viewer activity, not wall-clock alone.
    let last_input = Arc::new(AtomicU64::new(session_start_millis));
    let control_last_input = last_input.clone();
    let control_session_id = session_id.clone();

    // Keep a handle for the timeout path below: closing the connection makes
    // the pinned control future's pending recv fail promptly instead of
    // hanging until the QUIC idle timeout.
    let control_fut = control::run_control_loop(
        control_stream,
        connection.clone(),
        display_index,
        stream_config,
        on_disconnect,
        control_session_id,
        audio_rx,
        control_last_input,
        allow_power_actions,
        // VPN is not offered on MOQ control-only sessions.
        false,
        permissions,
        host_policy,
        None,
        // MOQ control-only sessions carry no native video subscription on
        // this loop; a never-set stamp means no idle statement is relayed.
        Arc::new(std::sync::atomic::AtomicU64::new(0)),
        None,
    );
    tokio::pin!(control_fut);

    // Same 1s timeout ticker as stream_to_client: poll max-session / idle clocks
    // so MOQ control-only sessions cannot outlive the host policy.
    let enforce_timeouts = max_session_millis.is_some() || idle_timeout_millis.is_some();
    let mut timeout_ticker = tokio::time::interval(Duration::from_secs(1));
    timeout_ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    // The first tick fires immediately; consume it so a fresh session is not
    // evaluated against the clocks before control has started.
    timeout_ticker.tick().await;

    loop {
        if enforce_timeouts {
            // Poll-once with a noop waker: drains a control future that just
            // completed (its recv-error path already ran the disconnect
            // action) so a simultaneous policy timeout cannot fire it twice.
            // A Pending result is harmless — the next poll re-registers the
            // real waker.
            let mut cx = std::task::Context::from_waker(std::task::Waker::noop());
            match Future::poll(control_fut.as_mut(), &mut cx) {
                std::task::Poll::Ready(result) => return result,
                std::task::Poll::Pending => {}
            }

            if let Some(reason) = check_session_timeouts(
                session_start_millis,
                last_input.load(Ordering::Relaxed),
                max_session_millis,
                idle_timeout_millis,
            ) {
                warn!("disconnecting {session_id}: {reason}");
                audit::record_session_timeout(&session_id, reason);
                // Close the connection so the pinned control future's pending
                // recv fails promptly instead of hanging until the QUIC idle
                // timeout.
                connection.close(0, b"session timeout");
                power_action::execute(on_disconnect);
                break;
            }
        }

        tokio::select! {
            result = &mut control_fut => return result,
            _ = timeout_ticker.tick(), if enforce_timeouts => continue,
        }
    }

    Ok(())
}

#[cfg(test)]
mod control_framing_tests {
    //! A MOQ control-only session carries every desktop-control exchange
    //! (input, clipboard, file transfer, display/codec control) as
    //! `ControlMessage` frames over the QUIC bidi stream. These tests pin the
    //! framing end to end: construct → wire encode → decode → typed parse,
    //! plus rejection of corrupt and hostile frames, and the glue from a
    //! decoded stream-config message into the shared runtime config.

    use lumina_core::control::{
        ClipboardPayload, ControlMessage, StreamConfigPayload, MAX_CONTROL_PAYLOAD_BYTES,
        MSG_CLIPBOARD, MSG_FILE_CHUNK, MSG_INPUT, MSG_LIST_DISPLAYS, MSG_SELECT_DISPLAY,
        MSG_STREAM_CONFIG,
    };
    use lumina_encode::yuv::ColorMatrix;

    use crate::stream_runtime::StreamRuntimeConfig;

    fn tiny_png() -> Vec<u8> {
        let rgba = image::RgbaImage::from_pixel(2, 2, image::Rgba([9, 18, 27, 255]));
        let mut png = Vec::new();
        image::DynamicImage::ImageRgba8(rgba)
            .write_to(&mut std::io::Cursor::new(&mut png), image::ImageFormat::Png)
            .expect("encode png");
        png
    }

    fn roundtrip(message: &ControlMessage) -> ControlMessage {
        ControlMessage::decode(&message.encode()).expect("framing round-trip")
    }

    #[test]
    fn moq_control_messages_roundtrip_through_the_wire_framing() {
        let png = tiny_png();
        let image_payload = ClipboardPayload::image("image/png", &png).expect("image payload");
        let stream_config = StreamConfigPayload {
            max_width: 1920,
            max_height: 1080,
            bitrate_kbps: 8000,
            max_fps: 60,
            color_space: "display_p3".to_owned(),
        };

        let cases = vec![
            ControlMessage::clipboard_payload(&ClipboardPayload::text_only(
                "hello from the control-only viewer",
            )),
            ControlMessage::clipboard_payload(&image_payload),
            ControlMessage::stream_config(&stream_config),
            ControlMessage::select_display(1),
            ControlMessage::input(r#"{"type":"mouse_move","x":10,"y":20}"#),
            ControlMessage::list_displays(),
            // Binary framing: non-UTF-8 payload bytes must survive verbatim.
            ControlMessage::file_chunk("transfer-1", 65_536, &[0x00, 0x80, 0xFF, 0x7F], true),
        ];

        for message in &cases {
            let encoded = message.encode();
            // Byte layout: "LMNC" magic, kind byte, little-endian u32 length.
            assert_eq!(&encoded[..4], b"LMNC");
            assert_eq!(encoded[4], message.kind);
            assert_eq!(
                encoded[5..9],
                u32::try_from(message.payload.len())
                    .expect("test payloads fit u32")
                    .to_le_bytes()
            );
            assert_eq!(&encoded[9..], &message.payload[..]);

            assert_eq!(roundtrip(message), *message);
        }

        // Typed parsers see the exact input again after the wire round-trip.
        let clipboard = roundtrip(&ControlMessage::clipboard_payload(
            &ClipboardPayload::text_only("hi"),
        ));
        assert_eq!(clipboard.kind, MSG_CLIPBOARD);
        assert_eq!(
            clipboard.parse_clipboard().unwrap(),
            ClipboardPayload::text_only("hi")
        );

        let image_clipboard = roundtrip(&ControlMessage::clipboard_payload(&image_payload));
        assert_eq!(
            image_clipboard
                .parse_clipboard()
                .unwrap()
                .image_bytes()
                .unwrap(),
            png
        );

        let config_message = roundtrip(&ControlMessage::stream_config(&stream_config));
        assert_eq!(config_message.kind, MSG_STREAM_CONFIG);
        assert_eq!(config_message.parse_stream_config().unwrap(), stream_config);

        let display = roundtrip(&ControlMessage::select_display(1));
        assert_eq!(display.kind, MSG_SELECT_DISPLAY);
        assert_eq!(display.parse_select_display_index().unwrap(), 1);

        let input = roundtrip(&ControlMessage::input(r#"{"type":"key","key":"A"}"#));
        assert_eq!(input.kind, MSG_INPUT);
        assert_eq!(
            input.parse_input_json().unwrap(),
            r#"{"type":"key","key":"A"}"#
        );

        let listing = roundtrip(&ControlMessage::list_displays());
        assert_eq!(listing.kind, MSG_LIST_DISPLAYS);
        assert!(listing.payload.is_empty());
        assert_eq!(listing.encode().len(), 9, "empty payload is a bare header");

        let chunk = roundtrip(&ControlMessage::file_chunk(
            "transfer-1",
            65_536,
            &[0x00, 0x80, 0xFF, 0x7F],
            true,
        ));
        assert_eq!(chunk.kind, MSG_FILE_CHUNK);
        assert_eq!(
            chunk.parse_file_chunk().unwrap(),
            (
                "transfer-1".to_owned(),
                65_536,
                true,
                vec![0x00, 0x80, 0xFF, 0x7F]
            )
        );
    }

    #[test]
    fn framing_rejects_corrupt_and_hostile_frames() {
        let encoded = ControlMessage::clipboard("x").encode();

        // Truncated header.
        assert!(ControlMessage::decode(&encoded[..8]).is_err());
        // Wrong magic.
        let mut bad_magic = encoded.clone();
        bad_magic[0] = b'X';
        assert!(ControlMessage::decode(&bad_magic).is_err());
        // Truncated payload and trailing garbage.
        assert!(ControlMessage::decode(&encoded[..encoded.len() - 1]).is_err());
        let mut trailing = encoded.clone();
        trailing.push(0);
        assert!(ControlMessage::decode(&trailing).is_err());
        // Declared length over the payload cap is refused before allocating.
        let mut oversize = Vec::new();
        oversize.extend_from_slice(b"LMNC");
        oversize.push(MSG_CLIPBOARD);
        oversize.extend_from_slice(
            &u32::try_from(MAX_CONTROL_PAYLOAD_BYTES + 1)
                .expect("cap fits u32")
                .to_le_bytes(),
        );
        assert!(ControlMessage::decode(&oversize).is_err());
    }

    #[test]
    fn decoded_stream_config_drives_the_shared_runtime_config() {
        let payload = StreamConfigPayload {
            max_width: 100,
            max_height: 50,
            bitrate_kbps: 500,
            max_fps: 0,
            color_space: "DISPLAY_P3".to_owned(),
        };
        let decoded = roundtrip(&ControlMessage::stream_config(&payload));
        let parsed = decoded.parse_stream_config().unwrap();

        let runtime = StreamRuntimeConfig::new(640, 360, 1000, 30, "bt709");
        runtime.apply(
            parsed.max_width,
            parsed.max_height,
            parsed.bitrate_kbps,
            parsed.max_fps,
            &parsed.color_space,
        );
        // Floors clamp hostile-low values; unsupported wide color retains SDR.
        assert_eq!(runtime.snapshot(), (320, 240, 1000, 1, ColorMatrix::Bt709));
    }
}
