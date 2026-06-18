#[derive(Debug)]
pub struct CapturedFrame {
    pub width: u32,
    pub height: u32,
    pub stride: u32,
    pub timestamp_us: u64,
    pub data: Vec<u8>,
    pub format: PixelFormat,
    #[cfg(all(feature = "sck", target_os = "macos"))]
    pub pixel_buffer: Option<screencapturekit::cv::CVPixelBuffer>,
}

impl Clone for CapturedFrame {
    fn clone(&self) -> Self {
        Self {
            width: self.width,
            height: self.height,
            stride: self.stride,
            timestamp_us: self.timestamp_us,
            data: self.data.clone(),
            format: self.format,
            #[cfg(all(feature = "sck", target_os = "macos"))]
            pixel_buffer: self.pixel_buffer.clone(),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PixelFormat {
    Rgba,
    Bgra,
    Nv12,
}

impl CapturedFrame {
    pub fn byte_size(&self) -> usize {
        if !self.data.is_empty() {
            return self.data.len();
        }
        usize::try_from(self.stride.saturating_mul(self.height))
            .unwrap_or(0)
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

    /// Materialize CPU pixels from a retained `CVPixelBuffer` when capture skipped the BGRA copy.
    /// Raw `CVPixelBufferRef` for zero-copy VideoToolbox encode (macOS SCK path).
    #[cfg(all(feature = "sck", target_os = "macos"))]
    pub fn pixel_buffer_ptr(&self) -> Option<*mut std::ffi::c_void> {
        self.pixel_buffer.as_ref().map(screencapturekit::cv::CVPixelBuffer::as_ptr)
    }

    pub fn ensure_cpu_pixels(&mut self) {
        if !self.data.is_empty() {
            return;
        }
        #[cfg(all(feature = "sck", target_os = "macos"))]
        {
            let Some(pixel_buffer) = self.pixel_buffer.as_ref() else {
                return;
            };
            let Ok(guard) =
                pixel_buffer.lock(screencapturekit::cv::CVPixelBufferLockFlags::READ_ONLY)
            else {
                return;
            };
            self.stride = u32::try_from(guard.bytes_per_row()).unwrap_or(self.stride);
            self.data = guard.as_slice().to_vec();
        }
    }
}