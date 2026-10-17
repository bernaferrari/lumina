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
mod media;
mod media_crypto;
mod pairing;
mod reassembly;
mod rtsp;
mod session;
mod timing;
use media::*;
pub use media::{
    AudioPacket, AudioPacketError, AudioPacketKind, AudioStats, EncodedFrame, TimedAudioPacket,
    VideoStats, VideoTransportStats,
};
#[cfg(test)]
use session::*;
pub use session::{InputEvent, Session};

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

#[cfg(test)]
mod tests;
