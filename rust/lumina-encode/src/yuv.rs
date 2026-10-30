use lumina_capture::{CapturedFrame, PixelFormat};
use lumina_core::error::{LuminaError, Result};
use lumina_core::frame_layout::FrameLayout;
#[cfg(not(miri))]
use rayon::prelude::*;

// Miri checks the same row kernels serially. Rayon's global worker/epoch
// scheduler is checked by native tests, not by disabling Miri's leak or alias checks.
#[cfg(miri)]
fn rows_mut(data: &mut [u8], size: usize) -> impl Iterator<Item = (usize, &mut [u8])> {
    data.chunks_mut(size).enumerate()
}
#[cfg(not(miri))]
fn rows_mut(data: &mut [u8], size: usize) -> impl ParallelIterator<Item = (usize, &mut [u8])> {
    data.par_chunks_mut(size).enumerate()
}
#[cfg(miri)]
fn paired_rows_mut<'a>(
    left: &'a mut [u8],
    right: &'a mut [u8],
    size: usize,
) -> impl Iterator<Item = (usize, (&'a mut [u8], &'a mut [u8]))> {
    left.chunks_mut(size)
        .zip(right.chunks_mut(size))
        .enumerate()
}
#[cfg(not(miri))]
fn paired_rows_mut<'a>(
    left: &'a mut [u8],
    right: &'a mut [u8],
    size: usize,
) -> impl ParallelIterator<Item = (usize, (&'a mut [u8], &'a mut [u8]))> {
    left.par_chunks_mut(size)
        .zip(right.par_chunks_mut(size))
        .enumerate()
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ColorMatrix {
    /// VP8's fixed SDR coding matrix; UI SDR colors still use BT.709 primaries.
    Bt601,
    Bt709,
    DisplayP3,
}

impl ColorMatrix {
    pub fn from_color_space(value: &str) -> Self {
        if value.eq_ignore_ascii_case("DISPLAY_P3") {
            Self::DisplayP3
        } else {
            Self::Bt709
        }
    }

    /// Capture primaries and encoder color metadata are not established for P3.
    /// Reject it before converting pixels or opening a hardware encoder.
    pub fn require_supported(self) -> Result<()> {
        if self == Self::DisplayP3 {
            return Err(LuminaError::Codec(
                "Display P3 capture and encoding are not supported".into(),
            ));
        }
        Ok(())
    }
}

#[derive(Clone, Default)]
pub struct Nv12Frame {
    pub y_plane: Vec<u8>,
    pub uv_plane: Vec<u8>,
    pub y_stride: usize,
    pub uv_stride: usize,
    pub width: u32,
    pub height: u32,
}

#[derive(Clone, Default)]
pub struct Yuv420Frame {
    pub y_plane: Vec<u8>,
    pub u_plane: Vec<u8>,
    pub v_plane: Vec<u8>,
    pub y_stride: usize,
    pub uv_stride: usize,
    pub width: u32,
    pub height: u32,
}

pub fn rgba_to_yuv420(frame: &CapturedFrame) -> Result<Yuv420Frame> {
    rgba_to_yuv420_with_matrix(frame, ColorMatrix::Bt709)
}

pub fn rgba_to_nv12(frame: &CapturedFrame) -> Result<Nv12Frame> {
    rgba_to_nv12_with_matrix(frame, ColorMatrix::Bt709)
}

pub fn rgba_to_nv12_with_matrix(frame: &CapturedFrame, matrix: ColorMatrix) -> Result<Nv12Frame> {
    let mut out = Nv12Frame::default();
    rgba_to_nv12_with_matrix_into(frame, matrix, &mut out)?;
    Ok(out)
}

/// Reusable-buffer variant of [`rgba_to_nv12_with_matrix`]: writes the NV12
/// planes into `out`, resizing (not reallocating) its buffers once warm.
///
/// Hardware-captured NV12 is a direct copy; the RGBA path goes through a
/// transient YUV420 scratch (callers chasing zero-alloc on that path should
/// hold their own scratch and call [`rgba_to_yuv420_into`] +
/// [`yuv420_to_nv12_into`] directly).
pub fn rgba_to_nv12_with_matrix_into(
    frame: &CapturedFrame,
    matrix: ColorMatrix,
    out: &mut Nv12Frame,
) -> Result<()> {
    rgba_to_nv12_with_scratch(frame, matrix, &mut Yuv420Frame::default(), out)
}

/// Preserve both conversion stages' allocations across hardware encode calls.
pub(crate) fn rgba_to_nv12_with_scratch(
    frame: &CapturedFrame,
    matrix: ColorMatrix,
    scratch: &mut Yuv420Frame,
    out: &mut Nv12Frame,
) -> Result<()> {
    matrix.require_supported()?;
    if frame.width < 2
        || frame.height < 2
        || !frame.width.is_multiple_of(2)
        || !frame.height.is_multiple_of(2)
    {
        return Err(LuminaError::Codec(
            "invalid or truncated NV12 conversion frame".into(),
        ));
    }
    if matches!(frame.format, PixelFormat::Nv12) {
        if matrix == ColorMatrix::Bt601 {
            return Err(LuminaError::Codec(
                "BT.601 conversion requires RGB capture pixels".into(),
            ));
        }
        return captured_nv12_to_frame_into(frame, out);
    }
    rgba_to_yuv420_into(frame, matrix, scratch)?;
    yuv420_to_nv12_into(scratch, out);
    Ok(())
}

pub fn pack_nv12(nv12: &Nv12Frame) -> Result<Vec<u8>> {
    let mut buf = Vec::new();
    pack_nv12_into(nv12, &mut buf)?;
    Ok(buf)
}

/// Append the contiguous NV12 byte stream (luma rows then interleaved chroma
/// rows) into `buf`, reusing its allocation across frames. Invalid input leaves `buf` intact.
pub fn pack_nv12_into(nv12: &Nv12Frame, buf: &mut Vec<u8>) -> Result<()> {
    let layout = FrameLayout::nv12_planes(
        nv12.width,
        nv12.height,
        nv12.y_stride,
        nv12.y_plane.len(),
        nv12.uv_stride,
        nv12.uv_plane.len(),
    )?;
    let y_rows = usize::try_from(nv12.height).unwrap_or(0);
    let uv_rows = y_rows / 2;
    let total = layout.total_bytes();
    buf.clear();
    buf.reserve(total);
    for row in 0..y_rows {
        let start = row * nv12.y_stride;
        buf.extend_from_slice(&nv12.y_plane[start..start + nv12.y_stride]);
    }
    for row in 0..uv_rows {
        let start = row * nv12.uv_stride;
        buf.extend_from_slice(&nv12.uv_plane[start..start + nv12.uv_stride]);
    }
    Ok(())
}

pub fn rgba_to_yuv420_with_matrix(
    frame: &CapturedFrame,
    matrix: ColorMatrix,
) -> Result<Yuv420Frame> {
    let mut out = Yuv420Frame::default();
    rgba_to_yuv420_into(frame, matrix, &mut out)?;
    Ok(out)
}

/// RGBA/BGRA (or hardware NV12) → YUV 4:2:0 writing into the pre-allocated
/// planes of `out`.
///
/// `out`'s three `Vec`s are [`resize`]d in place, so once warmed to the capture
/// resolution this path performs **zero heap allocation** per frame — the
/// fresh-`Vec` [`rgba_to_yuv420_with_matrix`] delegates here and is kept only
/// as a convenience for one-off callers.
pub fn rgba_to_yuv420_into(
    frame: &CapturedFrame,
    matrix: ColorMatrix,
    out: &mut Yuv420Frame,
) -> Result<()> {
    // Fast path for hardware-captured NV12 (no CPU color conversion needed).
    matrix.require_supported()?;
    if matches!(frame.format, PixelFormat::Nv12) {
        if matrix == ColorMatrix::Bt601 {
            return Err(LuminaError::Codec(
                "BT.601 conversion requires RGB capture pixels".into(),
            ));
        }
        return nv12_to_yuv420_into(frame, out);
    }

    FrameLayout::rgba(frame.width, frame.height, frame.stride, frame.data.len())?;

    let width =
        usize::try_from(frame.width).map_err(|_| LuminaError::Codec("width overflow".into()))?;
    let height =
        usize::try_from(frame.height).map_err(|_| LuminaError::Codec("height overflow".into()))?;
    let stride =
        usize::try_from(frame.stride).map_err(|_| LuminaError::Codec("stride overflow".into()))?;
    let uv_width = width.div_ceil(2);
    let uv_height = height.div_ceil(2);
    let y_len = width
        .checked_mul(height)
        .ok_or_else(|| LuminaError::Codec("y plane overflow".into()))?;
    let uv_len = uv_width
        .checked_mul(uv_height)
        .ok_or_else(|| LuminaError::Codec("uv plane overflow".into()))?;

    // Resize in place — reuses existing capacity, allocates only on growth
    // (e.g. resolution change) and never on the steady-state hot path.
    out.y_plane.resize(y_len, 0);
    out.u_plane.resize(uv_len, 0);
    out.v_plane.resize(uv_len, 0);
    out.y_stride = width;
    out.uv_stride = uv_width;
    out.width = frame.width;
    out.height = frame.height;

    let is_bgra = matches!(frame.format, PixelFormat::Bgra);
    let data = frame.data.as_slice();
    // Bytes of packed RGBA/BGRA per pixel row (no padding).
    let row_bytes = width.checked_mul(4).unwrap_or(0);

    // Split the three planes into local mut borrows so the borrow checker can
    // see they are disjoint fields (the chroma loop zips U and V in parallel).
    let y_plane = &mut out.y_plane;
    let u_plane = &mut out.u_plane;
    let v_plane = &mut out.v_plane;

    // --- Luma --------------------------------------------------------------
    // One bounds check per row, then a tight 4-byte/pixel scan. The old code
    // called `pixel_offset()` (u64 mul + Option + try_from) and re-checked
    // bounds on every pixel; this collapses that to a single slice + zip.
    // Layout validation above guarantees every source row is complete.
    rows_mut(y_plane, width).for_each(|(row, y_row)| {
        let row_start = row * stride;
        let src = data.get(row_start..).unwrap_or(&[]);
        let avail = src.len().min(row_bytes);
        for (px, y_cell) in src[..avail].as_chunks::<4>().0.iter().zip(y_row.iter_mut()) {
            let (r, g, b) = if is_bgra {
                (px[2], px[1], px[0])
            } else {
                (px[0], px[1], px[2])
            };
            *y_cell = rgb_to_y(r, g, b, matrix);
        }
    });

    // --- Chroma (4:2:0) ----------------------------------------------------
    // Sample the top-left pixel of each 2x2 block — identical sampling to the
    // reference loop, now parallelized across chroma rows (the old code did
    // this serially). Color math is unchanged.
    paired_rows_mut(u_plane, v_plane, uv_width).for_each(|(crow, (u_row, v_row))| {
        let row_start = (crow * 2) * stride;
        for (c, (u_cell, v_cell)) in u_row.iter_mut().zip(v_row.iter_mut()).enumerate() {
            let px_start = row_start + (c * 2) * 4;
            // Offsets only increase within a row, so bail once we run past
            // the buffer (leaves the remaining chroma at the init zero).
            if data.len() < px_start + 3 {
                break;
            }
            let (r, g, b) = if is_bgra {
                (data[px_start + 2], data[px_start + 1], data[px_start])
            } else {
                (data[px_start], data[px_start + 1], data[px_start + 2])
            };
            *u_cell = rgb_to_u(r, g, b, matrix);
            *v_cell = rgb_to_v(r, g, b, matrix);
        }
    });

    Ok(())
}

#[inline]
fn rgb_to_y(r: u8, g: u8, b: u8, matrix: ColorMatrix) -> u8 {
    let (kr, kg, kb) = matrix_coefficients(matrix);
    let y = 16u32
        .saturating_add((kr * u32::from(r) + kg * u32::from(g) + kb * u32::from(b) + 32_768) >> 16);
    u8::try_from(y.min(235)).unwrap_or(235)
}

#[inline]
fn rgb_to_u(r: u8, g: u8, b: u8, matrix: ColorMatrix) -> u8 {
    let (cr, cg, cb) = if matrix == ColorMatrix::Bt601 {
        (-9_714, -19_071, 28_785)
    } else {
        (-6_596, -22_189, 28_785)
    };
    (128i32 + ((cr * i32::from(r) + cg * i32::from(g) + cb * i32::from(b) + 32_768) >> 16))
        .clamp(16, 240) as u8
}

#[inline]
fn rgb_to_v(r: u8, g: u8, b: u8, matrix: ColorMatrix) -> u8 {
    let (cr, cg, cb) = if matrix == ColorMatrix::Bt601 {
        (28_785, -24_103, -4_682)
    } else {
        (28_785, -26_145, -2_640)
    };
    (128i32 + ((cr * i32::from(r) + cg * i32::from(g) + cb * i32::from(b) + 32_768) >> 16))
        .clamp(16, 240) as u8
}

/// BT.709 limited-range coefficients, scaled by 65536 * 219/255.
/// Reference: ITU-R BT.709-6 section 3 (0.2126, 0.7152, 0.0722).
/// https://www.itu.int/rec/R-REC-BT.709-6-201506-I
/// Public conversion entry points reject unsupported primaries first.
fn matrix_coefficients(matrix: ColorMatrix) -> (u32, u32, u32) {
    if matrix == ColorMatrix::Bt601 {
        (16_829, 33_039, 6_416)
    } else {
        (11_966, 40_254, 4_064)
    }
}

/// Split a hardware NV12 capture into its luma/interleaved-chroma planes,
/// writing into the reusable buffers of `out` (no `.to_vec()`). Used by the
/// NV12 fast path of [`rgba_to_nv12_with_matrix_into`].
fn captured_nv12_to_frame_into(frame: &CapturedFrame, out: &mut Nv12Frame) -> Result<()> {
    FrameLayout::nv12(
        frame.width,
        frame.height,
        frame.stride as usize,
        frame.data.len(),
    )?;
    let width = frame.width;
    let height = frame.height;
    let y_stride = usize::try_from(frame.stride).unwrap_or(width as usize);
    let y_rows = usize::try_from(height).unwrap_or(0);
    let y_size = y_stride.saturating_mul(y_rows);
    if frame.data.len() < y_size {
        return Err(LuminaError::Codec("NV12 frame truncated".into()));
    }

    let uv_rows = y_rows / 2;
    let uv_stride = y_stride;
    let uv_size = uv_stride.saturating_mul(uv_rows);
    if frame.data.len() < y_size + uv_size {
        return Err(LuminaError::Codec("NV12 chroma plane truncated".into()));
    }

    out.y_plane.resize(y_size, 0);
    out.y_plane[..y_size].copy_from_slice(&frame.data[..y_size]);
    out.uv_plane.resize(uv_size, 0);
    out.uv_plane[..uv_size].copy_from_slice(&frame.data[y_size..y_size + uv_size]);
    out.y_stride = y_stride;
    out.uv_stride = uv_stride;
    out.width = width;
    out.height = height;
    Ok(())
}

/// Interleave YUV 4:2:0 planes into a packed NV12 frame, writing into the
/// reusable buffers of `out`. The expensive luma plane is copied via a single
/// `resize` + `copy_from_slice` (reusing capacity) instead of `.clone()`.
fn yuv420_to_nv12_into(yuv: &Yuv420Frame, out: &mut Nv12Frame) {
    let width = usize::try_from(yuv.width).unwrap_or(0);
    let height = usize::try_from(yuv.height).unwrap_or(0);
    let y_stride = yuv.y_stride;
    let uv_stride = y_stride;
    let uv_rows = height / 2;

    out.y_plane.resize(yuv.y_plane.len(), 0);
    out.y_plane.copy_from_slice(&yuv.y_plane);
    out.uv_plane.resize(uv_stride * uv_rows, 128);

    for row in 0..uv_rows {
        for col in 0..width / 2 {
            let uv_idx = row * uv_stride + col * 2;
            let src_idx = row * yuv.uv_stride + col;
            out.uv_plane[uv_idx] = yuv.u_plane[src_idx];
            out.uv_plane[uv_idx + 1] = yuv.v_plane[src_idx];
        }
    }

    out.y_stride = y_stride;
    out.uv_stride = uv_stride;
    out.width = yuv.width;
    out.height = yuv.height;
}

/// Deplane a hardware NV12 capture into YUV 4:2:0 planes, writing into the
/// reusable buffers of `out` (no fresh `Vec`s). This is the NV12 fast path of
/// [`rgba_to_yuv420_into`] and runs on the rav1e hot path when the capture
/// backend delivers NV12 directly.
fn nv12_to_yuv420_into(frame: &CapturedFrame, out: &mut Yuv420Frame) -> Result<()> {
    FrameLayout::nv12(
        frame.width,
        frame.height,
        frame.stride as usize,
        frame.data.len(),
    )?;
    let width = frame.width;
    let height = frame.height;
    let y_stride = usize::try_from(frame.stride).unwrap_or(width as usize);
    let y_rows = usize::try_from(height).unwrap_or(0);
    let y_size = y_stride.saturating_mul(y_rows);
    if frame.data.len() < y_size {
        return Err(LuminaError::Codec("NV12 frame truncated".into()));
    }

    let uv_width = width.div_ceil(2);
    let uv_height = height.div_ceil(2);
    let uv_stride = y_stride;
    let uv_rows = y_rows / 2;
    let uv_offset = y_size;
    if frame.data.len() < uv_offset + uv_stride.saturating_mul(uv_rows) {
        return Err(LuminaError::Codec("NV12 chroma plane truncated".into()));
    }

    out.y_plane.resize(y_size, 0);
    for row in 0..y_rows {
        let line = row * y_stride;
        out.y_plane[line..line + y_stride].copy_from_slice(&frame.data[line..line + y_stride]);
    }

    let uv_len = usize::try_from(u64::from(uv_width) * u64::from(uv_height))
        .map_err(|_| LuminaError::Codec("uv plane overflow".into()))?;
    out.u_plane.resize(uv_len, 128);
    out.v_plane.resize(uv_len, 128);

    for row in 0..uv_rows {
        for col in 0..uv_width as usize {
            let uv_idx = uv_offset + row * uv_stride + col * 2;
            let out_idx = row * uv_width as usize + col;
            out.u_plane[out_idx] = frame.data.get(uv_idx).copied().unwrap_or(128);
            out.v_plane[out_idx] = frame.data.get(uv_idx + 1).copied().unwrap_or(128);
        }
    }

    out.y_stride = y_stride;
    out.uv_stride = uv_width as usize;
    out.width = width;
    out.height = height;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use lumina_capture::{CapturedFrame, PixelFormat};

    #[test]
    fn malformed_nv12_packing_returns_an_error_without_clearing_output() {
        let malformed = Nv12Frame {
            width: 4,
            height: 4,
            y_stride: 4,
            uv_stride: 4,
            y_plane: vec![0; 15],
            uv_plane: vec![0; 8],
        };
        let mut output = vec![99; 10];
        let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            pack_nv12_into(&malformed, &mut output)
        }));
        assert!(
            result.is_ok(),
            "a truncated NV12 plane must return an error, not panic"
        );
        assert!(result.unwrap().is_err());
        assert_eq!(output, vec![99; 10]);
    }

    #[test]
    fn malformed_conversion_preserves_the_last_valid_scratch() {
        let mut scratch = rgba_to_yuv420(&paint_frame(4, 4, &[(100, 120, 140)], false)).unwrap();
        let previous = (
            scratch.y_plane.clone(),
            scratch.u_plane.clone(),
            scratch.v_plane.clone(),
        );
        for (width, height, stride, length, format) in [
            (0, 2, 0, 0, PixelFormat::Rgba),
            (2, 0, 8, 0, PixelFormat::Rgba),
            (2, 2, 7, 16, PixelFormat::Bgra),
            (2, 2, 8, 15, PixelFormat::Rgba),
            (3, 2, 3, 9, PixelFormat::Nv12),
            (2, 3, 2, 10, PixelFormat::Nv12),
            (4, 4, 3, 18, PixelFormat::Nv12),
        ] {
            let malformed =
                CapturedFrame::from_cpu_pixels(width, height, stride, 0, vec![0; length], format);
            assert!(
                rgba_to_yuv420_into(&malformed, ColorMatrix::Bt709, &mut scratch).is_err(),
                "malformed {format:?} {width}x{height} stride={stride} length={length} was accepted"
            );
            assert_eq!(
                (&scratch.y_plane, &scratch.u_plane, &scratch.v_plane),
                (&previous.0, &previous.1, &previous.2)
            );
        }
    }

    fn paint_frame(width: u32, height: u32, colors: &[(u8, u8, u8)], bgra: bool) -> CapturedFrame {
        let stride = width * 4;
        let mut data = vec![0u8; usize::try_from(stride * height).unwrap()];
        for y in 0..height {
            for x in 0..width {
                let i = usize::try_from(y * width + x).unwrap();
                let (r, g, b) = colors[i % colors.len()];
                let off = usize::try_from(y * stride + x * 4).unwrap();
                if bgra {
                    data[off] = b;
                    data[off + 1] = g;
                    data[off + 2] = r;
                } else {
                    data[off] = r;
                    data[off + 1] = g;
                    data[off + 2] = b;
                }
                data[off + 3] = 255;
            }
        }
        CapturedFrame {
            width,
            height,
            stride,
            timestamp_us: 0,
            data,
            format: if bgra {
                PixelFormat::Bgra
            } else {
                PixelFormat::Rgba
            },
            #[cfg(all(feature = "sck", target_os = "macos"))]
            pixel_buffer: None,
        }
    }

    #[test]
    fn nv12_scratch_reuses_all_five_planes_and_updates_every_pixel() {
        for bgra in [false, true] {
            let mut yuv = Yuv420Frame::default();
            let mut nv12 = Nv12Frame::default();
            let first = paint_frame(8, 4, &[(10, 20, 30)], bgra);
            rgba_to_nv12_with_scratch(&first, ColorMatrix::Bt709, &mut yuv, &mut nv12).unwrap();
            let pointers = (
                yuv.y_plane.as_ptr(),
                yuv.u_plane.as_ptr(),
                yuv.v_plane.as_ptr(),
                nv12.y_plane.as_ptr(),
                nv12.uv_plane.as_ptr(),
            );
            let changed = paint_frame(8, 4, &[(200, 100, 50)], bgra);
            rgba_to_nv12_with_scratch(&changed, ColorMatrix::Bt709, &mut yuv, &mut nv12).unwrap();
            assert_eq!(
                pointers,
                (
                    yuv.y_plane.as_ptr(),
                    yuv.u_plane.as_ptr(),
                    yuv.v_plane.as_ptr(),
                    nv12.y_plane.as_ptr(),
                    nv12.uv_plane.as_ptr()
                )
            );
            assert!(
                nv12.y_plane
                    .iter()
                    .all(|value| *value == rgb_to_y(200, 100, 50, ColorMatrix::Bt709))
            );
            let uv = [
                rgb_to_u(200, 100, 50, ColorMatrix::Bt709),
                rgb_to_v(200, 100, 50, ColorMatrix::Bt709),
            ];
            assert!(
                nv12.uv_plane
                    .as_chunks::<2>()
                    .0
                    .iter()
                    .all(|pair| *pair == uv)
            );
            let smaller = paint_frame(4, 2, &[(80, 80, 80)], bgra);
            rgba_to_nv12_with_scratch(&smaller, ColorMatrix::Bt709, &mut yuv, &mut nv12).unwrap();
            assert_eq!(
                (
                    nv12.width,
                    nv12.height,
                    nv12.y_plane.len(),
                    nv12.uv_plane.len()
                ),
                (4, 2, 8, 4)
            );
            let mut truncated = changed.clone();
            truncated.data.pop();
            assert!(
                rgba_to_nv12_with_scratch(&truncated, ColorMatrix::Bt709, &mut yuv, &mut nv12)
                    .is_err()
            );
        }
    }

    #[test]
    fn unsupported_wide_color_is_rejected_for_rgba_and_native_nv12() {
        for format in [PixelFormat::Rgba, PixelFormat::Nv12] {
            let mut frame = paint_frame(2, 2, &[(128, 128, 128)], false);
            frame.format = format;
            assert!(rgba_to_yuv420_with_matrix(&frame, ColorMatrix::DisplayP3).is_err());
            assert!(rgba_to_nv12_with_matrix(&frame, ColorMatrix::DisplayP3).is_err());
        }
    }

    #[test]
    fn bt709_reference_levels_do_not_clip_midtones_or_tint_gray() {
        let matrix = ColorMatrix::Bt709;
        for (rgb, expected) in [
            ((0, 0, 0), (16, 128, 128)),
            ((255, 255, 255), (235, 128, 128)),
            ((128, 128, 128), (126, 128, 128)),
            ((255, 0, 0), (63, 102, 240)),
            ((0, 255, 0), (173, 42, 26)),
            ((0, 0, 255), (32, 240, 118)),
        ] {
            assert_eq!(
                (
                    rgb_to_y(rgb.0, rgb.1, rgb.2, matrix),
                    rgb_to_u(rgb.0, rgb.1, rgb.2, matrix),
                    rgb_to_v(rgb.0, rgb.1, rgb.2, matrix)
                ),
                expected
            );
        }
    }

    /// The optimized batched loop must produce byte-identical luma/chroma to the
    /// per-pixel color math (only throughput changes, never the results).
    #[test]
    fn rgba_to_yuv420_matches_reference_color_math() {
        let palette = [
            (10u8, 20u8, 30u8),
            (200, 100, 50),
            (60, 160, 220),
            (128, 128, 128),
            (255, 0, 0),
            (0, 255, 0),
            (0, 0, 255),
            (123, 200, 77),
        ];
        let matrix = ColorMatrix::Bt709;
        for bgra in [false, true] {
            let frame = paint_frame(8, 4, &palette, bgra);
            let yuv = rgba_to_yuv420_with_matrix(&frame, matrix).unwrap();
            assert_eq!(yuv.y_stride, 8);
            assert_eq!(yuv.uv_stride, 4);

            // Luma: every pixel converted independently.
            for idx in 0..(8 * 4) {
                let (r, g, b) = palette[idx % palette.len()];
                assert_eq!(
                    yuv.y_plane[idx],
                    rgb_to_y(r, g, b, matrix),
                    "luma @ {idx} bgra={bgra}"
                );
            }

            // Chroma 4:2:0: top-left pixel of each 2x2 block is sampled.
            for crow in 0..2usize {
                for c in 0..4usize {
                    let src_x = c * 2;
                    let src_y = crow * 2;
                    let pal_idx = (src_y * 8 + src_x) % palette.len();
                    let (r, g, b) = palette[pal_idx];
                    let uv_idx = crow * 4 + c;
                    assert_eq!(
                        yuv.u_plane[uv_idx],
                        rgb_to_u(r, g, b, matrix),
                        "U @ {uv_idx} bgra={bgra}"
                    );
                    assert_eq!(
                        yuv.v_plane[uv_idx],
                        rgb_to_v(r, g, b, matrix),
                        "V @ {uv_idx} bgra={bgra}"
                    );
                }
            }
        }
    }

    /// Odd dimensions must still sample every block exactly once (no panic, no
    /// off-by-one), and round-trip through the same color math.
    #[test]
    fn rgba_to_yuv420_handles_odd_dimensions() {
        let palette = [(5, 15, 25), (240, 130, 60), (70, 170, 230)];
        let frame = paint_frame(5, 3, &palette, false);
        let yuv = rgba_to_yuv420_with_matrix(&frame, ColorMatrix::Bt709).unwrap();
        assert_eq!(yuv.u_plane.len(), 3 * 2); // uv_width=3, uv_height=2
        // Luma of the last pixel.
        assert_eq!(
            yuv.y_plane[5 * 3 - 1],
            rgb_to_y(palette[2].0, palette[2].1, palette[2].2, ColorMatrix::Bt709)
        );
    }

    /// The reusable-buffer `_into` variant must produce byte-identical YUV to
    /// the allocating path, and must not grow its buffers on a repeat call —
    /// that capacity reuse is the whole point of the hot-path scratch.
    #[test]
    fn rgba_to_yuv420_into_matches_and_reuses_buffer() {
        let palette = [
            (10, 20, 30),
            (200, 100, 50),
            (60, 160, 220),
            (128, 128, 128),
        ];
        let frame = paint_frame(8, 4, &palette, false);
        let reference = rgba_to_yuv420_with_matrix(&frame, ColorMatrix::Bt709).unwrap();

        let mut scratch = Yuv420Frame::default();
        rgba_to_yuv420_into(&frame, ColorMatrix::Bt709, &mut scratch).unwrap();
        assert_eq!(scratch.y_plane, reference.y_plane);
        assert_eq!(scratch.u_plane, reference.u_plane);
        assert_eq!(scratch.v_plane, reference.v_plane);
        assert_eq!(
            (scratch.y_stride, scratch.uv_stride),
            (reference.y_stride, reference.uv_stride)
        );

        // Second call: capacity retained (no growth) and content stable.
        let (cap_y, cap_u, cap_v) = (
            scratch.y_plane.capacity(),
            scratch.u_plane.capacity(),
            scratch.v_plane.capacity(),
        );
        rgba_to_yuv420_into(&frame, ColorMatrix::Bt709, &mut scratch).unwrap();
        assert_eq!(scratch.y_plane.capacity(), cap_y);
        assert_eq!(scratch.u_plane.capacity(), cap_u);
        assert_eq!(scratch.v_plane.capacity(), cap_v);
        assert_eq!(scratch.y_plane, reference.y_plane);
    }

    /// NV12 input must deplane into YUV420 via the `_into` hot path (this runs
    /// on the rav1e path for hardware NV12 capture), with explicit expected
    /// values rather than self-referential delegation.
    #[test]
    fn nv12_to_yuv420_into_deplanes_correctly() {
        // 4×2 NV12: luma plane 4×2, interleaved chroma 2×1.
        let (w, h) = (4u32, 2u32);
        let y_stride = w as usize;
        let y_size = y_stride * h as usize;
        let uv_stride = y_stride;
        let uv_size = uv_stride * (h / 2) as usize;
        let mut data = vec![0u8; y_size + uv_size];
        data[..y_size].copy_from_slice(&[10, 20, 30, 40, 50, 60, 70, 80]);
        // Interleaved UV pairs: [U0,V0, U1,V1].
        data[y_size..].copy_from_slice(&[110, 120, 130, 140]);

        let frame = CapturedFrame {
            width: w,
            height: h,
            stride: y_stride as u32,
            timestamp_us: 0,
            data,
            format: PixelFormat::Nv12,
            #[cfg(all(feature = "sck", target_os = "macos"))]
            pixel_buffer: None,
        };

        let mut scratch = Yuv420Frame::default();
        rgba_to_yuv420_into(&frame, ColorMatrix::Bt709, &mut scratch).unwrap();
        assert_eq!(scratch.y_plane, vec![10, 20, 30, 40, 50, 60, 70, 80]);
        assert_eq!(scratch.u_plane, vec![110, 130]);
        assert_eq!(scratch.v_plane, vec![120, 140]);
        assert_eq!((scratch.y_stride, scratch.uv_stride), (4, 2));
    }

    /// Throughput probe (not a correctness gate). Run with:
    ///   cargo test -p lumina-encode bench_rgba_to_yuv420 -- --ignored --nocapture
    #[test]
    #[ignore = "throughput probe"]
    fn bench_rgba_to_yuv420_1080p() {
        let (w, h) = (1920u32, 1080u32);
        let stride = w * 4;
        let frame = CapturedFrame {
            width: w,
            height: h,
            stride,
            timestamp_us: 0,
            data: vec![170u8; usize::try_from(stride * h).unwrap()],
            format: PixelFormat::Rgba,
            #[cfg(all(feature = "sck", target_os = "macos"))]
            pixel_buffer: None,
        };
        // warmup (first call also primes the rayon pool)
        let _ = rgba_to_yuv420_with_matrix(&frame, ColorMatrix::Bt709).unwrap();
        let iters = 20u32;
        let start = std::time::Instant::now();
        for _ in 0..iters {
            let _ = rgba_to_yuv420_with_matrix(&frame, ColorMatrix::Bt709).unwrap();
        }
        let elapsed = start.elapsed();
        eprintln!(
            "rgba_to_yuv420 1080p optimized: {:.3} ms/frame over {iters} iters ({:.1} fps)",
            elapsed.as_secs_f64() * 1000.0 / iters as f64,
            iters as f64 / elapsed.as_secs_f64()
        );
    }
}
