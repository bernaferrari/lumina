use crate::frame::{CapturedFrame, PixelFormat};

/// Solid black frame matching dimensions — used when privacy curtain is active.
pub fn black_frame(template: &CapturedFrame) -> CapturedFrame {
    let byte_len = usize::try_from(template.stride.saturating_mul(template.height))
        .unwrap_or(template.data.len())
        .max(template.data.len());
    CapturedFrame {
        width: template.width,
        height: template.height,
        stride: template.stride,
        timestamp_us: template.timestamp_us,
        data: vec![0u8; byte_len],
        format: PixelFormat::Rgba,
        #[cfg(all(feature = "sck", target_os = "macos"))]
        pixel_buffer: None,
    }
}
