//! Exact whole-frame change detection for encoders that do not consume tiles.
//! The baseline borrows immutable captured pixels; it never copies their bytes.
use std::sync::Arc;

use crate::{CapturedFrame, PixelFormat};
use lumina_core::error::Result;
use lumina_core::frame_layout::FrameLayout;

#[derive(Default)]
pub struct SharedFrameDiffer {
    previous: Option<Arc<CapturedFrame>>,
}

impl SharedFrameDiffer {
    /// Validate before comparing or retaining a frame. Padding and timestamps
    /// do not alter pixels; format, stride and geometry changes always redraw.
    /// An invalid frame leaves the last valid baseline intact.
    pub fn changed(&mut self, frame: &Arc<CapturedFrame>) -> Result<bool> {
        let layout = match frame.format {
            PixelFormat::Rgba | PixelFormat::Bgra => {
                FrameLayout::rgba(frame.width, frame.height, frame.stride, frame.data.len())?
            }
            PixelFormat::Nv12 => FrameLayout::nv12(
                frame.width,
                frame.height,
                frame.stride as usize,
                frame.data.len(),
            )?,
        };
        let changed = self.previous.as_ref().is_none_or(|previous| {
            previous.width != frame.width
                || previous.height != frame.height
                || previous.stride != frame.stride
                || previous.format != frame.format
                || !pixels_equal(previous, frame, layout)
        });
        self.previous = Some(Arc::clone(frame));
        Ok(changed)
    }

    pub fn reset(&mut self) {
        self.previous = None;
    }
}

fn pixels_equal(previous: &CapturedFrame, frame: &CapturedFrame, layout: FrameLayout) -> bool {
    if layout.is_packed() {
        return previous.data[..layout.total_bytes()] == frame.data[..layout.total_bytes()];
    }
    let row_bytes = frame.width as usize
        * match frame.format {
            PixelFormat::Rgba | PixelFormat::Bgra => 4,
            PixelFormat::Nv12 => 1,
        };
    let stride = frame.stride as usize;
    previous.data[..layout.total_bytes()]
        .chunks_exact(stride)
        .zip(frame.data[..layout.total_bytes()].chunks_exact(stride))
        .all(|(a, b)| a[..row_bytes] == b[..row_bytes])
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::PixelFormat;

    fn frame() -> Arc<CapturedFrame> {
        Arc::new(CapturedFrame::from_cpu_pixels(
            64,
            64,
            256,
            1,
            vec![31; 64 * 64 * 4],
            PixelFormat::Rgba,
        ))
    }

    #[test]
    fn unchanged_baseline_retains_shared_pixels_until_replaced_or_reset() {
        let original = frame();
        let retained = Arc::downgrade(&original);
        let mut differ = SharedFrameDiffer::default();
        assert!(differ.changed(&original).unwrap());
        drop(original);
        let original = retained
            .upgrade()
            .expect("baseline must retain captured pixels");
        assert!(!differ.changed(&original).unwrap());
        drop(original);
        let next = frame();
        assert!(!differ.changed(&next).unwrap());
        assert!(
            retained.upgrade().is_none(),
            "replacement releases old pixels"
        );
        let retained = Arc::downgrade(&next);
        drop(next);
        differ.reset();
        assert!(
            retained.upgrade().is_none(),
            "reset releases retained pixels"
        );
        assert!(differ.changed(&frame()).unwrap());
    }

    #[test]
    fn every_visible_channel_and_edge_pixel_change_redraws() {
        let original = frame();
        let mut differ = SharedFrameDiffer::default();
        assert!(differ.changed(&original).unwrap());
        for offset in [0, 1, 2, 3, 63 * 256 + 63 * 4, 64 * 256 - 1] {
            let mut changed = (*original).clone();
            changed.data[offset] = 32;
            assert!(differ.changed(&Arc::new(changed)).unwrap());
            assert!(differ.changed(&original).unwrap());
        }
        let mut timestamp_only = (*original).clone();
        timestamp_only.timestamp_us = 900;
        assert!(!differ.changed(&Arc::new(timestamp_only)).unwrap());
    }

    #[test]
    fn padding_is_ignored_but_stride_geometry_and_format_are_not() {
        let original = Arc::new(CapturedFrame::from_cpu_pixels(
            2,
            2,
            12,
            1,
            vec![31; 24],
            PixelFormat::Rgba,
        ));
        let mut differ = SharedFrameDiffer::default();
        assert!(differ.changed(&original).unwrap());
        let mut padded = (*original).clone();
        padded.data[8..12].fill(99);
        padded.data[20..24].fill(77);
        padded.data.extend([66; 4]);
        assert!(!differ.changed(&Arc::new(padded)).unwrap());
        let packed = Arc::new(CapturedFrame::from_cpu_pixels(
            2,
            2,
            8,
            1,
            vec![31; 16],
            PixelFormat::Rgba,
        ));
        assert!(differ.changed(&packed).unwrap());
        let mut bgra = (*packed).clone();
        bgra.format = PixelFormat::Bgra;
        assert!(differ.changed(&Arc::new(bgra)).unwrap());
        let reshaped = Arc::new(CapturedFrame::from_cpu_pixels(
            1,
            4,
            4,
            1,
            vec![31; 16],
            PixelFormat::Rgba,
        ));
        assert!(differ.changed(&reshaped).unwrap());
    }

    #[test]
    fn nv12_chroma_changes_redraw_even_with_identical_luma() {
        let original = Arc::new(CapturedFrame::from_cpu_pixels(
            4,
            4,
            6,
            1,
            vec![31; 36],
            PixelFormat::Nv12,
        ));
        let mut differ = SharedFrameDiffer::default();
        assert!(differ.changed(&original).unwrap());
        let mut padding = (*original).clone();
        padding.data[28..30].fill(99);
        assert!(!differ.changed(&Arc::new(padding)).unwrap());
        let mut chroma = (*original).clone();
        chroma.data[33] = 77;
        assert!(differ.changed(&Arc::new(chroma)).unwrap());
        let mut chroma = (*original).clone();
        chroma.data[32] = 77;
        assert!(differ.changed(&Arc::new(chroma)).unwrap());
    }

    #[test]
    fn malformed_frames_do_not_replace_valid_baseline() {
        let original = frame();
        let mut differ = SharedFrameDiffer::default();
        assert!(differ.changed(&original).unwrap());
        for invalid in [
            CapturedFrame::from_cpu_pixels(64, 64, 255, 2, vec![31; 64 * 256], PixelFormat::Rgba),
            CapturedFrame::from_cpu_pixels(
                64,
                64,
                256,
                2,
                vec![31; 64 * 256 - 1],
                PixelFormat::Rgba,
            ),
            CapturedFrame::from_cpu_pixels(0, 64, 0, 2, vec![], PixelFormat::Rgba),
            CapturedFrame::from_cpu_pixels(3, 4, 4, 2, vec![31; 24], PixelFormat::Nv12),
        ] {
            let invalid = Arc::new(invalid);
            let retained = Arc::downgrade(&invalid);
            assert!(differ.changed(&invalid).is_err());
            drop(invalid);
            assert!(retained.upgrade().is_none());
            assert!(!differ.changed(&original).unwrap());
        }
    }
}
