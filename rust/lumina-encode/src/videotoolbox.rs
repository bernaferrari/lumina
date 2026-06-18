//! macOS VideoToolbox AV1 hardware encoder (feature `videotoolbox`, macOS 14+).

use lumina_capture::CapturedFrame;
use lumina_core::capabilities::VideoCodec;
use lumina_core::error::{LuminaError, Result};

use crate::fast_av1::tune_from_metrics;
use crate::motion::MotionMetrics;
use crate::video::{EncodedVideoFrame, VideoEncoder, VideoEncoderConfig};

#[cfg(all(feature = "videotoolbox", target_os = "macos"))]
mod ffi {
    use std::os::raw::c_int;

    extern "C" {
        pub fn vt_av1_available() -> c_int;
        pub fn vt_av1_encoder_create(
            width: i32,
            height: i32,
            fps: i32,
            bitrate_kbps: i32,
        ) -> *mut std::ffi::c_void;
        pub fn vt_av1_encoder_destroy(encoder: *mut std::ffi::c_void);
        pub fn vt_av1_encoder_encode(
            encoder: *mut std::ffi::c_void,
            bgra: *const u8,
            width: i32,
            height: i32,
            stride: i32,
            pts_us: i64,
            force_keyframe: c_int,
            out_data: *mut *mut u8,
            out_len: *mut usize,
            is_keyframe: *mut c_int,
        ) -> c_int;
        pub fn vt_av1_encoder_encode_pixel_buffer(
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
        pub fn vt_av1_free_buffer(data: *mut u8);
    }
}

pub struct VideoToolboxEncoder {
    #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
    handle: *mut std::ffi::c_void,
    config: VideoEncoderConfig,
    fallback: VideoEncoder,
    frame_count: u64,
    #[cfg(not(all(feature = "videotoolbox", target_os = "macos")))]
    _unused: (),
}

impl VideoToolboxEncoder {
    pub fn new(config: VideoEncoderConfig) -> Result<Self> {
        let fallback = VideoEncoder::new(config.clone());
        #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
        {
            if unsafe { ffi::vt_av1_available() } != 0 {
                let fps = i32::try_from(config.max_fps.max(1)).unwrap_or(60);
                let bitrate = i32::try_from(config.target_bitrate_kbps.max(800)).unwrap_or(12_000);
                let width =
                    i32::try_from(config.encode_width.max(2)).unwrap_or(1920);
                let height =
                    i32::try_from(config.encode_height.max(2)).unwrap_or(1080);
                let handle = unsafe { ffi::vt_av1_encoder_create(width, height, fps, bitrate) };
                if !handle.is_null() {
                    tracing::info!("VideoToolbox AV1 hardware encoder active");
                    return Ok(Self {
                        handle,
                        config,
                        fallback,
                        frame_count: 0,
                    });
                }
                tracing::warn!("VideoToolbox AV1 init failed; using rav1e fallback");
            }
        }
        Ok(Self {
            #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
            handle: std::ptr::null_mut(),
            config,
            fallback,
            frame_count: 0,
            #[cfg(not(all(feature = "videotoolbox", target_os = "macos")))]
            _unused: (),
        })
    }

    pub fn encode(
        &mut self,
        frame: &CapturedFrame,
        force_keyframe: bool,
        motion: &MotionMetrics,
    ) -> Result<Vec<EncodedVideoFrame>> {
        #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
        {
            if !self.handle.is_null() {
                return self.encode_vt(frame, force_keyframe, motion);
            }
        }
        self.fallback.encode(frame, force_keyframe, motion)
    }

    pub fn drain_packets(&mut self) -> Result<Vec<EncodedVideoFrame>> {
        self.fallback.drain_packets()
    }

    #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
    fn encode_vt(
        &mut self,
        frame: &CapturedFrame,
        force_keyframe: bool,
        motion: &MotionMetrics,
    ) -> Result<Vec<EncodedVideoFrame>> {
        let tuning = tune_from_metrics(
            self.config.target_bitrate_kbps,
            self.config.speed_preset,
            motion,
            std::thread::available_parallelism()
                .map(std::num::NonZeroUsize::get)
                .unwrap_or(4),
        );
        let _ = tuning;
        let width = i32::try_from(frame.width).map_err(|_| LuminaError::Codec("width overflow".into()))?;
        let height =
            i32::try_from(frame.height).map_err(|_| LuminaError::Codec("height overflow".into()))?;
        let stride =
            i32::try_from(frame.stride).map_err(|_| LuminaError::Codec("stride overflow".into()))?;
        let pts = i64::try_from(self.frame_count).unwrap_or(i64::MAX);
        self.frame_count = self.frame_count.saturating_add(1);

        let mut out_ptr: *mut u8 = std::ptr::null_mut();
        let mut out_len: usize = 0;
        let mut is_keyframe: i32 = 0;
        let ok = unsafe {
            #[cfg(all(feature = "sck", target_os = "macos"))]
            if let Some(pixel_buffer) = frame.pixel_buffer_ptr() {
                ffi::vt_av1_encoder_encode_pixel_buffer(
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
            } else {
                ffi::vt_av1_encoder_encode(
                    self.handle,
                    frame.data.as_ptr(),
                    width,
                    height,
                    stride,
                    pts,
                    i32::from(force_keyframe),
                    &mut out_ptr,
                    &mut out_len,
                    &mut is_keyframe,
                )
            }
            #[cfg(not(all(feature = "sck", target_os = "macos")))]
            {
                ffi::vt_av1_encoder_encode(
                    self.handle,
                    frame.data.as_ptr(),
                    width,
                    height,
                    stride,
                    pts,
                    i32::from(force_keyframe),
                    &mut out_ptr,
                    &mut out_len,
                    &mut is_keyframe,
                )
            }
        };
        if ok == 0 || out_ptr.is_null() || out_len == 0 {
            return self.fallback.encode(frame, force_keyframe, motion);
        }

        let data = unsafe { std::slice::from_raw_parts(out_ptr, out_len) }.to_vec();
        unsafe { ffi::vt_av1_free_buffer(out_ptr) };

        Ok(vec![EncodedVideoFrame {
            data,
            is_keyframe: is_keyframe != 0,
            timestamp_us: u64::try_from(pts).unwrap_or(0),
            width: frame.width,
            height: frame.height,
            codec: VideoCodec::Av1,
        }])
    }
}

impl Drop for VideoToolboxEncoder {
    fn drop(&mut self) {
        #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
        if !self.handle.is_null() {
            unsafe { ffi::vt_av1_encoder_destroy(self.handle) };
        }
    }
}

pub fn unsupported_on_this_platform() -> LuminaError {
    LuminaError::Codec("VideoToolbox encoder is only available on macOS".into())
}