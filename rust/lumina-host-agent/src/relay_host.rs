use std::sync::atomic::AtomicUsize;
use std::sync::Arc;
use std::time::Duration;

use lumina_core::protocol::VideoPacket;
use lumina_crypto::{encrypt_video_payload, Encryptor};
use lumina_encode::video::EncodedVideoFrame;
use lumina_encode::EncodedAudioFrame;
use lumina_transport::webrtc::{WebRtcConfig, WebRtcConnection};
use serde::Deserialize;
use serde_json::Value;
use tokio::sync::broadcast;
use tracing::{info, warn};

use crate::stream_runtime::StreamRuntimeConfig;
use crate::webrtc_control;

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PendingSession {
    session_id: String,
    session_token: String,
    relay_endpoint: String,
    #[serde(default)]
    ice_servers: Vec<Value>,
    #[serde(default)]
    agreed_transport: String,
}

fn ice_servers_json(servers: &[Value]) -> Option<String> {
    if servers.is_empty() {
        return None;
    }
    serde_json::to_string(servers).ok()
}

#[allow(clippy::too_many_arguments)]
pub fn spawn_relay_poll(
    relay_url: String,
    device_id: String,
    device_token: String,
    e2ee_credential: Vec<u8>,
    mut packet_rx: broadcast::Receiver<EncodedVideoFrame>,
    audio_rx: broadcast::Receiver<EncodedAudioFrame>,
    stream_config: Arc<StreamRuntimeConfig>,
    display_index: Arc<AtomicUsize>,
) {
    tokio::spawn(async move {
        let client = reqwest::Client::new();
        let mut active_session: Option<String> = None;
        let mut webrtc: Option<Arc<WebRtcConnection>> = None;
        let mut control_task: Option<tokio::task::JoinHandle<()>> = None;
        let mut encryptor = Encryptor::new(&lumina_crypto::password_video_key(&e2ee_credential));

        loop {
            if webrtc.is_none() {
                let url = format!(
                    "{}/v1/devices/pending?deviceId={device_id}&token={device_token}",
                    relay_url.trim_end_matches('/')
                );
                match client.get(&url).send().await {
                    Ok(response) if response.status().is_success() => {
                        if let Ok(pending) = response.json::<PendingSession>().await {
                            let transport = pending.agreed_transport.to_uppercase();
                            if transport == "MOQ" || transport == "QUIC" {
                                if active_session.as_deref() != Some(pending.session_id.as_str()) {
                                    info!(
                                        "relay session {} agreedTransport={} — host serves QUIC/MOQ on --bind; viewer needs direct reachability",
                                        pending.session_id, transport
                                    );
                                    active_session = Some(pending.session_id);
                                }
                                tokio::time::sleep(Duration::from_secs(2)).await;
                                continue;
                            }
                            if active_session.as_deref() != Some(pending.session_id.as_str()) {
                                let stun_url = ice_servers_json(&pending.ice_servers);
                                match WebRtcConnection::connect_host(WebRtcConfig {
                                    signaling_url: pending.relay_endpoint.clone(),
                                    session_id: pending.session_id.clone(),
                                    session_token: Some(pending.session_token),
                                    stun_url,
                                })
                                .await
                                {
                                    Ok(connection) => {
                                        info!(
                                            "relay WebRTC host connected for session {}",
                                            pending.session_id
                                        );
                                        active_session = Some(pending.session_id);
                                        let connection = Arc::new(connection);
                                        if let Some(task) = control_task.take() {
                                            task.abort();
                                        }
                                        let control_connection = connection.clone();
                                        let control_display = display_index.clone();
                                        let control_stream = stream_config.clone();
                                        let control_audio = audio_rx.resubscribe();
                                        control_task = Some(tokio::spawn(async move {
                                            webrtc_control::run_webrtc_control_loop(
                                                control_connection,
                                                control_display,
                                                control_stream,
                                                control_audio,
                                            )
                                            .await;
                                        }));
                                        webrtc = Some(connection);
                                    }
                                    Err(error) => {
                                        warn!("relay WebRTC host connect failed: {error}");
                                    }
                                }
                            }
                        }
                    }
                    Ok(_) => {}
                    Err(error) => warn!("relay pending poll failed: {error}"),
                }
            }

            if let Some(connection) = webrtc.as_ref() {
                match packet_rx.recv().await {
                    Ok(mut encoded) => {
                        encoded = lumina_transport::latest::coalesce_latest_broadcast(
                            &mut packet_rx,
                            encoded,
                        );
                        let mut payload = encoded.data;
                        match encrypt_video_payload(&mut encryptor, &payload) {
                            Ok(ciphertext) => payload = ciphertext,
                            Err(error) => {
                                warn!("relay video encrypt failed: {error}");
                                continue;
                            }
                        }
                        let packet = VideoPacket {
                            width: encoded.width,
                            height: encoded.height,
                            timestamp_us: encoded.timestamp_us,
                            keyframe: encoded.is_keyframe,
                            encrypted: true,
                            payload,
                        };
                        let bytes = packet.encode();
                        if connection.send_video(&bytes).await.is_err() {
                            if let Some(task) = control_task.take() {
                                task.abort();
                            }
                            webrtc = None;
                            active_session = None;
                        }
                    }
                    Err(broadcast::error::RecvError::Lagged(_)) => {}
                    Err(broadcast::error::RecvError::Closed) => break,
                }
            } else {
                tokio::time::sleep(Duration::from_secs(2)).await;
            }
        }
    });
}