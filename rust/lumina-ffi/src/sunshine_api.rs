//! Sunshine sessions are independent of the companion transport and its decoder.
use crate::LuminaEncodedPacket;
use lumina_sunshine::{Identity, Session, SessionConfig};
use parking_lot::Mutex;
use std::sync::Arc;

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
    session: Mutex<Option<Session>>,
    fps: u32,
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
            _ => SunshineError::Session,
        })?;
        Ok(Arc::new(Self {
            session: Mutex::new(Some(session)),
            fps,
        }))
    }

    pub fn poll_frame(&self) -> Result<Option<LuminaEncodedPacket>, SunshineError> {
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
        // Take ownership before network teardown so subsequent polls stop at once.
        let session = self.session.lock().take();
        drop(session);
    }

    pub fn request_idr(&self) -> Result<(), SunshineError> {
        self.session
            .lock()
            .as_mut()
            .ok_or(SunshineError::Stopped)?
            .request_idr()
            .map_err(|_| SunshineError::Session)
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
