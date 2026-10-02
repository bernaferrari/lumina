#[cfg(feature = "audio")]
pub mod audio;
pub mod diff;
pub mod fast_av1;
pub mod motion;
#[cfg(feature = "software-h264")]
pub mod software_h264;
#[cfg(feature = "svt-av1-encode")]
pub mod svt_av1;
pub mod video;
pub mod yuv;

#[cfg(feature = "vpx")]
pub mod vpx;

#[cfg(all(feature = "videotoolbox", target_os = "macos"))]
pub mod videotoolbox;

#[cfg(all(feature = "windows-mf", target_os = "windows"))]
pub mod mf_h264;
#[cfg(all(target_os = "linux", feature = "vaapi-encode"))]
pub mod vaapi;

#[cfg(feature = "audio")]
pub use audio::{pcm_i16_to_le_bytes, AudioDecoder, AudioEncoder, EncodedAudioFrame};
pub use diff::FrameDiff;
pub use fast_av1::FastAv1Tuning;
pub use motion::{compute_motion_diff, MotionMetrics};
#[cfg(feature = "svt-av1-encode")]
pub use svt_av1::SvtAv1Encoder;
#[cfg(all(target_os = "linux", feature = "vaapi-encode"))]
pub use vaapi::VaapiEncoder;
pub use video::{EncodedVideoFrame, VideoEncoder, VideoEncoderBackend, VideoEncoderConfig};
