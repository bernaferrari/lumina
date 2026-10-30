//! Real dav1d backpressure and output identity regressions.

use super::*;

fn actual_pending_av1_keyframe(value: u8) -> Vec<u8> {
    use lumina_encode::motion::MotionMetrics;
    use lumina_encode::video::{VideoEncoder, VideoEncoderConfig};

    let mut pixels = vec![value; 64 * 64 * 4];
    for pixel in pixels.as_chunks_mut::<4>().0 {
        pixel[3] = 255;
    }
    let frame = CapturedFrame::from_cpu_pixels(64, 64, 256, 101, pixels, PixelFormat::Rgba);
    let mut encoder = VideoEncoder::new(VideoEncoderConfig {
        codec: VideoCodec::Av1,
        encode_width: 64,
        encode_height: 64,
        ..VideoEncoderConfig::default()
    });
    let mut packets = encoder
        .encode(&frame, true, &MotionMetrics::default())
        .unwrap();
    for _ in 0..8 {
        if !packets.is_empty() || !encoder.pending_output().can_flush() {
            break;
        }
        encoder.flush_pending_into(&frame, &mut packets).unwrap();
    }
    let packet = packets
        .into_iter()
        .next()
        .expect("real bounded AV1 fixture keyframe");
    assert!(packet.is_keyframe);
    assert!(!packet.data.is_empty());
    packet.data
}

fn actual_pending_av1_decoder() -> dav1d::Decoder {
    // Fixture-only pressure settings; production remains unchanged.
    let mut settings = dav1d::Settings::new();
    settings.set_n_threads(1);
    settings.set_max_frame_delay(1);
    dav1d::Decoder::with_settings(&settings).unwrap()
}

fn actual_pending_av1_real_sequence() -> Vec<lumina_encode::video::EncodedVideoFrame> {
    use lumina_encode::motion::MotionMetrics;
    use lumina_encode::video::{VideoEncoder, VideoEncoderConfig};
    let mut encoder = VideoEncoder::new(VideoEncoderConfig {
        codec: VideoCodec::Av1,
        encode_width: 64,
        encode_height: 64,
        ..VideoEncoderConfig::default()
    });
    let mut packets = Vec::new();
    let mut last = None;
    for index in 0..8 {
        let frame = CapturedFrame::from_cpu_pixels(
            64,
            64,
            256,
            101 + index,
            vec![70 + index as u8; 64 * 64 * 4],
            PixelFormat::Rgba,
        );
        packets.extend(
            encoder
                .encode(&frame, index == 0, &MotionMetrics::default())
                .unwrap(),
        );
        last = Some(frame);
    }
    for _ in 0..8 {
        if !encoder.pending_output().can_flush() {
            break;
        }
        let mut output = Vec::new();
        encoder
            .flush_pending_into(last.as_ref().unwrap(), &mut output)
            .unwrap();
        packets.extend(output);
    }
    assert!(packets.len() >= 8);
    assert!(packets[0].is_keyframe);
    assert!(packets[1..8].iter().any(|packet| !packet.is_keyframe));
    packets
}

fn actual_pending_av1_prime_same_decoder(decoder: &mut dav1d::Decoder) {
    let packets = actual_pending_av1_real_sequence();
    // Actual decoder pressure: two valid AUs fill its output capacity.
    // The third AU is retained by the public dav1d wrapper, not fake state.
    assert_eq!(
        decoder.send_data(packets[0].data.clone(), None, Some(99), None),
        Ok(())
    );
    assert_eq!(
        decoder.send_data(packets[1].data.clone(), None, Some(100), None),
        Ok(())
    );
    assert_eq!(
        decoder.send_data(packets[2].data.clone(), None, Some(101), None),
        Err(dav1d::Error::Again),
        "PRESSURE_SETUP_UNPROVEN: actual retained third AU"
    );
    let picture = decoder
        .get_picture()
        .expect("PRESSURE_SETUP_UNPROVEN: actual first picture");
    assert_eq!(picture.timestamp(), Some(99));
    assert_eq!((picture.width(), picture.height()), (64, 64));
    drop(picture);
    eprintln!(
        "dav1d_pending_pressure actual_inputs=3 retained_input_pts=101 send_again=true first_picture_pts=99"
    );
}

fn actual_pending_av1_bounded_eos_drain(decoder: &mut dav1d::Decoder) -> Vec<u64> {
    let mut timestamps = Vec::new();
    for _ in 0..64 {
        let pending = decoder.send_pending_data();
        assert!(matches!(pending, Ok(()) | Err(dav1d::Error::Again)));
        match decoder.get_picture() {
            Ok(picture) => {
                assert_eq!((picture.width(), picture.height()), (64, 64));
                timestamps.push(decoder_output_timestamp(picture.timestamp()).unwrap());
            }
            Err(dav1d::Error::Again) if pending.is_ok() => return timestamps,
            result => panic!("actual decoder could not drain retained input: {result:?}"),
        }
    }
    panic!("actual decoder exceeded the bounded EOS drain");
}

#[test]
fn actual_pending_av1_next_admission_never_panics_and_preserves_original_pts() {
    let next_packet = actual_pending_av1_keyframe(210);
    let mut decoder = actual_pending_av1_decoder();
    actual_pending_av1_prime_same_decoder(&mut decoder);
    let mut rgba = Vec::new();
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        decode_dav1d(&mut decoder, &mut rgba, &next_packet, 202)
    }));
    assert!(
        result.is_ok(),
        "ADAPTER_PANIC_REAL_PENDING_INPUT: actual retained101 data reached the next production invocation"
    );
    let mut decoded = result
        .unwrap()
        .expect("actual retained input must permit bounded admission");
    for driving_pts in [303, 404, 505, 606, 707, 808] {
        if let Some(frame) = decoded.as_ref() {
            assert_eq!(
                (frame.width, frame.height, frame.rgba.len()),
                (64, 64, 64 * 64 * 4)
            );
            if frame.timestamp_us == 202 {
                assert!(
                    (frame.rgba[0] as i16 - 210).abs() < 35,
                    "real current202 picture was lost or replaced by old101 output"
                );
                return;
            }
            assert!(
                matches!(frame.timestamp_us, 100 | 101),
                "old output was relabeled with a new input PTS"
            );
        }
        decoded = decode_dav1d(&mut decoder, &mut rgba, &next_packet, driving_pts).unwrap();
    }
    assert!(
        decoded
            .as_ref()
            .is_some_and(|frame| frame.timestamp_us == 202),
        "success-admitted current202 picture missing within six bounded drivers"
    );
    let frame = decoded.unwrap();
    assert!((frame.rgba[0] as i16 - 210).abs() < 35);
}

#[test]
fn actual_pending_av1_repeated_pressure_has_no_panic_or_false_admission() {
    use std::collections::BTreeSet;

    let packet = actual_pending_av1_keyframe(210);
    let mut video = VideoDecoder::try_new(VideoCodec::Av1).unwrap();
    video.backend = Some(DecoderBackend::Av1(actual_pending_av1_decoder()));
    let reference = video.reference_identity();
    let Some(DecoderBackend::Av1(decoder)) = video.backend.as_mut() else {
        panic!("actual AV1 fixture backend absent")
    };
    actual_pending_av1_prime_same_decoder(decoder);
    let mut admitted = BTreeSet::from([99, 100, 101]);
    let mut seen = BTreeSet::from([99]); // The prime observed this real picture.
    let mut rejected = BTreeSet::new();
    // Three real preloaded AUs plus 29 current admissions: 32 inputs total.
    for pts in 202..231 {
        match video.decode(&packet, pts, 64, 64, true) {
            Ok(output) => {
                assert!(admitted.insert(pts));
                if let Some(frame) = output {
                    assert!(admitted.contains(&frame.timestamp_us));
                    assert!(!rejected.contains(&frame.timestamp_us));
                    assert_eq!(
                        (frame.width, frame.height, frame.rgba.len()),
                        (64, 64, 64 * 64 * 4)
                    );
                    seen.insert(frame.timestamp_us);
                }
            }
            Err(LuminaError::Codec(message)) => {
                assert_eq!(
                    message,
                    "AV1 pending-data admission requires more output capacity"
                );
                assert!(rejected.insert(pts));
            }
            Err(error) => panic!("valid AV1 input failed: {error}"),
        }
        assert_eq!(video.reference_identity(), reference);
    }
    let Some(DecoderBackend::Av1(decoder)) = video.backend.as_mut() else {
        panic!("actual AV1 fixture backend changed")
    };
    for pts in actual_pending_av1_bounded_eos_drain(decoder) {
        assert!(admitted.contains(&pts));
        assert!(!rejected.contains(&pts));
        seen.insert(pts);
    }
    assert_eq!(admitted.len() + rejected.len(), 32);
    assert!(admitted.is_disjoint(&rejected));
    assert_eq!(
        seen, admitted,
        "successfully admitted input lost its real decoded output"
    );
}

#[test]
fn actual_pending_av1_rejects_invalid_current_input_before_touching_owned_data() {
    let packet = actual_pending_av1_keyframe(210);
    let mut control = actual_pending_av1_decoder();
    actual_pending_av1_prime_same_decoder(&mut control);
    let expected_old = actual_pending_av1_bounded_eos_drain(&mut control);
    assert!(!expected_old.is_empty());
    assert_eq!(expected_old, [100, 101]);
    let mut decoder = actual_pending_av1_decoder();
    actual_pending_av1_prime_same_decoder(&mut decoder);
    let mut rgba = Vec::new();
    assert!(
        matches!(decode_dav1d(&mut decoder, &mut rgba, &packet, u64::MAX),
        Err(LuminaError::Codec(message)) if message == "input timestamp exceeds decoder metadata range")
    );
    let oversized = vec![0; lumina_core::protocol::MAX_VIDEO_PAYLOAD_BYTES + 1];
    assert!(
        matches!(decode_dav1d(&mut decoder, &mut rgba, &oversized, 202),
        Err(LuminaError::Codec(message)) if message == "AV1 input exceeds video payload limit")
    );
    assert_eq!(
        actual_pending_av1_bounded_eos_drain(&mut decoder),
        expected_old
    );
    let frame = decode_dav1d(&mut decoder, &mut rgba, &packet, 303)
        .unwrap()
        .unwrap();
    assert_eq!(frame.timestamp_us, 303);
    assert!((frame.rgba[0] as i16 - 210).abs() < 35);
}

#[test]
fn actual_pending_av1_single_aus_keep_production_settings_and_buffered_pts() {
    use std::collections::BTreeSet;

    let packet = actual_pending_av1_keyframe(128);
    let Some(DecoderBackend::Av1(mut decoder)) = VideoDecoder::try_av1_software_backend().unwrap()
    else {
        panic!("actual production AV1 backend absent")
    };
    let mut rgba = Vec::new();
    let mut seen = BTreeSet::new();
    let inputs = [101, 202, 303, 404, 505, 606, 707, 808];
    for pts in inputs {
        if let Some(frame) = decode_dav1d(&mut decoder, &mut rgba, &packet, pts).unwrap() {
            assert!(inputs.contains(&frame.timestamp_us));
            assert_eq!(
                (frame.width, frame.height, frame.rgba.len()),
                (64, 64, 64 * 64 * 4)
            );
            seen.insert(frame.timestamp_us);
        }
    }
    for pts in actual_pending_av1_bounded_eos_drain(&mut decoder) {
        assert!(inputs.contains(&pts));
        seen.insert(pts);
    }
    assert_eq!(seen, BTreeSet::from(inputs));
}
