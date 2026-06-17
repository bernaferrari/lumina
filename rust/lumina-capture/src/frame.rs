#[derive(Debug, Clone)]
pub struct CapturedFrame {
    pub width: u32,
    pub height: u32,
    pub stride: u32,
    pub timestamp_us: u64,
    pub data: Vec<u8>,
    pub format: PixelFormat,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PixelFormat {
    Rgba,
    Bgra,
    Nv12,
}

impl CapturedFrame {
    pub fn byte_size(&self) -> usize {
        self.data.len()
    }

    pub fn is_keyframe_candidate(&self, previous: Option<&CapturedFrame>) -> bool {
        match previous {
            None => true,
            Some(prev) => {
                prev.width != self.width
                    || prev.height != self.height
                    || self.timestamp_us.saturating_sub(prev.timestamp_us) > 2_000_000
            }
        }
    }
}