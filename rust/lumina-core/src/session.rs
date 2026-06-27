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
        let agreed = negotiate(&config.host_capabilities, &config.client_capabilities)?;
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

#[cfg(test)]
mod tests {
    use super::*;
    use crate::capabilities::TransportKind;

    fn config(id: &str) -> SessionConfig {
        SessionConfig {
            session_id: id.into(),
            relay_endpoint: None,
            host_capabilities: CapabilitySet::default(),
            client_capabilities: CapabilitySet::default(),
        }
    }

    #[test]
    fn create_get_set_state_remove_lifecycle() {
        let manager = SessionManager::new();

        let handle = manager.create(config("s1")).expect("create");
        assert_eq!(handle.state, SessionState::Negotiating);

        let fetched = manager.get("s1").expect("get");
        assert_eq!(fetched.session_id, "s1");
        assert_eq!(fetched.state, SessionState::Negotiating);

        for next in [
            SessionState::Connected,
            SessionState::Reconnecting,
            SessionState::Negotiating,
        ] {
            manager.set_state("s1", next).expect("set_state");
            assert_eq!(manager.get("s1").expect("get after set").state, next);
        }

        manager.remove("s1").expect("remove");
        assert!(manager.get("s1").is_err());
    }

    #[test]
    fn unknown_session_operations_return_not_found() {
        let manager = SessionManager::new();
        assert!(matches!(
            manager.get("missing").unwrap_err(),
            LuminaError::SessionNotFound(_)
        ));
        assert!(matches!(
            manager
                .set_state("missing", SessionState::Connected)
                .unwrap_err(),
            LuminaError::SessionNotFound(_)
        ));
        // remove on an unknown id is a no-op (still Ok).
        manager.remove("missing").expect("remove unknown is ok");
    }

    #[test]
    fn create_propagates_negotiation_failure() {
        let manager = SessionManager::new();
        let config = SessionConfig {
            session_id: "bad".into(),
            relay_endpoint: None,
            host_capabilities: CapabilitySet {
                transport: TransportKind::Quic,
                ..Default::default()
            },
            client_capabilities: CapabilitySet {
                transport: TransportKind::WebRtc,
                ..Default::default()
            },
        };
        let err = manager.create(config).unwrap_err();
        assert!(matches!(err, LuminaError::NegotiationFailed(_)), "{err:?}");
        // A failed negotiation must not leave a half-created session behind.
        assert!(manager.get("bad").is_err());
    }
}