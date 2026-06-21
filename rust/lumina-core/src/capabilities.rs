use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum TransportKind {
    Quic,
    WebRtc,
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

pub fn negotiate(host: &CapabilitySet, client: &CapabilitySet) -> CapabilitySet {
    CapabilitySet {
        transport: pick_transport(host.transport, client.transport),
        video_codec: pick_video_codec(host.video_codec, client.video_codec),
        audio_codec: if host.audio_codec == client.audio_codec {
            host.audio_codec
        } else {
            client.audio_codec
        },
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
            "SRGB".into()
        },
        e2ee: host.e2ee && client.e2ee,
    }
}

fn pick_transport(host: TransportKind, client: TransportKind) -> TransportKind {
    if host == client {
        return host;
    }
    if host == TransportKind::Moq || client == TransportKind::Moq {
        return TransportKind::Moq;
    }
    if host == TransportKind::Quic || client == TransportKind::Quic {
        return TransportKind::Quic;
    }
    if host == TransportKind::WebRtc || client == TransportKind::WebRtc {
        return host;
    }
    host
}

fn pick_video_codec(host: VideoCodec, client: VideoCodec) -> VideoCodec {
    if host == client {
        return host;
    }
    let host_rank = codec_rank(host);
    let client_rank = codec_rank(client);
    if host_rank <= client_rank {
        host
    } else {
        client
    }
}

/// Lower rank = preferred. AV1 → VP9 → VP8 (Chrome RD family); H.265/H.264 legacy.
fn codec_rank(codec: VideoCodec) -> u8 {
    match codec {
        VideoCodec::Av1 => 0,
        VideoCodec::Vp9 => 1,
        VideoCodec::Vp8 => 2,
        VideoCodec::H265 => 3,
        VideoCodec::H264 => 4,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn picks_vp8_when_only_common_legacy() {
        let host = CapabilitySet {
            video_codec: VideoCodec::Vp8,
            ..Default::default()
        };
        let client = CapabilitySet {
            video_codec: VideoCodec::H264,
            ..Default::default()
        };
        let agreed = negotiate(&host, &client);
        assert_eq!(agreed.video_codec, VideoCodec::Vp8);
    }

    #[test]
    fn picks_vp9_when_av1_unavailable() {
        let host = CapabilitySet {
            video_codec: VideoCodec::Vp9,
            ..Default::default()
        };
        let client = CapabilitySet {
            video_codec: VideoCodec::H264,
            ..Default::default()
        };
        let agreed = negotiate(&host, &client);
        assert_eq!(agreed.video_codec, VideoCodec::Vp9);
    }

    #[test]
    fn negotiates_common_capabilities() {
        let host = CapabilitySet::default();
        let client = CapabilitySet {
            max_fps: 60,
            collaboration: true,
            ..Default::default()
        };
        let agreed = negotiate(&host, &client);
        assert_eq!(agreed.max_fps, 60);
        assert!(!agreed.collaboration);
        assert!(agreed.e2ee);
    }
}