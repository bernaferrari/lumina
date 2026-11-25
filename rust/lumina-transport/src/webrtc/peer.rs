//! Peer connection setup, data-channel pumps, RTT sampling, and task lifetime guards.

use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::time::{Duration, Instant};

use async_trait::async_trait;
use lumina_core::error::{LuminaError, Result};
use reqwest::Client;
use tokio::sync::{mpsc, watch};
use webrtc::data_channel::{DataChannel, DataChannelEvent, RTCDataChannelState};
use webrtc::peer_connection::{
    MediaEngine, PeerConnection, PeerConnectionBuilder, PeerConnectionEventHandler,
    RTCConfigurationBuilder, RTCIceServer, RTCPeerConnectionIceEvent, RTCPeerConnectionState,
    Registry, SettingEngineBuilder, StatsSelector, register_default_interceptors,
};

use super::config::{IceServer, WebRtcConfig, default_ice_servers, signal_token, transport_err};
use super::signaling::{RelayRoom, SignalEnvelope, post_signal};
use super::{CONTROL_LABEL, DATA_CHANNEL_SEND_BUFFER_BYTES, SharedChannel, VIDEO_LABEL};

/// Peer-connection event fan-out installed at build time: local ICE
/// candidates are posted to the signaling relay, remote-created data channels
/// are handed to the viewer's connect flow, and connection-state changes are
/// published on a watch channel for the wait/RTT loops.
pub(super) struct ConnectionEvents {
    pub(super) client: Client,
    pub(super) config: WebRtcConfig,
    /// Answerer only: the viewer creates the negotiated data channels.
    pub(super) incoming_tx: Option<mpsc::Sender<Arc<dyn DataChannel>>>,
    pub(super) state_tx: watch::Sender<RTCPeerConnectionState>,
    pub(super) tasks: Arc<ChannelTasks>,
    pub(super) host: bool,
    pub(super) restart_in_use: AtomicBool,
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

#[derive(Default)]
pub(super) struct ChannelTasks(parking_lot::Mutex<(bool, Vec<tokio::task::AbortHandle>)>);

impl ChannelTasks {
    pub(super) fn is_cancelled(&self) -> bool {
        self.0.lock().0
    }

    pub(super) fn track(&self, task: tokio::task::JoinHandle<()>) {
        let mut state = self.0.lock();
        if state.0 {
            task.abort();
        } else {
            state.1.push(task.abort_handle());
        }
    }

    pub(super) fn cancel(&self) {
        let mut state = self.0.lock();
        state.0 = true;
        for task in state.1.drain(..) {
            task.abort();
        }
    }
}

pub(super) struct PeerLifetime {
    peer: Arc<dyn PeerConnection>,
    runtime: tokio::runtime::Handle,
    pub(super) tasks: Arc<ChannelTasks>,
    pub(super) room: Option<RelayRoom>,
}

impl PeerLifetime {
    pub(super) fn new(peer: Arc<dyn PeerConnection>, tasks: Arc<ChannelTasks>) -> Self {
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
pub(super) struct RttSamplerTask(pub(super) tokio::task::JoinHandle<()>);

impl Drop for RttSamplerTask {
    fn drop(&mut self) {
        self.0.abort();
    }
}

pub(super) fn spawn_rtt_sampler(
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

pub(super) async fn build_peer_connection(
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
pub(super) fn spawn_channel_pump(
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
pub(super) fn spawn_incoming_channels(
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
pub(super) async fn wait_until_channels_open(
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

pub(super) async fn wait_until_connected(
    state_rx: &watch::Receiver<RTCPeerConnectionState>,
) -> Result<()> {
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
