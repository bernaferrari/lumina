use lumina_core::error::{LuminaError, Result};
use reqwest::Client;
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone)]
pub struct RelayConfig {
    pub url: String,
    pub host_id: String,
    pub token: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RelaySessionResponse {
    pub session_id: String,
    pub token: String,
}

#[derive(Serialize)]
struct RelayConnectRequest<'a> {
    host_id: &'a str,
    #[serde(skip_serializing_if = "Option::is_none")]
    client_public_key: Option<&'a str>,
}

pub struct RelayConnector {
    config: RelayConfig,
    client: Client,
}

impl RelayConnector {
    pub fn new(config: RelayConfig) -> Self {
        Self {
            config,
            client: Client::new(),
        }
    }

    pub async fn connect(&self) -> Result<RelaySessionResponse> {
        tracing::info!(
            "connecting via relay {} for host {}",
            self.config.url,
            self.config.host_id
        );
        let endpoint = format!("{}/v1/sessions", self.config.url.trim_end_matches('/'));
        let response = self
            .client
            .post(endpoint)
            .json(&RelayConnectRequest {
                host_id: &self.config.host_id,
                client_public_key: None,
            })
            .send()
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        if !response.status().is_success() {
            return Err(LuminaError::Transport(format!(
                "relay connect failed with status {}",
                response.status()
            )));
        }
        response
            .json::<RelaySessionResponse>()
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))
    }

    pub async fn register_host(&self, public_key: &str) -> Result<String> {
        tracing::info!("registering host {} with relay", self.config.host_id);
        let endpoint = format!("{}/v1/hosts/register", self.config.url.trim_end_matches('/'));
        let response = self
            .client
            .post(endpoint)
            .json(&serde_json::json!({
                "hostId": self.config.host_id,
                "publicKey": public_key,
            }))
            .send()
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        if !response.status().is_success() {
            return Err(LuminaError::Transport(format!(
                "relay host registration failed with status {}",
                response.status()
            )));
        }
        let body: RelaySessionResponse = response
            .json()
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        Ok(body.token)
    }
}