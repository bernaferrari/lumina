use std::mem::MaybeUninit;
use std::ptr;

use lumina_core::capabilities::VideoCodec;
use lumina_core::error::{LuminaError, Result};
use vpx_sys::*;

use crate::video::yuv420_to_rgba_into;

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
        let pts = i64::try_from(timestamp_us).unwrap_or(i64::MAX);
        let data_len = u32::try_from(payload.len())
            .map_err(|_| LuminaError::Codec("payload length overflow".into()))?;
        call_vpx!(vpx_codec_decode(
            &mut self.ctx,
            payload.as_ptr(),
            data_len,
            ptr::null_mut(),
            pts,
        ))?;

        let mut iter: vpx_codec_iter_t = ptr::null();
        let image_ptr = unsafe { vpx_codec_get_frame(&mut self.ctx, &mut iter) };
        if image_ptr.is_null() {
            return Ok(None);
        }

        let image = unsafe { &*image_ptr };
        let width = u32::try_from(image.d_w).map_err(|_| LuminaError::Codec("width overflow".into()))?;
        let height =
            u32::try_from(image.d_h).map_err(|_| LuminaError::Codec("height overflow".into()))?;

        let needed = usize::try_from(u64::from(width) * u64::from(height) * 4)
            .map_err(|_| LuminaError::Codec("rgba buffer overflow".into()))?;
        rgba_buffer.resize(needed, 0);
        i420_to_rgba(image, rgba_buffer)?;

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

fn i420_to_rgba(image: &vpx_image_t, rgba: &mut [u8]) -> Result<()> {
    if image.fmt != vpx_img_fmt::VPX_IMG_FMT_I420 {
        return Err(LuminaError::Codec(format!(
            "unsupported vpx pixel format {:?}",
            image.fmt
        )));
    }

    let width = usize::try_from(image.d_w).map_err(|_| LuminaError::Codec("width overflow".into()))?;
    let height =
        usize::try_from(image.d_h).map_err(|_| LuminaError::Codec("height overflow".into()))?;
    let y_stride = usize::try_from(image.stride[0])
        .map_err(|_| LuminaError::Codec("y stride overflow".into()))?;
    let u_stride = usize::try_from(image.stride[1])
        .map_err(|_| LuminaError::Codec("u stride overflow".into()))?;
    let v_stride = usize::try_from(image.stride[2])
        .map_err(|_| LuminaError::Codec("v stride overflow".into()))?;

    let y_plane = unsafe { std::slice::from_raw_parts(image.planes[0], y_stride.saturating_mul(height)) };
    let u_plane =
        unsafe { std::slice::from_raw_parts(image.planes[1], u_stride.saturating_mul(height / 2)) };
    let v_plane =
        unsafe { std::slice::from_raw_parts(image.planes[2], v_stride.saturating_mul(height / 2)) };

    yuv420_to_rgba_into(
        y_plane,
        u_plane,
        v_plane,
        y_stride,
        u_stride,
        u32::try_from(width).unwrap_or(u32::MAX),
        u32::try_from(height).unwrap_or(u32::MAX),
        rgba,
    )
}

macro_rules! call_vpx {
    ($x:expr) => {{
        let result = unsafe { $x };
        let code =
            unsafe { std::mem::transmute::<vpx_sys::vpx_codec_err_t, i32>(result) };
        if code != 0 {
            Err(LuminaError::Codec(format!("libvpx call failed ({code})")))
        } else {
            Ok(())
        }
    }};
}

macro_rules! call_vpx_ptr {
    ($x:expr) => {{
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