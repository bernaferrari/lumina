#![cfg(target_os = "macos")]

use lumina_core::capabilities::VideoCodec;
use lumina_decode::VideoDecoder;
use starfire_core::video::{Codec, reassembly::Depacketizer};

fn captured_hevc_keyframe() -> Vec<u8> {
    let mut bytes = include_bytes!("fixtures/first-hevc-frame.bin").as_slice();
    let mut depacketizer = Depacketizer::new(Codec::Hevc);
    let mut access_unit = None;
    while bytes.len() >= 2 {
        let len = u16::from_le_bytes([bytes[0], bytes[1]]) as usize;
        let packet = &bytes[2..2 + len];
        bytes = &bytes[2 + len..];
        if let Some(frame) = depacketizer.push(packet) {
            access_unit = Some(frame);
        }
    }
    let frame = access_unit.expect("captured Sunshine frame");
    assert!(frame.is_keyframe);
    frame.data
}

#[test]
fn videotoolbox_decodes_captured_sunshine_hevc_keyframe() {
    let access_unit = captured_hevc_keyframe();
    let mut decoder = VideoDecoder::try_new(VideoCodec::H265).expect("HEVC VideoToolbox decoder");
    let decoded = decoder
        .decode(&access_unit, 1_000_000, 1280, 720, true)
        .expect("decode Sunshine Annex-B HEVC access unit");
    assert!(decoded.is_some(), "HEVC keyframe should produce an image");
}

#[test]
fn videotoolbox_zero_copy_decodes_captured_sunshine_hevc_keyframe() {
    let access_unit = captured_hevc_keyframe();
    let mut decoder = VideoDecoder::try_new(VideoCodec::H265).expect("HEVC VideoToolbox decoder");
    let decoded = decoder
        .decode_zero_copy(&access_unit, 1_000_000, 1280, 720, true)
        .expect("zero-copy decode Sunshine Annex-B HEVC access unit");
    assert!(
        decoded.is_some(),
        "HEVC keyframe should produce a pixel buffer"
    );
}

#[test]
fn videotoolbox_decodes_annex_b_h264_keyframe() {
    // A one-frame 64x64 testsrc2 stream encoded with libx264, repeat-headers=1.
    let access_unit = include_bytes!("fixtures/synthetic-h264-keyframe.bin");
    let mut decoder = VideoDecoder::try_new(VideoCodec::H264).expect("H264 VideoToolbox decoder");
    let decoded = decoder
        .decode(access_unit, 1_000_000, 64, 64, true)
        .expect("decode Annex-B H264 access unit");
    assert!(decoded.is_some(), "H264 keyframe should produce an image");
}

#[test]
fn videotoolbox_zero_copy_decodes_annex_b_h264_keyframe() {
    let access_unit = include_bytes!("fixtures/synthetic-h264-keyframe.bin");
    let mut decoder = VideoDecoder::try_new(VideoCodec::H264).expect("H264 VideoToolbox decoder");
    let decoded = decoder
        .decode_zero_copy(access_unit, 1_000_000, 64, 64, true)
        .expect("zero-copy decode Annex-B H264 access unit");
    assert!(
        decoded.is_some(),
        "H264 keyframe should produce a pixel buffer"
    );
}

#[test]
fn videotoolbox_keeps_decoding_after_h264_keyframe() {
    // Two 64x64 testsrc2 frames: an IDR with parameter sets, then a P-frame.
    let sequence = include_bytes!("fixtures/synthetic-h264-sequence.bin");
    let aud = [0, 0, 0, 1, 9];
    let second = sequence[1..]
        .windows(aud.len())
        .position(|window| window == aud)
        .expect("second access-unit delimiter")
        + 1;
    let mut decoder = VideoDecoder::try_new(VideoCodec::H264).expect("H264 VideoToolbox decoder");
    assert!(
        decoder
            .decode(&sequence[..second], 1_000_000, 64, 64, true)
            .expect("decode IDR")
            .is_some()
    );
    assert!(
        decoder
            .decode(&sequence[second..], 1_500_000, 64, 64, false)
            .expect("decode P-frame")
            .is_some()
    );
}

#[test]
fn videotoolbox_discards_old_format_after_incomplete_h264_parameters() {
    let sequence = include_bytes!("fixtures/synthetic-h264-sequence.bin");
    let aud = [0, 0, 0, 1, 9];
    let second = sequence[1..]
        .windows(aud.len())
        .position(|window| window == aud)
        .expect("second access-unit delimiter")
        + 1;
    let mut decoder = VideoDecoder::try_new(VideoCodec::H264).expect("H264 VideoToolbox decoder");
    assert!(
        decoder
            .decode_zero_copy(&sequence[..second], 1_000_000, 64, 64, true)
            .expect("decode IDR")
            .is_some()
    );

    // An incomplete new SPS must invalidate the old session. A following P-frame
    // cannot safely use the previous format and should wait for another keyframe.
    assert!(
        decoder
            .decode_zero_copy(&[0, 0, 0, 1, 0x67, 0], 1_250_000, 64, 64, false)
            .expect("reject incomplete SPS")
            .is_none()
    );
    assert!(
        decoder
            .decode_zero_copy(&sequence[second..], 1_500_000, 64, 64, false)
            .expect("reject P-frame without a valid format")
            .is_none()
    );
}
