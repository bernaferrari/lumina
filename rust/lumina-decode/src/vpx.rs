use std::mem::MaybeUninit;
use std::ptr;

use lumina_core::capabilities::VideoCodec;
use lumina_core::error::{LuminaError, Result};
use lumina_core::frame_layout::FrameLayout;
use vpx_sys::*;

use crate::yuv::{Matrix, Plane, Range, i420_to_rgba as convert_i420};

pub struct VpxDecoder {
    ctx: vpx_codec_ctx_t,
}

impl VpxDecoder {
    pub fn new(codec: VideoCodec) -> Result<Self> {
        if !matches!(codec, VideoCodec::Vp8 | VideoCodec::Vp9) {
            return Err(LuminaError::Codec(format!(
                "vpx decoder does not support {codec:?}"
            )));
        }

        let iface = match codec {
            VideoCodec::Vp8 => call_vpx_ptr!(vpx_codec_vp8_dx())?,
            VideoCodec::Vp9 => call_vpx_ptr!(vpx_codec_vp9_dx())?,
            _ => return Err(LuminaError::Codec("unsupported vpx codec".into())),
        };

        let mut ctx = unsafe { MaybeUninit::zeroed().assume_init() };
        call_vpx!(vpx_codec_dec_init_ver(
            &mut ctx,
            iface,
            ptr::null(),
            0,
            VPX_DECODER_ABI_VERSION as i32,
        ))?;

        Ok(Self { ctx })
    }

    pub fn decode(
        &mut self,
        payload: &[u8],
        timestamp_us: u64,
        rgba_buffer: &mut Vec<u8>,
    ) -> Result<Option<super::DecodedFrame>> {
        let pts = timestamp_tag(timestamp_us)?;
        let data_len = u32::try_from(payload.len())
            .map_err(|_| LuminaError::Codec("payload length overflow".into()))?;
        call_vpx!(vpx_codec_decode(
            &mut self.ctx,
            payload.as_ptr(),
            data_len,
            pts,
            0, // libvpx's deprecated deadline does not carry frame identity.
        ))?;

        let mut iter: vpx_codec_iter_t = ptr::null();
        let image_ptr = unsafe { vpx_codec_get_frame(&mut self.ctx, &mut iter) };
        if image_ptr.is_null() {
            return Ok(None);
        }

        let image = unsafe { &*image_ptr };
        let timestamp_us = timestamp_from_tag(image.user_priv)?;
        let width = image.d_w;
        let height = image.d_h;
        let (strides, lengths, needed) = image_layout(image)?;
        rgba_buffer.resize(needed, 0);
        i420_to_rgba(image, strides, lengths, rgba_buffer)?;

        Ok(Some(super::DecodedFrame {
            width,
            height,
            timestamp_us,
            rgba: std::mem::take(rgba_buffer),
        }))
    }
}

impl Drop for VpxDecoder {
    fn drop(&mut self) {
        unsafe {
            let _ = vpx_codec_destroy(&mut self.ctx);
        }
    }
}

fn timestamp_tag(timestamp_us: u64) -> Result<*mut std::ffi::c_void> {
    let tag = usize::try_from(timestamp_us)
        .ok()
        .and_then(|pts| pts.checked_add(1))
        .ok_or_else(|| LuminaError::Codec("timestamp exceeds libvpx identity range".into()))?;
    // Opaque label only: libvpx copies user_priv to the matching output image.
    // Neither endpoint dereferences this address. Checked conversion avoids
    // truncation on32-bit targets; +1 reserves null while preserving PTS0.
    Ok(std::ptr::without_provenance_mut(tag))
}

fn timestamp_from_tag(tag: *mut std::ffi::c_void) -> Result<u64> {
    tag.addr()
        .checked_sub(1)
        .and_then(|pts| u64::try_from(pts).ok())
        .ok_or_else(|| LuminaError::Codec("libvpx picture has no output timestamp".into()))
}

fn image_layout(image: &vpx_image_t) -> Result<([usize; 3], [usize; 3], usize)> {
    if image.fmt != vpx_img_fmt::VPX_IMG_FMT_I420 {
        return Err(LuminaError::Codec(format!(
            "unsupported vpx pixel format {:?}",
            image.fmt
        )));
    }

    let width =
        usize::try_from(image.d_w).map_err(|_| LuminaError::Codec("width overflow".into()))?;
    let height =
        usize::try_from(image.d_h).map_err(|_| LuminaError::Codec("height overflow".into()))?;
    let rgba_stride = image
        .d_w
        .checked_mul(4)
        .ok_or_else(|| LuminaError::Codec("RGBA stride overflow".into()))?;
    let needed = FrameLayout::rgba(image.d_w, image.d_h, rgba_stride, usize::MAX)?.total_bytes();
    let mut strides = [0; 3];
    let mut lengths = [0; 3];
    for (index, (row_width, rows)) in [
        (width, height),
        (width.div_ceil(2), height.div_ceil(2)),
        (width.div_ceil(2), height.div_ceil(2)),
    ]
    .into_iter()
    .enumerate()
    {
        let stride = usize::try_from(image.stride[index])
            .map_err(|_| LuminaError::Codec("decoded plane stride is negative".into()))?;
        let length = rows
            .checked_sub(1)
            .and_then(|rows| rows.checked_mul(stride))
            .and_then(|offset| offset.checked_add(row_width))
            .filter(|length| *length <= lumina_core::frame_layout::MAX_FRAME_BYTES)
            .ok_or_else(|| LuminaError::Codec("decoded plane size is invalid".into()))?;
        if stride < row_width || image.planes[index].is_null() {
            return Err(LuminaError::Codec(
                "decoded plane pointer or stride is invalid".into(),
            ));
        }
        strides[index] = stride;
        lengths[index] = length;
    }
    Ok((strides, lengths, needed))
}

fn i420_to_rgba(
    image: &vpx_image_t,
    strides: [usize; 3],
    lengths: [usize; 3],
    rgba: &mut [u8],
) -> Result<()> {
    let matrix = match image.cs {
        vpx_color_space::VPX_CS_BT_709 => Matrix::Bt709,
        // VP8 has a fixed BT.601 coding matrix; its metadata is UNKNOWN.
        vpx_color_space::VPX_CS_UNKNOWN
        | vpx_color_space::VPX_CS_BT_601
        | vpx_color_space::VPX_CS_SMPTE_170 => Matrix::Bt601,
        _ => return Err(LuminaError::Codec("unsupported VPx color matrix".into())),
    };
    let range = match image.range {
        vpx_color_range::VPX_CR_STUDIO_RANGE => Range::Limited,
        vpx_color_range::VPX_CR_FULL_RANGE => Range::Full,
    };
    // SAFETY: libvpx owns each I420 plane until the next decoder operation.
    // image_layout checked non-null pointers and bounded minimal lengths before
    // allocation or slicing. Only visible row bytes are included on the last row.
    let [y_plane, u_plane, v_plane] = std::array::from_fn(|index| unsafe {
        std::slice::from_raw_parts(image.planes[index], lengths[index])
    });

    convert_i420(
        [
            Plane {
                bytes: y_plane,
                stride: strides[0],
            },
            Plane {
                bytes: u_plane,
                stride: strides[1],
            },
            Plane {
                bytes: v_plane,
                stride: strides[2],
            },
        ],
        image.d_w,
        image.d_h,
        matrix,
        range,
        rgba,
    )
}

macro_rules! call_vpx {
    ($x:expr_2021) => {{
        let result = unsafe { $x };
        let code = unsafe { std::mem::transmute::<vpx_sys::vpx_codec_err_t, i32>(result) };
        if code != 0 {
            Err(LuminaError::Codec(format!("libvpx call failed ({code})")))
        } else {
            Ok(())
        }
    }};
}

macro_rules! call_vpx_ptr {
    ($x:expr_2021) => {{
        let result = unsafe { $x };
        if result.is_null() {
            Err(LuminaError::Codec("libvpx returned null".into()))
        } else {
            Ok(result)
        }
    }};
}

use call_vpx;
use call_vpx_ptr;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn opaque_timestamp_tags_preserve_zero_and_reject_unrepresentable_values() {
        for pts in [0, 1, usize::MAX as u64 - 1] {
            assert_eq!(
                timestamp_from_tag(timestamp_tag(pts).unwrap()).unwrap(),
                pts
            );
        }
        assert!(timestamp_from_tag(std::ptr::null_mut()).is_err());
        assert!(timestamp_tag(usize::MAX as u64).is_err());
        assert!(timestamp_tag(u64::MAX).is_err());
    }

    #[test]
    fn actual_vp8_output_contains_the_original_opaque_timestamp_tag() {
        use lumina_capture::{CapturedFrame, PixelFormat};
        use lumina_encode::vpx::VpxEncoder;
        use lumina_encode::{MotionMetrics, VideoEncoderConfig};
        let frame = CapturedFrame::from_cpu_pixels(
            64,
            64,
            256,
            1,
            vec![128; 64 * 64 * 4],
            PixelFormat::Rgba,
        );
        let mut encoder = VpxEncoder::new(VideoEncoderConfig {
            codec: VideoCodec::Vp8,
            encode_width: 64,
            encode_height: 64,
            ..VideoEncoderConfig::default()
        })
        .unwrap();
        let packet = encoder
            .encode(&frame, true, &MotionMetrics::default())
            .unwrap()
            .into_iter()
            .next()
            .unwrap();
        let mut decoder = VpxDecoder::new(VideoCodec::Vp8).unwrap();
        let mut rgba = Vec::new();
        for pts in [0, 17, usize::MAX as u64 - 1] {
            let picture = decoder
                .decode(&packet.data, pts, &mut rgba)
                .unwrap()
                .unwrap();
            assert_eq!(picture.timestamp_us, pts);
            assert_eq!(
                (picture.width, picture.height, picture.rgba.len()),
                (64, 64, 64 * 64 * 4)
            );
        }
    }

    fn image(width: u32, height: u32) -> vpx_image_t {
        let mut image: vpx_image_t = unsafe { MaybeUninit::zeroed().assume_init() };
        image.fmt = vpx_img_fmt::VPX_IMG_FMT_I420;
        image.d_w = width;
        image.d_h = height;
        image
    }

    #[test]
    fn native_plane_layout_borrows_only_last_visible_bytes_with_distinct_strides() {
        let mut image = image(3, 3);
        let mut y = [16; 11];
        let mut u = [128; 5];
        let mut v = [128; 6];
        image.planes[..3].copy_from_slice(&[y.as_mut_ptr(), u.as_mut_ptr(), v.as_mut_ptr()]);
        image.stride[..3].copy_from_slice(&[4, 3, 4]);
        assert_eq!(image_layout(&image).unwrap(), ([4, 3, 4], [11, 5, 6], 36));
    }

    #[test]
    fn malformed_native_geometry_and_null_planes_are_rejected_before_slicing() {
        for (width, height) in [(0, 2), (2, 0), (u32::MAX, 2), (8192, 8192), (2, 2)] {
            let image = image(width, height);
            assert!(image_layout(&image).is_err());
        }
        let mut image = image(2, 2);
        let mut pixels = [128; 16];
        image.planes[..3].fill(pixels.as_mut_ptr());
        image.stride[..3].copy_from_slice(&[2, -1, 1]);
        assert!(image_layout(&image).is_err());
    }
}
