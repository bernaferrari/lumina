//! macOS VideoToolbox hardware encoder (feature `videotoolbox`).
//!
//! One backend for AV1 (macOS 14+), H.264, and HEVC: a `VTCompressionSession`
//! is codec-specific, but the encode pipeline is identical — only the
//! `codecType` constant passed to `VTCompressionSessionCreate` changes. That
//! constant is selected from `VideoEncoderConfig::codec`.
//!
//! Only AV1 keeps a software fallback (rav1e): H.264/HEVC software encode is
//! too slow for interactive remote desktop, so a missing HW session is a hard
//! error for those codecs rather than a silent quality cliff.

use lumina_capture::{CapturedFrame, PixelFormat};
use lumina_core::capabilities::VideoCodec;
use lumina_core::error::{LuminaError, Result};
use lumina_core::frame_layout::FrameLayout;

use crate::fast_av1::tune_from_metrics;
use crate::motion::MotionMetrics;
use crate::video::{EncodedVideoFrame, VideoEncoder, VideoEncoderConfig};

mod ffi {
    use std::os::raw::c_int;

    unsafe extern "C" {
        pub fn vt_encoder_available(codec_type: i32) -> c_int;
        pub fn vt_encoder_create(
            width: i32,
            height: i32,
            fps: i32,
            bitrate_kbps: i32,
            codec_type: i32,
        ) -> *mut std::ffi::c_void;
        pub fn vt_encoder_destroy(encoder: *mut std::ffi::c_void);
        pub fn vt_encoder_encode(
            encoder: *mut std::ffi::c_void,
            pixels: *const u8,
            width: i32,
            height: i32,
            stride: i32,
            format: c_int,
            pts_us: i64,
            force_keyframe: c_int,
            out_data: *mut *mut u8,
            out_len: *mut usize,
            is_keyframe: *mut c_int,
        ) -> c_int;
        pub fn vt_encoder_encode_pixel_buffer(
            encoder: *mut std::ffi::c_void,
            pixel_buffer: *mut std::ffi::c_void,
            width: i32,
            height: i32,
            pts_us: i64,
            force_keyframe: c_int,
            out_data: *mut *mut u8,
            out_len: *mut usize,
            is_keyframe: *mut c_int,
        ) -> c_int;
        pub fn vt_encoder_free_buffer(data: *mut u8);
    }
}

/// VideoToolbox codec-type FourCCs, mirroring CoreMedia's `CMVideoCodecType`
/// constants (see `native/vt_bridge.h`). All values fit in a positive `i32`.
const VT_CODEC_AV1: i32 = 0x61763031; // 'av01'
const VT_CODEC_H264: i32 = 0x61766331; // 'avc1'
const VT_CODEC_HEVC: i32 = 0x68766331; // 'hvc1'

/// Maps a negotiated codec to its VideoToolbox codec-type constant, or `None`
/// for codecs VideoToolbox cannot encode (VP8/VP9).
fn vt_codec_type(codec: VideoCodec) -> Option<i32> {
    match codec {
        VideoCodec::Av1 => Some(VT_CODEC_AV1),
        VideoCodec::H264 => Some(VT_CODEC_H264),
        VideoCodec::H265 => Some(VT_CODEC_HEVC),
        VideoCodec::Vp8 | VideoCodec::Vp9 => None,
    }
}

pub struct VideoToolboxEncoder {
    /// Non-null when a live `VTCompressionSession` is active; null once the HW
    /// session could not be created (AV1 then degrades to `fallback`).
    handle: *mut std::ffi::c_void,
    codec: VideoCodec,
    config: VideoEncoderConfig,
    /// rav1e fallback, built only for AV1 (the sole software codec rav1e
    /// speaks). `None` for H.264/HEVC, which have no acceptable SW path.
    fallback: Option<VideoEncoder>,
}

impl VideoToolboxEncoder {
    pub fn new(config: VideoEncoderConfig) -> Result<Self> {
        let codec = config.codec;
        // rav1e is AV1-only; never waste a context on a codec it can't encode.
        let fallback = (codec == VideoCodec::Av1).then(|| VideoEncoder::new(config.clone()));

        let Some(codec_type) = vt_codec_type(codec) else {
            return Err(LuminaError::Codec(format!(
                "VideoToolbox cannot encode {codec:?}"
            )));
        };

        if unsafe { ffi::vt_encoder_available(codec_type) } != 0 {
            let fps = i32::try_from(config.max_fps.max(1)).unwrap_or(60);
            let bitrate = i32::try_from(config.target_bitrate_kbps.max(800)).unwrap_or(12_000);
            let width = i32::try_from(config.encode_width.max(2)).unwrap_or(1920);
            let height = i32::try_from(config.encode_height.max(2)).unwrap_or(1080);
            let handle = unsafe { ffi::vt_encoder_create(width, height, fps, bitrate, codec_type) };
            if !handle.is_null() {
                tracing::info!("VideoToolbox {codec:?} hardware encoder active");
                return Ok(Self {
                    handle,
                    codec,
                    config,
                    fallback,
                });
            }
            // HW available per the OS check but session creation failed.
            if fallback.is_some() {
                tracing::warn!("VideoToolbox {codec:?} init failed; using rav1e fallback");
            } else {
                return Err(LuminaError::Codec(format!(
                    "VideoToolbox {codec:?} init failed and no software fallback exists"
                )));
            }
        } else if fallback.is_some() {
            tracing::warn!(
                "VideoToolbox {codec:?} unavailable on this macOS; using rav1e fallback"
            );
        } else {
            return Err(LuminaError::Codec(format!(
                "VideoToolbox {codec:?} unavailable on this macOS and no software fallback exists"
            )));
        }

        Ok(Self {
            handle: std::ptr::null_mut(),
            codec,
            config,
            fallback,
        })
    }

    /// True only when this instance owns a live VideoToolbox compression
    /// session. AV1 may open successfully with its rav1e fallback, so callers
    /// must use this signal instead of treating construction as proof of
    /// hardware acceleration.
    pub fn hardware_active(&self) -> bool {
        !self.handle.is_null()
    }

    pub fn encode(
        &mut self,
        frame: &CapturedFrame,
        force_keyframe: bool,
        motion: &MotionMetrics,
    ) -> Result<Vec<EncodedVideoFrame>> {
        if !self.handle.is_null() {
            return self.encode_vt(frame, force_keyframe, motion);
        }
        match &mut self.fallback {
            Some(encoder) => encoder.encode(frame, force_keyframe, motion),
            None => Err(LuminaError::Codec(format!(
                "VideoToolbox {:?} session unavailable and no software fallback exists",
                self.codec
            ))),
        }
    }

    pub fn drain_packets(&mut self) -> Result<Vec<EncodedVideoFrame>> {
        match &mut self.fallback {
            Some(encoder) => encoder.drain_packets(),
            None => Ok(Vec::new()),
        }
    }

    fn encode_vt(
        &mut self,
        frame: &CapturedFrame,
        force_keyframe: bool,
        motion: &MotionMetrics,
    ) -> Result<Vec<EncodedVideoFrame>> {
        if frame.width == 0 || frame.height == 0 {
            return Err(LuminaError::Codec(
                "VideoToolbox frame has zero dimensions".into(),
            ));
        }
        let tuning = tune_from_metrics(
            self.config.target_bitrate_kbps,
            self.config.speed_preset,
            motion,
            std::thread::available_parallelism()
                .map(std::num::NonZeroUsize::get)
                .unwrap_or(4),
        );
        let _ = tuning;
        let width =
            i32::try_from(frame.width).map_err(|_| LuminaError::Codec("width overflow".into()))?;
        let height = i32::try_from(frame.height)
            .map_err(|_| LuminaError::Codec("height overflow".into()))?;
        let stride = i32::try_from(frame.stride)
            .map_err(|_| LuminaError::Codec("stride overflow".into()))?;
        let pts = i64::try_from(frame.timestamp_us).map_err(|_| {
            LuminaError::Codec("capture timestamp exceeds VideoToolbox range".into())
        })?;

        let mut out_ptr: *mut u8 = std::ptr::null_mut();
        let mut out_len: usize = 0;
        let mut is_keyframe: i32 = 0;
        #[cfg(feature = "sck")]
        let retained = frame.pixel_buffer_ptr();
        #[cfg(not(feature = "sck"))]
        let retained: Option<*mut std::ffi::c_void> = None;
        let ok = if let Some(pixel_buffer) = retained {
            unsafe {
                ffi::vt_encoder_encode_pixel_buffer(
                    self.handle,
                    pixel_buffer,
                    width,
                    height,
                    pts,
                    i32::from(force_keyframe),
                    &mut out_ptr,
                    &mut out_len,
                    &mut is_keyframe,
                )
            }
        } else {
            let format = match frame.format {
                PixelFormat::Bgra => 0,
                PixelFormat::Rgba => 1,
                PixelFormat::Nv12 => {
                    return Err(LuminaError::Codec(
                        "CPU NV12 cannot be encoded as packed VideoToolbox input".into(),
                    ));
                }
            };
            FrameLayout::rgba(frame.width, frame.height, frame.stride, frame.data.len())?;
            unsafe {
                ffi::vt_encoder_encode(
                    self.handle,
                    frame.data.as_ptr(),
                    width,
                    height,
                    stride,
                    format,
                    pts,
                    i32::from(force_keyframe),
                    &mut out_ptr,
                    &mut out_len,
                    &mut is_keyframe,
                )
            }
        };
        if ok == 0 || out_ptr.is_null() || out_len == 0 {
            if !out_ptr.is_null() {
                unsafe { ffi::vt_encoder_free_buffer(out_ptr) };
            }
            // HW encode produced nothing. AV1 can still use rav1e; H.264/HEVC
            // have no SW fallback and must surface the failure.
            return match &mut self.fallback {
                Some(encoder) => encoder.encode(frame, force_keyframe, motion),
                None => Err(LuminaError::Codec(format!(
                    "VideoToolbox {:?} encode produced no output",
                    self.codec
                ))),
            };
        }

        let data = unsafe { std::slice::from_raw_parts(out_ptr, out_len) }.to_vec();
        unsafe { ffi::vt_encoder_free_buffer(out_ptr) };

        Ok(vec![EncodedVideoFrame {
            data,
            is_keyframe: is_keyframe != 0,
            timestamp_us: frame.timestamp_us,
            width: frame.width & !1,
            height: frame.height & !1,
            codec: self.codec,
        }])
    }
}

impl Drop for VideoToolboxEncoder {
    fn drop(&mut self) {
        if !self.handle.is_null() {
            unsafe { ffi::vt_encoder_destroy(self.handle) };
        }
    }
}

pub fn unsupported_on_this_platform() -> LuminaError {
    LuminaError::Codec("VideoToolbox encoder is only available on macOS".into())
}
