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
