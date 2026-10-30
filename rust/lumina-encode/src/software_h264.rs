//! Synchronous CPU H.264 for hosts where GPU capture/encoding is unsafe.
//! OpenH264 is built from source; no runtime download or device access.
use lumina_capture::{CapturedFrame, PixelFormat};
use lumina_core::{
    capabilities::VideoCodec,
    error::{LuminaError, Result},
};
use openh264::{
    OpenH264API, Timestamp,
    encoder::{
        BitRate, Complexity, Encoder, EncoderConfig, FrameRate, FrameType, QpRange,
        RateControlMode, UsageType, VuiConfig,
    },
    formats::YUVSlices,
};

use crate::{
    video::{EncodedVideoFrame, VideoEncoderConfig},
    yuv::{ColorMatrix, Yuv420Frame, rgba_to_yuv420_into},
};

pub struct SoftwareH264Encoder {
    encoder: Encoder,
    yuv: Yuv420Frame,
    origin_us: Option<u64>,
    last_ms: u64,
}

impl SoftwareH264Encoder {
    pub fn new(config: VideoEncoderConfig) -> Result<Self> {
        if config.codec != VideoCodec::H264 || config.color_matrix != ColorMatrix::Bt709 {
            return Err(LuminaError::Codec(
                "CPU H264 requires H264 with BT.709 SDR color".into(),
            ));
        }
        if !(1..=120).contains(&config.max_fps)
            || !(1..=100_000).contains(&config.target_bitrate_kbps)
        {
            return Err(LuminaError::Codec(
                "invalid CPU H264 frame rate or bitrate".into(),
            ));
        }
        validate_size(config.encode_width, config.encode_height)?;
        let threads = std::thread::available_parallelism()
            .map(|n| n.get().clamp(1, 8) as u16)
            .unwrap_or(1);
        let settings = EncoderConfig::new()
            .bitrate(BitRate::from_bps(config.target_bitrate_kbps * 1000))
            .max_frame_rate(FrameRate::from_hz(config.max_fps as f32))
            .usage_type(UsageType::ScreenContentRealTime)
            .rate_control_mode(RateControlMode::Bitrate)
            // OpenH264 replaces its default 0..51 range with 26..35 for screen
            // content. That floor prevents extra bandwidth from refining text.
            // Permit sharper inter frames while retaining the existing QP35 ceiling.
            .qp(QpRange::new(16, 35))
            .skip_frames(false)
            .complexity(Complexity::Low)
            .num_threads(threads)
            .vui(VuiConfig::bt709());
        let encoder =
            Encoder::with_api_config(OpenH264API::from_source(), settings).map_err(codec_error)?;
        Ok(Self {
            encoder,
            yuv: Yuv420Frame::default(),
            origin_us: None,
            last_ms: 0,
        })
    }

    pub fn encode_into(
        &mut self,
        frame: &CapturedFrame,
        force_keyframe: bool,
        out: &mut Vec<EncodedVideoFrame>,
    ) -> Result<()> {
        out.clear();
        validate_frame(frame)?;
        rgba_to_yuv420_into(frame, ColorMatrix::Bt709, &mut self.yuv)?;
        let source = YUVSlices::new(
            (&self.yuv.y_plane, &self.yuv.u_plane, &self.yuv.v_plane),
            (frame.width as usize, frame.height as usize),
            (self.yuv.y_stride, self.yuv.uv_stride, self.yuv.uv_stride),
        );
        if force_keyframe {
            self.encoder.force_intra_frame();
        }
        // Clock corrections must not send backwards PTS into rate control.
        // Wire timestamps retain the capture timestamp for latency accounting.
        let origin = *self.origin_us.get_or_insert(frame.timestamp_us);
        let timestamp_ms = (frame.timestamp_us.saturating_sub(origin) / 1000)
            .max(self.last_ms)
            .min(i64::MAX as u64);
        self.last_ms = timestamp_ms;
        let packet = self
            .encoder
            .encode_at(&source, Timestamp::from_millis(timestamp_ms))
            .map_err(codec_error)?;
        let is_keyframe = matches!(packet.frame_type(), FrameType::IDR);
        let data = packet.to_vec();
        if data.is_empty() {
            return Err(LuminaError::Codec(
                "CPU H264 unexpectedly skipped a frame".into(),
            ));
        }
        out.push(EncodedVideoFrame {
            data,
            is_keyframe,
            timestamp_us: frame.timestamp_us,
            width: frame.width,
            height: frame.height,
            codec: VideoCodec::H264,
        });
        Ok(())
    }
}

fn codec_error(error: openh264::Error) -> LuminaError {
    LuminaError::Codec(format!("CPU H264: {error}"))
}

fn validate_size(width: u32, height: u32) -> Result<()> {
    if !(16..=3840).contains(&width)
        || !(16..=2160).contains(&height)
        || !width.is_multiple_of(2)
        || !height.is_multiple_of(2)
    {
        return Err(LuminaError::Codec(
            "CPU H264 requires even dimensions from 16x16 through 3840x2160".into(),
        ));
    }
    Ok(())
}

fn validate_frame(frame: &CapturedFrame) -> Result<()> {
    validate_size(frame.width, frame.height)?;
    let row_bytes = match frame.format {
        PixelFormat::Rgba | PixelFormat::Bgra => frame.width as usize * 4,
        PixelFormat::Nv12 => frame.width as usize,
    };
    let rows = frame.height as usize
        + if matches!(frame.format, PixelFormat::Nv12) {
            frame.height as usize / 2
        } else {
            0
        };
    if (frame.stride as usize) < row_bytes
        || (frame.stride as usize)
            .checked_mul(rows)
            .is_none_or(|len| frame.data.len() < len)
    {
        return Err(LuminaError::Codec(
            "truncated CPU H264 frame or invalid stride".into(),
        ));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    fn frame(width: u32, height: u32, timestamp_us: u64) -> CapturedFrame {
        CapturedFrame::from_cpu_pixels(
            width,
            height,
            width * 4,
            timestamp_us,
            vec![128; (width * height * 4) as usize],
            PixelFormat::Rgba,
        )
    }
    fn encoder() -> SoftwareH264Encoder {
        SoftwareH264Encoder::new(VideoEncoderConfig {
            codec: VideoCodec::H264,
            encode_width: 64,
            encode_height: 64,
            ..Default::default()
        })
        .unwrap()
    }
    #[test]
    fn small_antialiased_screen_text_retains_fidelity_after_inter_frames() {
        // Synthetic glyphs, not a screenshot: antialiased edges expose the
        // screen encoder's implicit QP26 quality floor on otherwise quiet UI.
        let glyphs = [
            [16, 16, 16, 16, 16, 16, 31],
            [17, 17, 17, 17, 17, 17, 14],
            [17, 27, 21, 21, 17, 17, 17],
            [31, 4, 4, 4, 4, 4, 31],
            [17, 25, 25, 21, 19, 19, 17],
            [14, 17, 17, 31, 17, 17, 17],
        ];
        let (width, height) = (160u32, 64u32);
        let mut rgba = vec![0u8; (width * height * 4) as usize];
        for y in 0..height {
            for x in 0..width {
                let mut covered = 0;
                for dy in 0..3 {
                    for dx in 0..3 {
                        let (sx, sy) = ((x * 3 + dx) as i32 - 10, (y * 3 + dy) as i32 - 10);
                        if sx >= 0 && sy >= 0 && sx % 33 < 30 && sy % 54 < 48 {
                            let glyph = glyphs[(sx / 33) as usize % glyphs.len()];
                            covered += i32::from(
                                glyph[(sy % 54 * 7 / 48) as usize] & (1 << (4 - sx % 33 * 5 / 30))
                                    != 0,
                            );
                        }
                    }
                }
                let level = (18 + covered * 212 / 9) as u8;
                let at = ((y * width + x) * 4) as usize;
                rgba[at..at + 4].copy_from_slice(&[level, level, level, 255]);
            }
        }
        let source =
            CapturedFrame::from_cpu_pixels(width, height, width * 4, 0, rgba, PixelFormat::Rgba);
        let mut encoder = SoftwareH264Encoder::new(VideoEncoderConfig {
            codec: VideoCodec::H264,
            encode_width: width,
            encode_height: height,
            target_bitrate_kbps: 12000,
            max_fps: 60,
            ..Default::default()
        })
        .unwrap();
        let mut decoder = openh264::decoder::Decoder::new().unwrap();
        let mut packets = Vec::new();
        let mut rgb = vec![0; (width * height * 3) as usize];
        let mse_for = |rgb: &[u8]| {
            rgb.chunks_exact(3)
                .zip(source.data.chunks_exact(4))
                .map(|(actual, expected)| {
                    let delta = f64::from(actual[0]) - f64::from(expected[0]);
                    delta * delta
                })
                .sum::<f64>()
                / f64::from(width * height)
        };
        let mut first_mse = 0.0;
        for index in 0..31 {
            let mut frame = source.clone();
            frame.timestamp_us = index * 16_667;
            encoder.encode_into(&frame, false, &mut packets).unwrap();
            decoder
                .decode(&packets[0].data)
                .unwrap()
                .unwrap()
                .write_rgb8(&mut rgb);
            if index == 0 {
                first_mse = mse_for(&rgb);
            }
        }
        let mse = mse_for(&rgb);
        assert!(
            mse < 12.0,
            "small screen text must retain fine edges; luma MSE={mse}"
        );
        assert!(
            first_mse < 12.0,
            "initial synthetic text must retain fine edges; luma MSE={first_mse}"
        );
    }
    #[test]
    fn real_annex_b_idr_decodes_and_requested_recovery_is_independent() {
        let mut encoder = encoder();
        let mut packets = Vec::new();
        for index in 0..4 {
            let source = frame(64, 64, 1_000_000 + index * 33_333);
            encoder
                .encode_into(&source, index == 3, &mut packets)
                .unwrap();
            assert_eq!(packets.len(), 1);
            let packet = &packets[0];
            assert_eq!(packet.timestamp_us, source.timestamp_us);
            assert_eq!(packet.codec, VideoCodec::H264);
            assert!(packet.data.starts_with(&[0, 0, 0, 1]));
            if index == 0 || index == 3 {
                assert!(packet.is_keyframe);
                let mut decoder = openh264::decoder::Decoder::new().unwrap();
                let image = decoder
                    .decode(&packet.data)
                    .unwrap()
                    .expect("IDR must decode independently with SPS/PPS");
                use openh264::formats::YUVSource;
                assert_eq!(image.dimensions(), (64, 64));
            }
        }
    }
    #[test]
    fn resolution_changes_produce_an_independently_decodable_idr() {
        let mut encoder = encoder();
        let mut packets = Vec::new();
        encoder
            .encode_into(&frame(64, 64, 1000), false, &mut packets)
            .unwrap();
        encoder
            .encode_into(&frame(96, 48, 34000), false, &mut packets)
            .unwrap();
        assert!(packets[0].is_keyframe);
        let mut decoder = openh264::decoder::Decoder::new().unwrap();
        let image = decoder.decode(&packets[0].data).unwrap().unwrap();
        use openh264::formats::YUVSource;
        assert_eq!(image.dimensions(), (96, 48));
    }
    #[test]
    fn malformed_input_fails_before_native_codec() {
        let mut encoder = encoder();
        let mut packets = Vec::new();
        for mut input in [frame(0, 64, 0), frame(65, 64, 0), frame(64, 64, 0)] {
            input.data.truncate(8);
            assert!(encoder.encode_into(&input, false, &mut packets).is_err());
        }
        let mut input = frame(64, 64, 0);
        input.stride = 63;
        assert!(encoder.encode_into(&input, false, &mut packets).is_err());
    }
}
