//! Coverage of a requested VNC viewport while its first complete frame arrives.

pub(crate) struct ViewportRefresh {
    left: u32,
    top: u32,
    width: u32,
    height: u32,
    words_per_row: usize,
    coverage: Vec<u64>,
    remaining: u64,
}

impl ViewportRefresh {
    pub(crate) fn new(left: u16, top: u16, width: u16, height: u16) -> Self {
        let words_per_row = usize::from(width).div_ceil(64);
        Self {
            left: left.into(),
            top: top.into(),
            width: width.into(),
            height: height.into(),
            words_per_row,
            coverage: vec![0; words_per_row * usize::from(height)],
            remaining: u64::from(width) * u64::from(height),
        }
    }

    pub(crate) fn include(&mut self, left: u16, top: u16, width: u16, height: u16) {
        if self.complete() {
            return;
        }
        let left = u32::from(left);
        let top = u32::from(top);
        let first_x = left.max(self.left) - self.left;
        let last_x = (left + u32::from(width))
            .min(self.left + self.width)
            .saturating_sub(self.left);
        let first_y = top.max(self.top) - self.top;
        let last_y = (top + u32::from(height))
            .min(self.top + self.height)
            .saturating_sub(self.top);
        if first_x >= last_x || first_y >= last_y {
            return;
        }
        for y in first_y..last_y {
            let row = y as usize * self.words_per_row;
            for word in first_x / 64..=(last_x - 1) / 64 {
                let left_bit = first_x.saturating_sub(word * 64);
                let right_bit = (last_x - word * 64).min(64);
                let mask = (u64::MAX << left_bit) & (u64::MAX >> (64 - right_bit));
                let region = &mut self.coverage[row + word as usize];
                self.remaining -= u64::from((mask & !*region).count_ones());
                *region |= mask;
            }
        }
    }

    pub(crate) fn complete(&self) -> bool {
        self.remaining == 0
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_complete_current_viewport_coverage_accepts_a_picture() {
        let mut coverage = ViewportRefresh::new(100, 40, 135, 70);
        coverage.include(0, 0, 100, 110); // late pixels from the adjacent viewport
        assert!(!coverage.complete());
        coverage.include(100, 40, 100, 69);
        coverage.include(100, 40, 100, 69); // repeated pixels cannot count twice
        coverage.include(200, 40, 35, 69);
        assert!(!coverage.complete());
        coverage.include(100, 109, 135, 1);
        assert!(coverage.complete());
    }
}
