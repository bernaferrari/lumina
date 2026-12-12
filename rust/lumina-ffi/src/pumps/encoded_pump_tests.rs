use std::sync::Arc;
use std::sync::mpsc;
use std::time::Duration;

use lumina_core::protocol::VideoPacket;
use lumina_crypto::{Decryptor, Encryptor, encrypt_video_packet};
use lumina_transport::quic::{QuicClient, QuicConfig, QuicServer};
use parking_lot::Mutex;

use crate::engine::ENGINE;
use crate::transport_registry::NativeTransportKind;
use crate::types::{EncodedPacketCallback, LuminaEncodedPacket};

struct SlowCallback {
    delivered: mpsc::Sender<(u64, bool)>,
    delay: Duration,
}

impl EncodedPacketCallback for SlowCallback {
    fn on_packet(&self, packet: LuminaEncodedPacket) {
        if !self.delay.is_zero() {
            std::thread::sleep(self.delay);
        }
        let _ = self.delivered.send((packet.timestamp_us, packet.keyframe));
    }
}

struct PanicOnKeyframeCallback;

impl EncodedPacketCallback for PanicOnKeyframeCallback {
    fn on_packet(&self, _packet: LuminaEncodedPacket) {
        panic!("simulated foreign callback failure on first keyframe");
    }
}

fn setup_receipted_encoded_session(
    name: &str,
    key: [u8; 32],
) -> (
    Arc<crate::NativeViewerSession>,
    Arc<tokio::runtime::Runtime>,
    lumina_transport::quic::VideoStream,
    Encryptor,
    tokio::task::JoinHandle<()>,
) {
    let runtime = Arc::new(
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .unwrap(),
    );
    let (client_conn, client_video, host_video, encryptor, control_keepalive) =
        runtime.block_on(async {
            let server = QuicServer::new(QuicConfig {
                bind_addr: "127.0.0.1:0".parse().unwrap(),
                ..QuicConfig::default()
            })
            .unwrap();
            let addr = server.local_addr().unwrap();
            let client = QuicClient::new(QuicConfig::client_for(addr), server.identity()).unwrap();

            let host_task = tokio::spawn(async move {
                let conn = server.accept().await.unwrap();
                let mut control = conn.accept_control_stream().await.unwrap();
                control.enable_crypto(&[0x22; 32], &[0x11; 32]);
                let want_video = lumina_transport::session_intent::server(&mut control)
                    .await
                    .unwrap();
                assert!(want_video);
                let mut video = conn.open_video_stream().await.unwrap();
                let mut encryptor = Encryptor::new(&key);
                let mut keyframe = VideoPacket {
                    timestamp_us: 16_667,
                    width: 64,
                    height: 64,
                    keyframe: true,
                    encrypted: false,
                    payload: vec![0xAA; 256],
                };
                encrypt_video_packet(&mut encryptor, &mut keyframe, &[]).unwrap();
                assert!(video.send_packet(&keyframe).await.unwrap());
                (conn, control, video, encryptor)
            });

            let client_conn = client.connect(addr).await.unwrap();
            let mut client_control = client_conn.open_control_stream().await.unwrap();
            client_control.enable_crypto(&[0x11; 32], &[0x22; 32]);
            lumina_transport::session_intent::client(&mut client_control, true)
                .await
                .unwrap();
            let client_video = client_conn.accept_video_stream().await.unwrap();
            let (host_conn, host_control, host_video, encryptor) = host_task.await.unwrap();
            let keepalive = tokio::spawn(async move {
                let _keep = (host_conn, host_control, client_control);
                std::future::pending::<()>().await;
            });
            (client_conn, client_video, host_video, encryptor, keepalive)
        });

    let owner = crate::NativeViewerSession::open(name.into(), None, "{}".into()).unwrap();
    let mut registry = ENGINE.lock();
    let lease = registry.session_by_generation(owner.generation()).unwrap();
    let transport = registry
        .install_transport(&lease, NativeTransportKind::Quic)
        .unwrap();
    registry
        .with_session_mut(&lease, |state| {
            state.runtime = Some(runtime.clone());
            state.quic_connection = Some(client_conn);
            state.video_stream = Some(client_video);
            state.control_transport = Some(transport);
            state.decryptor = Some(Arc::new(Mutex::new(Decryptor::new(&key))));
            state.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Connected;
        })
        .unwrap();
    drop(registry);
    (owner, runtime, host_video, encryptor, control_keepalive)
}

#[test]
fn encoded_frame_pump_acknowledges_stream_past_receipt_window_while_decode_runs() {
    let _serial = crate::engine::lock_engine_tests();
    let key = [0x42; 32];
    let (owner, runtime, mut host_video, mut encryptor, keepalive) =
        setup_receipted_encoded_session("ios-encoded-receipts", key);

    let (tx, rx) = mpsc::channel();
    owner
        .start_encoded_frame_pump(Box::new(SlowCallback {
            delivered: tx,
            delay: Duration::from_millis(15),
        }))
        .unwrap();

    runtime.block_on(async {
        for index in 1u64..16 {
            host_video
                .ready_for_packet()
                .await
                .expect("viewer must keep acknowledging video receipts past the window");
            let mut packet = VideoPacket {
                timestamp_us: (index + 1) * 16_667,
                width: 64,
                height: 64,
                keyframe: false,
                encrypted: false,
                payload: vec![0xAA; 256],
            };
            encrypt_video_packet(&mut encryptor, &mut packet, &[]).unwrap();
            assert!(host_video.send_packet(&packet).await.unwrap());
        }
    });

    let (first_ts, first_keyframe) = rx
        .recv_timeout(Duration::from_secs(2))
        .expect("first keyframe must be delivered to foreign callback");
    assert_eq!(first_ts, 16_667);
    assert!(first_keyframe);

    keepalive.abort();
    owner.disconnect().unwrap();
}

#[test]
fn encoded_frame_pump_panic_retires_transport_instead_of_stalling_receipts() {
    let _serial = crate::engine::lock_engine_tests();
    let key = [0x55; 32];
    let (owner, runtime, mut host_video, mut encryptor, keepalive) =
        setup_receipted_encoded_session("ios-encoded-panic", key);

    owner
        .start_encoded_frame_pump(Box::new(PanicOnKeyframeCallback))
        .unwrap();

    let host_result: lumina_core::error::Result<()> = runtime.block_on(async {
        for index in 1u64..12 {
            host_video.ready_for_packet().await?;
            let mut packet = VideoPacket {
                timestamp_us: (index + 1) * 16_667,
                width: 64,
                height: 64,
                keyframe: false,
                encrypted: false,
                payload: vec![0xBB; 128],
            };
            encrypt_video_packet(&mut encryptor, &mut packet, &[]).unwrap();
            host_video.send_packet(&packet).await?;
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
        Ok(())
    });

    let error = host_result
        .expect_err("panicking callback must close transport quickly")
        .to_string();
    assert!(
        !error.contains("viewer stopped reading video"),
        "host should observe closed connection instead of 5s receipt timeout: {error}"
    );
    assert!(!owner.is_connected());

    keepalive.abort();
    owner.disconnect().unwrap();
}
