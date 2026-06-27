use lumina_capture::{CapturedFrame, PixelFormat};
use lumina_core::capabilities::VideoCodec;
use lumina_core::error::{LuminaError, Result};

#[cfg(feature = "vpx")]
use crate::vpx::VpxDecoder;

#[cfg(feature = "videotoolbox")]
use crate::videotoolbox::VideoToolboxDecoder;

#[derive(Debug, Clone)]
pub struct DecodedFrame {
    pub width: u32,
    pub height: u32,
    pub timestamp_us: u64,
    pub rgba: Vec<u8>,
}

enum DecoderBackend {
    #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
    VideoToolbox(VideoToolboxDecoder),
    #[cfg(feature = "dav1d")]
    Av1(dav1d::Decoder),
    #[cfg(feature = "vpx")]
    Vpx(VpxDecoder),
}

pub struct VideoDecoder {
    codec: VideoCodec,
    backend: Option<DecoderBackend>,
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
            other => {
                return Err(LuminaError::Codec(format!(
                    "unsupported Lumina video codec: {other:?}"
                )));
            }
        };

        Ok(Self {
            codec,
            backend,
            rgba_buffer: Vec::new(),
            vt_dimensions: None,
        })
    }

    pub fn codec(&self) -> VideoCodec {
        self.codec
    }

    pub fn uses_hardware_decode(&self) -> bool {
        #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
        {
            matches!(self.backend, Some(DecoderBackend::VideoToolbox(_)))
        }
        #[cfg(not(all(feature = "videotoolbox", target_os = "macos")))]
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

        #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
        if let Some(DecoderBackend::VideoToolbox(decoder)) = &mut self.backend {
            match decoder.decode(payload, timestamp_us, _keyframe)? {
                Some(frame) => return Ok(Some(frame)),
                None if _keyframe => {
                    tracing::warn!(
                        "VideoToolbox {:?} decode failed on keyframe; falling back to software",
                        self.codec
                    );
                    self.backend = Self::software_backend_for(self.codec)?;
                    self.vt_dimensions = None;
                }
                None => return Ok(None),
            }
        }

        let Some(backend) = &mut self.backend else {
            return Err(LuminaError::Codec("decoder not initialized".into()));
        };

        match backend {
            #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
            DecoderBackend::VideoToolbox(_) => Ok(None),
            #[cfg(feature = "dav1d")]
            DecoderBackend::Av1(decoder) => {
                decode_dav1d(decoder, &mut self.rgba_buffer, payload, timestamp_us)
            }
            #[cfg(feature = "vpx")]
            DecoderBackend::Vpx(decoder) => decoder.decode(payload, timestamp_us, &mut self.rgba_buffer),
        }
    }

    /// Backward-compatible decode without explicit dimensions (software paths only).
    pub fn decode_packet(&mut self, payload: &[u8], timestamp_us: u64) -> Result<Option<DecodedFrame>> {
        self.decode(payload, timestamp_us, 0, 0, true)
    }

    pub fn to_captured(&self, decoded: &DecodedFrame) -> CapturedFrame {
        CapturedFrame {
            width: decoded.width,
            height: decoded.height,
            stride: decoded.width * 4,
            timestamp_us: decoded.timestamp_us,
            data: decoded.rgba.clone(),
            format: PixelFormat::Rgba,
        }
    }

    fn ensure_vt_backend(&mut self, width: u32, height: u32) -> Result<()> {
        #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
        {
            let Some(DecoderBackend::VideoToolbox(decoder)) = &mut self.backend else {
                return Ok(());
            };
            if width == 0 || height == 0 {
                return Ok(());
            }
            if self.vt_dimensions == Some((width, height)) {
                return Ok(());
            }
            decoder.ensure_dimensions(width, height)?;
            self.vt_dimensions = Some((width, height));
        }
        #[cfg(not(all(feature = "videotoolbox", target_os = "macos")))]
        {
            let _ = (width, height);
        }
        Ok(())
    }

    fn try_av1_backend() -> Result<Option<DecoderBackend>> {
        #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
        if VideoToolboxDecoder::available(VideoCodec::Av1) {
            if let Ok(decoder) = VideoToolboxDecoder::new(VideoCodec::Av1, 0, 0) {
                return Ok(Some(DecoderBackend::VideoToolbox(decoder)));
            }
            tracing::warn!("VideoToolbox AV1 init failed; falling back to dav1d");
        }
        Self::try_av1_software_backend()
    }

    fn try_vp9_backend() -> Result<Option<DecoderBackend>> {
        #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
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

    #[allow(dead_code)] // invoked only under the `videotoolbox` feature (HW decode fallback)
    fn software_backend_for(codec: VideoCodec) -> Result<Option<DecoderBackend>> {
        match codec {
            VideoCodec::Av1 => Self::try_av1_software_backend(),
            VideoCodec::Vp9 => Self::try_vp9_software_backend(),
            VideoCodec::Vp8 => Self::try_vp8_backend(),
            other => Err(LuminaError::Codec(format!(
                "unsupported Lumina video codec: {other:?}"
            ))),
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

#[cfg(feature = "dav1d")]
fn decode_dav1d(
    decoder: &mut dav1d::Decoder,
    rgba_buffer: &mut Vec<u8>,
    payload: &[u8],
    timestamp_us: u64,
) -> Result<Option<DecodedFrame>> {
    use dav1d::{Error as Dav1dError, PlanarImageComponent};

    let pts = i64::try_from(timestamp_us).unwrap_or(i64::MAX);
    let owned = payload.to_vec();
    match decoder.send_data(owned, None, Some(pts), None) {
        Ok(()) => {}
        Err(Dav1dError::Again) => {}
        Err(error) => return Err(LuminaError::Codec(error.to_string())),
    }

    match decoder.get_picture() {
        Ok(picture) => {
            let width = picture.width();
            let height = picture.height();
            let y_stride = usize::try_from(picture.stride(PlanarImageComponent::Y))
                .map_err(|_| LuminaError::Codec("y stride overflow".into()))?;
            let uv_stride = usize::try_from(picture.stride(PlanarImageComponent::U))
                .map_err(|_| LuminaError::Codec("uv stride overflow".into()))?;

            let y_plane = picture.plane(PlanarImageComponent::Y);
            let u_plane = picture.plane(PlanarImageComponent::U);
            let v_plane = picture.plane(PlanarImageComponent::V);

            let needed = usize::try_from(u64::from(width) * u64::from(height) * 4)
                .map_err(|_| LuminaError::Codec("rgba buffer overflow".into()))?;
            rgba_buffer.resize(needed, 0);
            yuv420_to_rgba_into(
                y_plane.as_ref(),
                u_plane.as_ref(),
                v_plane.as_ref(),
                y_stride,
                uv_stride,
                width,
                height,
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

#[allow(clippy::too_many_arguments)]
pub(crate) fn yuv420_to_rgba_into(
    y_plane: &[u8],
    u_plane: &[u8],
    v_plane: &[u8],
    y_stride: usize,
    uv_stride: usize,
    width: u32,
    height: u32,
    rgba: &mut [u8],
) -> Result<()> {
    for y in 0..height {
        for x in 0..width {
            let y_index = usize::try_from(y)
                .unwrap_or(usize::MAX)
                .saturating_mul(y_stride)
                .saturating_add(usize::try_from(x).unwrap_or(usize::MAX));
            let uv_index = usize::try_from(y / 2)
                .unwrap_or(usize::MAX)
                .saturating_mul(uv_stride)
                .saturating_add(usize::try_from(x / 2).unwrap_or(usize::MAX));
            if y_index >= y_plane.len() || uv_index >= u_plane.len() || uv_index >= v_plane.len() {
                continue;
            }
            let y_val = i32::from(y_plane[y_index]);
            let u_val = i32::from(u_plane[uv_index]) - 128;
            let v_val = i32::from(v_plane[uv_index]) - 128;

            let r = clamp_u8(y_val + ((1436 * v_val) >> 10));
            let g = clamp_u8(y_val - ((352 * u_val + 731 * v_val) >> 10));
            let b = clamp_u8(y_val + ((1814 * u_val) >> 10));

            let Some(offset) = pixel_offset(width * 4, x, y) else {
                continue;
            };
            rgba[offset] = r;
            rgba[offset + 1] = g;
            rgba[offset + 2] = b;
            rgba[offset + 3] = 255;
        }
    }
    Ok(())
}

fn clamp_u8(value: i32) -> u8 {
    u8::try_from(value.clamp(0, 255)).unwrap_or(0)
}

fn pixel_offset(stride: u32, x: u32, y: u32) -> Option<usize> {
    let byte_offset = u64::from(y) * u64::from(stride) + u64::from(x) * 4;
    usize::try_from(byte_offset).ok()
}

#[cfg(test)]
mod tests {
    use super::*;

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
    fn rejects_h264() {
        let decoder = VideoDecoder::try_new(VideoCodec::H264);
        assert!(decoder.is_err());
    }

    #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
    #[test]
    fn macos_av1_prefers_videotoolbox_when_available() {
        let decoder = VideoDecoder::try_new(VideoCodec::Av1).expect("decoder");
        if crate::videotoolbox::VideoToolboxDecoder::available(VideoCodec::Av1) {
            assert!(decoder.uses_hardware_decode());
        }
    }
}