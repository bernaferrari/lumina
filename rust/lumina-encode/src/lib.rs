pub mod audio;
pub mod diff;
pub mod video;
pub mod yuv;

#[cfg(all(feature = "videotoolbox", target_os = "macos"))]
pub mod videotoolbox;

pub use audio::{AudioEncoder, EncodedAudioFrame};
pub use diff::FrameDiff;
pub use video::{EncodedVideoFrame, VideoEncoder, VideoEncoderBackend, VideoEncoderConfig};