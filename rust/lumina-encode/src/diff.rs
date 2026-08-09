use lumina_capture::CapturedFrame;

#[derive(Debug, Clone)]
pub struct FrameDiff {
    pub change_percentage: f64,
    pub luma_change_percentage: f64,
}

pub fn compute_diff(previous: &CapturedFrame, current: &CapturedFrame) -> FrameDiff {
    if previous.width != current.width || previous.height != current.height {
        return FrameDiff {
            change_percentage: 100.0,
            luma_change_percentage: 100.0,
        };
    }

    let block_size = 64u32;
    let mut changed_pixels = 0u64;
    let total_pixels = u64::from(current.width) * u64::from(current.height);

    let mut y = 0;
    while y < current.height {
        let mut x = 0;
        while x < current.width {
            let w = block_size.min(current.width - x);
            let h = block_size.min(current.height - y);
            if block_changed(previous, current, x, y, w, h) {
                changed_pixels = changed_pixels.saturating_add(u64::from(w) * u64::from(h));
            }
            x += block_size;
        }
        y += block_size;
    }

    let change_percentage = if total_pixels == 0 {
        0.0
    } else {
        let basis_points = changed_pixels
            .saturating_mul(10_000)
            .checked_div(total_pixels)
            .unwrap_or(0);
        f64::from(u32::try_from(basis_points).unwrap_or(u32::MAX)) / 100.0
    };

    FrameDiff {
        change_percentage,
        luma_change_percentage: change_percentage,
    }
}

fn block_changed(
    prev: &CapturedFrame,
    curr: &CapturedFrame,
    x: u32,
    y: u32,
    w: u32,
    h: u32,
) -> bool {
    let threshold = 8u8;
    for row in y..(y + h) {
        for col in x..(x + w) {
            let Some(idx) = rgba_offset(curr.stride, col, row) else {
                continue;
            };
            if idx + 3 >= curr.data.len() || idx + 3 >= prev.data.len() {
                continue;
            }
            let dr = curr.data[idx].abs_diff(prev.data[idx]);
            let dg = curr.data[idx + 1].abs_diff(prev.data[idx + 1]);
            let db = curr.data[idx + 2].abs_diff(prev.data[idx + 2]);
            if dr > threshold || dg > threshold || db > threshold {
                return true;
            }
        }
    }
    false
}

fn rgba_offset(stride: u32, x: u32, y: u32) -> Option<usize> {
    let byte_offset = u64::from(y) * u64::from(stride) + u64::from(x) * 4;
    usize::try_from(byte_offset).ok()
}
