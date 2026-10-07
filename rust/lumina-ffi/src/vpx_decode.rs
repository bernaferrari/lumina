//! Instance-owned mobile decode. Apple hardware and software use the negotiated codec.

use crate::{
    engine::{SessionLease, ENGINE},
    LuminaFfiError, LuminaVideoFrame,
};
use lumina_decode::{DecodedPixelBuffer, VideoDecoder};
use parking_lot::Mutex;
use std::sync::Arc;

struct MobileDecoder(VideoDecoder);
// All decoder access is serialized; codec contexts never escape this mutex.
unsafe impl Send for MobileDecoder {}

#[derive(uniffi::Object)]
pub struct NativeMobileVideoDecoder {
    owner: SessionLease,
    decoder: Mutex<Option<MobileDecoder>>,
}

impl NativeMobileVideoDecoder {
    pub(crate) fn for_owner(owner: SessionLease) -> Result<Arc<Self>, LuminaFfiError> {
        let codec = ENGINE
            .lock()
            .with_session(&owner, |state| state.negotiated_caps.video_codec)
            .ok_or(LuminaFfiError::NotInitialized)?;
        let decoder = VideoDecoder::try_new(codec)
            .map_err(|error| LuminaFfiError::NegotiationFailed(error.to_string()))?;
        Ok(Arc::new(Self {
            owner,
            decoder: Mutex::new(Some(MobileDecoder(decoder))),
        }))
    }
}

#[uniffi::export]
impl NativeMobileVideoDecoder {
    pub fn decode(
        &self,
        payload: Vec<u8>,
        width: u32,
        height: u32,
        timestamp_us: u64,
        keyframe: bool,
    ) -> Result<Option<Arc<NativeMobileVideoFrame>>, LuminaFfiError> {
        validate_geometry(width, height)?;
        if payload.is_empty() || payload.len() > lumina_core::protocol::MAX_VIDEO_PAYLOAD_BYTES {
            return Err(LuminaFfiError::InvalidInput(
                "invalid encoded picture payload".into(),
            ));
        }
        if !ENGINE.lock().owns_session(&self.owner) {
            return Err(LuminaFfiError::NotInitialized);
        }
        let mut guard = self.decoder.lock();
        let decoder = &mut guard.as_mut().ok_or(LuminaFfiError::NotInitialized)?.0;
        let frame = if decoder.uses_hardware_decode() {
            decoder
                .decode_zero_copy(&payload, timestamp_us, width, height, keyframe)?
                .map(|frame| NativeMobileVideoFrame {
                    storage: Mutex::new(MobileFrameStorage::Hardware(frame)),
                })
        } else {
            decoder
                .decode(&payload, timestamp_us, width, height, keyframe)?
                .map(|frame| NativeMobileVideoFrame {
                    storage: Mutex::new(MobileFrameStorage::Software(LuminaVideoFrame {
                        width: frame.width,
                        height: frame.height,
                        timestamp_us: frame.timestamp_us,
                        stride: frame.width * 4,
                        data: frame.rgba,
                    })),
                })
        };
        if let Some(frame) = &frame {
            match &*frame.storage.lock() {
                MobileFrameStorage::Hardware(frame) => {
                    validate_geometry(frame.width, frame.height)?
                }
                MobileFrameStorage::Software(frame) => {
                    validate_geometry(frame.width, frame.height)?;
                    lumina_core::frame_layout::PackedRgba::new(
                        frame.width,
                        frame.height,
                        frame.stride,
                        &frame.data,
                    )?;
                }
            }
        }
        if !ENGINE.lock().owns_session(&self.owner) {
            return Err(LuminaFfiError::NotInitialized);
        }
        Ok(frame.map(Arc::new))
    }

    pub fn release(&self) {
        *self.decoder.lock() = None;
    }
}

fn validate_geometry(width: u32, height: u32) -> Result<(), LuminaFfiError> {
    let stride = width
        .checked_mul(4)
        .ok_or_else(|| LuminaFfiError::InvalidInput("Invalid picture dimensions.".into()))?;
    if width > 8192
        || height > 8192
        || lumina_core::frame_layout::FrameLayout::rgba(width, height, stride, usize::MAX).is_err()
    {
        return Err(LuminaFfiError::InvalidInput(
            "Invalid picture dimensions.".into(),
        ));
    }
    Ok(())
}

enum MobileFrameStorage {
    Hardware(DecodedPixelBuffer),
    Software(LuminaVideoFrame),
}
// Retained immutable CVPixelBuffers can cross threads. Reads and drop serialize here.
unsafe impl Send for MobileFrameStorage {}

/// Holds the CoreVideo retain until Swift has installed its own presentation retain.
#[derive(uniffi::Object)]
pub struct NativeMobileVideoFrame {
    storage: Mutex<MobileFrameStorage>,
}

#[uniffi::export]
impl NativeMobileVideoFrame {
    pub fn info(&self) -> LuminaVideoFrame {
        match &*self.storage.lock() {
            MobileFrameStorage::Hardware(frame) => LuminaVideoFrame {
                width: frame.width,
                height: frame.height,
                timestamp_us: frame.timestamp_us,
                stride: 0,
                data: Vec::new(),
            },
            MobileFrameStorage::Software(frame) => frame.clone(),
        }
    }

    /// Valid only while this frame object is retained. Never transfers ownership.
    pub fn pixel_buffer_address(&self) -> u64 {
        match &*self.storage.lock() {
            MobileFrameStorage::Hardware(frame) => frame.pixel_buffer_ptr() as usize as u64,
            MobileFrameStorage::Software(_) => 0,
        }
    }

    pub fn rgba_frame(&self) -> Result<LuminaVideoFrame, LuminaFfiError> {
        match &*self.storage.lock() {
            MobileFrameStorage::Hardware(frame) => {
                let (width, height, data) =
                    lumina_decode::copy_pixel_buffer_rgba(frame.pixel_buffer_ptr())
                        .ok_or(LuminaFfiError::ConnectionFailed)?;
                validate_geometry(width, height)?;
                lumina_core::frame_layout::PackedRgba::new(width, height, width * 4, &data)?;
                Ok(LuminaVideoFrame {
                    width,
                    height,
                    timestamp_us: frame.timestamp_us,
                    stride: width * 4,
                    data,
                })
            }
            MobileFrameStorage::Software(frame) => Ok(frame.clone()),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use lumina_capture::{CapturedFrame, PixelFormat};
    use lumina_core::capabilities::VideoCodec;
    use lumina_encode::{MotionMetrics, VideoEncoderConfig};

    fn capabilities(codec: VideoCodec) -> String {
        serde_json::to_string(&lumina_core::capabilities::CapabilitySet {
            video_codec: codec,
            ..Default::default()
        })
        .unwrap()
    }

    fn packets(color: [u8; 4]) -> Vec<lumina_encode::EncodedVideoFrame> {
        let mut encoder = lumina_encode::vpx::VpxEncoder::new(VideoEncoderConfig {
            codec: VideoCodec::Vp8,
            encode_width: 32,
            encode_height: 32,
            ..VideoEncoderConfig::default()
        })
        .unwrap();
        let motion = MotionMetrics {
            change_percentage: 0.0,
            luma_change_percentage: 0.0,
            motion_score: 0.0,
        };
        let mut result = Vec::new();
        for timestamp in [1_000, 17_000] {
            let frame = CapturedFrame::from_cpu_pixels(
                32,
                32,
                128,
                timestamp,
                color.repeat(32 * 32),
                PixelFormat::Rgba,
            );
            result.extend(encoder.encode(&frame, timestamp == 1_000, &motion).unwrap());
        }
        assert_eq!(result.len(), 2);
        assert!(result[0].is_keyframe);
        assert!(!result[1].is_keyframe);
        result
    }

    #[test]
    fn actual_mobile_decoder_retiring_owner_does_not_reset_another_viewer() {
        let _serial = crate::engine::lock_engine_tests();
        let red_owner = crate::NativeViewerSession::open(
            "mobile-red-owner".into(),
            None,
            capabilities(VideoCodec::Vp8),
        )
        .unwrap();
        let blue_owner = crate::NativeViewerSession::open(
            "mobile-blue-owner".into(),
            None,
            capabilities(VideoCodec::Vp8),
        )
        .unwrap();
        let red_decoder = red_owner.create_mobile_video_decoder().unwrap();
        let blue_decoder = blue_owner.create_mobile_video_decoder().unwrap();
        let red = packets([255, 0, 0, 255]);
        let blue = packets([0, 0, 255, 255]);
        red_decoder
            .decode(red[0].data.clone(), 32, 32, 1_000, true)
            .unwrap()
            .unwrap();
        blue_decoder
            .decode(blue[0].data.clone(), 32, 32, 1_000, true)
            .unwrap()
            .unwrap();
        let next_red = red_decoder
            .decode(red[1].data.clone(), 32, 32, 17_000, false)
            .unwrap()
            .unwrap()
            .info();
        assert!(
            next_red.data[0] > next_red.data[2],
            "A second viewer replaced the first viewer's VP8 reference picture"
        );
        // The first viewer's production teardown must preserve the second
        // viewer's live interframe context, without requiring a new keyframe.
        red_decoder.release();
        red_owner.disconnect().unwrap();
        let next_blue = blue_decoder
            .decode(blue[1].data.clone(), 32, 32, 17_000, false)
            .unwrap();
        assert!(
            next_blue.is_some(),
            "Retiring one viewer reset another viewer's active decoder"
        );
        assert!(matches!(
            red_decoder.decode(red[0].data.clone(), 32, 32, 30_000, true),
            Err(LuminaFfiError::NotInitialized)
        ));
        blue_decoder.release();
        blue_owner.disconnect().unwrap();
    }
    #[test]
    fn owned_decoder_rejects_oversized_wire_payload_and_frame_budget_before_backend() {
        let _serial = crate::engine::lock_engine_tests();
        let owner = crate::NativeViewerSession::open(
            "mobile-bounds".into(),
            None,
            capabilities(VideoCodec::Vp8),
        )
        .unwrap();
        let decoder = owner.create_mobile_video_decoder().unwrap();
        for (width, height) in [(0, 64), (64, 0), (8192, 8192), (u32::MAX, 64)] {
            assert!(matches!(
                decoder.decode(vec![1], width, height, 1, true),
                Err(LuminaFfiError::InvalidInput(_))
            ));
        }
        assert!(matches!(
            decoder.decode(
                vec![0; lumina_core::protocol::MAX_VIDEO_PAYLOAD_BYTES + 1],
                64,
                64,
                1,
                true
            ),
            Err(LuminaFfiError::InvalidInput(_))
        ));
        assert!(decoder.decode(Vec::new(), 64, 64, 1, true).is_err());
        decoder.release();
        owner.disconnect().unwrap();
    }

    // Tiny deterministic Annex B fixtures: 64x64 gray, real x264/x265 keyframes,
    // with encoder metadata SEI removed. Decoder tests do not invoke ffmpeg.
    #[cfg(any(target_os = "macos", target_os = "ios"))]
    const H264_GRAY_KEYFRAME: &[u8] = &[
        0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0xc0, 0x0a, 0xd9, 0x04, 0x26, 0xc0, 0x44, 0x00, 0x00,
        0x03, 0x00, 0x04, 0x00, 0x00, 0x03, 0x00, 0xca, 0x3c, 0x48, 0x99, 0x20, 0x00, 0x00, 0x00,
        0x01, 0x68, 0xcb, 0x83, 0xcb, 0x20, 0x00, 0x00, 0x01, 0x65, 0x88, 0x84, 0x04, 0xbc, 0x98,
        0xa0, 0x00, 0x20, 0x2f, 0x27, 0x27, 0x27, 0x5d, 0x75, 0xd7, 0x5d, 0x75, 0xd7, 0x5d, 0x75,
        0xd7, 0x80,
    ];
    #[cfg(any(target_os = "macos", target_os = "ios"))]
    const H265_GRAY_KEYFRAME: &[u8] = &[
        0x00, 0x00, 0x00, 0x01, 0x40, 0x01, 0x0c, 0x01, 0xff, 0xff, 0x01, 0x60, 0x00, 0x00, 0x03,
        0x00, 0x90, 0x00, 0x00, 0x03, 0x00, 0x00, 0x03, 0x00, 0x1e, 0x95, 0x98, 0x09, 0x00, 0x00,
        0x00, 0x01, 0x42, 0x01, 0x01, 0x01, 0x60, 0x00, 0x00, 0x03, 0x00, 0x90, 0x00, 0x00, 0x03,
        0x00, 0x00, 0x03, 0x00, 0x1e, 0xa0, 0x20, 0x81, 0x05, 0x96, 0x56, 0x69, 0x24, 0xca, 0xf0,
        0x16, 0x80, 0x80, 0x00, 0x00, 0x03, 0x00, 0x80, 0x00, 0x00, 0x0c, 0x84, 0x00, 0x00, 0x00,
        0x01, 0x44, 0x01, 0xc1, 0x72, 0xb4, 0x22, 0x40, 0x00, 0x00, 0x01, 0x28, 0x01, 0xaf, 0x1d,
        0x80, 0xf7, 0x01, 0x5b, 0xd6, 0xbe, 0xcc, 0xf0,
    ];

    #[cfg(any(target_os = "macos", target_os = "ios"))]
    #[test]
    fn owned_apple_mobile_decoder_preserves_h264_hevc_codec_pts_and_retained_frame() {
        let _serial = crate::engine::lock_engine_tests();
        let timestamp_us = 1_790_000_000_000_123;
        for (codec, payload) in [("H264", H264_GRAY_KEYFRAME), ("H265", H265_GRAY_KEYFRAME)] {
            let owner = crate::NativeViewerSession::open(
                format!("mobile-apple-{codec}"),
                None,
                capabilities(if codec == "H264" {
                    VideoCodec::H264
                } else {
                    VideoCodec::H265
                }),
            )
            .unwrap();
            let decoder = owner.create_mobile_video_decoder().unwrap();
            let frame = decoder
                .decode(payload.to_vec(), 64, 64, timestamp_us, true)
                .unwrap()
                .expect("The negotiated Apple codec produced no picture");
            assert_ne!(
                frame.pixel_buffer_address(),
                0,
                "Apple mobile decode lost its retained GPU picture"
            );
            let info = frame.info();
            assert_eq!(
                (info.width, info.height, info.timestamp_us),
                (64, 64, timestamp_us)
            );
            assert!(info.data.is_empty());
            decoder.release();
            owner.disconnect().unwrap();
            let rgba = frame.rgba_frame().unwrap();
            assert_eq!(rgba.data.len(), 64 * 64 * 4);
            assert_eq!(rgba.timestamp_us, timestamp_us);
            assert!(
                (90..180).contains(&rgba.data[0]),
                "Retained decoded frame was not the encoded gray picture"
            );
        }
    }
}
