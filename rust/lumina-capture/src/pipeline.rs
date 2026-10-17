use lumina_core::error::Result;

use crate::backend::{self, CaptureBackend};
use crate::frame::CapturedFrame;

#[derive(Debug, Clone)]
pub struct CaptureConfig {
    pub display_index: usize,
    pub display_name: Option<String>,
    pub target_fps: u32,
    /// Include the cursor on backends that support embedding it. Disable for
    /// viewers using a local pointer so its position never waits for video.
    pub show_cursor: bool,
    pub region_x: Option<u32>,
    pub region_y: Option<u32>,
    pub region_width: Option<u32>,
    pub region_height: Option<u32>,
}

impl Default for CaptureConfig {
    fn default() -> Self {
        Self {
            display_index: 0,
            display_name: None,
            target_fps: 60,
            show_cursor: true,
            region_x: None,
            region_y: None,
            region_width: None,
            region_height: None,
        }
    }
}

pub struct CapturePipeline {
    backend: Box<dyn CaptureBackend>,
    frame_count: u64,
}

impl CapturePipeline {
    pub fn new(config: CaptureConfig) -> Result<Self> {
        let backend = backend::create(&config)?;
        Ok(Self {
            backend,
            frame_count: 0,
        })
    }

    /// Build a pipeline around an already-constructed backend (e.g. the
    /// synthetic test pattern), instead of the platform screen backend
    /// selected by [`backend::create`](crate::backend::create).
    pub fn with_backend(backend: Box<dyn CaptureBackend>) -> Self {
        Self {
            backend,
            frame_count: 0,
        }
    }

    pub fn capture_frame(&mut self) -> Result<CapturedFrame> {
        self.frame_count += 1;
        self.backend.capture_frame()
    }

    pub fn pause(&mut self) {
        self.backend.pause();
    }

    pub fn last_frame_timing(&self) -> Option<backend::CaptureTiming> {
        self.backend.last_frame_timing()
    }

    /// Current backend index after any native output re-enumeration.
    pub fn active_display_index(&self) -> Option<usize> {
        self.backend.active_display_index()
    }

    pub fn active_output_name(&self) -> Option<&str> {
        self.backend.active_output_name()
    }

    pub fn selected_output_available(&self) -> Option<bool> {
        self.backend.selected_output_available()
    }

    pub fn frames_captured(&self) -> u64 {
        self.frame_count
    }
}
