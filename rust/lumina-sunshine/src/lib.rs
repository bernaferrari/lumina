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
use std::net::{ToSocketAddrs, UdpSocket};
use std::time::{Duration, Instant};
mod pairing;
mod reassembly;
mod rtsp;

const MAX_DATAGRAM: usize = 2048;
const MAX_PACKETS_PER_POLL: usize = 32;
const STALL_TIMEOUT: Duration = Duration::from_secs(10);
// Sunshine codec-mode bits validated by the host capture fixtures. Starfire's
// provisional CodecCaps mapping predates these values and is not used here.
const CODEC_AV1_MAIN8: u32 = 0x10000;
const CODEC_HEVC_MAIN8: u32 = 0x100;
const CODEC_H264: u32 = 0x1;

fn codec_advertised(mask: u32, codec: Codec) -> bool {
    match codec {
        Codec::Av1 => mask & CODEC_AV1_MAIN8 != 0,
        Codec::Hevc => mask & CODEC_HEVC_MAIN8 != 0,
        Codec::H264 => mask & CODEC_H264 != 0,
    }
}

#[derive(Debug, thiserror::Error)]
pub enum Error {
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
pub fn pair(host: &str, pin: &str, mut identity: Identity) -> Result<Identity, Error> {
    if pin.len() != 4 || !pin.bytes().all(|b| b.is_ascii_digit()) {
        return Err(Error::Identity(
            "PIN must contain four decimal digits".into(),
        ));
    }
    let mut inner = identity.inner();
    if inner.unique_id.len() != 16 || !inner.unique_id.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err(Error::Identity("invalid client identifier".into()));
    }
    inner.device_name = pairing::query_component(&inner.device_name);
    let mut pairing_client = PairingClient::new(host, 47989, inner.clone());
    pairing_client.timeout = Duration::from_secs(120);
    let salt = starfire_core::pairing::crypto::random_bytes::<16>()?;
    let server_der = pairing::pair_verified(&pairing_client, &salt, pin)?;
    let https = starfire_core::https::HttpsClient::new(
        &inner.cert_pem,
        &inner.key_pem,
        Some(server_der.clone()),
    )?;
    pairing_client.pair_challenge(&https, 47984)?;
    identity.server_cert_der = Some(server_der);
    Ok(identity)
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
    pub codec: Codec,
}

pub struct Session {
    client: PairedClient,
    control: starfire_core::control::ControlChannel,
    video: UdpSocket,
    audio: UdpSocket,
    ping_payload: Vec<u8>,
    ping_seq: u32,
    last_ping: Instant,
    depacketizer: reassembly::Reassembler,
    config: SessionConfig,
    last_frame: Instant,
    owned_launch: bool,
    last_idr: Instant,
    last_loss_report: Instant,
    loss_count: i32,
}

impl Session {
    /// Start only after codec policy has selected an advertised codec. This
    /// method never cancels an existing host session before launching.
    pub fn start(host: &str, identity: &Identity, config: SessionConfig) -> Result<Self, Error> {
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
        let https = starfire_core::https::HttpsClient::new(
            &identity.cert_pem,
            &identity.key_pem,
            Some(cert),
        )?;
        let client = PairedClient::new(https, host, 47984, &identity.unique_id);
        let info = client.server_info()?;
        if info.current_game.unwrap_or(0) != 0 {
            return Err(Error::HostBusy);
        }
        let codec_ok = codec_advertised(info.server_codec_mode_support.unwrap_or(0), config.codec);
        if !codec_ok {
            return Err(Error::CodecUnavailable {
                requested: config.codec,
            });
        }
        let app_id = client
            .applist()?
            .into_iter()
            .find(|app| app.title.eq_ignore_ascii_case("Desktop"))
            .map(|app| app.id)
            .ok_or_else(|| Error::Protocol("Desktop app is not advertised".into()))?;
        let launch = LaunchConfig {
            width: config.width,
            height: config.height,
            fps: config.fps,
            ..Default::default()
        };
        let announced = AnnounceConfig {
            width: config.width,
            height: config.height,
            fps: config.fps,
            bitrate_kbps: config.bitrate_kbps,
            ..Default::default()
        };
        let launched = client.launch(&app_id, &launch)?;
        let rtsp_port = launched
            .rtsp_url
            .rsplit(':')
            .next()
            .and_then(|v| v.trim_end_matches('/').parse().ok())
            .unwrap_or(48010);
        let setup = match rtsp::handshake(
            &format!("rtsp://{host}:{rtsp_port}"),
            &announced,
            config.codec,
        ) {
            Ok(v) => v,
            Err(e) => {
                let _ = client.cancel();
                return Err(e.into());
            }
        };
        let addr = match format!("{host}:{}", setup.ports.control_port)
            .to_socket_addrs()
            .and_then(|mut a| {
                a.next().ok_or_else(|| {
                    std::io::Error::new(std::io::ErrorKind::AddrNotAvailable, "no control address")
                })
            }) {
            Ok(v) => v,
            Err(e) => {
                let _ = client.cancel();
                return Err(e.into());
            }
        };
        let control = match starfire_core::control::ControlChannel::connect(
            addr,
            setup.control_connect_data,
            1,
            0,
            Duration::from_secs(6),
        ) {
            Ok(v) => v,
            Err(e) => {
                let _ = client.cancel();
                return Err(e.into());
            }
        };
        let video = match UdpSocket::bind("0.0.0.0:50000") {
            Ok(v) => v,
            Err(e) => {
                let _ = client.cancel();
                return Err(e.into());
            }
        };
        if let Err(e) = video.connect(format!("{host}:{}", setup.ports.video_port)) {
            let _ = client.cancel();
            return Err(e.into());
        }
        if let Err(e) = video.set_nonblocking(true) {
            let _ = client.cancel();
            return Err(e.into());
        }
        let audio = match UdpSocket::bind("0.0.0.0:50001") {
            Ok(v) => v,
            Err(e) => {
                let _ = client.cancel();
                return Err(e.into());
            }
        };
        if let Err(e) = audio.connect(format!("{host}:{}", setup.ports.audio_port)) {
            let _ = client.cancel();
            return Err(e.into());
        }
        if let Err(e) = audio.set_nonblocking(true) {
            let _ = client.cancel();
            return Err(e.into());
        }
        let mut out = Self {
            client,
            control,
            video,
            audio,
            ping_payload: setup.ping_payload,
            ping_seq: 0,
            last_ping: Instant::now() - Duration::from_secs(1),
            depacketizer: reassembly::Reassembler::new(config.codec),
            config,
            last_frame: Instant::now(),
            owned_launch: true,
            last_idr: Instant::now() - Duration::from_secs(1),
            last_loss_report: Instant::now(),
            loss_count: 0,
        };
        out.ping();
        let _ = out.request_idr();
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
        if matches!(
            self.control.poll()?,
            Some(starfire_core::control::ControlEvent::Disconnected)
        ) {
            return Err(Error::Protocol("Sunshine control peer disconnected".into()));
        }
        if self.last_ping.elapsed() >= Duration::from_millis(200) {
            self.ping();
        }
        for _ in 0..8 {
            let mut audio = [0u8; MAX_DATAGRAM + 1];
            match self.audio.recv(&mut audio) {
                Ok(_) => {}
                Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => break,
                Err(e) => return Err(e.into()),
            }
        }
        if self.last_loss_report.elapsed() >= Duration::from_secs(1) {
            let _ = self.send_loss_stats(self.loss_count, 1000, 0);
            self.loss_count = 0;
            self.last_loss_report = Instant::now();
        }
        let mut buf = [0u8; MAX_DATAGRAM + 1];
        for _ in 0..MAX_PACKETS_PER_POLL {
            let n = match self.video.recv(&mut buf) {
                Ok(n) => n,
                Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => break,
                Err(e) => return Err(e.into()),
            };
            if n > MAX_DATAGRAM {
                return Err(Error::DatagramTooLarge);
            }
            if let Some(AccessUnit {
                codec,
                frame_index,
                is_keyframe,
                data,
                ..
            }) = self.depacketizer.push(&buf[..n])
            {
                self.last_frame = Instant::now();
                return Ok(Some(EncodedFrame {
                    payload: data,
                    width: self.config.width,
                    height: self.config.height,
                    keyframe: is_keyframe,
                    timestamp: frame_index as u64,
                    codec,
                }));
            }
        }
        if self.depacketizer.take_loss() {
            self.loss_count += 1;
            if self.last_idr.elapsed() >= Duration::from_millis(250) {
                let _ = self.request_idr();
                self.last_idr = Instant::now();
            }
        }
        if self.last_frame.elapsed() > STALL_TIMEOUT {
            return Err(Error::Stalled(STALL_TIMEOUT));
        }
        std::thread::sleep(Duration::from_millis(2));
        Ok(None)
    }

    /// Ask Sunshine to emit a fresh keyframe after a decoder or packet-loss
    /// reset. The Starfire control channel carries this plaintext when the
    /// ANNOUNCE selects encryptionEnabled=0.
    pub fn request_idr(&mut self) -> Result<(), Error> {
        self.control.send(0, &[0x02, 0x03, 0x00, 0x00])?;
        Ok(())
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
        self.control.send(0, &msg)?;
        Ok(())
    }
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
    fn codec_mode_bits_are_independent() {
        assert!(codec_advertised(0x10101, Codec::Av1));
        assert!(codec_advertised(0x10101, Codec::Hevc));
        assert!(codec_advertised(0x101, Codec::H264));
        assert!(!codec_advertised(0x100, Codec::Av1));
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
}
