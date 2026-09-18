//! Sunshine sessions are independent of the companion transport and its decoder.
use crate::LuminaEncodedPacket;
use lumina_sunshine::{Identity, InputEvent, Session, SessionConfig};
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
}

fn validate_host(host: &str) -> Result<(), SunshineError> {
    if host.is_empty()
        || host.len() > 253
        || !host.split('.').all(|label| {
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
                    .all(|c| c.is_ascii_alphanumeric() || c == b'-')
        })
    {
        return Err(SunshineError::InvalidInput);
    }
    Ok(())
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
    let paired =
        lumina_sunshine::pair(&host, &pin, identity).map_err(|_| SunshineError::Pairing)?;
    serde_json::to_string(&paired).map_err(|_| SunshineError::Identity)
}

#[derive(uniffi::Object)]
pub struct SunshineConnection {
    session: Arc<Mutex<Option<Session>>>,
    fps: u32,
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
            _ => SunshineError::Session,
        })?;
        let session = Arc::new(Mutex::new(Some(session)));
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
    fn validates_only_plain_hostnames() {
        for host in ["192.168.0.169", "omarchy", "desktop.tailnet.ts.net"] {
            assert!(validate_host(host).is_ok());
        }
        for host in [
            "",
            "https://desktop",
            "desktop:47989",
            "desktop/path",
            "host?key=x",
            "-host",
            "a..b",
            "host\n",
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
