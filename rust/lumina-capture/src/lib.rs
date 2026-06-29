mod backend;

pub mod audio;

#[cfg(all(feature = "sck", target_os = "macos"))]
pub mod gpu_motion;

pub mod displays;
pub mod frame;
pub mod diff;
pub mod pipeline;
pub mod privacy;
pub mod scale;

pub use displays::list_displays;
pub use frame::{CapturedFrame, PixelFormat};
pub use diff::{dirty_regions, DirtyRect, FrameDiffer, TileGrid, TILE_SIZE};
#[cfg(all(feature = "sck", target_os = "macos"))]
pub use frame::pixel_format_from_cv;
pub use pipeline::{CaptureConfig, CapturePipeline};
#[cfg(feature = "camera")]
pub use backend::{CameraBackend, CameraConfig};
pub use privacy::black_frame;
pub use scale::downscale_for_encode;