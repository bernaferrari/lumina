//! Linux VAAPI H.264/HEVC encoder through FFmpeg's hardware frame API.
//!
//! The C bridge follows FFmpeg's official `vaapi_encode.c` example: reusable
//! NV12 software frame, VAAPI hardware surface, then send/receive packets.
//! One Rust owner uses the codec context on the capture thread; no GPU or
//! libavcodec state is shared between sessions.

use std::ffi::{c_char, c_int, c_void, CStr, CString};
use std::ptr::NonNull;

use lumina_core::capabilities::VideoCodec;
use lumina_core::error::{LuminaError, Result};

use crate::yuv::{rgba_to_nv12_with_scratch, ColorMatrix, Nv12Frame, Yuv420Frame};
use lumina_capture::CapturedFrame;

const RENDER_NODES: &[&str] = &[
    "/dev/dri/renderD128",
    "/dev/dri/renderD129",
    "/dev/dri/renderD130",
    "/dev/dri/renderD131",
];
const ERROR_CAPACITY: usize = 256;

#[repr(C)]
struct NativeEncoder {
    _private: [u8; 0],
}

type PacketCallback = extern "C" fn(*mut c_void, *const u8, usize, c_int, i64) -> c_int;

unsafe extern "C" {
    fn lumina_vaapi_open(
        device: *const c_char,
        width: c_int,
        height: c_int,
        codec: c_int,
        bitrate_kbps: c_int,
        fps: c_int,
        error: *mut c_char,
        error_size: usize,
    ) -> *mut NativeEncoder;
    fn lumina_vaapi_encode(
        context: *mut NativeEncoder,
        y: *const u8,
        y_stride: c_int,
        uv: *const u8,
        uv_stride: c_int,
        force_keyframe: c_int,
        pts_us: i64,
        opaque: *mut c_void,
        callback: PacketCallback,
        error: *mut c_char,
        error_size: usize,
    ) -> c_int;
    fn lumina_vaapi_drain(
        context: *mut NativeEncoder,
        opaque: *mut c_void,
        callback: PacketCallback,
        error: *mut c_char,
        error_size: usize,
    ) -> c_int;
    fn lumina_vaapi_close(context: *mut NativeEncoder);
}

#[derive(Debug)]
pub struct VaapiPacket {
    pub data: Vec<u8>,
    pub is_keyframe: bool,
    pub timestamp_us: u64,
}

/// A render node is a necessary condition; `new` verifies the actual codec.
pub fn probe() -> bool {
    RENDER_NODES
        .iter()
        .any(|node| std::fs::File::open(node).is_ok())
}

pub struct VaapiEncoder {
    handle: NonNull<NativeEncoder>,
    width: u32,
    height: u32,
    codec: VideoCodec,
    bitrate_kbps: u32,
    fps: u32,
    color_matrix: ColorMatrix,
    yuv_scratch: Yuv420Frame,
    nv12_scratch: Nv12Frame,
}

// The sole owner is the host capture thread. FFmpeg codec contexts may move
// with that owner but are never accessed concurrently.
unsafe impl Send for VaapiEncoder {}

impl VaapiEncoder {
    pub fn new(
        width: u32,
        height: u32,
        codec: VideoCodec,
        bitrate_kbps: u32,
        fps: u32,
        color_matrix: ColorMatrix,
    ) -> Result<Self> {
        let codec_id = match codec {
            VideoCodec::H264 => 264,
            VideoCodec::H265 => 265,
            _ => {
                return Err(LuminaError::Codec(format!(
                    "VAAPI does not encode {codec:?} in this build"
                )));
            }
        };
        let width_i32 = i32::try_from(width)
            .map_err(|_| LuminaError::Codec("VAAPI width exceeds i32".into()))?;
        let height_i32 = i32::try_from(height)
            .map_err(|_| LuminaError::Codec("VAAPI height exceeds i32".into()))?;
        let bitrate_i32 = i32::try_from(bitrate_kbps)
            .map_err(|_| LuminaError::Codec("VAAPI bitrate exceeds i32".into()))?;
        let fps_i32 =
            i32::try_from(fps).map_err(|_| LuminaError::Codec("VAAPI fps exceeds i32".into()))?;
        let mut last_error = "no accessible DRM render node".to_owned();
        for node in RENDER_NODES {
            if std::fs::File::open(node).is_err() {
                continue;
            }
            let device = CString::new(*node).expect("static render-node path");
            let mut error = [0 as c_char; ERROR_CAPACITY];
            let handle = unsafe {
                lumina_vaapi_open(
                    device.as_ptr(),
                    width_i32,
                    height_i32,
                    codec_id,
                    bitrate_i32,
                    fps_i32,
                    error.as_mut_ptr(),
                    error.len(),
                )
            };
            if let Some(handle) = NonNull::new(handle) {
                tracing::info!("VAAPI {codec:?} encoder opened on {node}");
                return Ok(Self {
                    handle,
                    width,
                    height,
                    codec,
                    bitrate_kbps,
                    fps,
                    color_matrix,
                    yuv_scratch: Yuv420Frame::default(),
                    nv12_scratch: Nv12Frame::default(),
                });
            }
            last_error = format!("{node}: {}", error_message(&error));
        }
        Err(LuminaError::Codec(format!(
            "VAAPI {codec:?} unavailable: {last_error}"
        )))
    }

    /// Keep conversion storage owned by this encoder, separate from packets
    /// retained by viewers. Size changes may grow it; steady frames reuse it.
    pub fn encode_frame(
        &mut self,
        frame: &CapturedFrame,
        force_keyframe: bool,
    ) -> Result<Vec<VaapiPacket>> {
        let mut nv12 = std::mem::take(&mut self.nv12_scratch);
        let result =
            rgba_to_nv12_with_scratch(frame, self.color_matrix, &mut self.yuv_scratch, &mut nv12)
                .and_then(|()| self.encode(&nv12, force_keyframe, frame.timestamp_us));
        self.nv12_scratch = nv12;
        result
    }

    pub fn encode(
        &mut self,
        frame: &Nv12Frame,
        force_keyframe: bool,
        timestamp_us: u64,
    ) -> Result<Vec<VaapiPacket>> {
        let dimensions_changed = frame.width != self.width || frame.height != self.height;
        if dimensions_changed {
            // A smaller display or a resolution change can alter the actual
            // capture dimensions independently of the requested maximum.
            // Reopen on the new size and make its first packet an IDR.
            *self = Self::new(
                frame.width,
                frame.height,
                self.codec,
                self.bitrate_kbps,
                self.fps,
                self.color_matrix,
            )?;
        }
        let y_stride = i32::try_from(frame.y_stride)
            .map_err(|_| LuminaError::Codec("VAAPI Y stride exceeds i32".into()))?;
        let uv_stride = i32::try_from(frame.uv_stride)
            .map_err(|_| LuminaError::Codec("VAAPI UV stride exceeds i32".into()))?;
        let y_len = frame
            .y_stride
            .checked_mul(self.height as usize)
            .ok_or_else(|| LuminaError::Codec("VAAPI Y plane size overflow".into()))?;
        let uv_len = frame
            .uv_stride
            .checked_mul(self.height as usize / 2)
            .ok_or_else(|| LuminaError::Codec("VAAPI UV plane size overflow".into()))?;
        if frame.y_plane.len() < y_len || frame.uv_plane.len() < uv_len {
            return Err(LuminaError::Codec("VAAPI NV12 frame is truncated".into()));
        }
        let pts = i64::try_from(timestamp_us)
            .map_err(|_| LuminaError::Codec("VAAPI timestamp exceeds i64".into()))?;
        let mut packets = Vec::new();
        let mut error = [0 as c_char; ERROR_CAPACITY];
        let status = unsafe {
            lumina_vaapi_encode(
                self.handle.as_ptr(),
                frame.y_plane.as_ptr(),
                y_stride,
                frame.uv_plane.as_ptr(),
                uv_stride,
                i32::from(force_keyframe || dimensions_changed),
                pts,
                (&mut packets as *mut Vec<VaapiPacket>).cast(),
                collect_packet,
                error.as_mut_ptr(),
                error.len(),
            )
        };
        if status < 0 {
            return Err(LuminaError::Codec(error_message(&error)));
        }
        Ok(packets)
    }

    /// Receive any packets already completed by the encoder. This does not
    /// send EOF; the same codec instance remains usable for later frames.
    pub fn drain(&mut self) -> Result<Vec<VaapiPacket>> {
        let mut packets = Vec::new();
        let mut error = [0 as c_char; ERROR_CAPACITY];
        let status = unsafe {
            lumina_vaapi_drain(
                self.handle.as_ptr(),
                (&mut packets as *mut Vec<VaapiPacket>).cast(),
                collect_packet,
                error.as_mut_ptr(),
                error.len(),
            )
        };
        if status < 0 {
            return Err(LuminaError::Codec(error_message(&error)));
        }
        Ok(packets)
    }

    pub fn codec(&self) -> VideoCodec {
        self.codec
    }

    pub fn color_matrix(&self) -> ColorMatrix {
        self.color_matrix
    }

    pub fn dimensions(&self) -> (u32, u32) {
        (self.width, self.height)
    }
}

impl Drop for VaapiEncoder {
    fn drop(&mut self) {
        unsafe { lumina_vaapi_close(self.handle.as_ptr()) }
    }
}

extern "C" fn collect_packet(
    opaque: *mut c_void,
    data: *const u8,
    size: usize,
    keyframe: c_int,
    pts_us: i64,
) -> c_int {
    if opaque.is_null() || (data.is_null() && size != 0) {
        return -1;
    }
    let packets = unsafe { &mut *opaque.cast::<Vec<VaapiPacket>>() };
    let bytes = if size == 0 {
        Vec::new()
    } else {
        unsafe { std::slice::from_raw_parts(data, size) }.to_vec()
    };
    packets.push(VaapiPacket {
        data: bytes,
        is_keyframe: keyframe != 0,
        timestamp_us: u64::try_from(pts_us).unwrap_or(0),
    });
    0
}

fn error_message(error: &[c_char; ERROR_CAPACITY]) -> String {
    unsafe { CStr::from_ptr(error.as_ptr()) }
        .to_string_lossy()
        .into_owned()
}
