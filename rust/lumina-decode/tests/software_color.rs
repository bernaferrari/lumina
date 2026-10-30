//! Real CPU encode/decode color conformance, independent of platform surfaces.
use lumina_capture::{CapturedFrame, PixelFormat};
use lumina_core::VideoCodec;
use lumina_decode::VideoDecoder;
use lumina_encode::motion::MotionMetrics;
use lumina_encode::video::{VideoEncoder, VideoEncoderBackend, VideoEncoderConfig};

const PALETTE: [[u8; 3]; 8] = [
    [0, 0, 0],
    [32, 32, 32],
    [128, 128, 128],
    [255, 255, 255],
    [255, 0, 0],
    [0, 255, 0],
    [0, 0, 255],
    [96, 160, 224],
];

fn roundtrip(codec: VideoCodec) {
    const WIDTH: u32 = 128;
    const HEIGHT: u32 = 64;
    let mut pixels = vec![255; (WIDTH * HEIGHT * 4) as usize];
    for (index, pixel) in pixels.as_chunks_mut::<4>().0.iter_mut().enumerate() {
        let color = PALETTE[(index % WIDTH as usize) / 16];
        pixel[..3].copy_from_slice(&color);
    }
    let source = CapturedFrame::from_cpu_pixels(
        WIDTH,
        HEIGHT,
        WIDTH * 4,
        123_456,
        pixels,
        PixelFormat::Rgba,
    );
    let config = VideoEncoderConfig {
        codec,
        target_bitrate_kbps: 4_000,
        encode_width: WIDTH,
        encode_height: HEIGHT,
        speed_preset: 10,
        max_fps: 30,
        ..Default::default()
    };
    let mut rav1e = (codec == VideoCodec::Av1).then(|| VideoEncoder::new(config.clone()));
    let mut vpx = (codec != VideoCodec::Av1).then(|| VideoEncoderBackend::open(config).unwrap());
    let mut decoder = VideoDecoder::try_new(codec).unwrap();
    assert!(
        !decoder.uses_hardware_decode(),
        "this gate requires the default software-only decode build"
    );
    let mut output = None;
    // rav1e needs its real bounded lookahead; duplicate source submissions are
    // only a fixture to obtain a compressed keyframe, not a media latency claim.
    for attempt in 0..12 {
        let mut packets = Vec::new();
        if let Some(encoder) = &mut rav1e {
            encoder
                .encode_into(
                    &source,
                    attempt == 0,
                    &MotionMetrics::default(),
                    &[],
                    &mut packets,
                )
                .unwrap();
        } else {
            vpx.as_mut()
                .unwrap()
                .encode_into(
                    &source,
                    attempt == 0,
                    &MotionMetrics::default(),
                    &[],
                    &mut packets,
                )
                .unwrap();
        }
        for packet in packets {
            assert_eq!(packet.codec, codec);
            if let Some(frame) = decoder
                .decode(
                    &packet.data,
                    source.timestamp_us,
                    WIDTH,
                    HEIGHT,
                    packet.is_keyframe,
                )
                .unwrap()
            {
                output = Some(frame);
                break;
            }
        }
        if output.is_some() {
            break;
        }
    }
    let decoded = output.expect("actual encoder must produce a decodable picture");
    assert_eq!(
        (decoded.width, decoded.height, decoded.timestamp_us),
        (WIDTH, HEIGHT, source.timestamp_us)
    );
    for (stripe, expected) in PALETTE.into_iter().enumerate() {
        for y in 4..HEIGHT as usize - 4 {
            // Chroma and lossy transform filtering at stripe boundaries are
            // excluded; every interior sample must preserve each primary and gray.
            for x in stripe * 16 + 4..stripe * 16 + 12 {
                let at = (y * WIDTH as usize + x) * 4;
                for (component, expected) in expected.into_iter().enumerate() {
                    let actual = decoded.rgba[at + component];
                    assert!(
                        actual.abs_diff(expected) <= 5,
                        "{codec:?} stripe{stripe} component{component} ({x},{y}): expected{expected} got{actual}"
                    );
                }
                assert_eq!(decoded.rgba[at + 3], 255);
            }
        }
    }
}

#[test]
fn vp8_fixed_matrix_preserves_sdr_palette() {
    roundtrip(VideoCodec::Vp8);
}

#[test]
fn vp9_signaled_matrix_preserves_sdr_palette() {
    roundtrip(VideoCodec::Vp9);
}

#[test]
fn av1_signaled_matrix_preserves_sdr_palette() {
    roundtrip(VideoCodec::Av1);
}
