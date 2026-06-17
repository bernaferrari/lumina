use std::collections::HashMap;
use std::sync::{Arc, RwLock};

use crate::capabilities::{CapabilitySet, NegotiatedCapabilities, negotiate};
use crate::error::{LuminaError, Result};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SessionState {
    Disconnected,
    Connecting,
    Negotiating,
    Connected,
    Reconnecting,
    Error,
}

#[derive(Debug, Clone)]
pub struct SessionConfig {
    pub session_id: String,
    pub relay_endpoint: Option<String>,
    pub host_capabilities: CapabilitySet,
    pub client_capabilities: CapabilitySet,
}

#[derive(Debug, Clone)]
pub struct SessionHandle {
    pub session_id: String,
    pub state: SessionState,
    pub negotiated: NegotiatedCapabilities,
    pub relay_endpoint: Option<String>,
}

pub struct SessionManager {
    sessions: Arc<RwLock<HashMap<String, SessionHandle>>>,
}

impl Default for SessionManager {
    fn default() -> Self {
        Self::new()
    }
}

impl SessionManager {
    pub fn new() -> Self {
        Self {
            sessions: Arc::new(RwLock::new(HashMap::new())),
        }
    }

    pub fn create(&self, config: SessionConfig) -> Result<SessionHandle> {
        let agreed = negotiate(&config.host_capabilities, &config.client_capabilities);
        let handle = SessionHandle {
            session_id: config.session_id.clone(),
            state: SessionState::Negotiating,
            negotiated: NegotiatedCapabilities {
                agreed,
                host: config.host_capabilities,
                client: config.client_capabilities,
            },
            relay_endpoint: config.relay_endpoint,
        };
        self.sessions
            .write()
            .map_err(|e| LuminaError::Other(e.to_string()))?
            .insert(config.session_id.clone(), handle.clone());
        Ok(handle)
    }

    pub fn get(&self, session_id: &str) -> Result<SessionHandle> {
        self.sessions
            .read()
            .map_err(|e| LuminaError::Other(e.to_string()))?
            .get(session_id)
            .cloned()
            .ok_or_else(|| LuminaError::SessionNotFound(session_id.to_string()))
    }

    pub fn set_state(&self, session_id: &str, state: SessionState) -> Result<()> {
        let mut sessions = self
            .sessions
            .write()
            .map_err(|e| LuminaError::Other(e.to_string()))?;
        let handle = sessions
            .get_mut(session_id)
            .ok_or_else(|| LuminaError::SessionNotFound(session_id.to_string()))?;
        handle.state = state;
        Ok(())
    }

    pub fn remove(&self, session_id: &str) -> Result<()> {
        self.sessions
            .write()
            .map_err(|e| LuminaError::Other(e.to_string()))?
            .remove(session_id);
        Ok(())
    }
}