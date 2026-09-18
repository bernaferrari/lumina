//! Sunshine sessions are independent of the companion transport and its decoder.
use crate::audio::{SunshineOpusDecoder, SUNSHINE_AUDIO_CHANNELS, SUNSHINE_AUDIO_SAMPLE_RATE};
use crate::LuminaEncodedPacket;
use lumina_sunshine::{Identity, InputEvent, Session, SessionConfig, SunshineEndpoint};
use parking_lot::Mutex;
use std::sync::mpsc::{sync_channel, Receiver, SyncSender, TrySendError};
use std::sync::Arc;
use std::thread::JoinHandle;

// Do not pass upstream errors across FFI: some contain URLs with session keys.
#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum SunshineError {
    #[error("Invalid Sunshine host or stream configuration")]
    InvalidInput,
    #[error("Sunshine identity could not be loaded")]
    Identity,
    #[error("Sunshine pairing failed. Check the PIN in Sunshine's web interface")]
    Pairing,
    #[error("The Sunshine host does not support the selected codec")]
    UnsupportedCodec,
    #[error("Sunshine streaming failed. Check that the host is available")]
    Session,
    #[error("Sunshine stream has stopped")]
    Stopped,
    /// Appended to preserve the wire discriminants of the existing variants.
    #[error("Sunshine is busy with another client and this client could not resume its session")]
    HostBusy,
    /// Appended so existing Sunshine error discriminants remain stable when
    /// audio-encode is disabled and callers request playback.
    #[error("Sunshine audio playback is unavailable in this build")]
    AudioUnavailable,
    #[error("Sunshine endpoint is unavailable; check its address family and local receive ports")]
    EndpointUnavailable,
}

const MAX_AUDIO_PACKETS_PER_POLL: usize = 32;

/// One decoded Sunshine audio packet. `pcm_s16le` is interleaved signed
/// 16-bit little-endian PCM. `rtp_timestamp` and `sequence` are transport
/// metadata for a platform audio queue; this API does not claim A/V sync.
#[derive(uniffi::Record, Clone)]
pub struct SunshineAudioFrame {
    pub sequence: u16,
    pub rtp_timestamp: u32,
    pub marker: bool,
    pub sample_rate: u32,
    pub channels: u8,
    pub pcm_s16le: Vec<u8>,
}

fn validate_host(host: &str) -> Result<(), SunshineError> {
    SunshineEndpoint::parse(host)
        .map(|_| ())
        .map_err(|_| SunshineError::InvalidInput)
}

fn read_identity(json: &str) -> Result<Identity, SunshineError> {
    if json.len() > 64 * 1024 {
        return Err(SunshineError::Identity);
    }
    serde_json::from_str(json).map_err(|_| SunshineError::Identity)
}

#[uniffi::export]
pub fn sunshine_generate_identity(device_name: String) -> Result<String, SunshineError> {
    if device_name.is_empty() || device_name.len() > 64 || device_name.chars().any(char::is_control)
    {
        return Err(SunshineError::InvalidInput);
    }
    let identity = Identity::generate(device_name).map_err(|_| SunshineError::Identity)?;
    serde_json::to_string(&identity).map_err(|_| SunshineError::Identity)
}

#[uniffi::export]
pub fn sunshine_pair(
    host: String,
    pin: String,
    identity_json: String,
) -> Result<String, SunshineError> {
    validate_host(&host)?;
    let identity = read_identity(&identity_json)?;
    let paired = lumina_sunshine::pair(&host, &pin, identity).map_err(|error| match error {
        lumina_sunshine::Error::InvalidEndpoint(_) => SunshineError::InvalidInput,
        lumina_sunshine::Error::EndpointResolution(_)
        | lumina_sunshine::Error::ReceiveSocketUnavailable { .. } => {
            SunshineError::EndpointUnavailable
        }
        _ => SunshineError::Pairing,
    })?;
    serde_json::to_string(&paired).map_err(|_| SunshineError::Identity)
}

#[derive(uniffi::Object)]
pub struct SunshineConnection {
    session: Arc<Mutex<Option<Session>>>,
    fps: u32,
    audio_decoder: Mutex<Option<SunshineOpusDecoder>>,
    input_tx: Mutex<Option<SyncSender<InputCommand>>>,
    input_thread: Mutex<Option<JoinHandle<()>>>,
    input_error: Arc<Mutex<Option<String>>>,
}

enum InputCommand {
    Event(InputEvent),
    Stop,
}

#[uniffi::export]
impl SunshineConnection {
    /// Blocking setup. Call off the UI thread; always stop the returned object,
    /// including if the caller was cancelled while setup was in progress.
    #[uniffi::constructor]
    pub fn open(
        host: String,
        identity_json: String,
        codec: String,
        width: u32,
        height: u32,
        fps: u32,
        bitrate_kbps: u32,
    ) -> Result<Arc<Self>, SunshineError> {
        validate_host(&host)?;
        let identity = read_identity(&identity_json)?;
        let codec = match codec.as_str() {
            "av1" => lumina_sunshine::Codec::Av1,
            "hevc" => lumina_sunshine::Codec::Hevc,
            "h264" => lumina_sunshine::Codec::H264,
            _ => return Err(SunshineError::InvalidInput),
        };
        let config = SessionConfig {
            width,
            height,
            fps,
            bitrate_kbps,
            codec,
        };
        let session = Session::start(&host, &identity, config).map_err(|error| match error {
            lumina_sunshine::Error::CodecUnavailable { .. } => SunshineError::UnsupportedCodec,
            lumina_sunshine::Error::HostBusy => SunshineError::HostBusy,
            lumina_sunshine::Error::InvalidEndpoint(_) => SunshineError::InvalidInput,
            lumina_sunshine::Error::EndpointResolution(_)
            | lumina_sunshine::Error::ReceiveSocketUnavailable { .. } => {
                SunshineError::EndpointUnavailable
            }
            _ => SunshineError::Session,
        })?;
        let session = Arc::new(Mutex::new(Some(session)));
        let audio_decoder = SunshineOpusDecoder::new();
        let (input_tx, input_rx) = sync_channel(256);
        let worker_session = Arc::clone(&session);
        let input_error = Arc::new(Mutex::new(None));
        let worker_error = Arc::clone(&input_error);
        let input_thread = std::thread::Builder::new()
            .name("sunshine-input".into())
            .spawn(move || input_worker(worker_session, input_rx, worker_error))
            .map_err(|_| SunshineError::Session)?;
        Ok(Arc::new(Self {
            session,
            fps,
            audio_decoder: Mutex::new(audio_decoder),
            input_tx: Mutex::new(Some(input_tx)),
            input_thread: Mutex::new(Some(input_thread)),
            input_error,
        }))
    }

    pub fn poll_frame(&self) -> Result<Option<LuminaEncodedPacket>, SunshineError> {
        if self.input_error.lock().is_some() {
            return Err(SunshineError::Session);
        }
        let mut guard = self.session.lock();
        let session = guard.as_mut().ok_or(SunshineError::Stopped)?;
        session
            .poll_frame()
            .map(|frame| {
                frame.map(|frame| LuminaEncodedPacket {
                    width: frame.width,
                    height: frame.height,
                    timestamp_us: frame.timestamp.saturating_mul(1_000_000)
                        / u64::from(self.fps.max(1)),
                    keyframe: frame.keyframe,
                    payload: frame.payload,
                })
            })
            .map_err(|_| SunshineError::Session)
    }

    /// Poll one decoded Sunshine Opus frame without blocking. FEC and invalid
    /// Opus packets are discarded within a bounded per-call budget; the
    /// connection remains usable when a platform consumer falls behind.
    pub fn poll_audio(&self) -> Result<Option<SunshineAudioFrame>, SunshineError> {
        let mut decoder = self.audio_decoder.lock();
        let decoder = decoder.as_mut().ok_or(SunshineError::AudioUnavailable)?;
        if self.input_error.lock().is_some() {
            return Err(SunshineError::Session);
        }
        let mut session = self.session.lock();
        let session = session.as_mut().ok_or(SunshineError::Stopped)?;
        for _ in 0..MAX_AUDIO_PACKETS_PER_POLL {
            let Some(packet) = session.poll_audio().map_err(|_| SunshineError::Session)? else {
                return Ok(None);
            };
            if packet.kind != lumina_sunshine::AudioPacketKind::Opus {
                continue;
            }
            let Some(pcm_s16le) = decoder.decode(&packet.payload) else {
                continue;
            };
            return Ok(Some(SunshineAudioFrame {
                sequence: packet.sequence,
                rtp_timestamp: packet.timestamp,
                marker: packet.marker,
                sample_rate: SUNSHINE_AUDIO_SAMPLE_RATE,
                channels: SUNSHINE_AUDIO_CHANNELS,
                pcm_s16le,
            }));
        }
        Ok(None)
    }

    pub fn stop(&self) {
        // Stop the input owner first. It releases every key/button still held,
        // then session ownership is taken so later calls become no-ops/errors.
        if let Some(tx) = self.input_tx.lock().take() {
            let _ = tx.send(InputCommand::Stop);
        }
        if let Some(thread) = self.input_thread.lock().take() {
            let _ = thread.join();
        }
        drop(self.session.lock().take());
    }

    pub fn request_idr(&self) -> Result<(), SunshineError> {
        self.session
            .lock()
            .as_mut()
            .ok_or(SunshineError::Stopped)?
            .request_idr()
            .map_err(|_| SunshineError::Session)
    }

    pub fn send_mouse_move_absolute(&self, x: f32, y: f32) -> Result<(), SunshineError> {
        enqueue(self, InputEvent::MoveAbsolute { x, y })
    }
    pub fn send_mouse_move_relative(&self, dx: f32, dy: f32) -> Result<(), SunshineError> {
        enqueue(self, InputEvent::MoveRelative { dx, dy })
    }
    pub fn send_mouse_button(&self, button: u8, pressed: bool) -> Result<(), SunshineError> {
        enqueue(self, InputEvent::Button { button, pressed })
    }
    pub fn send_scroll(&self, dx: f32, dy: f32) -> Result<(), SunshineError> {
        enqueue(self, InputEvent::Scroll { dx, dy })
    }
    pub fn send_key(&self, key_code: u32, pressed: bool) -> Result<(), SunshineError> {
        enqueue(self, InputEvent::Key { key_code, pressed })
    }
    pub fn send_text(&self, text: String) -> Result<(), SunshineError> {
        enqueue(self, InputEvent::Text(text))
    }
}

fn enqueue(connection: &SunshineConnection, event: InputEvent) -> Result<(), SunshineError> {
    if connection.session.lock().is_none() {
        return Err(SunshineError::Stopped);
    }
    if connection.input_error.lock().is_some() {
        return Err(SunshineError::Session);
    }
    let tx = connection.input_tx.lock();
    let tx = tx.as_ref().ok_or(SunshineError::Stopped)?;
    tx.try_send(InputCommand::Event(event))
        .map_err(|error| match error {
            TrySendError::Full(_) => {
                // A full queue may contain a key-down without its key-up. Stop
                // the owner synchronously; it drains queued events and emits
                // release packets before returning the overflow error.
                let _ = tx.send(InputCommand::Stop);
                SunshineError::Session
            }
            TrySendError::Disconnected(_) => SunshineError::Stopped,
        })
}

fn input_worker(
    session: Arc<Mutex<Option<Session>>>,
    rx: Receiver<InputCommand>,
    error: Arc<Mutex<Option<String>>>,
) {
    let mut buttons = [false; 3];
    let mut keys = std::collections::BTreeSet::new();
    while let Ok(command) = rx.recv() {
        match command {
            InputCommand::Event(event) => {
                match &event {
                    InputEvent::Button { button, pressed } if *button < 3 => {
                        buttons[*button as usize] = *pressed
                    }
                    InputEvent::Key { key_code, pressed } => {
                        if *pressed {
                            keys.insert(*key_code);
                        } else {
                            keys.remove(key_code);
                        }
                    }
                    _ => {}
                }
                if let Some(session) = session.lock().as_mut() {
                    if let Err(err) = session.send_input(event) {
                        *error.lock() = Some(err.to_string());
                        break;
                    }
                }
            }
            InputCommand::Stop => break,
        }
    }
    if let Some(session) = session.lock().as_mut() {
        for (button, pressed) in buttons.into_iter().enumerate() {
            if pressed {
                let _ = session.send_input(InputEvent::Button {
                    button: button as u8,
                    pressed: false,
                });
            }
        }
        for key_code in keys {
            let _ = session.send_input(InputEvent::Key {
                key_code,
                pressed: false,
            });
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn validates_dns_ip_ipv6_and_custom_sunshine_base_ports() {
        for host in [
            "192.168.0.169",
            "omarchy",
            "desktop.tailnet.ts.net",
            "desktop:48089",
            "[::1]",
            "[2001:db8::10]:48089",
        ] {
            assert!(validate_host(host).is_ok());
        }
        for host in [
            "",
            "https://desktop",
            "desktop:1028",
            "desktop:65515",
            "desktop/path",
            "host?key=x",
            "-host",
            "a..b",
            "host\n",
            "2001:db8::10",
            "[::1",
            "[::1]:nope",
        ] {
            assert!(validate_host(host).is_err());
        }
    }

    #[test]
    fn identity_decode_is_bounded_and_errors_do_not_echo_secrets() {
        let secret = "private-key-material";
        assert_eq!(
            read_identity(secret).unwrap_err().to_string(),
            "Sunshine identity could not be loaded"
        );
        assert!(read_identity(&"x".repeat(65_537)).is_err());
    }
}
