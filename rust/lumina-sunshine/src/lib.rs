//! Bounded Sunshine GameStream protocol backend.
//!
//! This crate owns only authenticated session setup and encoded access units;
//! platform decoders and FFI live above it. Starfire is Apache-2.0; see
//! `NOTICE-STARFIRE` and the pinned dependency revision in `Cargo.toml`.

use serde::{Deserialize, Serialize};
use starfire_core::launch::{LaunchConfig, PairedClient};
use starfire_core::pairing::{ClientIdentity, PairingClient};
use starfire_core::rtsp::AnnounceConfig;
use starfire_core::video::AccessUnit;
pub use starfire_core::video::Codec;
use std::collections::VecDeque;
use std::net::{IpAddr, SocketAddr, ToSocketAddrs, UdpSocket};
use std::time::{Duration, Instant};
mod audio_fec;
mod input_crypto;
mod media_crypto;
mod pairing;
mod reassembly;
mod rtsp;
mod timing;

pub use timing::{
    AvSyncDecision, SyncAction, SyncConfidence, AUDIO_CLOCK_RATE_HZ, AUDIO_STARTUP_LATENCY_US,
    MAX_AUDIO_QUEUE_AGE_US, MAX_AV_SKEW_US, MAX_VIDEO_QUEUE_AGE_US, MAX_VIDEO_QUEUE_FRAMES,
};

const MAX_DATAGRAM: usize = 2048;
const MAX_PACKETS_PER_POLL: usize = 32;
const VIDEO_RECEIVE_BUFFER_BYTES: usize = 4 * 1024 * 1024;
const MAX_AUDIO_PACKETS_PER_POLL: usize = 8;
const MAX_AUDIO_QUEUE: usize = 32;
pub const MAX_AUDIO_QUEUE_PACKETS: usize = MAX_AUDIO_QUEUE;
const MAX_DEVICE_NAME_BYTES: usize = 128;
const MAX_SERVER_CERT_DER: usize = 64 * 1024;
const STALL_TIMEOUT: Duration = Duration::from_secs(10);
const AUDIO_RTP_HEADER_LEN: usize = 12;
const AUDIO_OPUS_PAYLOAD_TYPE: u8 = 97;
const AUDIO_FEC_PAYLOAD_TYPE: u8 = 127;
pub(crate) const ENC_CONTROL_V2: u32 = 0x01;
pub(crate) const ENC_VIDEO: u32 = 0x02;
pub(crate) const ENC_AUDIO: u32 = 0x04;
// Sunshine codec-mode bits validated by the host capture fixtures. Starfire's
// provisional CodecCaps mapping predates these values and is not used here.
const CODEC_AV1_MAIN8: u32 = 0x10000;
const CODEC_HEVC_MAIN8: u32 = 0x100;
const CODEC_H264: u32 = 0x1;
const DEFAULT_SUNSHINE_PORT: u16 = 47_989;
const MIN_SUNSHINE_PORT: u16 = 1_029;
const MAX_SUNSHINE_PORT: u16 = 65_514;

fn codec_advertised(mask: u32, codec: Codec) -> bool {
    match codec {
        Codec::Av1 => mask & CODEC_AV1_MAIN8 != 0,
        Codec::Hevc => mask & CODEC_HEVC_MAIN8 != 0,
        Codec::H264 => mask & CODEC_H264 != 0,
    }
}

fn can_resume_desktop(current_game: u32, desktop_app_id: &str) -> bool {
    current_game != 0 && current_game.to_string() == desktop_app_id
}

/// A Sunshine endpoint is expressed using the configurable base port. Sunshine
/// derives HTTPS, RTSP, video, control, and audio ports from this value; the
/// RTSP SETUP response remains authoritative for the server-side media ports.
/// Keeping this separate from [`Identity`] is deliberate: a pinned certificate
/// is not tied to one DNS result or address family.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SunshineEndpoint {
    host: String,
    base_port: u16,
}

impl SunshineEndpoint {
    pub const DEFAULT_PORT: u16 = DEFAULT_SUNSHINE_PORT;

    pub fn parse(value: &str) -> Result<Self, Error> {
        if value.is_empty() || value.len() > 320 || value.chars().any(char::is_whitespace) {
            return Err(Error::InvalidEndpoint(
                "endpoint must be non-empty and bounded".into(),
            ));
        }

        let (host, base_port) = if let Some(rest) = value.strip_prefix('[') {
            let (host, suffix) = rest
                .split_once(']')
                .ok_or_else(|| Error::InvalidEndpoint("IPv6 endpoint is not closed".into()))?;
            let port = match suffix {
                "" => DEFAULT_SUNSHINE_PORT,
                value => value
                    .strip_prefix(':')
                    .ok_or_else(|| {
                        Error::InvalidEndpoint("IPv6 endpoint has a malformed port".into())
                    })
                    .and_then(parse_base_port)?,
            };
            (host, port)
        } else if value.matches(':').count() == 1 {
            let (host, port) = value
                .rsplit_once(':')
                .ok_or_else(|| Error::InvalidEndpoint("endpoint has a malformed port".into()))?;
            (host, parse_base_port(port)?)
        } else if value.contains(':') {
            return Err(Error::InvalidEndpoint(
                "IPv6 endpoint must use [address]:port notation".into(),
            ));
        } else {
            (value, DEFAULT_SUNSHINE_PORT)
        };

        Self::new(host, base_port)
    }

    pub fn new(host: impl AsRef<str>, base_port: u16) -> Result<Self, Error> {
        if !(MIN_SUNSHINE_PORT..=MAX_SUNSHINE_PORT).contains(&base_port) {
            return Err(Error::InvalidEndpoint(format!(
                "base port must be between {MIN_SUNSHINE_PORT} and {MAX_SUNSHINE_PORT}"
            )));
        }
        Ok(Self {
            host: normalize_host(host.as_ref())?,
            base_port,
        })
    }

    pub fn host(&self) -> &str {
        &self.host
    }

    pub fn base_port(&self) -> u16 {
        self.base_port
    }

    pub fn https_port(&self) -> u16 {
        self.base_port - 5
    }

    pub fn pairing_port(&self) -> u16 {
        self.base_port
    }

    pub fn rtsp_port(&self) -> u16 {
        self.base_port + 21
    }

    pub fn video_port(&self) -> u16 {
        self.base_port + 9
    }

    pub fn control_port(&self) -> u16 {
        self.base_port + 10
    }

    pub fn audio_port(&self) -> u16 {
        self.base_port + 11
    }

    fn address(&self, port: u16) -> String {
        if self.host.parse::<IpAddr>().is_ok_and(|ip| ip.is_ipv6()) {
            format!("[{}]:{port}", self.host)
        } else {
            format!("{}:{port}", self.host)
        }
    }

    fn rtsp_url(&self, port: u16) -> String {
        format!("rtsp://{}", self.address(port))
    }
}

fn parse_base_port(value: &str) -> Result<u16, Error> {
    if value.is_empty() || !value.bytes().all(|byte| byte.is_ascii_digit()) {
        return Err(Error::InvalidEndpoint("base port is not numeric".into()));
    }
    let port = value
        .parse::<u16>()
        .map_err(|_| Error::InvalidEndpoint("base port is out of range".into()))?;
    if !(MIN_SUNSHINE_PORT..=MAX_SUNSHINE_PORT).contains(&port) {
        return Err(Error::InvalidEndpoint(format!(
            "base port must be between {MIN_SUNSHINE_PORT} and {MAX_SUNSHINE_PORT}"
        )));
    }
    Ok(port)
}

fn normalize_host(host: &str) -> Result<String, Error> {
    if host.is_empty() || host.len() > 253 || host.chars().any(char::is_control) {
        return Err(Error::InvalidEndpoint(
            "host is empty or exceeds the 253-byte limit".into(),
        ));
    }
    if let Ok(address) = host.parse::<IpAddr>() {
        return Ok(address.to_string());
    }
    if host.contains(':') || host.contains('/') || host.contains('\\') || host.contains('?') {
        return Err(Error::InvalidEndpoint(
            "host is not a DNS name or IP literal".into(),
        ));
    }
    if !host.split('.').all(|label| {
        !label.is_empty()
            && label.len() <= 63
            && label
                .as_bytes()
                .first()
                .is_some_and(u8::is_ascii_alphanumeric)
            && label
                .as_bytes()
                .last()
                .is_some_and(u8::is_ascii_alphanumeric)
            && label
                .bytes()
                .all(|byte| byte.is_ascii_alphanumeric() || byte == b'-')
    }) {
        return Err(Error::InvalidEndpoint(
            "host is not a valid DNS name".into(),
        ));
    }
    Ok(host.to_owned())
}

#[derive(Debug, thiserror::Error)]
pub enum Error {
    #[error("invalid Sunshine endpoint: {0}")]
    InvalidEndpoint(String),
    #[error("Sunshine endpoint could not be resolved: {0}")]
    EndpointResolution(String),
    #[error("Sunshine {stream} receive socket unavailable: {reason}")]
    ReceiveSocketUnavailable {
        stream: &'static str,
        reason: String,
    },
    #[error("protocol: {0}")]
    Protocol(String),
    #[error("invalid identity: {0}")]
    Identity(String),
    #[error("requested codec {requested:?} is not advertised by the host")]
    CodecUnavailable { requested: Codec },
    #[error("stream stalled for more than {0:?}")]
    Stalled(Duration),
    #[error("frame packet exceeds {MAX_DATAGRAM} bytes")]
    DatagramTooLarge,
    #[error("host has an active game session")]
    HostBusy,
}

impl From<starfire_core::Error> for Error {
    fn from(value: starfire_core::Error) -> Self {
        Self::Protocol(value.to_string())
    }
}
impl From<std::io::Error> for Error {
    fn from(value: std::io::Error) -> Self {
        Self::Protocol(value.to_string())
    }
}

/// Persist this structure; the optional server certificate is the DER returned
/// by the PIN pairing ladder and is always used for subsequent mTLS.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct Identity {
    pub device_name: String,
    pub unique_id: String,
    pub cert_pem: String,
    pub key_pem: String,
    #[serde(default)]
    pub server_cert_der: Option<Vec<u8>>,
}

impl Identity {
    pub fn generate(device_name: impl Into<String>) -> Result<Self, Error> {
        let inner = ClientIdentity::generate(&device_name.into())?;
        Ok(Self {
            device_name: inner.device_name,
            unique_id: inner.unique_id,
            cert_pem: inner.cert_pem,
            key_pem: inner.key_pem,
            server_cert_der: None,
        })
    }

    fn inner(&self) -> ClientIdentity {
        ClientIdentity {
            unique_id: self.unique_id.clone(),
            device_name: self.device_name.clone(),
            cert_pem: self.cert_pem.clone(),
            key_pem: self.key_pem.clone(),
        }
    }
}

/// Run the PIN ladder and return a persistable identity. Pairing cannot bypass
/// host certificate validation: the returned certificate is mandatory for mTLS.
pub fn pair(host: &str, pin: &str, identity: Identity) -> Result<Identity, Error> {
    let endpoint = SunshineEndpoint::parse(host)?;
    pair_endpoint(&endpoint, pin, identity)
}

pub fn pair_endpoint(
    endpoint: &SunshineEndpoint,
    pin: &str,
    mut identity: Identity,
) -> Result<Identity, Error> {
    if pin.len() != 4 || !pin.bytes().all(|b| b.is_ascii_digit()) {
        return Err(Error::Identity(
            "PIN must contain four decimal digits".into(),
        ));
    }
    if identity.device_name.is_empty() || identity.device_name.len() > MAX_DEVICE_NAME_BYTES {
        return Err(Error::Identity(
            "device name exceeds the 128-byte pairing limit".into(),
        ));
    }
    let mut inner = identity.inner();
    if inner.unique_id.len() != 16 || !inner.unique_id.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err(Error::Identity("invalid client identifier".into()));
    }
    inner.device_name = pairing::query_component(&inner.device_name);
    let mut pairing_client =
        PairingClient::new(endpoint.host(), endpoint.pairing_port(), inner.clone());
    pairing_client.timeout = Duration::from_secs(120);
    let salt = starfire_core::pairing::crypto::random_bytes::<16>()?;
    let server_der = pairing::pair_verified(&pairing_client, &salt, pin)?;
    let https = starfire_core::https::HttpsClient::new(
        &inner.cert_pem,
        &inner.key_pem,
        Some(server_der.clone()),
    )?;
    pairing_client.pair_challenge(&https, endpoint.https_port())?;
    identity.server_cert_der = Some(server_der);
    Ok(identity)
}

/// Owns a newly launched host session until the local transport has completed
/// setup. Any error after `/launch` therefore cancels only the launch owned by
/// this attempt; a resumed or independently owned host session is untouched.
struct SessionSetup {
    client: Option<PairedClient>,
    launched: bool,
}

impl SessionSetup {
    fn new(client: PairedClient) -> Self {
        Self {
            client: Some(client),
            launched: false,
        }
    }

    fn client(&self) -> &PairedClient {
        self.client.as_ref().expect("setup client is present")
    }

    fn mark_launched(&mut self) {
        self.launched = true;
    }

    fn disarm(mut self) -> PairedClient {
        self.launched = false;
        self.client.take().expect("setup client is present")
    }
}

impl Drop for SessionSetup {
    fn drop(&mut self) {
        if self.launched {
            if let Some(client) = self.client.as_ref() {
                let _ = client.cancel();
            }
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SessionConfig {
    pub width: u32,
    pub height: u32,
    pub fps: u32,
    pub bitrate_kbps: u32,
    pub codec: Codec,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EncodedFrame {
    pub payload: Vec<u8>,
    pub width: u32,
    pub height: u32,
    pub keyframe: bool,
    pub timestamp: u64,
    /// The wrapping Sunshine frame counter, retained separately from the
    /// legacy `timestamp` field which older callers treat as a frame number.
    pub frame_index: u32,
    /// Host-side processing latency from the Sunshine short-frame header.
    pub host_latency_tenths_ms: u16,
    /// Session-local monotonic arrival time when the complete access unit was
    /// assembled. This is not a wall clock or a remote host timestamp.
    pub local_timestamp_us: u64,
    /// Arrival-anchored frame timeline and capture estimate. The latter
    /// subtracts `host_latency_tenths_ms` and may be negative near startup.
    pub frame_timestamp_us: i64,
    pub capture_timestamp_us: i64,
    pub sync_decision: AvSyncDecision,
    pub codec: Codec,
}

/// The two audio RTP packet classes emitted by the pinned Sunshine protocol
/// fixtures. FEC is consumed by recovery before the audio delivery queue;
/// it is never handed to an Opus decoder as if it were audio.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum AudioPacketKind {
    Opus,
    Fec,
}

/// A validated, still-encoded Sunshine audio event.
///
/// `payload` is the RTP payload after any CSRC/extension header and padding.
/// For [`AudioPacketKind::Opus`] it is an Opus packet; for
/// [`AudioPacketKind::Fec`] it is parity data. This backend deliberately does
/// not claim to decrypt, decode, play, or synchronize these bytes. The RTP
/// sequence and timestamp are exposed so a platform audio stage can add those
/// responsibilities without having to re-parse the network datagram.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AudioPacket {
    pub kind: AudioPacketKind,
    pub sequence: u16,
    pub timestamp: u32,
    pub ssrc: u32,
    pub marker: bool,
    pub payload: Vec<u8>,
}

/// An audio packet annotated with the session-local timing contract. The RTP
/// timestamp is still the source of the media timeline; the local timestamp is
/// only the monotonic arrival anchor used because Sunshine does not transmit a
/// common absolute capture clock for audio and video.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TimedAudioPacket {
    pub packet: AudioPacket,
    pub local_timestamp_us: u64,
    pub media_timestamp_us: i64,
    pub presentation_timestamp_us: i64,
    pub sync_decision: AvSyncDecision,
}

/// Why an inbound audio datagram was rejected before it entered the bounded
/// queue. No malformed packet is allowed to reach a future decoder.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum AudioPacketError {
    #[error("RTP header is truncated")]
    TruncatedHeader,
    #[error("RTP version is not 2")]
    UnsupportedVersion,
    #[error("RTP CSRC/extension header is truncated")]
    TruncatedExtension,
    #[error("RTP extension length overflows the packet")]
    InvalidExtensionLength,
    #[error("RTP padding is invalid")]
    InvalidPadding,
    #[error("audio RTP datagram exceeds {MAX_DATAGRAM} bytes")]
    DatagramTooLarge,
    #[error("audio RTP payload type {0} is unsupported")]
    UnsupportedPayloadType(u8),
    #[error("audio RTP payload is empty")]
    EmptyPayload,
}

impl AudioPacket {
    /// Parse one Sunshine audio RTP datagram without decoding or decrypting it.
    ///
    /// Payload types 97 (Opus data) and 127 (audio FEC) are the values captured
    /// by the pinned Starfire protocol implementation. Standard RTP marker,
    /// CSRC, extension, and padding fields are honored so the returned payload
    /// cannot accidentally include transport metadata.
    pub fn parse(datagram: &[u8]) -> Result<Self, AudioPacketError> {
        if datagram.len() > MAX_DATAGRAM {
            return Err(AudioPacketError::DatagramTooLarge);
        }
        if datagram.len() < AUDIO_RTP_HEADER_LEN {
            return Err(AudioPacketError::TruncatedHeader);
        }
        if datagram[0] >> 6 != 2 {
            return Err(AudioPacketError::UnsupportedVersion);
        }

        let csrc_count = usize::from(datagram[0] & 0x0f);
        let csrc_bytes = csrc_count * 4;
        let mut payload_start = AUDIO_RTP_HEADER_LEN
            .checked_add(csrc_bytes)
            .ok_or(AudioPacketError::InvalidExtensionLength)?;
        if payload_start > datagram.len() {
            return Err(AudioPacketError::TruncatedExtension);
        }

        if datagram[0] & 0x10 != 0 {
            if datagram.len() - payload_start < 4 {
                return Err(AudioPacketError::TruncatedExtension);
            }
            let extension_words = usize::from(u16::from_be_bytes([
                datagram[payload_start + 2],
                datagram[payload_start + 3],
            ]));
            let extension_bytes = extension_words
                .checked_mul(4)
                .and_then(|n| n.checked_add(4))
                .ok_or(AudioPacketError::InvalidExtensionLength)?;
            payload_start = payload_start
                .checked_add(extension_bytes)
                .ok_or(AudioPacketError::InvalidExtensionLength)?;
            if payload_start > datagram.len() {
                return Err(AudioPacketError::InvalidExtensionLength);
            }
        }

        let mut payload_end = datagram.len();
        if datagram[0] & 0x20 != 0 {
            let padding = usize::from(*datagram.last().unwrap_or(&0));
            if padding == 0 || padding > payload_end - payload_start {
                return Err(AudioPacketError::InvalidPadding);
            }
            let padding_start = payload_end - padding;
            if datagram[padding_start..payload_end]
                .iter()
                .any(|byte| usize::from(*byte) != padding)
            {
                return Err(AudioPacketError::InvalidPadding);
            }
            payload_end = padding_start;
        }
        if payload_end <= payload_start {
            return Err(AudioPacketError::EmptyPayload);
        }

        let payload_type = datagram[1] & 0x7f;
        let kind = match payload_type {
            AUDIO_OPUS_PAYLOAD_TYPE => AudioPacketKind::Opus,
            AUDIO_FEC_PAYLOAD_TYPE => AudioPacketKind::Fec,
            other => return Err(AudioPacketError::UnsupportedPayloadType(other)),
        };

        Ok(Self {
            kind,
            sequence: u16::from_be_bytes([datagram[2], datagram[3]]),
            timestamp: u32::from_be_bytes([datagram[4], datagram[5], datagram[6], datagram[7]]),
            ssrc: u32::from_be_bytes([datagram[8], datagram[9], datagram[10], datagram[11]]),
            marker: datagram[1] & 0x80 != 0,
            payload: datagram[payload_start..payload_end].to_vec(),
        })
    }
}

/// Counters for the bounded audio ingest path. Invalid and overflowed packets
/// are observable rather than silently disappearing with the old drain loop.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct AudioStats {
    pub datagrams_received: u64,
    pub valid_packets: u64,
    pub delivered_packets: u64,
    pub dropped_packets: u64,
    pub malformed_packets: u64,
    pub opus_packets: u64,
    pub fec_packets: u64,
    pub recovered_packets: u64,
    pub reordered_packets: u64,
    pub duplicate_packets: u64,
    pub out_of_order_packets: u64,
    pub expired_packets: u64,
    pub startup_holds: u64,
    pub queue_depth: u32,
    pub max_queue_depth: u32,
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct QueuedAudioPacket {
    timed: TimedAudioPacket,
}

#[derive(Debug, Default)]
struct AudioQueue {
    packets: VecDeque<QueuedAudioPacket>,
    stats: AudioStats,
    last_delivered_sequence: Option<u16>,
    startup_started_us: Option<u64>,
}

impl AudioQueue {
    fn record_datagram(&mut self) {
        self.stats.datagrams_received += 1;
    }

    fn record_malformed(&mut self) {
        self.stats.malformed_packets += 1;
    }

    fn push(&mut self, timed: TimedAudioPacket) {
        self.stats.valid_packets += 1;
        match timed.packet.kind {
            AudioPacketKind::Opus => self.stats.opus_packets += 1,
            AudioPacketKind::Fec => {
                self.stats.fec_packets += 1;
                return;
            }
        }

        self.evict_expired(timed.local_timestamp_us);
        self.startup_started_us
            .get_or_insert(timed.local_timestamp_us);

        if self
            .last_delivered_sequence
            .is_some_and(|last| timing::serial_delta_u16(timed.packet.sequence, last) <= 0)
        {
            self.stats.out_of_order_packets += 1;
            self.stats.dropped_packets += 1;
            return;
        }
        if self.packets.iter().any(|queued| {
            queued.timed.packet.sequence == timed.packet.sequence
                && queued.timed.packet.ssrc == timed.packet.ssrc
        }) {
            self.stats.duplicate_packets += 1;
            self.stats.dropped_packets += 1;
            return;
        }

        let insert_at = self.packets.iter().position(|queued| {
            timing::serial_delta_u16(timed.packet.sequence, queued.timed.packet.sequence) < 0
        });
        if insert_at.is_some() {
            self.stats.reordered_packets += 1;
        }
        // If the queue is full and this packet belongs before its oldest
        // member, dropping the packet is preferable to evicting a newer one.
        if self.packets.len() == MAX_AUDIO_QUEUE && insert_at == Some(0) {
            self.stats.dropped_packets += 1;
            return;
        }
        match insert_at {
            Some(index) => self.packets.insert(index, QueuedAudioPacket { timed }),
            None => self.packets.push_back(QueuedAudioPacket { timed }),
        }
        if self.packets.len() > MAX_AUDIO_QUEUE {
            self.packets.pop_front();
            self.stats.dropped_packets += 1;
        }
        self.stats.max_queue_depth = self.stats.max_queue_depth.max(self.packets.len() as u32);
        self.stats.queue_depth = self.packets.len() as u32;
    }

    fn pop_ready(&mut self, now_us: u64) -> Option<TimedAudioPacket> {
        if !self.startup_started_us.is_some_and(|started| {
            now_us >= started.saturating_add(timing::AUDIO_STARTUP_LATENCY_US)
        }) {
            if !self.packets.is_empty() {
                self.stats.startup_holds += 1;
            }
            return None;
        }
        let packet = self.packets.pop_front().map(|queued| queued.timed);
        if let Some(packet) = packet.as_ref() {
            self.last_delivered_sequence = Some(packet.packet.sequence);
            self.stats.delivered_packets += 1;
        }
        self.stats.queue_depth = self.packets.len() as u32;
        packet
    }

    fn evict_expired(&mut self, now_us: u64) {
        while let Some(index) = self.packets.iter().position(|queued| {
            now_us.saturating_sub(queued.timed.local_timestamp_us) > timing::MAX_AUDIO_QUEUE_AGE_US
        }) {
            self.packets.remove(index);
            self.stats.expired_packets += 1;
            self.stats.dropped_packets += 1;
        }
        self.stats.queue_depth = self.packets.len() as u32;
    }

    fn stats(&self) -> AudioStats {
        self.stats
    }
}

/// Bounded encoded-video delivery. If pressure or expiry can remove any frame
/// from a dependency chain, the queue is flushed, interframes are withheld
/// until a fresh keyframe arrives, and the session asks the host for one at its
/// normal rate limit.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct VideoStats {
    pub queue_depth: u32,
    pub delivered_frames: u64,
    pub dropped_frames: u64,
    pub stale_frames: u64,
    pub expired_frames: u64,
    pub max_queue_depth: u32,
    pub keyframe_requests: u64,
}

/// Cumulative receive-path counters for one Sunshine session. Reassembly
/// loss events count broken reference chains rather than every withheld P-frame.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct VideoTransportStats {
    pub datagrams_received: u64,
    pub authentication_failures: u64,
    pub reassembly_loss_events: u64,
    pub assembled_frames: u64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct QueuedVideoFrame {
    frame: EncodedFrame,
}

#[derive(Debug, Default)]
struct VideoQueue {
    frames: VecDeque<QueuedVideoFrame>,
    stats: VideoStats,
    last_delivered_frame: Option<u32>,
    awaiting_keyframe: bool,
    pending_keyframe_request: bool,
}

impl VideoQueue {
    fn push(&mut self, frame: EncodedFrame) {
        self.evict_expired(frame.local_timestamp_us);
        if self
            .last_delivered_frame
            .is_some_and(|last| timing::serial_delta_u32(frame.frame_index, last) <= 0)
        {
            self.stats.stale_frames += 1;
            self.stats.dropped_frames += 1;
            return;
        }
        if self.awaiting_keyframe && !frame.keyframe {
            self.stats.dropped_frames += 1;
            return;
        }
        if frame.keyframe {
            if self.awaiting_keyframe {
                self.frames.clear();
            }
            self.awaiting_keyframe = false;
        }

        if self.frames.len() >= timing::MAX_VIDEO_QUEUE_FRAMES {
            if frame.keyframe {
                self.frames.clear();
            } else {
                self.stats.dropped_frames += 1;
                self.invalidate_chain();
                return;
            }
        }

        self.frames.push_back(QueuedVideoFrame { frame });
        self.stats.max_queue_depth = self.stats.max_queue_depth.max(self.frames.len() as u32);
        self.stats.queue_depth = self.frames.len() as u32;
    }

    fn pop(&mut self, now_us: u64) -> Option<EncodedFrame> {
        self.evict_expired(now_us);
        if self.awaiting_keyframe {
            self.frames.clear();
            self.stats.queue_depth = 0;
            return None;
        }
        let frame = self.frames.pop_front().map(|queued| queued.frame);
        if let Some(frame) = frame.as_ref() {
            self.last_delivered_frame = Some(frame.frame_index);
            self.stats.delivered_frames += 1;
        }
        self.stats.queue_depth = self.frames.len() as u32;
        frame
    }

    fn evict_expired(&mut self, now_us: u64) {
        let mut evicted = false;
        while let Some(index) = self.frames.iter().position(|queued| {
            now_us.saturating_sub(queued.frame.local_timestamp_us) > timing::MAX_VIDEO_QUEUE_AGE_US
        }) {
            self.frames.remove(index).expect("position found");
            self.stats.expired_frames += 1;
            self.stats.dropped_frames += 1;
            evicted = true;
        }
        if evicted {
            self.invalidate_chain();
        }
        self.stats.queue_depth = self.frames.len() as u32;
    }

    /// Dropping any encoded frame can invalidate later reference pictures when
    /// dependency metadata is unavailable. Flush the whole chain and request
    /// one fresh random-access frame; repeated drops stay rate-limited until it
    /// arrives.
    fn invalidate_chain(&mut self) {
        self.stats.dropped_frames += self.frames.len() as u64;
        self.frames.clear();
        if !self.awaiting_keyframe {
            self.awaiting_keyframe = true;
            self.stats.keyframe_requests += 1;
            self.pending_keyframe_request = true;
        }
        self.stats.queue_depth = 0;
    }

    fn keyframe_request_pending(&self) -> bool {
        self.pending_keyframe_request
    }

    fn clear_keyframe_request(&mut self) {
        self.pending_keyframe_request = false;
    }

    fn stats(&self) -> VideoStats {
        self.stats
    }
}

pub struct Session {
    client: PairedClient,
    control: starfire_core::control::ControlChannel,
    video: UdpSocket,
    audio: UdpSocket,
    ping_payload: Vec<u8>,
    ping_seq: u32,
    last_ping: Instant,
    last_control_ping: Instant,
    depacketizer: reassembly::Reassembler,
    audio_queue: AudioQueue,
    audio_fec: audio_fec::AudioFec,
    video_queue: VideoQueue,
    media_clock: timing::SessionMediaClock,
    config: SessionConfig,
    last_frame: Instant,
    owned_launch: bool,
    last_idr: Instant,
    last_loss_report: Instant,
    loss_count: i32,
    video_datagrams_received: u64,
    video_authentication_failures: u64,
    video_assembled_frames: u64,
    input_cipher: input_crypto::InputCipher,
    control_cipher: Option<media_crypto::ControlCipher>,
    video_cipher: Option<media_crypto::VideoDecryptor>,
    audio_cipher: Option<media_crypto::AudioDecryptor>,
    input_rel_remainder: (f32, f32),
    input_scroll_remainder: (f32, f32),
}

/// A caller-owned input event. Text uses Sunshine's UTF-8 input extension;
/// key events remain available for navigation and explicit key chords.
#[derive(Debug, Clone, PartialEq)]
pub enum InputEvent {
    MoveAbsolute { x: f32, y: f32 },
    MoveRelative { dx: f32, dy: f32 },
    Button { button: u8, pressed: bool },
    Scroll { dx: f32, dy: f32 },
    Key { key_code: u32, pressed: bool },
    Text(String),
}

impl Session {
    /// Start only after codec policy has selected an advertised codec. This
    /// method never cancels an existing host session before launching.
    pub fn start(host: &str, identity: &Identity, config: SessionConfig) -> Result<Self, Error> {
        let endpoint = SunshineEndpoint::parse(host)?;
        Self::start_endpoint(&endpoint, identity, config)
    }

    pub fn start_endpoint(
        endpoint: &SunshineEndpoint,
        identity: &Identity,
        config: SessionConfig,
    ) -> Result<Self, Error> {
        if config.width == 0
            || config.height == 0
            || config.width > 7680
            || config.height > 4320
            || config.fps == 0
            || config.fps > 240
            || config.bitrate_kbps == 0
            || config.bitrate_kbps > 200_000
        {
            return Err(Error::Protocol(
                "invalid bounded stream configuration".into(),
            ));
        }
        let cert = identity.server_cert_der.clone().ok_or_else(|| {
            Error::Identity("identity has no PIN-validated server certificate".into())
        })?;
        if cert.len() > MAX_SERVER_CERT_DER {
            return Err(Error::Identity(
                "identity server certificate exceeds the 64 KiB limit".into(),
            ));
        }
        let https = starfire_core::https::HttpsClient::new(
            &identity.cert_pem,
            &identity.key_pem,
            Some(cert),
        )?;
        let mut setup = SessionSetup::new(PairedClient::new(
            https,
            endpoint.host(),
            endpoint.https_port(),
            &identity.unique_id,
        ));
        let launch = LaunchConfig {
            width: config.width,
            height: config.height,
            fps: config.fps,
            ..Default::default()
        };
        let info = setup.client().server_info()?;
        let codec_ok = codec_advertised(info.server_codec_mode_support.unwrap_or(0), config.codec);
        if !codec_ok {
            return Err(Error::CodecUnavailable {
                requested: config.codec,
            });
        }
        let app_id = setup
            .client()
            .applist()?
            .into_iter()
            .find(|app| app.title.eq_ignore_ascii_case("Desktop"))
            .map(|app| app.id)
            .ok_or_else(|| Error::Protocol("Desktop app is not advertised".into()))?;
        let current_game = info.current_game.unwrap_or(0);
        let resumed = if current_game != 0 {
            // Sunshine's /resume is authenticated but does not identify the
            // prior stream owner. Restrict it to the advertised Desktop app;
            // it is non-destructive and Sunshine decides whether capacity is
            // available. Never call /cancel here.
            if !can_resume_desktop(current_game, &app_id) {
                return Err(Error::HostBusy);
            }
            Some(
                setup
                    .client()
                    .resume(&launch)
                    .map_err(|_| Error::HostBusy)?,
            )
        } else {
            None
        };
        let announced = AnnounceConfig {
            width: config.width,
            height: config.height,
            fps: config.fps,
            bitrate_kbps: config.bitrate_kbps,
            ..Default::default()
        };
        let owns_launched_app = resumed.is_none();
        let launched = match resumed {
            Some(session) => session,
            None => setup.client().launch(&app_id, &launch)?,
        };
        if owns_launched_app {
            setup.mark_launched();
        }
        let rtsp_port = rtsp::port_from_url_with_default(&launched.rtsp_url, endpoint.rtsp_port())?;
        // Bind before RTSP SETUP so the advertised client ports belong to
        // this session. Fixed 50000/50001 ports made two viewers contend for
        // the same receive sockets and could fail an unrelated session.
        let ReceiveSockets { video, audio } = allocate_receive_sockets(endpoint)?;
        let client_ports = rtsp::ClientPorts {
            video: video.local_addr()?.port(),
            audio: audio.local_addr()?.port(),
        };
        let setup_result = rtsp::handshake(
            &endpoint.rtsp_url(rtsp_port),
            &announced,
            config.codec,
            client_ports,
        )?;
        let encryption_enabled = rtsp::selected_encryption(&setup_result.sdp)?;
        let addr = resolve_host(endpoint, setup_result.ports.control_port)?;
        let control = starfire_core::control::ControlChannel::connect(
            addr,
            setup_result.control_connect_data,
            1,
            0,
            Duration::from_secs(6),
        )?;
        connect_socket(&video, endpoint, setup_result.ports.video_port, "video")?;
        connect_socket(&audio, endpoint, setup_result.ports.audio_port, "audio")?;
        let client = setup.disarm();
        let mut out = Self {
            client,
            control,
            video,
            audio,
            ping_payload: setup_result.ping_payload,
            ping_seq: 0,
            last_ping: Instant::now() - Duration::from_secs(1),
            last_control_ping: Instant::now() - Duration::from_secs(1),
            depacketizer: reassembly::Reassembler::new(config.codec),
            audio_queue: AudioQueue::default(),
            audio_fec: audio_fec::AudioFec::default(),
            video_queue: VideoQueue::default(),
            media_clock: timing::SessionMediaClock::new(config.fps),
            config,
            last_frame: Instant::now(),
            owned_launch: owns_launched_app,
            last_idr: Instant::now() - Duration::from_secs(1),
            last_loss_report: Instant::now(),
            loss_count: 0,
            video_datagrams_received: 0,
            video_authentication_failures: 0,
            video_assembled_frames: 0,
            input_cipher: input_crypto::InputCipher::new(&launched.rikey, launched.rikey_id),
            control_cipher: (encryption_enabled & ENC_CONTROL_V2 != 0)
                .then(|| media_crypto::ControlCipher::new(&launched.rikey)),
            video_cipher: (encryption_enabled & ENC_VIDEO != 0)
                .then(|| media_crypto::VideoDecryptor::new(&launched.rikey)),
            audio_cipher: (encryption_enabled & ENC_AUDIO != 0)
                .then(|| media_crypto::AudioDecryptor::new(&launched.rikey, launched.rikey_id)),
            input_rel_remainder: (0.0, 0.0),
            input_scroll_remainder: (0.0, 0.0),
        };
        out.maintain_connection()?;
        if out.request_idr().is_ok() {
            out.last_idr = Instant::now();
        }
        Ok(out)
    }

    fn ping(&mut self) {
        let mut packet = [0u8; 20];
        if self.ping_payload.len() == 16 {
            packet[..16].copy_from_slice(&self.ping_payload);
            packet[16..].copy_from_slice(&self.ping_seq.to_be_bytes());
            self.ping_seq = self.ping_seq.wrapping_add(1);
            let _ = self.video.send(&packet);
            let _ = self.audio.send(&packet);
            self.last_ping = Instant::now();
        } else {
            // The ANNOUNCE advertises ML feature flags 0, so Sunshine's
            // compatible legacy hole-punch is the literal four-byte PING.
            let _ = self.video.send(b"PING");
            let _ = self.audio.send(b"PING");
            self.last_ping = Instant::now();
        }
    }

    pub fn poll_frame(&mut self) -> Result<Option<EncodedFrame>, Error> {
        self.poll_frame_timed()
    }

    /// Service transport liveness without waiting for media or decoding it.
    /// FFI calls this from its input owner while presentation is idle or busy.
    pub fn maintain_connection(&mut self) -> Result<(), Error> {
        self.poll_control()?;
        // The native command owner pumps ingress independently of decoding.
        // Queued access units retain their ingestion timestamp; a slow decoder
        // now reaches the bounded queue instead of hiding backlog in UDP.
        self.ingest_video()?;
        self.drain_audio()?;
        self.service_video_recovery()?;
        if self.last_ping.elapsed() >= Duration::from_millis(200) {
            self.ping();
        }
        if self.last_control_ping.elapsed() >= Duration::from_millis(500) {
            self.send_control_packet(&periodic_control_ping())?;
            self.last_control_ping = Instant::now();
        }
        Ok(())
    }

    /// Poll one bounded, timing-annotated encoded access unit. The queue is
    /// count- and age-bounded; under pressure it invalidates the encoded chain
    /// and requests a fresh keyframe when dependency continuity is uncertain.
    pub fn poll_frame_timed(&mut self) -> Result<Option<EncodedFrame>, Error> {
        self.maintain_connection()?;
        if let Some(frame) = self.video_queue.pop(self.media_clock.now_us()) {
            return Ok(Some(frame));
        }
        if self.last_frame.elapsed() > STALL_TIMEOUT {
            return Err(Error::Stalled(STALL_TIMEOUT));
        }
        std::thread::sleep(Duration::from_millis(2));
        Ok(None)
    }

    fn service_video_recovery(&mut self) -> Result<(), Error> {
        if self.last_loss_report.elapsed() >= Duration::from_secs(1) {
            let _ = self.send_loss_stats(self.loss_count, 1000, 0);
            self.loss_count = 0;
            self.last_loss_report = Instant::now();
        }
        if self.depacketizer.take_loss() {
            self.loss_count = self.loss_count.saturating_add(1);
        }
        if self.video_queue.keyframe_request_pending()
            && self.last_idr.elapsed() >= Duration::from_millis(250)
        {
            if self.request_idr().is_ok() {
                self.video_queue.clear_keyframe_request();
            }
            self.last_idr = Instant::now();
        }
        if self.depacketizer.needs_keyframe()
            && self.last_idr.elapsed() >= Duration::from_millis(500)
        {
            let _ = self.request_idr();
            self.last_idr = Instant::now();
        }
        Ok(())
    }

    fn ingest_video(&mut self) -> Result<(), Error> {
        // Drain even while completed frames await decode. Queue overflow
        // invalidates dependent pictures and requests a new random-access frame.
        let mut buf = [0u8; MAX_DATAGRAM + 1];
        for _ in 0..MAX_PACKETS_PER_POLL {
            let n = match self.video.recv(&mut buf) {
                Ok(n) => n,
                Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => break,
                Err(e) => return Err(e.into()),
            };
            self.video_datagrams_received = self.video_datagrams_received.saturating_add(1);
            if n > MAX_DATAGRAM {
                return Err(Error::DatagramTooLarge);
            }
            let decrypted = match self.video_cipher.as_mut() {
                Some(cipher) => match cipher.open(&buf[..n]) {
                    Ok(packet) => packet,
                    Err(_) => {
                        self.video_authentication_failures =
                            self.video_authentication_failures.saturating_add(1);
                        continue;
                    }
                },
                None => buf[..n].to_vec(),
            };
            if let Some(AccessUnit {
                codec,
                frame_index,
                is_keyframe,
                host_latency_tenths_ms,
                data,
                meta: _,
            }) = self.depacketizer.push(&decrypted)
            {
                self.video_assembled_frames = self.video_assembled_frames.saturating_add(1);
                let local_timestamp_us = self.media_clock.now_us();
                let Some(timing) = self.media_clock.observe_video(
                    frame_index,
                    host_latency_tenths_ms,
                    local_timestamp_us,
                ) else {
                    continue;
                };
                self.last_frame = Instant::now();
                self.video_queue.push(EncodedFrame {
                    payload: data,
                    width: self.config.width,
                    height: self.config.height,
                    keyframe: is_keyframe,
                    timestamp: frame_index as u64,
                    frame_index,
                    host_latency_tenths_ms,
                    local_timestamp_us: timing.local_timestamp_us,
                    frame_timestamp_us: timing.frame_timestamp_us,
                    capture_timestamp_us: timing.capture_timestamp_us,
                    sync_decision: timing.decision,
                    codec,
                });
                if !self.video_queue.frames.is_empty() {
                    break;
                }
            }
        }
        Ok(())
    }

    /// Return one validated, encoded audio event without blocking. Audio is
    /// drained independently from video and retained in a 32-packet queue;
    /// callers that do not consume audio still cannot make memory grow.
    pub fn poll_audio(&mut self) -> Result<Option<AudioPacket>, Error> {
        Ok(self.poll_audio_timed()?.map(|timed| timed.packet))
    }

    /// Poll one audio packet after the bounded startup/jitter gate. The timing
    /// annotation is the only safe cross-stream seam available from the
    /// Sunshine wire metadata; it explicitly remains arrival-anchored.
    pub fn poll_audio_timed(&mut self) -> Result<Option<TimedAudioPacket>, Error> {
        self.drain_audio()?;
        let now_us = self.media_clock.now_us();
        Ok(self.audio_queue.pop_ready(now_us).map(|mut timed| {
            timed.sync_decision = self.media_clock.decision_for_audio(
                timed
                    .presentation_timestamp_us
                    .saturating_sub(timing::AUDIO_STARTUP_LATENCY_US as i64),
            );
            timed
        }))
    }

    /// Return counters for the bounded audio ingest path. These counters do
    /// not imply that Opus was decoded or that audio reached a speaker.
    pub fn audio_stats(&self) -> AudioStats {
        self.audio_queue.stats()
    }

    pub fn video_stats(&self) -> VideoStats {
        self.video_queue.stats()
    }

    pub fn video_transport_stats(&self) -> VideoTransportStats {
        VideoTransportStats {
            datagrams_received: self.video_datagrams_received,
            authentication_failures: self.video_authentication_failures,
            reassembly_loss_events: self.depacketizer.loss_events(),
            assembled_frames: self.video_assembled_frames,
        }
    }

    fn drain_audio(&mut self) -> Result<(), Error> {
        for _ in 0..MAX_AUDIO_PACKETS_PER_POLL {
            let mut datagram = [0u8; MAX_DATAGRAM + 1];
            let n = match self.audio.recv(&mut datagram) {
                Ok(n) => n,
                Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => break,
                Err(e) => return Err(e.into()),
            };
            self.audio_queue.record_datagram();
            if n > MAX_DATAGRAM {
                self.audio_queue.record_malformed();
                continue;
            }
            match AudioPacket::parse(&datagram[..n]) {
                Ok(packet) => {
                    if packet.kind == AudioPacketKind::Fec {
                        self.audio_queue.stats.valid_packets += 1;
                        self.audio_queue.stats.fec_packets += 1;
                    }
                    let now_us = self.media_clock.now_us();
                    for (mut packet, recovered) in self.audio_fec.offer(packet, now_us) {
                        if let Some(cipher) = self.audio_cipher.as_ref() {
                            match cipher.open(packet.sequence, &packet.payload) {
                                Ok(payload) => packet.payload = payload,
                                Err(_) => {
                                    self.audio_queue.record_malformed();
                                    continue;
                                }
                            }
                        }
                        if recovered {
                            self.audio_queue.stats.recovered_packets += 1;
                        }
                        let timing = self.media_clock.observe_audio(packet.timestamp, now_us);
                        self.audio_queue.push(TimedAudioPacket {
                            packet,
                            local_timestamp_us: timing.local_timestamp_us,
                            media_timestamp_us: timing.media_timestamp_us,
                            presentation_timestamp_us: timing.presentation_timestamp_us,
                            sync_decision: timing.decision,
                        });
                    }
                }
                Err(_) => self.audio_queue.record_malformed(),
            }
        }
        Ok(())
    }

    /// Ask Sunshine to emit a fresh keyframe after a decoder or packet-loss
    /// reset. Control v2 wraps this message in the RI-key AES-GCM envelope.
    pub fn request_idr(&mut self) -> Result<(), Error> {
        self.send_control_packet(&[0x02, 0x03, 0x00, 0x00])
    }

    /// Encode and send one ordered native input event on Sunshine's reliable
    /// control channel. Coordinates are normalized to this stream's viewport.
    pub fn send_input(&mut self, event: InputEvent) -> Result<(), Error> {
        use starfire_core::input::{
            key, mouse_button, mouse_move_abs, mouse_move_rel, scroll_horizontal, scroll_vertical,
            MouseButton,
        };
        if let InputEvent::Text(text) = event {
            if text.is_empty() || text.len() > 16 * 1024 {
                return Err(Error::Protocol("text input exceeds 16 KiB".into()));
            }
            // Sunshine's Linux backend interprets each Unicode packet as one
            // code point (inputtino_keyboard.cpp unicode/to_hex), not a string.
            // Sending chunks concatenates hex code points into an invalid one.
            for character in text.chars() {
                let mut bytes = [0; 4];
                self.send_input_packet(&encode_text_input(character.encode_utf8(&mut bytes))?)?;
            }
            return Ok(());
        }
        let packet = match event {
            InputEvent::MoveAbsolute { x, y } => {
                if !x.is_finite() || !y.is_finite() {
                    return Err(Error::Protocol("invalid absolute input coordinate".into()));
                }
                let x =
                    (x.clamp(0.0, 1.0) * self.config.width.saturating_sub(1) as f32).round() as i16;
                let y = (y.clamp(0.0, 1.0) * self.config.height.saturating_sub(1) as f32).round()
                    as i16;
                mouse_move_abs(
                    x,
                    y,
                    self.config.width.min(i16::MAX as u32) as i16,
                    self.config.height.min(i16::MAX as u32) as i16,
                )
            }
            InputEvent::MoveRelative { dx, dy } => {
                if !dx.is_finite() || !dy.is_finite() {
                    return Err(Error::Protocol("invalid relative input delta".into()));
                }
                let send_dx = accumulate_delta(&mut self.input_rel_remainder.0, dx);
                let send_dy = accumulate_delta(&mut self.input_rel_remainder.1, dy);
                if send_dx == 0 && send_dy == 0 {
                    return Ok(());
                }
                mouse_move_rel(send_dx, send_dy)
            }
            InputEvent::Button { button, pressed } => {
                let button = match button {
                    0 => MouseButton::Left,
                    1 => MouseButton::Right,
                    2 => MouseButton::Middle,
                    _ => return Err(Error::Protocol("unsupported mouse button".into())),
                };
                mouse_button(button, pressed)
            }
            InputEvent::Scroll { dx, dy } => {
                if !dx.is_finite() || !dy.is_finite() {
                    return Err(Error::Protocol("invalid scroll delta".into()));
                }
                let send_h = accumulate_delta(&mut self.input_scroll_remainder.0, dx * 120.0);
                let send_v = accumulate_delta(&mut self.input_scroll_remainder.1, dy * 120.0);
                if send_h != 0 {
                    self.send_input_packet(&scroll_horizontal(send_h))?;
                }
                if send_v == 0 {
                    return Ok(());
                }
                scroll_vertical(send_v)
            }
            InputEvent::Key { key_code, pressed } => {
                if key_code > u16::MAX as u32 {
                    return Err(Error::Protocol("invalid virtual key code".into()));
                }
                key(key_code as u16, 0, pressed)
            }
            InputEvent::Text(_) => unreachable!(),
        };
        self.send_input_packet(&packet)
    }

    fn send_input_packet(&mut self, packet: &[u8]) -> Result<(), Error> {
        let packet = if self.control_cipher.is_some() {
            // Control v2 authenticates a standard four-byte control header
            // followed by the NV input packet. Legacy input encryption would
            // double-encrypt it; a bare type + NV packet would shift the body.
            media_crypto::control_input_packet(packet)?
        } else {
            // Legacy input uses a shared chained IV. Keep all packets on one
            // ordered channel; separate channels can reorder packets and
            // break decryption.
            self.input_cipher.seal(packet)?
        };
        self.send_control_packet(&packet)
    }

    /// Report aggregate loss to the host bitrate estimator.
    pub fn send_loss_stats(
        &mut self,
        count: i32,
        elapsed_ms: i32,
        last_good_frame: i32,
    ) -> Result<(), Error> {
        let mut msg = Vec::with_capacity(20);
        msg.extend_from_slice(&0x0201u16.to_le_bytes());
        msg.extend_from_slice(&16u16.to_le_bytes());
        msg.extend_from_slice(&count.to_le_bytes());
        msg.extend_from_slice(&elapsed_ms.to_le_bytes());
        msg.extend_from_slice(&0i32.to_le_bytes());
        msg.extend_from_slice(&last_good_frame.to_le_bytes());
        self.send_control_packet(&msg)
    }

    fn send_control_packet(&mut self, plaintext: &[u8]) -> Result<(), Error> {
        let packet = match self.control_cipher.as_mut() {
            Some(cipher) => cipher.seal(plaintext)?,
            None => plaintext.to_vec(),
        };
        self.control.send(0, &packet)?;
        Ok(())
    }

    fn poll_control(&mut self) -> Result<(), Error> {
        let Some(event) = self.control.poll()? else {
            return Ok(());
        };
        match event {
            starfire_core::control::ControlEvent::Disconnected => {
                Err(Error::Protocol("Sunshine control peer disconnected".into()))
            }
            starfire_core::control::ControlEvent::Connected => Ok(()),
            starfire_core::control::ControlEvent::Message { data, .. } => {
                if let Some(cipher) = self.control_cipher.as_mut() {
                    // A bad or stale host packet must not tear down an
                    // otherwise healthy session. Authentication and replay
                    // failures are isolated to this message.
                    if cipher.open(&data).is_err() {
                        return Ok(());
                    }
                }
                Ok(())
            }
        }
    }
}

fn periodic_control_ping() -> [u8; 12] {
    // Control type 0x0200, eight-byte payload, embedded length four and
    // a zero timestamp. The same header is authenticated in control v2.
    [0x00, 0x02, 0x08, 0x00, 0x04, 0x00, 0, 0, 0, 0, 0, 0]
}

fn resolve_host_candidates(
    endpoint: &SunshineEndpoint,
    port: u16,
) -> Result<Vec<SocketAddr>, Error> {
    let addresses = endpoint
        .address(port)
        .to_socket_addrs()
        .map_err(|error| Error::EndpointResolution(error.to_string()))?
        .collect::<Vec<_>>();
    order_host_candidates(endpoint.host(), addresses)
}

fn order_host_candidates(
    host: &str,
    mut addresses: Vec<SocketAddr>,
) -> Result<Vec<SocketAddr>, Error> {
    if addresses.is_empty() {
        return Err(Error::EndpointResolution(
            "no address was returned by DNS".into(),
        ));
    }

    // The ENet control implementation used by this crate owns an IPv4 UDP
    // socket. Prefer an IPv4 result for DNS names when one is available, but
    // retain explicit IPv6 endpoints and IPv6-only DNS names. Media sockets
    // use the same selected family, so control and RTP stay on one address
    // family for a session.
    if host.parse::<IpAddr>().is_err() {
        addresses.sort_by_key(|address| !address.is_ipv4());
    }
    Ok(addresses)
}

fn resolve_host(endpoint: &SunshineEndpoint, port: u16) -> Result<SocketAddr, Error> {
    resolve_host_candidates(endpoint, port)?
        .into_iter()
        .next()
        .ok_or_else(|| Error::EndpointResolution("no address was returned by DNS".into()))
}

fn bind_receive_socket(
    endpoint: &SunshineEndpoint,
    stream: &'static str,
) -> Result<UdpSocket, Error> {
    let remote = resolve_host(endpoint, endpoint.rtsp_port())?;
    let bind_address = if remote.is_ipv4() {
        SocketAddr::from(([0, 0, 0, 0], 0))
    } else {
        SocketAddr::from(([0u16; 8], 0))
    };
    UdpSocket::bind(bind_address).map_err(|error| Error::ReceiveSocketUnavailable {
        stream,
        reason: error.to_string(),
    })
}

struct ReceiveSockets {
    video: UdpSocket,
    audio: UdpSocket,
}

fn allocate_receive_sockets(endpoint: &SunshineEndpoint) -> Result<ReceiveSockets, Error> {
    // If audio allocation fails, the already-created video socket is dropped
    // before the error leaves this function. No partially allocated receive
    // endpoint can escape into a later session.
    let video = bind_receive_socket(endpoint, "video")?;
    // A decoded frame can occupy the receive loop for several milliseconds.
    // The default UDP buffer on macOS is too small for Sunshine's bursts of
    // 60 fps video shards, causing permanent reference-frame loss.
    let _ = socket2::SockRef::from(&video).set_recv_buffer_size(VIDEO_RECEIVE_BUFFER_BYTES);
    let audio = bind_receive_socket(endpoint, "audio")?;
    Ok(ReceiveSockets { video, audio })
}

fn connect_socket(
    socket: &UdpSocket,
    endpoint: &SunshineEndpoint,
    port: u16,
    stream: &'static str,
) -> Result<(), Error> {
    let local = socket
        .local_addr()
        .map_err(|error| Error::ReceiveSocketUnavailable {
            stream,
            reason: error.to_string(),
        })?;
    let mut last_error = None;
    for address in resolve_host_candidates(endpoint, port)? {
        if address.is_ipv4() != local.is_ipv4() {
            continue;
        }
        match socket.connect(address) {
            Ok(()) => {
                socket
                    .set_nonblocking(true)
                    .map_err(|error| Error::ReceiveSocketUnavailable {
                        stream,
                        reason: error.to_string(),
                    })?;
                return Ok(());
            }
            Err(error) => last_error = Some(error),
        }
    }
    Err(Error::ReceiveSocketUnavailable {
        stream,
        reason: last_error
            .map(|error| error.to_string())
            .unwrap_or_else(|| format!("no {stream} address matched the local socket family")),
    })
}

pub fn encode_text_input(text: &str) -> Result<Vec<u8>, Error> {
    if text.is_empty() || text.len() > 32 {
        return Err(Error::Protocol(
            "text input must contain 1..32 UTF-8 bytes".into(),
        ));
    }
    let mut packet = Vec::with_capacity(10 + text.len());
    packet.extend_from_slice(&starfire_core::input::CTRL_TYPE_INPUT.to_le_bytes());
    packet.extend_from_slice(&((4 + text.len()) as u32).to_be_bytes());
    packet.extend_from_slice(&0x17u32.to_le_bytes());
    packet.extend_from_slice(text.as_bytes());
    Ok(packet)
}

fn clamp_i16(value: f32) -> i16 {
    value.round().clamp(i16::MIN as f32, i16::MAX as f32) as i16
}

fn accumulate_delta(remainder: &mut f32, delta: f32) -> i16 {
    *remainder += delta;
    let encoded = clamp_i16(*remainder);
    *remainder -= encoded as f32;
    encoded
}

impl Drop for Session {
    fn drop(&mut self) {
        if self.owned_launch {
            let _ = self.client.cancel();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn endpoint_supports_dns_ipv4_ipv6_and_sunshine_port_families() {
        let default = SunshineEndpoint::parse("omarchy").unwrap();
        assert_eq!(default.host(), "omarchy");
        assert_eq!(default.base_port(), 47_989);
        assert_eq!(default.https_port(), 47_984);
        assert_eq!(default.rtsp_port(), 48_010);
        assert_eq!(default.video_port(), 47_998);
        assert_eq!(default.control_port(), 47_999);
        assert_eq!(default.audio_port(), 48_000);

        let custom = SunshineEndpoint::parse("desktop.tailnet.ts.net:48089").unwrap();
        assert_eq!(custom.base_port(), 48_089);
        assert_eq!(custom.https_port(), 48_084);
        assert_eq!(
            custom.rtsp_url(custom.rtsp_port()),
            "rtsp://desktop.tailnet.ts.net:48110"
        );

        let ipv6 = SunshineEndpoint::parse("[2001:db8::10]:48089").unwrap();
        assert_eq!(ipv6.host(), "2001:db8::10");
        assert_eq!(
            ipv6.rtsp_url(ipv6.rtsp_port()),
            "rtsp://[2001:db8::10]:48110"
        );
        assert!(SunshineEndpoint::parse("2001:db8::10").is_err());
        assert!(SunshineEndpoint::parse("desktop:1028").is_err());
        assert!(SunshineEndpoint::parse("desktop:65515").is_err());
    }

    #[test]
    fn dns_candidates_prefer_ipv4_but_explicit_ipv6_stays_ipv6() {
        let mixed = order_host_candidates(
            "sunshine.example",
            vec![
                "[2001:db8::10]:48010".parse().unwrap(),
                "192.0.2.10:48010".parse().unwrap(),
            ],
        )
        .unwrap();
        assert_eq!(mixed[0], "192.0.2.10:48010".parse().unwrap());

        let ipv6 = order_host_candidates(
            "2001:db8::10",
            vec![
                "[2001:db8::10]:48010".parse().unwrap(),
                "192.0.2.10:48010".parse().unwrap(),
            ],
        )
        .unwrap();
        assert_eq!(ipv6[0], "[2001:db8::10]:48010".parse().unwrap());
        assert!(order_host_candidates("sunshine.example", Vec::new()).is_err());
    }

    #[test]
    fn receive_sockets_are_unique_and_ignore_occupied_legacy_defaults() {
        let _legacy_video = UdpSocket::bind("0.0.0.0:50000").unwrap();
        let _legacy_audio = UdpSocket::bind("0.0.0.0:50001").unwrap();
        let endpoint = SunshineEndpoint::new("127.0.0.1", DEFAULT_SUNSHINE_PORT).unwrap();
        let first = allocate_receive_sockets(&endpoint).unwrap();
        let second = allocate_receive_sockets(&endpoint).unwrap();
        let first_ports = [
            first.video.local_addr().unwrap().port(),
            first.audio.local_addr().unwrap().port(),
        ];
        let second_ports = [
            second.video.local_addr().unwrap().port(),
            second.audio.local_addr().unwrap().port(),
        ];
        assert_ne!(first_ports[0], first_ports[1]);
        assert_ne!(second_ports[0], second_ports[1]);
        assert!(first_ports
            .iter()
            .all(|port| ![50000, 50001].contains(port)));
        assert!(second_ports
            .iter()
            .all(|port| ![50000, 50001].contains(port)));
        assert!(first_ports.iter().all(|port| !second_ports.contains(port)));
    }

    #[test]
    fn setup_ownership_disarms_without_cancelling_a_resumed_session() {
        let identity = Identity::generate("test").unwrap();
        let https =
            starfire_core::https::HttpsClient::new(&identity.cert_pem, &identity.key_pem, None)
                .unwrap();
        let setup = SessionSetup::new(PairedClient::new(
            https,
            "127.0.0.1",
            DEFAULT_SUNSHINE_PORT - 5,
            &identity.unique_id,
        ));
        let _client = setup.disarm();
    }

    #[test]
    fn codec_mode_bits_are_independent() {
        assert!(codec_advertised(0x10101, Codec::Av1));
        assert!(codec_advertised(0x10101, Codec::Hevc));
        assert!(codec_advertised(0x101, Codec::H264));
        assert!(!codec_advertised(0x100, Codec::Av1));
    }
    #[test]
    fn resume_is_limited_to_the_advertised_desktop_app() {
        assert!(can_resume_desktop(881448767, "881448767"));
        assert!(!can_resume_desktop(123, "881448767"));
        assert!(!can_resume_desktop(0, "881448767"));
    }
    #[test]
    fn session_is_thread_safe_for_ffi_storage() {
        fn assert_send<T: Send>() {}
        assert_send::<Session>();
    }
    #[test]
    fn rejects_unpaired_identity() {
        let id = Identity::generate("test").unwrap();
        let result = Session::start(
            "127.0.0.1",
            &id,
            SessionConfig {
                width: 1920,
                height: 1080,
                fps: 60,
                bitrate_kbps: 10_000,
                codec: Codec::Av1,
            },
        );
        assert!(result.is_err());
        assert!(result
            .err()
            .unwrap()
            .to_string()
            .contains("server certificate"));
    }
    #[test]
    fn rejects_bad_pin() {
        let id = Identity::generate("test").unwrap();
        assert!(pair("127.0.0.1", "abc", id).is_err());
    }

    #[test]
    fn rejects_oversized_pairing_device_names_before_network_io() {
        let id = Identity::generate("x".repeat(MAX_DEVICE_NAME_BYTES + 1)).unwrap();
        let error = pair("127.0.0.1", "1234", id).unwrap_err();
        assert!(error.to_string().contains("128-byte pairing limit"));
    }

    #[test]
    fn utf8_text_packet_uses_sunshine_magic_and_bounded_length() {
        let packet = encode_text_input("Olá").unwrap();
        assert_eq!(&packet[0..2], &[0x06, 0x02]);
        assert_eq!(&packet[6..10], &[0x17, 0, 0, 0]);
        assert_eq!(&packet[10..], "Olá".as_bytes());
        assert!(encode_text_input(&"x".repeat(33)).is_err());
    }

    #[test]
    fn fractional_motion_is_carried_between_packets() {
        let mut remainder = 0.0;
        assert_eq!(accumulate_delta(&mut remainder, 0.4), 0);
        assert_eq!(accumulate_delta(&mut remainder, 0.4), 1);
        assert!((remainder - (-0.2)).abs() < f32::EPSILON);
    }

    #[test]
    fn audio_packet_parser_strips_rtp_headers_extensions_and_padding() {
        let mut packet = vec![
            0xb1, 0xe1, // RTP v2, one CSRC, extension, padding, marker + Opus
            0x12, 0x34, // sequence
            0x01, 0x02, 0x03, 0x04, // timestamp
            0x05, 0x06, 0x07, 0x08, // SSRC
            0x09, 0x0a, 0x0b, 0x0c, // CSRC
            0x10, 0x00, 0x00, 0x01, // extension profile + one 32-bit word
            0xaa, 0xbb, 0xcc, 0xdd, // extension data
            0xde, 0xad, // Opus payload
            0x02, 0x02, // two bytes of RTP padding
        ];
        let parsed = AudioPacket::parse(&packet).unwrap();
        assert_eq!(parsed.kind, AudioPacketKind::Opus);
        assert_eq!(parsed.sequence, 0x1234);
        assert_eq!(parsed.timestamp, 0x01020304);
        assert_eq!(parsed.ssrc, 0x05060708);
        assert!(parsed.marker);
        assert_eq!(parsed.payload, vec![0xde, 0xad]);

        packet[1] = AUDIO_FEC_PAYLOAD_TYPE;
        let fec = AudioPacket::parse(&packet).unwrap();
        assert_eq!(fec.kind, AudioPacketKind::Fec);
    }

    #[test]
    fn audio_packet_parser_rejects_unsupported_or_malformed_datagrams() {
        assert_eq!(
            AudioPacket::parse(&[0; AUDIO_RTP_HEADER_LEN]),
            Err(AudioPacketError::UnsupportedVersion)
        );

        let mut unsupported = vec![0x80, 96, 0, 1, 0, 0, 0, 1, 0, 0, 0, 1, 0xaa];
        assert_eq!(
            AudioPacket::parse(&unsupported),
            Err(AudioPacketError::UnsupportedPayloadType(96))
        );

        unsupported[1] = AUDIO_OPUS_PAYLOAD_TYPE;
        unsupported.truncate(AUDIO_RTP_HEADER_LEN);
        assert_eq!(
            AudioPacket::parse(&unsupported),
            Err(AudioPacketError::EmptyPayload)
        );

        let mut bad_padding = vec![
            0xa0,
            AUDIO_OPUS_PAYLOAD_TYPE,
            0,
            1,
            0,
            0,
            0,
            1,
            0,
            0,
            0,
            1,
            0x02,
        ];
        assert_eq!(
            AudioPacket::parse(&bad_padding),
            Err(AudioPacketError::InvalidPadding)
        );
        bad_padding.push(0x03);
        assert_eq!(
            AudioPacket::parse(&bad_padding),
            Err(AudioPacketError::InvalidPadding)
        );

        let mut nonuniform_padding = vec![
            0xa0,
            AUDIO_OPUS_PAYLOAD_TYPE,
            0,
            1,
            0,
            0,
            0,
            1,
            0,
            0,
            0,
            1,
            0xaa,
            0xde,
            0x01,
            0x02,
        ];
        assert_eq!(
            AudioPacket::parse(&nonuniform_padding),
            Err(AudioPacketError::InvalidPadding)
        );
        nonuniform_padding.resize(MAX_DATAGRAM + 1, 0);
        assert_eq!(
            AudioPacket::parse(&nonuniform_padding),
            Err(AudioPacketError::DatagramTooLarge)
        );
    }

    #[test]
    fn deterministic_malformed_audio_sweep_never_panics() {
        let mut state = 0x517c_c1b7u32;
        for length in 0..=MAX_DATAGRAM + 32 {
            let mut datagram = Vec::with_capacity(length);
            for _ in 0..length {
                state ^= state << 13;
                state ^= state >> 17;
                state ^= state << 5;
                datagram.push(state as u8);
            }
            let result = std::panic::catch_unwind(|| {
                let _ = AudioPacket::parse(&datagram);
            });
            assert!(result.is_ok(), "random audio datagram panicked at {length}");
        }
    }

    #[test]
    fn audio_queue_is_bounded_and_biases_toward_current_packets() {
        let mut queue = AudioQueue::default();
        for sequence in 0..=MAX_AUDIO_QUEUE as u16 {
            queue.record_datagram();
            queue.push(TimedAudioPacket {
                packet: AudioPacket {
                    kind: AudioPacketKind::Opus,
                    sequence,
                    timestamp: u32::from(sequence),
                    ssrc: 7,
                    marker: false,
                    payload: vec![0xf8],
                },
                local_timestamp_us: 0,
                media_timestamp_us: i64::from(sequence),
                presentation_timestamp_us: timing::AUDIO_STARTUP_LATENCY_US as i64,
                sync_decision: AvSyncDecision {
                    action: SyncAction::AwaitOtherStream,
                    skew_us: 0,
                    confidence: SyncConfidence::LocalArrivalOnly,
                },
            });
        }

        assert_eq!(queue.stats.datagrams_received, (MAX_AUDIO_QUEUE + 1) as u64);
        assert_eq!(queue.stats.valid_packets, (MAX_AUDIO_QUEUE + 1) as u64);
        assert_eq!(queue.stats.opus_packets, (MAX_AUDIO_QUEUE + 1) as u64);
        assert_eq!(queue.stats.dropped_packets, 1);
        assert_eq!(
            queue
                .pop_ready(timing::AUDIO_STARTUP_LATENCY_US)
                .unwrap()
                .packet
                .sequence,
            1
        );
        assert_eq!(queue.stats.delivered_packets, 1);
    }

    #[test]
    fn audio_queue_reorders_wraps_and_rejects_duplicates() {
        let mut queue = AudioQueue::default();
        for sequence in [u16::MAX - 1, u16::MAX, 0] {
            queue.push(TimedAudioPacket {
                packet: AudioPacket {
                    kind: AudioPacketKind::Opus,
                    sequence,
                    timestamp: u32::from(sequence),
                    ssrc: 7,
                    marker: false,
                    payload: vec![0xf8],
                },
                local_timestamp_us: 0,
                media_timestamp_us: 0,
                presentation_timestamp_us: timing::AUDIO_STARTUP_LATENCY_US as i64,
                sync_decision: AvSyncDecision::await_other_stream(),
            });
        }
        queue.push(TimedAudioPacket {
            packet: AudioPacket {
                kind: AudioPacketKind::Opus,
                sequence: u16::MAX,
                timestamp: 0,
                ssrc: 7,
                marker: false,
                payload: vec![0xf8],
            },
            local_timestamp_us: 0,
            media_timestamp_us: 0,
            presentation_timestamp_us: timing::AUDIO_STARTUP_LATENCY_US as i64,
            sync_decision: AvSyncDecision::await_other_stream(),
        });
        assert_eq!(queue.stats.duplicate_packets, 1);
        assert_eq!(
            queue
                .pop_ready(timing::AUDIO_STARTUP_LATENCY_US)
                .unwrap()
                .packet
                .sequence,
            u16::MAX - 1
        );
        assert_eq!(
            queue
                .pop_ready(timing::AUDIO_STARTUP_LATENCY_US)
                .unwrap()
                .packet
                .sequence,
            u16::MAX
        );
        assert_eq!(
            queue
                .pop_ready(timing::AUDIO_STARTUP_LATENCY_US)
                .unwrap()
                .packet
                .sequence,
            0
        );
    }

    #[test]
    fn audio_queue_holds_until_the_declared_startup_latency() {
        let mut queue = AudioQueue::default();
        queue.push(TimedAudioPacket {
            packet: AudioPacket {
                kind: AudioPacketKind::Opus,
                sequence: 1,
                timestamp: 1,
                ssrc: 7,
                marker: false,
                payload: vec![0xf8],
            },
            local_timestamp_us: 0,
            media_timestamp_us: 0,
            presentation_timestamp_us: timing::AUDIO_STARTUP_LATENCY_US as i64,
            sync_decision: AvSyncDecision::await_other_stream(),
        });
        assert!(queue
            .pop_ready(timing::AUDIO_STARTUP_LATENCY_US - 1)
            .is_none());
        assert_eq!(
            queue
                .pop_ready(timing::AUDIO_STARTUP_LATENCY_US)
                .unwrap()
                .packet
                .sequence,
            1
        );
        assert_eq!(queue.stats.startup_holds, 1);
    }

    #[test]
    fn audio_queue_evicts_packets_older_than_the_latency_bound() {
        let mut queue = AudioQueue::default();
        for (sequence, local_timestamp_us) in [(1, 0), (2, timing::MAX_AUDIO_QUEUE_AGE_US + 1)] {
            queue.push(TimedAudioPacket {
                packet: AudioPacket {
                    kind: AudioPacketKind::Opus,
                    sequence,
                    timestamp: u32::from(sequence),
                    ssrc: 7,
                    marker: false,
                    payload: vec![0xf8],
                },
                local_timestamp_us,
                media_timestamp_us: 0,
                presentation_timestamp_us: timing::AUDIO_STARTUP_LATENCY_US as i64,
                sync_decision: AvSyncDecision::await_other_stream(),
            });
        }
        assert_eq!(queue.stats.expired_packets, 1);
        assert_eq!(queue.stats.queue_depth, 1);
        assert_eq!(
            queue
                .pop_ready(timing::MAX_AUDIO_QUEUE_AGE_US + 1 + timing::AUDIO_STARTUP_LATENCY_US)
                .unwrap()
                .packet
                .sequence,
            2
        );
    }

    #[test]
    fn video_queue_is_count_and_age_bounded() {
        let mut queue = VideoQueue::default();
        for frame_index in 0..timing::MAX_VIDEO_QUEUE_FRAMES as u32 {
            queue.push(EncodedFrame {
                payload: vec![frame_index as u8],
                width: 1,
                height: 1,
                keyframe: frame_index == 0,
                timestamp: frame_index as u64,
                frame_index,
                host_latency_tenths_ms: 0,
                local_timestamp_us: 0,
                frame_timestamp_us: i64::from(frame_index),
                capture_timestamp_us: i64::from(frame_index),
                sync_decision: AvSyncDecision::await_other_stream(),
                codec: Codec::H264,
            });
        }
        assert_eq!(
            queue.stats.max_queue_depth as usize,
            timing::MAX_VIDEO_QUEUE_FRAMES
        );
        queue.push(EncodedFrame {
            payload: vec![9],
            width: 1,
            height: 1,
            keyframe: false,
            timestamp: 3,
            frame_index: 3,
            host_latency_tenths_ms: 0,
            local_timestamp_us: timing::MAX_VIDEO_QUEUE_AGE_US + 1,
            frame_timestamp_us: 3,
            capture_timestamp_us: 3,
            sync_decision: AvSyncDecision::await_other_stream(),
            codec: Codec::H264,
        });
        assert!(queue.stats.expired_frames > 0);
        assert!(queue.frames.len() <= timing::MAX_VIDEO_QUEUE_FRAMES);
    }

    #[test]
    fn video_queue_orders_wrapped_frame_indices_without_rewinding() {
        let mut queue = VideoQueue::default();
        for (frame_index, keyframe) in [(u32::MAX, true), (0, false)] {
            queue.push(EncodedFrame {
                payload: vec![0],
                width: 1,
                height: 1,
                keyframe,
                timestamp: frame_index as u64,
                frame_index,
                host_latency_tenths_ms: 0,
                local_timestamp_us: 0,
                frame_timestamp_us: 0,
                capture_timestamp_us: 0,
                sync_decision: AvSyncDecision::await_other_stream(),
                codec: Codec::H264,
            });
        }
        assert_eq!(queue.pop(0).unwrap().frame_index, u32::MAX);
        assert_eq!(queue.pop(0).unwrap().frame_index, 0);
        assert!(queue.pop(0).is_none());
    }

    #[test]
    fn video_queue_drops_dependent_frames_after_overflow_or_expiry() {
        fn frame(frame_index: u32, keyframe: bool, local_timestamp_us: u64) -> EncodedFrame {
            EncodedFrame {
                payload: vec![frame_index as u8],
                width: 1,
                height: 1,
                keyframe,
                timestamp: frame_index as u64,
                frame_index,
                host_latency_tenths_ms: 0,
                local_timestamp_us,
                frame_timestamp_us: i64::from(frame_index),
                capture_timestamp_us: i64::from(frame_index),
                sync_decision: AvSyncDecision::await_other_stream(),
                codec: Codec::H264,
            }
        }

        let mut overflowed = VideoQueue::default();
        overflowed.push(frame(0, true, 0));
        overflowed.push(frame(1, false, 0));
        overflowed.push(frame(2, false, 0));
        overflowed.push(frame(3, false, 0));
        assert!(overflowed.awaiting_keyframe);
        assert!(overflowed.pop(0).is_none());
        assert!(overflowed.keyframe_request_pending());
        overflowed.clear_keyframe_request();
        assert!(!overflowed.keyframe_request_pending());

        let mut expired = VideoQueue::default();
        expired.push(frame(0, true, 0));
        expired.push(frame(1, false, timing::MAX_VIDEO_QUEUE_AGE_US / 2));
        expired.push(frame(2, false, timing::MAX_VIDEO_QUEUE_AGE_US + 1));
        assert!(expired.awaiting_keyframe);
        assert!(expired.pop(timing::MAX_VIDEO_QUEUE_AGE_US + 1).is_none());
    }
}
