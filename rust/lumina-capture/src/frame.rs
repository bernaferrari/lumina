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
const CV_PIXEL_FORMAT_420V: u32 = u32::from_be_bytes(*b"420v");
/// Core Video `420f` — bi-planar NV12 full range.
#[cfg(all(feature = "sck", target_os = "macos"))]
const CV_PIXEL_FORMAT_420F: u32 = u32::from_be_bytes(*b"420f");
/// Core Video packed BGRA.
#[cfg(all(feature = "sck", target_os = "macos"))]
const CV_PIXEL_FORMAT_BGRA: u32 = u32::from_be_bytes(*b"BGRA");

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

    pub fn has_valid_dimensions(&self) -> bool {
        (1..=16_384).contains(&self.width) && (1..=16_384).contains(&self.height)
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
                let y_stride = pixel_buffer.bytes_per_row_of_plane(0);
                let uv_stride = pixel_buffer.bytes_per_row_of_plane(1);
                // SAFETY: the READ_ONLY lock guard keeps the pixel buffer alive and
                // plane_data validates that each returned plane lies inside it.
                let y = unsafe { guard.plane_data(0) };
                // SAFETY: same locked-buffer lifetime and bounds guarantee as plane 0.
                let uv = unsafe { guard.plane_data(1) };
                if let (Some(y), Some(uv)) = (y, uv)
                    && let Some((stride, data)) =
                        pack_nv12(self.width, self.height, y, y_stride, uv, uv_stride)
                {
                    self.format = PixelFormat::Nv12;
                    self.stride = stride;
                    self.data = data;
                }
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
pub fn pixel_format_from_cv(value: u32) -> Option<PixelFormat> {
    match value {
        CV_PIXEL_FORMAT_420V | CV_PIXEL_FORMAT_420F => Some(PixelFormat::Nv12),
        CV_PIXEL_FORMAT_BGRA => Some(PixelFormat::Bgra),
        _ => None,
    }
}

#[cfg(any(test, all(feature = "sck", target_os = "macos")))]
fn pack_nv12(
    width: u32,
    height: u32,
    y: &[u8],
    y_stride: usize,
    uv: &[u8],
    uv_stride: usize,
) -> Option<(u32, Vec<u8>)> {
    if !(1..=16_384).contains(&width) || !(1..=16_384).contains(&height) {
        return None;
    }
    let dest_stride = width.checked_next_multiple_of(2)? as usize;
    if y_stride < width as usize || uv_stride < dest_stride {
        return None;
    }
    let y_rows = height as usize;
    let uv_rows = (height as usize).div_ceil(2);
    let y_len = y_stride.checked_mul(y_rows)?;
    let uv_len = uv_stride.checked_mul(uv_rows)?;
    let y = y.get(..y_len)?;
    let uv = uv.get(..uv_len)?;
    let packed_y_len = dest_stride.checked_mul(y_rows)?;
    let packed_uv_len = dest_stride.checked_mul(uv_rows)?;
    let total = packed_y_len.checked_add(packed_uv_len)?;
    if total > lumina_core::frame_layout::MAX_FRAME_BYTES {
        return None;
    }

    let mut data = Vec::with_capacity(total);
    if width as usize == dest_stride && y_stride == dest_stride && uv_stride == dest_stride {
        data.extend_from_slice(y.get(..packed_y_len)?);
        data.extend_from_slice(uv.get(..packed_uv_len)?);
    } else {
        for row in 0..y_rows {
            let start = row.checked_mul(y_stride)?;
            data.extend_from_slice(y.get(start..start + width as usize)?);
            if dest_stride > width as usize {
                data.push(0);
            }
        }
        for row in 0..uv_rows {
            let start = row.checked_mul(uv_stride)?;
            data.extend_from_slice(uv.get(start..start + dest_stride)?);
        }
    }
    Some((u32::try_from(dest_stride).ok()?, data))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pack_nv12_removes_padding_and_preserves_odd_edges() {
        let width = 3u32;
        let height = 3u32;
        let y_stride = 5usize;
        let uv_stride = 6usize;
        let mut y = vec![0xEE; y_stride * height as usize];
        for row in 0..height as usize {
            for col in 0..width as usize {
                y[row * y_stride + col] = (row * 10 + col) as u8;
            }
        }
        let uv_rows = 2usize;
        let mut uv = vec![0xDD; uv_stride * uv_rows];
        for row in 0..uv_rows {
            for col in 0..4 {
                uv[row * uv_stride + col] = 0x40 + (row * 10 + col) as u8;
            }
        }
        let (stride, packed) = pack_nv12(width, height, &y, y_stride, &uv, uv_stride).unwrap();
        assert_eq!(stride, 4);
        assert_eq!(
            packed,
            vec![
                0, 1, 2, 0, 10, 11, 12, 0, 20, 21, 22, 0, 0x40, 0x41, 0x42, 0x43, 0x4A, 0x4B, 0x4C,
                0x4D,
            ]
        );
    }

    #[test]
    fn pack_nv12_rejects_truncated_uv() {
        let y = vec![0; 3 * 3];
        let uv = vec![0; 5];
        assert!(pack_nv12(3, 3, &y, 3, &uv, 4).is_none());
    }

    #[cfg(all(feature = "sck", target_os = "macos"))]
    #[test]
    fn core_video_fourcc_uses_big_endian_numeric_constants() {
        assert_eq!(pixel_format_from_cv(0x34323076), Some(PixelFormat::Nv12));
        assert_eq!(pixel_format_from_cv(0x34323066), Some(PixelFormat::Nv12));
        assert_eq!(pixel_format_from_cv(0x42475241), Some(PixelFormat::Bgra));
        assert_eq!(pixel_format_from_cv(0xdeadbeef), None);
    }
}
