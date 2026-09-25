//! str0m-based WebRTC transport (Sans-IO, rust-crypto backend).
//!
//! str0m is a Sans-IO WebRTC implementation: the application owns the
//! `UdpSocket` and drives the [`Rtc`] instance via `handle_input` /
//! `poll_output`. This avoids the webrtc-rs maintenance stall and uses a
//! pure-Rust crypto backend (`rust-crypto` feature), so it cross-compiles to
//! Android with zero C dependencies.
//!
//! The public API surface mirrors [`super::webrtc::WebRtcConnection`] so the
//! FFI layer can switch between webrtc-rs and str0m via the `webrtc` /
//! `str0m-webrtc` feature flags without changing call sites.
//!
//! # Connectivity model
//!
//! str0m leaves NIC/STUN/TURN candidate gathering to the application (it is a
//! Sans-IO library). This module binds one UDP socket, registers it as a host
//! ICE candidate and exchanges it (plus remote candidates) with the peer via
//! the same relay HTTP signaling as the webrtc-rs transport. Reflexive (srflx)
//! candidates would require an external STUN gatherer and are intentionally out
//! of scope for this Sans-IO driver.

use std::collections::{HashMap, VecDeque};
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use lumina_core::error::{LuminaError, Result};
use reqwest::Client;
use serde::{Deserialize, Serialize};
use str0m::change::{SdpAnswer, SdpOffer};
use str0m::channel::ChannelId;
use str0m::net::{Protocol, Receive};
use str0m::{Candidate, Event, IceConnectionState, Input, Output, Rtc, RtcConfig};
use tokio::net::UdpSocket;
use tokio::sync::{mpsc, oneshot, Mutex};

const VIDEO_LABEL: &str = "lumina-video";
const CONTROL_LABEL: &str = "lumina-control";

/// Largest UDP datagram str0m expects to handle (matches its internal cap).
const RECV_BUF_SIZE: usize = 2000;

/// How long `connect_*` waits for ICE + DTLS to come up before giving up.
const CONNECT_TIMEOUT: Duration = Duration::from_secs(15);

/// Poll cadence for trickle-ICE candidates published by the peer.
const ICE_POLL_INTERVAL: Duration = Duration::from_millis(100);
/// Number of relay polls before stopping remote-candidate collection.
const ICE_POLL_ITERATIONS: usize = 600; // ~60s

/// Configuration for a str0m-based WebRTC session (mirrors `webrtc::WebRtcConfig`).
///
/// `stun_url` is accepted for API parity; str0m does not gather server-reflexive
/// candidates itself (NIC/STUN gathering is application-side in Sans-IO), so the
/// value only seeds egress-interface detection for the host candidate.
#[derive(Clone, Debug)]
pub struct Str0mConfig {
    pub signaling_url: String,
    pub session_id: String,
    pub session_token: Option<String>,
    pub stun_url: Option<String>,
}

/// Body of a relay signaling request. Identical shape to the webrtc-rs transport
/// so both transports share the same relay protocol.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct SignalEnvelope {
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

#[derive(Clone, Copy, PartialEq, Eq, Hash, Debug)]
enum ChanKind {
    Video,
    Control,
}

/// Command dispatched from [`Str0mConnection`] to the driver task owning `Rtc`.
enum DriverCmd {
    Send {
        kind: ChanKind,
        data: Vec<u8>,
        reply: oneshot::Sender<Result<()>>,
    },
}

/// State shared between the setup drains and the driver run loop. All mutations
/// of the data-channel bookkeeping live here so the `Rtc` single-mutation
/// invariant is respected (the driver is the sole `&mut Rtc` owner).
struct DriverState {
    by_kind: HashMap<ChanKind, ChannelId>,
    by_id: HashMap<ChannelId, ChanKind>,
    connected: Option<oneshot::Sender<()>>,
    rtt_ms: Arc<AtomicU64>,
}

impl DriverState {
    fn fire_connected(&mut self) {
        if let Some(tx) = self.connected.take() {
            let _ = tx.send(());
        }
    }

    async fn handle_event(
        &mut self,
        event: Event,
        video_tx: &mpsc::Sender<Vec<u8>>,
        control_tx: &mpsc::Sender<Vec<u8>>,
    ) {
        match event {
            Event::Connected | Event::IceConnectionStateChange(IceConnectionState::Connected) => {
                self.fire_connected();
            }
            Event::ChannelOpen(id, label) => {
                let Some(kind) = channel_kind(&label) else {
                    return;
                };
                self.by_kind.insert(kind, id);
                self.by_id.insert(id, kind);
            }
            Event::ChannelData(data) => {
                if let Some(&kind) = self.by_id.get(&data.id) {
                    match kind {
                        ChanKind::Video => {
                            let _ = video_tx.send(data.data).await;
                        }
                        ChanKind::Control => {
                            let _ = control_tx.send(data.data).await;
                        }
                    }
                }
            }
            Event::ChannelClose(id) => {
                if let Some(kind) = self.by_id.remove(&id) {
                    self.by_kind.remove(&kind);
                }
            }
            Event::PeerStats(stats) => {
                if let Some(rtt) = stats.rtt {
                    self.rtt_ms.store(rtt.as_millis() as u64, Ordering::Relaxed);
                }
            }
            _ => {}
        }
    }

    /// Writes `data` to the requested data channel. Performs a single `Rtc`
    /// mutation; the caller drains `poll_output` afterward.
    fn send(&self, rtc: &mut Rtc, kind: ChanKind, data: &[u8]) -> Result<()> {
        let id = self
            .by_kind
            .get(&kind)
            .copied()
            .ok_or_else(|| LuminaError::Transport("webrtc data channel not open".into()))?;
        let mut channel = rtc
            .channel(id)
            .ok_or_else(|| LuminaError::Transport("webrtc data channel unavailable".into()))?;
        let accepted = channel
            .write(true, data)
            .map_err(|e| LuminaError::Transport(e.to_string()))?;
        if accepted {
            Ok(())
        } else {
            Err(LuminaError::Transport(
                "webrtc data channel write rejected (buffer full)".into(),
            ))
        }
    }
}

fn channel_kind(label: &str) -> Option<ChanKind> {
    match label {
        VIDEO_LABEL => Some(ChanKind::Video),
        CONTROL_LABEL => Some(ChanKind::Control),
        _ => None,
    }
}

/// A str0m-based WebRTC connection (mirrors `webrtc::WebRtcConnection`).
pub struct Str0mConnection {
    /// Inbound video packets, handed to exactly one consumer via
    /// [`Str0mConnection::take_video_receiver`] (single-consumer guard).
    video_rx: parking_lot::Mutex<Option<mpsc::Receiver<Vec<u8>>>>,
    control_rx: Mutex<mpsc::Receiver<Vec<u8>>>,
    cmd_tx: mpsc::Sender<DriverCmd>,
    rtt_ms: Arc<AtomicU64>,
}

impl Str0mConnection {
    /// Connect as a viewer: create the offer with both data channels, exchange
    /// SDP via the relay, then drive ICE + the event loop until connected.
    pub async fn connect_viewer(config: Str0mConfig) -> Result<Self> {
        require_https_signaling(&config)?;
        let client = Client::new();

        let mut rtc = build_rtc()?;
        let (socket, cand_addr, candidate) = bind_udp(config.as_ref()).await?;
        rtc.add_local_candidate(candidate.clone());

        let mut changes = rtc.sdp_api();
        let _ = changes.add_channel(VIDEO_LABEL.to_string());
        let _ = changes.add_channel(CONTROL_LABEL.to_string());
        let (offer, pending) = changes.apply().ok_or_else(|| {
            LuminaError::Transport("str0m data-channel offer negotiation failed".into())
        })?;

        post_signal(
            &client,
            &config,
            SignalEnvelope {
                session_id: config.session_id.clone(),
                role: "offer".into(),
                token: config.session_token.clone(),
                sdp: Some(offer.to_sdp_string()),
                candidate: None,
                sdp_mid: None,
                sdp_mline_index: None,
            },
        )
        .await?;

        let answer = wait_for_answer(&client, &config).await?;
        rtc.sdp_api()
            .accept_answer(pending, answer)
            .map_err(rtc_err)?;

        let _ = post_ice_candidate(&client, &config, &candidate).await;
        Self::launch(rtc, socket, cand_addr, client, config).await
    }

    /// Connect as a host: wait for the viewer's offer, answer it, then drive
    /// ICE + the event loop. Data channels are opened by the viewer and learned
    /// via DCEP (`Event::ChannelOpen`).
    pub async fn connect_host(config: Str0mConfig, bind_addr: SocketAddr) -> Result<Self> {
        require_https_signaling(&config)?;
        let client = Client::new();

        let mut rtc = build_rtc()?;
        let (socket, cand_addr, candidate) = bind_udp_with(config.as_ref(), bind_addr).await?;
        rtc.add_local_candidate(candidate.clone());

        let offer = wait_for_offer(&client, &config).await?;
        let answer = rtc.sdp_api().accept_offer(offer).map_err(rtc_err)?;
        post_signal(
            &client,
            &config,
            SignalEnvelope {
                session_id: config.session_id.clone(),
                role: "answer".into(),
                token: config.session_token.clone(),
                sdp: Some(answer.to_sdp_string()),
                candidate: None,
                sdp_mid: None,
                sdp_mline_index: None,
            },
        )
        .await?;

        let _ = post_ice_candidate(&client, &config, &candidate).await;
        Self::launch(rtc, socket, cand_addr, client, config).await
    }

    /// Take the connection's single inbound video receiver.
    ///
    /// Ownership enforces a single consumer: the first caller gets the
    /// receiver, any second pump start gets a clear error instead of
    /// interleaving two consumers on one encoded packet stream (which would
    /// split each decoder's reference chain). Mirrors
    /// `webrtc::WebRtcConnection::take_video_receiver`.
    pub fn take_video_receiver(&self) -> Result<mpsc::Receiver<Vec<u8>>> {
        self.video_rx.lock().take().ok_or_else(|| {
            LuminaError::Transport("webrtc video channel already has an active pump".into())
        })
    }

    /// Receive a control message from the `lumina-control` data channel.
    pub async fn recv_control(&self) -> Result<Vec<u8>> {
        self.control_rx
            .lock()
            .await
            .recv()
            .await
            .ok_or_else(|| LuminaError::Transport("webrtc control channel closed".into()))
    }

    /// Send an encoded video packet over the `lumina-video` data channel.
    /// Oversized frames (large keyframes) are split into SCTP-sized chunks
    /// the viewer reassembles (see [`crate::video_fragment`]).
    pub async fn send_video(&self, payload: &[u8]) -> Result<()> {
        if crate::video_fragment::needs_fragmentation(payload.len()) {
            for chunk in crate::video_fragment::fragment_frame(payload) {
                self.send_kind(ChanKind::Video, &chunk).await?;
            }
            return Ok(());
        }
        self.send_kind(ChanKind::Video, payload).await
    }

    /// Send a control message over the `lumina-control` data channel.
    pub async fn send_control(&self, payload: &[u8]) -> Result<()> {
        self.send_kind(ChanKind::Control, payload).await
    }

    /// Round-trip time in milliseconds, refreshed from ICE consent stats.
    pub fn rtt_ms(&self) -> f64 {
        self.rtt_ms.load(Ordering::Relaxed) as f64
    }

    async fn send_kind(&self, kind: ChanKind, payload: &[u8]) -> Result<()> {
        let (reply_tx, reply_rx) = oneshot::channel();
        self.cmd_tx
            .send(DriverCmd::Send {
                kind,
                data: payload.to_vec(),
                reply: reply_tx,
            })
            .await
            .map_err(|_| LuminaError::Transport("webrtc driver closed".into()))?;
        reply_rx
            .await
            .map_err(|_| LuminaError::Transport("webrtc driver dropped reply".into()))?
    }

    /// Spawns the Sans-IO driver task and the remote-ICE collector, then waits
    /// for the peer connection to come up before returning.
    async fn launch(
        rtc: Rtc,
        socket: UdpSocket,
        cand_addr: SocketAddr,
        client: Client,
        config: Str0mConfig,
    ) -> Result<Self> {
        let (video_tx, video_rx) = mpsc::channel::<Vec<u8>>(8);
        let (control_tx, control_rx) = mpsc::channel::<Vec<u8>>(32);
        let (cmd_tx, cmd_rx) = mpsc::channel::<DriverCmd>(32);
        let (remote_tx, remote_rx) = mpsc::channel::<Candidate>(64);
        let (connected_tx, connected_rx) = oneshot::channel::<()>();
        let rtt_ms = Arc::new(AtomicU64::new(0));

        tokio::spawn(drive_rtc(
            rtc,
            socket,
            cmd_rx,
            remote_rx,
            video_tx,
            control_tx,
            rtt_ms.clone(),
            Some(connected_tx),
            cand_addr,
        ));

        {
            let client = client.clone();
            let config = config.clone();
            tokio::spawn(collect_remote_ice(client, config, remote_tx));
        }

        tokio::time::timeout(CONNECT_TIMEOUT, connected_rx)
            .await
            .map_err(|_| LuminaError::Transport("str0m webrtc ICE connection timed out".into()))?
            .map_err(|_| {
                LuminaError::Transport("str0m webrtc driver exited before connecting".into())
            })?;

        Ok(Self {
            video_rx: parking_lot::Mutex::new(Some(video_rx)),
            control_rx: Mutex::new(control_rx),
            cmd_tx,
            rtt_ms,
        })
    }
}

impl AsRef<Str0mConfig> for Str0mConfig {
    fn as_ref(&self) -> &Str0mConfig {
        self
    }
}

/// Sans-IO event loop. Owns the `Rtc` and the `UdpSocket`, and is the only task
/// that ever holds `&mut Rtc`. This is what keeps str0m's single-mutation
/// invariant sound: every mutation (a channel write, an incoming packet, a
/// timeout, or one remote-candidate add) is followed by a full drain of
/// `poll_output` before the next mutation.
#[allow(clippy::too_many_arguments)]
async fn drive_rtc(
    mut rtc: Rtc,
    socket: UdpSocket,
    mut cmd_rx: mpsc::Receiver<DriverCmd>,
    mut remote_rx: mpsc::Receiver<Candidate>,
    video_tx: mpsc::Sender<Vec<u8>>,
    control_tx: mpsc::Sender<Vec<u8>>,
    rtt_ms: Arc<AtomicU64>,
    connected: Option<oneshot::Sender<()>>,
    cand_addr: SocketAddr,
) {
    let mut state = DriverState {
        by_kind: HashMap::new(),
        by_id: HashMap::new(),
        connected,
        rtt_ms,
    };
    let mut pending_remote: VecDeque<Candidate> = VecDeque::new();
    let mut buf = vec![0u8; RECV_BUF_SIZE];

    loop {
        // === DRAIN === flush every queued output until the engine is idle.
        let next_timeout = loop {
            match rtc.poll_output() {
                Ok(Output::Timeout(t)) => break t,
                Ok(Output::Transmit(t)) => {
                    let _ = socket.send_to(&t.contents, t.destination).await;
                }
                Ok(Output::Event(event)) => {
                    state.handle_event(event, &video_tx, &control_tx).await;
                }
                Err(_) => break Instant::now() + Duration::from_secs(2),
            }
        };

        // Apply at most ONE remote candidate (a single mutation), then re-drain.
        if let Some(candidate) = pending_remote.pop_front() {
            rtc.add_remote_candidate(candidate);
            continue;
        }

        // === WAIT === for exactly one input, then loop back to drain.
        let wait = next_timeout.saturating_duration_since(Instant::now());
        let wait = if wait.is_zero() {
            Duration::from_millis(1)
        } else {
            wait
        };

        tokio::select! {
            biased;
            // Outgoing writes from the application.
            cmd = cmd_rx.recv() => {
                match cmd {
                    Some(DriverCmd::Send { kind, data, reply }) => {
                        let _ = reply.send(state.send(&mut rtc, kind, &data));
                    }
                    None => return,
                }
            }
            // Incoming UDP from the peer (STUN/DTLS/SCTP).
            recv = socket.recv_from(&mut buf) => {
                match recv {
                    Ok((len, source)) => {
                        if let Ok(receive) = Receive::new(Protocol::Udp, source, cand_addr, &buf[..len]) {
                            let _ = rtc.handle_input(Input::Receive(Instant::now(), receive));
                        }
                    }
                    Err(_) => return,
                }
            }
            // Trickle-ICE candidates fetched from the relay by the collector task.
            candidate = remote_rx.recv() => {
                if let Some(candidate) = candidate {
                    pending_remote.push_back(candidate);
                }
            }
            // The engine's next internal deadline.
            _ = tokio::time::sleep(wait) => {
                let _ = rtc.handle_input(Input::Timeout(Instant::now()));
            }
        }
    }
}

fn build_rtc() -> Result<Rtc> {
    // rust-crypto is the only backend enabled via Cargo features, so
    // `from_feature_flags()` resolves to the pure-Rust provider. Configure it
    // per-instance (no process-global state) and enable ~1s stats for RTT.
    let provider = str0m::crypto::from_feature_flags();
    let config = RtcConfig::new()
        .set_crypto_provider(Arc::new(provider))
        .set_stats_interval(Some(Duration::from_secs(1)));
    Ok(config.build(Instant::now()))
}

/// Binds an ephemeral UDP socket and derives a host ICE candidate for it.
async fn bind_udp(config: &Str0mConfig) -> Result<(UdpSocket, SocketAddr, Candidate)> {
    bind_udp_with(
        config,
        SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), 0),
    )
    .await
}

async fn bind_udp_with(
    config: &Str0mConfig,
    bind_addr: SocketAddr,
) -> Result<(UdpSocket, SocketAddr, Candidate)> {
    let socket = UdpSocket::bind(bind_addr)
        .await
        .map_err(|e| LuminaError::Transport(format!("str0m udp bind failed: {e}")))?;
    let port = socket
        .local_addr()
        .map_err(|e| LuminaError::Transport(e.to_string()))?
        .port();
    let ip = detect_egress_ip(config).ok_or_else(|| {
        LuminaError::Transport("no local network interface for ICE host candidate".into())
    })?;
    let cand_addr = SocketAddr::new(ip, port);
    let candidate = Candidate::host(cand_addr, "udp")
        .map_err(|e| LuminaError::Transport(format!("str0m ice host candidate: {e}")))?;
    Ok((socket, cand_addr, candidate))
}

/// Best-effort discovery of the egress interface IP. Asks the OS routing table
/// which interface it would use to reach a public (or STUN) address — UDP
/// `connect` sends no packets, it only installs the default destination so
/// `local_addr()` reflects the chosen interface.
fn detect_egress_ip(config: &Str0mConfig) -> Option<IpAddr> {
    let target = egress_probe_target(config);
    let probe = std::net::UdpSocket::bind("0.0.0.0:0").ok()?;
    probe.connect(target).ok()?;
    Some(probe.local_addr().ok()?.ip())
}

/// Resolves a probe target from the configured STUN URL (literal IP only — no
/// DNS to keep setup synchronous), falling back to a public anycast address.
fn egress_probe_target(config: &Str0mConfig) -> SocketAddr {
    if let Some(url) = config.stun_url.as_deref() {
        let stripped = url.trim_start_matches("stuns:").trim_start_matches("stun:");
        if let Some((host, port)) = stripped.rsplit_once(':') {
            if let (Ok(ip), Ok(port)) = (host.parse::<IpAddr>(), port.parse::<u16>()) {
                return SocketAddr::new(ip, port);
            }
        }
    }
    SocketAddr::new(IpAddr::V4(Ipv4Addr::new(8, 8, 8, 8)), 80)
}

async fn post_ice_candidate(
    client: &Client,
    config: &Str0mConfig,
    candidate: &Candidate,
) -> Result<()> {
    post_signal(
        client,
        config,
        SignalEnvelope {
            session_id: config.session_id.clone(),
            role: "ice".into(),
            token: config.session_token.clone(),
            sdp: None,
            candidate: Some(candidate.to_sdp_string()),
            sdp_mid: None,
            sdp_mline_index: Some(0),
        },
    )
    .await
}

/// Polls the relay for the peer's trickle-ICE candidates and feeds each one to
/// the driver. Runs for a bounded window that comfortably covers connection
/// establishment.
async fn collect_remote_ice(
    client: Client,
    config: Str0mConfig,
    remote_tx: mpsc::Sender<Candidate>,
) {
    for _ in 0..ICE_POLL_ITERATIONS {
        if let Ok(Some(body)) = poll_signal(&client, &config, "ice").await {
            if let Some(candidates) = body.get("candidates").and_then(|v| v.as_array()) {
                for entry in candidates {
                    let Some(candidate) = entry
                        .get("candidate")
                        .and_then(|v| v.as_str())
                        .and_then(|s| Candidate::from_sdp_string(s).ok())
                    else {
                        continue;
                    };
                    // Driver gone (connection dropped) — stop collecting.
                    if remote_tx.send(candidate).await.is_err() {
                        return;
                    }
                }
            }
        }
        tokio::time::sleep(ICE_POLL_INTERVAL).await;
    }
}

async fn wait_for_offer(client: &Client, config: &Str0mConfig) -> Result<SdpOffer> {
    for _ in 0..120 {
        if let Some(body) = poll_signal(client, config, "offer").await? {
            if let Some(sdp) = envelope_sdp(body)? {
                return SdpOffer::from_sdp_string(&sdp).map_err(rtc_err);
            }
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    Err(LuminaError::Transport("webrtc offer timed out".into()))
}

async fn wait_for_answer(client: &Client, config: &Str0mConfig) -> Result<SdpAnswer> {
    for _ in 0..120 {
        if let Some(body) = poll_signal(client, config, "answer").await? {
            if let Some(sdp) = envelope_sdp(body)? {
                return SdpAnswer::from_sdp_string(&sdp).map_err(rtc_err);
            }
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    Err(LuminaError::Transport("webrtc answer timed out".into()))
}

fn envelope_sdp(body: serde_json::Value) -> Result<Option<String>> {
    let envelope: SignalEnvelope =
        serde_json::from_value(body).map_err(|e| LuminaError::Transport(e.to_string()))?;
    Ok(envelope.sdp)
}

/// Reject non-`https://` signaling URLs so session tokens never travel in cleartext.
fn require_https_signaling(config: &Str0mConfig) -> Result<()> {
    if !config
        .signaling_url
        .to_ascii_lowercase()
        .starts_with("https://")
    {
        return Err(LuminaError::Transport(format!(
            "insecure WebRTC signaling URL: must be https:// (got {})",
            config.signaling_url
        )));
    }
    Ok(())
}

async fn post_signal(
    client: &Client,
    config: &Str0mConfig,
    envelope: SignalEnvelope,
) -> Result<()> {
    let endpoint = format!(
        "{}/v1/webrtc/signal",
        config.signaling_url.trim_end_matches('/')
    );
    let response = client
        .post(endpoint)
        .json(&envelope)
        .send()
        .await
        .map_err(|e| LuminaError::Transport(e.to_string()))?;
    if !response.status().is_success() {
        return Err(LuminaError::Transport(format!(
            "webrtc signaling POST failed with status {}",
            response.status()
        )));
    }
    Ok(())
}

async fn poll_signal(
    client: &Client,
    config: &Str0mConfig,
    role: &str,
) -> Result<Option<serde_json::Value>> {
    let endpoint = format!(
        "{}/v1/webrtc/signal?sessionId={}&role={}",
        config.signaling_url.trim_end_matches('/'),
        config.session_id,
        role
    );
    // The session token rides in the Authorization header, never the query
    // string, so it does not leak into proxy/relay access logs.
    let mut request = client.get(&endpoint);
    if let Some(token) = &config.session_token {
        request = request.header("Authorization", format!("Bearer {token}"));
    }
    let response = request
        .send()
        .await
        .map_err(|e| LuminaError::Transport(e.to_string()))?;
    if !response.status().is_success() {
        return Ok(None);
    }
    response
        .json()
        .await
        .map(Some)
        .map_err(|e| LuminaError::Transport(e.to_string()))
}

fn rtc_err<E: std::fmt::Display>(error: E) -> LuminaError {
    LuminaError::Transport(error.to_string())
}
