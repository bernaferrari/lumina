use super::*;
use lumina_capture::PixelFormat;
use lumina_encode::yuv::ColorMatrix;

fn fixture(codec: VideoCodec) -> (EncodeState, EncodeContext) {
    let active = ActivePipeline {
        display: 0,
        max_width: 64,
        max_height: 64,
        bitrate_kbps: 12000,
        fps: 60,
        matrix: ColorMatrix::Bt709,
    };
    let encoder = open_encoder(codec, &active, 10, EncoderPreference::Cpu).unwrap();
    let differ = FrameAnalysis::for_encoder(&encoder);
    let shared_capture = Arc::new(CaptureFanout::default());
    let state = EncodeState {
        active,
        capture: Some(shared_capture.subscribe()),
        capture_request: None,
        encoder,
        encoder_preference: EncoderPreference::Cpu,
        video_failed: false,
        previous: None,
        retry: EncodeRetryState::fresh_pipeline(),
        refinement: StaticRefinement::default(),
        encoder_generation_changed: false,
        frame_interval: Duration::ZERO,
        next_frame: Instant::now(),
        differ,
        packet_pool: Mutex::new(Vec::new()),
        frame_failures: 0,
        last_reconfig_attempt: Instant::now() - Duration::from_secs(2),
        last_recovery_probe: Instant::now(),
        encoded_generation: Some(0),
        profiled_frames: 0,
    };
    let (packet_tx, _) = tokio::sync::broadcast::channel(8);
    let display = Arc::new(DisplaySelection::new(0));
    let context = EncodeContext {
        display_index: display.clone(),
        stream_config: Arc::new(StreamRuntimeConfig::new(64, 64, 12000, 60, "SRGB")),
        packet_tx,
        speed_preset: 10,
        video_codec: codec,
        encoder_runtime: Arc::new(EncoderRuntime::new(codec, EncoderPreference::Cpu)),
        sharing_state: SharingState::new(None, serde_json::json!({})),
        desktop_idle_signal: Arc::new(AtomicU64::new(0)),
        shared_capture,
        default_display: display,
        secondary: None,
    };
    context.stream_config.take_keyframe_request();
    (state, context)
}
fn frame(level: u8) -> Arc<CapturedFrame> {
    Arc::new(CapturedFrame::from_cpu_pixels(
        64,
        64,
        256,
        1_000_000,
        vec![level; 64 * 64 * 4],
        PixelFormat::Rgba,
    ))
}
fn encode(
    state: &mut EncodeState,
    context: &EncodeContext,
    frame: &Arc<CapturedFrame>,
) -> Option<Vec<EncodedVideoFrame>> {
    let mut timings = FrameTimings::default();
    let analyzed = state.analyze_frame(context, frame, &mut timings)?;
    state.encode_frame(context, frame, &analyzed, &mut timings)
}

#[test]
fn cpu_refinement_sends_eight_ordered_references_then_resumes_idle_skip() {
    let (mut state, context) = fixture(VideoCodec::H264);
    let image = frame(80);
    let first = encode(&mut state, &context, &image).unwrap();
    assert!(first[0].is_keyframe);
    let mut delivered = first;
    for _ in 0..8 {
        let packets = encode(&mut state, &context, &image).expect("finite refinement must run");
        assert_eq!(packets.len(), 1);
        assert!(
            !packets[0].is_keyframe,
            "refinement must preserve the reference chain"
        );
        assert!(!packets[0].data.is_empty());
        delivered.extend(packets);
    }
    assert!(encode(&mut state, &context, &image).is_none());
    assert_eq!(state.refinement.frames_left, 0);
    assert!(context.desktop_idle_signal.load(Ordering::Relaxed) > 0);
    // Hardware H264 decode is available on macOS; Linux's native encoder
    // tests independently cover OpenH264 decoding without a viewer backend.
    if let Ok(mut decoder) = lumina_decode::VideoDecoder::try_new(VideoCodec::H264) {
        let mut decoded = 0;
        for packet in delivered {
            if decoder
                .decode(
                    &packet.data,
                    packet.timestamp_us,
                    packet.width,
                    packet.height,
                    packet.is_keyframe,
                )
                .unwrap()
                .is_some()
            {
                decoded += 1;
            }
        }
        assert!(
            decoded > 0,
            "ordered refinement references must remain decodable"
        );
    }
    assert!(
        encode(&mut state, &context, &frame(100)).is_some(),
        "a real edit resets convergence"
    );
    assert_eq!(state.refinement.frames_left, 8);
}

#[test]
fn cpu_refinement_byte_allowance_sends_final_packet_then_stops_without_reference_reset() {
    let (mut state, context) = fixture(VideoCodec::H264);
    let image = frame(80);
    encode(&mut state, &context, &image).unwrap();
    state.refinement.bytes_left = 1;
    let packet = encode(&mut state, &context, &image).unwrap();
    assert!(packet[0].data.len() > 1);
    assert_eq!(state.refinement.bytes_left, 0);
    assert!(!state.refinement.reference_invalid);
    assert!(encode(&mut state, &context, &image).is_none());
    let mut edit = image.as_ref().clone();
    edit.data[0] += 1;
    let next = encode(&mut state, &context, &Arc::new(edit)).unwrap();
    assert!(!next[0].is_keyframe, "no encoded reference was dropped");
}

#[test]
fn optional_encode_failure_does_not_start_an_unchanged_picture_retry_loop() {
    let (mut state, context) = fixture(VideoCodec::H264);
    let image = frame(80);
    encode(&mut state, &context, &image).unwrap();
    let mut timings = FrameTimings::default();
    let analyzed = state.analyze_frame(&context, &image, &mut timings).unwrap();
    assert!(analyzed.refinement);
    let mut malformed = image.as_ref().clone();
    malformed.data.clear();
    assert!(
        state
            .encode_frame(&context, &Arc::new(malformed), &analyzed, &mut timings)
            .is_none()
    );
    assert!(encode(&mut state, &context, &image).is_none());
    assert!(!state.retry.owed);
    let next = encode(&mut state, &context, &frame(100)).unwrap();
    assert!(
        next[0].is_keyframe,
        "failed optional encode is recovered only on the next real update"
    );
}

#[test]
fn pipeline_replacements_never_carry_refinement_budget_or_failed_references() {
    let (mut state, context) = fixture(VideoCodec::H264);
    encode(&mut state, &context, &frame(80)).unwrap();
    state.refinement.reference_invalid = true;
    context.stream_config.apply(96, 64, 8000, 30, "SRGB");
    state.apply_requested_config(&context);
    assert_eq!(state.refinement.frames_left, 0);
    assert_eq!(state.refinement.bytes_left, 0);
    assert!(!state.refinement.reference_invalid);
    state.refinement.restart(12000, 60);
    state.refinement.reference_invalid = true;
    context.encoder_runtime.request("cpu").unwrap();
    state.apply_pending_encoder(&context);
    assert_eq!(state.refinement.frames_left, 0);
    assert!(!state.refinement.reference_invalid);

    state.refinement.restart(12000, 60);
    let outputs = [lumina_core::control::DisplayInfo {
        index: 1,
        width: 64,
        height: 64,
        name: "test-output".into(),
        primary: true,
    }];
    assert!(context.display_index.select(1, &outputs));
    let fanout = context.shared_capture.clone();
    let selection = context.display_index.request();
    let publish = std::thread::spawn(move || {
        while !fanout.has_viewers() {
            std::thread::yield_now();
        }
        fanout.publish(frame(80).as_ref().clone(), Some(selection), None);
    });
    assert!(state.capture_selected_frame(&context).is_some());
    publish.join().unwrap();
    assert_eq!(state.refinement.frames_left, 0);
    assert_eq!(state.refinement.bytes_left, 0);
}

#[test]
fn other_codecs_keep_their_existing_static_skip_policy() {
    let (mut state, context) = fixture(VideoCodec::Av1);
    let image = frame(80);
    assert!(
        state
            .analyze_frame(&context, &image, &mut FrameTimings::default())
            .is_some()
    );
    state.retry.force_keyframe = false;
    assert!(
        state
            .analyze_frame(&context, &image, &mut FrameTimings::default())
            .is_none()
    );
    assert_eq!(state.refinement.frames_left, 0);
}
