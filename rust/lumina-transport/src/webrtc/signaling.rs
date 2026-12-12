//! Relay HTTP signaling client, room lifecycle, and remote ICE polling.

use std::collections::HashSet;
use std::sync::Arc;
use std::time::Duration;

use lumina_core::error::{LuminaError, Result};
use reqwest::Client;
use serde::{Deserialize, Serialize};
use tokio::sync::watch;
use webrtc::peer_connection::{
    PeerConnection, RTCConfigurationBuilder, RTCIceCandidateInit, RTCIceServer,
    RTCPeerConnectionState, RTCSessionDescription,
};

use super::config::{WebRtcConfig, parse_ice_servers, signal_token, transport_err};
use super::peer::ConnectionEvents;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct SignalEnvelope {
    #[serde(default, skip_serializing_if = "is_initial_generation")]
    pub(super) generation: u32,
    #[serde(default)]
    pub(super) restart_supported: bool,
    pub(super) session_id: String,
    pub(super) role: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub(super) token: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub(super) sdp: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub(super) candidate: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub(super) sdp_mid: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub(super) sdp_mline_index: Option<u16>,
}

fn is_initial_generation(generation: &u32) -> bool {
    *generation == 0
}

#[derive(Clone)]
pub(super) struct RelayRoom {
    pub(super) client: Client,
    pub(super) base: String,
    pub(super) id: String,
    pub(super) token: String,
}

impl RelayRoom {
    pub(super) async fn keep_alive(self, state: watch::Receiver<RTCPeerConnectionState>) {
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

    pub(super) async fn close(self) {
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

pub(super) async fn refresh_host_ice(
    peer: &Arc<dyn PeerConnection>,
    events: &ConnectionEvents,
) -> Result<()> {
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
    if let Some(servers) = value.get("iceServers").filter(|servers| servers.is_array()) {
        let config = peer.get_configuration().await;
        let servers: Vec<_> = parse_ice_servers(Some(&servers.to_string()))
            .into_iter()
            .map(|server| RTCIceServer {
                urls: server.urls,
                username: server.username.unwrap_or_default(),
                credential: server.credential.unwrap_or_default(),
            })
            .collect();
        // rtc 0.21 treats set_configuration([]) as "keep the previous servers".
        // Retire the old peer before it can gather again against a removed service.
        if servers.is_empty() && !config.ice_servers().is_empty() {
            return Err(LuminaError::NegotiationFailed(
                "ICE servers removed. Reconnect to use host-only discovery.".into(),
            ));
        }
        peer.set_configuration(
            RTCConfigurationBuilder::new()
                .with_ice_transport_policy(config.ice_transport_policy())
                .with_ice_servers(servers)
                .build(),
        )
        .await
        .map_err(|error| LuminaError::NegotiationFailed(error.to_string()))?;
    }
    Ok(())
}

pub(super) async fn post_signal(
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

fn signal_url(base: &str, session_id: &str, role: &str) -> Result<reqwest::Url> {
    let mut url = reqwest::Url::parse(&format!("{}/v1/webrtc/signal", base.trim_end_matches('/')))
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    url.query_pairs_mut()
        .append_pair("sessionId", session_id)
        .append_pair("role", role);
    Ok(url)
}

pub(super) async fn poll_signal(
    client: &Client,
    config: &WebRtcConfig,
    role: &str,
) -> Result<Option<serde_json::Value>> {
    let endpoint = signal_url(&config.signaling_url, &config.session_id, role)?;
    let mut request = client.get(endpoint).timeout(Duration::from_secs(5));
    // Send the session token in an Authorization header, never the query string,
    // so it does not leak into proxy/relay access logs.
    if let Some(token) = signal_token(config) {
        request = request.header("Authorization", format!("Bearer {token}"));
    }
    let response = request
        .send()
        .await
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    if response.status() == reqwest::StatusCode::NO_CONTENT {
        return Ok(None);
    }
    if !response.status().is_success() {
        return Ok(None);
    }
    response
        .json()
        .await
        .map(Some)
        .map_err(|error| LuminaError::Transport(error.to_string()))
}

pub(super) async fn wait_for_sdp(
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

pub(super) async fn collect_remote_ice(
    client: &Client,
    config: &WebRtcConfig,
    peer: &Arc<dyn PeerConnection>,
    state_rx: &watch::Receiver<RTCPeerConnectionState>,
) -> Result<()> {
    let mut seen = HashSet::new();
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
                    let index = index.and_then(|value| u16::try_from(value).ok());
                    if !seen.insert((candidate.to_string(), mid.map(str::to_string), index)) {
                        continue;
                    }
                    let init = RTCIceCandidateInit {
                        candidate: candidate.to_string(),
                        sdp_mid: mid.map(str::to_string),
                        sdp_mline_index: index,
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

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    #[test]
    fn signal_url_escapes_session_and_role_query_parameters() {
        let url = signal_url(
            "http://localhost:8080/",
            "session&injected=evil#fragment with space",
            "ice&role=viewer",
        )
        .unwrap();
        let pairs: std::collections::HashMap<_, _> = url.query_pairs().into_owned().collect();
        assert_eq!(
            pairs.get("sessionId").map(String::as_str),
            Some("session&injected=evil#fragment with space")
        );
        assert_eq!(
            pairs.get("role").map(String::as_str),
            Some("ice&role=viewer")
        );
        assert!(!pairs.contains_key("injected"));
        assert!(url.fragment().is_none());
    }

    #[tokio::test]
    async fn poll_signal_treats_no_content_as_empty() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let server = tokio::spawn(async move {
            let (mut socket, _) = listener.accept().await.unwrap();
            let mut buffer = [0u8; 4096];
            let _ = socket.read(&mut buffer).await.unwrap();
            socket
                .write_all(b"HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n")
                .await
                .unwrap();
        });
        let config = WebRtcConfig {
            signaling_url: format!("http://{addr}"),
            session_id: "session".into(),
            session_token: None,
            stun_url: None,
        };
        let result = poll_signal(&Client::new(), &config, "ice").await;
        server.await.unwrap();
        assert_eq!(result.unwrap(), None);
    }
}
