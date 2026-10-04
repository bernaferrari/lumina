use lumina_core::capabilities::VideoCodec;
use lumina_core::error::{LuminaError, Result};

#[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
use crate::RetainedPixelBuffer;
use crate::{DecodedFrame, DecodedPixelBuffer};

#[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
mod ffi {
    use std::os::raw::c_int;

    extern "C" {
        pub fn vt_decode_codec_available(codec: i32) -> c_int;
        pub fn vt_decode_create(codec: i32, width: i32, height: i32) -> *mut std::ffi::c_void;
        pub fn vt_decode_destroy(session: *mut std::ffi::c_void);
        pub fn vt_decode_reference_epoch(session: *mut std::ffi::c_void) -> u64;
        pub fn vt_decode_ensure_dimensions(
            session: *mut std::ffi::c_void,
            width: i32,
            height: i32,
        ) -> c_int;
        pub fn vt_decode_frame(
            session: *mut std::ffi::c_void,
            data: *const u8,
            data_len: usize,
            pts_us: i64,
            keyframe: c_int,
            out_rgba: *mut *mut u8,
            out_len: *mut usize,
            out_width: *mut i32,
            out_height: *mut i32,
            out_pts_us: *mut i64,
        ) -> c_int;
        pub fn vt_decode_free_buffer(data: *mut u8);
        pub fn vt_decode_frame_zero_copy(
            session: *mut std::ffi::c_void,
            data: *const u8,
            data_len: usize,
            pts_us: i64,
            keyframe: c_int,
            out_pixel_buffer: *mut *mut std::ffi::c_void,
            out_width: *mut i32,
            out_height: *mut i32,
            out_pts_us: *mut i64,
        ) -> c_int;
        pub fn vt_decode_release_pixel_buffer(pixel_buffer: *mut std::ffi::c_void);
        pub fn vt_copy_pixel_buffer_rgba(
            pixel_buffer: *mut std::ffi::c_void,
            out_rgba: *mut *mut u8,
            out_len: *mut usize,
            out_width: *mut i32,
            out_height: *mut i32,
        ) -> c_int;
    }
}

#[allow(dead_code)]
pub struct VideoToolboxDecoder {
    #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
    handle: *mut std::ffi::c_void,
    codec: VideoCodec,
    width: u32,
    height: u32,
    rgba_scratch: Vec<u8>,
    #[cfg(not(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios"))))]
    _unused: (),
}

impl VideoToolboxDecoder {
    pub fn available(codec: VideoCodec) -> bool {
        #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
        {
            let codec_id = codec_id_for(codec);
            if codec_id == 0 {
                return false;
            }
            unsafe { ffi::vt_decode_codec_available(codec_id) != 0 }
        }
        #[cfg(not(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios"))))]
        {
            let _ = codec;
            false
        }
    }

    /// Creates a decoder handle. Pass `width`/`height` of 0 to defer VT session creation until
    /// the first frame dimensions are known.
    pub fn new(codec: VideoCodec, width: u32, height: u32) -> Result<Self> {
        if !Self::available(codec) {
            return Err(LuminaError::Codec(format!(
                "VideoToolbox decode unavailable for {codec:?}"
            )));
        }

        #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
        {
            let codec_id = codec_id_for(codec);
            let init_width = i32::try_from(width).unwrap_or(0);
            let init_height = i32::try_from(height).unwrap_or(0);
            let handle = unsafe { ffi::vt_decode_create(codec_id, init_width, init_height) };
            if handle.is_null() {
                return Err(LuminaError::Codec(
                    "VideoToolbox decode session init failed".into(),
                ));
            }
            if width > 0 && height > 0 {
                tracing::info!("VideoToolbox {codec:?} hardware decoder active ({width}x{height})");
            } else {
                tracing::info!("VideoToolbox {codec:?} hardware decoder pending stream dimensions");
            }
            Ok(Self {
                handle,
                codec,
                width,
                height,
                rgba_scratch: Vec::new(),
            })
        }

        #[cfg(not(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios"))))]
        {
            let _ = (width, height);
            Err(LuminaError::Codec(
                "VideoToolbox decode only available on Apple platforms".into(),
            ))
        }
    }

    pub(crate) fn reference_epoch(&self) -> Option<u64> {
        #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
        {
            // The serialized caller owns this handle; native callbacks take the same lock.
            let epoch = unsafe { ffi::vt_decode_reference_epoch(self.handle) };
            (epoch != u64::MAX).then_some(epoch)
        }
        #[cfg(not(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios"))))]
        None
    }

    pub fn ensure_dimensions(&mut self, width: u32, height: u32) -> Result<()> {
        if width == 0 || height == 0 {
            return Ok(());
        }
        if self.width == width && self.height == height {
            return Ok(());
        }
        #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
        {
            let w = i32::try_from(width).unwrap_or(i32::MAX);
            let h = i32::try_from(height).unwrap_or(i32::MAX);
            let ok = unsafe { ffi::vt_decode_ensure_dimensions(self.handle, w, h) };
            if ok == 0 {
                return Err(LuminaError::Codec(
                    "VideoToolbox decode session resize failed".into(),
                ));
            }
            if self.width == 0 || self.height == 0 {
                tracing::info!(
                    "VideoToolbox {:?} hardware decoder active ({width}x{height})",
                    self.codec
                );
            }
            self.width = width;
            self.height = height;
            self.rgba_scratch.clear();
        }
        Ok(())
    }

    pub fn decode(
        &mut self,
        payload: &[u8],
        timestamp_us: u64,
        keyframe: bool,
    ) -> Result<Option<DecodedFrame>> {
        #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
        {
            let mut out_rgba: *mut u8 = std::ptr::null_mut();
            let mut out_len: usize = 0;
            let mut out_width: i32 = 0;
            let mut out_height: i32 = 0;
            let mut out_pts_us: i64 = 0;
            let pts = i64::try_from(timestamp_us).map_err(|_| {
                LuminaError::Codec("input timestamp exceeds decoder metadata range".into())
            })?;
            let keyframe_flag = i32::from(keyframe);

            let ok = unsafe {
                ffi::vt_decode_frame(
                    self.handle,
                    payload.as_ptr(),
                    payload.len(),
                    pts,
                    keyframe_flag,
                    &mut out_rgba,
                    &mut out_len,
                    &mut out_width,
                    &mut out_height,
                    &mut out_pts_us,
                )
            };
            if ok < 0 {
                return Err(LuminaError::Codec(
                    "VideoToolbox decode submission failed".into(),
                ));
            }
            if ok == 0 || out_rgba.is_null() || out_len == 0 {
                return Ok(None);
            }

            if self.rgba_scratch.len() != out_len {
                self.rgba_scratch.resize(out_len, 0);
            }
            unsafe {
                std::ptr::copy_nonoverlapping(out_rgba, self.rgba_scratch.as_mut_ptr(), out_len);
                ffi::vt_decode_free_buffer(out_rgba);
            }

            let width = u32::try_from(out_width).unwrap_or(self.width);
            let height = u32::try_from(out_height).unwrap_or(self.height);
            let timestamp_us = crate::video::decoder_output_timestamp(Some(out_pts_us))?;

            Ok(Some(DecodedFrame {
                width,
                height,
                timestamp_us,
                rgba: std::mem::take(&mut self.rgba_scratch),
            }))
        }

        #[cfg(not(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios"))))]
        {
            let _ = (payload, timestamp_us, keyframe);
            Ok(None)
        }
    }

    /// Hardware zero-copy decode: submits one access unit and returns a retained
    /// `CVPixelBuffer` when VT produced a frame. The AU is consumed; do not also
    /// call [`Self::decode`] for the same payload.
    pub fn decode_zero_copy(
        &mut self,
        payload: &[u8],
        timestamp_us: u64,
        keyframe: bool,
    ) -> Result<Option<DecodedPixelBuffer>> {
        #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
        {
            let mut out_pixel_buffer: *mut std::ffi::c_void = std::ptr::null_mut();
            let mut out_width: i32 = 0;
            let mut out_height: i32 = 0;
            let mut out_pts_us: i64 = 0;
            let pts = i64::try_from(timestamp_us).map_err(|_| {
                LuminaError::Codec("input timestamp exceeds decoder metadata range".into())
            })?;
            let keyframe_flag = i32::from(keyframe);

            let ok = unsafe {
                ffi::vt_decode_frame_zero_copy(
                    self.handle,
                    payload.as_ptr(),
                    payload.len(),
                    pts,
                    keyframe_flag,
                    &mut out_pixel_buffer,
                    &mut out_width,
                    &mut out_height,
                    &mut out_pts_us,
                )
            };
            if ok < 0 {
                return Err(LuminaError::Codec(
                    "VideoToolbox zero-copy decode submission failed".into(),
                ));
            }
            if ok == 0 || out_pixel_buffer.is_null() {
                return Ok(None);
            }

            let width = u32::try_from(out_width).unwrap_or(self.width);
            let height = u32::try_from(out_height).unwrap_or(self.height);
            let retained = RetainedPixelBuffer::new(out_pixel_buffer);
            let Ok(timestamp_us) = crate::video::decoder_output_timestamp(Some(out_pts_us)) else {
                // AU consumed, identity unknown. Drop its owned buffer without
                // provoking a second submission through the hardware fallback.
                return Ok(None);
            };

            Ok(Some(DecodedPixelBuffer::new(
                width,
                height,
                timestamp_us,
                retained,
            )))
        }

        #[cfg(not(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios"))))]
        {
            let _ = (payload, timestamp_us, keyframe);
            Ok(None)
        }
    }
}

impl Drop for VideoToolboxDecoder {
    fn drop(&mut self) {
        #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
        if !self.handle.is_null() {
            unsafe { ffi::vt_decode_destroy(self.handle) };
        }
    }
}

#[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
fn codec_id_for(codec: VideoCodec) -> i32 {
    match codec {
        VideoCodec::Av1 => 1,
        VideoCodec::Vp9 => 2,
        VideoCodec::H264 => 3,
        VideoCodec::H265 => 4,
        _ => 0,
    }
}

#[cfg(not(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios"))))]
#[allow(dead_code)]
fn codec_id_for(_codec: VideoCodec) -> i32 {
    0
}

/// Releases a retained `CVImageBufferRef` produced by [`VideoToolboxDecoder::decode_zero_copy`].
/// No-op for a null pointer. Only the macOS VideoToolbox path ever retains a buffer.
#[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
pub(crate) fn release_pixel_buffer(ptr: *mut std::ffi::c_void) {
    if !ptr.is_null() {
        // SAFETY: `ptr` is a CVImageBufferRef retained by `vt_decode_frame_zero_copy`.
        unsafe { ffi::vt_decode_release_pixel_buffer(ptr) };
    }
}

/// CPU readback of a retained `CVPixelBuffer` to a tight RGBA8888 plane.
#[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
pub(crate) fn copy_pixel_buffer_rgba(ptr: *mut std::ffi::c_void) -> Option<(u32, u32, Vec<u8>)> {
    if ptr.is_null() {
        return None;
    }
    let mut out_rgba = std::ptr::null_mut();
    let mut out_len = 0usize;
    let mut out_width = 0i32;
    let mut out_height = 0i32;
    let ok = unsafe {
        ffi::vt_copy_pixel_buffer_rgba(
            ptr,
            &mut out_rgba,
            &mut out_len,
            &mut out_width,
            &mut out_height,
        )
    };
    if ok == 0 || out_rgba.is_null() || out_len == 0 {
        return None;
    }
    let mut rgba = vec![0u8; out_len];
    unsafe {
        std::ptr::copy_nonoverlapping(out_rgba, rgba.as_mut_ptr(), out_len);
        ffi::vt_decode_free_buffer(out_rgba);
    }
    Some((
        u32::try_from(out_width).unwrap_or(0),
        u32::try_from(out_height).unwrap_or(0),
        rgba,
    ))
}
