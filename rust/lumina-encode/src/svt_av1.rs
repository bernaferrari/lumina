//! SVT-AV1 software encoder — 3-5× faster than rav1e with native screen-content coding.
//!
//! Uses the `shiguredo_svt_av1` crate (source-build feature compiles SVT-AV1 from
//! source statically into the binary — end users need nothing installed).
//!
//! Screen-Content Coding (SCC) advantages:
//! - Intra-block copy: "copy pixels from over there" for repeated UI elements
//! - Palette mode: 256-color LUT for text/code (few unique colors)
//! - 20-40% bitrate reduction on desktop content vs general video presets

use lumina_core::capabilities::VideoCodec;
use lumina_core::error::{LuminaError, Result};

use crate::video::EncodedVideoFrame;
use crate::yuv::Yuv420Frame;

/// SVT-AV1 encoder wrapping the shiguredo binding with screen-content coding.
pub struct SvtAv1Encoder {
    encoder: shiguredo_svt_av1::Encoder,
    width: u32,
    height: u32,
    needs_eos: bool,
}

impl SvtAv1Encoder {
    /// Create a new SVT-AV1 encoder configured for low-latency screen-content coding.
    pub fn new(width: u32, height: u32, bitrate_kbps: u32, fps: u32) -> Result<Self> {
        use shiguredo_svt_av1::*;

        if width < 64
            || height < 64
            || !width.is_multiple_of(2)
            || !height.is_multiple_of(2)
            || fps < 1
            || bitrate_kbps < 1
        {
            return Err(LuminaError::Codec(
                "invalid SVT-AV1 encoder parameters".into(),
            ));
        }

        let mut config = EncoderConfig::new(width as usize, height as usize, ColorFormat::I420);

        // Bitrate + FPS
        config.target_bit_rate = (bitrate_kbps as usize).saturating_mul(1000);
        config.fps_numerator = fps as usize;
        config.fps_denominator = 1;

        // Speed preset 9 = fast, real-time on modern CPUs (0=best quality, 13=fastest).
        config.enc_mode = 9;

        // CBR enables synchronous low-delay output and forced recovery frames.
        config.rate_control_mode = RcMode::Cbr;
        config.intra_refresh_type = Some(IntraRefreshType::KfRefresh);

        // === Screen-Content Coding (SCC) — the key win for desktop sharing ===
        // Mode 2 = screen content detection enabled (IntraBC + palette auto-selected).
        config.screen_content_mode = Some(2);

        // === Low-latency tuning ===
        // 2-second GOP (no long-term reference frames for low delay).
        config.intra_period_length = std::num::NonZeroUsize::new(fps.saturating_mul(2) as usize);
        config.scene_change_detection = false; // we do our own motion detection
        config.look_ahead_distance = Some(0);

        // Disable heavy filters for speed (text stays sharp without them).
        config.enable_restoration_filtering = Some(0); // no restoration
        config.cdef_level = Some(0); // no CDEF

        // Threading.
        config.level_of_parallelism = Some(
            std::thread::available_parallelism()
                .map(|n| n.get() as u32)
                .unwrap_or(4),
        );

        let encoder = Encoder::new(config)
            .map_err(|e| LuminaError::Codec(format!("SVT-AV1 encoder init failed: {e}")))?;

        tracing::info!(
            "SVT-AV1 encoder initialized ({}x{}, SCC mode 2, preset 9, {} kbps)",
            width,
            height,
            bitrate_kbps
        );

        Ok(Self {
            encoder,
            width,
            height,
            needs_eos: false,
        })
    }

    pub(crate) fn encode_packet(
        &mut self,
        frame: &Yuv420Frame,
        timestamp_us: u64,
        force_keyframe: bool,
    ) -> Result<EncodedVideoFrame> {
        self.validate_yuv_frame(frame)?;
        let frame_data = shiguredo_svt_av1::FrameData::I420 {
            y: &frame.y_plane,
            u: &frame.u_plane,
            v: &frame.v_plane,
        };
        let options = shiguredo_svt_av1::EncodeOptions { force_keyframe };
        self.encoder
            .encode(&frame_data, &options)
            .map_err(|e| LuminaError::Codec(format!("SVT-AV1 encode failed: {e}")))?;
        self.needs_eos = true;
        let encoded = self
            .encoder
            .next_frame()
            .map_err(|e| LuminaError::Codec(format!("SVT-AV1 packet read failed: {e}")))?
            .ok_or_else(|| {
                LuminaError::Codec("SVT-AV1 low-delay encode produced no synchronous output".into())
            })?;
        Ok(EncodedVideoFrame {
            data: encoded.data().to_vec(),
            is_keyframe: encoded.is_keyframe(),
            timestamp_us,
            width: self.width,
            height: self.height,
            codec: VideoCodec::Av1,
        })
    }

    /// Encode one YUV420 frame → AV1 packets.
    pub fn encode(&mut self, frame: &Yuv420Frame) -> Result<Vec<Vec<u8>>> {
        self.encode_packet(frame, 0, false)
            .map(|packet| vec![packet.data])
    }

    /// Force a keyframe on the next encode call.
    pub fn force_keyframe(&mut self, frame: &Yuv420Frame) -> Result<Vec<Vec<u8>>> {
        self.encode_packet(frame, 0, true)
            .map(|packet| vec![packet.data])
    }

    fn validate_yuv_frame(&self, frame: &Yuv420Frame) -> Result<()> {
        let invalid = || LuminaError::Codec("invalid SVT-AV1 YUV frame".into());
        if frame.width != self.width
            || frame.height != self.height
            || frame.y_stride != self.width as usize
            || frame.uv_stride != (self.width / 2) as usize
        {
            return Err(invalid());
        }
        let y_required = frame
            .y_stride
            .checked_mul(frame.height as usize)
            .ok_or_else(invalid)?;
        let uv_required = frame
            .uv_stride
            .checked_mul((frame.height / 2) as usize)
            .ok_or_else(invalid)?;
        if frame.y_plane.len() < y_required
            || frame.u_plane.len() < uv_required
            || frame.v_plane.len() < uv_required
        {
            return Err(invalid());
        }
        Ok(())
    }

    /// Flush remaining packets after the last frame.
    pub fn flush(&mut self) -> Result<Vec<Vec<u8>>> {
        self.encoder
            .finish()
            .map_err(|e| LuminaError::Codec(format!("SVT-AV1 finish failed: {e}")))?;
        self.needs_eos = false;

        self.drain_packets()
    }

    /// Drain every packet the encoder has ready. `next_frame` yields `Ok(None)`
    /// once the queue is empty and `Err` on an encoder failure, which is
    /// propagated instead of being mistaken for an empty queue.
    fn drain_packets(&mut self) -> Result<Vec<Vec<u8>>> {
        let mut packets = Vec::new();
        while let Some(encoded) = self
            .encoder
            .next_frame()
            .map_err(|e| LuminaError::Codec(format!("SVT-AV1 packet drain failed: {e}")))?
        {
            packets.push(encoded.data().to_vec());
        }
        Ok(packets)
    }
}

impl Drop for SvtAv1Encoder {
    fn drop(&mut self) {
        if self.needs_eos {
            let _ = self.encoder.finish();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn gray_frame(width: u32, height: u32) -> Yuv420Frame {
        let (w, h) = (width as usize, height as usize);
        Yuv420Frame {
            y_plane: vec![128; w * h],
            u_plane: vec![128; (w / 2) * (h / 2)],
            v_plane: vec![128; (w / 2) * (h / 2)],
            y_stride: w,
            uv_stride: w / 2,
            width,
            height,
        }
    }

    #[test]
    fn encoded_frames_drain_to_av1_packets_by_flush() {
        let mut encoder = SvtAv1Encoder::new(64, 64, 500, 30).expect("SVT-AV1 encoder");
        let frame = gray_frame(64, 64);
        let mut packets = encoder.force_keyframe(&frame).expect("keyframe");
        for _ in 0..3 {
            packets.extend(encoder.encode(&frame).expect("encode"));
        }
        packets.extend(encoder.flush().expect("flush"));

        assert!(
            packets.len() >= 4,
            "one packet per frame, got {}",
            packets.len()
        );
        assert!(packets.iter().all(|packet| !packet.is_empty()));
    }

    #[test]
    fn rejects_invalid_encoder_parameters() {
        for (width, height, bitrate, fps) in [
            (0, 64, 500, 30),
            (64, 0, 500, 30),
            (63, 64, 500, 30),
            (64, 63, 500, 30),
            (64, 64, 0, 30),
            (64, 64, 500, 0),
        ] {
            assert!(SvtAv1Encoder::new(width, height, bitrate, fps).is_err());
        }
    }

    #[test]
    fn validates_frame_geometry_strides_and_plane_lengths() {
        let encoder = SvtAv1Encoder::new(64, 64, 500, 30).expect("SVT-AV1 encoder");
        let valid = gray_frame(64, 64);
        encoder.validate_yuv_frame(&valid).unwrap();

        let mut wrong_size = valid.clone();
        wrong_size.width = 62;
        assert!(encoder.validate_yuv_frame(&wrong_size).is_err());

        let mut wrong_stride = valid.clone();
        wrong_stride.y_stride += 1;
        assert!(encoder.validate_yuv_frame(&wrong_stride).is_err());

        let mut truncated = valid.clone();
        truncated.y_plane.pop();
        assert!(encoder.validate_yuv_frame(&truncated).is_err());

        let mut truncated_chroma = valid.clone();
        truncated_chroma.u_plane.pop();
        assert!(encoder.validate_yuv_frame(&truncated_chroma).is_err());
    }
}
