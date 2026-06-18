pub mod video;

#[cfg(feature = "vpx")]
mod vpx;

#[cfg(feature = "videotoolbox")]
pub mod videotoolbox;

pub use video::{DecodedFrame, VideoDecoder};