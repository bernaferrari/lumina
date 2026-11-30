#![cfg(all(target_os = "macos", feature = "macos-hw"))]

use lumina_capture::{CapturedFrame, PixelFormat};
use lumina_core::capabilities::VideoCodec;
use lumina_decode::VideoDecoder;
use lumina_encode::motion::MotionMetrics;
use lumina_encode::video::{EncoderPreference, VideoEncoderBackend, VideoEncoderConfig};

#[test]
#[ignore = "requires macOS VideoToolbox H.264 encode/decode"]
fn packed_capture_preserves_color_and_pts() {
    let mut encoder = VideoEncoderBackend::open_with_preference(
        VideoEncoderConfig {
            codec: VideoCodec::H264,
            encode_width: 64,
            encode_height: 64,
            max_fps: 30,
            ..Default::default()
        },
        EncoderPreference::Gpu,
    )
    .expect("VideoToolbox H.264 encoder");
    let mut decoder = VideoDecoder::try_new(VideoCodec::H264).expect("H.264 decoder");

    for (format, timestamp_us) in [(PixelFormat::Rgba, 123_457), (PixelFormat::Bgra, 987_653)] {
        let stride = 65 * 4 + 12;
        let mut data = vec![0_u8; stride * 65];
        let red = if format == PixelFormat::Rgba {
            [255, 0, 0, 255]
        } else {
            [0, 0, 255, 255]
        };
        for row in data.chunks_exact_mut(stride) {
            for pixel in row[..65 * 4].as_chunks_mut::<4>().0 {
                pixel.copy_from_slice(&red);
            }
        }
        let frame =
            CapturedFrame::from_cpu_pixels(65, 65, stride as u32, timestamp_us, data, format);
        let packets = encoder
            .encode(&frame, true, &MotionMetrics::default())
            .expect("encode red frame");
        assert_eq!(packets.len(), 1);
        let packet = &packets[0];
        assert!(!packet.data.is_empty());
        assert!(packet.is_keyframe);
        assert_eq!(
            (packet.width, packet.height, packet.timestamp_us),
            (64, 64, timestamp_us)
        );

        let decoded = decoder
            .decode(
                &packet.data,
                packet.timestamp_us,
                packet.width,
                packet.height,
                packet.is_keyframe,
            )
            .expect("decode red frame")
            .expect("decoded frame");
        assert_eq!(
            (decoded.width, decoded.height, decoded.timestamp_us),
            (64, 64, timestamp_us)
        );
        let center = ((decoded.height as usize / 2) * decoded.width as usize
            + decoded.width as usize / 2)
            * 4;
        let pixel = &decoded.rgba[center..center + 4];
        assert!(
            pixel[0] > 180 && pixel[1] < 60 && pixel[2] < 60,
            "center pixel must be red, got {pixel:?} for {format:?}"
        );
    }
}
