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
    let width = frame.width;
    let height = frame.height;
    let y_len = usize::try_from(u64::from(width) * u64::from(height))
        .map_err(|_| LuminaError::Codec("y plane overflow".into()))?;
    let uv_width = width.div_ceil(2);
    let uv_height = height.div_ceil(2);
    let uv_len = usize::try_from(u64::from(uv_width) * u64::from(uv_height))
        .map_err(|_| LuminaError::Codec("uv plane overflow".into()))?;

    let mut y_plane = vec![0u8; y_len];
    let mut u_plane = vec![0u8; uv_len];
    let mut v_plane = vec![0u8; uv_len];

    if matches!(frame.format, PixelFormat::Nv12) {
        return nv12_to_yuv420(frame);
    }

    let stride = frame.stride;
    let is_bgra = matches!(frame.format, PixelFormat::Bgra);

    let width_usize = usize::try_from(width).expect("width fits usize");
    let data = &frame.data;

    y_plane
        .par_chunks_mut(width_usize)
        .enumerate()
        .for_each(|(row, y_row)| {
            let y = u32::try_from(row).expect("row index");
            for (x, y_cell) in y_row.iter_mut().enumerate() {
                let x = u32::try_from(x).expect("column index");
                let Some(offset) = pixel_offset(stride, x, y) else {
                    continue;
                };
                if offset + 2 >= data.len() {
                    continue;
                }
                let (r, g, b) = if is_bgra {
                    (data[offset + 2], data[offset + 1], data[offset])
                } else {
                    (data[offset], data[offset + 1], data[offset + 2])
                };
                *y_cell = rgb_to_y(r, g, b, matrix);
            }
        });

    for y in (0..height).step_by(2) {
        for x in (0..width).step_by(2) {
            let Some(offset) = pixel_offset(stride, x, y) else {
                continue;
            };
            if offset + 2 >= data.len() {
                continue;
            }
            let (r, g, b) = if is_bgra {
                (data[offset + 2], data[offset + 1], data[offset])
            } else {
                (data[offset], data[offset + 1], data[offset + 2])
            };
            let Ok(uv_index) =
                usize::try_from(u64::from(y / 2) * u64::from(uv_width) + u64::from(x / 2))
            else {
                continue;
            };
            u_plane[uv_index] = rgb_to_u(r, g, b, matrix);
            v_plane[uv_index] = rgb_to_v(r, g, b, matrix);
        }
    }

    Ok(Yuv420Frame {
        y_plane,
        u_plane,
        v_plane,
        y_stride: usize::try_from(width).expect("width fits usize"),
        uv_stride: usize::try_from(uv_width).expect("uv width fits usize"),
        width,
        height,
    })
}

fn rgb_to_y(r: u8, g: u8, b: u8, matrix: ColorMatrix) -> u8 {
    let (kr, kg, kb) = matrix_coefficients(matrix);
    let y = 16u32
        .saturating_add((kr * u32::from(r) + kg * u32::from(g) + kb * u32::from(b)) >> 16);
    u8::try_from(y.min(235)).unwrap_or(235)
}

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

fn pixel_offset(stride: u32, x: u32, y: u32) -> Option<usize> {
    let byte_offset = u64::from(y) * u64::from(stride) + u64::from(x) * 4;
    usize::try_from(byte_offset).ok()
}