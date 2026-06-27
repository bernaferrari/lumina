//! Luminance-weighted motion metrics for adaptive AV1 tuning.

use lumina_capture::{CapturedFrame, PixelFormat};

use crate::diff::FrameDiff;

/// Normalized motion in `[0, 1]` — drives bitrate, tiles, and chroma-reuse cheats.
#[derive(Debug, Clone, Copy)]
pub struct MotionMetrics {
    pub change_percentage: f64,
    pub luma_change_percentage: f64,
    pub motion_score: f64,
}

impl MotionMetrics {
    pub fn from_diff(diff: &FrameDiff) -> Self {
        let motion_score = (diff.luma_change_percentage / 100.0).clamp(0.0, 1.0);
        Self {
            change_percentage: diff.change_percentage,
            luma_change_percentage: diff.luma_change_percentage,
            motion_score,
        }
    }

    pub fn static_scene(&self) -> bool {
        self.motion_score < 0.08
    }
}

impl Default for MotionMetrics {
    fn default() -> Self {
        Self {
            change_percentage: 100.0,
            luma_change_percentage: 100.0,
            motion_score: 1.0,
        }
    }
}

/// Block diff with separate RGB and luma-weighted change (human eye ≈ 2× luma sensitivity).
pub fn compute_motion_diff(previous: &CapturedFrame, current: &CapturedFrame) -> FrameDiff {
    if previous.width != current.width || previous.height != current.height {
        return FrameDiff {
            change_percentage: 100.0,
            luma_change_percentage: 100.0,
        };
    }

    #[cfg(all(feature = "sck", target_os = "macos"))]
    if previous.data.is_empty() || current.data.is_empty() {
        if let Some(gpu) = lumina_capture::gpu_motion::compute_gpu_motion_diff(previous, current) {
            return FrameDiff {
                change_percentage: gpu.change_percentage,
                luma_change_percentage: gpu.luma_change_percentage,
            };
        }
        return FrameDiff {
            change_percentage: 100.0,
            luma_change_percentage: 100.0,
        };
    }

    #[cfg(not(all(feature = "sck", target_os = "macos")))]
    if previous.data.is_empty() || current.data.is_empty() {
        return FrameDiff {
            change_percentage: 100.0,
            luma_change_percentage: 100.0,
        };
    }

    let block_size = 64u32;
    let mut changed_pixels = 0u64;
    let mut luma_changed_pixels = 0u64;
    let total_pixels = u64::from(current.width) * u64::from(current.height);
    let is_bgra = matches!(current.format, PixelFormat::Bgra);

    let mut y = 0;
    while y < current.height {
        let mut x = 0;
        while x < current.width {
            let w = block_size.min(current.width - x);
            let h = block_size.min(current.height - y);
            let (rgb_changed, luma_changed) =
                block_motion(previous, current, x, y, w, h, is_bgra);
            if rgb_changed {
                changed_pixels = changed_pixels.saturating_add(u64::from(w) * u64::from(h));
            }
            if luma_changed {
                luma_changed_pixels =
                    luma_changed_pixels.saturating_add(u64::from(w) * u64::from(h));
            }
            x += block_size;
        }
        y += block_size;
    }

    FrameDiff {
        change_percentage: pct(changed_pixels, total_pixels),
        luma_change_percentage: pct(luma_changed_pixels, total_pixels),
    }
}

fn pct(changed: u64, total: u64) -> f64 {
    if total == 0 {
        return 0.0;
    }
    let basis_points = changed
        .saturating_mul(10_000)
        .checked_div(total)
        .unwrap_or(0);
    f64::from(u32::try_from(basis_points).unwrap_or(u32::MAX)) / 100.0
}

fn block_motion(
    prev: &CapturedFrame,
    curr: &CapturedFrame,
    x: u32,
    y: u32,
    w: u32,
    h: u32,
    is_bgra: bool,
) -> (bool, bool) {
    let rgb_threshold = 8u8;
    let luma_threshold = 6u8;
    let mut rgb_changed = false;
    let mut luma_changed = false;

    for row in y..(y + h) {
        for col in x..(x + w) {
            let Some(idx) = rgba_offset(curr.stride, col, row) else {
                continue;
            };
            if idx + 2 >= curr.data.len() || idx + 2 >= prev.data.len() {
                continue;
            }
            let (r, g, b) = if is_bgra {
                (curr.data[idx + 2], curr.data[idx + 1], curr.data[idx])
            } else {
                (curr.data[idx], curr.data[idx + 1], curr.data[idx + 2])
            };
            let (pr, pg, pb) = if is_bgra {
                (prev.data[idx + 2], prev.data[idx + 1], prev.data[idx])
            } else {
                (prev.data[idx], prev.data[idx + 1], prev.data[idx + 2])
            };

            let luma = rgb_to_luma(r, g, b);
            let prev_luma = rgb_to_luma(pr, pg, pb);
            if luma.abs_diff(prev_luma) > luma_threshold {
                luma_changed = true;
            }

            if r.abs_diff(pr) > rgb_threshold
                || g.abs_diff(pg) > rgb_threshold
                || b.abs_diff(pb) > rgb_threshold
            {
                rgb_changed = true;
            }

            if rgb_changed && luma_changed {
                return (true, true);
            }
        }
    }
    (rgb_changed, luma_changed)
}

/// BT.709 luma — matches encoder color matrix for consistent motion scoring.
#[inline]
fn rgb_to_luma(r: u8, g: u8, b: u8) -> u8 {
    let y = (47 * u16::from(r) + 157 * u16::from(g) + 16 * u16::from(b) + 128) >> 8;
    u8::try_from(y.min(255)).unwrap_or(255)
}

fn rgba_offset(stride: u32, x: u32, y: u32) -> Option<usize> {
    let byte_offset = u64::from(y) * u64::from(stride) + u64::from(x) * 4;
    usize::try_from(byte_offset).ok()
}

#[cfg(test)]
mod tests {
    use super::*;
    use lumina_capture::CapturedFrame;

    fn solid_frame(width: u32, height: u32, r: u8, g: u8, b: u8) -> CapturedFrame {
        let stride = width * 4;
        let mut data = vec![0u8; usize::try_from(stride * height).unwrap()];
        for y in 0..height {
            for x in 0..width {
                let idx = usize::try_from(y * stride + x * 4).unwrap();
                data[idx] = r;
                data[idx + 1] = g;
                data[idx + 2] = b;
                data[idx + 3] = 255;
            }
        }
        CapturedFrame {
            width,
            height,
            stride,
            timestamp_us: 0,
            data,
            format: PixelFormat::Rgba,
            #[cfg(all(feature = "sck", target_os = "macos"))]
            pixel_buffer: None,
        }
    }

    #[test]
    fn identical_frames_zero_motion() {
        let a = solid_frame(64, 64, 40, 80, 120);
        let diff = compute_motion_diff(&a, &a);
        assert_eq!(diff.change_percentage, 0.0);
        assert_eq!(diff.luma_change_percentage, 0.0);
        assert!(MotionMetrics::from_diff(&diff).static_scene());
    }

    #[test]
    fn chroma_only_change_scores_lower_than_rgb() {
        let mut a = solid_frame(64, 64, 100, 100, 100);
        let mut b = a.clone();
        // Shift blue channel only in one pixel — luma barely moves.
        b.data[2] = 140;
        let diff = compute_motion_diff(&a, &b);
        assert!(diff.luma_change_percentage <= diff.change_percentage);
        let _ = &mut a;
    }
}