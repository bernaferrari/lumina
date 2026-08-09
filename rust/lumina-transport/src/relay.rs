use lumina_core::error::{LuminaError, Result};
use reqwest::Client;
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone)]
pub struct RelayConfig {
    pub url: String,
    /// Device id once registered (9-digit). May be empty before first register.
    pub host_id: String,
    /// Owner bearer token from registration (heartbeat / re-register).
    pub token: Option<String>,
    /// Device password for connect (viewer) and optional host E2EE.
    pub password: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RelaySessionResponse {
    pub session_id: String,
    pub token: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RelayRegisterResponse {
    pub device_id: String,
    pub token: String,
    pub password: String,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct DevicesRegisterRequest<'a> {
    name: &'a str,
    platform: &'a str,
    #[serde(skip_serializing_if = "Option::is_none")]
    device_id: Option<&'a str>,
    #[serde(skip_serializing_if = "Option::is_none")]
    token: Option<&'a str>,
    #[serde(skip_serializing_if = "Option::is_none")]
    host_cert_b64: Option<&'a str>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct DevicesConnectRequest<'a> {
    device_id: &'a str,
    password: &'a str,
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

    /// Open a viewer session via `POST /v1/devices/connect` (password required).
    pub async fn connect(&self) -> Result<RelaySessionResponse> {
        let password = self
            .config
            .password
            .as_deref()
            .filter(|p| !p.is_empty())
            .ok_or_else(|| {
                LuminaError::Transport(
                    "relay connect requires a device password (set RelayConfig.password)".into(),
                )
            })?;
        tracing::info!(
            "connecting via relay {} for host {}",
            self.config.url,
            self.config.host_id
        );
        let endpoint = format!(
            "{}/v1/devices/connect",
            self.config.url.trim_end_matches('/')
        );
        let response = self
            .client
            .post(endpoint)
            .json(&DevicesConnectRequest {
                device_id: &self.config.host_id,
                password,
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

    /// Register (or re-register) this host via `POST /v1/devices/register`.
    ///
    /// Returns device id, owner token, and one-time password. Does **not** use
    /// the legacy unauthenticated `/v1/hosts/register` path.
    pub async fn register_host(&self, public_key: &str) -> Result<RelayRegisterResponse> {
        let _ = public_key; // reserved for future hostCert/publicKey plumbing
        tracing::info!("registering host {} with relay", self.config.host_id);
        let endpoint = format!(
            "{}/v1/devices/register",
            self.config.url.trim_end_matches('/')
        );
        let name = if self.config.host_id.is_empty() {
            "lumina-host"
        } else {
            self.config.host_id.as_str()
        };
        let response = self
            .client
            .post(endpoint)
            .json(&DevicesRegisterRequest {
                name,
                platform: std::env::consts::OS,
                device_id: if self.config.token.is_some() && !self.config.host_id.is_empty() {
                    Some(self.config.host_id.as_str())
                } else {
                    None
                },
                token: self.config.token.as_deref(),
                host_cert_b64: None,
            })
            .send()
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        if !response.status().is_success() {
            return Err(LuminaError::Transport(format!(
                "relay host registration failed with status {}",
                response.status()
            )));
        }
        response
            .json::<RelayRegisterResponse>()
            .await
            .map_err(|error| LuminaError::Transport(error.to_string()))
    }
}
