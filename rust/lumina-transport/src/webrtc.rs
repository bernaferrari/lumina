use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::time::{Duration, Instant};

use async_trait::async_trait;
use bytes::BytesMut;
use lumina_core::control::{ControlMessage, ControlPhase, MSG_CLIPBOARD, MSG_CLIPBOARD_PART};
use lumina_core::error::{LuminaError, Result};
use lumina_crypto::{Decryptor, Encryptor};
use reqwest::Client;
use serde::{Deserialize, Serialize};
use tokio::sync::{Mutex, mpsc, watch};
use webrtc::data_channel::{DataChannel, DataChannelEvent, RTCDataChannelState};
use webrtc::peer_connection::{
    MediaEngine, PeerConnection, PeerConnectionBuilder, PeerConnectionEventHandler,
    RTCConfigurationBuilder, RTCIceCandidateInit, RTCIceServer, RTCPeerConnectionIceEvent,
    RTCPeerConnectionState, RTCSessionDescription, Registry, SettingEngineBuilder, StatsSelector,
    register_default_interceptors,
};

use crate::webrtc_clipboard::{self, ClipboardAssembly};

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

fn signal_token(config: &WebRtcConfig) -> Option<String> {
    config.session_token.clone()
}

#[derive(Debug, Clone)]
pub struct IceServer {
    pub urls: Vec<String>,
    pub username: Option<String>,
    pub credential: Option<String>,
}

#[derive(Debug, Clone)]
pub struct WebRtcConfig {
    pub signaling_url: String,
    pub session_id: String,
    pub session_token: Option<String>,
    /// Single STUN URL, or JSON array of ICE server objects when relay supplies TURN.
    pub stun_url: Option<String>,
}

fn parse_ice_servers(stun_url: Option<&str>) -> Vec<IceServer> {
    let Some(raw) = stun_url.map(str::trim).filter(|value| !value.is_empty()) else {
        return default_ice_servers();
    };
    if raw.starts_with('[') {
        #[derive(Deserialize)]
        struct IceServerJson {
            urls: Vec<String>,
            #[serde(default)]
            username: Option<String>,
            #[serde(default)]
            credential: Option<String>,
        }
        if let Ok(parsed) = serde_json::from_str::<Vec<IceServerJson>>(raw) {
            let servers: Vec<IceServer> = parsed
                .into_iter()
                .filter(|entry| !entry.urls.is_empty())
                .map(|entry| IceServer {
                    urls: entry.urls,
                    username: entry.username,
                    credential: entry.credential,
                })
                .collect();
            if !servers.is_empty() {
                return servers;
            }
        }
    }
    vec![IceServer {
        urls: vec![raw.to_string()],
        username: None,
        credential: None,
    }]
}

fn default_ice_servers() -> Vec<IceServer> {
    vec![IceServer {
        urls: vec!["stun:stun.l.google.com:19302".to_string()],
        username: None,
        credential: None,
    }]
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct SignalEnvelope {
    #[serde(default, skip_serializing_if = "is_initial_generation")]
    generation: u32,
    #[serde(default)]
    restart_supported: bool,
    session_id: String,
    role: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    token: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    sdp: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    candidate: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    sdp_mid: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    sdp_mline_index: Option<u16>,
}

fn is_initial_generation(generation: &u32) -> bool {
    *generation == 0
}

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

/// Channel binding for a relay WebRTC session.
///
/// The DTLS stack verifies each peer's certificate against the fingerprint in
/// the remote description, so binding both descriptions' fingerprints binds
/// the actual DTLS endpoints. A relay that rewrites either fingerprint to sit
/// in the middle gives the two sides different values, and the inner
/// handshake fails.
fn fingerprints(sdp: &str) -> Result<String> {
    let mut lines: Vec<String> = sdp
        .lines()
        .filter_map(|line| line.trim().strip_prefix("a=fingerprint:"))
        .map(|value| value.trim().to_ascii_lowercase())
        .collect();
    lines.sort();
    lines.dedup();
    if lines.is_empty() {
        return Err(LuminaError::Auth(
            "the session description has no DTLS fingerprint".into(),
        ));
    }
    Ok(lines.join("\n"))
}

pub fn dtls_channel_binding(offer_sdp: &str, answer_sdp: &str) -> Result<[u8; 32]> {
    let mut context = ring::digest::Context::new(&ring::digest::SHA256);
    for part in [
        "Lumina DTLS binding v1".to_owned(),
        fingerprints(offer_sdp)?,
        fingerprints(answer_sdp)?,
    ] {
        context.update(&(part.len() as u32).to_be_bytes());
        context.update(part.as_bytes());
    }
    let mut binding = [0u8; 32];
    binding.copy_from_slice(context.finish().as_ref());
    Ok(binding)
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
        connect(config, "viewer").await
    }

    pub async fn connect_host(config: WebRtcConfig) -> Result<Self> {
        connect(config, "host").await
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

/// Peer-connection event fan-out installed at build time: local ICE
/// candidates are posted to the signaling relay, remote-created data channels
/// are handed to the viewer's connect flow, and connection-state changes are
/// published on a watch channel for the wait/RTT loops.
struct ConnectionEvents {
    client: Client,
    config: WebRtcConfig,
    /// Answerer only: the viewer creates the negotiated data channels.
    incoming_tx: Option<mpsc::Sender<Arc<dyn DataChannel>>>,
    state_tx: watch::Sender<RTCPeerConnectionState>,
    tasks: Arc<ChannelTasks>,
    host: bool,
    restart_in_use: AtomicBool,
}

#[async_trait]
impl PeerConnectionEventHandler for ConnectionEvents {
    async fn on_ice_candidate(&self, event: RTCPeerConnectionIceEvent) {
        if self.restart_in_use.load(Ordering::Acquire) {
            return;
        }
        let Ok(init) = event.candidate.to_json() else {
            return;
        };
        let _ = post_signal(
            &self.client,
            &self.config,
            SignalEnvelope {
                generation: 0,
                restart_supported: false,
                session_id: self.config.session_id.clone(),
                role: "ice".into(),
                token: signal_token(&self.config),
                sdp: None,
                candidate: Some(init.candidate),
                sdp_mid: init.sdp_mid,
                sdp_mline_index: init.sdp_mline_index,
            },
        )
        .await;
    }

    async fn on_data_channel(&self, channel: Arc<dyn DataChannel>) {
        if let Some(incoming_tx) = &self.incoming_tx {
            let _ = incoming_tx.send(channel).await;
        }
    }

    async fn on_connection_state_change(&self, state: RTCPeerConnectionState) {
        if state == RTCPeerConnectionState::Closed
            || (state == RTCPeerConnectionState::Failed && !self.host)
        {
            self.tasks.cancel();
        }
        let _ = self.state_tx.send(state);
    }
}

async fn connect(config: WebRtcConfig, role: &str) -> Result<WebRtcConnection> {
    require_https_signaling(&config)?;
    let client = Client::builder()
        .timeout(Duration::from_secs(15))
        .connect_timeout(Duration::from_secs(5))
        .redirect(reqwest::redirect::Policy::none())
        .build()
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    let (video_tx, video_rx) = mpsc::channel(8);
    let (control_in_tx, control_rx) = mpsc::channel(32);
    let control_out = Arc::new(Mutex::new(None::<Arc<dyn DataChannel>>));
    let host_video_out = Arc::new(Mutex::new(None::<Arc<dyn DataChannel>>));
    let (state_tx, state_rx) = watch::channel(RTCPeerConnectionState::Unspecified);
    let (incoming_tx, incoming_rx) = mpsc::channel::<Arc<dyn DataChannel>>(8);
    let tasks = Arc::new(ChannelTasks::default());

    let events = Arc::new(ConnectionEvents {
        client: client.clone(),
        config: config.clone(),
        incoming_tx: (role == "host").then_some(incoming_tx),
        state_tx,
        tasks: tasks.clone(),
        host: role == "host",
        restart_in_use: AtomicBool::new(false),
    });
    let peer = build_peer_connection(
        &parse_ice_servers(config.stun_url.as_deref()),
        events.clone(),
    )
    .await?;
    // The same owner survives successful connect and cancels failed/aborted
    // negotiation, including channel pumps created before mutual authentication.
    let mut lifetime = PeerLifetime::new(Arc::clone(&peer), tasks);
    lifetime.room = config.session_token.as_ref().map(|token| RelayRoom {
        client: client.clone(),
        base: config.signaling_url.trim_end_matches('/').to_owned(),
        id: config.session_id.clone(),
        token: token.clone(),
    });
    if role == "host" {
        lifetime.tasks.track(spawn_incoming_channels(
            incoming_rx,
            video_tx.clone(),
            control_in_tx.clone(),
            Arc::clone(&host_video_out),
            Arc::clone(&control_out),
            Arc::clone(&lifetime.tasks),
        ));
    }

    // The offerer must create the channels before create_offer: without a
    // channel the SDP has no SCTP media or ICE credentials. The answerer
    // binds these same two channels rather than creating duplicate labels.
    if role == "viewer" {
        let video = peer
            .create_data_channel(VIDEO_LABEL, None)
            .await
            .map_err(transport_err)?;
        let control = peer
            .create_data_channel(CONTROL_LABEL, None)
            .await
            .map_err(transport_err)?;
        {
            let mut guard = control_out.lock().await;
            *guard = Some(Arc::clone(&control));
        }
        lifetime.tasks.track(spawn_channel_pump(
            video,
            VIDEO_LABEL,
            video_tx.clone(),
            control_in_tx.clone(),
            Arc::clone(&lifetime.tasks),
        ));
        lifetime.tasks.track(spawn_channel_pump(
            control,
            CONTROL_LABEL,
            video_tx.clone(),
            control_in_tx.clone(),
            Arc::clone(&lifetime.tasks),
        ));
    }

    let mut original_offer_fingerprint = None;
    let handshake_binding = if role == "viewer" {
        let offer = peer.create_offer(None).await.map_err(transport_err)?;
        peer.set_local_description(offer.clone())
            .await
            .map_err(transport_err)?;
        post_signal(
            &client,
            &config,
            SignalEnvelope {
                generation: 0,
                restart_supported: false,
                session_id: config.session_id.clone(),
                role: "offer".into(),
                token: signal_token(&config),
                sdp: Some(offer.sdp.clone()),
                candidate: None,
                sdp_mid: None,
                sdp_mline_index: None,
            },
        )
        .await?;

        let answer =
            wait_for_sdp(&client, &config, "answer", RTCSessionDescription::answer).await?;
        let binding = dtls_channel_binding(&offer.sdp, &answer.sdp)?;
        peer.set_remote_description(answer)
            .await
            .map_err(transport_err)?;
        binding
    } else {
        let offer = wait_for_sdp(&client, &config, "offer", RTCSessionDescription::offer).await?;
        original_offer_fingerprint = Some(fingerprints(&offer.sdp)?);
        peer.set_remote_description(offer.clone())
            .await
            .map_err(transport_err)?;
        let answer = peer.create_answer(None).await.map_err(transport_err)?;
        peer.set_local_description(answer.clone())
            .await
            .map_err(transport_err)?;
        post_signal(
            &client,
            &config,
            SignalEnvelope {
                generation: 0,
                restart_supported: true,
                session_id: config.session_id.clone(),
                role: "answer".into(),
                token: signal_token(&config),
                sdp: Some(answer.sdp.clone()),
                candidate: None,
                sdp_mid: None,
                sdp_mline_index: None,
            },
        )
        .await?;
        dtls_channel_binding(&offer.sdp, &answer.sdp)?
    };

    collect_remote_ice(&client, &config, &peer, &state_rx).await?;
    wait_until_connected(&state_rx).await?;
    wait_until_channels_open(&control_out, (role == "host").then_some(&host_video_out)).await?;

    if let Some(fingerprint) = original_offer_fingerprint {
        lifetime.tasks.track(tokio::spawn(maintain_host_ice(
            peer.clone(),
            events,
            state_rx.clone(),
            fingerprint,
            handshake_binding,
        )));
    } else if let Some(room) = lifetime.room.clone() {
        lifetime
            .tasks
            .track(tokio::spawn(room.keep_alive(state_rx.clone())));
    }
    let rtt_ms = Arc::new(AtomicU64::new(0));
    let rtt_sampler = spawn_rtt_sampler(Arc::clone(&peer), state_rx.clone(), Arc::clone(&rtt_ms));

    Ok(WebRtcConnection {
        _peer: peer,
        _lifetime: lifetime,
        _rtt_sampler: rtt_sampler,
        video_rx: parking_lot::Mutex::new(Some(video_rx)),
        video_tx: host_video_out,
        control_rx: Mutex::new(control_rx),
        control_tx: control_out,
        file_transfer_status: AtomicBool::new(false),
        clipboard_parts: AtomicBool::new(false),
        clipboard_rx: parking_lot::Mutex::default(),
        clipboard_tx: Mutex::new(()),
        control_crypto: parking_lot::Mutex::new(None),
        rtt_ms,
        handshake_binding,
    })
}

#[derive(Default)]
struct ChannelTasks(parking_lot::Mutex<(bool, Vec<tokio::task::AbortHandle>)>);
impl ChannelTasks {
    fn is_cancelled(&self) -> bool {
        self.0.lock().0
    }
    fn track(&self, task: tokio::task::JoinHandle<()>) {
        let mut state = self.0.lock();
        if state.0 {
            task.abort();
        } else {
            state.1.push(task.abort_handle());
        }
    }
    fn cancel(&self) {
        let mut state = self.0.lock();
        state.0 = true;
        for task in state.1.drain(..) {
            task.abort();
        }
    }
}

#[derive(Clone)]
struct RelayRoom {
    client: Client,
    base: String,
    id: String,
    token: String,
}

impl RelayRoom {
    async fn keep_alive(self, state: watch::Receiver<RTCPeerConnectionState>) {
        loop {
            tokio::time::sleep(Duration::from_secs(20)).await;
            if *state.borrow() != RTCPeerConnectionState::Connected {
                continue;
            }
            let Ok(mut url) = reqwest::Url::parse(&format!("{}/v1/webrtc/signal", self.base))
            else {
                return;
            };
            url.query_pairs_mut()
                .append_pair("sessionId", &self.id)
                .append_pair("role", "ice");
            let _ = self
                .client
                .get(url)
                .bearer_auth(&self.token)
                .timeout(Duration::from_secs(4))
                .send()
                .await;
        }
    }

    async fn close(self) {
        let Ok(mut url) = reqwest::Url::parse(&format!("{}/v1/sessions/", self.base)) else {
            return;
        };
        let Ok(mut segments) = url.path_segments_mut() else {
            return;
        };
        segments.pop_if_empty().push(&self.id).push("close");
        drop(segments);
        for attempt in 0..2 {
            if self
                .client
                .post(url.clone())
                .json(&serde_json::json!({ "token": self.token }))
                .timeout(Duration::from_secs(4))
                .send()
                .await
                .is_ok_and(|response| {
                    response.status().is_success() || response.status().is_client_error()
                })
            {
                break;
            }
            if attempt == 0 {
                tokio::time::sleep(Duration::from_millis(300)).await;
            }
        }
    }
}

struct PeerLifetime {
    peer: Arc<dyn PeerConnection>,
    runtime: tokio::runtime::Handle,
    tasks: Arc<ChannelTasks>,
    room: Option<RelayRoom>,
}
impl PeerLifetime {
    fn new(peer: Arc<dyn PeerConnection>, tasks: Arc<ChannelTasks>) -> Self {
        Self {
            peer,
            runtime: tokio::runtime::Handle::current(),
            tasks,
            room: None,
        }
    }
}
impl Drop for PeerLifetime {
    fn drop(&mut self) {
        self.tasks.cancel();
        let peer = Arc::clone(&self.peer);
        let room = self.room.take();
        self.runtime.spawn(async move {
            let _ = tokio::time::timeout(Duration::from_secs(1), peer.close()).await;
            if let Some(room) = room {
                room.close().await;
            }
        });
    }
}

/// The sampler retains the peer while it is running. Keep its cancellation
/// guard with the connection so retirement also drops that reference, without
/// waiting for the next tick or an outstanding stats request.
struct RttSamplerTask(tokio::task::JoinHandle<()>);

impl Drop for RttSamplerTask {
    fn drop(&mut self) {
        self.0.abort();
    }
}

fn spawn_rtt_sampler(
    peer: Arc<dyn PeerConnection>,
    mut state_rx: watch::Receiver<RTCPeerConnectionState>,
    rtt_ms: Arc<AtomicU64>,
) -> RttSamplerTask {
    RttSamplerTask(tokio::spawn(async move {
        let period = Duration::from_secs(2);
        let mut ticks = tokio::time::interval_at(tokio::time::Instant::now() + period, period);
        ticks.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
        loop {
            if matches!(
                *state_rx.borrow(),
                RTCPeerConnectionState::Closed | RTCPeerConnectionState::Failed
            ) {
                break;
            }
            tokio::select! {
                changed = state_rx.changed() => {
                    if changed.is_err() {
                        break;
                    }
                    continue;
                }
                _ = ticks.tick() => {}
            }
            if *state_rx.borrow() != RTCPeerConnectionState::Connected {
                continue;
            }
            let report = tokio::select! {
                report = peer.get_stats(Instant::now(), StatsSelector::None) => report,
                changed = state_rx.changed() => {
                    if changed.is_err() {
                        break;
                    }
                    continue;
                }
            };
            let mut best_rtt = 0.0f64;
            for pair in report.candidate_pairs() {
                if pair.current_round_trip_time > 0.0 {
                    best_rtt = best_rtt.max(pair.current_round_trip_time * 1000.0);
                }
            }
            if best_rtt > 0.0 {
                rtt_ms.store(best_rtt.to_bits(), Ordering::Relaxed);
            }
        }
    }))
}

async fn build_peer_connection(
    ice_servers: &[IceServer],
    events: Arc<ConnectionEvents>,
) -> Result<Arc<dyn PeerConnection>> {
    let mut media_engine = MediaEngine::default();
    media_engine
        .register_default_codecs()
        .map_err(transport_err)?;
    let registry = Registry::new();
    let registry =
        register_default_interceptors(registry, &mut media_engine).map_err(transport_err)?;
    let servers = if ice_servers.is_empty() {
        default_ice_servers()
    } else {
        ice_servers.to_vec()
    };
    let rtc_ice_servers: Vec<RTCIceServer> = servers
        .into_iter()
        .map(|server| RTCIceServer {
            urls: server.urls,
            username: server.username.unwrap_or_default(),
            credential: server.credential.unwrap_or_default(),
        })
        .collect();
    let config = RTCConfigurationBuilder::new()
        .with_ice_servers(rtc_ice_servers)
        .build();
    let peer: Arc<dyn PeerConnection> = Arc::new(
        PeerConnectionBuilder::new()
            .with_data_channel_send_buffer_limit(DATA_CHANNEL_SEND_BUFFER_BYTES)
            .with_configuration(config)
            .with_setting_engine(
                SettingEngineBuilder::new()
                    .with_discard_local_candidates_during_ice_restart(true)
                    .build(),
            )
            .with_media_engine(media_engine)
            .with_interceptor_registry(registry)
            .with_handler(events)
            .with_udp_addrs(vec!["0.0.0.0:0".to_owned()])
            .build()
            .await
            .map_err(transport_err)?,
    );
    Ok(peer)
}

/// Pump one data channel's inbound messages into the video/control queues
/// until the channel closes. Replaces the old per-channel `on_message`
/// callback, which the event-driven 0.21 API dropped in favor of `poll`.
fn spawn_channel_pump(
    channel: Arc<dyn DataChannel>,
    label: &'static str,
    video_tx: mpsc::Sender<Vec<u8>>,
    control_tx: mpsc::Sender<Vec<u8>>,
    tasks: Arc<ChannelTasks>,
) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async move {
        while let Some(event) = channel.poll().await {
            if matches!(
                event,
                DataChannelEvent::OnClosing | DataChannelEvent::OnClose | DataChannelEvent::OnError
            ) {
                // Both channels form one authenticated session. Their retained
                // senders must not keep an idle control/video receive alive.
                tasks.cancel();
                break;
            }
            if let DataChannelEvent::OnMessage(message) = event {
                let bytes = message.data.to_vec();
                if label == VIDEO_LABEL {
                    if video_tx.send(bytes).await.is_err() {
                        break;
                    }
                } else if label == CONTROL_LABEL && control_tx.send(bytes).await.is_err() {
                    break;
                }
            }
        }
    })
}

/// Register and pump data channels created by the remote (viewer) peer as
/// they arrive, mirroring the old `on_data_channel` callback registration.
fn spawn_incoming_channels(
    mut incoming_rx: mpsc::Receiver<Arc<dyn DataChannel>>,
    video_tx: mpsc::Sender<Vec<u8>>,
    control_tx: mpsc::Sender<Vec<u8>>,
    video_out: SharedChannel,
    control_out: SharedChannel,
    tasks: Arc<ChannelTasks>,
) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async move {
        while let Some(channel) = incoming_rx.recv().await {
            let Ok(label) = channel.label().await else {
                continue;
            };
            let static_label = match label.as_str() {
                VIDEO_LABEL => {
                    let mut out = video_out.lock().await;
                    if out.is_some() {
                        let _ = channel.close().await;
                        continue;
                    }
                    *out = Some(Arc::clone(&channel));
                    VIDEO_LABEL
                }
                CONTROL_LABEL => {
                    let mut out = control_out.lock().await;
                    if out.is_some() {
                        let _ = channel.close().await;
                        continue;
                    }
                    *out = Some(Arc::clone(&channel));
                    CONTROL_LABEL
                }
                _ => {
                    let _ = channel.close().await;
                    continue;
                }
            };
            tasks.track(spawn_channel_pump(
                channel,
                static_label,
                video_tx.clone(),
                control_tx.clone(),
                Arc::clone(&tasks),
            ));
        }
    })
}

/// ICE connectivity precedes SCTP/DCEP readiness. Callers start the native
/// handshake immediately after connect returns, so both its control channel
/// and the host's video channel must actually be open at that boundary.
async fn wait_until_channels_open(
    control_out: &SharedChannel,
    video_out: Option<&SharedChannel>,
) -> Result<()> {
    tokio::time::timeout(Duration::from_secs(5), async {
        loop {
            let control = control_out.lock().await.clone();
            let control_open = match control {
                Some(channel) => {
                    channel.ready_state().await.map_err(transport_err)? == RTCDataChannelState::Open
                }
                None => false,
            };
            let video_open = if let Some(video_out) = video_out {
                let video = video_out.lock().await.clone();
                match video {
                    Some(channel) => {
                        channel.ready_state().await.map_err(transport_err)?
                            == RTCDataChannelState::Open
                    }
                    None => false,
                }
            } else {
                true
            };
            if control_open && video_open {
                return Ok(());
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    })
    .await
    .map_err(|_| LuminaError::Transport("webrtc data channels timed out".into()))?
}

async fn wait_until_connected(state_rx: &watch::Receiver<RTCPeerConnectionState>) -> Result<()> {
    // 30s: TURNS-over-WAN (DTLS/TCP/TLS) routinely exceeds the old 10s budget.
    for _ in 0..600 {
        if *state_rx.borrow() == RTCPeerConnectionState::Connected {
            return Ok(());
        }
        tokio::time::sleep(std::time::Duration::from_millis(50)).await;
    }
    Err(LuminaError::Transport(
        "webrtc peer connection timed out".into(),
    ))
}

/// Maintain the authenticated connection only. An ICE restart cannot change
/// either DTLS identity or replace the original control channels.
async fn maintain_host_ice(
    peer: Arc<dyn PeerConnection>,
    events: Arc<ConnectionEvents>,
    mut state: watch::Receiver<RTCPeerConnectionState>,
    original_fingerprint: String,
    binding: [u8; 32],
) {
    let mut generation: u32 = 0;
    let mut pending_answer: Option<SignalEnvelope> = None;
    let mut disconnected_since = None;
    loop {
        let phase = *state.borrow_and_update();
        if phase == RTCPeerConnectionState::Closed {
            return;
        }
        let pause = if phase == RTCPeerConnectionState::Connected {
            disconnected_since = None;
            Duration::from_secs(4)
        } else {
            if disconnected_since
                .get_or_insert_with(tokio::time::Instant::now)
                .elapsed()
                > Duration::from_secs(26)
            {
                let _ = peer.close().await;
                return;
            }
            Duration::from_millis(550)
        };
        tokio::select! {
            result = state.changed() => if result.is_err() { return } else { continue },
            _ = tokio::time::sleep(pause) => {}
        }
        if let Some(answer) = pending_answer.as_ref()
            && post_signal(&events.client, &events.config, answer.clone())
                .await
                .is_ok()
        {
            pending_answer = None;
            continue;
        }
        let Ok(Some(body)) = poll_signal(&events.client, &events.config, "offer").await else {
            continue;
        };
        let Ok(offer) = serde_json::from_value::<SignalEnvelope>(body) else {
            continue;
        };
        if generation.checked_add(1) != Some(offer.generation) {
            continue;
        }
        let Some(sdp) = offer.sdp else { continue };
        if fingerprints(&sdp).ok().as_ref() != Some(&original_fingerprint) {
            let _ = peer.close().await;
            return;
        }

        let result = tokio::time::timeout(Duration::from_secs(9), async {
            let _ = refresh_host_ice(&peer, &events).await;
            events.restart_in_use.store(true, Ordering::Release);
            peer.set_remote_description(
                RTCSessionDescription::offer(sdp.clone()).map_err(transport_err)?,
            )
            .await
            .map_err(transport_err)?;
            let answer = peer.create_answer(None).await.map_err(transport_err)?;
            if dtls_channel_binding(&sdp, &answer.sdp)? != binding {
                return Err(LuminaError::Auth(
                    "ICE restart changed DTLS identity".into(),
                ));
            }
            peer.set_local_description(answer)
                .await
                .map_err(transport_err)?;
            let gather_until = tokio::time::Instant::now() + Duration::from_secs(4);
            loop {
                if let Some(local) = peer.local_description().await
                    && local.sdp.contains("a=candidate:")
                    && (local.sdp.contains("a=end-of-candidates")
                        || tokio::time::Instant::now() >= gather_until)
                {
                    break Ok::<_, LuminaError>(local.sdp);
                }
                tokio::time::sleep(Duration::from_millis(70)).await;
            }
        })
        .await;
        let answer = match result {
            Ok(Ok(answer)) => answer,
            Ok(Err(error)) => {
                tracing::warn!(%error, "native host ICE restart could not apply the new description");
                let _ = peer.close().await;
                return;
            }
            Err(_) => {
                tracing::warn!(
                    "native host ICE restart did not gather any candidates within its deadline"
                );
                let _ = peer.close().await;
                return;
            }
        };
        generation = offer.generation;
        pending_answer = Some(SignalEnvelope {
            generation,
            restart_supported: true,
            session_id: events.config.session_id.clone(),
            token: signal_token(&events.config),
            role: "answer".into(),
            sdp: Some(answer),
            candidate: None,
            sdp_mid: None,
            sdp_mline_index: None,
        });
    }
}

async fn refresh_host_ice(peer: &Arc<dyn PeerConnection>, events: &ConnectionEvents) -> Result<()> {
    let endpoint = format!(
        "{}/v1/webrtc/ice",
        events.config.signaling_url.trim_end_matches('/')
    );
    let Some(token) = signal_token(&events.config) else {
        return Ok(());
    };
    let response = events
        .client
        .get(endpoint)
        .bearer_auth(token)
        .timeout(Duration::from_secs(4))
        .send()
        .await
        .and_then(reqwest::Response::error_for_status)
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    let value: serde_json::Value = response
        .json()
        .await
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    if let Some(servers) = value.get("iceServers").filter(|servers| {
        servers
            .as_array()
            .is_some_and(|servers| !servers.is_empty())
    }) {
        let config = peer.get_configuration().await;
        let servers = parse_ice_servers(Some(&servers.to_string()))
            .into_iter()
            .map(|server| RTCIceServer {
                urls: server.urls,
                username: server.username.unwrap_or_default(),
                credential: server.credential.unwrap_or_default(),
            })
            .collect();
        peer.set_configuration(
            RTCConfigurationBuilder::new()
                .with_ice_transport_policy(config.ice_transport_policy())
                .with_ice_servers(servers)
                .build(),
        )
        .await
        .map_err(transport_err)?;
    }
    Ok(())
}

async fn post_signal(
    client: &Client,
    config: &WebRtcConfig,
    envelope: SignalEnvelope,
) -> Result<()> {
    let endpoint = format!(
        "{}/v1/webrtc/signal",
        config.signaling_url.trim_end_matches('/')
    );
    let response = client
        .post(endpoint)
        .timeout(Duration::from_secs(5))
        .json(&envelope)
        .send()
        .await
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    if !response.status().is_success() {
        return Err(LuminaError::Transport(format!(
            "webrtc signaling failed with status {}",
            response.status()
        )));
    }
    Ok(())
}

async fn poll_signal(
    client: &Client,
    config: &WebRtcConfig,
    role: &str,
) -> Result<Option<serde_json::Value>> {
    let endpoint = format!(
        "{}/v1/webrtc/signal?sessionId={}&role={}",
        config.signaling_url.trim_end_matches('/'),
        config.session_id,
        role
    );
    let mut request = client.get(&endpoint).timeout(Duration::from_secs(5));
    // Send the session token in an Authorization header, never the query string,
    // so it does not leak into proxy/relay access logs.
    if let Some(token) = signal_token(config) {
        request = request.header("Authorization", format!("Bearer {token}"));
    }
    let response = request
        .send()
        .await
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    if !response.status().is_success() {
        return Ok(None);
    }
    response
        .json()
        .await
        .map(Some)
        .map_err(|error| LuminaError::Transport(error.to_string()))
}

async fn wait_for_sdp(
    client: &Client,
    config: &WebRtcConfig,
    role: &str,
    parse: fn(String) -> std::result::Result<RTCSessionDescription, webrtc::error::Error>,
) -> Result<RTCSessionDescription> {
    for _ in 0..120 {
        if let Some(body) = poll_signal(client, config, role).await? {
            let envelope: SignalEnvelope = serde_json::from_value(body)
                .map_err(|error| LuminaError::Transport(error.to_string()))?;
            if envelope.generation == 0
                && let Some(sdp) = envelope.sdp
            {
                return parse(sdp).map_err(transport_err);
            }
        }
        tokio::time::sleep(std::time::Duration::from_millis(100)).await;
    }
    Err(LuminaError::Transport(format!("webrtc {role} timed out")))
}

async fn collect_remote_ice(
    client: &Client,
    config: &WebRtcConfig,
    peer: &Arc<dyn PeerConnection>,
    state_rx: &watch::Receiver<RTCPeerConnectionState>,
) -> Result<()> {
    for _ in 0..50 {
        if let Some(body) = poll_signal(client, config, "ice").await?
            && let Some(candidates) = body.get("candidates").and_then(|v| v.as_array())
        {
            for entry in candidates {
                if let (Some(candidate), mid, index) = (
                    entry.get("candidate").and_then(|v| v.as_str()),
                    entry.get("sdpMid").and_then(|v| v.as_str()),
                    entry.get("sdpMLineIndex").and_then(|v| v.as_u64()),
                ) {
                    let init = RTCIceCandidateInit {
                        candidate: candidate.to_string(),
                        sdp_mid: mid.map(str::to_string),
                        sdp_mline_index: index.map(|v| v as u16),
                        ..Default::default()
                    };
                    let _ = peer.add_ice_candidate(init).await;
                }
            }
        }
        if *state_rx.borrow() == RTCPeerConnectionState::Connected {
            break;
        }
        tokio::time::sleep(std::time::Duration::from_millis(100)).await;
    }
    Ok(())
}

fn transport_err(error: webrtc::error::Error) -> LuminaError {
    LuminaError::Transport(error.to_string())
}
/// Reject non-HTTPS signaling URLs except loopback HTTP (local demo relay).
fn require_https_signaling(config: &WebRtcConfig) -> Result<()> {
    let url = reqwest::Url::parse(&config.signaling_url)
        .map_err(|_| LuminaError::Transport("invalid WebRTC signaling URL".into()))?;
    let host = url.host_str().unwrap_or_default();
    let loopback = host == "localhost"
        || host
            .trim_matches(['[', ']'])
            .parse::<std::net::IpAddr>()
            .is_ok_and(|ip| ip.is_loopback());
    if url.username().is_empty()
        && url.password().is_none()
        && url.fragment().is_none()
        && (url.scheme() == "https" || (url.scheme() == "http" && loopback))
    {
        return Ok(());
    }
    Err(LuminaError::Transport(
        "WebRTC signaling requires HTTPS or loopback HTTP without URL credentials".into(),
    ))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn terminal_peer_event_retires_retained_channel_pumps() {
        for terminal in [
            RTCPeerConnectionState::Failed,
            RTCPeerConnectionState::Closed,
        ] {
            let tasks = Arc::new(ChannelTasks::default());
            let (incoming_tx, incoming_rx) = mpsc::channel(1);
            let (video_tx, _) = mpsc::channel(1);
            let (control_tx, _) = mpsc::channel(1);
            tasks.track(spawn_incoming_channels(
                incoming_rx,
                video_tx,
                control_tx,
                Arc::new(Mutex::new(None)),
                Arc::new(Mutex::new(None)),
                tasks.clone(),
            ));
            let (state_tx, state_rx) = watch::channel(RTCPeerConnectionState::Connected);
            let events = ConnectionEvents {
                client: Client::new(),
                config: WebRtcConfig {
                    signaling_url: "http://127.0.0.1:1".into(),
                    session_id: "retained-owner".into(),
                    session_token: None,
                    stun_url: None,
                },
                incoming_tx: Some(incoming_tx.clone()),
                state_tx,
                tasks: tasks.clone(),
                host: false,
                restart_in_use: AtomicBool::new(false),
            };
            events.on_connection_state_change(terminal).await;
            assert_eq!(*state_rx.borrow(), terminal);
            let retired = tokio::time::timeout(Duration::from_millis(100), async {
                while !incoming_tx.is_closed() {
                    tokio::task::yield_now().await;
                }
            })
            .await;
            tasks.cancel();
            assert!(
                retired.is_ok(),
                "terminal peer event must retire pumps even while its event owner remains retained"
            );
        }
    }

    struct NoopEvents;

    #[async_trait]
    impl PeerConnectionEventHandler for NoopEvents {}

    async fn real_peer() -> Arc<dyn PeerConnection> {
        Arc::new(
            PeerConnectionBuilder::new()
                .with_handler(Arc::new(NoopEvents))
                .with_udp_addrs(vec!["127.0.0.1:0".to_owned()])
                .build()
                .await
                .expect("local peer must initialize"),
        )
    }

    fn connection_with_sampler(
        peer: Arc<dyn PeerConnection>,
        state_rx: watch::Receiver<RTCPeerConnectionState>,
    ) -> WebRtcConnection {
        let (_, video_rx) = mpsc::channel(1);
        let (_, control_rx) = mpsc::channel(1);
        let rtt_ms = Arc::new(AtomicU64::new(0));
        let rtt_sampler = spawn_rtt_sampler(Arc::clone(&peer), state_rx, Arc::clone(&rtt_ms));
        WebRtcConnection {
            _lifetime: PeerLifetime::new(Arc::clone(&peer), Arc::new(ChannelTasks::default())),
            _peer: peer,
            _rtt_sampler: rtt_sampler,
            video_rx: parking_lot::Mutex::new(Some(video_rx)),
            video_tx: Arc::new(Mutex::new(None)),
            control_rx: Mutex::new(control_rx),
            control_tx: Arc::new(Mutex::new(None)),
            file_transfer_status: AtomicBool::new(false),
            clipboard_parts: AtomicBool::new(false),
            clipboard_rx: parking_lot::Mutex::default(),
            clipboard_tx: Mutex::new(()),
            control_crypto: parking_lot::Mutex::new(None),
            rtt_ms,
            handshake_binding: [0; 32],
        }
    }

    #[test]
    fn dtls_binding_covers_both_fingerprints_and_ignores_formatting() {
        let offer = "v=0\r\na=fingerprint:sha-256 AA:BB\r\na=setup:actpass\r\n";
        let answer = "v=0\r\na=fingerprint:sha-256 CC:DD\r\n";
        let binding = dtls_channel_binding(offer, answer).unwrap();
        // Same fingerprints, other case, order and repetition: same binding.
        let restated = "a=fingerprint:sha-256 cc:dd\na=fingerprint:sha-256 CC:DD\n";
        assert_eq!(dtls_channel_binding(offer, restated).unwrap(), binding);
        // A relay substituting either side's fingerprint changes it.
        let forged = "a=fingerprint:sha-256 EE:FF\r\n";
        assert_ne!(dtls_channel_binding(forged, answer).unwrap(), binding);
        assert_ne!(dtls_channel_binding(offer, forged).unwrap(), binding);
        // Roles are not interchangeable, and a description without one fails.
        assert_ne!(dtls_channel_binding(answer, offer).unwrap(), binding);
        assert!(dtls_channel_binding("v=0\r\n", answer).is_err());
    }

    #[tokio::test]
    async fn closing_connection_rejects_an_already_queued_authenticated_mutation() {
        let peer = real_peer().await;
        let (_state_tx, state_rx) = watch::channel(RTCPeerConnectionState::Connected);
        let mut connection = connection_with_sampler(peer, state_rx);
        let (wire, receive) = mpsc::channel(1);
        connection.control_rx = Mutex::new(receive);
        connection
            .enable_control_crypto(&[0x41; 32], &[0x73; 32])
            .unwrap();
        let command = lumina_core::control::ControlMessage {
            kind: lumina_core::control::MSG_INPUT,
            payload: b"queued-mutation".to_vec(),
        }
        .encode();
        wire.send(Encryptor::new(&[0x73; 32]).encrypt(&command).unwrap())
            .await
            .unwrap();
        connection.close().await;
        assert!(
            connection.recv_control().await.is_err(),
            "closing a revoked peer must reject queued mutations before dispatch"
        );
    }

    #[tokio::test]
    async fn authenticated_control_rejects_plaintext_tamper_replay_and_direction_reflection() {
        use crate::handshake::{HandshakeIo, WebRtcHandshakeIo};
        let peer = real_peer().await;
        let (_state_tx, state_rx) = watch::channel(RTCPeerConnectionState::Connected);
        let mut connection = connection_with_sampler(peer, state_rx);
        let (wire, receive) = mpsc::channel(8);
        connection.control_rx = Mutex::new(receive);
        let send_key = [0x41; 32];
        let receive_key = [0x73; 32];
        let mut io = WebRtcHandshakeIo {
            connection: &connection,
        };
        let _ = io.enable_control_crypto(&send_key, &receive_key);

        let control = lumina_core::control::ControlMessage::input("paired-fixture").encode();
        wire.send(control.clone()).await.unwrap();
        assert!(
            connection.recv_control().await.is_err(),
            "forwarding a valid handshake cannot authorize relay-injected plaintext controls"
        );
        let mut remote = Encryptor::new(&receive_key);
        let record = remote.encrypt(&control).unwrap();
        let mut tampered = record.clone();
        *tampered.last_mut().unwrap() ^= 1;
        wire.send(tampered).await.unwrap();
        assert!(connection.recv_control().await.is_err());
        wire.send(record.clone()).await.unwrap();
        assert_eq!(connection.recv_control().await.unwrap(), control);
        wire.send(record).await.unwrap();
        assert!(
            connection.recv_control().await.is_err(),
            "a valid control must dispatch at most once"
        );
        wire.send(Encryptor::new(&send_key).encrypt(&control).unwrap())
            .await
            .unwrap();
        assert!(
            connection.recv_control().await.is_err(),
            "opposite-direction ciphertext must not be accepted"
        );
        assert!(
            connection
                .enable_control_crypto(&send_key, &receive_key)
                .is_err(),
            "key reinstallation must never reset a nonce counter"
        );
        connection.close().await;
    }

    #[tokio::test(start_paused = true)]
    async fn stalled_control_write_fails_within_the_deadline_and_retires_the_connection() {
        let retired = std::sync::atomic::AtomicBool::new(false);
        let started = tokio::time::Instant::now();
        let result = bounded_control_write(
            std::future::pending::<std::result::Result<usize, String>>(),
            || retired.store(true, Ordering::SeqCst),
        )
        .await;
        assert!(matches!(result, Err(LuminaError::Transport(_))));
        assert_eq!(started.elapsed(), CONTROL_WRITE_TIMEOUT);
        assert!(retired.load(Ordering::SeqCst));

        let quick = bounded_control_write(async { Ok::<_, String>(3usize) }, || {
            panic!("a completed write must not retire the connection")
        })
        .await;
        assert!(quick.is_ok());
    }

    #[tokio::test]
    async fn control_kinds_are_read_only_in_their_own_phase() {
        use lumina_core::control::{ControlMessage, MSG_ACCESS_REVEAL, MSG_HANDSHAKE, MSG_INPUT};
        let peer = real_peer().await;
        let (_state_tx, state_rx) = watch::channel(RTCPeerConnectionState::Connected);
        let mut connection = connection_with_sampler(peer, state_rx);
        let (wire, receive) = mpsc::channel(8);
        connection.control_rx = Mutex::new(receive);
        let frame = |kind| {
            ControlMessage {
                kind,
                payload: b"{}".to_vec(),
            }
            .encode()
        };

        // Before authentication: handshake frames pass, authenticated-only
        // kinds are refused in both directions.
        wire.send(frame(MSG_HANDSHAKE)).await.unwrap();
        assert!(connection.recv_control().await.is_ok());
        wire.send(frame(MSG_INPUT)).await.unwrap();
        assert!(connection.recv_control().await.is_err());
        assert!(connection.send_control(&frame(MSG_INPUT)).await.is_err());

        // After authentication: a sealed handshake or reveal frame is refused.
        let receive_key = [0x73; 32];
        connection
            .enable_control_crypto(&[0x41; 32], &receive_key)
            .unwrap();
        let mut remote = Encryptor::new(&receive_key);
        for kind in [MSG_HANDSHAKE, MSG_ACCESS_REVEAL] {
            wire.send(remote.encrypt(&frame(kind)).unwrap())
                .await
                .unwrap();
            assert!(
                connection.recv_control().await.is_err(),
                "kind {kind} must never be read after authentication"
            );
        }
        wire.send(remote.encrypt(&frame(MSG_INPUT)).unwrap())
            .await
            .unwrap();
        assert_eq!(connection.recv_control().await.unwrap(), frame(MSG_INPUT));
        connection.close().await;
    }

    #[tokio::test]
    async fn dropping_connection_releases_peer_retained_by_production_rtt_sampler() {
        let peer = real_peer().await;
        let retained_peer = Arc::downgrade(&peer);
        let (_state_tx, state_rx) = watch::channel(RTCPeerConnectionState::Connected);
        let connection = connection_with_sampler(peer, state_rx);
        assert!(retained_peer.upgrade().is_some());
        drop(connection);
        tokio::time::timeout(Duration::from_secs(1), async {
            while retained_peer.upgrade().is_some() {
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
        })
        .await
        .expect("retiring the connection must release its sampler's actual peer reference");
    }

    #[tokio::test]
    async fn terminal_connection_states_release_sampler_peer_while_guard_remains_alive() {
        for terminal in [
            RTCPeerConnectionState::Closed,
            RTCPeerConnectionState::Failed,
        ] {
            let peer = real_peer().await;
            let retained_peer = Arc::downgrade(&peer);
            let (state_tx, state_rx) = watch::channel(RTCPeerConnectionState::Disconnected);
            let sampler = spawn_rtt_sampler(peer, state_rx, Arc::new(AtomicU64::new(0)));
            tokio::task::yield_now().await;
            assert!(retained_peer.upgrade().is_some(), "disconnect can recover");
            assert!(!sampler.0.is_finished());

            state_tx.send(terminal).expect("sampler must observe state");
            tokio::time::timeout(Duration::from_secs(1), async {
                while retained_peer.upgrade().is_some() {
                    tokio::time::sleep(Duration::from_millis(5)).await;
                }
            })
            .await
            .expect("terminal state must release the sampler's peer before its next tick");
            drop(sampler);
        }
    }

    #[tokio::test]
    async fn closed_state_source_releases_sampler_peer_while_guard_remains_alive() {
        let peer = real_peer().await;
        let retained_peer = Arc::downgrade(&peer);
        let (state_tx, state_rx) = watch::channel(RTCPeerConnectionState::Connected);
        let sampler = spawn_rtt_sampler(peer, state_rx, Arc::new(AtomicU64::new(0)));
        drop(state_tx);

        tokio::time::timeout(Duration::from_secs(1), async {
            while retained_peer.upgrade().is_some() {
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
        })
        .await
        .expect("a closed state source must release the sampler's peer");
        drop(sampler);
    }
}
