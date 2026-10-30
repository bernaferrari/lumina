mod backend;

#[cfg(any(test, not(any(target_os = "android", target_os = "ios"))))]
mod capture_clock;

pub mod audio;

#[cfg(all(feature = "sck", target_os = "macos"))]
pub mod gpu_motion;

pub mod diff;
pub mod displays;
pub mod frame;
pub mod native_geometry;
pub mod pipeline;
pub mod scale;
pub mod shared_diff;

#[cfg(feature = "test-pattern")]
pub use backend::{TestPattern, TestPatternBackend};
pub use diff::{DirtyRect, FrameDiffer, TILE_SIZE, TileGrid, dirty_regions};
pub use displays::list_displays;
#[cfg(all(feature = "sck", target_os = "macos"))]
pub use frame::pixel_format_from_cv;
pub use frame::{CapturedFrame, PixelFormat};
pub use pipeline::{CaptureConfig, CapturePipeline};
pub use scale::{downscale_cpu_frame, downscale_for_encode};
pub use shared_diff::SharedFrameDiffer;

#[cfg(target_os = "linux")]
pub mod cursor;
#[cfg(any(target_os = "linux", test))]
mod cursor_image;
#[cfg(any(target_os = "linux", test))]
mod cursor_theme;
