mod backend;

pub mod displays;
pub mod frame;
pub mod pipeline;
pub mod privacy;
pub mod scale;

pub use displays::list_displays;
pub use frame::{CapturedFrame, PixelFormat};
pub use pipeline::{CaptureConfig, CapturePipeline};
pub use privacy::black_frame;
pub use scale::downscale_for_encode;