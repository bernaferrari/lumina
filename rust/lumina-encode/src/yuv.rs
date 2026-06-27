use lumina_capture::{CapturedFrame, PixelFormat};
use lumina_core::error::{LuminaError, Result};
use rayon::prelude::*;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ColorMatrix {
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
}

#[derive(Clone)]
pub struct Nv12Frame {
    pub y_plane: Vec<u8>,
    pub uv_plane: Vec<u8>,
    pub y_stride: usize,
    pub uv_stride: usize,
    pub width: u32,
    pub height: u32,
}

#[derive(Clone)]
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

pub fn rgba_to_nv12_with_matrix(
    frame: &CapturedFrame,
    matrix: ColorMatrix,
) -> Result<Nv12Frame> {
    if matches!(frame.format, PixelFormat::Nv12) {
        return captured_nv12_to_frame(frame);
    }
    let yuv = rgba_to_yuv420_with_matrix(frame, matrix)?;
    Ok(yuv420_to_nv12(&yuv))
}

pub fn pack_nv12(nv12: &Nv12Frame) -> Vec<u8> {
    let y_rows = usize::try_from(nv12.height).unwrap_or(0);
    let uv_rows = y_rows / 2;
    let mut buf = Vec::with_capacity(nv12.y_stride * y_rows + nv12.uv_stride * uv_rows);
    for row in 0..y_rows {
        let start = row * nv12.y_stride;
        buf.extend_from_slice(&nv12.y_plane[start..start + nv12.y_stride]);
    }
    for row in 0..uv_rows {
        let start = row * nv12.uv_stride;
        buf.extend_from_slice(&nv12.uv_plane[start..start + nv12.uv_stride]);
    }
    buf
}

pub fn rgba_to_yuv420_with_matrix(
    frame: &CapturedFrame,
    matrix: ColorMatrix,
) -> Result<Yuv420Frame> {
    // Fast path for hardware-captured NV12 (no CPU color conversion needed).
    if matches!(frame.format, PixelFormat::Nv12) {
        return nv12_to_yuv420(frame);
    }

    let width = usize::try_from(frame.width)
        .map_err(|_| LuminaError::Codec("width overflow".into()))?;
    let height = usize::try_from(frame.height)
        .map_err(|_| LuminaError::Codec("height overflow".into()))?;
    let stride = usize::try_from(frame.stride)
        .map_err(|_| LuminaError::Codec("stride overflow".into()))?;
    let uv_width = width.div_ceil(2);
    let uv_height = height.div_ceil(2);
    let y_len = width
        .checked_mul(height)
        .ok_or_else(|| LuminaError::Codec("y plane overflow".into()))?;
    let uv_len = uv_width
        .checked_mul(uv_height)
        .ok_or_else(|| LuminaError::Codec("uv plane overflow".into()))?;

    let mut y_plane = vec![0u8; y_len];
    let mut u_plane = vec![0u8; uv_len];
    let mut v_plane = vec![0u8; uv_len];

    let is_bgra = matches!(frame.format, PixelFormat::Bgra);
    let data = frame.data.as_slice();
    // Bytes of packed RGBA/BGRA per pixel row (no padding).
    let row_bytes = width.checked_mul(4).unwrap_or(0);

    // --- Luma --------------------------------------------------------------
    // One bounds check per row, then a tight 4-byte/pixel scan. The old code
    // called `pixel_offset()` (u64 mul + Option + try_from) and re-checked
    // bounds on every pixel; this collapses that to a single slice + zip.
    // Safe: `data.get(..)` clamps to the buffer, so truncated rows degrade to
    // the available pixels (zero-filled remainder) instead of indexing OOB.
    y_plane
        .par_chunks_mut(width)
        .enumerate()
        .for_each(|(row, y_row)| {
            let row_start = row * stride;
            let src = data.get(row_start..).unwrap_or(&[]);
            let avail = src.len().min(row_bytes);
            for (px, y_cell) in src[..avail].chunks_exact(4).zip(y_row.iter_mut()) {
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
    u_plane
        .par_chunks_mut(uv_width)
        .zip(v_plane.par_chunks_mut(uv_width))
        .enumerate()
        .for_each(|(crow, (u_row, v_row))| {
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

    Ok(Yuv420Frame {
        y_plane,
        u_plane,
        v_plane,
        y_stride: width,
        uv_stride: uv_width,
        width: frame.width,
        height: frame.height,
    })
}

#[inline]
fn rgb_to_y(r: u8, g: u8, b: u8, matrix: ColorMatrix) -> u8 {
    let (kr, kg, kb) = matrix_coefficients(matrix);
    let y = 16u32
        .saturating_add((kr * u32::from(r) + kg * u32::from(g) + kb * u32::from(b)) >> 16);
    u8::try_from(y.min(235)).unwrap_or(235)
}

#[inline]
fn rgb_to_u(r: u8, g: u8, b: u8, matrix: ColorMatrix) -> u8 {
    let u = match matrix {
        ColorMatrix::Bt709 => 128u32
            .saturating_sub((38_018u32 * u32::from(r) + 75_422u32 * u32::from(g)) >> 16)
            .saturating_add((112_438u32 * u32::from(b)) >> 16),
        ColorMatrix::DisplayP3 => 128u32
            .saturating_sub((39_266u32 * u32::from(r) + 76_940u32 * u32::from(g)) >> 16)
            .saturating_add((112_438u32 * u32::from(b)) >> 16),
    };
    u8::try_from(u.min(240)).unwrap_or(240)
}

#[inline]
fn rgb_to_v(r: u8, g: u8, b: u8, matrix: ColorMatrix) -> u8 {
    let v = match matrix {
        ColorMatrix::Bt709 => 128u32
            .saturating_add((112_438u32 * u32::from(r)) >> 16)
            .saturating_sub((94_150u32 * u32::from(g) + 18_678u32 * u32::from(b)) >> 16),
        ColorMatrix::DisplayP3 => 128u32
            .saturating_add((112_438u32 * u32::from(r)) >> 16)
            .saturating_sub((96_400u32 * u32::from(g) + 16_038u32 * u32::from(b)) >> 16),
    };
    u8::try_from(v.min(240)).unwrap_or(240)
}

/// Fixed-point BT.709 (sRGB) and BT.2020 (wide / Display P3) coefficients.
fn matrix_coefficients(matrix: ColorMatrix) -> (u32, u32, u32) {
    match matrix {
        ColorMatrix::Bt709 => (65_738, 129_057, 25_020),
        ColorMatrix::DisplayP3 => (68_492, 133_974, 21_026),
    }
}

fn captured_nv12_to_frame(frame: &CapturedFrame) -> Result<Nv12Frame> {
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

    Ok(Nv12Frame {
        y_plane: frame.data[..y_size].to_vec(),
        uv_plane: frame.data[y_size..y_size + uv_size].to_vec(),
        y_stride,
        uv_stride,
        width,
        height,
    })
}

fn yuv420_to_nv12(yuv: &Yuv420Frame) -> Nv12Frame {
    let width = usize::try_from(yuv.width).unwrap_or(0);
    let height = usize::try_from(yuv.height).unwrap_or(0);
    let y_stride = yuv.y_stride;
    let uv_stride = y_stride;
    let uv_rows = height / 2;
    let mut uv_plane = vec![128u8; uv_stride * uv_rows];

    for row in 0..uv_rows {
        for col in 0..width / 2 {
            let uv_idx = row * uv_stride + col * 2;
            let src_idx = row * yuv.uv_stride + col;
            uv_plane[uv_idx] = yuv.u_plane[src_idx];
            uv_plane[uv_idx + 1] = yuv.v_plane[src_idx];
        }
    }

    Nv12Frame {
        y_plane: yuv.y_plane.clone(),
        uv_plane,
        y_stride,
        uv_stride,
        width: yuv.width,
        height: yuv.height,
    }
}

fn nv12_to_yuv420(frame: &CapturedFrame) -> Result<Yuv420Frame> {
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

    let mut y_plane = vec![0u8; y_size];
    for row in 0..y_rows {
        let src = row * y_stride;
        let dst = row * y_stride;
        y_plane[dst..dst + y_stride]
            .copy_from_slice(&frame.data[src..src + y_stride]);
    }

    let uv_len = usize::try_from(u64::from(uv_width) * u64::from(uv_height))
        .map_err(|_| LuminaError::Codec("uv plane overflow".into()))?;
    let mut u_plane = vec![128u8; uv_len];
    let mut v_plane = vec![128u8; uv_len];

    for row in 0..uv_rows {
        for col in 0..uv_width as usize {
            let uv_idx = uv_offset + row * uv_stride + col * 2;
            let out_idx = row * uv_width as usize + col;
            u_plane[out_idx] = frame.data.get(uv_idx).copied().unwrap_or(128);
            v_plane[out_idx] = frame.data.get(uv_idx + 1).copied().unwrap_or(128);
        }
    }

    Ok(Yuv420Frame {
        y_plane,
        u_plane,
        v_plane,
        y_stride,
        uv_stride: usize::try_from(uv_width).expect("uv width fits usize"),
        width,
        height,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use lumina_capture::{CapturedFrame, PixelFormat};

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
            format: if bgra { PixelFormat::Bgra } else { PixelFormat::Rgba },
            #[cfg(all(feature = "sck", target_os = "macos"))]
            pixel_buffer: None,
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
                assert_eq!(yuv.y_plane[idx], rgb_to_y(r, g, b, matrix), "luma @ {idx} bgra={bgra}");
            }

            // Chroma 4:2:0: top-left pixel of each 2x2 block is sampled.
            for crow in 0..2usize {
                for c in 0..4usize {
                    let src_x = c * 2;
                    let src_y = crow * 2;
                    let pal_idx = (src_y * 8 + src_x) % palette.len();
                    let (r, g, b) = palette[pal_idx];
                    let uv_idx = crow * 4 + c;
                    assert_eq!(yuv.u_plane[uv_idx], rgb_to_u(r, g, b, matrix), "U @ {uv_idx} bgra={bgra}");
                    assert_eq!(yuv.v_plane[uv_idx], rgb_to_v(r, g, b, matrix), "V @ {uv_idx} bgra={bgra}");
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
        assert_eq!(yuv.y_plane[5 * 3 - 1], rgb_to_y(palette[1].0, palette[1].1, palette[1].2, ColorMatrix::Bt709));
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