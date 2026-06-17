use std::sync::Arc;

use bytes::Bytes;
use lumina_core::error::{LuminaError, Result};
use reqwest::Client;
use serde::{Deserialize, Serialize};
use tokio::sync::{mpsc, Mutex};
use webrtc::api::interceptor_registry::register_default_interceptors;
use webrtc::api::media_engine::MediaEngine;
use webrtc::api::APIBuilder;
use webrtc::data_channel::data_channel_message::DataChannelMessage;
use webrtc::data_channel::RTCDataChannel;
use webrtc::ice_transport::ice_server::RTCIceServer;
use webrtc::interceptor::registry::Registry;
use webrtc::peer_connection::configuration::RTCConfiguration;
use webrtc::peer_connection::peer_connection_state::RTCPeerConnectionState;
use webrtc::peer_connection::sdp::session_description::RTCSessionDescription;
use webrtc::peer_connection::RTCPeerConnection;

const VIDEO_LABEL: &str = "lumina-video";
const CONTROL_LABEL: &str = "lumina-control";

#[derive(Debug, Clone)]
pub struct WebRtcConfig {
    pub signaling_url: String,
    pub session_id: String,
    pub stun_url: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct SignalEnvelope {
    session_id: String,
    role: String,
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
    _peer: Arc<RTCPeerConnection>,
    video_rx: Mutex<mpsc::Receiver<Vec<u8>>>,
    control_rx: Mutex<mpsc::Receiver<Vec<u8>>>,
    control_tx: Arc<Mutex<Option<Arc<RTCDataChannel>>>>,
}

impl WebRtcConnection {
    pub async fn connect_viewer(config: WebRtcConfig) -> Result<Self> {
        connect(config, "viewer").await
    }

    pub async fn connect_host(config: WebRtcConfig) -> Result<Self> {
        connect(config, "host").await
    }

    pub async fn recv_video(&self) -> Result<Vec<u8>> {
        let mut guard = self.video_rx.lock().await;
        guard
            .recv()
            .await
            .ok_or_else(|| LuminaError::Transport("webrtc video channel closed".into()))
    }

    pub async fn recv_control(&self) -> Result<Vec<u8>> {
        let mut guard = self.control_rx.lock().await;
        guard
            .recv()
            .await
            .ok_or_else(|| LuminaError::Transport("webrtc control channel closed".into()))
    }

    pub async fn send_control(&self, payload: &[u8]) -> Result<()> {
        let guard = self.control_tx.lock().await;
        let channel = guard
            .as_ref()
            .ok_or_else(|| LuminaError::Transport("webrtc control channel not ready".into()))?;
        channel
            .send(&Bytes::copy_from_slice(payload))
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        Ok(())
    }
}

async fn connect(config: WebRtcConfig, role: &str) -> Result<WebRtcConnection> {
    let client = Client::new();
    let peer = build_peer_connection(config.stun_url.as_deref()).await?;

    let (video_tx, video_rx) = mpsc::channel(8);
    let (control_in_tx, control_rx) = mpsc::channel(32);
    let control_out = Arc::new(Mutex::new(None::<Arc<RTCDataChannel>>));

    if role == "host" {
        let video = peer
            .create_data_channel(VIDEO_LABEL, None)
            .await
            .map_err(transport_err)?;
        let control = peer
            .create_data_channel(CONTROL_LABEL, None)
            .await
            .map_err(transport_err)?;
        wire_channel(&video, VIDEO_LABEL, video_tx.clone(), control_in_tx.clone());
        wire_channel(
            &control,
            CONTROL_LABEL,
            video_tx.clone(),
            control_in_tx.clone(),
        );
        {
            let mut guard = control_out.lock().await;
            *guard = Some(Arc::clone(&control));
        }
    } else {
        wire_incoming_channels(&peer, video_tx, control_in_tx.clone(), Arc::clone(&control_out));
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
                sdp: Some(offer.sdp),
                candidate: None,
                sdp_mid: None,
                sdp_mline_index: None,
            },
        )
        .await?;

        let answer = wait_for_answer(&client, &config).await?;
        peer.set_remote_description(answer).await.map_err(transport_err)?;
    } else {
        let offer = wait_for_offer(&client, &config).await?;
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
                sdp: Some(answer.sdp),
                candidate: None,
                sdp_mid: None,
                sdp_mline_index: None,
            },
        )
        .await?;
    }

    collect_remote_ice(&client, &config, &peer).await?;
    wait_until_connected(&peer).await?;

    Ok(WebRtcConnection {
        _peer: peer,
        video_rx: Mutex::new(video_rx),
        control_rx: Mutex::new(control_rx),
        control_tx: control_out,
    })
}

async fn build_peer_connection(stun_url: Option<&str>) -> Result<Arc<RTCPeerConnection>> {
    let mut media_engine = MediaEngine::default();
    media_engine.register_default_codecs().map_err(transport_err)?;
    let mut registry = Registry::new();
    registry = register_default_interceptors(registry, &mut media_engine).map_err(transport_err)?;
    let api = APIBuilder::new()
        .with_media_engine(media_engine)
        .with_interceptor_registry(registry)
        .build();
    let ice_servers = stun_url.map(|url| vec![RTCIceServer {
        urls: vec![url.to_string()],
        ..Default::default()
    }]);
    let config = RTCConfiguration {
        ice_servers: ice_servers.unwrap_or_else(|| {
            vec![RTCIceServer {
                urls: vec!["stun:stun.l.google.com:19302".to_string()],
                ..Default::default()
            }]
        }),
        ..Default::default()
    };
    api.new_peer_connection(config)
        .await
        .map_err(transport_err)
        .map(Arc::new)
}

fn wire_channel(
    channel: &Arc<RTCDataChannel>,
    label: &'static str,
    video_tx: mpsc::Sender<Vec<u8>>,
    control_tx: mpsc::Sender<Vec<u8>>,
) {
    channel.on_message(Box::new(move |msg: DataChannelMessage| {
        let bytes = msg.data.to_vec();
        let video_tx = video_tx.clone();
        let control_tx = control_tx.clone();
        Box::pin(async move {
            if label == VIDEO_LABEL {
                let _ = video_tx.send(bytes).await;
            } else if label == CONTROL_LABEL {
                let _ = control_tx.send(bytes).await;
            }
        })
    }));
}

fn wire_incoming_channels(
    peer: &Arc<RTCPeerConnection>,
    video_tx: mpsc::Sender<Vec<u8>>,
    control_tx: mpsc::Sender<Vec<u8>>,
    control_out: Arc<Mutex<Option<Arc<RTCDataChannel>>>>,
) {
    peer.on_data_channel(Box::new(move |channel: Arc<RTCDataChannel>| {
        let label = channel.label().to_string();
        let video_tx = video_tx.clone();
        let control_tx = control_tx.clone();
        let control_out = Arc::clone(&control_out);
        Box::pin(async move {
            if label == CONTROL_LABEL {
                let mut guard = control_out.lock().await;
                *guard = Some(Arc::clone(&channel));
            }
            let static_label: &'static str = if label == VIDEO_LABEL {
                VIDEO_LABEL
            } else {
                CONTROL_LABEL
            };
            wire_channel(&channel, static_label, video_tx, control_tx);
        })
    }));
}

async fn wait_until_connected(peer: &Arc<RTCPeerConnection>) -> Result<()> {
    for _ in 0..200 {
        if peer.connection_state() == RTCPeerConnectionState::Connected {
            return Ok(());
        }
        tokio::time::sleep(std::time::Duration::from_millis(50)).await;
    }
    Err(LuminaError::Transport(
        "webrtc peer connection timed out".into(),
    ))
}

async fn post_signal(client: &Client, config: &WebRtcConfig, envelope: SignalEnvelope) -> Result<()> {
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

async fn wait_for_answer(client: &Client, config: &WebRtcConfig) -> Result<RTCSessionDescription> {
    for _ in 0..120 {
        let endpoint = format!(
            "{}/v1/webrtc/signal?sessionId={}&role=answer",
            config.signaling_url.trim_end_matches('/'),
            config.session_id
        );
        let response = client
            .get(endpoint)
            .send()
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        if response.status().is_success() {
            let body: SignalEnvelope = response
                .json()
                .await
                .map_err(|error| LuminaError::Transport(error.to_string()))?;
            if let Some(sdp) = body.sdp {
                return RTCSessionDescription::answer(sdp).map_err(transport_err);
            }
        }
        tokio::time::sleep(std::time::Duration::from_millis(100)).await;
    }
    Err(LuminaError::Transport("webrtc answer timed out".into()))
}

async fn wait_for_offer(client: &Client, config: &WebRtcConfig) -> Result<RTCSessionDescription> {
    for _ in 0..120 {
        let endpoint = format!(
            "{}/v1/webrtc/signal?sessionId={}&role=offer",
            config.signaling_url.trim_end_matches('/'),
            config.session_id
        );
        let response = client
            .get(endpoint)
            .send()
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        if response.status().is_success() {
            let body: SignalEnvelope = response
                .json()
                .await
                .map_err(|error| LuminaError::Transport(error.to_string()))?;
            if let Some(sdp) = body.sdp {
                return RTCSessionDescription::offer(sdp).map_err(transport_err);
            }
        }
        tokio::time::sleep(std::time::Duration::from_millis(100)).await;
    }
    Err(LuminaError::Transport("webrtc offer timed out".into()))
}

async fn collect_remote_ice(
    client: &Client,
    config: &WebRtcConfig,
    peer: &Arc<RTCPeerConnection>,
) -> Result<()> {
    for _ in 0..50 {
        let endpoint = format!(
            "{}/v1/webrtc/signal?sessionId={}&role=ice",
            config.signaling_url.trim_end_matches('/'),
            config.session_id
        );
        let response = client
            .get(endpoint)
            .send()
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        if response.status().is_success() {
            let body: serde_json::Value = response
                .json()
                .await
                .map_err(|error| LuminaError::Transport(error.to_string()))?;
            if let Some(candidates) = body.get("candidates").and_then(|v| v.as_array()) {
                for entry in candidates {
                    if let (Some(candidate), mid, index) = (
                        entry.get("candidate").and_then(|v| v.as_str()),
                        entry.get("sdpMid").and_then(|v| v.as_str()),
                        entry.get("sdpMLineIndex").and_then(|v| v.as_u64()),
                    ) {
                        let init = webrtc::ice_transport::ice_candidate::RTCIceCandidateInit {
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
        if peer.connection_state() == RTCPeerConnectionState::Connected {
            break;
        }
        tokio::time::sleep(std::time::Duration::from_millis(100)).await;
    }
    Ok(())
}

fn transport_err(error: webrtc::Error) -> LuminaError {
    LuminaError::Transport(error.to_string())
}