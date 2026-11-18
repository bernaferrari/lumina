//! Explicit media intent after authentication; no timeout-based protocol fallback.
use crate::{handshake::HandshakeIo, quic::ControlStream};
use lumina_core::capabilities::VideoCodec;
use lumina_core::control::{
    ControlMessage, MSG_SESSION_OPEN, MSG_SESSION_OPEN_ACK, SESSION_FEATURE_CLIPBOARD_PARTS,
    SESSION_FEATURE_CODEC_REPORT, SESSION_FEATURE_COMPANION_DEFLATE, SESSION_FEATURE_CONTROL_ONLY,
    SESSION_FEATURE_FILE_TRANSFER_STATUS, SESSION_FEATURE_REMOTE_CURSOR, SESSION_FEATURE_VIDEO,
    SESSION_FEATURE_VIDEO_DATAGRAMS, SESSION_FEATURE_VIDEO_PROFILE, SESSION_FEATURE_VIDEO_RECEIPTS,
    SESSION_INTENT_MAX_BYTES, SESSION_INTENT_MAX_FEATURE_NAME_LENGTH, SESSION_INTENT_MAX_FEATURES,
    SESSION_PROTOCOL_VERSION, SESSION_UNSUPPORTED_VERSION_CODE,
    SESSION_UNSUPPORTED_VERSION_MESSAGE, SessionOpenAckPayload, SessionOpenPayload,
    StreamConfigPayload,
};
use lumina_core::error::{LuminaError, Result};

/// Authenticated whole-message transport and its actual negotiated extensions.
/// Media intent uses one parser/ACK contract across direct and relayed sessions.
pub trait SessionIntentIo: HandshakeIo {
    fn crypto_enabled(&self) -> bool;
    fn supports_clipboard_parts(&self) -> bool {
        false
    }
    fn enable_clipboard_parts(&mut self) -> Result<()> {
        Err(LuminaError::Transport(
            "transport cannot enable clipboard parts".into(),
        ))
    }
    fn supports_file_transfer_status(&self) -> bool {
        false
    }
    fn enable_file_transfer_status(&mut self) -> Result<()> {
        Err(LuminaError::Transport(
            "transport cannot enable file status".into(),
        ))
    }
    fn supports_companion_deflate(&self) -> bool {
        false
    }
    fn supports_video_receipts(&self) -> bool {
        false
    }
    fn supports_video_datagrams(&self) -> bool {
        false
    }
    fn enable_companion_deflate(&mut self) -> Result<()> {
        Err(LuminaError::Transport(
            "transport cannot enable compressed replies".into(),
        ))
    }
    fn enable_video_receipts(&mut self) -> Result<()> {
        Err(LuminaError::Transport(
            "transport cannot enable video receipts".into(),
        ))
    }
    fn enable_video_datagrams(&mut self) -> Result<()> {
        Err(LuminaError::Transport(
            "transport cannot enable video datagrams".into(),
        ))
    }
}

impl SessionIntentIo for ControlStream {
    fn supports_file_transfer_status(&self) -> bool {
        ControlStream::supports_file_transfer_status(self)
    }
    fn enable_file_transfer_status(&mut self) -> Result<()> {
        ControlStream::enable_file_transfer_status(self)
    }
    fn crypto_enabled(&self) -> bool {
        ControlStream::crypto_enabled(self)
    }
    fn supports_companion_deflate(&self) -> bool {
        true
    }
    fn supports_video_receipts(&self) -> bool {
        ControlStream::supports_video_receipts(self)
    }
    fn supports_video_datagrams(&self) -> bool {
        ControlStream::supports_video_datagrams(self)
    }
    fn enable_companion_deflate(&mut self) -> Result<()> {
        ControlStream::enable_companion_deflate(self)
    }
    fn enable_video_receipts(&mut self) -> Result<()> {
        ControlStream::enable_video_receipts(self)
    }
    fn enable_video_datagrams(&mut self) -> Result<()> {
        ControlStream::enable_video_datagrams(self)
    }
}

#[cfg(feature = "webrtc")]
impl SessionIntentIo for crate::handshake::WebRtcHandshakeIo<'_> {
    fn supports_clipboard_parts(&self) -> bool {
        true
    }
    fn enable_clipboard_parts(&mut self) -> Result<()> {
        self.connection.enable_clipboard_parts()
    }
    fn supports_file_transfer_status(&self) -> bool {
        true
    }
    fn enable_file_transfer_status(&mut self) -> Result<()> {
        self.connection.enable_file_transfer_status()
    }
    fn crypto_enabled(&self) -> bool {
        self.connection.control_crypto_enabled()
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum IntentError {
    WrongMessage,
    PayloadTooLarge,
    Malformed,
    UnsupportedVersion(i32),
    FeatureLimit,
    InvalidFeature,
    InvalidMode,
    ConflictingMode,
    InvalidProfile,
}

impl IntentError {
    fn message(self) -> &'static str {
        match self {
            Self::InvalidProfile => "video profile is outside the supported bounds",
            Self::WrongMessage => "session intent message kind is invalid",
            Self::PayloadTooLarge => "session intent payload exceeds the protocol size limit",
            Self::Malformed => "session intent is not a valid supported payload",
            Self::UnsupportedVersion(_) => SESSION_UNSUPPORTED_VERSION_MESSAGE,
            Self::FeatureLimit => "session intent contains too many features",
            Self::InvalidFeature => "session intent contains an invalid feature name",
            Self::InvalidMode => "session intent must select exactly one control or video mode",
            Self::ConflictingMode => "session intent contains conflicting video and feature values",
        }
    }

    fn into_lumina(self) -> LuminaError {
        LuminaError::Transport(self.message().into())
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct ParsedIntent {
    payload: SessionOpenPayload,
    video: bool,
    legacy: bool,
}

fn validate_payload(payload: SessionOpenPayload) -> std::result::Result<ParsedIntent, IntentError> {
    let version = payload.protocol_version.unwrap_or(SESSION_PROTOCOL_VERSION);
    if version != SESSION_PROTOCOL_VERSION {
        return Err(IntentError::UnsupportedVersion(version));
    }
    if payload.features.len() > SESSION_INTENT_MAX_FEATURES {
        return Err(IntentError::FeatureLimit);
    }

    let mut has_control_only = false;
    let mut has_video = false;
    for feature in &payload.features {
        if feature.is_empty() || feature.chars().count() > SESSION_INTENT_MAX_FEATURE_NAME_LENGTH {
            return Err(IntentError::InvalidFeature);
        }
        match feature.as_str() {
            SESSION_FEATURE_CONTROL_ONLY => has_control_only = true,
            SESSION_FEATURE_VIDEO => has_video = true,
            // Unknown optional features are intentionally ignored.
            _ => {}
        }
    }
    if has_control_only && has_video {
        return Err(IntentError::InvalidMode);
    }

    let video = match payload.video {
        Some(video) => {
            if (has_video && !video) || (has_control_only && video) {
                return Err(IntentError::ConflictingMode);
            }
            video
        }
        None if has_video => true,
        None if has_control_only => false,
        None => return Err(IntentError::InvalidMode),
    };

    if let Some(profile) = &payload.video_profile
        && (!video
            || !payload
                .features
                .iter()
                .any(|feature| feature == SESSION_FEATURE_VIDEO_PROFILE)
            || !valid_profile(profile))
    {
        return Err(IntentError::InvalidProfile);
    }
    Ok(ParsedIntent {
        legacy: payload.protocol_version.is_none()
            && payload.features.is_empty()
            && payload.video.is_some(),
        payload,
        video,
    })
}

fn valid_profile(profile: &StreamConfigPayload) -> bool {
    (320..=16_384).contains(&profile.max_width)
        && (240..=16_384).contains(&profile.max_height)
        && (1..=240).contains(&profile.max_fps)
        && (1_000..=200_000).contains(&profile.bitrate_kbps)
        && profile.color_space.eq_ignore_ascii_case("SRGB")
}

fn bounded_profile(
    request: &StreamConfigPayload,
    limit: &StreamConfigPayload,
) -> StreamConfigPayload {
    StreamConfigPayload {
        max_width: request.max_width.min(limit.max_width),
        max_height: request.max_height.min(limit.max_height),
        max_fps: request.max_fps.min(limit.max_fps),
        bitrate_kbps: request.bitrate_kbps.min(limit.bitrate_kbps),
        color_space: "SRGB".into(),
    }
}

fn intent(
    message: &ControlMessage,
    expected: u8,
) -> std::result::Result<ParsedIntent, IntentError> {
    if message.kind != expected {
        return Err(IntentError::WrongMessage);
    }
    if message.payload.len() > SESSION_INTENT_MAX_BYTES {
        return Err(IntentError::PayloadTooLarge);
    }
    let payload: SessionOpenPayload =
        serde_json::from_slice(&message.payload).map_err(|_| IntentError::Malformed)?;
    validate_payload(payload)
}

pub async fn client(stream: &mut dyn SessionIntentIo, video: bool) -> Result<()> {
    client_versioned(stream, video).await
}

/// Send the versioned session-intent shape when both peers support LF-10.
pub async fn client_versioned(stream: &mut dyn SessionIntentIo, video: bool) -> Result<()> {
    let mut payload = SessionOpenPayload::versioned(video);
    if stream.supports_file_transfer_status() {
        payload
            .features
            .push(SESSION_FEATURE_FILE_TRANSFER_STATUS.into());
    }
    if stream.supports_clipboard_parts() {
        payload
            .features
            .push(SESSION_FEATURE_CLIPBOARD_PARTS.into());
    }
    if video && stream.supports_video_receipts() {
        payload
            .features
            .push(SESSION_FEATURE_VIDEO_RECEIPTS.to_owned());
    }
    if stream.supports_companion_deflate() {
        payload
            .features
            .push(SESSION_FEATURE_COMPANION_DEFLATE.to_owned());
    }
    client_with_payload(stream, payload).await
}

pub async fn client_with_payload(
    stream: &mut dyn SessionIntentIo,
    payload: SessionOpenPayload,
) -> Result<()> {
    client_with_payload_ack(stream, payload).await.map(|_| ())
}

/// Ask an authenticated host which codec its active encoder will actually send.
/// A host that cannot report this must be updated before a native video session
/// can safely select a decoder.
pub async fn client_with_host_codec(stream: &mut dyn SessionIntentIo) -> Result<VideoCodec> {
    client_with_codec_features(stream, false, None)
        .await
        .map(|(codec, _, _)| codec)
}

pub async fn client_with_cursor_and_codec(
    stream: &mut dyn SessionIntentIo,
) -> Result<(VideoCodec, bool)> {
    client_with_codec_features(stream, true, None)
        .await
        .map(|(codec, cursor, _)| (codec, cursor))
}

pub async fn client_with_cursor_codec_and_profile(
    stream: &mut dyn SessionIntentIo,
    profile: StreamConfigPayload,
) -> Result<(VideoCodec, bool, StreamConfigPayload)> {
    let (codec, cursor, accepted) = client_with_codec_features(stream, true, Some(profile)).await?;
    let profile = accepted.ok_or_else(|| {
        LuminaError::NegotiationFailed(
            "Update Lumina on the other computer to use these video settings.".into(),
        )
    })?;
    Ok((codec, cursor, profile))
}

async fn client_with_codec_features(
    stream: &mut dyn SessionIntentIo,
    cursor: bool,
    profile: Option<StreamConfigPayload>,
) -> Result<(VideoCodec, bool, Option<StreamConfigPayload>)> {
    let mut payload = SessionOpenPayload::versioned(true);
    if stream.supports_file_transfer_status() {
        payload
            .features
            .push(SESSION_FEATURE_FILE_TRANSFER_STATUS.into());
    }
    if stream.supports_clipboard_parts() {
        payload
            .features
            .push(SESSION_FEATURE_CLIPBOARD_PARTS.into());
    }
    if stream.supports_video_datagrams() {
        payload
            .features
            .push(SESSION_FEATURE_VIDEO_DATAGRAMS.to_owned());
    }
    if stream.supports_video_receipts() {
        payload
            .features
            .push(SESSION_FEATURE_VIDEO_RECEIPTS.to_owned());
    }
    if stream.supports_companion_deflate() {
        payload
            .features
            .push(SESSION_FEATURE_COMPANION_DEFLATE.to_owned());
    }
    if cursor {
        payload
            .features
            .push(SESSION_FEATURE_REMOTE_CURSOR.to_owned());
    }
    payload
        .features
        .push(SESSION_FEATURE_CODEC_REPORT.to_owned());
    if profile.is_some() {
        payload
            .features
            .push(SESSION_FEATURE_VIDEO_PROFILE.to_owned());
        payload.video_profile = profile.clone();
    }
    let ack = client_with_payload_ack(stream, payload).await?;
    if !ack
        .features
        .iter()
        .any(|feature| feature == SESSION_FEATURE_CODEC_REPORT)
    {
        return Err(LuminaError::NegotiationFailed(
            "host does not report its video codec; update the host".into(),
        ));
    }
    let cursor = ack
        .features
        .iter()
        .any(|f| f == SESSION_FEATURE_REMOTE_CURSOR);
    if let Some(requested) = &profile {
        let accepted = ack.video_profile.as_ref().ok_or_else(|| {
            LuminaError::NegotiationFailed(
                "Update Lumina on the other computer to use these video settings.".into(),
            )
        })?;
        if !ack
            .features
            .iter()
            .any(|feature| feature == SESSION_FEATURE_VIDEO_PROFILE)
            || !valid_profile(accepted)
            || accepted.max_width > requested.max_width
            || accepted.max_height > requested.max_height
            || accepted.max_fps > requested.max_fps
            || accepted.bitrate_kbps > requested.bitrate_kbps
        {
            return Err(LuminaError::NegotiationFailed(
                "The computer returned unsupported video settings.".into(),
            ));
        }
    }
    ack.video_codec
        .map(|codec| (codec, cursor, ack.video_profile))
        .ok_or_else(|| {
            LuminaError::NegotiationFailed("host omitted its selected video codec".into())
        })
}

async fn client_with_payload_ack(
    stream: &mut dyn SessionIntentIo,
    payload: SessionOpenPayload,
) -> Result<SessionOpenAckPayload> {
    if !stream.crypto_enabled() {
        return Err(LuminaError::Auth(
            "session intent requires authentication".into(),
        ));
    }
    let requested = validate_payload(payload.clone()).map_err(IntentError::into_lumina)?;
    let encoded = encode_payload(&payload)?;
    stream
        .send_msg(&ControlMessage {
            kind: MSG_SESSION_OPEN,
            payload: encoded,
        })
        .await?;
    let ack = tokio::time::timeout(std::time::Duration::from_secs(3), stream.recv_msg())
        .await
        .map_err(|_| {
            LuminaError::Transport(
                "session negotiation timed out; update host and viewer together".into(),
            )
        })??;
    let ack = parse_ack(&ack)?;
    if let Some(error) = ack.error.as_ref() {
        if error.code == SESSION_UNSUPPORTED_VERSION_CODE {
            return Err(LuminaError::Transport(
                SESSION_UNSUPPORTED_VERSION_MESSAGE.into(),
            ));
        }
        return Err(LuminaError::Transport(
            "host rejected the session intent".into(),
        ));
    }
    let acknowledged = validate_payload(ack.as_intent()).map_err(IntentError::into_lumina)?;
    if acknowledged.video != requested.video {
        return Err(LuminaError::Transport(
            "host acknowledged a different media mode".into(),
        ));
    }
    if stream.supports_clipboard_parts()
        && requested
            .payload
            .features
            .iter()
            .any(|f| f == SESSION_FEATURE_CLIPBOARD_PARTS)
        && ack
            .features
            .iter()
            .any(|f| f == SESSION_FEATURE_CLIPBOARD_PARTS)
    {
        stream.enable_clipboard_parts()?;
    }
    if requested
        .payload
        .features
        .iter()
        .any(|f| f == SESSION_FEATURE_FILE_TRANSFER_STATUS)
        && ack
            .features
            .iter()
            .any(|f| f == SESSION_FEATURE_FILE_TRANSFER_STATUS)
    {
        stream.enable_file_transfer_status()?;
    }
    if requested
        .payload
        .features
        .iter()
        .any(|f| f == SESSION_FEATURE_COMPANION_DEFLATE)
        && ack
            .features
            .iter()
            .any(|f| f == SESSION_FEATURE_COMPANION_DEFLATE)
    {
        stream.enable_companion_deflate()?;
    }
    if requested.video
        && requested
            .payload
            .features
            .iter()
            .any(|f| f == SESSION_FEATURE_VIDEO_RECEIPTS)
        && ack
            .features
            .iter()
            .any(|f| f == SESSION_FEATURE_VIDEO_RECEIPTS)
    {
        stream.enable_video_receipts()?;
    }
    if requested.video
        && requested
            .payload
            .features
            .iter()
            .any(|f| f == SESSION_FEATURE_VIDEO_DATAGRAMS)
        && ack
            .features
            .iter()
            .any(|f| f == SESSION_FEATURE_VIDEO_DATAGRAMS)
    {
        stream.enable_video_datagrams()?;
    }
    Ok(ack)
}

pub async fn server(stream: &mut dyn SessionIntentIo) -> Result<bool> {
    server_with_media_policy(stream, true).await
}

pub async fn server_with_media_policy(
    stream: &mut dyn SessionIntentIo,
    video_available: bool,
) -> Result<bool> {
    server_with_codec_policy(stream, video_available, None, false, None)
        .await
        .map(|(video, _, _)| video)
}

/// Report the encoder selected by the host, but only to viewers that opt into
/// the extension. Legacy viewers keep the exact ACK shape they understand.
pub async fn server_with_media_codec(
    stream: &mut dyn SessionIntentIo,
    video_available: bool,
    codec: VideoCodec,
) -> Result<bool> {
    server_with_codec_policy(stream, video_available, Some(codec), false, None)
        .await
        .map(|(video, _, _)| video)
}

pub async fn server_with_cursor_and_codec(
    stream: &mut dyn SessionIntentIo,
    video_available: bool,
    codec: VideoCodec,
    cursor_available: bool,
) -> Result<(bool, bool)> {
    server_with_codec_policy(stream, video_available, Some(codec), cursor_available, None)
        .await
        .map(|(video, cursor, _)| (video, cursor))
}

pub async fn server_with_cursor_codec_and_profile(
    stream: &mut dyn SessionIntentIo,
    video_available: bool,
    codec: VideoCodec,
    cursor_available: bool,
    limit: StreamConfigPayload,
) -> Result<(bool, bool, Option<StreamConfigPayload>)> {
    if !valid_profile(&limit) {
        return Err(LuminaError::NegotiationFailed(
            "The computer's video settings are invalid.".into(),
        ));
    }
    server_with_codec_policy(
        stream,
        video_available,
        Some(codec),
        cursor_available,
        Some(limit),
    )
    .await
}

async fn server_with_codec_policy(
    stream: &mut dyn SessionIntentIo,
    video_available: bool,
    codec: Option<VideoCodec>,
    cursor_available: bool,
    limit: Option<StreamConfigPayload>,
) -> Result<(bool, bool, Option<StreamConfigPayload>)> {
    if !stream.crypto_enabled() {
        return Err(LuminaError::Auth(
            "session intent requires authentication".into(),
        ));
    }
    // On timeout the caller tears down the session, never resumes a partially read record.
    let request = tokio::time::timeout(std::time::Duration::from_secs(3), stream.recv_msg())
        .await
        .map_err(|_| {
            LuminaError::Transport(
                "session negotiation timed out; update host and viewer together".into(),
            )
        })??;
    let requested = match intent(&request, MSG_SESSION_OPEN) {
        Ok(requested) => requested,
        Err(IntentError::UnsupportedVersion(version)) => {
            let ack = SessionOpenAckPayload::unsupported_version(version);
            stream
                .send_msg(&ControlMessage {
                    kind: MSG_SESSION_OPEN_ACK,
                    payload: encode_ack(&ack)?,
                })
                .await?;
            return Err(IntentError::UnsupportedVersion(version).into_lumina());
        }
        Err(error) => return Err(error.into_lumina()),
    };
    if requested.video && !video_available {
        return Err(LuminaError::Transport(
            "this companion host delegates screen sharing to Sunshine".into(),
        ));
    }
    let accepted_profile = if requested.video {
        if let Some(limit) = &limit {
            let profile = requested.payload.video_profile.as_ref().ok_or_else(|| {
                LuminaError::NegotiationFailed(
                    "Update Lumina on the viewing device to select independent video settings."
                        .into(),
                )
            })?;
            Some(bounded_profile(profile, limit))
        } else {
            None
        }
    } else {
        None
    };
    let mut ack = SessionOpenAckPayload::accepted_for(&requested.payload, requested.video);
    if let Some(profile) = &accepted_profile {
        ack.features.push(SESSION_FEATURE_VIDEO_PROFILE.to_owned());
        ack.video_profile = Some(profile.clone());
    }
    if requested.video
        && requested
            .payload
            .features
            .iter()
            .any(|feature| feature == SESSION_FEATURE_CODEC_REPORT)
        && let Some(codec) = codec
    {
        ack.video_codec = Some(codec);
        ack.features.push(SESSION_FEATURE_CODEC_REPORT.to_owned());
    }
    let cursor_enabled = requested.video
        && cursor_available
        && requested
            .payload
            .features
            .iter()
            .any(|f| f == SESSION_FEATURE_REMOTE_CURSOR);
    if cursor_enabled {
        ack.features.push(SESSION_FEATURE_REMOTE_CURSOR.to_owned());
    }
    let file_status = stream.supports_file_transfer_status()
        && requested
            .payload
            .features
            .iter()
            .any(|f| f == SESSION_FEATURE_FILE_TRANSFER_STATUS);
    if file_status {
        ack.features
            .push(SESSION_FEATURE_FILE_TRANSFER_STATUS.into());
    }
    let clipboard_parts = stream.supports_clipboard_parts()
        && requested
            .payload
            .features
            .iter()
            .any(|f| f == SESSION_FEATURE_CLIPBOARD_PARTS);
    if clipboard_parts {
        ack.features.push(SESSION_FEATURE_CLIPBOARD_PARTS.into());
    }
    let companion_deflate = stream.supports_companion_deflate()
        && requested
            .payload
            .features
            .iter()
            .any(|f| f == SESSION_FEATURE_COMPANION_DEFLATE);
    if companion_deflate {
        ack.features
            .push(SESSION_FEATURE_COMPANION_DEFLATE.to_owned());
    }
    let video_receipts = requested.video
        && stream.supports_video_receipts()
        && requested
            .payload
            .features
            .iter()
            .any(|f| f == SESSION_FEATURE_VIDEO_RECEIPTS);
    if video_receipts {
        ack.features.push(SESSION_FEATURE_VIDEO_RECEIPTS.to_owned());
    }
    let video_datagrams = requested.video
        && codec.is_some()
        && stream.supports_video_datagrams()
        && requested
            .payload
            .features
            .iter()
            .any(|f| f == SESSION_FEATURE_VIDEO_DATAGRAMS);
    if video_datagrams {
        ack.features
            .push(SESSION_FEATURE_VIDEO_DATAGRAMS.to_owned());
    }
    stream
        .send_msg(&ControlMessage {
            kind: MSG_SESSION_OPEN_ACK,
            payload: encode_ack(&ack)?,
        })
        .await?;
    if file_status {
        stream.enable_file_transfer_status()?;
    }
    if clipboard_parts {
        stream.enable_clipboard_parts()?;
    }
    if companion_deflate {
        stream.enable_companion_deflate()?;
    }
    if video_receipts {
        stream.enable_video_receipts()?;
    }
    if video_datagrams {
        stream.enable_video_datagrams()?;
    }
    Ok((requested.video, cursor_enabled, accepted_profile))
}

fn encode_payload(payload: &SessionOpenPayload) -> Result<Vec<u8>> {
    let encoded = serde_json::to_vec(payload)
        .map_err(|_| LuminaError::Transport("session intent could not be encoded".into()))?;
    if encoded.len() > SESSION_INTENT_MAX_BYTES {
        return Err(LuminaError::Transport(
            "session intent payload exceeds the protocol size limit".into(),
        ));
    }
    Ok(encoded)
}

fn encode_ack(ack: &SessionOpenAckPayload) -> Result<Vec<u8>> {
    let encoded = serde_json::to_vec(ack).map_err(|_| {
        LuminaError::Transport("session acknowledgement could not be encoded".into())
    })?;
    if encoded.len() > SESSION_INTENT_MAX_BYTES {
        return Err(LuminaError::Transport(
            "session acknowledgement exceeds the protocol size limit".into(),
        ));
    }
    Ok(encoded)
}

fn parse_ack(message: &ControlMessage) -> Result<SessionOpenAckPayload> {
    if message.kind != MSG_SESSION_OPEN_ACK {
        return Err(LuminaError::Transport(
            "session acknowledgement message kind is invalid".into(),
        ));
    }
    if message.payload.len() > SESSION_INTENT_MAX_BYTES {
        return Err(LuminaError::Transport(
            "session acknowledgement exceeds the protocol size limit".into(),
        ));
    }
    serde_json::from_slice(&message.payload)
        .map_err(|_| LuminaError::Transport("session acknowledgement is malformed".into()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn profile_intent_requires_video_opt_in_and_bounded_values() {
        let mut request = SessionOpenPayload::versioned(true);
        request.features.push(SESSION_FEATURE_VIDEO_PROFILE.into());
        request.video_profile = Some(StreamConfigPayload {
            max_width: 1280,
            max_height: 720,
            max_fps: 30,
            bitrate_kbps: 2000,
            color_space: "SRGB".into(),
        });
        assert!(validate_payload(request.clone()).is_ok());
        let mut missing_feature = request.clone();
        missing_feature
            .features
            .retain(|value| value != SESSION_FEATURE_VIDEO_PROFILE);
        assert_eq!(
            validate_payload(missing_feature),
            Err(IntentError::InvalidProfile)
        );
        let mut control = SessionOpenPayload::versioned(false);
        control.features.push(SESSION_FEATURE_VIDEO_PROFILE.into());
        control.video_profile = request.video_profile.clone();
        assert_eq!(validate_payload(control), Err(IntentError::InvalidProfile));
        for invalid in [
            StreamConfigPayload {
                max_width: 319,
                ..request.video_profile.clone().unwrap()
            },
            StreamConfigPayload {
                max_fps: 0,
                ..request.video_profile.clone().unwrap()
            },
            StreamConfigPayload {
                bitrate_kbps: 200001,
                ..request.video_profile.clone().unwrap()
            },
            StreamConfigPayload {
                color_space: "HDR".into(),
                ..request.video_profile.clone().unwrap()
            },
        ] {
            let mut invalid_request = request.clone();
            invalid_request.video_profile = Some(invalid);
            assert_eq!(
                validate_payload(invalid_request),
                Err(IntentError::InvalidProfile)
            );
        }
    }

    #[test]
    fn explicit_media_intent_rejects_ambiguous_or_other_messages() {
        for payload in [
            b"{}".as_slice(),
            b"{\"video\":null}",
            b"{\"video\":false,\"features\":[\"control_only\",\"video\"]}",
        ] {
            assert!(
                intent(
                    &ControlMessage {
                        kind: MSG_SESSION_OPEN,
                        payload: payload.to_vec()
                    },
                    MSG_SESSION_OPEN
                )
                .is_err()
            );
        }
        assert!(
            intent(
                &ControlMessage {
                    kind: 13,
                    payload: b"{\"video\":true}".to_vec()
                },
                MSG_SESSION_OPEN
            )
            .is_err()
        );
    }

    #[test]
    fn accepts_legacy_and_versioned_intents_while_ignoring_unknown_features() {
        let legacy = intent(
            &ControlMessage {
                kind: MSG_SESSION_OPEN,
                payload: br#"{"video":false}"#.to_vec(),
            },
            MSG_SESSION_OPEN,
        )
        .unwrap();
        assert!(legacy.legacy);
        assert!(!legacy.video);

        let versioned = intent(
            &ControlMessage {
                kind: MSG_SESSION_OPEN,
                payload:
                    br#"{"protocol_version":1,"features":["video","future_codec"],"video":true}"#
                        .to_vec(),
            },
            MSG_SESSION_OPEN,
        )
        .unwrap();
        assert!(!versioned.legacy);
        assert!(versioned.video);
        let ack = SessionOpenAckPayload::accepted_for(&versioned.payload, versioned.video);
        assert_eq!(ack.features, vec![SESSION_FEATURE_VIDEO]);
        assert!(ack.error.is_none());
    }

    #[test]
    fn defaults_missing_protocol_version_to_one() {
        let parsed = intent(
            &ControlMessage {
                kind: MSG_SESSION_OPEN,
                payload: br#"{"features":["control_only"]}"#.to_vec(),
            },
            MSG_SESSION_OPEN,
        )
        .unwrap();
        assert!(!parsed.video);
    }

    #[test]
    fn enforces_feature_count_and_name_bounds() {
        let too_many = serde_json::json!({
            "protocol_version": 1,
            "features": ["control_only", "f1", "f2", "f3", "f4", "f5", "f6", "f7", "f8"],
        });
        assert_eq!(
            intent(
                &ControlMessage {
                    kind: MSG_SESSION_OPEN,
                    payload: serde_json::to_vec(&too_many).unwrap(),
                },
                MSG_SESSION_OPEN,
            ),
            Err(IntentError::FeatureLimit)
        );

        let too_long = serde_json::json!({
            "protocol_version": 1,
            "features": ["control_only", "xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"],
        });
        assert_eq!(
            intent(
                &ControlMessage {
                    kind: MSG_SESSION_OPEN,
                    payload: serde_json::to_vec(&too_long).unwrap(),
                },
                MSG_SESSION_OPEN,
            ),
            Err(IntentError::InvalidFeature)
        );
    }

    #[test]
    fn unsupported_version_has_stable_bounded_error_and_ack() {
        let result = intent(
            &ControlMessage {
                kind: MSG_SESSION_OPEN,
                payload: br#"{"protocol_version":99,"features":["video"],"video":true}"#.to_vec(),
            },
            MSG_SESSION_OPEN,
        );
        assert_eq!(result, Err(IntentError::UnsupportedVersion(99)));
        assert_eq!(
            IntentError::UnsupportedVersion(99).message(),
            SESSION_UNSUPPORTED_VERSION_MESSAGE
        );

        let ack = SessionOpenAckPayload::unsupported_version(99);
        let encoded = encode_ack(&ack).unwrap();
        assert!(encoded.len() <= SESSION_INTENT_MAX_BYTES);
        let parsed = parse_ack(&ControlMessage {
            kind: MSG_SESSION_OPEN_ACK,
            payload: encoded,
        })
        .unwrap();
        let error = parsed.error.unwrap();
        assert_eq!(error.code, SESSION_UNSUPPORTED_VERSION_CODE);
        assert_eq!(error.message, SESSION_UNSUPPORTED_VERSION_MESSAGE);
        assert_eq!(error.supported_versions, vec![SESSION_PROTOCOL_VERSION]);
        assert_eq!(error.received_version, Some(99));
    }

    #[test]
    fn malformed_errors_are_safe_and_bounded() {
        let error = intent(
            &ControlMessage {
                kind: MSG_SESSION_OPEN,
                payload: b"not-json".to_vec(),
            },
            MSG_SESSION_OPEN,
        )
        .unwrap_err();
        assert_eq!(
            error.message(),
            "session intent is not a valid supported payload"
        );
        assert!(error.message().len() < 128);
    }
}
