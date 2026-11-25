use gliff_proto::{ChromaMode, ClientMsg, Codec, PROTOCOL_VERSION, ServerMsg, SessionInfo};
use gliff_transport::Framed;
use lumina_gliff::{Client, Event};
use tokio::io::{duplex, split};

#[tokio::test]
async fn negotiates_answers_ping_and_receives_video() {
    let (client, server) = duplex(16384);
    let (client_read, client_write) = split(client);
    let (server_read, server_write) = split(server);
    let peer = tokio::spawn(async move {
        let mut reader = Framed::new(server_read);
        let mut writer = Framed::new(server_write);
        match reader.read_msg::<ClientMsg>().await.unwrap() {
            ClientMsg::Hello { caps, version, .. } => {
                assert_eq!(version, PROTOCOL_VERSION);
                assert_eq!(caps.codecs, vec![Codec::H264]);
                assert_eq!(caps.chroma, vec![ChromaMode::Single420]);
            }
            message => panic!("unexpected {message:?}"),
        }
        writer
            .write_msg(&ServerMsg::HelloAck {
                version: PROTOCOL_VERSION,
                session: SessionInfo {
                    headless: false,
                    output: "DP-1".into(),
                },
                outputs: vec![],
                features: vec![],
            })
            .await
            .unwrap();
        writer.write_msg(&ServerMsg::Ping { t: 42 }).await.unwrap();
        assert!(matches!(
            reader.read_msg::<ClientMsg>().await.unwrap(),
            ClientMsg::Pong { t: 42 }
        ));
        writer
            .write_msg(&ServerMsg::StreamConfig {
                codec: Codec::H264,
                chroma: ChromaMode::Single420,
                pipeline: None,
                width: 1920,
                height: 1080,
                scale_milli: 1000,
                extradata: vec![],
                aux_extradata: None,
                view_width: 1920,
                view_height: 1080,
                fps_cap: 60,
            })
            .await
            .unwrap();
        writer
            .write_msg_with_payloads(
                &ServerMsg::VideoFrame {
                    frame_id: 9,
                    pts_us: 100,
                    keyframe: true,
                    damage: vec![],
                    data_len: 4,
                    aux_len: 0,
                },
                &[&[0, 0, 1, 5]],
            )
            .await
            .unwrap();
    });
    let mut client = Client::connect(client_read, client_write, 1920, 1080)
        .await
        .unwrap();
    assert!(matches!(client.next().await.unwrap(), Event::Config(c) if c.width == 1920));
    assert!(
        matches!(client.next().await.unwrap(), Event::Picture { id: 9, data, .. } if data == [0, 0, 1, 5])
    );
    peer.await.unwrap();
}

#[tokio::test]
async fn rejects_frame_before_configuration() {
    let (client, server) = duplex(4096);
    let (client_read, client_write) = split(client);
    let (server_read, server_write) = split(server);
    let peer = tokio::spawn(async move {
        let mut reader = Framed::new(server_read);
        let mut writer = Framed::new(server_write);
        reader.read_msg::<ClientMsg>().await.unwrap();
        writer
            .write_msg(&ServerMsg::HelloAck {
                version: PROTOCOL_VERSION,
                session: SessionInfo {
                    headless: false,
                    output: "DP-1".into(),
                },
                outputs: vec![],
                features: vec![],
            })
            .await
            .unwrap();
        writer
            .write_msg_with_payloads(
                &ServerMsg::VideoFrame {
                    frame_id: 1,
                    pts_us: 0,
                    keyframe: true,
                    damage: vec![],
                    data_len: 1,
                    aux_len: 0,
                },
                &[&[5]],
            )
            .await
            .unwrap();
    });
    let mut client = Client::connect(client_read, client_write, 1920, 1080)
        .await
        .unwrap();
    assert!(
        client
            .next()
            .await
            .unwrap_err()
            .to_string()
            .contains("invalid video frame")
    );
    peer.await.unwrap();
}

#[tokio::test]
async fn input_can_be_sent_while_a_video_read_is_waiting() {
    let (client, server) = duplex(4096);
    let (client_read, client_write) = split(client);
    let (server_read, server_write) = split(server);
    let peer = tokio::spawn(async move {
        let mut reader = Framed::new(server_read);
        let mut writer = Framed::new(server_write);
        reader.read_msg::<ClientMsg>().await.unwrap();
        writer
            .write_msg(&ServerMsg::HelloAck {
                version: PROTOCOL_VERSION,
                session: SessionInfo {
                    headless: false,
                    output: "DP-1".into(),
                },
                outputs: vec![],
                features: vec![],
            })
            .await
            .unwrap();
        assert!(matches!(
            reader.read_msg::<ClientMsg>().await.unwrap(),
            ClientMsg::Key {
                keycode: 30,
                pressed: true
            }
        ));
        writer
            .write_msg(&ServerMsg::StreamConfig {
                codec: Codec::H264,
                chroma: ChromaMode::Single420,
                pipeline: None,
                width: 1280,
                height: 720,
                scale_milli: 1000,
                extradata: vec![],
                aux_extradata: None,
                view_width: 1280,
                view_height: 720,
                fps_cap: 60,
            })
            .await
            .unwrap();
    });
    let mut client = Client::connect(client_read, client_write, 1920, 1080)
        .await
        .unwrap();
    let sender = client.sender();
    let read = tokio::spawn(async move { client.next().await.unwrap() });
    sender
        .send(&ClientMsg::Key {
            keycode: 30,
            pressed: true,
        })
        .await
        .unwrap();
    assert!(matches!(read.await.unwrap(), Event::Config(_)));
    peer.await.unwrap();
}

fn default_hello_ack() -> ServerMsg {
    ServerMsg::HelloAck {
        version: PROTOCOL_VERSION,
        session: SessionInfo {
            headless: false,
            output: "DP-1".into(),
        },
        outputs: vec![],
        features: vec![],
    }
}

fn valid_stream_config() -> ServerMsg {
    ServerMsg::StreamConfig {
        codec: Codec::H264,
        chroma: ChromaMode::Single420,
        pipeline: None,
        width: 1920,
        height: 1080,
        scale_milli: 1000,
        extradata: vec![0, 0, 0, 1, 0x67],
        aux_extradata: None,
        view_width: 1920,
        view_height: 1080,
        fps_cap: 60,
    }
}

#[tokio::test]
async fn rejects_invalid_requested_dimensions() {
    for (width, height) in [(0, 1080), (1920, 0), (0, 0), (4097, 1080), (1920, 4097)] {
        let (client, _server) = duplex(1024);
        let (client_read, client_write) = split(client);
        let err = Client::connect(client_read, client_write, width, height)
            .await
            .err()
            .expect("invalid dimensions must be rejected");
        assert!(
            matches!(err, lumina_gliff::Error::Protocol(ref msg) if msg.contains("invalid requested dimensions")),
            "unexpected error for ({width}, {height}): {err}"
        );
    }
}

#[tokio::test]
async fn accepts_boundary_requested_dimensions() {
    for (width, height) in [(1, 1), (4096, 4096)] {
        let (client, server) = duplex(4096);
        let (client_read, client_write) = split(client);
        let (server_read, server_write) = split(server);
        let peer = tokio::spawn(async move {
            let mut reader = Framed::new(server_read);
            let mut writer = Framed::new(server_write);
            match reader.read_msg::<ClientMsg>().await.unwrap() {
                ClientMsg::Hello { caps, .. } => {
                    assert_eq!((caps.max_width, caps.max_height), (width, height));
                }
                other => panic!("unexpected {other:?}"),
            }
            writer.write_msg(&default_hello_ack()).await.unwrap();
        });
        Client::connect(client_read, client_write, width, height)
            .await
            .expect("boundary dimensions must succeed");
        peer.await.unwrap();
    }
}

#[tokio::test]
async fn rejects_mismatched_hello_ack_version() {
    let (client, server) = duplex(4096);
    let (client_read, client_write) = split(client);
    let (server_read, server_write) = split(server);
    let peer = tokio::spawn(async move {
        let mut reader = Framed::new(server_read);
        let mut writer = Framed::new(server_write);
        reader.read_msg::<ClientMsg>().await.unwrap();
        writer
            .write_msg(&ServerMsg::HelloAck {
                version: PROTOCOL_VERSION + 1,
                session: SessionInfo {
                    headless: false,
                    output: "DP-1".into(),
                },
                outputs: vec![],
                features: vec![],
            })
            .await
            .unwrap();
    });
    let err = Client::connect(client_read, client_write, 1920, 1080)
        .await
        .err()
        .expect("mismatched version must fail");
    assert!(err.to_string().contains("unsupported server version"));
    peer.await.unwrap();
}

#[tokio::test]
async fn surfaces_server_error_during_handshake() {
    let (client, server) = duplex(4096);
    let (client_read, client_write) = split(client);
    let (server_read, server_write) = split(server);
    let peer = tokio::spawn(async move {
        let mut reader = Framed::new(server_read);
        let mut writer = Framed::new(server_write);
        reader.read_msg::<ClientMsg>().await.unwrap();
        writer
            .write_msg(&ServerMsg::Error {
                code: 3,
                message: "no H264 encoder".into(),
                version: Some(PROTOCOL_VERSION),
            })
            .await
            .unwrap();
    });
    let err = Client::connect(client_read, client_write, 1920, 1080)
        .await
        .err()
        .expect("server error must fail handshake");
    let text = err.to_string();
    assert!(
        text.contains("3") && text.contains("no H264 encoder"),
        "{text}"
    );
    peer.await.unwrap();
}

#[tokio::test]
async fn rejects_unexpected_initial_greeting() {
    let (client, server) = duplex(4096);
    let (client_read, client_write) = split(client);
    let (server_read, server_write) = split(server);
    let peer = tokio::spawn(async move {
        let mut reader = Framed::new(server_read);
        let mut writer = Framed::new(server_write);
        reader.read_msg::<ClientMsg>().await.unwrap();
        writer.write_msg(&ServerMsg::Ping { t: 1 }).await.unwrap();
    });
    let err = Client::connect(client_read, client_write, 1280, 720)
        .await
        .err()
        .expect("non-HelloAck initial frame must fail");
    assert!(err.to_string().contains("expected server greeting"));
    peer.await.unwrap();
}

#[tokio::test]
async fn rejects_malformed_and_truncated_wire_frames() {
    use tokio::io::AsyncWriteExt;

    // Premature EOF during handshake
    let (client, server) = duplex(1024);
    let (client_read, client_write) = split(client);
    drop(server);
    let err = Client::connect(client_read, client_write, 1280, 720)
        .await
        .err()
        .expect("closed peer must error");
    assert!(matches!(err, lumina_gliff::Error::Transport(_)));

    // Corrupt CBOR payload with valid framing length prefix
    let (client, server) = duplex(1024);
    let (client_read, client_write) = split(client);
    let (server_read, mut server_write) = split(server);
    let peer = tokio::spawn(async move {
        let mut reader = Framed::new(server_read);
        let _ = reader.read_msg::<ClientMsg>().await;
        // Write 8 bytes of invalid framing/CBOR then close
        let _ = server_write
            .write_all(&[0, 0, 0, 4, 0xff, 0xff, 0xff, 0xff])
            .await;
        let _ = server_write.shutdown().await;
    });
    let err = Client::connect(client_read, client_write, 1280, 720)
        .await
        .err()
        .expect("corrupt wire bytes must fail");
    assert!(matches!(err, lumina_gliff::Error::Transport(_)));
    peer.await.unwrap();
}

#[tokio::test]
async fn rejects_invalid_stream_configurations() {
    let invalid_configs = vec![
        ServerMsg::StreamConfig {
            codec: Codec::H265,
            chroma: ChromaMode::Single420,
            pipeline: None,
            width: 1920,
            height: 1080,
            scale_milli: 1000,
            extradata: vec![],
            aux_extradata: None,
            view_width: 1920,
            view_height: 1080,
            fps_cap: 60,
        },
        ServerMsg::StreamConfig {
            codec: Codec::Av1,
            chroma: ChromaMode::Single420,
            pipeline: None,
            width: 1920,
            height: 1080,
            scale_milli: 1000,
            extradata: vec![],
            aux_extradata: None,
            view_width: 1920,
            view_height: 1080,
            fps_cap: 60,
        },
        ServerMsg::StreamConfig {
            codec: Codec::H264,
            chroma: ChromaMode::Dual420,
            pipeline: None,
            width: 1920,
            height: 1080,
            scale_milli: 1000,
            extradata: vec![],
            aux_extradata: None,
            view_width: 1920,
            view_height: 1080,
            fps_cap: 60,
        },
        ServerMsg::StreamConfig {
            codec: Codec::H264,
            chroma: ChromaMode::Native444,
            pipeline: None,
            width: 1920,
            height: 1080,
            scale_milli: 1000,
            extradata: vec![],
            aux_extradata: None,
            view_width: 1920,
            view_height: 1080,
            fps_cap: 60,
        },
        ServerMsg::StreamConfig {
            codec: Codec::H264,
            chroma: ChromaMode::Single420,
            pipeline: None,
            width: 0,
            height: 1080,
            scale_milli: 1000,
            extradata: vec![],
            aux_extradata: None,
            view_width: 1920,
            view_height: 1080,
            fps_cap: 60,
        },
        ServerMsg::StreamConfig {
            codec: Codec::H264,
            chroma: ChromaMode::Single420,
            pipeline: None,
            width: 4097,
            height: 1080,
            scale_milli: 1000,
            extradata: vec![],
            aux_extradata: None,
            view_width: 1920,
            view_height: 1080,
            fps_cap: 60,
        },
        ServerMsg::StreamConfig {
            codec: Codec::H264,
            chroma: ChromaMode::Single420,
            pipeline: None,
            width: 1920,
            height: 4097,
            scale_milli: 1000,
            extradata: vec![],
            aux_extradata: None,
            view_width: 1920,
            view_height: 1080,
            fps_cap: 60,
        },
        ServerMsg::StreamConfig {
            codec: Codec::H264,
            chroma: ChromaMode::Single420,
            pipeline: None,
            width: 1920,
            height: 1080,
            scale_milli: 0,
            extradata: vec![],
            aux_extradata: None,
            view_width: 1920,
            view_height: 1080,
            fps_cap: 60,
        },
        ServerMsg::StreamConfig {
            codec: Codec::H264,
            chroma: ChromaMode::Single420,
            pipeline: None,
            width: 1920,
            height: 1080,
            scale_milli: 1000,
            extradata: vec![],
            aux_extradata: None,
            view_width: 0,
            view_height: 1080,
            fps_cap: 60,
        },
        ServerMsg::StreamConfig {
            codec: Codec::H264,
            chroma: ChromaMode::Single420,
            pipeline: None,
            width: 1920,
            height: 1080,
            scale_milli: 1000,
            extradata: vec![],
            aux_extradata: None,
            view_width: 8193,
            view_height: 1080,
            fps_cap: 60,
        },
        ServerMsg::StreamConfig {
            codec: Codec::H264,
            chroma: ChromaMode::Single420,
            pipeline: None,
            width: 1920,
            height: 1080,
            scale_milli: 1000,
            extradata: vec![],
            aux_extradata: None,
            view_width: 1920,
            view_height: 8193,
            fps_cap: 60,
        },
    ];

    for bad_config in invalid_configs {
        let (client, server) = duplex(4096);
        let (client_read, client_write) = split(client);
        let (server_read, server_write) = split(server);
        let peer = tokio::spawn(async move {
            let mut reader = Framed::new(server_read);
            let mut writer = Framed::new(server_write);
            reader.read_msg::<ClientMsg>().await.unwrap();
            writer.write_msg(&default_hello_ack()).await.unwrap();
            writer.write_msg(&bad_config).await.unwrap();
        });
        let mut client = Client::connect(client_read, client_write, 1920, 1080)
            .await
            .unwrap();
        let err = client.next().await.unwrap_err();
        assert!(
            err.to_string()
                .contains("unsupported or invalid stream configuration"),
            "{err}"
        );
        peer.await.unwrap();
    }
}

#[tokio::test]
async fn accepts_boundary_stream_config_and_preserves_extradata() {
    let (client, server) = duplex(4096);
    let (client_read, client_write) = split(client);
    let (server_read, server_write) = split(server);
    let peer = tokio::spawn(async move {
        let mut reader = Framed::new(server_read);
        let mut writer = Framed::new(server_write);
        reader.read_msg::<ClientMsg>().await.unwrap();
        writer.write_msg(&default_hello_ack()).await.unwrap();
        writer
            .write_msg(&ServerMsg::StreamConfig {
                codec: Codec::H264,
                chroma: ChromaMode::Single420,
                pipeline: None,
                width: 4096,
                height: 4096,
                scale_milli: 2000,
                extradata: vec![0x00, 0x00, 0x00, 0x01, 0x67, 0x64],
                aux_extradata: None,
                view_width: 8192,
                view_height: 8192,
                fps_cap: 120,
            })
            .await
            .unwrap();
    });
    let mut client = Client::connect(client_read, client_write, 4096, 4096)
        .await
        .unwrap();
    match client.next().await.unwrap() {
        Event::Config(cfg) => {
            assert_eq!(cfg.width, 4096);
            assert_eq!(cfg.height, 4096);
            assert_eq!(cfg.view_width, 8192);
            assert_eq!(cfg.view_height, 8192);
            assert_eq!(cfg.scale_milli, 2000);
            assert_eq!(cfg.extradata, vec![0x00, 0x00, 0x00, 0x01, 0x67, 0x64]);
        }
        other => panic!("expected config, got {other:?}"),
    }
    peer.await.unwrap();
}

#[tokio::test]
async fn rejects_empty_and_aux_video_frames_after_config() {
    for (data_len, aux_len, payloads) in [
        (0u32, 0u32, vec![]),
        (4u32, 2u32, vec![vec![1, 2, 3, 4], vec![5, 6]]),
    ] {
        let (client, server) = duplex(4096);
        let (client_read, client_write) = split(client);
        let (server_read, server_write) = split(server);
        let peer = tokio::spawn(async move {
            let mut reader = Framed::new(server_read);
            let mut writer = Framed::new(server_write);
            reader.read_msg::<ClientMsg>().await.unwrap();
            writer.write_msg(&default_hello_ack()).await.unwrap();
            writer.write_msg(&valid_stream_config()).await.unwrap();
            let frame = ServerMsg::VideoFrame {
                frame_id: 2,
                pts_us: 200,
                keyframe: true,
                damage: vec![],
                data_len,
                aux_len,
            };
            let slices: Vec<&[u8]> = payloads.iter().map(Vec::as_slice).collect();
            writer
                .write_msg_with_payloads(&frame, &slices)
                .await
                .unwrap();
        });
        let mut client = Client::connect(client_read, client_write, 1920, 1080)
            .await
            .unwrap();
        assert!(matches!(client.next().await.unwrap(), Event::Config(_)));
        let err = client.next().await.unwrap_err();
        assert!(err.to_string().contains("invalid video frame"), "{err}");
        peer.await.unwrap();
    }
}

#[tokio::test]
async fn surfaces_mid_session_server_error() {
    let (client, server) = duplex(4096);
    let (client_read, client_write) = split(client);
    let (server_read, server_write) = split(server);
    let peer = tokio::spawn(async move {
        let mut reader = Framed::new(server_read);
        let mut writer = Framed::new(server_write);
        reader.read_msg::<ClientMsg>().await.unwrap();
        writer.write_msg(&default_hello_ack()).await.unwrap();
        writer
            .write_msg(&ServerMsg::Error {
                code: 256,
                message: "capture died".into(),
                version: None,
            })
            .await
            .unwrap();
    });
    let mut client = Client::connect(client_read, client_write, 1920, 1080)
        .await
        .unwrap();
    let err = client.next().await.unwrap_err();
    let text = err.to_string();
    assert!(
        text.contains("256") && text.contains("capture died"),
        "{text}"
    );
    peer.await.unwrap();
}

#[tokio::test]
async fn receives_cursor_shape_clipboard_payload_and_other_events() {
    let (client, server) = duplex(16384);
    let (client_read, client_write) = split(client);
    let (server_read, server_write) = split(server);
    let peer = tokio::spawn(async move {
        let mut reader = Framed::new(server_read);
        let mut writer = Framed::new(server_write);
        reader.read_msg::<ClientMsg>().await.unwrap();
        writer.write_msg(&default_hello_ack()).await.unwrap();
        writer
            .write_msg_with_payloads(
                &ServerMsg::CursorShape {
                    id: 7,
                    width: 2,
                    height: 1,
                    hot_x: 1,
                    hot_y: 0,
                    argb_len: 8,
                },
                &[&[1, 2, 3, 4, 5, 6, 7, 8]],
            )
            .await
            .unwrap();
        writer
            .write_msg_with_payloads(
                &ServerMsg::ClipboardData {
                    id: 11,
                    offset: 0,
                    data_len: 5,
                    done: true,
                },
                &[b"hello"],
            )
            .await
            .unwrap();
        writer
            .write_msg(&ServerMsg::CursorPos {
                x: 12.5,
                y: 34.25,
                shape_id: 7,
                visible: true,
            })
            .await
            .unwrap();
    });
    let mut client = Client::connect(client_read, client_write, 1920, 1080)
        .await
        .unwrap();
    match client.next().await.unwrap() {
        Event::Payload {
            message: ServerMsg::CursorShape {
                id: 7, width: 2, ..
            },
            data,
        } => assert_eq!(data, vec![1, 2, 3, 4, 5, 6, 7, 8]),
        other => panic!("expected cursor payload, got {other:?}"),
    }
    match client.next().await.unwrap() {
        Event::Payload {
            message: ServerMsg::ClipboardData {
                id: 11, done: true, ..
            },
            data,
        } => assert_eq!(data, b"hello"),
        other => panic!("expected clipboard payload, got {other:?}"),
    }
    match client.next().await.unwrap() {
        Event::Other(ServerMsg::CursorPos {
            x,
            y,
            shape_id: 7,
            visible: true,
        }) => {
            assert!((x - 12.5).abs() < f64::EPSILON);
            assert!((y - 34.25).abs() < f64::EPSILON);
        }
        other => panic!("expected cursor pos, got {other:?}"),
    }
    peer.await.unwrap();
}

#[tokio::test]
async fn send_payload_and_cloned_senders_serialize_framed_writes() {
    let (client, server) = duplex(16384);
    let (client_read, client_write) = split(client);
    let (server_read, server_write) = split(server);
    let peer = tokio::spawn(async move {
        let mut reader = Framed::new(server_read);
        let mut writer = Framed::new(server_write);
        reader.read_msg::<ClientMsg>().await.unwrap();
        writer.write_msg(&default_hello_ack()).await.unwrap();

        let mut received_keys = Vec::new();
        let mut received_clipboard = None;
        for _ in 0..3 {
            match reader.read_msg::<ClientMsg>().await.unwrap() {
                ClientMsg::Key { keycode, .. } => received_keys.push(keycode),
                ClientMsg::ClipboardData {
                    id: 5,
                    data_len: 9,
                    done: true,
                    ..
                } => {
                    let data = reader.read_payload(9).await.unwrap().to_vec();
                    received_clipboard = Some(data);
                }
                other => panic!("unexpected {other:?}"),
            }
        }
        received_keys.sort();
        assert_eq!(received_keys, vec![10, 20]);
        assert_eq!(received_clipboard.as_deref(), Some(b"clip-data".as_slice()));
    });

    let client = Client::connect(client_read, client_write, 1280, 720)
        .await
        .unwrap();
    let sender_a = client.sender();
    let sender_b = sender_a.clone();
    let t1 = tokio::spawn(async move {
        sender_a
            .send(&ClientMsg::Key {
                keycode: 10,
                pressed: true,
            })
            .await
            .unwrap();
    });
    let t2 = tokio::spawn(async move {
        sender_b
            .send_payload(
                &ClientMsg::ClipboardData {
                    id: 5,
                    offset: 0,
                    data_len: 9,
                    done: true,
                },
                b"clip-data",
            )
            .await
            .unwrap();
    });
    client
        .send(&ClientMsg::Key {
            keycode: 20,
            pressed: false,
        })
        .await
        .unwrap();
    t1.await.unwrap();
    t2.await.unwrap();
    peer.await.unwrap();
}

#[tokio::test]
async fn answers_multiple_pings_before_delivering_event() {
    let (client, server) = duplex(8192);
    let (client_read, client_write) = split(client);
    let (server_read, server_write) = split(server);
    let peer = tokio::spawn(async move {
        let mut reader = Framed::new(server_read);
        let mut writer = Framed::new(server_write);
        reader.read_msg::<ClientMsg>().await.unwrap();
        writer.write_msg(&default_hello_ack()).await.unwrap();
        for t in [100u64, 200, 300] {
            writer.write_msg(&ServerMsg::Ping { t }).await.unwrap();
            assert!(matches!(
                reader.read_msg::<ClientMsg>().await.unwrap(),
                ClientMsg::Pong { t: reply } if reply == t
            ));
        }
        writer.write_msg(&valid_stream_config()).await.unwrap();
    });
    let mut client = Client::connect(client_read, client_write, 1920, 1080)
        .await
        .unwrap();
    assert!(matches!(client.next().await.unwrap(), Event::Config(_)));
    peer.await.unwrap();
}
