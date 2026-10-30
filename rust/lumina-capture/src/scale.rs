use fast_image_resize::{FilterType, PixelType, ResizeAlg, ResizeOptions, Resizer, images::Image};
use image::{ImageBuffer, Rgba};
use lumina_core::error::{LuminaError, Result};

use crate::frame::{CapturedFrame, PixelFormat};

/// Downscale frames that exceed encoder limits. Large Retina/4K captures are the
/// main reason software AV1 encode falls behind hardware paths (Screen Sharing, Screens).
pub fn downscale_for_encode(
    mut frame: CapturedFrame,
    max_width: u32,
    max_height: u32,
) -> Result<CapturedFrame> {
    if frame.width <= max_width && frame.height <= max_height {
        return Ok(frame);
    }

    frame.ensure_cpu_pixels();
    frame.release_pixel_buffer();

    downscale_cpu_frame(&frame, max_width, max_height)
}

/// Resize shared CPU pixels without cloning the full source capture. Native
/// retained buffers must be materialized by their owner before calling this.
pub fn downscale_cpu_frame(
    frame: &CapturedFrame,
    max_width: u32,
    max_height: u32,
) -> Result<CapturedFrame> {
    let scale_w = f64::from(max_width) / f64::from(frame.width);
    let scale_h = f64::from(max_height) / f64::from(frame.height);
    let scale = scale_w.min(scale_h);
    let target_w = even_dimension((f64::from(frame.width) * scale).floor() as u32);
    let target_h = even_dimension((f64::from(frame.height) * scale).floor() as u32);

    if target_w == 0 || target_h == 0 {
        return Err(LuminaError::Capture("downscale target size is zero".into()));
    }

    let rgba = to_rgba_buffer(frame)?;
    downscale_rgba_frame(frame.timestamp_us, rgba, target_w, target_h)
}

fn downscale_rgba_frame(
    timestamp_us: u64,
    rgba: ImageBuffer<Rgba<u8>, Vec<u8>>,
    target_w: u32,
    target_h: u32,
) -> Result<CapturedFrame> {
    // Bilinear convolution preserves the existing triangle-filter quality.
    // SIMD is selected by the library from supported CPU extensions; no GPU
    // device or graphics context is involved.
    let source = Image::from_vec_u8(
        rgba.width(),
        rgba.height(),
        rgba.into_raw(),
        PixelType::U8x4,
    )
    .map_err(|error| LuminaError::Capture(format!("resize source: {error}")))?;
    let mut resized = Image::new(target_w, target_h, PixelType::U8x4);
    Resizer::new()
        .resize(
            &source,
            &mut resized,
            &ResizeOptions::new().resize_alg(ResizeAlg::Convolution(FilterType::Bilinear)),
        )
        .map_err(|error| LuminaError::Capture(format!("CPU resize: {error}")))?;
    Ok(CapturedFrame {
        width: target_w,
        height: target_h,
        stride: target_w * 4,
        timestamp_us,
        data: resized.into_vec(),
        format: PixelFormat::Rgba,
        #[cfg(all(feature = "sck", target_os = "macos"))]
        pixel_buffer: None,
    })
}

fn nv12_to_rgba_buffer(frame: &CapturedFrame) -> Result<ImageBuffer<Rgba<u8>, Vec<u8>>> {
    let y_stride = usize::try_from(frame.stride).unwrap_or(frame.width as usize);
    let y_rows = usize::try_from(frame.height).unwrap_or(0);
    let y_size = y_stride.saturating_mul(y_rows);
    if frame.data.len() < y_size {
        return Err(LuminaError::Capture("NV12 frame truncated".into()));
    }
    let uv_rows = y_rows / 2;
    let uv_stride = y_stride;
    let uv_offset = y_size;
    if frame.data.len() < uv_offset + uv_stride.saturating_mul(uv_rows) {
        return Err(LuminaError::Capture("NV12 chroma plane truncated".into()));
    }

    let mut buffer = ImageBuffer::new(frame.width, frame.height);
    for y in 0..frame.height {
        for x in 0..frame.width {
            let y_idx = y as usize * y_stride + x as usize;
            let y_val = frame.data.get(y_idx).copied().unwrap_or(16);
            let uv_row = (y / 2) as usize;
            let uv_col = ((x / 2) * 2) as usize;
            let uv_idx = uv_offset + uv_row * uv_stride + uv_col;
            let u = frame.data.get(uv_idx).copied().unwrap_or(128);
            let v = frame.data.get(uv_idx + 1).copied().unwrap_or(128);
            let (r, g, b) = yuv_to_rgb(y_val, u, v);
            buffer.put_pixel(x, y, Rgba([r, g, b, 255]));
        }
    }
    Ok(buffer)
}

fn yuv_to_rgb(y: u8, u: u8, v: u8) -> (u8, u8, u8) {
    let y = i32::from(y) - 16;
    let u = i32::from(u) - 128;
    let v = i32::from(v) - 128;
    let r = ((298 * y + 409 * v + 128) >> 8).clamp(0, 255) as u8;
    let g = ((298 * y - 100 * u - 208 * v + 128) >> 8).clamp(0, 255) as u8;
    let b = ((298 * y + 516 * u + 128) >> 8).clamp(0, 255) as u8;
    (r, g, b)
}

fn to_rgba_buffer(frame: &CapturedFrame) -> Result<ImageBuffer<Rgba<u8>, Vec<u8>>> {
    if matches!(frame.format, PixelFormat::Nv12) {
        return nv12_to_rgba_buffer(frame);
    }

    let row = frame
        .width
        .checked_mul(4)
        .ok_or_else(|| LuminaError::Capture("capture row overflow".into()))?;
    let required = u64::from(frame.stride) * u64::from(frame.height);
    if frame.stride < row || required > frame.data.len() as u64 {
        return Err(LuminaError::Capture(
            "packed capture frame truncated".into(),
        ));
    }
    // Nv12 is handled above; BGRA swaps R/B and forces opaque alpha.
    let bgr = matches!(frame.format, PixelFormat::Bgra);
    let mut buffer = ImageBuffer::new(frame.width, frame.height);
    for y in 0..frame.height {
        for x in 0..frame.width {
            let Some(offset) = pixel_offset(frame.stride, x, y) else {
                continue;
            };
            if offset + 3 >= frame.data.len() {
                continue;
            }
            let pixel = if bgr {
                Rgba([
                    frame.data[offset + 2],
                    frame.data[offset + 1],
                    frame.data[offset],
                    255,
                ])
            } else {
                Rgba([
                    frame.data[offset],
                    frame.data[offset + 1],
                    frame.data[offset + 2],
                    frame.data[offset + 3],
                ])
            };
            buffer.put_pixel(x, y, pixel);
        }
    }
    Ok(buffer)
}

fn even_dimension(value: u32) -> u32 {
    if value.is_multiple_of(2) {
        value
    } else {
        value.saturating_sub(1).max(2)
    }
}

fn pixel_offset(stride: u32, x: u32, y: u32) -> Option<usize> {
    let byte_offset = u64::from(y) * u64::from(stride) + u64::from(x) * 4;
    usize::try_from(byte_offset).ok()
}

#[cfg(test)]
mod tests {
    use super::*;
    fn frame(format: PixelFormat, stride: u32) -> CapturedFrame {
        let mut data = vec![99; stride as usize * 4];
        for row in data.chunks_exact_mut(stride as usize) {
            for pixel in row[..8 * 4].as_chunks_mut::<4>().0 {
                *pixel = [30, 20, 10, 255];
            }
        }
        CapturedFrame {
            width: 8,
            height: 4,
            stride,
            timestamp_us: 123,
            data,
            format,
            #[cfg(all(feature = "sck", target_os = "macos"))]
            pixel_buffer: None,
        }
    }
    #[test]
    fn cpu_resize_preserves_color_aspect_timestamp_and_ignores_padding() {
        for (format, expected) in [
            (PixelFormat::Rgba, [30, 20, 10, 255]),
            (PixelFormat::Bgra, [10, 20, 30, 255]),
        ] {
            let resized = downscale_for_encode(frame(format, 40), 4, 4).unwrap();
            assert_eq!(
                (resized.width, resized.height, resized.timestamp_us),
                (4, 2, 123)
            );
            assert!(
                resized
                    .data
                    .as_chunks::<4>()
                    .0
                    .iter()
                    .all(|pixel| *pixel == expected)
            );
        }
    }
    #[test]
    fn packed_resize_rejects_truncated_data_and_short_stride() {
        let mut invalid = frame(PixelFormat::Rgba, 32);
        invalid.data.pop();
        assert!(downscale_for_encode(invalid, 4, 2).is_err());
        let mut invalid = frame(PixelFormat::Rgba, 32);
        invalid.stride = 31;
        assert!(downscale_for_encode(invalid, 4, 2).is_err());
    }
}
