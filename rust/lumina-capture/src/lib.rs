mod backend;

pub mod audio;

#[cfg(all(feature = "sck", target_os = "macos"))]
pub mod gpu_motion;

pub mod displays;
pub mod frame;
pub mod pipeline;
pub mod privacy;
pub mod scale;

pub use displays::list_displays;
pub use frame::{CapturedFrame, PixelFormat};
#[cfg(all(feature = "sck", target_os = "macos"))]
pub use frame::pixel_format_from_cv;
pub use pipeline::{CaptureConfig, CapturePipeline};
#[cfg(feature = "camera")]
pub use backend::{CameraBackend, CameraConfig};
pub use privacy::black_frame;
pub use scale::downscale_for_encode;