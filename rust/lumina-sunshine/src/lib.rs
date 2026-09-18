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
use std::net::{Ipv6Addr, ToSocketAddrs, UdpSocket};
use std::time::{Duration, Instant};
mod input_crypto;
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

fn can_resume_desktop(current_game: u32, desktop_app_id: &str) -> bool {
    current_game != 0 && current_game.to_string() == desktop_app_id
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
    input_cipher: input_crypto::InputCipher,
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
        let launch = LaunchConfig {
            width: config.width,
            height: config.height,
            fps: config.fps,
            ..Default::default()
        };
        let info = client.server_info()?;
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
        let current_game = info.current_game.unwrap_or(0);
        let resumed = if current_game != 0 {
            // Sunshine's /resume is authenticated but does not identify the
            // prior stream owner. Restrict it to the advertised Desktop app;
            // it is non-destructive and Sunshine decides whether capacity is
            // available. Never call /cancel here.
            if !can_resume_desktop(current_game, &app_id) {
                return Err(Error::HostBusy);
            }
            Some(client.resume(&launch).map_err(|_| Error::HostBusy)?)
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
            None => client.launch(&app_id, &launch)?,
        };
        let rtsp_port = launched
            .rtsp_url
            .rsplit(':')
            .next()
            .and_then(|v| v.trim_end_matches('/').parse().ok())
            .unwrap_or(48010);
        // Bind before RTSP SETUP so the advertised client ports belong to
        // this session. Fixed 50000/50001 ports made two viewers contend for
        // the same receive sockets and could fail an unrelated session.
        let video = match bind_receive_socket(host) {
            Ok(v) => v,
            Err(e) => {
                if owns_launched_app {
                    let _ = client.cancel();
                }
                return Err(e.into());
            }
        };
        let audio = match bind_receive_socket(host) {
            Ok(v) => v,
            Err(e) => {
                if owns_launched_app {
                    let _ = client.cancel();
                }
                return Err(e.into());
            }
        };
        let client_ports = rtsp::ClientPorts {
            video: video.local_addr()?.port(),
            audio: audio.local_addr()?.port(),
        };
        let setup = match rtsp::handshake(
            &format!("rtsp://{}:{rtsp_port}", format_host(host)),
            &announced,
            config.codec,
            client_ports,
        ) {
            Ok(v) => v,
            Err(e) => {
                if owns_launched_app {
                    let _ = client.cancel();
                }
                return Err(e.into());
            }
        };
        let addr = match format!("{}:{}", format_host(host), setup.ports.control_port)
            .to_socket_addrs()
            .and_then(|mut a| {
                a.next().ok_or_else(|| {
                    std::io::Error::new(std::io::ErrorKind::AddrNotAvailable, "no control address")
                })
            }) {
            Ok(v) => v,
            Err(e) => {
                if owns_launched_app {
                    let _ = client.cancel();
                }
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
                if owns_launched_app {
                    let _ = client.cancel();
                }
                return Err(e.into());
            }
        };
        if let Err(e) = video.connect(format!("{}:{}", format_host(host), setup.ports.video_port)) {
            if owns_launched_app {
                let _ = client.cancel();
            }
            return Err(e.into());
        }
        if let Err(e) = video.set_nonblocking(true) {
            if owns_launched_app {
                let _ = client.cancel();
            }
            return Err(e.into());
        }
        if let Err(e) = audio.connect(format!("{}:{}", format_host(host), setup.ports.audio_port)) {
            if owns_launched_app {
                let _ = client.cancel();
            }
            return Err(e.into());
        }
        if let Err(e) = audio.set_nonblocking(true) {
            if owns_launched_app {
                let _ = client.cancel();
            }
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
            owned_launch: owns_launched_app,
            last_idr: Instant::now() - Duration::from_secs(1),
            last_loss_report: Instant::now(),
            loss_count: 0,
            input_cipher: input_crypto::InputCipher::new(&launched.rikey, launched.rikey_id),
            input_rel_remainder: (0.0, 0.0),
            input_scroll_remainder: (0.0, 0.0),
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
        // Legacy input uses a shared chained IV. Keep all packets on one ordered
        // channel; separate channels can reorder packets and break decryption.
        let encrypted = self.input_cipher.seal(packet)?;
        self.control.send(0, &encrypted)?;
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

fn format_host(host: &str) -> String {
    let trimmed = host.trim_start_matches('[').trim_end_matches(']');
    if trimmed.parse::<Ipv6Addr>().is_ok() {
        format!("[{trimmed}]")
    } else {
        trimmed.to_owned()
    }
}

fn bind_receive_socket(host: &str) -> Result<UdpSocket, Error> {
    let endpoint = format!("{}:0", format_host(host));
    let addresses: Vec<_> = endpoint.to_socket_addrs()?.collect();
    for address in addresses {
        let bind_address = if address.is_ipv4() {
            "0.0.0.0:0"
        } else {
            "[::]:0"
        };
        if let Ok(socket) = UdpSocket::bind(bind_address) {
            return Ok(socket);
        }
    }
    Err(Error::Protocol(format!(
        "no local receive socket available for endpoint {host}"
    )))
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
}
