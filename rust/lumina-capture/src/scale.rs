use image::imageops::FilterType;
use image::{ImageBuffer, Rgba};
use lumina_core::error::{LuminaError, Result};

use crate::frame::{CapturedFrame, PixelFormat};

/// Downscale frames that exceed encoder limits. Large Retina/4K captures are the
/// main reason software AV1 encode falls behind hardware paths (Screen Sharing, Screens).
pub fn downscale_for_encode(
    frame: CapturedFrame,
    max_width: u32,
    max_height: u32,
) -> Result<CapturedFrame> {
    if frame.width <= max_width && frame.height <= max_height {
        return Ok(frame);
    }

    let scale_w = f64::from(max_width) / f64::from(frame.width);
    let scale_h = f64::from(max_height) / f64::from(frame.height);
    let scale = scale_w.min(scale_h);
    let target_w = even_dimension((f64::from(frame.width) * scale).floor() as u32);
    let target_h = even_dimension((f64::from(frame.height) * scale).floor() as u32);

    if target_w == 0 || target_h == 0 {
        return Err(LuminaError::Capture("downscale target size is zero".into()));
    }

    let rgba = to_rgba_buffer(&frame)?;
    let resized = image::imageops::resize(&rgba, target_w, target_h, FilterType::Triangle);
    let data = resized.into_raw();

    Ok(CapturedFrame {
        width: target_w,
        height: target_h,
        stride: target_w * 4,
        timestamp_us: frame.timestamp_us,
        data,
        format: PixelFormat::Rgba,
        #[cfg(all(feature = "sck", target_os = "macos"))]
        pixel_buffer: frame.pixel_buffer.clone(),
    })
}

fn to_rgba_buffer(frame: &CapturedFrame) -> Result<ImageBuffer<Rgba<u8>, Vec<u8>>> {
    let mut buffer = ImageBuffer::new(frame.width, frame.height);
    for y in 0..frame.height {
        for x in 0..frame.width {
            let Some(offset) = pixel_offset(frame.stride, x, y) else {
                continue;
            };
            if offset + 3 >= frame.data.len() {
                continue;
            }
            let pixel = match frame.format {
                PixelFormat::Rgba => Rgba([
                    frame.data[offset],
                    frame.data[offset + 1],
                    frame.data[offset + 2],
                    frame.data[offset + 3],
                ]),
                PixelFormat::Bgra => Rgba([
                    frame.data[offset + 2],
                    frame.data[offset + 1],
                    frame.data[offset],
                    255,
                ]),
                PixelFormat::Nv12 => {
                    return Err(LuminaError::Capture("NV12 downscale unsupported".into()))
                }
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