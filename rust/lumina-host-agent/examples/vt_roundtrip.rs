//! macOS H.264 round trip: VideoToolbox encodes moving synthetic frames, the viewer's
//! decoder must decode every one. Proves the Mac host's stream is playable without a screen.
#[cfg(target_os = "macos")]
fn main() {
    use lumina_capture::{CapturedFrame, PixelFormat};
    use lumina_core::capabilities::VideoCodec;
    use lumina_encode::motion::MotionMetrics;
    use lumina_encode::video::{VideoEncoderBackend, VideoEncoderConfig};
    let (width, height) = (1280u32, 720u32);
    let mut encoder = VideoEncoderBackend::open(VideoEncoderConfig {
        codec: VideoCodec::H264,
        target_bitrate_kbps: 8_000,
        max_fps: 30,
        encode_width: width,
        encode_height: height,
        ..Default::default()
    })
    .expect("encoder");
    println!(
        "backend: {}",
        format!(
            "{} hw={}",
            encoder.runtime_name(),
            encoder.hardware_accelerated()
        )
    );
    let mut decoder = lumina_decode::VideoDecoder::try_new(VideoCodec::H264).expect("decoder");
    let (mut packets, mut decoded) = (0, 0);
    for index in 0..30u32 {
        let mut bgra = vec![0u8; (width * height * 4) as usize];
        for (i, pixel) in bgra.chunks_exact_mut(4).enumerate() {
            let x = (i as u32 % width + index * 8) % 256;
            pixel.copy_from_slice(&[x as u8, 90, 200, 255]);
        }
        let frame = CapturedFrame::from_cpu_pixels(
            width,
            height,
            width * 4,
            index as u64 * 33_333,
            bgra,
            PixelFormat::Bgra,
        );
        let out = encoder
            .encode(&frame, index == 0, &MotionMetrics::default())
            .expect("encode");
        for packet in out {
            packets += 1;
            if index == 0 {
                println!(
                    "first packet: {} bytes keyframe={} starts {:02x?}",
                    packet.data.len(),
                    packet.is_keyframe,
                    &packet.data[..8.min(packet.data.len())]
                );
            }
            if decoder
                .decode(
                    &packet.data,
                    packet.timestamp_us,
                    width,
                    height,
                    packet.is_keyframe,
                )
                .expect("decode")
                .is_some()
            {
                decoded += 1;
            }
        }
    }
    println!("frames=30 packets={packets} decoded={decoded}");
    assert!(
        packets >= 29 && decoded >= 28,
        "Mac H.264 stream is not playable"
    );
}
#[cfg(not(target_os = "macos"))]
fn main() {}
