// SPDX-License-Identifier: Apache-2.0
// Adapted from the Apache-2.0 Starfire RTSP client at the pinned revision.
// The codec-specific ANNOUNCE field is kept here so the backend never silently
// labels an AV1 session as HEVC.
use crate::{Codec, Error};
use starfire_core::rtsp::{AnnounceConfig, RtspClient, RtspSession, SdpInfo, StreamSetup};
use std::time::Duration;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ClientPorts {
    pub video: u16,
    pub audio: u16,
}

impl ClientPorts {
    fn transport_header(self) -> String {
        format!("unicast;X-GS-ClientPort={}-{}", self.video, self.audio)
    }
}

pub fn handshake(
    url: &str,
    cfg: &AnnounceConfig,
    codec: Codec,
    client_ports: ClientPorts,
) -> Result<RtspSession, Error> {
    let mut c = RtspClient::new(url, Duration::from_secs(10))?;
    let gs = ("X-GS-ClientVersion", "14");
    c.request("OPTIONS", None, &[gs], b"")?;
    let describe = c.request("DESCRIBE", None, &[gs], b"")?;
    if describe.status != 200 {
        return Err(Error::Protocol(format!(
            "DESCRIBE: RTSP {}",
            describe.status
        )));
    }
    let sdp = SdpInfo::parse(&describe.body);
    // Sunshine always requests CONTROL_V2 (bit 0) as a preference, including
    // on LANs where media encryption is optional. Other requested bits signal
    // mandatory media encryption, which this backend cannot yet fulfill.
    if requires_encrypted_media(sdp.encryption_requested) && cfg.encryption_enabled == 0 {
        return Err(Error::Protocol(
            "host requests encrypted media; plaintext-only backend refused before ANNOUNCE".into(),
        ));
    }
    let target = c.target().to_string();
    let mut ports = StreamSetup::default();
    let mut session_id = String::new();
    let mut ping_payload = Vec::new();
    let mut connect_data = 0;
    let transport = client_ports.transport_header();
    for stream in ["video", "audio", "control"] {
        let uri = format!("{target}/streamid={stream}");
        let r = c.request(
            "SETUP",
            Some(&uri),
            &[("Transport", transport.as_str()), gs],
            b"",
        )?;
        if r.status != 200 {
            return Err(Error::Protocol(format!(
                "SETUP {stream}: RTSP {}",
                r.status
            )));
        }
        let port = r
            .header("Transport")
            .and_then(|v| {
                v.split(';')
                    .find_map(|p| p.trim().strip_prefix("server_port=")?.parse().ok())
            })
            .ok_or_else(|| Error::Protocol("SETUP missing server_port".into()))?;
        if let Some(s) = r.header("Session") {
            session_id = s.split(';').next().unwrap_or(s).trim().into();
        }
        if let Some(p) = r.header("X-SS-Ping-Payload") {
            ping_payload = p.trim().as_bytes().to_vec();
        }
        if let Some(v) = r.header("X-SS-Connect-Data") {
            connect_data = v.trim().parse().unwrap_or(0);
        }
        match stream {
            "video" => ports.video_port = port,
            "audio" => ports.audio_port = port,
            _ => ports.control_port = port,
        }
    }
    let body = announce(cfg, codec, &target);
    let r = c.request(
        "ANNOUNCE",
        None,
        &[
            ("Content-type", "application/sdp"),
            // Sunshine's RTSP parser is case-sensitive for this request
            // header (despite HTTP/RTSP header names being case-insensitive).
            // Starfire also emits its automatic `Content-Length`; this
            // compatibility spelling is intentionally sent first so Sunshine
            // records the body length instead of treating it as zero.
            ("Content-length", &body.len().to_string()),
            ("Session", session_id.as_str()),
            gs,
        ],
        body.as_bytes(),
    )?;
    if r.status != 200 {
        return Err(Error::Protocol(format!(
            "ANNOUNCE: RTSP {} (codec or encryption unsupported)",
            r.status
        )));
    }
    let r = c.request("PLAY", None, &[("Session", session_id.as_str()), gs], b"")?;
    if r.status != 200 {
        return Err(Error::Protocol(format!("PLAY: RTSP {}", r.status)));
    }
    Ok(RtspSession {
        session_id,
        ports,
        ping_payload,
        control_connect_data: connect_data,
        sdp,
    })
}

fn requires_encrypted_media(requested: u32) -> bool {
    requested & !1 != 0
}

fn announce(c: &AnnounceConfig, codec: Codec, host: &str) -> String {
    let format = match codec {
        Codec::Hevc => 1,
        Codec::Av1 => 2,
        Codec::H264 => 0,
    };
    [
        "v=0".into(),
        format!("o=android 0 14 IN IPv4 {host}"),
        "s=NVIDIA Streaming Client".into(),
        "t=0 0".into(),
        format!("a=x-nv-video[0].clientViewportWd:{}", c.width),
        format!("a=x-nv-video[0].clientViewportHt:{}", c.height),
        format!("a=x-nv-video[0].maxFPS:{}", c.fps),
        format!("a=x-nv-video[0].clientRefreshRateX100:{}", c.fps * 100),
        format!("a=x-nv-video[0].packetSize:{}", c.packet_size),
        "a=x-nv-video[0].rateControlMode:4".into(),
        "a=x-nv-video[0].timeoutLengthMs:7000".into(),
        "a=x-nv-video[0].framesWithInvalidRefThreshold:0".into(),
        format!("a=x-nv-video[0].initialBitrateKbps:{}", c.bitrate_kbps),
        format!("a=x-nv-video[0].initialPeakBitrateKbps:{}", c.bitrate_kbps),
        "a=x-nv-video[0].maxNumReferenceFrames:1".into(),
        format!(
            "a=x-nv-video[0].videoEncoderSlicesPerFrame:{}",
            c.slices_per_frame
        ),
        "a=x-nv-video[0].encoderCscMode:0".into(),
        "a=x-nv-video[0].dynamicRangeMode:0".into(),
        format!("a=x-nv-vqos[0].bw.minimumBitrateKbps:{}", c.bitrate_kbps),
        format!("a=x-nv-vqos[0].bw.maximumBitrateKbps:{}", c.bitrate_kbps),
        "a=x-nv-vqos[0].fec.enable:1".into(),
        "a=x-nv-vqos[0].fec.numSrcPackets:0".into(),
        format!("a=x-nv-vqos[0].fec.repairPercent:{}", c.fec_percent),
        "a=x-nv-vqos[0].fec.repairMaxPercent:100".into(),
        "a=x-nv-vqos[0].fec.minRequiredFecPackets:2".into(),
        "a=x-nv-vqos[0].drc.enable:0".into(),
        "a=x-nv-vqos[0].qosTrafficType:5".into(),
        format!("a=x-nv-vqos[0].bitStreamFormat:{format}"),
        "a=x-nv-aqos.qosTrafficType:4".into(),
        "a=x-nv-aqos.packetDuration:5".into(),
        "a=x-nv-aqos.coupledAq:1".into(),
        format!("a=x-nv-general.serverAddress:{host}"),
        "a=x-nv-general.featureFlags:135".into(),
        "a=x-nv-general.useReliableUdp:1".into(),
        format!(
            "a=x-nv-clientSupportHevc:{}",
            u8::from(matches!(codec, Codec::Hevc))
        ),
        "a=x-nv-audio.surround.numChannels:2".into(),
        "a=x-nv-audio.surround.channelMask:3".into(),
        "a=x-nv-audio.surround.enable:0".into(),
        "a=x-nv-audio.surround.AudioQuality:0".into(),
        "a=x-ml-general.featureFlags:0".into(),
        format!("a=x-ml-video.configuredBitrateKbps:{}", c.bitrate_kbps),
        format!("a=x-ss-general.encryptionEnabled:{}", c.encryption_enabled),
        "a=x-ss-video[0].chromaSamplingType:0".into(),
        "a=x-ss-video[0].intraRefresh:0".into(),
        String::new(),
    ]
    .join("\r\n")
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn codec_format_is_distinct() {
        let c = AnnounceConfig::default();
        assert!(announce(&c, Codec::Av1, "h").contains("bitStreamFormat:2"));
        assert!(announce(&c, Codec::Hevc, "h").contains("bitStreamFormat:1"));
        assert!(announce(&c, Codec::H264, "h").contains("bitStreamFormat:0"));
    }

    #[test]
    fn default_control_preference_does_not_imply_mandatory_media_encryption() {
        assert!(!requires_encrypted_media(0));
        assert!(!requires_encrypted_media(1));
        assert!(requires_encrypted_media(7));
    }

    #[test]
    fn client_ports_are_connection_owned_and_advertised() {
        assert_eq!(
            ClientPorts {
                video: 42_001,
                audio: 42_002
            }
            .transport_header(),
            "unicast;X-GS-ClientPort=42001-42002"
        );
    }
}
