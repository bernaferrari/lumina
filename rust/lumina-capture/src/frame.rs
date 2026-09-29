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

/// Core Video `420v` — bi-planar NV12 video range.
#[cfg(all(feature = "sck", target_os = "macos"))]
const CV_PIXEL_FORMAT_420V: u32 = u32::from_le_bytes(*b"420v");
/// Core Video `420f` — bi-planar NV12 full range.
#[cfg(all(feature = "sck", target_os = "macos"))]
const CV_PIXEL_FORMAT_420F: u32 = u32::from_le_bytes(*b"420f");
/// Core Video packed BGRA.
#[cfg(all(feature = "sck", target_os = "macos"))]
const CV_PIXEL_FORMAT_BGRA: u32 = u32::from_le_bytes(*b"BGRA");

impl CapturedFrame {
    /// Construct a CPU-backed frame without exposing optional capture backends
    /// to consumers (Cargo may enable those backends through another crate).
    pub fn from_cpu_pixels(
        width: u32,
        height: u32,
        stride: u32,
        timestamp_us: u64,
        data: Vec<u8>,
        format: PixelFormat,
    ) -> Self {
        Self {
            width,
            height,
            stride,
            timestamp_us,
            data,
            format,
            #[cfg(all(feature = "sck", target_os = "macos"))]
            pixel_buffer: None,
        }
    }

    /// True when a retained `CVPixelBuffer` can be fed to VideoToolbox without a CPU copy.
    pub fn prefers_zero_copy_encode(&self, max_width: u32, max_height: u32) -> bool {
        #[cfg(all(feature = "sck", target_os = "macos"))]
        {
            self.pixel_buffer.is_some()
                && self.data.is_empty()
                && self.width <= max_width
                && self.height <= max_height
        }
        #[cfg(not(all(feature = "sck", target_os = "macos")))]
        {
            let _ = (max_width, max_height);
            false
        }
    }

    pub fn byte_size(&self) -> usize {
        if !self.data.is_empty() {
            return self.data.len();
        }
        usize::try_from(self.stride.saturating_mul(self.height)).unwrap_or(0)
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
        self.pixel_buffer
            .as_ref()
            .map(screencapturekit::cv::CVPixelBuffer::as_ptr)
    }

    pub fn ensure_cpu_pixels(&mut self) {
        if self.data.is_empty() {
            #[cfg(all(feature = "sck", target_os = "macos"))]
            self.materialize_cpu_pixels();
        }
    }

    #[cfg(all(feature = "sck", target_os = "macos"))]
    fn materialize_cpu_pixels(&mut self) {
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
            if pixel_buffer.is_planar() && pixel_buffer.plane_count() >= 2 {
                self.format = PixelFormat::Nv12;
                self.stride =
                    u32::try_from(pixel_buffer.bytes_per_row_of_plane(0)).unwrap_or(self.stride);
                let y_rows = pixel_buffer.height_of_plane(0);
                let y_stride = pixel_buffer.bytes_per_row_of_plane(0);
                let uv_rows = pixel_buffer.height_of_plane(1);
                let uv_stride = pixel_buffer.bytes_per_row_of_plane(1);
                let mut data = Vec::with_capacity(y_stride * y_rows + uv_stride * uv_rows);
                if let Some(y_base) = guard.base_address_of_plane(0) {
                    for row in 0..y_rows {
                        let start = row * y_stride;
                        let row_slice =
                            unsafe { std::slice::from_raw_parts(y_base.add(start), y_stride) };
                        data.extend_from_slice(row_slice);
                    }
                }
                if let Some(uv_base) = guard.base_address_of_plane(1) {
                    for row in 0..uv_rows {
                        let start = row * uv_stride;
                        let row_slice =
                            unsafe { std::slice::from_raw_parts(uv_base.add(start), uv_stride) };
                        data.extend_from_slice(row_slice);
                    }
                }
                self.data = data;
                return;
            }
            self.stride = u32::try_from(guard.bytes_per_row()).unwrap_or(self.stride);
            self.format = PixelFormat::Bgra;
            if let Some(bytes) = unsafe { guard.as_slice() } {
                self.data = bytes.to_vec();
            }
        }
    }

    /// Drop retained GPU memory after CPU materialization or geometry changes.
    pub fn release_pixel_buffer(&mut self) {
        #[cfg(all(feature = "sck", target_os = "macos"))]
        {
            self.pixel_buffer = None;
        }
    }
}

#[cfg(all(feature = "sck", target_os = "macos"))]
pub fn pixel_format_from_cv(value: u32) -> PixelFormat {
    match value {
        CV_PIXEL_FORMAT_420V | CV_PIXEL_FORMAT_420F => PixelFormat::Nv12,
        CV_PIXEL_FORMAT_BGRA => PixelFormat::Bgra,
        _ => PixelFormat::Bgra,
    }
}
