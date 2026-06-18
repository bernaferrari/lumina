//! macOS VideoToolbox encoder hook (feature `videotoolbox`).
//!
//! Delegates to rav1e until VTCompressionSession wiring is complete.

use lumina_core::error::{LuminaError, Result};
use lumina_capture::CapturedFrame;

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
    ) -> Result<Vec<EncodedVideoFrame>> {
        self.fallback.encode(frame, force_keyframe)
    }

    pub fn drain_packets(&mut self) -> Result<Vec<EncodedVideoFrame>> {
        self.fallback.drain_packets()
    }
}

pub fn unsupported_on_this_platform() -> LuminaError {
    LuminaError::Encode("VideoToolbox encoder is only available on macOS".into())
}