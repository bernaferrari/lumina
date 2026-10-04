//! Backend-selected exact change detection. CPU H264 consumes full frames, so
//! it needs neither tile rectangles nor a copied tile-comparison baseline.
use std::sync::Arc;

use lumina_capture::{CapturedFrame, DirtyRect, FrameDiffer, SharedFrameDiffer};
use lumina_core::error::Result;
use lumina_encode::video::VideoEncoderBackend;

pub(crate) enum FrameAnalysis {
    Tiles(FrameDiffer),
    FullFrame(SharedFrameDiffer),
}

impl FrameAnalysis {
    pub fn for_encoder(encoder: &VideoEncoderBackend) -> Self {
        if encoder.uses_full_frame_change_detection() {
            Self::FullFrame(SharedFrameDiffer::default())
        } else {
            Self::Tiles(FrameDiffer::new())
        }
    }

    pub fn diff(&mut self, frame: &Arc<CapturedFrame>) -> Result<Vec<DirtyRect>> {
        match self {
            Self::Tiles(differ) => differ.diff(frame),
            Self::FullFrame(differ) => Ok(if differ.changed(frame)? {
                vec![DirtyRect {
                    x: 0,
                    y: 0,
                    width: frame.width,
                    height: frame.height,
                }]
            } else {
                Vec::new()
            }),
        }
    }

    pub fn reset(&mut self) {
        match self {
            Self::Tiles(differ) => differ.reset(),
            Self::FullFrame(differ) => differ.reset(),
        }
    }
}
