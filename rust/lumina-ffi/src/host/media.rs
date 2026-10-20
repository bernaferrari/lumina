//! The application publishes readiness only after its selected encoder starts.
use super::*;
use lumina_core::capabilities::VideoCodec;

#[derive(Clone, Copy)]
pub(super) struct HostVideoReady {
    pub(super) codec: VideoCodec,
    pub(super) limits: HostStreamConfig,
}

#[uniffi::export]
pub fn configure_host_video(
    codec: String,
    max_width: u32,
    max_height: u32,
    bitrate_kbps: u32,
    max_fps: u32,
) -> Result<(), LuminaFfiError> {
    let normalized = codec.to_ascii_uppercase();
    let normalized = if normalized == "HEVC" {
        "H265"
    } else {
        normalized.as_str()
    };
    let codec: VideoCodec =
        serde_json::from_value(serde_json::Value::String(normalized.to_owned()))
            .map_err(|_| LuminaFfiError::InvalidInput("Unsupported screen encoder.".into()))?;
    let stride = max_width
        .checked_mul(4)
        .ok_or_else(|| LuminaFfiError::InvalidInput("Invalid screen dimensions.".into()))?;
    if !(320..=8192).contains(&max_width)
        || !(240..=8192).contains(&max_height)
        || !(1_000..=200_000).contains(&bitrate_kbps)
        || !(1..=240).contains(&max_fps)
        || lumina_core::frame_layout::FrameLayout::rgba(max_width, max_height, stride, usize::MAX)
            .is_err()
    {
        return Err(LuminaFfiError::InvalidInput(
            "Choose supported screen sharing settings.".into(),
        ));
    }
    let mut state = HOST.lock();
    if !state.running.load(Ordering::SeqCst) {
        return Err(LuminaFfiError::NotInitialized);
    }
    if state.host_grant.is_some() || state.session.is_some() {
        return Err(LuminaFfiError::AlreadyConnected);
    }
    let limits = HostStreamConfig {
        max_width,
        max_height,
        bitrate_kbps,
        max_fps,
    };
    state.video_ready = Some(HostVideoReady { codec, limits });
    state.apply_stream_config(max_width, max_height, bitrate_kbps, max_fps);
    Ok(())
}

/// Immutable descriptor published only after the application's encoder starts.
#[cfg(feature = "webrtc")]
pub(crate) fn host_video_readiness(
) -> Result<(VideoCodec, lumina_core::control::StreamConfigPayload), LuminaFfiError> {
    let state = HOST.lock();
    if !state.running.load(Ordering::SeqCst) {
        return Err(LuminaFfiError::NotInitialized);
    }
    let ready = state
        .video_ready
        .ok_or_else(|| LuminaFfiError::NegotiationFailed("Screen sharing isn't ready.".into()))?;
    Ok((
        ready.codec,
        lumina_core::control::StreamConfigPayload {
            max_width: ready.limits.max_width,
            max_height: ready.limits.max_height,
            bitrate_kbps: ready.limits.bitrate_kbps,
            max_fps: ready.limits.max_fps,
            color_space: "SRGB".into(),
        },
    ))
}

/// Apply only the immutable authority that negotiated this capture profile.
#[cfg(feature = "webrtc")]
pub(crate) fn host_apply_granted_stream_config(
    grant: &HostGrantSnapshot,
    profile: &lumina_core::control::StreamConfigPayload,
) -> Result<(), LuminaFfiError> {
    let state = HOST.lock();
    if !state.owns_grant(grant) {
        return Err(LuminaFfiError::AuthFailed);
    }
    state.apply_stream_config(
        profile.max_width,
        profile.max_height,
        profile.bitrate_kbps,
        profile.max_fps,
    );
    Ok(())
}
