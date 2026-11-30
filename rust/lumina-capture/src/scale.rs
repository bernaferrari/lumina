use fast_image_resize::{FilterType, PixelType, ResizeAlg, ResizeOptions, Resizer, images::Image};
use image::{ImageBuffer, Rgba};
use lumina_core::error::{LuminaError, Result};
use lumina_core::frame_layout::FrameLayout;

use crate::frame::{CapturedFrame, PixelFormat};

/// Downscale frames that exceed encoder limits. Large Retina/4K captures are the
/// main reason software AV1 encode falls behind hardware paths (Screen Sharing, Screens).
pub fn downscale_for_encode(
    mut frame: CapturedFrame,
    max_width: u32,
    max_height: u32,
) -> Result<CapturedFrame> {
    if !frame.has_valid_dimensions() || max_width == 0 || max_height == 0 {
        return Err(LuminaError::Capture("invalid downscale dimensions".into()));
    }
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
    if !frame.has_valid_dimensions() || max_width == 0 || max_height == 0 {
        return Err(LuminaError::Capture("invalid downscale dimensions".into()));
    }
    if matches!(frame.format, PixelFormat::Rgba | PixelFormat::Bgra) {
        FrameLayout::rgba(frame.width, frame.height, frame.width * 4, usize::MAX)?;
    }
    let scale_w = f64::from(max_width) / f64::from(frame.width);
    let scale_h = f64::from(max_height) / f64::from(frame.height);
    let scale = scale_w.min(scale_h).min(1.0);
    let target_w = (f64::from(frame.width) * scale).floor() as u32 & !1;
    let target_h = (f64::from(frame.height) * scale).floor() as u32 & !1;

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
        stride: target_w
            .checked_mul(4)
            .ok_or_else(|| LuminaError::Capture("resize stride overflow".into()))?,
        timestamp_us,
        data: resized.into_vec(),
        format: PixelFormat::Rgba,
        #[cfg(all(feature = "sck", target_os = "macos"))]
        pixel_buffer: None,
    })
}

fn nv12_to_rgba_buffer(frame: &CapturedFrame) -> Result<ImageBuffer<Rgba<u8>, Vec<u8>>> {
    if frame.width == 0 || frame.height == 0 {
        return Err(LuminaError::Capture(
            "NV12 frame has zero dimensions".into(),
        ));
    }
    let y_stride = frame.stride as usize;
    let uv_row_bytes = 2 * (frame.width as usize).div_ceil(2);
    if y_stride < uv_row_bytes {
        return Err(LuminaError::Capture(
            "NV12 stride is shorter than rounded width".into(),
        ));
    }
    let y_rows = frame.height as usize;
    let y_size = y_stride
        .checked_mul(y_rows)
        .ok_or_else(|| LuminaError::Capture("NV12 luma size overflow".into()))?;
    if frame.data.len() < y_size {
        return Err(LuminaError::Capture("NV12 frame truncated".into()));
    }
    let uv_rows = y_rows.div_ceil(2);
    let uv_stride = y_stride;
    let uv_offset = y_size;
    let uv_size = uv_stride
        .checked_mul(uv_rows)
        .ok_or_else(|| LuminaError::Capture("NV12 chroma size overflow".into()))?;
    let uv_end = uv_offset
        .checked_add(uv_size)
        .ok_or_else(|| LuminaError::Capture("NV12 plane size overflow".into()))?;
    if frame.data.len() < uv_end {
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

    #[test]
    fn cpu_resize_rejects_zero_and_excessive_dimensions() {
        let mut invalid = frame(PixelFormat::Rgba, 32);
        invalid.width = 0;
        assert!(downscale_cpu_frame(&invalid, 4, 2).is_err());
        let mut invalid = frame(PixelFormat::Rgba, 32);
        invalid.height = 0;
        assert!(downscale_cpu_frame(&invalid, 4, 2).is_err());
        assert!(downscale_cpu_frame(&frame(PixelFormat::Rgba, 32), 0, 2).is_err());
        let mut invalid = frame(PixelFormat::Rgba, 32);
        invalid.width = 16_385;
        assert!(downscale_cpu_frame(&invalid, 4, 2).is_err());
    }

    #[test]
    fn nv12_rejects_stride_shorter_than_width() {
        let invalid = CapturedFrame {
            width: 8,
            height: 2,
            stride: 7,
            timestamp_us: 0,
            data: vec![128; 32],
            format: PixelFormat::Nv12,
            #[cfg(all(feature = "sck", target_os = "macos"))]
            pixel_buffer: None,
        };
        assert!(nv12_to_rgba_buffer(&invalid).is_err());
    }

    #[test]
    fn nv12_odd_height_requires_the_final_chroma_row() {
        let width = 4;
        let height = 3;
        let y_size = (width * height) as usize;
        let mut truncated = CapturedFrame {
            width,
            height,
            stride: width,
            timestamp_us: 0,
            data: vec![128; y_size + width as usize],
            format: PixelFormat::Nv12,
            #[cfg(all(feature = "sck", target_os = "macos"))]
            pixel_buffer: None,
        };
        assert!(nv12_to_rgba_buffer(&truncated).is_err());
        truncated.data.extend(vec![128; width as usize]);
        assert!(nv12_to_rgba_buffer(&truncated).is_ok());
    }
    #[test]
    fn downscale_does_not_upscale_and_rejects_one_pixel_resize_limit() {
        let source = frame(PixelFormat::Rgba, 32);
        let resized = downscale_cpu_frame(&source, 16, 16).unwrap();
        assert_eq!((resized.width, resized.height), (8, 4));

        let mut narrow_limit = frame(PixelFormat::Rgba, 32);
        narrow_limit.width = 4;
        narrow_limit.height = 4;
        assert!(downscale_cpu_frame(&narrow_limit, 1, 1).is_err());
    }

    #[test]
    fn nv12_odd_width_missing_final_v_is_rejected() {
        // Width 3 requires four interleaved UV bytes per chroma row; stride 3
        // would make the final V sample bleed into the next row.
        let frame = CapturedFrame {
            width: 3,
            height: 2,
            stride: 3,
            timestamp_us: 0,
            data: vec![0; 9],
            format: PixelFormat::Nv12,
            #[cfg(all(feature = "sck", target_os = "macos"))]
            pixel_buffer: None,
        };
        assert!(nv12_to_rgba_buffer(&frame).is_err());
    }

    #[test]
    fn downscale_for_encode_rejects_zero_width_before_pass_through() {
        let mut invalid = frame(PixelFormat::Rgba, 32);
        invalid.width = 0;
        assert!(downscale_for_encode(invalid, 8, 4).is_err());
    }
}
