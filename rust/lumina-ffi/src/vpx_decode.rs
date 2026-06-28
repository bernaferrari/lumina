//! Software VP8/VP9 decode for mobile viewers (`mobile-vpx-decode` feature).

use lumina_core::capabilities::VideoCodec;
use lumina_decode::VideoDecoder;
use parking_lot::Mutex;

use crate::types::LuminaVideoFrame;

struct MobileVpxDecoder(VideoDecoder);

// libvpx contexts are raw pointers; all access is serialized by the mutex.
unsafe impl Send for MobileVpxDecoder {}

static MOBILE_VPX_DECODER: std::sync::LazyLock<Mutex<Option<MobileVpxDecoder>>> =
    std::sync::LazyLock::new(|| Mutex::new(None));

#[uniffi::export]
pub fn decode_vpx_frame(
    codec: String,
    payload: Vec<u8>,
    timestamp_us: u64,
) -> Option<LuminaVideoFrame> {
    let video_codec = match codec.to_ascii_uppercase().as_str() {
        "VP8" => VideoCodec::Vp8,
        "VP9" => VideoCodec::Vp9,
        _ => return None,
    };

    let mut guard = MOBILE_VPX_DECODER.lock();
    if guard.as_ref().map(|slot| slot.0.codec()) != Some(video_codec) {
        let Ok(decoder) = VideoDecoder::try_new(video_codec) else {
            return None;
        };
        *guard = Some(MobileVpxDecoder(decoder));
    }
    let decoder = match guard.as_mut() {
        // Guaranteed `Some`: the codec (re)initialization above always stores one.
        Some(slot) => &mut slot.0,
        None => return None,
    };

    let decoded = decoder.decode_packet(&payload, timestamp_us).ok()??;
    let stride = decoded.width.checked_mul(4)?;
    Some(LuminaVideoFrame {
        width: decoded.width,
        height: decoded.height,
        timestamp_us: decoded.timestamp_us,
        data: decoded.rgba,
        stride,
    })
}

#[uniffi::export]
pub fn release_vpx_decoder() {
    *MOBILE_VPX_DECODER.lock() = None;
}
