use std::sync::atomic::AtomicUsize;

use lumina_capture::CapturedFrame;

use super::*;

#[test]
fn failed_initial_open_recovers_with_a_keyframe_for_the_same_receiver() {
    let display = Arc::new(DisplaySelection::new(0));
    let capture = Arc::new(CaptureFanout::default());
    let stopping = Arc::new(AtomicBool::new(false));
    let opens = Arc::new(AtomicUsize::new(0));
    let (packets, mut receiver) = tokio::sync::broadcast::channel(8);
    let codec = VideoCodec::Av1;
    let preference = EncoderPreference::Cpu;
    let worker_inputs = EncodeLoop {
        display_index: display.clone(),
        stream_config: Arc::new(StreamRuntimeConfig::new(64, 64, 900, 30, "SRGB")),
        packet_tx: packets,
        speed_preset: 10,
        video_codec: codec,
        encoder_preference: preference,
        encoder_runtime: Arc::new(EncoderRuntime::new(codec, preference)),
        sharing_state: SharingState::new(None, serde_json::json!({})),
        desktop_idle_signal: Arc::new(AtomicU64::new(0)),
        shared_capture: capture.clone(),
        default_display: display.clone(),
        secondary: None,
        stop: stopping.clone(),
    };
    let worker = thread::spawn({
        let opens = opens.clone();
        move || {
            run_encode_loop_with_open(worker_inputs, |codec, size, speed, preference| {
                if opens.fetch_add(1, Ordering::AcqRel) == 0 {
                    Err(lumina_core::error::LuminaError::Other(
                        "temporary encoder failure".into(),
                    ))
                } else {
                    open_encoder(codec, size, speed, preference)
                }
            })
        }
    });
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_time()
        .build()
        .unwrap();
    let picture = runtime.block_on(async {
        tokio::time::timeout(Duration::from_secs(6), async {
            while !capture.has_viewers() {
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
            let mut serial = 0;
            let mut tick = tokio::time::interval(Duration::from_millis(35));
            loop {
                tokio::select! {
                    packet = receiver.recv() => return packet,
                    _ = tick.tick() => {
                        serial += 1;
                        capture.publish(
                            CapturedFrame::from_cpu_pixels(
                                64,
                                64,
                                256,
                                1_000_000 + 35_000 * serial,
                                vec![(serial % 255) as u8; 64 * 64 * 4],
                                lumina_capture::PixelFormat::Rgba,
                            ),
                            Some(display.request()),
                            None,
                        );
                    }
                }
            }
        })
        .await
    });
    stopping.store(true, Ordering::Release);
    worker.thread().unpark();
    worker.join().unwrap().unwrap();

    assert_eq!(opens.load(Ordering::Acquire), 2);
    let frame = picture.expect("retry never produced a frame").unwrap();
    assert!(frame.is_keyframe && !frame.data.is_empty());
}
