// SPDX-License-Identifier: Apache-2.0
// Adapted from the Apache-2.0 Starfire RTSP client at the pinned revision.
// The codec-specific ANNOUNCE field is kept here so the backend never silently
// labels an AV1 session as HEVC.
use crate::{Codec, Error};
use starfire_core::rtsp::{AnnounceConfig, RtspSession, SdpInfo, StreamSetup};
use std::io::{Read, Write};
use std::net::{IpAddr, TcpStream, ToSocketAddrs};
use std::time::{Duration, Instant};

const MAX_RTSP_URL_BYTES: usize = 512;
const MAX_RTSP_HEADER_BYTES: usize = 16 * 1024;
const MAX_RTSP_HEADER_COUNT: usize = 64;
const MAX_RTSP_BODY_BYTES: usize = 256 * 1024;
const MAX_RTSP_SESSION_ID_BYTES: usize = 128;
const MAX_RTSP_PING_PAYLOAD_BYTES: usize = 16;
const MAX_SDP_SURROUND_PARAMS: usize = 32;
const MAX_SDP_SURROUND_PARAM_BYTES: usize = 1024;
const MAX_SDP_LINES: usize = 1024;

#[derive(Debug, Clone)]
struct RtspResponse {
    status: u16,
    headers: Vec<(String, String)>,
    body: Vec<u8>,
}

impl RtspResponse {
    fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(key, _)| key.eq_ignore_ascii_case(name))
            .map(|(_, value)| value.as_str())
    }
}

struct BoundedRtspClient {
    host: String,
    port: u16,
    target: String,
    cseq: u32,
    timeout: Duration,
}

impl BoundedRtspClient {
    fn new(rtsp_url: &str, timeout: Duration) -> Result<Self, Error> {
        let (host, port) = parse_rtsp_url(rtsp_url)?;
        let target_host = if host.contains(':') {
            format!("[{host}]")
        } else {
            host.clone()
        };
        Ok(Self {
            target: format!("rtsp://{target_host}:{port}"),
            host,
            port,
            cseq: 0,
            timeout,
        })
    }

    fn target(&self) -> &str {
        &self.target
    }

    fn request(
        &mut self,
        method: &str,
        uri: Option<&str>,
        extra_headers: &[(&str, &str)],
        body: &[u8],
    ) -> Result<RtspResponse, Error> {
        if body.len() > MAX_RTSP_BODY_BYTES {
            return Err(Error::Protocol("RTSP request body is too large".into()));
        }
        let uri = uri.unwrap_or(&self.target);
        if uri.len() > MAX_RTSP_URL_BYTES || contains_control(uri) {
            return Err(Error::Protocol("RTSP request URI is invalid".into()));
        }
        self.cseq = self
            .cseq
            .checked_add(1)
            .ok_or_else(|| Error::Protocol("RTSP CSeq exhausted".into()))?;
        // Each bounded request owns one short-lived TCP connection. Explicit
        // close keeps responses without Content-Length (OPTIONS/SETUP/PLAY)
        // from waiting forever for a server-side idle timeout.
        let mut request = format!(
            "{method} {uri} RTSP/1.0\r\nCSeq: {}\r\nConnection: close\r\n",
            self.cseq
        );
        for (key, value) in extra_headers {
            if key.is_empty() || contains_control(key) || contains_control(value) {
                return Err(Error::Protocol("RTSP header is invalid".into()));
            }
            request.push_str(&format!("{key}: {value}\r\n"));
        }
        if !body.is_empty() {
            request.push_str(&format!("Content-Length: {}\r\n", body.len()));
        }
        request.push_str("\r\n");
        if request
            .len()
            .checked_add(body.len())
            .is_none_or(|len| len > MAX_RTSP_BODY_BYTES + MAX_RTSP_HEADER_BYTES)
        {
            return Err(Error::Protocol("RTSP request is too large".into()));
        }

        let mut packet = request.into_bytes();
        packet.extend_from_slice(body);
        let mut stream = connect_bounded(&self.host, self.port, self.timeout)?;
        stream.set_read_timeout(Some(self.timeout))?;
        stream.set_write_timeout(Some(self.timeout))?;
        stream.write_all(&packet)?;
        read_response(&mut stream)
    }
}

fn connect_bounded(host: &str, port: u16, timeout: Duration) -> std::io::Result<TcpStream> {
    let deadline = Instant::now()
        .checked_add(timeout)
        .unwrap_or_else(Instant::now);
    let mut last_error = None;
    for addr in (host, port).to_socket_addrs()? {
        let Some(remaining) = deadline.checked_duration_since(Instant::now()) else {
            break;
        };
        if remaining.is_zero() {
            break;
        }
        match TcpStream::connect_timeout(&addr, remaining) {
            Ok(stream) => return Ok(stream),
            Err(error) => last_error = Some(error),
        }
    }
    Err(last_error.unwrap_or_else(|| {
        std::io::Error::new(std::io::ErrorKind::TimedOut, "RTSP connect timed out")
    }))
}

fn contains_control(value: &str) -> bool {
    value
        .bytes()
        .any(|byte| byte == b'\r' || byte == b'\n' || byte == 0)
}

fn parse_rtsp_url_with_default(rtsp_url: &str, default_port: u16) -> Result<(String, u16), Error> {
    if rtsp_url.len() > MAX_RTSP_URL_BYTES {
        return Err(Error::Protocol(
            "RTSP URL exceeds the 512-byte limit".into(),
        ));
    }
    let rest = rtsp_url
        .strip_prefix("rtsp://")
        .ok_or_else(|| Error::Protocol("launch returned a non-RTSP URL".into()))?;
    let authority = rest.split('/').next().unwrap_or(rest);
    if authority.is_empty() || contains_control(authority) {
        return Err(Error::Protocol("RTSP URL has an invalid authority".into()));
    }

    let (host, port) = if let Some(rest) = authority.strip_prefix('[') {
        let (host, suffix) = rest
            .split_once(']')
            .ok_or_else(|| Error::Protocol("RTSP URL has an unterminated IPv6 host".into()))?;
        let port = match suffix.strip_prefix(':') {
            Some(value) => value
                .parse()
                .map_err(|_| Error::Protocol("RTSP URL has an invalid port".into()))?,
            None if suffix.is_empty() => default_port,
            None => return Err(Error::Protocol("RTSP URL has junk after IPv6 host".into())),
        };
        (host.to_owned(), port)
    } else {
        match authority.rsplit_once(':') {
            Some((host, port)) if !host.is_empty() && !host.contains(':') => (
                host.to_owned(),
                port.parse()
                    .map_err(|_| Error::Protocol("RTSP URL has an invalid port".into()))?,
            ),
            None => (authority.to_owned(), default_port),
            Some(_) => return Err(Error::Protocol("RTSP IPv6 host must be bracketed".into())),
        }
    };
    if host.is_empty() || host.bytes().any(|byte| byte.is_ascii_whitespace()) || port == 0 {
        return Err(Error::Protocol(
            "RTSP URL has an invalid host or port".into(),
        ));
    }
    Ok((host, port))
}

fn parse_rtsp_url(rtsp_url: &str) -> Result<(String, u16), Error> {
    parse_rtsp_url_with_default(rtsp_url, 48_010)
}

#[cfg(test)]
pub(crate) fn port_from_url(rtsp_url: &str) -> Result<u16, Error> {
    parse_rtsp_url(rtsp_url).map(|(_, port)| port)
}

pub(crate) fn port_from_url_with_default(rtsp_url: &str, default_port: u16) -> Result<u16, Error> {
    parse_rtsp_url_with_default(rtsp_url, default_port).map(|(_, port)| port)
}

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
    let mut c = BoundedRtspClient::new(url, Duration::from_secs(10))?;
    let gs = ("X-GS-ClientVersion", "14");
    c.request("OPTIONS", None, &[gs], b"")?;
    let describe = c.request("DESCRIBE", None, &[gs], b"")?;
    if describe.status != 200 {
        return Err(Error::Protocol(format!(
            "DESCRIBE: RTSP {}",
            describe.status
        )));
    }
    let sdp = parse_sdp(&describe.body)?;
    let mut announced = cfg.clone();
    announced.encryption_enabled = selected_encryption(&sdp)?;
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
            .filter(|&port: &u16| port != 0)
            .ok_or_else(|| Error::Protocol("SETUP missing or invalid server_port".into()))?;
        if let Some(s) = r.header("Session") {
            let value = s.split(';').next().unwrap_or(s).trim();
            if value.is_empty()
                || value.len() > MAX_RTSP_SESSION_ID_BYTES
                || contains_control(value)
            {
                return Err(Error::Protocol(
                    "SETUP returned an invalid Session header".into(),
                ));
            }
            session_id = value.to_owned();
        }
        if let Some(p) = r.header("X-SS-Ping-Payload") {
            let value = p.trim();
            if value.len() > MAX_RTSP_PING_PAYLOAD_BYTES || contains_control(value) {
                return Err(Error::Protocol(
                    "SETUP returned an oversized X-SS-Ping-Payload".into(),
                ));
            }
            ping_payload = value.as_bytes().to_vec();
        }
        if let Some(v) = r.header("X-SS-Connect-Data") {
            connect_data = v.trim().parse().map_err(|_| {
                Error::Protocol("SETUP returned an invalid X-SS-Connect-Data".into())
            })?;
        }
        match stream {
            "video" => ports.video_port = port,
            "audio" => ports.audio_port = port,
            _ => ports.control_port = port,
        }
    }
    if session_id.is_empty() {
        return Err(Error::Protocol("SETUP returned no Session header".into()));
    }
    // ANNOUNCE's SDP fields carry the server authority, not the RTSP request
    // URI. Passing `target` here used to emit values such as
    // `IN IPv4 rtsp://host:48010`, which is not a valid Sunshine server
    // address and is especially broken for bracketed IPv6 targets.
    let body = announce_for_client(&announced, codec, &c);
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

#[cfg(test)]
fn requires_encrypted_media(requested: u32) -> bool {
    requested & (crate::ENC_VIDEO | crate::ENC_AUDIO) != 0
}

pub(crate) fn selected_encryption(sdp: &SdpInfo) -> Result<u32, Error> {
    let known = crate::ENC_CONTROL_V2 | crate::ENC_VIDEO | crate::ENC_AUDIO;
    if sdp.encryption_requested & !known != 0 {
        return Err(Error::Protocol(
            "host requests an unsupported Sunshine encryption mode".into(),
        ));
    }
    let enabled = sdp.encryption_supported & known;
    if sdp.encryption_requested & crate::ENC_CONTROL_V2 != 0 && enabled & crate::ENC_CONTROL_V2 == 0
    {
        return Err(Error::Protocol(
            "host requests control v2 encryption but does not advertise it".into(),
        ));
    }
    let required_media = sdp.encryption_requested & (crate::ENC_VIDEO | crate::ENC_AUDIO);
    if required_media & !enabled != 0 {
        return Err(Error::Protocol(
            "host requires media encryption that this host does not advertise".into(),
        ));
    }
    Ok(enabled)
}

fn parse_sdp(body: &[u8]) -> Result<SdpInfo, Error> {
    if body.len() > MAX_RTSP_BODY_BYTES {
        return Err(Error::Protocol(
            "DESCRIBE SDP exceeds the 256 KiB limit".into(),
        ));
    }
    let text = std::str::from_utf8(body)
        .map_err(|_| Error::Protocol("DESCRIBE SDP is not valid UTF-8".into()))?;
    if text.lines().count() > MAX_SDP_LINES {
        return Err(Error::Protocol("DESCRIBE SDP has too many lines".into()));
    }
    let mut feature_flags = None;
    let mut encryption_supported = None;
    let mut encryption_requested = None;
    for line in text.lines().map(str::trim) {
        for (prefix, slot, label) in [
            (
                "a=x-ss-general.featureFlags:",
                &mut feature_flags,
                "featureFlags",
            ),
            (
                "a=x-ss-general.encryptionSupported:",
                &mut encryption_supported,
                "encryptionSupported",
            ),
            (
                "a=x-ss-general.encryptionRequested:",
                &mut encryption_requested,
                "encryptionRequested",
            ),
        ] {
            let Some(value) = line.strip_prefix(prefix) else {
                continue;
            };
            let value = value.trim().parse::<u32>().map_err(|_| {
                Error::Protocol(format!("DESCRIBE SDP has an invalid {label} value"))
            })?;
            if slot.is_some_and(|previous| previous != value) {
                return Err(Error::Protocol(format!(
                    "DESCRIBE SDP has conflicting {label} values"
                )));
            }
            *slot = Some(value);
        }
    }
    let parsed = SdpInfo::parse(body);
    let sdp = SdpInfo {
        feature_flags: feature_flags.unwrap_or(0),
        encryption_supported: encryption_supported.unwrap_or(0),
        encryption_requested: encryption_requested.unwrap_or(0),
        surround_params: parsed.surround_params,
    };
    if sdp.surround_params.len() > MAX_SDP_SURROUND_PARAMS
        || sdp
            .surround_params
            .iter()
            .any(|value| value.len() > MAX_SDP_SURROUND_PARAM_BYTES)
    {
        return Err(Error::Protocol(
            "DESCRIBE SDP has too many audio parameters".into(),
        ));
    }
    Ok(sdp)
}

fn announce(c: &AnnounceConfig, codec: Codec, host: &str) -> String {
    // Keep the encrypted datagram within the transport budget. Private IPv4
    // literals retain LAN-sized packets; overlays, IPv6 and unresolved names
    // use a conservative budget instead of relying on IP fragmentation.
    let packet_budget = match host.parse::<IpAddr>() {
        Ok(IpAddr::V4(ip)) if ip.is_private() || ip.is_loopback() => 1392,
        Ok(IpAddr::V6(ip)) if ip.is_loopback() => 1392,
        _ => 1024,
    };
    let encryption_overhead = if c.encryption_enabled & crate::ENC_VIDEO != 0 {
        crate::media_crypto::VIDEO_PREFIX_LEN as u32
    } else {
        0
    };
    let packet_size = c
        .packet_size
        .min(packet_budget)
        .saturating_sub(encryption_overhead);
    let format = match codec {
        Codec::Hevc => 1,
        Codec::Av1 => 2,
        Codec::H264 => 0,
    };
    let address_family = host
        .parse::<IpAddr>()
        .ok()
        .filter(IpAddr::is_ipv6)
        .map_or("IPv4", |_| "IPv6");
    [
        "v=0".into(),
        format!("o=android 0 14 IN {address_family} {host}"),
        "s=NVIDIA Streaming Client".into(),
        "t=0 0".into(),
        format!("a=x-nv-video[0].clientViewportWd:{}", c.width),
        format!("a=x-nv-video[0].clientViewportHt:{}", c.height),
        format!("a=x-nv-video[0].maxFPS:{}", c.fps),
        format!(
            "a=x-nv-video[0].clientRefreshRateX100:{}",
            c.fps.saturating_mul(100)
        ),
        format!("a=x-nv-video[0].packetSize:{packet_size}"),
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
        format!(
            "a=x-nv-general.useReliableUdp:{}",
            if c.encryption_enabled & crate::ENC_CONTROL_V2 != 0 {
                13
            } else {
                1
            }
        ),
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

fn announce_for_client(c: &AnnounceConfig, codec: Codec, client: &BoundedRtspClient) -> String {
    announce(c, codec, &client.host)
}

fn read_response(stream: &mut impl Read) -> Result<RtspResponse, Error> {
    let mut buf = Vec::new();
    let mut tmp = [0u8; 4096];
    let header_end = loop {
        if let Some(pos) = find_subslice(&buf, b"\r\n\r\n") {
            break pos + 4;
        }
        if buf.len() == MAX_RTSP_HEADER_BYTES {
            return Err(Error::Protocol(
                "RTSP response headers exceed 16 KiB".into(),
            ));
        }
        let read_len = tmp.len().min(MAX_RTSP_HEADER_BYTES - buf.len());
        let n = stream.read(&mut tmp[..read_len])?;
        if n == 0 {
            return Err(Error::Protocol(
                "RTSP connection closed before headers".into(),
            ));
        }
        buf.extend_from_slice(&tmp[..n]);
    };

    let header_text = std::str::from_utf8(&buf[..header_end])
        .map_err(|_| Error::Protocol("RTSP response headers are not valid UTF-8".into()))?;
    let mut lines = header_text.split("\r\n");
    let status_line = lines.next().unwrap_or("");
    let status = status_line
        .split_whitespace()
        .nth(1)
        .and_then(|value| value.parse().ok())
        .ok_or_else(|| Error::Protocol("RTSP response has a malformed status line".into()))?;

    let mut headers = Vec::new();
    let mut content_length = None;
    for line in lines {
        if line.is_empty() {
            continue;
        }
        let (key, value) = line
            .split_once(':')
            .ok_or_else(|| Error::Protocol("RTSP response has a malformed header".into()))?;
        if headers.len() == MAX_RTSP_HEADER_COUNT {
            return Err(Error::Protocol("RTSP response has too many headers".into()));
        }
        let key = key.trim();
        let value = value.trim();
        if key.is_empty() || contains_control(key) || contains_control(value) {
            return Err(Error::Protocol(
                "RTSP response has an invalid header".into(),
            ));
        }
        if key.eq_ignore_ascii_case("Content-Length") {
            let length = value.parse::<usize>().map_err(|_| {
                Error::Protocol("RTSP response has an invalid Content-Length".into())
            })?;
            if length > MAX_RTSP_BODY_BYTES
                || content_length.is_some_and(|existing| existing != length)
            {
                return Err(Error::Protocol(
                    "RTSP response Content-Length is invalid".into(),
                ));
            }
            content_length = Some(length);
        }
        headers.push((key.to_owned(), value.to_owned()));
    }

    let mut body = buf[header_end..].to_vec();
    if body.len() > MAX_RTSP_BODY_BYTES {
        return Err(Error::Protocol("RTSP response body exceeds 256 KiB".into()));
    }
    if let Some(length) = content_length {
        if body.len() > length {
            return Err(Error::Protocol(
                "RTSP response body exceeds Content-Length".into(),
            ));
        }
        while body.len() < length {
            let read_len = tmp.len().min(length - body.len());
            let n = stream.read(&mut tmp[..read_len])?;
            if n == 0 {
                return Err(Error::Protocol(
                    "RTSP connection closed before Content-Length bytes".into(),
                ));
            }
            body.extend_from_slice(&tmp[..n]);
        }
    } else {
        loop {
            let n = stream.read(&mut tmp)?;
            if n == 0 {
                break;
            }
            if body.len() + n > MAX_RTSP_BODY_BYTES {
                return Err(Error::Protocol("RTSP response body exceeds 256 KiB".into()));
            }
            body.extend_from_slice(&tmp[..n]);
        }
    }
    Ok(RtspResponse {
        status,
        headers,
        body,
    })
}

fn find_subslice(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    haystack
        .windows(needle.len())
        .position(|window| window == needle)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;
    #[test]
    fn codec_format_is_distinct() {
        let c = AnnounceConfig::default();
        assert!(announce(&c, Codec::Av1, "h").contains("bitStreamFormat:2"));
        assert!(announce(&c, Codec::Hevc, "h").contains("bitStreamFormat:1"));
        assert!(announce(&c, Codec::H264, "h").contains("bitStreamFormat:0"));
    }

    #[test]
    fn announce_uses_server_authority_not_rtsp_request_uri() {
        let c = AnnounceConfig::default();
        let client =
            BoundedRtspClient::new("rtsp://[2001:db8::10]:48010", Duration::from_secs(1)).unwrap();
        let body = announce_for_client(&c, Codec::Hevc, &client);

        assert!(body.contains("o=android 0 14 IN IPv6 2001:db8::10"));
        assert!(body.contains("a=x-nv-general.serverAddress:2001:db8::10"));
        assert!(!body.contains("rtsp://"));
        assert!(!body.contains("[2001:db8::10]"));
    }

    #[test]
    fn control_preference_does_not_imply_mandatory_media_encryption() {
        assert!(!requires_encrypted_media(0));
        assert!(!requires_encrypted_media(crate::ENC_CONTROL_V2));
        assert!(requires_encrypted_media(crate::ENC_VIDEO));
        assert!(requires_encrypted_media(crate::ENC_AUDIO));
    }

    #[test]
    fn encryption_negotiation_is_advertised_and_fail_closed() {
        // Pinned Starfire SdpInfo fixture: encryption_supported=5 means
        // control v2 (1) + audio (4), while encryption_requested=1 makes
        // control v2 mandatory. The negotiated mask preserves both bits.
        let pinned = SdpInfo {
            encryption_supported: crate::ENC_CONTROL_V2 | crate::ENC_AUDIO,
            encryption_requested: crate::ENC_CONTROL_V2,
            ..Default::default()
        };
        assert_eq!(selected_encryption(&pinned).unwrap(), 5);

        let sdp = SdpInfo {
            encryption_supported: crate::ENC_CONTROL_V2 | crate::ENC_VIDEO | crate::ENC_AUDIO,
            encryption_requested: crate::ENC_CONTROL_V2,
            ..Default::default()
        };
        assert_eq!(selected_encryption(&sdp).unwrap(), 7);

        let unsupported = SdpInfo {
            encryption_requested: 0x08,
            ..Default::default()
        };
        assert!(selected_encryption(&unsupported).is_err());

        let mandatory_missing = SdpInfo {
            encryption_supported: crate::ENC_CONTROL_V2,
            encryption_requested: crate::ENC_CONTROL_V2 | crate::ENC_VIDEO,
            ..Default::default()
        };
        assert!(selected_encryption(&mandatory_missing).is_err());
    }

    #[test]
    fn control_v2_selects_reliable_udp_13() {
        let cfg = AnnounceConfig {
            encryption_enabled: crate::ENC_CONTROL_V2,
            ..AnnounceConfig::default()
        };
        assert!(announce(&cfg, Codec::Hevc, "host").contains("useReliableUdp:13"));
    }

    #[test]
    fn negotiated_video_datagrams_fit_lan_and_overlay_mtu_with_encryption() {
        for (host, mtu) in [
            ("192.168.18.205", 1500),
            ("100.107.85.3", 1280),
            ("fd7a:115c:a1e0::1234", 1280),
            ("desktop.tailnet.ts.net", 1280),
        ] {
            for encryption_enabled in [0, crate::ENC_CONTROL_V2 | crate::ENC_VIDEO] {
                let cfg = AnnounceConfig {
                    encryption_enabled,
                    ..Default::default()
                };
                let sdp = announce(&cfg, Codec::Hevc, host);
                let packet_size: usize = sdp
                    .lines()
                    .find_map(|line| line.strip_prefix("a=x-nv-video[0].packetSize:"))
                    .unwrap()
                    .parse()
                    .unwrap();
                // Sunshine adds a 16-byte RTP header plus the 32-byte GCM
                // envelope; leave room for UDP and the larger IPv6 header.
                let encrypted_prefix = if encryption_enabled & crate::ENC_VIDEO != 0 {
                    32
                } else {
                    0
                };
                let wire_size = packet_size + 16 + encrypted_prefix + 48;
                assert!(
                    wire_size <= mtu,
                    "{host}: negotiated {wire_size} bytes exceeds MTU {mtu}"
                );
                let budget = if mtu == 1500 { 1392 } else { 1024 };
                assert_eq!(packet_size + encrypted_prefix, budget);
                assert_eq!(packet_size % 16, 0);
                assert!(sdp.contains(&format!(
                    "a=x-ss-general.encryptionEnabled:{encryption_enabled}"
                )));
            }
        }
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

    #[test]
    fn rtsp_url_parser_rejects_malformed_or_oversized_ports() {
        assert_eq!(port_from_url("rtsp://127.0.0.1:48010").unwrap(), 48010);
        assert_eq!(port_from_url("rtsp://[::1]:48010").unwrap(), 48010);
        assert_eq!(
            port_from_url_with_default("rtsp://sunshine", 48110).unwrap(),
            48110
        );
        assert_eq!(
            BoundedRtspClient::new("rtsp://[::1]:48010", Duration::from_secs(1))
                .unwrap()
                .target(),
            "rtsp://[::1]:48010"
        );
        assert!(port_from_url("rtsp://host:not-a-port").is_err());
        assert!(port_from_url("rtsp://host:0").is_err());
        assert!(port_from_url(&format!("rtsp://{}", "h".repeat(MAX_RTSP_URL_BYTES))).is_err());
    }

    #[test]
    fn bounded_rtsp_response_rejects_malformed_lengths_and_headers() {
        let mut truncated = Cursor::new(b"RTSP/1.0 200 OK\r\nContent-Length: 4\r\n\r\nx".to_vec());
        assert!(read_response(&mut truncated).is_err());

        let mut invalid_length =
            Cursor::new(b"RTSP/1.0 200 OK\r\nContent-Length: nope\r\n\r\n".to_vec());
        assert!(read_response(&mut invalid_length).is_err());

        let mut oversized_header = Cursor::new(
            [
                b"RTSP/1.0 200 OK\r\n".as_slice(),
                &vec![b'x'; MAX_RTSP_HEADER_BYTES],
            ]
            .concat(),
        );
        assert!(read_response(&mut oversized_header).is_err());
    }

    #[test]
    fn bounded_rtsp_response_limits_body_and_sdp_audio_metadata() {
        let mut oversized_body = Cursor::new(
            [
                b"RTSP/1.0 200 OK\r\n\r\n".as_slice(),
                &vec![b'x'; MAX_RTSP_BODY_BYTES + 1],
            ]
            .concat(),
        );
        assert!(read_response(&mut oversized_body).is_err());

        let sdp = (0..=MAX_SDP_SURROUND_PARAMS)
            .map(|_| "a=fmtp:97 surround-params=x\r\n")
            .collect::<String>();
        assert!(parse_sdp(sdp.as_bytes()).is_err());
    }

    #[test]
    fn sdp_security_attributes_fail_closed_on_malformed_or_conflicting_values() {
        assert!(parse_sdp(b"a=x-ss-general.encryptionRequested:not-a-number\r\n").is_err());
        assert!(
            parse_sdp(
                b"a=x-ss-general.encryptionRequested:1\r\na=x-ss-general.encryptionRequested:2\r\n"
            )
            .is_err()
        );
        assert!(parse_sdp(&[b'a', b'=', 0xff]).is_err());
    }

    #[test]
    fn rtsp_header_parser_rejects_non_utf8_and_random_malformed_responses() {
        let mut invalid = b"RTSP/1.0 200 OK\r\nX-Test: ".to_vec();
        invalid.push(0xff);
        invalid.extend_from_slice(b"\r\n\r\n");
        assert!(read_response(&mut Cursor::new(invalid)).is_err());

        let mut state = 0x9e37_79b9u32;
        for length in 0..=512 {
            let mut bytes = Vec::with_capacity(length);
            for _ in 0..length {
                state ^= state << 13;
                state ^= state >> 17;
                state ^= state << 5;
                bytes.push(state as u8);
            }
            let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                let _ = read_response(&mut Cursor::new(bytes));
            }));
            assert!(result.is_ok(), "random RTSP response panicked at {length}");
        }
    }

    #[test]
    fn announce_saturates_extreme_fps() {
        let c = AnnounceConfig {
            fps: u32::MAX,
            ..AnnounceConfig::default()
        };
        let body = announce(&c, Codec::Hevc, "127.0.0.1");
        assert!(body.contains("clientRefreshRateX100:4294967295"));
    }

    #[test]
    fn connect_bounded_zero_timeout_fails_promptly() {
        let started = Instant::now();
        let result = connect_bounded("127.0.0.1", 9, Duration::ZERO);
        assert!(result.is_err());
        assert!(started.elapsed() < Duration::from_millis(250));
    }
}
