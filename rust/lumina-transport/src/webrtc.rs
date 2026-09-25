use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use async_trait::async_trait;
use bytes::BytesMut;
use lumina_core::error::{LuminaError, Result};
use reqwest::Client;
use serde::{Deserialize, Serialize};
use tokio::sync::{mpsc, watch, Mutex};
use webrtc::data_channel::{DataChannel, DataChannelEvent};
use webrtc::peer_connection::{
    register_default_interceptors, MediaEngine, PeerConnection, PeerConnectionBuilder,
    PeerConnectionEventHandler, RTCConfigurationBuilder, RTCIceCandidateInit, RTCIceServer,
    RTCPeerConnectionIceEvent, RTCPeerConnectionState, RTCSessionDescription, Registry,
    StatsSelector,
};

const VIDEO_LABEL: &str = "lumina-video";
const CONTROL_LABEL: &str = "lumina-control";

/// webrtc-rs rejects data-channel sends above this (SctpMaxMessageSize
/// default); control messages — including file chunks — must stay under it.
pub const MAX_SCTP_MESSAGE_SIZE: usize = 64 * 1024;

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

pub struct WebRtcConnection {
    _peer: Arc<dyn PeerConnection>,
    /// Inbound video packets, handed to exactly one consumer via
    /// [`WebRtcConnection::take_video_receiver`]. `Option` + synchronous
    /// `parking_lot` mutex: taking is instantaneous, and a second pump start
    /// fails with a clear error instead of interleaving two decode chains.
    video_rx: parking_lot::Mutex<Option<mpsc::Receiver<Vec<u8>>>>,
    video_tx: Option<Arc<dyn DataChannel>>,
    control_rx: Mutex<mpsc::Receiver<Vec<u8>>>,
    control_tx: Arc<Mutex<Option<Arc<dyn DataChannel>>>>,
    rtt_ms: Arc<AtomicU64>,
}

impl WebRtcConnection {
    pub fn rtt_ms(&self) -> f64 {
        f64::from_bits(self.rtt_ms.load(Ordering::Relaxed))
    }

    pub async fn connect_viewer(config: WebRtcConfig) -> Result<Self> {
        connect(config, "viewer").await
    }

    pub async fn connect_host(config: WebRtcConfig) -> Result<Self> {
        connect(config, "host").await
    }

    pub async fn send_video(&self, payload: &[u8]) -> Result<()> {
        let channel = self
            .video_tx
            .as_ref()
            .ok_or_else(|| LuminaError::Transport("webrtc video channel not ready".into()))?;
        // An encoded frame can exceed the SCTP max message size (large
        // keyframes); unlike control messages that is not a protocol error —
        // split it into chunks the viewer reassembles before decoding. Frames
        // that fit one message are sent verbatim, so the common path pays no
        // extra copy.
        if crate::video_fragment::needs_fragmentation(payload.len()) {
            for chunk in crate::video_fragment::fragment_frame(payload) {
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
        self.video_rx.lock().take().ok_or_else(|| {
            LuminaError::Transport("webrtc video channel already has an active pump".into())
        })
    }

    pub async fn recv_control(&self) -> Result<Vec<u8>> {
        let mut guard = self.control_rx.lock().await;
        guard
            .recv()
            .await
            .ok_or_else(|| LuminaError::Transport("webrtc control channel closed".into()))
    }

    pub async fn send_control(&self, payload: &[u8]) -> Result<()> {
        if payload.len() > MAX_SCTP_MESSAGE_SIZE {
            return Err(LuminaError::Transport(format!(
                "webrtc control message of {} bytes exceeds the {} byte SCTP max",
                payload.len(),
                MAX_SCTP_MESSAGE_SIZE
            )));
        }
        let guard = self.control_tx.lock().await;
        let channel = guard
            .as_ref()
            .ok_or_else(|| LuminaError::Transport("webrtc control channel not ready".into()))?;
        channel
            .send(BytesMut::from(payload))
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        Ok(())
    }
}

/// Peer-connection event fan-out installed at build time: local ICE
/// candidates are posted to the signaling relay, remote-created data channels
/// are handed to the viewer's connect flow, and connection-state changes are
/// published on a watch channel for the wait/RTT loops.
struct ConnectionEvents {
    client: Client,
    config: WebRtcConfig,
    /// Viewer only: the host creates its own channels, so `None` there.
    incoming_tx: Option<mpsc::Sender<Arc<dyn DataChannel>>>,
    state_tx: watch::Sender<RTCPeerConnectionState>,
}

#[async_trait]
impl PeerConnectionEventHandler for ConnectionEvents {
    async fn on_ice_candidate(&self, event: RTCPeerConnectionIceEvent) {
        let Ok(init) = event.candidate.to_json() else {
            return;
        };
        let _ = post_signal(
            &self.client,
            &self.config,
            SignalEnvelope {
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
        let _ = self.state_tx.send(state);
    }
}

async fn connect(config: WebRtcConfig, role: &str) -> Result<WebRtcConnection> {
    require_https_signaling(&config)?;
    let client = Client::new();
    let (video_tx, video_rx) = mpsc::channel(8);
    let (control_in_tx, control_rx) = mpsc::channel(32);
    let control_out = Arc::new(Mutex::new(None::<Arc<dyn DataChannel>>));
    let mut host_video_out = None::<Arc<dyn DataChannel>>;
    let (state_tx, state_rx) = watch::channel(RTCPeerConnectionState::Unspecified);
    let (incoming_tx, incoming_rx) = mpsc::channel::<Arc<dyn DataChannel>>(8);

    if role != "host" {
        spawn_incoming_channels(
            incoming_rx,
            video_tx.clone(),
            control_in_tx.clone(),
            Arc::clone(&control_out),
        );
    }
    let events = Arc::new(ConnectionEvents {
        client: client.clone(),
        config: config.clone(),
        incoming_tx: (role != "host").then_some(incoming_tx),
        state_tx,
    });
    let peer =
        build_peer_connection(&parse_ice_servers(config.stun_url.as_deref()), events).await?;

    if role == "host" {
        let video = peer
            .create_data_channel(VIDEO_LABEL, None)
            .await
            .map_err(transport_err)?;
        let control = peer
            .create_data_channel(CONTROL_LABEL, None)
            .await
            .map_err(transport_err)?;
        host_video_out = Some(Arc::clone(&video));
        {
            let mut guard = control_out.lock().await;
            *guard = Some(Arc::clone(&control));
        }
        spawn_channel_pump(video, VIDEO_LABEL, video_tx.clone(), control_in_tx.clone());
        spawn_channel_pump(
            control,
            CONTROL_LABEL,
            video_tx.clone(),
            control_in_tx.clone(),
        );
    }

    if role == "viewer" {
        let offer = peer.create_offer(None).await.map_err(transport_err)?;
        peer.set_local_description(offer.clone())
            .await
            .map_err(transport_err)?;
        post_signal(
            &client,
            &config,
            SignalEnvelope {
                session_id: config.session_id.clone(),
                role: "offer".into(),
                token: signal_token(&config),
                sdp: Some(offer.sdp),
                candidate: None,
                sdp_mid: None,
                sdp_mline_index: None,
            },
        )
        .await?;

        let answer =
            wait_for_sdp(&client, &config, "answer", RTCSessionDescription::answer).await?;
        peer.set_remote_description(answer)
            .await
            .map_err(transport_err)?;
    } else {
        let offer = wait_for_sdp(&client, &config, "offer", RTCSessionDescription::offer).await?;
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
                session_id: config.session_id.clone(),
                role: "answer".into(),
                token: signal_token(&config),
                sdp: Some(answer.sdp),
                candidate: None,
                sdp_mid: None,
                sdp_mline_index: None,
            },
        )
        .await?;
    }

    collect_remote_ice(&client, &config, &peer, &state_rx).await?;
    wait_until_connected(&state_rx).await?;

    let rtt_ms = Arc::new(AtomicU64::new(0));
    spawn_rtt_sampler(Arc::clone(&peer), state_rx.clone(), Arc::clone(&rtt_ms));

    Ok(WebRtcConnection {
        _peer: peer,
        video_rx: parking_lot::Mutex::new(Some(video_rx)),
        video_tx: host_video_out,
        control_rx: Mutex::new(control_rx),
        control_tx: control_out,
        rtt_ms,
    })
}

fn spawn_rtt_sampler(
    peer: Arc<dyn PeerConnection>,
    state_rx: watch::Receiver<RTCPeerConnectionState>,
    rtt_ms: Arc<AtomicU64>,
) {
    tokio::spawn(async move {
        loop {
            tokio::time::sleep(Duration::from_secs(2)).await;
            if *state_rx.borrow() != RTCPeerConnectionState::Connected {
                continue;
            }
            let report = peer.get_stats(Instant::now(), StatsSelector::None).await;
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
    });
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
            .with_configuration(config)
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
) {
    tokio::spawn(async move {
        while let Some(event) = channel.poll().await {
            if let DataChannelEvent::OnMessage(message) = event {
                let bytes = message.data.to_vec();
                if label == VIDEO_LABEL {
                    let _ = video_tx.send(bytes).await;
                } else if label == CONTROL_LABEL {
                    let _ = control_tx.send(bytes).await;
                }
            }
        }
    });
}

/// Register and pump data channels created by the remote (viewer) peer as
/// they arrive, mirroring the old `on_data_channel` callback registration.
fn spawn_incoming_channels(
    mut incoming_rx: mpsc::Receiver<Arc<dyn DataChannel>>,
    video_tx: mpsc::Sender<Vec<u8>>,
    control_tx: mpsc::Sender<Vec<u8>>,
    control_out: Arc<Mutex<Option<Arc<dyn DataChannel>>>>,
) {
    tokio::spawn(async move {
        while let Some(channel) = incoming_rx.recv().await {
            let Ok(label) = channel.label().await else {
                continue;
            };
            if label == CONTROL_LABEL {
                let mut guard = control_out.lock().await;
                *guard = Some(Arc::clone(&channel));
            }
            let static_label: &'static str = if label == VIDEO_LABEL {
                VIDEO_LABEL
            } else {
                CONTROL_LABEL
            };
            spawn_channel_pump(channel, static_label, video_tx.clone(), control_tx.clone());
        }
    });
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
    let mut request = client.get(&endpoint);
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
            if let Some(sdp) = envelope.sdp {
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
        if let Some(body) = poll_signal(client, config, "ice").await? {
            if let Some(candidates) = body.get("candidates").and_then(|v| v.as_array()) {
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
    let url = config.signaling_url.to_ascii_lowercase();
    if url.starts_with("https://") {
        return Ok(());
    }
    // Local demo / docker-compose path: tokens stay on loopback only.
    if url.starts_with("http://127.0.0.1")
        || url.starts_with("http://localhost")
        || url.starts_with("http://[::1]")
    {
        return Ok(());
    }
    Err(LuminaError::Transport(format!(
        "insecure WebRTC signaling URL: must be https:// (got {})",
        config.signaling_url
    )))
}
