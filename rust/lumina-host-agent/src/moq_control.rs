//! QUIC control-only session while video is published over MoQT.

use std::sync::Arc;

use tracing::info;

use crate::control;
use crate::control_transport::QuicControl;
use crate::power_action::DisconnectPowerAction;
use crate::session_limits::SessionLimitPolicy;
use crate::stream_runtime::StreamRuntimeConfig;

pub struct MoqControlSession {
    pub display_index: Arc<crate::display_selection::DisplaySelection>,
    pub stream_config: Arc<StreamRuntimeConfig>,
    pub on_disconnect: DisconnectPowerAction,
    pub session_id: String,
    pub audio_rx: tokio::sync::broadcast::Receiver<lumina_encode::EncodedAudioFrame>,
    pub limits: SessionLimitPolicy,
    pub allow_power_actions: bool,
    pub permissions: control::HostPermissions,
    pub host_policy: control::HostPermissions,
}

/// Viewer opened only the Lumina control bidi stream (MOQ video on relay).
/// Session limits, input activity and permissions are enforced by the shared
/// dispatcher exactly as for direct and relay viewers.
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
        limits,
        allow_power_actions,
        permissions,
        host_policy,
    } = session;
    // The limit clocks start at connection admission, like direct sessions.
    let limits = limits.start_now();
    let control_stream = connection.accept_control_stream().await?;
    info!(
        "MOQ control channel from {} (video on MoQT relay)",
        connection.remote_address()
    );
    control::run_control_loop(
        QuicControl::new(control_stream, connection),
        control::ControlSession {
            display_index,
            stream_config,
            on_disconnect,
            session_id,
            audio_rx,
            limits,
            allow_power_actions,
            // VPN is not offered on MOQ control-only sessions.
            enable_vpn: false,
            permissions,
            host_policy,
            companion_media: None,
            // MOQ control-only sessions carry no native video subscription on
            // this loop; a never-set stamp means no idle statement is relayed.
            desktop_idle_signal: Arc::new(std::sync::atomic::AtomicU64::new(0)),
            cursor_rx: None,
        },
    )
    .await
}

#[cfg(test)]
mod limit_tests {
    use super::*;
    use lumina_core::control::ControlMessage;
    use lumina_transport::{tls, QuicConfig, QuicServer};

    fn no_permissions() -> control::HostPermissions {
        control::HostPermissions {
            view: false,
            input: false,
            clipboard: false,
            files: false,
            app_launch: false,
            theme: false,
            system: false,
            admin: false,
        }
    }

    /// The real MoQ control-only accept path, over a real QUIC connection.
    async fn moq_session_closes_with(limits: SessionLimitPolicy) -> quinn::ConnectionError {
        let _ = rustls::crypto::ring::default_provider().install_default();
        let server = QuicServer::new(QuicConfig {
            bind_addr: "127.0.0.1:0".parse().unwrap(),
            ..QuicConfig::default()
        })
        .unwrap();
        let mut endpoint = quinn::Endpoint::client("127.0.0.1:0".parse().unwrap()).unwrap();
        endpoint.set_default_client_config(
            tls::client_config_from_cert_with_transport(
                &server.identity().cert(),
                tls::transport_config(false, 30_000),
            )
            .unwrap(),
        );
        let (host, viewer) = tokio::join!(
            server.accept(),
            endpoint
                .connect(server.local_addr().unwrap(), "lumina.local")
                .unwrap(),
        );
        let (host, viewer) = (host.unwrap(), viewer.unwrap());
        let (mut send, _recv) = viewer.open_bi().await.unwrap();
        // Opening the control stream: a viewer notice the host ignores.
        send.write_all(&ControlMessage::chat("moq viewer", false).encode())
            .await
            .unwrap();
        let (_audio, audio_rx) = tokio::sync::broadcast::channel(1);
        let host_session = tokio::spawn(stream_moq_control_only(
            host,
            MoqControlSession {
                display_index: Arc::new(crate::display_selection::DisplaySelection::new(0)),
                stream_config: Arc::new(StreamRuntimeConfig::viewer(640, 360, 1000, 30)),
                on_disconnect: DisconnectPowerAction::None,
                session_id: format!("moq-limit-{}", crate::next_session_id()),
                audio_rx,
                limits,
                allow_power_actions: false,
                permissions: no_permissions(),
                host_policy: no_permissions(),
            },
        ));
        let closed = tokio::time::timeout(std::time::Duration::from_secs(4), viewer.closed())
            .await
            .expect("the configured limit must end the MoQ control session");
        tokio::time::timeout(std::time::Duration::from_secs(2), host_session)
            .await
            .expect("the MoQ session task unwinds after its limit")
            .unwrap()
            .expect("a limit close is an orderly session end");
        closed
    }

    fn assert_limit_close(error: quinn::ConnectionError) {
        match error {
            quinn::ConnectionError::ApplicationClosed(close) => {
                assert_eq!(close.reason.as_ref(), b"session_timeout")
            }
            other => panic!("expected the session-limit close, got {other}"),
        }
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn moq_control_session_honors_max_session() {
        assert_limit_close(
            moq_session_closes_with(SessionLimitPolicy {
                max_session_millis: Some(100),
                idle_timeout_millis: None,
            })
            .await,
        );
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn moq_control_session_honors_idle_timeout() {
        assert_limit_close(
            moq_session_closes_with(SessionLimitPolicy {
                max_session_millis: None,
                idle_timeout_millis: Some(200),
            })
            .await,
        );
    }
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
