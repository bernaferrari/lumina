//! macOS VideoToolbox encoder hook (feature `videotoolbox`).
//!
//! Chrome RD parity: AV1-first (VP9 is web decode fallback only). Uses rav1e
//! software AV1 today; VT hardware AV1 lands when `VTCompressionSession` wiring
//! is complete on macOS 14+ Apple Silicon.

use lumina_core::error::{LuminaError, Result};
use lumina_capture::CapturedFrame;

use crate::motion::MotionMetrics;
use crate::video::{EncodedVideoFrame, VideoEncoder, VideoEncoderConfig};

pub struct VideoToolboxEncoder {
    fallback: VideoEncoder,
}

impl VideoToolboxEncoder {
    pub fn new(config: VideoEncoderConfig) -> Result<Self> {
        Ok(Self {
            fallback: VideoEncoder::new(config)?,
        })
    }

    pub fn encode(
        &mut self,
        frame: &CapturedFrame,
        force_keyframe: bool,
        motion: &MotionMetrics,
    ) -> Result<Vec<EncodedVideoFrame>> {
        self.fallback.encode(frame, force_keyframe, motion)
    }

    pub fn drain_packets(&mut self) -> Result<Vec<EncodedVideoFrame>> {
        self.fallback.drain_packets()
    }
}

pub fn unsupported_on_this_platform() -> LuminaError {
    LuminaError::Encode("VideoToolbox encoder is only available on macOS".into())
}