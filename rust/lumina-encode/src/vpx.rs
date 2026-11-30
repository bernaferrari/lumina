//! libvpx VP8/VP9 encoder with motion-adaptive bitrate (√motion curve).

use std::mem::MaybeUninit;
use std::os::raw::{c_int, c_long, c_ulong};
use std::ptr;
use std::slice;

use lumina_capture::CapturedFrame;
use lumina_core::capabilities::VideoCodec;
use lumina_core::error::{LuminaError, Result};
use vpx_sys::vp8e_enc_control_id::*;
use vpx_sys::vpx_codec_cx_pkt_kind::VPX_CODEC_CX_FRAME_PKT;
use vpx_sys::*;

use crate::fast_av1::tune_from_metrics;
use crate::motion::MotionMetrics;
use crate::video::{EncodedVideoFrame, VideoEncoderConfig};
use crate::yuv::{ColorMatrix, Yuv420Frame, rgba_to_yuv420_with_matrix};

unsafe extern "C" {
    fn lumina_vpx_codec_enc_init(
        ctx: *mut vpx_codec_ctx_t,
        iface: *mut vpx_codec_iface_t,
        width: u32,
        height: u32,
        max_fps: c_int,
        target_bitrate_kbps: u32,
        threads: u32,
    ) -> vpx_codec_err_t;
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

pub struct VpxEncoder {
    config: VideoEncoderConfig,
    codec: VideoCodec,
    ctx: vpx_codec_ctx_t,
    width: u32,
    height: u32,
    initialized: bool,
    thread_count: usize,
    motion_bucket: Option<u8>,
    frame_count: u64,
}

impl VpxEncoder {
    pub fn new(config: VideoEncoderConfig) -> Result<Self> {
        config.color_matrix.require_supported()?;
        let codec = config.codec;
        if !matches!(codec, VideoCodec::Vp8 | VideoCodec::Vp9) {
            return Err(LuminaError::Codec(format!(
                "vpx encoder does not support {codec:?}"
            )));
        }
        let thread_count = std::thread::available_parallelism()
            .map(std::num::NonZeroUsize::get)
            .unwrap_or(4);
        let mut encoder = Self {
            config,
            codec,
            ctx: unsafe { MaybeUninit::zeroed().assume_init() },
            width: 0,
            height: 0,
            initialized: false,
            thread_count,
            motion_bucket: None,
            frame_count: 0,
        };
        encoder.init_context(640, 480, 4_000, 8)?;
        Ok(encoder)
    }

    pub fn encode(
        &mut self,
        frame: &CapturedFrame,
        force_keyframe: bool,
        motion: &MotionMetrics,
    ) -> Result<Vec<EncodedVideoFrame>> {
        if frame.width < 2 || frame.height < 2 {
            return Err(LuminaError::Codec(
                "vpx requires frames at least 2x2".into(),
            ));
        }
        let encode_width = even_dimension(frame.width);
        let encode_height = even_dimension(frame.height);
        let tuning = tune_from_metrics(
            self.config.target_bitrate_kbps,
            self.config.speed_preset,
            motion,
            self.thread_count,
        );
        let cpuused = vpx_cpuused(motion.motion_score);
        let bucket = motion_bucket(motion.motion_score);
        let needs_reinit = self.width != encode_width
            || self.height != encode_height
            || self.motion_bucket != Some(bucket);
        if needs_reinit {
            self.destroy_context();
            self.init_context(encode_width, encode_height, tuning.bitrate_kbps, cpuused)?;
            self.motion_bucket = Some(bucket);
        }

        let yuv = rgba_to_yuv420_with_matrix(frame, self.color_matrix())?;
        let i420 = pack_i420(&yuv)?;
        let flags = if force_keyframe {
            VPX_EFLAG_FORCE_KF as c_long
        } else {
            0
        };
        let pts = i64::try_from(self.frame_count).unwrap_or(i64::MAX);
        self.frame_count = self.frame_count.saturating_add(1);

        let image = MaybeUninit::zeroed();
        let mut image = unsafe { image.assume_init() };
        call_vpx_ptr!(vpx_img_wrap(
            &mut image,
            vpx_img_fmt::VPX_IMG_FMT_I420,
            self.width as _,
            self.height as _,
            1,
            i420.as_ptr() as _,
        ))?;
        image.cs = if self.color_matrix() == ColorMatrix::Bt709 {
            vpx_color_space::VPX_CS_BT_709
        } else {
            vpx_color_space::VPX_CS_BT_601
        };
        image.range = vpx_color_range::VPX_CR_STUDIO_RANGE;
        call_vpx!(vpx_codec_encode(
            &mut self.ctx,
            &image,
            pts,
            1,
            flags,
            VPX_DL_REALTIME as c_ulong,
        ))?;

        collect_packets(&mut self.ctx, frame.width, frame.height, self.codec)
    }

    pub fn drain_packets(&mut self) -> Result<Vec<EncodedVideoFrame>> {
        collect_packets(&mut self.ctx, self.width, self.height, self.codec)
    }

    fn color_matrix(&self) -> ColorMatrix {
        if self.codec == VideoCodec::Vp8 {
            ColorMatrix::Bt601
        } else {
            self.config.color_matrix
        }
    }

    fn init_context(
        &mut self,
        width: u32,
        height: u32,
        bitrate_kbps: u32,
        cpuused: c_int,
    ) -> Result<()> {
        if width < 2 || height < 2 || !width.is_multiple_of(2) || !height.is_multiple_of(2) {
            return Err(LuminaError::Codec(
                "vpx requires even dimensions of at least 2x2".into(),
            ));
        }

        let iface = match self.codec {
            VideoCodec::Vp8 => call_vpx_ptr!(vpx_codec_vp8_cx())?,
            VideoCodec::Vp9 => call_vpx_ptr!(vpx_codec_vp9_cx())?,
            _ => return Err(LuminaError::Codec("unsupported vpx codec".into())),
        };

        self.ctx = unsafe { MaybeUninit::zeroed().assume_init() };
        call_vpx!(lumina_vpx_codec_enc_init(
            &mut self.ctx,
            iface as *mut vpx_codec_iface_t,
            width,
            height,
            c_int::try_from(self.config.max_fps.max(1)).unwrap_or(60),
            bitrate_kbps,
            u32::try_from(self.thread_count.min(8)).unwrap_or(4),
        ))?;
        self.initialized = true;

        let controls = (|| -> Result<()> {
            call_vpx!(vpx_codec_control_(
                &mut self.ctx,
                VP8E_SET_CPUUSED as _,
                cpuused,
            ))?;

            if self.codec == VideoCodec::Vp9 {
                call_vpx!(vpx_codec_control_(
                    &mut self.ctx,
                    VP9E_SET_COLOR_SPACE as _,
                    if self.color_matrix() == ColorMatrix::Bt709 {
                        vpx_color_space::VPX_CS_BT_709 as c_int
                    } else {
                        vpx_color_space::VPX_CS_BT_601 as c_int
                    },
                ))?;
                call_vpx!(vpx_codec_control_(
                    &mut self.ctx,
                    VP9E_SET_COLOR_RANGE as _,
                    vpx_color_range::VPX_CR_STUDIO_RANGE as c_int,
                ))?;
                call_vpx!(vpx_codec_control_(
                    &mut self.ctx,
                    VP9E_SET_ROW_MT as _,
                    1 as c_int,
                ))?;
            }

            Ok(())
        })();
        if let Err(error) = controls {
            self.destroy_context();
            return Err(error);
        }

        self.width = width;
        self.height = height;
        Ok(())
    }

    fn destroy_context(&mut self) {
        if !self.initialized {
            return;
        }
        unsafe {
            let _ = vpx_codec_destroy(&mut self.ctx);
            self.ctx = MaybeUninit::zeroed().assume_init();
        }
        self.initialized = false;
        self.width = 0;
        self.height = 0;
    }
}

impl Drop for VpxEncoder {
    fn drop(&mut self) {
        self.destroy_context();
    }
}

fn vpx_cpuused(motion_score: f64) -> c_int {
    // Static UIs: cpuused 8 (fastest). Full motion: 5 (better quality, still realtime).
    if motion_score < 0.12 {
        8
    } else if motion_score < 0.45 {
        7
    } else {
        5
    }
}

fn motion_bucket(motion_score: f64) -> u8 {
    if motion_score < 0.12 {
        0
    } else if motion_score < 0.45 {
        1
    } else {
        2
    }
}

fn even_dimension(value: u32) -> u32 {
    if value.is_multiple_of(2) {
        value
    } else {
        value.saturating_sub(1).max(2)
    }
}

fn pack_i420(yuv: &Yuv420Frame) -> Result<Vec<u8>> {
    let w = usize::try_from(yuv.width).unwrap_or(0);
    let h = usize::try_from(yuv.height).unwrap_or(0);
    let uv_w = w.div_ceil(2);
    let uv_h = h.div_ceil(2);
    if yuv.y_stride < w
        || yuv.uv_stride < uv_w
        || yuv.y_plane.len()
            < yuv
                .y_stride
                .saturating_mul(h.saturating_sub(1))
                .saturating_add(w)
        || yuv.u_plane.len()
            < yuv
                .uv_stride
                .saturating_mul(uv_h.saturating_sub(1))
                .saturating_add(uv_w)
        || yuv.v_plane.len()
            < yuv
                .uv_stride
                .saturating_mul(uv_h.saturating_sub(1))
                .saturating_add(uv_w)
    {
        return Err(LuminaError::Codec("malformed I420 planes".into()));
    }
    let mut buf = vec![0u8; w * h + 2 * uv_w * uv_h];
    let (y_out, rest) = buf.split_at_mut(w * h);
    let (u_out, v_out) = rest.split_at_mut(uv_w * uv_h);

    for row in 0..h {
        let src = row * yuv.y_stride;
        let dst = row * w;
        y_out[dst..dst + w].copy_from_slice(&yuv.y_plane[src..src + w]);
    }
    for row in 0..uv_h {
        let src = row * yuv.uv_stride;
        let dst = row * uv_w;
        u_out[dst..dst + uv_w].copy_from_slice(&yuv.u_plane[src..src + uv_w]);
        v_out[dst..dst + uv_w].copy_from_slice(&yuv.v_plane[src..src + uv_w]);
    }
    Ok(buf)
}

fn collect_packets(
    ctx: &mut vpx_codec_ctx_t,
    width: u32,
    height: u32,
    codec: VideoCodec,
) -> Result<Vec<EncodedVideoFrame>> {
    let mut packets = Vec::new();
    let mut iter: vpx_codec_iter_t = ptr::null();
    loop {
        let pkt = unsafe { vpx_codec_get_cx_data(ctx, &mut iter) };
        if pkt.is_null() {
            break;
        }
        let pkt = unsafe { &*pkt };
        if pkt.kind != VPX_CODEC_CX_FRAME_PKT {
            continue;
        }
        let frame = unsafe { pkt.data.frame };
        let data =
            unsafe { slice::from_raw_parts(frame.buf as *const u8, frame.sz as usize).to_vec() };
        packets.push(EncodedVideoFrame {
            data,
            is_keyframe: (frame.flags & VPX_FRAME_IS_KEY) != 0,
            timestamp_us: 0,
            width,
            height,
            codec,
        });
    }
    Ok(packets)
}

#[cfg(test)]
mod tests {
    use super::VpxEncoder;
    use crate::motion::MotionMetrics;
    use crate::video::VideoEncoderConfig;
    use crate::yuv::ColorMatrix;
    use lumina_capture::{CapturedFrame, PixelFormat};
    use lumina_core::capabilities::VideoCodec;

    #[test]
    fn vp8_and_vp9_encode_keyframes_through_native_config_shim() {
        let frame = CapturedFrame {
            width: 64,
            height: 64,
            stride: 64 * 4,
            timestamp_us: 0,
            data: vec![128; 64 * 64 * 4],
            format: PixelFormat::Rgba,
            #[cfg(all(feature = "sck", target_os = "macos"))]
            pixel_buffer: None,
        };
        let motion = MotionMetrics::default();

        for codec in [VideoCodec::Vp8, VideoCodec::Vp9] {
            let config = VideoEncoderConfig {
                codec,
                encode_width: 64,
                encode_height: 64,
                speed_preset: 8,
                target_bitrate_kbps: 1_000,
                max_fps: 30,
                color_matrix: ColorMatrix::Bt709,
            };
            let mut encoder = VpxEncoder::new(config).expect("libvpx encoder init");
            let packets = encoder
                .encode(&frame, true, &motion)
                .expect("libvpx keyframe encode");
            assert!(
                packets
                    .iter()
                    .any(|packet| packet.is_keyframe && !packet.data.is_empty()),
                "{codec:?} did not produce a nonempty keyframe"
            );
        }
    }

    #[test]
    fn invalid_small_encode_does_not_destroy_healthy_context() {
        let config = VideoEncoderConfig {
            codec: VideoCodec::Vp8,
            encode_width: 64,
            encode_height: 64,
            speed_preset: 8,
            target_bitrate_kbps: 1_000,
            max_fps: 30,
            color_matrix: ColorMatrix::Bt709,
        };
        let mut encoder = VpxEncoder::new(config).unwrap();
        let valid = CapturedFrame {
            width: 64,
            height: 64,
            stride: 256,
            timestamp_us: 0,
            data: vec![128; 64 * 64 * 4],
            format: PixelFormat::Rgba,
            #[cfg(all(feature = "sck", target_os = "macos"))]
            pixel_buffer: None,
        };
        assert!(
            encoder
                .encode(&valid, true, &MotionMetrics::default())
                .is_ok()
        );
        let mut invalid = valid.clone();
        invalid.width = 1;
        invalid.height = 1;
        assert!(
            encoder
                .encode(&invalid, false, &MotionMetrics::default())
                .is_err()
        );
        assert!(
            encoder
                .encode(&valid, false, &MotionMetrics::default())
                .is_ok()
        );
    }

    #[test]
    fn destroy_context_twice_is_safe() {
        let config = VideoEncoderConfig {
            codec: VideoCodec::Vp8,
            encode_width: 64,
            encode_height: 64,
            speed_preset: 8,
            target_bitrate_kbps: 1_000,
            max_fps: 30,
            color_matrix: ColorMatrix::Bt709,
        };
        let mut encoder = VpxEncoder::new(config).unwrap();
        encoder.destroy_context();
        encoder.destroy_context();
    }
}
