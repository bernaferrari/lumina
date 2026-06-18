pub mod video;

#[cfg(feature = "vpx")]
mod vpx;

pub use video::{DecodedFrame, VideoDecoder};