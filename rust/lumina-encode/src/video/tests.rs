use super::*;
use lumina_capture::PixelFormat;

#[cfg(feature = "software-h264")]
#[test]
fn explicit_cpu_h264_emits_keyframe_even_in_a_hardware_build() {
    let mut encoder = VideoEncoderBackend::open_with_preference(
        VideoEncoderConfig {
            codec: VideoCodec::H264,
            encode_width: 64,
            encode_height: 64,
            ..Default::default()
        },
        EncoderPreference::Cpu,
    )
    .unwrap();
    assert_eq!(encoder.runtime_name(), "openh264");
    assert!(!encoder.hardware_accelerated());
    let mut packets = Vec::new();
    encoder
        .encode_into(
            &solid_rgba(64, 64, 100, 150, 200),
            true,
            &MotionMetrics::default(),
            &[],
            &mut packets,
        )
        .unwrap();
    assert_eq!(packets.len(), 1);
    assert_eq!(packets[0].codec, VideoCodec::H264);
    assert!(packets[0].is_keyframe);
}

#[test]
fn cpu_hevc_does_not_substitute_another_codec() {
    assert!(
        VideoEncoderBackend::open_with_preference(
            VideoEncoderConfig {
                codec: VideoCodec::H265,
                ..Default::default()
            },
            EncoderPreference::Cpu,
        )
        .is_err()
    );
}

#[cfg(feature = "vpx")]
#[test]
fn explicit_gpu_rejects_software_vp9() {
    assert!(
        VideoEncoderBackend::open_with_preference(
            VideoEncoderConfig {
                codec: VideoCodec::Vp9,
                ..Default::default()
            },
            EncoderPreference::Gpu,
        )
        .is_err()
    );
}

// --- Backend selection (Issue 1: hardware preferred by default) ---------

#[test]
fn select_backend_returns_a_choice_for_every_codec() {
    // No panic across the full codec space on any feature combination.
    for codec in [
        VideoCodec::Av1,
        VideoCodec::Vp8,
        VideoCodec::Vp9,
        VideoCodec::H264,
        VideoCodec::H265,
    ] {
        let _ = select_backend(codec);
    }
}

/// Without the `videotoolbox` feature, AV1 must resolve to a *software*
/// encoder: SVT-AV1 when its feature is enabled (preferred — 3-5× faster
/// with native screen-content coding), otherwise rav1e.
#[cfg(not(all(feature = "videotoolbox", target_os = "macos")))]
#[test]
fn av1_falls_back_to_software_without_videotoolbox() {
    #[cfg(feature = "svt-av1-encode")]
    {
        assert_eq!(select_backend(VideoCodec::Av1), BackendChoice::Av1Svt);
    }
    #[cfg(not(feature = "svt-av1-encode"))]
    {
        assert_eq!(select_backend(VideoCodec::Av1), BackendChoice::Av1Rav1e);
    }
}

/// With `videotoolbox` on macOS, AV1 must PREFER the hardware path.
#[cfg(all(feature = "videotoolbox", target_os = "macos"))]
#[test]
fn av1_prefers_videotoolbox_hardware() {
    assert_eq!(select_backend(VideoCodec::Av1), BackendChoice::VideoToolbox);
}

/// With `videotoolbox` on macOS, H.264 must PREFER the VideoToolbox HW path
/// (kCMVideoCodecType_H264), not the rav1e sentinel.
#[cfg(all(feature = "videotoolbox", target_os = "macos"))]
#[test]
fn h264_prefers_videotoolbox_hardware() {
    assert_eq!(
        select_backend(VideoCodec::H264),
        BackendChoice::VideoToolbox
    );
}

/// With `videotoolbox` on macOS, H.265 must PREFER the VideoToolbox HEVC
/// path (kCMVideoCodecType_HEVC), not the rav1e sentinel.
#[cfg(all(feature = "videotoolbox", target_os = "macos"))]
#[test]
fn h265_prefers_videotoolbox_hardware() {
    assert_eq!(
        select_backend(VideoCodec::H265),
        BackendChoice::VideoToolbox
    );
}

/// On Linux with `vaapi-encode`, H.264 must PREFER the VA-API hardware path
/// (Intel/AMD GPU encode) over the rav1e sentinel.
#[cfg(all(feature = "vaapi-encode", target_os = "linux"))]
#[test]
fn h264_prefers_vaapi_hardware() {
    assert_eq!(select_backend(VideoCodec::H264), BackendChoice::H264Vaapi);
}

/// On Linux with `vaapi-encode`, H.265 must PREFER the VA-API HEVC hardware
/// path over the rav1e sentinel.
#[cfg(all(feature = "vaapi-encode", target_os = "linux"))]
#[test]
fn h265_prefers_vaapi_hardware() {
    assert_eq!(select_backend(VideoCodec::H265), BackendChoice::H265Vaapi);
}

#[cfg(feature = "software-h264")]
#[cfg(not(any(
    all(feature = "videotoolbox", target_os = "macos"),
    all(feature = "windows-mf", target_os = "windows"),
    all(feature = "vaapi-encode", target_os = "linux")
)))]
#[test]
fn cpu_h264_selection_emits_h264_without_hardware_or_pending_frames() {
    assert_eq!(
        select_backend(VideoCodec::H264),
        BackendChoice::H264Software
    );
    let mut encoder = VideoEncoderBackend::open(VideoEncoderConfig {
        codec: VideoCodec::H264,
        encode_width: 64,
        encode_height: 64,
        ..Default::default()
    })
    .unwrap();
    assert_eq!(encoder.runtime_name(), "openh264");
    assert!(!encoder.hardware_accelerated());
    assert!(!encoder.uses_motion_tuning());
    let mut packets = Vec::new();
    let source = solid_rgba(64, 64, 100, 150, 200);
    assert_eq!(
        encoder
            .encode_into(&source, true, &MotionMetrics::default(), &[], &mut packets)
            .unwrap(),
        PendingOutput::None
    );
    assert_eq!(packets.len(), 1);
    assert_eq!(packets[0].codec, VideoCodec::H264);
    assert!(packets[0].is_keyframe);
    assert!(encoder.drain_packets().unwrap().is_empty());
}

/// Without any H.264 HW backend, select_backend must return the rav1e
/// sentinel; `VideoEncoderBackend::open` then turns that into a hard error
/// for H.264 (no software fallback) rather than emitting AV1.
#[cfg(not(all(feature = "videotoolbox", target_os = "macos")))]
#[cfg(not(all(feature = "windows-mf", target_os = "windows")))]
#[cfg(not(all(feature = "vaapi-encode", target_os = "linux")))]
#[test]
#[cfg(not(feature = "software-h264"))]
fn h264_without_hardware_selects_sentinel_and_open_errors() {
    assert_eq!(select_backend(VideoCodec::H264), BackendChoice::Av1Rav1e);
    assert!(
        VideoEncoderBackend::open(VideoEncoderConfig {
            codec: VideoCodec::H264,
            ..Default::default()
        })
        .is_err()
    );
}

/// H.265 off-macOS has no HW backend: select returns the sentinel and open
/// errors (HEVC software encode is far too slow for interactive use).
#[cfg(not(all(feature = "videotoolbox", target_os = "macos")))]
#[cfg(not(all(feature = "vaapi-encode", target_os = "linux")))]
#[test]
fn h265_without_hardware_selects_sentinel_and_open_errors() {
    assert_eq!(select_backend(VideoCodec::H265), BackendChoice::Av1Rav1e);
    assert!(
        VideoEncoderBackend::open(VideoEncoderConfig {
            codec: VideoCodec::H265,
            ..Default::default()
        })
        .is_err()
    );
}

/// With `windows-mf` on Windows, H.264 must PREFER the hardware path.
#[cfg(all(feature = "windows-mf", target_os = "windows"))]
#[test]
fn h264_prefers_media_foundation_hardware() {
    assert_eq!(
        select_backend(VideoCodec::H264),
        BackendChoice::MediaFoundationH264
    );
}

#[cfg(feature = "vpx")]
#[test]
fn vp8_vp9_select_vpx() {
    assert_eq!(select_backend(VideoCodec::Vp8), BackendChoice::Vpx);
    assert_eq!(select_backend(VideoCodec::Vp9), BackendChoice::Vpx);
}

// --- Hysteresis (Issue 3: no context thrash on transient motion) ---------

#[test]
fn first_frame_commits_immediately() {
    let (pending, streak, commit) = evaluate_bucket_hysteresis(None, 2, 0, 0);
    assert!(commit);
    assert_eq!((pending, streak), (2, 0));
}

#[test]
fn transient_bucket_change_does_not_commit() {
    // Live context is bucket 0; a single high-motion frame (bucket 2) must
    // not rebuild the encoder.
    let (pending, streak, commit) = evaluate_bucket_hysteresis(Some(0), 2, 0, 0);
    assert!(!commit);
    assert_eq!((pending, streak), (2, 1));

    // Motion returns to the live bucket on the very next frame → reset.
    let (pending, streak, commit) = evaluate_bucket_hysteresis(Some(0), 0, 2, 1);
    assert!(!commit);
    assert_eq!((pending, streak), (0, 0));
}

#[test]
fn sustained_bucket_change_eventually_commits() {
    let active = 0u8;
    let observed = 1u8;
    let mut pending = active;
    let mut streak = 0u32;
    let mut committed = false;
    for _ in 0..BUCKET_HYSTERESIS_FRAMES {
        let (p, s, c) = evaluate_bucket_hysteresis(Some(active), observed, pending, streak);
        pending = p;
        streak = s;
        committed = c;
    }
    assert!(
        committed,
        "sustained change should commit after hysteresis window"
    );
    assert!(streak >= BUCKET_HYSTERESIS_FRAMES);
}

#[test]
fn bucket_change_just_under_hysteresis_does_not_commit() {
    // One frame short of the window must NOT commit yet.
    let active = 0u8;
    let observed = 1u8;
    let mut pending = observed;
    let mut streak = 0u32;
    let mut committed = false;
    for _ in 0..(BUCKET_HYSTERESIS_FRAMES - 1) {
        let (p, s, c) = evaluate_bucket_hysteresis(Some(active), observed, pending, streak);
        pending = p;
        streak = s;
        committed = c;
    }
    assert!(!committed);
}

#[cfg(feature = "svt-av1-encode")]
#[test]
fn svt_av1_cpu_outputs_one_timestamped_packet_per_input() {
    let mut encoder = VideoEncoderBackend::open_with_preference(
        VideoEncoderConfig {
            codec: VideoCodec::Av1,
            encode_width: 64,
            encode_height: 64,
            max_fps: 30,
            ..Default::default()
        },
        EncoderPreference::Cpu,
    )
    .expect("SVT-AV1 CPU encoder");
    let mut outputs = Vec::new();
    for index in 0..5u64 {
        let mut frame = solid_rgba(64, 64, 20, 20, 20);
        frame.timestamp_us = 40_000 + index * 33_333;
        let packets = encoder
            .encode(&frame, index == 3, &MotionMetrics::default())
            .expect("synchronous SVT encode");
        assert_eq!(packets.len(), 1, "input {index} must emit one output");
        outputs.extend(packets);
    }
    assert!(outputs.iter().all(|packet| !packet.data.is_empty()));
    assert_eq!(
        outputs
            .iter()
            .map(|packet| packet.timestamp_us)
            .collect::<Vec<_>>(),
        (0..5u64)
            .map(|index| 40_000 + index * 33_333)
            .collect::<Vec<_>>()
    );
    assert!(
        outputs
            .iter()
            .all(|packet| packet.width == 64 && packet.height == 64)
    );
    assert_eq!(
        outputs
            .iter()
            .map(|packet| packet.is_keyframe)
            .collect::<Vec<_>>(),
        vec![true, false, false, true, false]
    );
}

#[cfg(feature = "vpx")]
#[test]
fn vpx_cpu_output_retains_nonzero_capture_timestamp() {
    let mut encoder = VideoEncoderBackend::open_with_preference(
        VideoEncoderConfig {
            codec: VideoCodec::Vp8,
            encode_width: 64,
            encode_height: 64,
            ..Default::default()
        },
        EncoderPreference::Cpu,
    )
    .expect("VP8 CPU encoder");
    let mut frame = solid_rgba(64, 64, 100, 100, 100);
    frame.timestamp_us = 123_456;
    let packets = encoder
        .encode(&frame, true, &MotionMetrics::default())
        .expect("VP8 encode");
    assert!(!packets.is_empty());
    assert!(packets.iter().all(|packet| packet.timestamp_us == 123_456));
}

#[test]
fn rav1e_output_carries_input_capture_timestamps_in_order() {
    let mut encoder = VideoEncoder::new(VideoEncoderConfig {
        codec: VideoCodec::Av1,
        encode_width: 64,
        encode_height: 64,
        speed_preset: 10,
        ..Default::default()
    });
    let timestamps = [
        0, 17_500, 33_333, 61_000, 99_999, 140_000, 181_000, 240_000, 301_000, 366_000, 433_000,
        500_000,
    ];
    let mut outputs = Vec::new();
    for (index, timestamp_us) in timestamps.iter().enumerate() {
        let mut frame = solid_rgba(64, 64, 20, 20, 20);
        frame.timestamp_us = *timestamp_us;
        outputs.extend(
            encoder
                .encode(&frame, index == 0, &MotionMetrics::default())
                .expect("rav1e encode"),
        );
    }
    assert!(outputs.len() > 1, "expected multiple rav1e outputs");
    assert!(outputs.iter().all(|packet| !packet.data.is_empty()));
    assert_eq!(
        outputs
            .iter()
            .map(|packet| packet.timestamp_us)
            .collect::<Vec<_>>(),
        timestamps[..outputs.len()].to_vec()
    );
    assert!(
        outputs
            .iter()
            .all(|packet| packet.width == 64 && packet.height == 64)
    );
}

// --- End-to-end rav1e path (Issues 2 & 3 at runtime) --------------------

/// Encode several frames across a static→motion→static transition. This
/// exercises the real rav1e Context and the hysteresis reinit logic —
/// none of which the pure unit tests above touch.
#[test]
fn encode_roundtrip_across_motion_transitions() {
    let mut encoder = VideoEncoder::new(VideoEncoderConfig {
        codec: VideoCodec::Av1,
        encode_width: 64,
        encode_height: 64,
        speed_preset: 10,
        target_bitrate_kbps: 1_000,
        max_fps: 30,
        color_matrix: ColorMatrix::Bt709,
    });
    let frame = CapturedFrame {
        width: 64,
        height: 64,
        stride: 256,
        timestamp_us: 0,
        data: vec![128u8; 256 * 64],
        format: PixelFormat::Rgba,
        #[cfg(all(feature = "sck", target_os = "macos"))]
        pixel_buffer: None,
    };

    // static → high motion → static again drives the tuning and bucket
    // transitions at both extremes.
    for &score in &[0.02_f64, 0.02, 0.8, 0.8, 0.02, 0.02] {
        let motion = MotionMetrics {
            change_percentage: score,
            luma_change_percentage: score,
            motion_score: score,
        };
        encoder
            .encode(&frame, false, &motion)
            .expect("encode must succeed across motion transitions");
    }
    encoder.drain_packets().expect("drain must succeed");
}

fn solid_rgba(width: u32, height: u32, r: u8, g: u8, b: u8) -> CapturedFrame {
    let stride = width * 4;
    let mut data = vec![0u8; (stride * height) as usize];
    for px in data.as_chunks_mut::<4>().0 {
        px[0] = r;
        px[1] = g;
        px[2] = b;
        px[3] = 255;
    }
    CapturedFrame {
        width,
        height,
        stride,
        timestamp_us: 0,
        data,
        format: PixelFormat::Rgba,
        #[cfg(all(feature = "sck", target_os = "macos"))]
        pixel_buffer: None,
    }
}

/// Encoded output of a two-frame sequence (`green` keyframe, then
/// `second`), draining the bounded lookahead until output appears.
fn encoded_bytes_after_second_frame(second: &CapturedFrame) -> Vec<u8> {
    let mut encoder = VideoEncoder::new(VideoEncoderConfig {
        codec: VideoCodec::Av1,
        encode_width: 64,
        encode_height: 64,
        speed_preset: 10,
        target_bitrate_kbps: 1_000,
        max_fps: 30,
        color_matrix: ColorMatrix::Bt709,
    });
    let low_motion = MotionMetrics {
        change_percentage: 0.0,
        luma_change_percentage: 0.0,
        motion_score: 0.02,
    };
    let green = solid_rgba(64, 64, 0, 76, 0);
    let mut bytes = Vec::new();
    let mut out = Vec::new();
    encoder
        .encode_into(&green, true, &low_motion, &[], &mut out)
        .expect("first encode");
    // Discard the first frame's lookahead drain: it is byte-identical in
    // both runs by construction. What must be compared is the SECOND
    // frame's own packet, which the one-frame lookahead releases only
    // after a further input — so always flush at least once.
    out.clear();
    encoder
        .encode_into(second, false, &low_motion, &[], &mut out)
        .expect("second encode");
    for packet in &out {
        bytes.extend_from_slice(&packet.data);
    }
    for _ in 0..MAX_PENDING_DUPLICATE_FRAMES {
        let state = encoder
            .flush_pending_into(second, &mut out)
            .expect("bounded flush");
        for packet in &out {
            bytes.extend_from_slice(&packet.data);
        }
        if !state.can_flush() {
            break;
        }
    }
    assert!(!bytes.is_empty(), "second-frame output must drain");
    bytes
}

/// A color-only change (byte-identical BT.709 luma, different chroma)
/// must alter the encoded output even while the tuning treats the scene
/// as static. Regression test for the removed chroma-reuse cheat: with
/// U/V frozen at the first frame's baseline, the recolored second frame
/// encoded bit-identically to an unchanged one and the viewer never saw
/// the new color. (If rav1e ever lost run-to-run determinism this test
/// could false-pass, but never flake: identical inputs yielding
/// different bytes is the only failure mode that hides.)
#[test]
fn color_only_change_reaches_the_bitstream_at_low_motion() {
    // BT.709 fixed-point luma of (0,76,0) and (255,0,0) is byte-equal
    // while their chroma differs strongly; verify the precondition with
    // the crate's own conversion so the colors cannot silently drift.
    let green = solid_rgba(64, 64, 0, 76, 0);
    let red = solid_rgba(64, 64, 255, 0, 0);
    let green_yuv = crate::yuv::rgba_to_yuv420_with_matrix(&green, ColorMatrix::Bt709).unwrap();
    let red_yuv = crate::yuv::rgba_to_yuv420_with_matrix(&red, ColorMatrix::Bt709).unwrap();
    assert_eq!(
        green_yuv.y_plane, red_yuv.y_plane,
        "test colors must share luma"
    );
    assert_eq!(
        green_yuv.u_plane, red_yuv.u_plane,
        "equal luma and blue must share Cb"
    );
    assert_ne!(
        green_yuv.v_plane, red_yuv.v_plane,
        "test colors must differ in chroma"
    );

    let unchanged = encoded_bytes_after_second_frame(&green);
    let recolored = encoded_bytes_after_second_frame(&red);
    assert!(!unchanged.is_empty(), "second-frame output must drain");
    assert_ne!(
        unchanged, recolored,
        "a chroma-only change must alter the encoded output at static-scene motion"
    );
}
#[test]
fn forced_keyframes_emit_without_resetting_the_stream() {
    let mut encoder = VideoEncoder::new(VideoEncoderConfig {
        codec: VideoCodec::Av1,
        encode_width: 64,
        encode_height: 64,
        speed_preset: 10,
        target_bitrate_kbps: 1_000,
        max_fps: 30,
        color_matrix: ColorMatrix::Bt709,
    });
    let frame = CapturedFrame {
        width: 64,
        height: 64,
        stride: 256,
        timestamp_us: 0,
        data: vec![128u8; 256 * 64],
        format: PixelFormat::Rgba,
        #[cfg(all(feature = "sck", target_os = "macos"))]
        pixel_buffer: None,
    };
    let mut first_keyframe = None;
    for index in 0..8 {
        let packets = encoder
            .encode(&frame, index == 0, &MotionMetrics::default())
            .expect("keyframe encode must succeed");
        if first_keyframe.is_none() {
            first_keyframe = packets
                .iter()
                .find(|packet| packet.is_keyframe && !packet.data.is_empty())
                .map(|packet| packet.data.len());
        }
    }
    assert!(
        first_keyframe.is_some(),
        "first keyframe should drain from the bounded lookahead pipeline"
    );

    let mut later_keyframe = false;
    for index in 0..8 {
        let packets = encoder
            .encode(&frame, index == 0, &MotionMetrics::default())
            .expect("later forced keyframe encode must succeed");
        later_keyframe |= packets
            .iter()
            .any(|packet| packet.is_keyframe && !packet.data.is_empty());
    }
    assert!(
        later_keyframe,
        "forcing a later keyframe must not require resetting the context"
    );
}

#[test]
fn pending_output_flush_is_bounded_and_preserves_updates() {
    let mut encoder = VideoEncoder::new(VideoEncoderConfig {
        codec: VideoCodec::Av1,
        encode_width: 64,
        encode_height: 64,
        speed_preset: 10,
        target_bitrate_kbps: 1_000,
        max_fps: 30,
        color_matrix: ColorMatrix::Bt709,
    });
    let frame = |value: u8, timestamp_us: u64| CapturedFrame {
        width: 64,
        height: 64,
        stride: 256,
        timestamp_us,
        data: vec![value; 256 * 64],
        format: PixelFormat::Rgba,
        #[cfg(all(feature = "sck", target_os = "macos"))]
        pixel_buffer: None,
    };
    let initial = frame(128, 1);
    let changed = frame(220, 2);
    let mut out = Vec::new();

    let state = encoder
        .encode_into(&initial, true, &MotionMetrics::default(), &[], &mut out)
        .expect("initial keyframe encode must succeed");
    assert!(state.can_flush());
    let mut saw_keyframe = out.iter().any(|packet| packet.is_keyframe);
    for _ in 0..MAX_PENDING_DUPLICATE_FRAMES {
        let state = encoder
            .flush_pending_into(&initial, &mut out)
            .expect("initial keyframe flush must succeed");
        saw_keyframe |= out.iter().any(|packet| packet.is_keyframe);
        if !state.can_flush() {
            break;
        }
    }
    assert!(saw_keyframe, "first keyframe must survive bounded flushing");
    assert_eq!(encoder.pending_output(), PendingOutput::Held);

    encoder
        .flush_pending_into(&initial, &mut out)
        .expect("held output query must succeed");
    assert!(
        out.is_empty(),
        "held output must not pump another duplicate"
    );

    let state = encoder
        .encode_into(&changed, false, &MotionMetrics::default(), &[], &mut out)
        .expect("changed frame encode must succeed");
    assert!(state.can_flush());
    let mut saw_final_update = !out.is_empty();
    for _ in 0..MAX_PENDING_DUPLICATE_FRAMES {
        let state = encoder
            .flush_pending_into(&changed, &mut out)
            .expect("final update flush must succeed");
        saw_final_update |= !out.is_empty();
        if !state.can_flush() {
            break;
        }
    }
    assert!(saw_final_update, "final update must be emitted");
    assert_eq!(encoder.pending_output(), PendingOutput::Held);

    encoder
        .flush_pending_into(&changed, &mut out)
        .expect("final held output query must succeed");
    assert!(out.is_empty(), "final update must not pump forever");
}
