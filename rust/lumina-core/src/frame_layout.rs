//! Checked CPU pixel layouts shared by conversion and native frame delivery.
use crate::error::{LuminaError, Result};

pub const MAX_FRAME_BYTES: usize = 128 * 1024 * 1024;

#[derive(Debug, Clone, Copy)]
pub struct FrameLayout {
    row_bytes: usize,
    stride: usize,
    luma_bytes: usize,
    chroma_bytes: usize,
}

impl FrameLayout {
    pub fn rgba(width: u32, height: u32, stride: u32, data_len: usize) -> Result<Self> {
        Self::checked(width, height, stride as usize, data_len, None)
    }

    pub fn nv12(width: u32, height: u32, stride: usize, data_len: usize) -> Result<Self> {
        Self::checked(width, height, stride, data_len, Some(stride))
    }

    pub fn nv12_planes(
        width: u32,
        height: u32,
        y_stride: usize,
        y_len: usize,
        uv_stride: usize,
        uv_len: usize,
    ) -> Result<Self> {
        let layout = Self::checked(
            width,
            height,
            y_stride,
            y_len.saturating_add(uv_len),
            Some(uv_stride),
        )?;
        if y_len < layout.luma_bytes || uv_len < layout.chroma_bytes {
            return Err(LuminaError::Codec("truncated NV12 planes".into()));
        }
        Ok(layout)
    }

    fn checked(
        width: u32,
        height: u32,
        stride: usize,
        data_len: usize,
        chroma_stride: Option<usize>,
    ) -> Result<Self> {
        let invalid = || LuminaError::Codec("invalid or truncated pixel layout".into());
        let nv12 = chroma_stride.is_some();
        if width == 0
            || height == 0
            || (nv12 && (!width.is_multiple_of(2) || !height.is_multiple_of(2)))
        {
            return Err(invalid());
        }
        let row_bytes = (width as usize)
            .checked_mul(if nv12 { 1 } else { 4 })
            .ok_or_else(invalid)?;
        let luma_bytes = stride.checked_mul(height as usize).ok_or_else(invalid)?;
        let chroma_bytes = if let Some(uv_stride) = chroma_stride {
            if uv_stride < row_bytes {
                return Err(invalid());
            }
            uv_stride
                .checked_mul(height as usize / 2)
                .ok_or_else(invalid)?
        } else {
            0
        };
        let total = luma_bytes.checked_add(chroma_bytes).ok_or_else(invalid)?;
        if stride < row_bytes || total > MAX_FRAME_BYTES || data_len < total {
            return Err(invalid());
        }
        Ok(Self {
            row_bytes,
            stride,
            luma_bytes,
            chroma_bytes,
        })
    }

    pub fn luma_bytes(self) -> usize {
        self.luma_bytes
    }
    pub fn chroma_bytes(self) -> usize {
        self.chroma_bytes
    }
    pub fn total_bytes(self) -> usize {
        self.luma_bytes + self.chroma_bytes
    }

    pub fn is_packed(self) -> bool {
        self.row_bytes == self.stride
    }
}

/// Borrowed pixels whose geometry, size and packed RGBA layout have already been checked.
pub struct PackedRgba<'a>(&'a [u8]);

impl<'a> PackedRgba<'a> {
    pub fn new(width: u32, height: u32, stride: u32, data: &'a [u8]) -> Result<Self> {
        let layout = FrameLayout::rgba(width, height, stride, data.len())?;
        if !layout.is_packed() || data.len() != layout.total_bytes() {
            return Err(LuminaError::Codec(
                "native delivery requires complete packed RGBA pixels".into(),
            ));
        }
        Ok(Self(data))
    }

    /// # Safety
    /// A non-null destination accepted by this call must be writable for at least
    /// `capacity` bytes, remain alive, and not overlap the borrowed source pixels.
    /// The pointer is never retained. Null/undersized destinations are rejected without access.
    pub unsafe fn copy_to_raw(&self, destination: *mut u8, capacity: usize) -> bool {
        if destination.is_null() || capacity < self.0.len() {
            return false;
        }
        // SAFETY: the caller supplies the destination allocation; construction
        // validated the exact source length and the shared borrow keeps it alive.
        unsafe {
            std::ptr::copy_nonoverlapping(self.0.as_ptr(), destination, self.0.len());
        }
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn malformed_layouts_fail_before_allocating_or_accessing_pixels() {
        for (w, h, s, n) in [
            (0, 2, 0, 0),
            (2, 0, 8, 0),
            (2, 2, 7, 16),
            (2, 2, 8, 15),
            (u32::MAX, u32::MAX, u32::MAX, usize::MAX),
        ] {
            assert!(FrameLayout::rgba(w, h, s, n).is_err());
        }
        for (w, h, s, n) in [
            (3, 2, 3, 9),
            (2, 3, 2, 10),
            (4, 4, 3, 18),
            (2, 2, 2, 5),
            (2, 2, usize::MAX, usize::MAX),
        ] {
            assert!(FrameLayout::nv12(w, h, s, n).is_err());
        }
        assert!(FrameLayout::rgba(2, 2, 12, 24).is_ok());
        assert!(PackedRgba::new(2, 2, 12, &[0; 24]).is_err());
    }

    #[test]
    fn native_copy_rejects_short_destinations_and_preserves_guard_bytes() {
        let source = std::sync::Arc::new(vec![17; 16]);
        let retained = source.clone();
        drop(source); // Mirrors a source retained while its session is retired.
        let pixels = PackedRgba::new(2, 2, 8, &retained).unwrap();
        let mut destination = [29u8; 20];
        for capacity in 0..16 {
            assert!(!unsafe { pixels.copy_to_raw(destination.as_mut_ptr().add(2), capacity) });
            assert_eq!(destination, [29; 20]);
        }
        assert!(!unsafe { pixels.copy_to_raw(std::ptr::null_mut(), 16) });
        assert!(unsafe { pixels.copy_to_raw(destination.as_mut_ptr().add(2), 16) });
        assert_eq!(&destination[..2], &[29; 2]);
        assert_eq!(&destination[2..18], &[17; 16]);
        assert_eq!(&destination[18..], &[29; 2]);
    }
}
