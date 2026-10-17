use crate::error::{LuminaError, Result};
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum TransportKind {
    Quic,
    // Kotlin's `TransportType.name` spelling; accepted from older viewers.
    #[serde(alias = "WEBRTC")]
    WebRtc,
    #[serde(alias = "WEBTRANSPORT")]
    WebTransport,
    Vnc,
    Rdp,
    Relay,
    Moq,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum VideoCodec {
    Av1,
    Vp9,
    Vp8,
    H265,
    H264,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum AudioCodec {
    Opus,
    Aac,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CapabilitySet {
    pub transport: TransportKind,
    pub video_codec: VideoCodec,
    pub audio_codec: AudioCodec,
    pub bidirectional_audio: bool,
    pub bidirectional_video: bool,
    pub file_transfer: bool,
    pub clipboard_files: bool,
    pub collaboration: bool,
    pub recording: bool,
    pub printing: bool,
    pub max_fps: u32,
    pub max_width: u32,
    pub max_height: u32,
    #[serde(default = "default_bitrate_kbps")]
    pub bitrate_kbps: u32,
    #[serde(default)]
    pub color_space: String,
    pub e2ee: bool,
}

fn default_bitrate_kbps() -> u32 {
    12_000
}

impl Default for CapabilitySet {
    fn default() -> Self {
        Self {
            transport: TransportKind::Quic,
            video_codec: VideoCodec::Av1,
            audio_codec: AudioCodec::Opus,
            bidirectional_audio: true,
            bidirectional_video: false,
            file_transfer: true,
            clipboard_files: true,
            collaboration: false,
            recording: true,
            printing: false,
            max_fps: 120,
            max_width: 3840,
            max_height: 2160,
            bitrate_kbps: 12_000,
            color_space: "SRGB".into(),
            e2ee: true,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct NegotiatedCapabilities {
    pub agreed: CapabilitySet,
    pub host: CapabilitySet,
    pub client: CapabilitySet,
}

// Viewer apps send final agreed caps in FFI JSON; this negotiate() is for host SessionManager + tests.

/// Negotiate capabilities by INTERSECTION, mirroring the Kotlin
/// `TransportNegotiation`: keep only what both sides advertise. Preference
/// (e.g. codec rank) is a tie-break AMONG mutually-supported options only —
/// it never invents an option one side does not support.
///
/// `CapabilitySet` currently carries a single transport / video codec / audio
/// codec per side, so the intersection of two singletons is the value when
/// they are equal and empty otherwise. An empty intersection on transport or
/// any codec yields `Err(NegotiationFailed)` instead of a fabricated fallback.
pub fn negotiate(host: &CapabilitySet, client: &CapabilitySet) -> Result<CapabilitySet> {
    let transport = pick_transport(host.transport, client.transport).ok_or_else(|| {
        LuminaError::NegotiationFailed(format!(
            "no common transport (host={:?}, client={:?})",
            host.transport, client.transport
        ))
    })?;
    let video_codec = pick_video_codec(host.video_codec, client.video_codec).ok_or_else(|| {
        LuminaError::NegotiationFailed(format!(
            "no common video codec (host={:?}, client={:?})",
            host.video_codec, client.video_codec
        ))
    })?;
    let audio_codec = if host.audio_codec == client.audio_codec {
        host.audio_codec
    } else {
        return Err(LuminaError::NegotiationFailed(format!(
            "no common audio codec (host={:?}, client={:?})",
            host.audio_codec, client.audio_codec
        )));
    };

    Ok(CapabilitySet {
        transport,
        video_codec,
        audio_codec,
        bidirectional_audio: host.bidirectional_audio && client.bidirectional_audio,
        bidirectional_video: host.bidirectional_video && client.bidirectional_video,
        file_transfer: host.file_transfer && client.file_transfer,
        clipboard_files: host.clipboard_files && client.clipboard_files,
        collaboration: host.collaboration && client.collaboration,
        recording: host.recording && client.recording,
        printing: host.printing && client.printing,
        max_fps: host.max_fps.min(client.max_fps),
        max_width: host.max_width.min(client.max_width),
        max_height: host.max_height.min(client.max_height),
        bitrate_kbps: host.bitrate_kbps.min(client.bitrate_kbps),
        color_space: if host.color_space == client.color_space {
            host.color_space.clone()
        } else {
            // Display hint only — a safe common default, not a protocol decision.
            "SRGB".into()
        },
        e2ee: host.e2ee && client.e2ee,
    })
}

/// Intersection of two singleton transports: the value when equal, else none.
fn pick_transport(host: TransportKind, client: TransportKind) -> Option<TransportKind> {
    (host == client).then_some(host)
}

/// Intersection of two singleton video codecs: the value when equal, else none.
/// Once these become multi-codec sets, [`codec_rank`] tie-breaks within the
/// mutually-supported subset; for the current single-codec model the only
/// common codec is the one both sides advertise.
fn pick_video_codec(host: VideoCodec, client: VideoCodec) -> Option<VideoCodec> {
    (host == client).then_some(host)
}
/// Preference rank for video codecs during negotiation: H265 > H264 > AV1 >
/// VP9 > VP8. Higher is better.
///
/// H.264/H.265 win because hardware encode/decode support is near-universal
/// across VideoToolbox, Media Foundation, and MediaCodec; AV1 hardware is
/// still uneven; VP8/VP9 are software-only on most hosts. This is the single
/// source of truth for codec preference — used as a tie-break AMONG
/// mutually-supported codecs only, never to invent a codec one side did not
/// advertise.
pub fn codec_rank(codec: VideoCodec) -> u8 {
    match codec {
        VideoCodec::H265 => 5,
        VideoCodec::H264 => 4,
        VideoCodec::Av1 => 3,
        VideoCodec::Vp9 => 2,
        VideoCodec::Vp8 => 1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn intersects_equal_transport_and_codecs() {
        let host = CapabilitySet::default();
        let client = CapabilitySet::default();
        let agreed = negotiate(&host, &client).expect("equal caps must intersect");
        assert_eq!(agreed.transport, TransportKind::Quic);
        assert_eq!(agreed.video_codec, VideoCodec::Av1);
        assert_eq!(agreed.audio_codec, AudioCodec::Opus);
    }

    #[test]
    fn fails_when_transport_differs() {
        let host = CapabilitySet {
            transport: TransportKind::Quic,
            ..Default::default()
        };
        let client = CapabilitySet {
            transport: TransportKind::WebRtc,
            ..Default::default()
        };
        let err = negotiate(&host, &client).unwrap_err();
        assert!(matches!(err, LuminaError::NegotiationFailed(_)), "{err:?}");
    }

    #[test]
    fn fails_when_video_codec_differs() {
        // Previously this returned VP8 by preference (a union). Intersection
        // must reject it: neither side supports the other's codec.
        let host = CapabilitySet {
            video_codec: VideoCodec::Vp8,
            ..Default::default()
        };
        let client = CapabilitySet {
            video_codec: VideoCodec::H264,
            ..Default::default()
        };
        let err = negotiate(&host, &client).unwrap_err();
        assert!(matches!(err, LuminaError::NegotiationFailed(_)), "{err:?}");
    }

    #[test]
    fn fails_when_audio_codec_differs() {
        let host = CapabilitySet {
            audio_codec: AudioCodec::Opus,
            ..Default::default()
        };
        let client = CapabilitySet {
            audio_codec: AudioCodec::Aac,
            ..Default::default()
        };
        assert!(matches!(
            negotiate(&host, &client).unwrap_err(),
            LuminaError::NegotiationFailed(_)
        ));
    }

    #[test]
    fn preference_only_tiebreaks_within_mutually_supported() {
        // Both advertise AV1 (the only mutually-supported codec) -> AV1 wins.
        let host = CapabilitySet {
            video_codec: VideoCodec::Av1,
            ..Default::default()
        };
        let client = CapabilitySet {
            video_codec: VideoCodec::Av1,
            ..Default::default()
        };
        assert_eq!(
            negotiate(&host, &client).unwrap().video_codec,
            VideoCodec::Av1
        );
        // Same value at any rank still intersects to that value.
        let host = CapabilitySet {
            video_codec: VideoCodec::Vp9,
            ..Default::default()
        };
        let client = CapabilitySet {
            video_codec: VideoCodec::Vp9,
            ..Default::default()
        };
        assert_eq!(
            negotiate(&host, &client).unwrap().video_codec,
            VideoCodec::Vp9
        );
    }

    #[test]
    fn intersects_numeric_and_boolean_caps() {
        let host = CapabilitySet {
            max_fps: 120,
            collaboration: true,
            e2ee: true,
            ..Default::default()
        };
        let client = CapabilitySet {
            max_fps: 60,
            collaboration: false,
            e2ee: true,
            ..Default::default()
        };
        let agreed = negotiate(&host, &client).unwrap();
        assert_eq!(agreed.max_fps, 60); // min of the two
        assert!(!agreed.collaboration); // && -> false
        assert!(agreed.e2ee); // && -> true
    }

    #[test]
    fn codec_rank_prefers_h265_then_h264_then_av1_then_vp9_then_vp8() {
        // Higher rank = preferred. H.264/H.265 lead because HW support is
        // near-universal; AV1 hardware is uneven; VP8/VP9 trail.
        assert!(codec_rank(VideoCodec::H265) > codec_rank(VideoCodec::H264));
        assert!(codec_rank(VideoCodec::H264) > codec_rank(VideoCodec::Av1));
        assert!(codec_rank(VideoCodec::Av1) > codec_rank(VideoCodec::Vp9));
        assert!(codec_rank(VideoCodec::Vp9) > codec_rank(VideoCodec::Vp8));

        // Picking the max-ranked of a set reproduces the documented order.
        let best = [
            VideoCodec::Vp8,
            VideoCodec::Av1,
            VideoCodec::H264,
            VideoCodec::Vp9,
            VideoCodec::H265,
        ]
        .into_iter()
        .max_by_key(|codec| codec_rank(*codec))
        .unwrap();
        assert_eq!(best, VideoCodec::H265);
    }

    /// Keys the FFI layer reads beside `CapabilitySet` (see lumina-ffi `CapabilityJson`).
    const FFI_EXTRA_KEYS: [&str; 4] = [
        "host_addr",
        "host_candidates",
        "cert_path",
        "companion_mode",
    ];

    #[test]
    fn kotlin_golden_capabilities_parse_without_ignored_keys() {
        let file: serde_json::Value = serde_json::from_str(include_str!(
            "../../../shared/test-vectors/capabilities.json"
        ))
        .unwrap();
        for case in file["cases"].as_array().unwrap() {
            let mut wire = case["wire"].as_object().unwrap().clone();
            let caps: CapabilitySet =
                serde_json::from_value(serde_json::Value::Object(wire.clone()))
                    .unwrap_or_else(|error| panic!("{}: {error}", case["name"]));
            wire.retain(|key, _| !FFI_EXTRA_KEYS.contains(&key.as_str()));
            // Every remaining key must be a field Rust actually reads: a Kotlin
            // rename shows up as a missing field or a value that differs here.
            assert_eq!(
                serde_json::to_value(&caps).unwrap(),
                serde_json::Value::Object(wire),
                "{}",
                case["name"]
            );
        }
    }

    #[test]
    fn kotlin_enum_spellings_from_older_viewers_are_accepted() {
        let mut wire = serde_json::to_value(CapabilitySet::default()).unwrap();
        wire["transport"] = "WEBRTC".into();
        let caps: CapabilitySet = serde_json::from_value(wire.clone()).unwrap();
        assert_eq!(caps.transport, TransportKind::WebRtc);
        wire["transport"] = "WEBTRANSPORT".into();
        let caps: CapabilitySet = serde_json::from_value(wire).unwrap();
        assert_eq!(caps.transport, TransportKind::WebTransport);
        // Rust's own spelling stays canonical on output.
        assert_eq!(
            serde_json::to_value(TransportKind::WebRtc).unwrap(),
            serde_json::json!("WEB_RTC")
        );
    }
}
