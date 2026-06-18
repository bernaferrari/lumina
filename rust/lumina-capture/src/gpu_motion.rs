//! Subsampled motion diff from retained `CVPixelBuffer` frames (zero-copy path).

use crate::frame::{CapturedFrame, PixelFormat};

#[derive(Debug, Clone, Copy)]
pub struct GpuMotionDiff {
    pub change_percentage: f64,
    pub luma_change_percentage: f64,
}

/// Compare GPU-backed frames without materializing full CPU buffers.
pub fn compute_gpu_motion_diff(
    previous: &CapturedFrame,
    current: &CapturedFrame,
) -> Option<GpuMotionDiff> {
    #[cfg(all(feature = "sck", target_os = "macos"))]
    {
        if previous.width != current.width || previous.height != current.height {
            return Some(GpuMotionDiff {
                change_percentage: 100.0,
                luma_change_percentage: 100.0,
            });
        }
        let prev_buffer = previous.pixel_buffer.as_ref()?;
        let curr_buffer = current.pixel_buffer.as_ref()?;
        let prev_guard = prev_buffer
            .lock(screencapturekit::cv::CVPixelBufferLockFlags::READ_ONLY)
            .ok()?;
        let curr_guard = curr_buffer
            .lock(screencapturekit::cv::CVPixelBufferLockFlags::READ_ONLY)
            .ok()?;

        let block_size = 64u32;
        let mut changed_pixels = 0u64;
        let mut luma_changed_pixels = 0u64;
        let total_pixels = u64::from(current.width) * u64::from(current.height);
        let nv12 = current.format == PixelFormat::Nv12 || prev_buffer.is_planar();

        let mut y = 0;
        while y < current.height {
            let mut x = 0;
            while x < current.width {
                let w = block_size.min(current.width - x);
                let h = block_size.min(current.height - y);
                let (rgb_changed, luma_changed) = block_motion_gpu(
                    &prev_guard,
                    &curr_guard,
                    nv12,
                    x,
                    y,
                    w,
                    h,
                );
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

        return Some(GpuMotionDiff {
            change_percentage: pct(changed_pixels, total_pixels),
            luma_change_percentage: pct(luma_changed_pixels, total_pixels),
        });
    }

    #[cfg(not(all(feature = "sck", target_os = "macos")))]
    {
        let _ = (previous, current);
        None
    }
}

#[cfg(all(feature = "sck", target_os = "macos"))]
fn block_motion_gpu(
    prev: &screencapturekit::cv::CVPixelBufferLockGuard<'_>,
    curr: &screencapturekit::cv::CVPixelBufferLockGuard<'_>,
    nv12: bool,
    x: u32,
    y: u32,
    w: u32,
    h: u32,
) -> (bool, bool) {
    let rgb_threshold = 8u8;
    let luma_threshold = 6u8;
    let mut rgb_changed = false;
    let mut luma_changed = false;

    for row in y..(y + h) {
        for col in x..(x + w) {
            let (pr, pg, pb, prev_luma) = sample_pixel(prev, nv12, col, row);
            let (cr, cg, cb, curr_luma) = sample_pixel(curr, nv12, col, row);
            if curr_luma.abs_diff(prev_luma) > luma_threshold {
                luma_changed = true;
            }
            if cr.abs_diff(pr) > rgb_threshold
                || cg.abs_diff(pg) > rgb_threshold
                || cb.abs_diff(pb) > rgb_threshold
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

#[cfg(all(feature = "sck", target_os = "macos"))]
fn sample_pixel(
    guard: &screencapturekit::cv::CVPixelBufferLockGuard<'_>,
    nv12: bool,
    x: u32,
    y: u32,
) -> (u8, u8, u8, u8) {
    if nv12 {
        let y_stride = guard.bytes_per_row_of_plane(0);
        let Some(y_base) = guard.base_address_of_plane(0) else {
            return (0, 0, 0, 0);
        };
        let y_idx = usize::try_from(y).unwrap_or(0) * y_stride + usize::try_from(x).unwrap_or(0);
        let luma = unsafe { *y_base.add(y_idx) };
        return (luma, luma, luma, luma);
    }

    let stride = guard.bytes_per_row();
    let base = guard.base_address();
    let idx = usize::try_from(y).unwrap_or(0) * stride + usize::try_from(x).unwrap_or(0) * 4;
    let b = unsafe { *base.add(idx) };
    let g = unsafe { *base.add(idx + 1) };
    let r = unsafe { *base.add(idx + 2) };
    let luma = rgb_to_luma(r, g, b);
    (r, g, b, luma)
}

#[cfg(all(feature = "sck", target_os = "macos"))]
fn rgb_to_luma(r: u8, g: u8, b: u8) -> u8 {
    let y = (47 * u16::from(r) + 157 * u16::from(g) + 16 * u16::from(b) + 128) >> 8;
    u8::try_from(y.min(255)).unwrap_or(255)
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