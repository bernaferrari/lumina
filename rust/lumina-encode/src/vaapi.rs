//! Linux VAAPI H.264/HEVC encoder through FFmpeg's hardware frame API.
//!
//! The C bridge follows FFmpeg's official `vaapi_encode.c` example: reusable
//! NV12 software frame, VAAPI hardware surface, then send/receive packets.
//! One Rust owner uses the codec context on the capture thread; no GPU or
//! libavcodec state is shared between sessions.

use std::ffi::{CString, c_char, c_int, c_void};
use std::ptr::NonNull;

use lumina_core::capabilities::VideoCodec;
use lumina_core::error::{LuminaError, Result};
use lumina_core::frame_layout::FrameLayout;

use crate::yuv::{ColorMatrix, Nv12Frame, Yuv420Frame, rgba_to_nv12_with_scratch};
use lumina_capture::{CapturedFrame, PixelFormat};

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
        if width < 2
            || height < 2
            || !width.is_multiple_of(2)
            || !height.is_multiple_of(2)
            || fps < 1
            || bitrate_kbps < 1
        {
            return Err(LuminaError::Codec(
                "invalid VAAPI encoder parameters".into(),
            ));
        }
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
            let Ok(device) = CString::new(*node) else {
                continue;
            };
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
        if matches!(frame.format, PixelFormat::Nv12) {
            self.color_matrix.require_supported()?;
            if self.color_matrix == ColorMatrix::Bt601 {
                return Err(LuminaError::Codec(
                    "BT.601 conversion requires RGB capture pixels".into(),
                ));
            }
            let stride = frame.stride as usize;
            let layout = FrameLayout::nv12(frame.width, frame.height, stride, frame.data.len())?;
            let (y, uv) = frame.data[..layout.total_bytes()].split_at(layout.luma_bytes());
            return self.encode_planes(
                (frame.width, frame.height),
                (y, stride),
                (uv, stride),
                force_keyframe,
                frame.timestamp_us,
            );
        }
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
        self.encode_planes(
            (frame.width, frame.height),
            (&frame.y_plane, frame.y_stride),
            (&frame.uv_plane, frame.uv_stride),
            force_keyframe,
            timestamp_us,
        )
    }

    fn encode_planes(
        &mut self,
        (width, height): (u32, u32),
        (y, y_stride): (&[u8], usize),
        (uv, uv_stride): (&[u8], usize),
        force_keyframe: bool,
        timestamp_us: u64,
    ) -> Result<Vec<VaapiPacket>> {
        FrameLayout::nv12_planes(width, height, y_stride, y.len(), uv_stride, uv.len())?;
        let dimensions_changed = width != self.width || height != self.height;
        if dimensions_changed {
            // Size changes require a new encoder and an independent first packet.
            let mut next = Self::new(
                width,
                height,
                self.codec,
                self.bitrate_kbps,
                self.fps,
                self.color_matrix,
            )?;
            std::mem::swap(&mut next.yuv_scratch, &mut self.yuv_scratch);
            std::mem::swap(&mut next.nv12_scratch, &mut self.nv12_scratch);
            *self = next;
        }
        let y_stride = i32::try_from(y_stride)
            .map_err(|_| LuminaError::Codec("VAAPI Y stride exceeds i32".into()))?;
        let uv_stride = i32::try_from(uv_stride)
            .map_err(|_| LuminaError::Codec("VAAPI UV stride exceeds i32".into()))?;
        let pts = i64::try_from(timestamp_us)
            .map_err(|_| LuminaError::Codec("VAAPI timestamp exceeds i64".into()))?;
        let mut packets = Vec::new();
        let mut error = [0 as c_char; ERROR_CAPACITY];
        let status = unsafe {
            lumina_vaapi_encode(
                self.handle.as_ptr(),
                y.as_ptr(),
                y_stride,
                uv.as_ptr(),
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
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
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
    }))
    .unwrap_or(-1)
}

fn error_message(error: &[c_char; ERROR_CAPACITY]) -> String {
    let bytes: Vec<u8> = error
        .iter()
        .take_while(|&&c| c != 0)
        .map(|&c| c as u8)
        .collect();
    String::from_utf8_lossy(&bytes).into_owned()
}
