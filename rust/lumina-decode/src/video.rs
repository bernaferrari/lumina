use std::sync::atomic::{AtomicU64, Ordering};

use lumina_capture::{CapturedFrame, PixelFormat};
use lumina_core::capabilities::VideoCodec;
use lumina_core::error::{LuminaError, Result};

#[cfg(feature = "vpx")]
use crate::vpx::VpxDecoder;

#[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
use crate::videotoolbox::VideoToolboxDecoder;

#[derive(Debug, Clone)]
pub struct DecodedFrame {
    pub width: u32,
    pub height: u32,
    pub timestamp_us: u64,
    pub rgba: Vec<u8>,
}

/// RAII handle to a retained CoreVideo `CVImageBufferRef` (a decoded `CVPixelBuffer`) from the
/// VideoToolbox zero-copy path. The reference is released on drop. Empty (`null`) on platforms
/// without the VideoToolbox zero-copy path, where no buffer is ever produced.
pub struct RetainedPixelBuffer {
    ptr: *mut std::ffi::c_void,
}

impl RetainedPixelBuffer {
    pub(crate) const fn null() -> Self {
        Self {
            ptr: std::ptr::null_mut(),
        }
    }

    #[allow(dead_code)] // only invoked on the macOS VideoToolbox path
    pub(crate) const fn new(ptr: *mut std::ffi::c_void) -> Self {
        Self { ptr }
    }

    /// Raw `CVImageBufferRef` for direct GPU interop (e.g. wrapping as a Metal texture), or null
    /// when no buffer is retained. The reference is not released while this handle owns it.
    pub const fn as_ptr(&self) -> *mut std::ffi::c_void {
        self.ptr
    }

    /// True when no buffer is retained.
    pub const fn is_null(&self) -> bool {
        self.ptr.is_null()
    }
}

impl Drop for RetainedPixelBuffer {
    fn drop(&mut self) {
        #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
        {
            crate::videotoolbox::release_pixel_buffer(self.ptr);
        }
    }
}

/// A hardware-decoded video frame held as a retained CoreVideo `CVPixelBuffer`, with **no CPU
/// RGBA copy** — produced by [`VideoDecoder::decode_zero_copy`] on the macOS VideoToolbox path.
/// The retained buffer is released on drop unless ownership is transferred via
/// [`DecodedPixelBuffer::take_pixel_buffer_ptr`] for direct GPU presentation.
pub struct DecodedPixelBuffer {
    pub width: u32,
    pub height: u32,
    pub timestamp_us: u64,
    pixel_buffer: RetainedPixelBuffer,
}

impl DecodedPixelBuffer {
    #[allow(dead_code)] // only invoked on the macOS VideoToolbox path
    pub(crate) const fn new(
        width: u32,
        height: u32,
        timestamp_us: u64,
        pixel_buffer: RetainedPixelBuffer,
    ) -> Self {
        Self {
            width,
            height,
            timestamp_us,
            pixel_buffer,
        }
    }

    /// Raw `CVImageBufferRef` (CVPixelBuffer) for direct GPU interop, or null when no buffer is
    /// retained (software decode, non-macOS). Does not transfer ownership.
    pub fn pixel_buffer_ptr(&self) -> *mut std::ffi::c_void {
        self.pixel_buffer.as_ptr()
    }

    /// Transfers ownership of the retained `CVImageBufferRef` to the caller. The returned pointer
    /// must be released via [`release_pixel_buffer`] (or `CFRelease` on macOS). Returns null when
    /// no buffer was retained. After this call the frame holds no buffer.
    pub fn take_pixel_buffer_ptr(mut self) -> *mut std::ffi::c_void {
        let owned = std::mem::replace(&mut self.pixel_buffer, RetainedPixelBuffer::null());
        let ptr = owned.as_ptr();
        // Caller now owns the CoreVideo reference; do not release it on drop.
        std::mem::forget(owned);
        ptr
    }
}

enum DecoderBackend {
    #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
    VideoToolbox(VideoToolboxDecoder),
    #[cfg(feature = "dav1d")]
    Av1(dav1d::Decoder),
    #[cfg(feature = "vpx")]
    Vpx(VpxDecoder),
}

/// Identifies reference pictures belonging to one decoder instance and reset.
/// Replacement never reuses another decoder's identity.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct DecoderReferenceIdentity {
    instance: u64,
    reset: u64,
    native_reset: u64,
}

static NEXT_DECODER_INSTANCE: AtomicU64 = AtomicU64::new(1);

pub struct VideoDecoder {
    reference_identity: DecoderReferenceIdentity,
    codec: VideoCodec,
    backend: Option<DecoderBackend>,
    #[cfg(any(feature = "dav1d", feature = "vpx"))]
    rgba_buffer: Vec<u8>,
    /// Written by the VideoToolbox path; HW decode reads dimensions from the frame itself.
    #[allow(dead_code)]
    vt_dimensions: Option<(u32, u32)>,
}

impl VideoDecoder {
    pub fn try_new(codec: VideoCodec) -> Result<Self> {
        let backend = match codec {
            VideoCodec::Av1 => Self::try_av1_backend()?,
            VideoCodec::Vp9 => Self::try_vp9_backend()?,
            VideoCodec::Vp8 => Self::try_vp8_backend()?,
            VideoCodec::H264 => Self::try_h264_backend()?,
            VideoCodec::H265 => Self::try_h265_backend()?,
        };

        let instance = NEXT_DECODER_INSTANCE
            .try_update(Ordering::Relaxed, Ordering::Relaxed, |id| id.checked_add(1))
            .map_err(|_| LuminaError::Codec("decoder identity exhausted".into()))?;
        Ok(Self {
            reference_identity: DecoderReferenceIdentity {
                instance,
                reset: 0,
                native_reset: 0,
            },
            codec,
            backend,
            #[cfg(any(feature = "dav1d", feature = "vpx"))]
            rgba_buffer: Vec::new(),
            vt_dimensions: None,
        })
    }

    /// Reuse a viewer-owned buffer after the last reader releases it.
    pub fn recycle_rgba(&mut self, buffer: Vec<u8>) {
        #[cfg(any(feature = "dav1d", feature = "vpx"))]
        if self.rgba_buffer.is_empty() {
            self.rgba_buffer = buffer;
        }
        #[cfg(not(any(feature = "dav1d", feature = "vpx")))]
        drop(buffer);
    }

    pub fn reference_identity(&self) -> Option<DecoderReferenceIdentity> {
        let identity = self.reference_identity;
        #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
        if let Some(DecoderBackend::VideoToolbox(decoder)) = &self.backend {
            return decoder
                .reference_epoch()
                .map(|native_reset| DecoderReferenceIdentity {
                    native_reset,
                    ..identity
                });
        }
        Some(identity)
    }

    #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
    fn retire_reference_pictures(&mut self) -> Result<()> {
        self.reference_identity.reset = self
            .reference_identity
            .reset
            .checked_add(1)
            .ok_or_else(|| LuminaError::Codec("decoder reset identity exhausted".into()))?;
        Ok(())
    }

    pub fn codec(&self) -> VideoCodec {
        self.codec
    }

    pub fn uses_hardware_decode(&self) -> bool {
        #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
        {
            matches!(self.backend, Some(DecoderBackend::VideoToolbox(_)))
        }
        #[cfg(not(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios"))))]
        {
            false
        }
    }

    pub fn decode(
        &mut self,
        payload: &[u8],
        timestamp_us: u64,
        width: u32,
        height: u32,
        _keyframe: bool,
    ) -> Result<Option<DecodedFrame>> {
        self.ensure_vt_backend(width, height)?;

        #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
        if let Some(DecoderBackend::VideoToolbox(decoder)) = &mut self.backend {
            match decoder.decode(payload, timestamp_us, _keyframe)? {
                Some(frame) => return Ok(Some(frame)),
                None if _keyframe => {
                    tracing::warn!(
                        "VideoToolbox {:?} decode failed on keyframe; falling back to software",
                        self.codec
                    );
                    let replacement = Self::software_backend_for(self.codec)?;
                    self.retire_reference_pictures()?;
                    self.backend = replacement;
                    self.vt_dimensions = None;
                }
                None => return Ok(None),
            }
        }

        let Some(backend) = &mut self.backend else {
            return Err(LuminaError::Codec("decoder not initialized".into()));
        };

        match backend {
            #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
            DecoderBackend::VideoToolbox(_) => Ok(None),
            #[cfg(feature = "dav1d")]
            DecoderBackend::Av1(decoder) => {
                decode_dav1d(decoder, &mut self.rgba_buffer, payload, timestamp_us)
            }
            #[cfg(feature = "vpx")]
            DecoderBackend::Vpx(decoder) => {
                decoder.decode(payload, timestamp_us, &mut self.rgba_buffer)
            }
            #[cfg(not(any(
                feature = "dav1d",
                feature = "vpx",
                all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios"))
            )))]
            _ => {
                let _ = (payload, timestamp_us);
                Err(LuminaError::Codec(
                    "video decode has no enabled backend".into(),
                ))
            }
        }
    }

    /// Hardware zero-copy decode: on the macOS VideoToolbox path, submits the access unit and
    /// returns the retained `CVPixelBuffer` when VT produced a frame. That AU must not be
    /// submitted again via [`Self::decode`]. `Ok(None)` means either no VT output this tick
    /// (AU already consumed) or no VT backend (AU not submitted — software [`Self::decode`] is
    /// then safe).
    pub fn decode_zero_copy(
        &mut self,
        payload: &[u8],
        timestamp_us: u64,
        width: u32,
        height: u32,
        keyframe: bool,
    ) -> Result<Option<DecodedPixelBuffer>> {
        self.ensure_vt_backend(width, height)?;

        #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
        if let Some(DecoderBackend::VideoToolbox(decoder)) = &mut self.backend {
            return decoder.decode_zero_copy(payload, timestamp_us, keyframe);
        }

        #[cfg(not(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios"))))]
        {
            // No hardware path: nothing to decode zero-copy. Params are consumed only on macOS.
            let _ = (payload, timestamp_us, keyframe);
        }

        Ok(None)
    }

    /// Backward-compatible decode without explicit dimensions (software paths only).
    pub fn decode_packet(
        &mut self,
        payload: &[u8],
        timestamp_us: u64,
    ) -> Result<Option<DecodedFrame>> {
        self.decode(payload, timestamp_us, 0, 0, true)
    }

    /// True when a [`Self::swap_to_software_after_stall`] call has a software
    /// backend to install for this codec.
    pub fn stall_fallback_supported(&self) -> bool {
        #[cfg(any(feature = "dav1d", feature = "vpx"))]
        {
            matches!(
                self.codec,
                VideoCodec::Av1 | VideoCodec::Vp9 | VideoCodec::Vp8
            )
        }
        #[cfg(not(any(feature = "dav1d", feature = "vpx")))]
        {
            false
        }
    }

    /// Wedged-hardware escape hatch: replaces the VideoToolbox backend with the
    /// software decoder for this codec. Unlike the keyframe fallback in
    /// [`Self::decode`], no access unit has been submitted to the outgoing
    /// hardware backend, so nothing is lost by dropping it mid-stream; decoding
    /// resumes cleanly at the next keyframe.
    pub fn swap_to_software_after_stall(&mut self) -> Result<()> {
        if !self.uses_hardware_decode() {
            return Ok(());
        }
        let replacement = Self::software_backend_for(self.codec)?;
        #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
        self.retire_reference_pictures()?;
        self.backend = replacement;
        self.vt_dimensions = None;
        tracing::warn!(
            "VideoToolbox {:?} stalled; switched to software decode",
            self.codec
        );
        Ok(())
    }

    pub fn to_captured(&self, decoded: &DecodedFrame) -> CapturedFrame {
        CapturedFrame::from_cpu_pixels(
            decoded.width,
            decoded.height,
            decoded.width.saturating_mul(4),
            decoded.timestamp_us,
            decoded.rgba.clone(),
            PixelFormat::Rgba,
        )
    }

    fn ensure_vt_backend(&mut self, width: u32, height: u32) -> Result<()> {
        #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
        {
            if !matches!(self.backend, Some(DecoderBackend::VideoToolbox(_))) {
                return Ok(());
            }
            if width == 0 || height == 0 {
                return Ok(());
            }
            if self.vt_dimensions == Some((width, height)) {
                return Ok(());
            }
            let Some(DecoderBackend::VideoToolbox(decoder)) = &mut self.backend else {
                unreachable!("backend remained hardware during its exclusive reset");
            };
            decoder.ensure_dimensions(width, height)?;
            self.vt_dimensions = Some((width, height));
        }
        #[cfg(not(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios"))))]
        {
            let _ = (width, height);
        }
        Ok(())
    }

    fn try_av1_backend() -> Result<Option<DecoderBackend>> {
        #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
        if VideoToolboxDecoder::available(VideoCodec::Av1) {
            if let Ok(decoder) = VideoToolboxDecoder::new(VideoCodec::Av1, 0, 0) {
                return Ok(Some(DecoderBackend::VideoToolbox(decoder)));
            }
            tracing::warn!("VideoToolbox AV1 init failed; falling back to dav1d");
        }
        Self::try_av1_software_backend()
    }

    fn try_vp9_backend() -> Result<Option<DecoderBackend>> {
        #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
        if VideoToolboxDecoder::available(VideoCodec::Vp9) {
            if let Ok(decoder) = VideoToolboxDecoder::new(VideoCodec::Vp9, 0, 0) {
                return Ok(Some(DecoderBackend::VideoToolbox(decoder)));
            }
            tracing::warn!("VideoToolbox VP9 init failed; falling back to libvpx");
        }
        Self::try_vp9_software_backend()
    }

    fn try_vp8_backend() -> Result<Option<DecoderBackend>> {
        #[cfg(feature = "vpx")]
        {
            Ok(Some(DecoderBackend::Vpx(VpxDecoder::new(VideoCodec::Vp8)?)))
        }
        #[cfg(not(feature = "vpx"))]
        Err(LuminaError::Codec(
            "VP8 software decode disabled — use platform decoder".into(),
        ))
    }

    /// H.264 decode: VideoToolbox on macOS (same `VTDecompressionSession` as AV1/VP9, just a
    /// different codec type). On Android, MediaCodec decodes H.264 natively — but that path
    /// runs in the Kotlin platform layer, so the Rust crate exposes only a stub here. With no
    /// hardware decoder and no ffmpeg/pure-Rust H.264 decoder wired, surface an explicit error
    /// so the host re-negotiates a VP9/AV1 session.
    fn try_h264_backend() -> Result<Option<DecoderBackend>> {
        #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
        if VideoToolboxDecoder::available(VideoCodec::H264) {
            if let Ok(decoder) = VideoToolboxDecoder::new(VideoCodec::H264, 0, 0) {
                return Ok(Some(DecoderBackend::VideoToolbox(decoder)));
            }
            tracing::warn!("VideoToolbox H264 init failed; no H264 software fallback");
        }

        #[cfg(target_os = "android")]
        {
            Self::try_mediacodec_backend(VideoCodec::H264)
        }
        #[cfg(not(target_os = "android"))]
        {
            Self::no_software_decoder(VideoCodec::H264)
        }
    }

    /// H.265/HEVC decode: same routing as H.264 — VideoToolbox on macOS, MediaCodec stub on
    /// Android, and no software fallback otherwise (negotiate VP9/AV1).
    fn try_h265_backend() -> Result<Option<DecoderBackend>> {
        #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
        if VideoToolboxDecoder::available(VideoCodec::H265) {
            if let Ok(decoder) = VideoToolboxDecoder::new(VideoCodec::H265, 0, 0) {
                return Ok(Some(DecoderBackend::VideoToolbox(decoder)));
            }
            tracing::warn!("VideoToolbox H265 init failed; no H265 software fallback");
        }

        #[cfg(target_os = "android")]
        {
            Self::try_mediacodec_backend(VideoCodec::H265)
        }
        #[cfg(not(target_os = "android"))]
        {
            Self::no_software_decoder(VideoCodec::H265)
        }
    }

    /// No pure-software H.264/H.265 path exists in this crate (no ffmpeg; a pure-Rust decoder
    /// such as `openh264` is not wired). Returning `Err` lets the caller's capability
    /// negotiation fall back to VP9/AV1 for the session instead of silently producing nothing.
    fn no_software_decoder(codec: VideoCodec) -> Result<Option<DecoderBackend>> {
        Err(LuminaError::Codec(format!(
            "no hardware {codec:?} decoder on this platform and no software fallback; \
             negotiate VP9/AV1 instead"
        )))
    }

    /// MediaCodec decodes H.264/H.265 natively on Android, but through the Kotlin platform
    /// layer — the Rust decode crate has no JNI bridge yet. This stub returns an explicit
    /// error so negotiation falls back to a VP9/AV1 session.
    #[cfg(target_os = "android")]
    fn try_mediacodec_backend(codec: VideoCodec) -> Result<Option<DecoderBackend>> {
        Err(LuminaError::Codec(format!(
            "MediaCodec {codec:?} decode runs in the platform layer; \
             Rust bridge not wired — negotiate VP9/AV1 instead"
        )))
    }

    #[allow(dead_code)] // invoked only under the `videotoolbox` feature (HW decode fallback)
    fn software_backend_for(codec: VideoCodec) -> Result<Option<DecoderBackend>> {
        match codec {
            VideoCodec::Av1 => Self::try_av1_software_backend(),
            VideoCodec::Vp9 => Self::try_vp9_software_backend(),
            VideoCodec::Vp8 => Self::try_vp8_backend(),
            // No pure-Rust/software H.264 or H.265 decoder is wired; surface the gap so the
            // VideoToolbox keyframe-failure fallback re-negotiates instead of looping.
            VideoCodec::H264 | VideoCodec::H265 => Self::no_software_decoder(codec),
        }
    }

    fn try_av1_software_backend() -> Result<Option<DecoderBackend>> {
        #[cfg(feature = "dav1d")]
        {
            let mut settings = dav1d::Settings::default();
            let threads = std::thread::available_parallelism()
                .map(|count| count.get() as u32)
                .unwrap_or(4)
                .clamp(2, 8);
            settings.set_n_threads(threads);
            settings.set_max_frame_delay(1);
            let decoder = dav1d::Decoder::with_settings(&settings).map_err(|error| {
                LuminaError::Codec(format!("dav1d decoder init failed: {error}"))
            })?;
            Ok(Some(DecoderBackend::Av1(decoder)))
        }
        #[cfg(not(feature = "dav1d"))]
        Err(LuminaError::Codec(
            "AV1 software decode disabled — use platform decoder".into(),
        ))
    }

    fn try_vp9_software_backend() -> Result<Option<DecoderBackend>> {
        #[cfg(feature = "vpx")]
        {
            Ok(Some(DecoderBackend::Vpx(VpxDecoder::new(VideoCodec::Vp9)?)))
        }
        #[cfg(not(feature = "vpx"))]
        Err(LuminaError::Codec(
            "VP9 software decode disabled — use platform decoder".into(),
        ))
    }
}

#[cfg(any(
    feature = "dav1d",
    all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")),
    test
))]
pub(crate) fn decoder_output_timestamp(timestamp: Option<i64>) -> Result<u64> {
    timestamp
        .and_then(|pts| u64::try_from(pts).ok())
        .ok_or_else(|| LuminaError::Codec("decoded picture has no valid output timestamp".into()))
}

#[cfg(feature = "dav1d")]
fn decode_dav1d(
    decoder: &mut dav1d::Decoder,
    rgba_buffer: &mut Vec<u8>,
    payload: &[u8],
    timestamp_us: u64,
) -> Result<Option<DecodedFrame>> {
    use dav1d::{Error as Dav1dError, PlanarImageComponent};

    if payload.len() > lumina_core::protocol::MAX_VIDEO_PAYLOAD_BYTES {
        return Err(LuminaError::Codec(
            "AV1 input exceeds video payload limit".into(),
        ));
    }
    let pts = i64::try_from(timestamp_us)
        .map_err(|_| LuminaError::Codec("input timestamp exceeds decoder metadata range".into()))?;

    // dav1d owns data retained by a previous Again. Do not submit or certify
    // a new AU until that exact pending data has been consumed.
    let prior_picture = match decoder.send_pending_data() {
        Ok(()) => None,
        Err(Dav1dError::Again) => {
            let picture = decoder
                .get_picture()
                .map_err(|error| LuminaError::Codec(error.to_string()))?;
            match decoder.send_pending_data() {
                Ok(()) => Some(picture),
                Err(Dav1dError::Again) => {
                    return Err(LuminaError::Codec(
                        "AV1 pending-data admission requires more output capacity".into(),
                    ));
                }
                Err(error) => return Err(LuminaError::Codec(error.to_string())),
            }
        }
        Err(error) => return Err(LuminaError::Codec(error.to_string())),
    };

    // One retained real picture and one retry bound backpressure handling. A
    // capacity error above leaves the current input unadmitted, not Ok(NoOutput).
    let owned = payload.to_vec();
    match decoder.send_data(owned, None, Some(pts), None) {
        Ok(()) | Err(Dav1dError::Again) => {}
        Err(error) => return Err(LuminaError::Codec(error.to_string())),
    }

    match prior_picture
        .map(Ok)
        .unwrap_or_else(|| decoder.get_picture())
    {
        Ok(picture) => {
            let timestamp_us = decoder_output_timestamp(picture.timestamp())?;
            use crate::yuv::{Matrix, Plane, Range, i420_to_rgba};
            use dav1d::pixel::{
                ColorPrimaries, MatrixCoefficients, TransferCharacteristic, YUVRange,
            };
            if picture.pixel_layout() != dav1d::PixelLayout::I420 || picture.bit_depth() != 8 {
                return Err(LuminaError::Codec(
                    "software AV1 decode requires 8-bit I420".into(),
                ));
            }
            if !matches!(
                picture.color_primaries(),
                ColorPrimaries::BT709 | ColorPrimaries::Unspecified
            ) || !matches!(
                picture.transfer_characteristic(),
                TransferCharacteristic::BT1886
                    | TransferCharacteristic::SRGB
                    | TransferCharacteristic::ST170M
                    | TransferCharacteristic::Unspecified
            ) {
                return Err(LuminaError::Codec(
                    "software AV1 decode requires SDR color".into(),
                ));
            }
            let matrix = match picture.matrix_coefficients() {
                // Lumina's SDR AV1 profile uses BT.709, including unspecified
                // metadata from older encoders. New encoders declare it explicitly.
                MatrixCoefficients::BT709 | MatrixCoefficients::Unspecified => Matrix::Bt709,
                MatrixCoefficients::BT470BG | MatrixCoefficients::ST170M => Matrix::Bt601,
                _ => return Err(LuminaError::Codec("unsupported AV1 color matrix".into())),
            };
            let range = match picture.color_range() {
                YUVRange::Limited => Range::Limited,
                YUVRange::Full => Range::Full,
            };
            let width = picture.width();
            let height = picture.height();
            let y_stride = usize::try_from(picture.stride(PlanarImageComponent::Y))
                .map_err(|_| LuminaError::Codec("y stride overflow".into()))?;
            let uv_stride = usize::try_from(picture.stride(PlanarImageComponent::U))
                .map_err(|_| LuminaError::Codec("uv stride overflow".into()))?;

            let y_plane = picture.plane(PlanarImageComponent::Y);
            let u_plane = picture.plane(PlanarImageComponent::U);
            let v_plane = picture.plane(PlanarImageComponent::V);

            let rgba_stride = width
                .checked_mul(4)
                .ok_or_else(|| LuminaError::Codec("RGBA stride overflow".into()))?;
            let needed = lumina_core::frame_layout::FrameLayout::rgba(
                width,
                height,
                rgba_stride,
                usize::MAX,
            )?
            .total_bytes();
            rgba_buffer.resize(needed, 0);
            i420_to_rgba(
                [
                    Plane {
                        bytes: y_plane.as_ref(),
                        stride: y_stride,
                    },
                    Plane {
                        bytes: u_plane.as_ref(),
                        stride: uv_stride,
                    },
                    Plane {
                        bytes: v_plane.as_ref(),
                        stride: uv_stride,
                    },
                ],
                width,
                height,
                matrix,
                range,
                rgba_buffer,
            )?;

            Ok(Some(DecodedFrame {
                width,
                height,
                timestamp_us,
                rgba: std::mem::take(rgba_buffer),
            }))
        }
        Err(Dav1dError::Again) => Ok(None),
        Err(error) => Err(LuminaError::Codec(error.to_string())),
    }
}

/// Releases a `CVImageBufferRef` previously obtained via
/// [`DecodedPixelBuffer::take_pixel_buffer_ptr`]. Safe to call with a null pointer; no-op on
/// platforms without the VideoToolbox zero-copy path.
pub fn release_pixel_buffer(ptr: *mut std::ffi::c_void) {
    #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
    {
        crate::videotoolbox::release_pixel_buffer(ptr);
    }
    #[cfg(not(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios"))))]
    {
        let _ = ptr;
    }
}

/// CPU readback of a retained `CVPixelBuffer` to RGBA. Used for the throttled
/// screenshot cache; not on the present hot path.
pub fn copy_pixel_buffer_rgba(ptr: *mut std::ffi::c_void) -> Option<(u32, u32, Vec<u8>)> {
    #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
    {
        crate::videotoolbox::copy_pixel_buffer_rgba(ptr)
    }
    #[cfg(not(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios"))))]
    {
        let _ = ptr;
        None
    }
}

#[cfg(all(test, feature = "dav1d"))]
#[path = "video/dav1d_admission_tests.rs"]
mod dav1d_admission_tests;

#[cfg(test)]
mod tests {
    #[cfg(feature = "dav1d")]
    #[test]
    fn buffered_av1_picture_keeps_the_original_access_unit_timestamp() {
        use lumina_capture::{CapturedFrame, PixelFormat};
        use lumina_encode::motion::MotionMetrics;
        use lumina_encode::video::{VideoEncoder, VideoEncoderConfig};

        let frame = CapturedFrame::from_cpu_pixels(
            64,
            64,
            256,
            101,
            vec![128; 64 * 64 * 4],
            PixelFormat::Rgba,
        );
        let mut encoder = VideoEncoder::new(VideoEncoderConfig {
            codec: VideoCodec::Av1,
            encode_width: 64,
            encode_height: 64,
            ..VideoEncoderConfig::default()
        });
        let mut packets = encoder
            .encode(&frame, true, &MotionMetrics::default())
            .unwrap();
        while packets.is_empty() && encoder.pending_output().can_flush() {
            encoder.flush_pending_into(&frame, &mut packets).unwrap();
        }
        let encoded = packets.into_iter().next().expect("real AV1 keyframe");
        assert!(encoded.is_keyframe);

        // Deterministic actual frame-thread delay belongs only to this decoder fixture.
        // Never change production decoder thread/latency settings to make a test pass.
        let mut settings = dav1d::Settings::new();
        settings.set_n_threads(2);
        settings.set_max_frame_delay(2);
        assert_eq!(settings.get_n_threads(), 2);
        assert_eq!(settings.get_max_frame_delay(), 2);
        let mut decoder = dav1d::Decoder::with_settings(&settings).unwrap();
        let mut rgba = Vec::new();
        let mut observed_initial_no_output = false;
        for pts in [101, 202, 303, 404, 505, 606, 707, 808] {
            match decode_dav1d(&mut decoder, &mut rgba, &encoded.data, pts).unwrap() {
                None => {
                    if pts == 101 {
                        observed_initial_no_output = true;
                    }
                }
                Some(decoded) => {
                    assert!(
                        observed_initial_no_output,
                        "a synchronous first picture cannot test the buffered-output bug"
                    );
                    assert!(
                        pts > 101,
                        "a distinct later AU must drive the actual buffered picture"
                    );
                    assert_eq!((decoded.width, decoded.height), (64, 64));
                    assert_eq!(decoded.rgba.len(), 64 * 64 * 4);
                    // Decoder::get_frame_delay in dav1d0.11.1 passes a Context*
                    // to the current native Settings* API. Observe buffering
                    // directly; never claim the configured delay was measured.
                    eprintln!(
                        "dav1d_buffered_identity {{\"first_input_pts\":101,\"driving_input_pts\":{pts},\"output_pts\":{},\"configured_threads\":2,\"configured_delay\":2,\"startup_no_output\":true}}",
                        decoded.timestamp_us
                    );
                    // Causal original-production RED: it stamps this actual old picture with pts.
                    assert_eq!(
                        decoded.timestamp_us, 101,
                        "buffered picture was relabeled with current input PTS {pts}"
                    );
                    return;
                }
            }
        }
        panic!("actual dav1d did not produce a buffered picture within the bounded8-AU fixture");
    }

    use super::*;

    #[test]
    fn unknown_negative_and_sentinel_output_timestamps_cannot_certify_a_picture() {
        for timestamp in [None, Some(-1), Some(i64::MIN)] {
            assert!(decoder_output_timestamp(timestamp).is_err());
        }
        assert_eq!(decoder_output_timestamp(Some(0)).unwrap(), 0);
        assert_eq!(
            decoder_output_timestamp(Some(i64::MAX)).unwrap(),
            i64::MAX as u64
        );
    }

    #[cfg(feature = "vpx")]
    #[test]
    fn replacing_a_decoder_cannot_reuse_its_reference_identity() {
        let first = VideoDecoder::try_new(VideoCodec::Vp8).unwrap();
        let replacement = VideoDecoder::try_new(VideoCodec::Vp8).unwrap();
        assert_ne!(first.reference_identity(), replacement.reference_identity());
        assert!(first.reference_identity().is_some());
    }

    #[test]
    fn av1_decoder_constructs() {
        let decoder = VideoDecoder::try_new(VideoCodec::Av1);
        assert!(decoder.is_ok());
        assert_eq!(decoder.unwrap().codec(), VideoCodec::Av1);
    }

    #[test]
    fn vp9_decoder_constructs() {
        let decoder = VideoDecoder::try_new(VideoCodec::Vp9);
        assert!(decoder.is_ok());
        assert_eq!(decoder.unwrap().codec(), VideoCodec::Vp9);
    }

    #[test]
    fn vp8_decoder_constructs() {
        let decoder = VideoDecoder::try_new(VideoCodec::Vp8);
        assert!(decoder.is_ok());
        assert_eq!(decoder.unwrap().codec(), VideoCodec::Vp8);
    }

    #[test]
    fn h264_hw_decoder_or_negotiation_fallback() {
        if let Ok(decoder) = VideoDecoder::try_new(VideoCodec::H264) {
            assert_eq!(decoder.codec(), VideoCodec::H264);
            #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
            if crate::videotoolbox::VideoToolboxDecoder::available(VideoCodec::H264) {
                assert!(decoder.uses_hardware_decode());
            }
        }
        // No HW H.264 on this platform and no software fallback: negotiation falls back to VP9/AV1.
    }

    #[test]
    fn h265_hw_decoder_or_negotiation_fallback() {
        if let Ok(decoder) = VideoDecoder::try_new(VideoCodec::H265) {
            assert_eq!(decoder.codec(), VideoCodec::H265);
            #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
            if crate::videotoolbox::VideoToolboxDecoder::available(VideoCodec::H265) {
                assert!(decoder.uses_hardware_decode());
            }
        }
        // No HW H.265 on this platform and no software fallback: negotiation falls back to VP9/AV1.
    }

    #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
    #[test]
    fn macos_av1_prefers_videotoolbox_when_available() {
        let decoder = VideoDecoder::try_new(VideoCodec::Av1).expect("decoder");
        if crate::videotoolbox::VideoToolboxDecoder::available(VideoCodec::Av1) {
            assert!(decoder.uses_hardware_decode());
        }
    }

    #[cfg(any(feature = "dav1d", feature = "vpx"))]
    #[test]
    fn stall_fallback_supported_for_software_codecs() {
        for codec in [VideoCodec::Av1, VideoCodec::Vp9, VideoCodec::Vp8] {
            let decoder = VideoDecoder::try_new(codec).expect("decoder");
            assert!(
                decoder.stall_fallback_supported(),
                "{codec:?} has a software backend to fall back to"
            );
        }
    }

    #[test]
    fn swap_to_software_after_stall_is_noop_without_hardware() {
        // Construct a decoder whose active backend is already software (or the
        // negotiation fallback): the stall swap must be a GPU-free no-op Ok.
        #[cfg(any(feature = "dav1d", feature = "vpx"))]
        {
            let mut decoder = VideoDecoder::try_new(VideoCodec::Vp9).expect("decoder");
            assert!(!decoder.uses_hardware_decode());
            assert!(decoder.swap_to_software_after_stall().is_ok());
            assert_eq!(decoder.codec(), VideoCodec::Vp9);
        }
        #[cfg(not(any(feature = "dav1d", feature = "vpx")))]
        {
            // Without any software backend compiled in, try_new itself fails
            // for every codec; nothing GPU-free is assertable here.
        }
    }

    #[cfg(all(feature = "videotoolbox", any(target_os = "macos", target_os = "ios")))]
    #[test]
    fn stall_fallback_unsupported_for_hardware_only_codecs() {
        // H.264 has no software backend in this crate: even with VideoToolbox
        // available the stall fallback must report unsupported.
        if let Ok(decoder) = VideoDecoder::try_new(VideoCodec::H264) {
            assert!(!decoder.stall_fallback_supported());
        }
    }
}
