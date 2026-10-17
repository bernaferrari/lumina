//! Deterministic synthetic capture source for end-to-end tests.
//!
//! Compiled only with the `test-pattern` feature, which no shipping build
//! enables. It lets a headless CI runner exercise the real host capture →
//! encode → transport → decode path without a compositor.
//!
//! Every frame has the same layout so a viewer can verify decoded pixels
//! despite lossy compression:
//!
//! - the left half of the picture is [`TestPattern::LEFT`] (green),
//! - the right half is [`TestPattern::RIGHT`] (blue),
//! - the top eighth is black with a white bar that advances every frame, so
//!   consecutive frames always differ and the encoder never idles.

use std::time::Instant;

use lumina_core::error::{LuminaError, Result};

use crate::backend::CaptureBackend;
use crate::frame::{CapturedFrame, PixelFormat};

/// Geometry and colours of the synthetic picture.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TestPattern {
    pub width: u32,
    pub height: u32,
}

impl TestPattern {
    /// RGB of the left half.
    pub const LEFT: [u8; 3] = [32, 192, 32];
    /// RGB of the right half.
    pub const RIGHT: [u8; 3] = [32, 32, 192];
    /// Smallest accepted dimension; keeps every region several macroblocks wide.
    pub const MIN_DIMENSION: u32 = 64;
    /// Largest accepted dimension.
    pub const MAX_DIMENSION: u32 = 4096;

    pub fn new(width: u32, height: u32) -> Result<Self> {
        let valid = |value: u32| (Self::MIN_DIMENSION..=Self::MAX_DIMENSION).contains(&value);
        // Even dimensions keep 4:2:0 encoders from cropping or padding.
        if !valid(width) || !valid(height) || !width.is_multiple_of(2) || !height.is_multiple_of(2)
        {
            return Err(LuminaError::Capture(format!(
                "test pattern size {width}x{height} must be even and within {}..={}",
                Self::MIN_DIMENSION,
                Self::MAX_DIMENSION
            )));
        }
        Ok(Self { width, height })
    }

    /// Height of the animated strip at the top of the picture.
    pub fn strip_height(&self) -> u32 {
        (self.height / 8).max(1)
    }

    /// Expected RGB at `(x, y)` outside the animated strip, or `None` inside it.
    pub fn expected_rgb(&self, x: u32, y: u32) -> Option<[u8; 3]> {
        if y < self.strip_height() || x >= self.width || y >= self.height {
            return None;
        }
        Some(if x < self.width / 2 {
            Self::LEFT
        } else {
            Self::RIGHT
        })
    }

    /// Render frame `index` as tightly packed RGBA.
    pub fn render(&self, index: u64) -> Vec<u8> {
        let width = self.width as usize;
        let height = self.height as usize;
        let strip = self.strip_height() as usize;
        let bar_width = (width / 16).max(2);
        let travel = width - bar_width;
        let bar_start = if travel == 0 {
            0
        } else {
            (index as usize * 4) % travel
        };
        let mut pixels = vec![0u8; width * height * 4];
        for (y, row) in pixels.chunks_exact_mut(width * 4).enumerate() {
            for (x, pixel) in row.as_chunks_mut::<4>().0.iter_mut().enumerate() {
                let rgb = if y < strip {
                    if (bar_start..bar_start + bar_width).contains(&x) {
                        [255, 255, 255]
                    } else {
                        [0, 0, 0]
                    }
                } else if x < width / 2 {
                    Self::LEFT
                } else {
                    Self::RIGHT
                };
                *pixel = [rgb[0], rgb[1], rgb[2], 255];
            }
        }
        pixels
    }
}

/// A [`CaptureBackend`] that renders [`TestPattern`] frames on demand.
///
/// Pacing belongs to the caller's capture loop, exactly as with a real
/// display backend; timestamps are microseconds since construction.
pub struct TestPatternBackend {
    pattern: TestPattern,
    started: Instant,
    index: u64,
}

impl TestPatternBackend {
    pub fn new(width: u32, height: u32) -> Result<Self> {
        Ok(Self {
            pattern: TestPattern::new(width, height)?,
            started: Instant::now(),
            index: 0,
        })
    }

    pub fn pattern(&self) -> TestPattern {
        self.pattern
    }
}

impl CaptureBackend for TestPatternBackend {
    fn capture_frame(&mut self) -> Result<CapturedFrame> {
        let data = self.pattern.render(self.index);
        self.index = self.index.wrapping_add(1);
        Ok(CapturedFrame::from_cpu_pixels(
            self.pattern.width,
            self.pattern.height,
            self.pattern.width * 4,
            self.started.elapsed().as_micros() as u64,
            data,
            PixelFormat::Rgba,
        ))
    }

    fn active_output_name(&self) -> Option<&str> {
        Some("lumina-test-pattern")
    }

    fn selected_output_available(&self) -> Option<bool> {
        Some(true)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_unusable_sizes() {
        assert!(TestPattern::new(63, 64).is_err());
        assert!(TestPattern::new(65, 64).is_err());
        assert!(TestPattern::new(64, 8192).is_err());
        assert!(TestPattern::new(320, 180).is_ok());
    }

    #[test]
    fn frames_follow_the_documented_layout_and_always_change() {
        let mut backend = TestPatternBackend::new(320, 180).unwrap();
        let first = backend.capture_frame().unwrap();
        let second = backend.capture_frame().unwrap();
        assert_eq!((first.width, first.height, first.stride), (320, 180, 1280));
        assert_ne!(first.data, second.data, "the strip must animate");
        let pattern = backend.pattern();
        for (x, y) in [(10, 100), (300, 170), (159, 23), (160, 23)] {
            let offset = ((y * 320 + x) * 4) as usize;
            let expected = pattern.expected_rgb(x, y).unwrap();
            assert_eq!(&first.data[offset..offset + 3], &expected);
            assert_eq!(first.data[offset + 3], 255);
        }
        assert_eq!(pattern.expected_rgb(10, 5), None);
    }
}
