//! WebRTC data-channel transport (video + authenticated control) over signaling relay.

mod config;
mod connect;
mod peer;
mod signaling;
#[cfg(test)]
mod tests;

use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::time::{Duration, Instant};

use bytes::BytesMut;
use lumina_core::control::{ControlMessage, ControlPhase, MSG_CLIPBOARD, MSG_CLIPBOARD_PART};
use lumina_core::error::{LuminaError, Result};
use lumina_crypto::{Decryptor, Encryptor};
use tokio::sync::{Mutex, mpsc};
use webrtc::data_channel::{DataChannel, RTCDataChannelState};
use webrtc::peer_connection::PeerConnection;

use crate::webrtc_clipboard::{self, ClipboardAssembly};
use peer::{PeerLifetime, RttSamplerTask};

pub use config::{IceServer, WebRtcConfig, dtls_channel_binding};

const VIDEO_LABEL: &str = "lumina-video";
const CONTROL_LABEL: &str = "lumina-control";

type SharedChannel = Arc<Mutex<Option<Arc<dyn DataChannel>>>>;

/// webrtc-rs rejects data-channel sends above this (SctpMaxMessageSize
/// default); control messages — including file chunks — must stay under it.
pub const MAX_SCTP_MESSAGE_SIZE: usize = 64 * 1024;

/// Deadline for one control data-channel write, matching QUIC's
/// [`crate::quic::CONTROL_WRITE_TIMEOUT`].
pub const CONTROL_WRITE_TIMEOUT: Duration = Duration::from_secs(3);

// Per-channel budget, shared by native video/control construction. File credit
// separately limits each task to one outstanding chunk; this bounds other sends.
const DATA_CHANNEL_SEND_BUFFER_BYTES: usize = 1024 * 1024;

pub struct WebRtcConnection {
    _peer: Arc<dyn PeerConnection>,
    _lifetime: PeerLifetime,
    _rtt_sampler: RttSamplerTask,
    /// Inbound video packets, handed to exactly one consumer via
    /// [`WebRtcConnection::take_video_receiver`]. `Option` + synchronous
    /// `parking_lot` mutex: taking is instantaneous, and a second pump start
    /// fails with a clear error instead of interleaving two decode chains.
    video_rx: parking_lot::Mutex<Option<mpsc::Receiver<Vec<u8>>>>,
    video_tx: SharedChannel,
    control_rx: Mutex<mpsc::Receiver<Vec<u8>>>,
    control_tx: SharedChannel,
    // Both directions switch together only after mutual endpoint authentication.
    // The sender is serialized by control_tx through the actual SCTP write;
    // the receiver by control_rx through authentication, preserving nonce order.
    control_crypto: parking_lot::Mutex<Option<(Encryptor, Decryptor)>>,
    rtt_ms: Arc<AtomicU64>,
    file_transfer_status: AtomicBool,
    clipboard_parts: AtomicBool,
    clipboard_rx: parking_lot::Mutex<ClipboardAssembly>,
    clipboard_tx: Mutex<()>,
    /// Hash of both DTLS fingerprints as this side signalled and received
    /// them; bound into the version 3 session handshake.
    handshake_binding: [u8; 32],
}

impl WebRtcConnection {
    /// See [`dtls_channel_binding`].
    pub fn handshake_channel_binding(&self) -> [u8; 32] {
        self.handshake_binding
    }

    fn require_open(&self) -> Result<()> {
        if self._lifetime.tasks.is_cancelled() {
            return Err(LuminaError::Transport("webrtc connection closed".into()));
        }
        Ok(())
    }

    pub fn rtt_ms(&self) -> f64 {
        f64::from_bits(self.rtt_ms.load(Ordering::Relaxed))
    }

    /// Close both data channels, including a sender stalled by peer backpressure.
    pub fn retire(&self) {
        self._lifetime.tasks.cancel();
    }

    /// Send channel resets after synchronous local admission retirement.
    pub async fn close(&self) {
        self.retire();
        // A peer close alone tears down UDP without reliably sending a SCTP
        // channel reset. Retire each available channel so the other endpoint
        // immediately releases its pending receive. Never wait on a send lock.
        let channels = [&self.control_tx, &self.video_tx]
            .map(|slot| slot.try_lock().ok().and_then(|channel| channel.clone()));
        let has_channel = channels.iter().any(Option::is_some);
        for channel in channels.into_iter().flatten() {
            let _ = tokio::time::timeout(Duration::from_millis(250), async {
                channel.close().await?;
                // close queues the SCTP reset; let its driver finish the reset
                // exchange before shutting down the peer's UDP socket.
                loop {
                    match channel.ready_state().await {
                        Ok(RTCDataChannelState::Closed) | Err(_) => break,
                        _ => tokio::time::sleep(Duration::from_millis(5)).await,
                    }
                }
                Ok::<(), webrtc::error::Error>(())
            })
            .await;
        }
        if has_channel {
            // The upstream close API marks the channel Closed before its UDP
            // write driver sends the reset, and exposes no flush acknowledgement.
            // Give that independent driver one bounded flush grace; local send
            // and receive admission was already retired above.
            tokio::time::sleep(Duration::from_millis(25)).await;
        }
        let _ = self._peer.close().await;
    }

    pub async fn connect_viewer(config: WebRtcConfig) -> Result<Self> {
        connect::connect(config, "viewer").await
    }

    pub async fn connect_host(config: WebRtcConfig) -> Result<Self> {
        connect::connect(config, "host").await
    }

    pub async fn send_video(&self, payload: &[u8]) -> Result<()> {
        self.require_open()?;
        let channel = self
            .video_tx
            .lock()
            .await
            .clone()
            .ok_or_else(|| LuminaError::Transport("webrtc video channel not ready".into()))?;
        self.require_open()?;
        // An encoded frame can exceed the SCTP max message size (large
        // keyframes); unlike control messages that is not a protocol error —
        // split it into chunks the viewer reassembles before decoding. Frames
        // that fit one message are sent verbatim, so the common path pays no
        // extra copy.
        if crate::video_fragment::needs_fragmentation(payload.len()) {
            for chunk in crate::video_fragment::fragment_frame(payload) {
                self.require_open()?;
                channel
                    .send(BytesMut::from(chunk.as_slice()))
                    .await
                    .map_err(|error| LuminaError::Transport(error.to_string()))?;
            }
            return Ok(());
        }
        channel
            .send(BytesMut::from(payload))
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        Ok(())
    }

    /// Take the connection's single inbound video receiver.
    ///
    /// Ownership enforces a single consumer: the first caller gets the
    /// receiver, any second pump start gets a clear error instead of silently
    /// interleaving two consumers on one encoded packet stream (which would
    /// split each decoder's reference chain).
    pub fn take_video_receiver(&self) -> Result<mpsc::Receiver<Vec<u8>>> {
        self.require_open()?;
        self.video_rx.lock().take().ok_or_else(|| {
            LuminaError::Transport("webrtc video channel already has an active pump".into())
        })
    }

    pub async fn recv_control(&self) -> Result<Vec<u8>> {
        self.require_open()?;
        let mut guard = self.control_rx.lock().await;
        loop {
            self.require_open()?;
            let payload = guard
                .recv()
                .await
                .ok_or_else(|| LuminaError::Transport("webrtc control channel closed".into()))?;
            self.require_open()?;
            self.require_open()?;
            let (frame, phase) = match self.control_crypto.lock().as_mut() {
                Some((_, decryptor)) => (
                    decryptor.decrypt_packet(&payload)?,
                    ControlPhase::Authenticated,
                ),
                None => (payload, ControlPhase::PreAuthentication),
            };
            phase.check_frame(&frame)?;
            if !self.clipboard_parts_enabled() {
                if frame[4] == MSG_CLIPBOARD_PART {
                    return Err(LuminaError::Transport(
                        "WebRTC clipboard parts were not negotiated".into(),
                    ));
                }
                return Ok(frame);
            }
            let mut clipboard = self.clipboard_rx.lock();
            clipboard.expire();
            match frame[4] {
                MSG_CLIPBOARD => {
                    *clipboard = ClipboardAssembly::default();
                    return Ok(frame);
                }
                MSG_CLIPBOARD_PART => {
                    let part = ControlMessage::decode(&frame)?;
                    match clipboard.receive(&part.payload) {
                        Ok(Some(message)) => return Ok(message.encode()),
                        Ok(None) => (),
                        Err(error) => {
                            tracing::debug!(%error, "discarding incomplete WebRTC clipboard")
                        }
                    }
                }
                _ => return Ok(frame),
            }
        }
    }

    /// Commit directional endpoint keys exactly once. Reinstalling keys could
    /// restart a nonce counter, so a second installation always fails closed.
    pub fn enable_control_crypto(&self, send_key: &[u8; 32], recv_key: &[u8; 32]) -> Result<()> {
        self.require_open()?;
        let mut crypto = self.control_crypto.lock();
        if crypto.is_some() {
            return Err(LuminaError::Auth(
                "control authentication already committed".into(),
            ));
        }
        *crypto = Some((Encryptor::new(send_key), Decryptor::new(recv_key)));
        Ok(())
    }

    pub fn control_crypto_enabled(&self) -> bool {
        self.require_open().is_ok() && self.control_crypto.lock().is_some()
    }

    pub fn file_transfer_status_enabled(&self) -> bool {
        !self.is_closed() && self.file_transfer_status.load(Ordering::Acquire)
    }

    pub(crate) fn enable_file_transfer_status(&self) -> Result<()> {
        if !self.control_crypto_enabled() {
            return Err(LuminaError::Auth(
                "file status requires authenticated control".into(),
            ));
        }
        self.file_transfer_status.store(true, Ordering::Release);
        Ok(())
    }

    pub fn clipboard_parts_enabled(&self) -> bool {
        self.clipboard_parts.load(Ordering::Acquire)
    }

    pub(crate) fn enable_clipboard_parts(&self) -> Result<()> {
        if !self.control_crypto_enabled() {
            return Err(LuminaError::Auth(
                "clipboard parts require authenticated control".into(),
            ));
        }
        self.clipboard_parts.store(true, Ordering::Release);
        Ok(())
    }

    pub fn is_closed(&self) -> bool {
        self._lifetime.tasks.is_cancelled()
    }

    pub async fn send_directory(
        &self,
        message: &lumina_core::control::ControlMessage,
    ) -> Result<()> {
        if message.payload.len() <= MAX_SCTP_MESSAGE_SIZE - 28 - 9 {
            return self.send_control(&message.encode()).await;
        }
        #[derive(serde::Deserialize)]
        struct RequestIdentity {
            request_id: Option<u64>,
        }
        let request_id = serde_json::from_slice::<RequestIdentity>(&message.payload)
            .ok()
            .and_then(|identity| identity.request_id);
        for mut part in lumina_core::file_browser::directory_parts(&message.payload) {
            if let Some(id) = request_id {
                part.kind = lumina_core::control::MSG_DIR_LIST_REQUEST_PART;
                part.payload.splice(..0, id.to_le_bytes());
            }
            self.send_control(&part.encode()).await?;
        }
        Ok(())
    }

    pub async fn send_control(&self, payload: &[u8]) -> Result<()> {
        if !self.clipboard_parts_enabled() || payload.get(4) != Some(&MSG_CLIPBOARD) {
            return self.send_control_record(payload).await;
        }
        let _clipboard = self.clipboard_tx.lock().await;
        if payload.len() <= MAX_SCTP_MESSAGE_SIZE - 28 {
            return self.send_control_record(payload).await;
        }
        let clipboard = ControlMessage::decode_in(payload, ControlPhase::Authenticated)?;
        let started = Instant::now();
        for part in webrtc_clipboard::parts(&clipboard.payload) {
            if started.elapsed() >= webrtc_clipboard::TRANSFER_TIMEOUT {
                return Err(LuminaError::Transport(
                    "WebRTC clipboard update timed out".into(),
                ));
            }
            // Give commands and heartbeats a chance to write between parts.
            self.send_control_record(&part.encode()).await?;
        }
        Ok(())
    }

    async fn send_control_record(&self, payload: &[u8]) -> Result<()> {
        self.require_open()?;
        let guard = self.control_tx.lock().await;
        self.require_open()?;
        let channel = guard
            .as_ref()
            .ok_or_else(|| LuminaError::Transport("webrtc control channel not ready".into()))?;
        let encrypted = {
            let mut crypto = self.control_crypto.lock();
            // Never send an authenticated-only kind in plaintext, or a
            // handshake or ask-to-connect kind inside the authenticated channel.
            let phase = if crypto.is_some() {
                ControlPhase::Authenticated
            } else {
                ControlPhase::PreAuthentication
            };
            phase.check_frame(payload)?;
            if let Some((encryptor, _)) = crypto.as_mut() {
                // Reject before consuming a nonce. 12-byte nonce + 16-byte tag.
                if payload.len() > MAX_SCTP_MESSAGE_SIZE - 28 {
                    return Err(LuminaError::Transport(
                        "encrypted control record exceeds SCTP max".into(),
                    ));
                }
                Some(encryptor.encrypt(payload)?)
            } else {
                None
            }
        };
        let payload = encrypted.as_deref().unwrap_or(payload);
        if payload.len() > MAX_SCTP_MESSAGE_SIZE {
            return Err(LuminaError::Transport(format!(
                "webrtc control message of {} bytes exceeds the {} byte SCTP max",
                payload.len(),
                MAX_SCTP_MESSAGE_SIZE
            )));
        }
        bounded_control_write(channel.send(BytesMut::from(payload)), || self.retire()).await
    }
}

/// Same bound as a QUIC control write. A record whose nonce was spent but
/// whose write stalled cannot be retracted, so the connection is retired
/// (`retire`) rather than letting later records queue behind it.
async fn bounded_control_write<T, E: std::fmt::Display>(
    write: impl std::future::Future<Output = std::result::Result<T, E>>,
    retire: impl FnOnce(),
) -> Result<()> {
    match tokio::time::timeout(CONTROL_WRITE_TIMEOUT, write).await {
        Ok(result) => result
            .map(|_| ())
            .map_err(|error| LuminaError::Transport(error.to_string())),
        Err(_) => {
            retire();
            Err(LuminaError::Transport(
                "webrtc control channel write stalled".into(),
            ))
        }
    }
}
