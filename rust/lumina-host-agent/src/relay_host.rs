use std::sync::Arc;
use std::time::Duration;

use lumina_core::protocol::VideoPacket;
use lumina_crypto::{encrypt_video_payload, Encryptor};
use lumina_encode::video::EncodedVideoFrame;
use lumina_transport::webrtc::{WebRtcConfig, WebRtcConnection};
use serde::Deserialize;
use tokio::sync::broadcast;
use tracing::{info, warn};

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PendingSession {
    session_id: String,
    session_token: String,
    relay_endpoint: String,
}

pub fn spawn_relay_poll(
    relay_url: String,
    device_id: String,
    device_token: String,
    host_cert: Vec<u8>,
    mut packet_rx: broadcast::Receiver<EncodedVideoFrame>,
) {
    tokio::spawn(async move {
        let client = reqwest::Client::new();
        let mut active_session: Option<String> = None;
        let mut webrtc: Option<Arc<WebRtcConnection>> = None;
        let mut encryptor = Encryptor::new(&lumina_crypto::session_key_from_cert(&host_cert));

        loop {
            if webrtc.is_none() {
                let url = format!(
                    "{}/v1/devices/pending?deviceId={device_id}&token={device_token}",
                    relay_url.trim_end_matches('/')
                );
                match client.get(&url).send().await {
                    Ok(response) if response.status().is_success() => {
                        if let Ok(pending) = response.json::<PendingSession>().await {
                            if active_session.as_deref() != Some(pending.session_id.as_str()) {
                                match WebRtcConnection::connect_host(WebRtcConfig {
                                    signaling_url: pending.relay_endpoint.clone(),
                                    session_id: pending.session_id.clone(),
                                    session_token: Some(pending.session_token),
                                    stun_url: None,
                                })
                                .await
                                {
                                    Ok(connection) => {
                                        info!(
                                            "relay WebRTC host connected for session {}",
                                            pending.session_id
                                        );
                                        active_session = Some(pending.session_id);
                                        webrtc = Some(Arc::new(connection));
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