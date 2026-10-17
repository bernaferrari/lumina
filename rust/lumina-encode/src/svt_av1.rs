//! SVT-AV1 software encoder — 3-5× faster than rav1e with native screen-content coding.
//!
//! Uses the `shiguredo_svt_av1` crate (source-build feature compiles SVT-AV1 from
//! source statically into the binary — end users need nothing installed).
//!
//! Screen-Content Coding (SCC) advantages:
//! - Intra-block copy: "copy pixels from over there" for repeated UI elements
//! - Palette mode: 256-color LUT for text/code (few unique colors)
//! - 20-40% bitrate reduction on desktop content vs general video presets

use lumina_core::error::{LuminaError, Result};

use crate::yuv::Yuv420Frame;

/// SVT-AV1 encoder wrapping the shiguredo binding with screen-content coding.
pub struct SvtAv1Encoder {
    encoder: shiguredo_svt_av1::Encoder,
}

impl SvtAv1Encoder {
    /// Create a new SVT-AV1 encoder configured for low-latency screen-content coding.
    pub fn new(width: u32, height: u32, bitrate_kbps: u32, fps: u32) -> Result<Self> {
        use shiguredo_svt_av1::*;

        let mut config = EncoderConfig::new(width as usize, height as usize, ColorFormat::I420);

        // Bitrate + FPS
        config.target_bit_rate = (bitrate_kbps as usize) * 1000;
        config.fps_numerator = fps as usize;
        config.fps_denominator = 1;

        // Speed preset 9 = fast, real-time on modern CPUs (0=best quality, 13=fastest).
        config.enc_mode = 9;

        // VBR for quality; SVT-AV1 supports low-delay in VBR.
        config.rate_control_mode = RcMode::Vbr;

        // === Screen-Content Coding (SCC) — the key win for desktop sharing ===
        // Mode 2 = screen content detection enabled (IntraBC + palette auto-selected).
        config.screen_content_mode = Some(2);

        // === Low-latency tuning ===
        // 2-second GOP (no long-term reference frames for low delay).
        config.intra_period_length = std::num::NonZeroUsize::new((fps * 2) as usize);
        config.scene_change_detection = false; // we do our own motion detection
        config.look_ahead_distance = Some(1); // minimal lookahead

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

        Ok(Self { encoder })
    }

    /// Encode one YUV420 frame → AV1 packets.
    pub fn encode(&mut self, frame: &Yuv420Frame) -> Result<Vec<Vec<u8>>> {
        let frame_data = shiguredo_svt_av1::FrameData::I420 {
            y: &frame.y_plane,
            u: &frame.u_plane,
            v: &frame.v_plane,
        };

        let options = shiguredo_svt_av1::EncodeOptions {
            force_keyframe: false,
        };

        self.encoder
            .encode(&frame_data, &options)
            .map_err(|e| LuminaError::Codec(format!("SVT-AV1 encode failed: {e}")))?;

        self.drain_packets()
    }

    /// Force a keyframe on the next encode call.
    pub fn force_keyframe(&mut self, frame: &Yuv420Frame) -> Result<Vec<Vec<u8>>> {
        let frame_data = shiguredo_svt_av1::FrameData::I420 {
            y: &frame.y_plane,
            u: &frame.u_plane,
            v: &frame.v_plane,
        };

        let options = shiguredo_svt_av1::EncodeOptions {
            force_keyframe: true,
        };

        self.encoder
            .encode(&frame_data, &options)
            .map_err(|e| LuminaError::Codec(format!("SVT-AV1 keyframe encode failed: {e}")))?;

        self.drain_packets()
    }

    /// Flush remaining packets after the last frame.
    pub fn flush(&mut self) -> Result<Vec<Vec<u8>>> {
        self.encoder
            .finish()
            .map_err(|e| LuminaError::Codec(format!("SVT-AV1 finish failed: {e}")))?;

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
}
