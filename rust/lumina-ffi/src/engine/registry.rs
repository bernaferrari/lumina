//! Process-wide registry owning all native viewer session states.

use std::collections::HashMap;

use lumina_core::viewer_lifecycle::SessionLease;

use super::state::EngineState;
#[cfg(any(test, feature = "webrtc"))]
use crate::transport_registry::NativeTransportKind;
use crate::transport_registry::TransportLease;
#[cfg(feature = "software-decode")]
use crate::types::LuminaVideoFrame;

/// Owns all native viewer session instances.
///
/// The mutable resources live in this registry's per-session [`EngineState`]
/// values. Internal callers retain a [`SessionLease`] and target that state
/// directly without depending on whichever session is active on the facade.
#[derive(Default)]
pub(crate) struct EngineRegistry {
    next_generation: u64,
    active_generation: Option<u64>,
    sessions: HashMap<u64, EngineState>,
    empty_state: EngineState,
}

impl EngineRegistry {
    fn allocate_generation(&mut self) -> u64 {
        loop {
            self.next_generation = self.next_generation.wrapping_add(1);
            if self.next_generation != 0 && !self.sessions.contains_key(&self.next_generation) {
                return self.next_generation;
            }
        }
    }

    /// Create an independent session without changing the legacy active session.
    pub(crate) fn create_session(&mut self) -> SessionLease {
        let lease = SessionLease::new(self.allocate_generation());
        self.sessions
            .insert(lease.generation(), EngineState::for_session(lease.clone()));
        lease
    }

    pub(crate) fn activate_session(&mut self, session: &SessionLease) -> bool {
        let Some(state) = self.sessions.get(&session.generation()) else {
            return false;
        };
        if !state.owns_session(session) {
            return false;
        }
        self.active_generation = Some(session.generation());
        true
    }

    /// Close exactly the supplied session. A stale or foreign lease cannot
    /// remove a replacement that reused the same numeric generation.
    pub(crate) fn close_session(&mut self, session: &SessionLease) -> bool {
        let Some(state) = self.sessions.get(&session.generation()) else {
            return false;
        };
        if !state.owns_session(session) {
            return false;
        }
        let mut state = self
            .sessions
            .remove(&session.generation())
            .expect("session checked above");
        state.invalidate_session();
        if self.active_generation == Some(session.generation()) {
            self.active_generation = None;
        }
        true
    }

    /// Replace only the legacy active session. Other registry-owned sessions
    /// remain alive and retain their callbacks, credentials and requests.
    #[cfg(test)]
    pub(crate) fn replace_session(&mut self) -> SessionLease {
        if let Some(generation) = self.active_generation {
            if let Some(session) = self
                .sessions
                .get(&generation)
                .and_then(|state| state.current_session())
            {
                let _ = self.close_session(&session);
            } else {
                self.sessions.remove(&generation);
                self.active_generation = None;
            }
        }
        let lease = self.create_session();
        self.active_generation = Some(lease.generation());
        lease
    }

    /// Invalidate and remove the active session without disturbing any other
    /// registry-owned session.
    #[cfg(test)]
    pub(crate) fn invalidate_session(&mut self) {
        if let Some(generation) = self.active_generation {
            if let Some(session) = self
                .sessions
                .get(&generation)
                .and_then(|state| state.current_session())
            {
                let _ = self.close_session(&session);
            } else {
                self.sessions.remove(&generation);
                self.active_generation = None;
            }
        }
    }

    #[cfg(any(test, feature = "software-decode"))]
    pub(crate) fn current_session(&self) -> Option<SessionLease> {
        self.active_state().current_session()
    }

    #[cfg(any(test, feature = "software-decode"))]
    pub(crate) fn session_by_generation(&self, generation: u64) -> Option<SessionLease> {
        self.sessions
            .get(&generation)
            .and_then(EngineState::current_session)
    }

    #[cfg(test)]
    pub(crate) fn current_generation(&self) -> u64 {
        self.active_state()
            .current_session()
            .map(|session| session.generation())
            .unwrap_or(self.next_generation)
    }

    pub(crate) fn owns_session(&self, lease: &SessionLease) -> bool {
        self.sessions
            .get(&lease.generation())
            .is_some_and(|state| state.owns_session(lease))
    }

    pub(crate) fn with_session_mut<R>(
        &mut self,
        lease: &SessionLease,
        operation: impl FnOnce(&mut EngineState) -> R,
    ) -> Option<R> {
        let state = self.sessions.get_mut(&lease.generation())?;
        state.owns_session(lease).then(|| operation(state))
    }

    pub(crate) fn with_session<R>(
        &self,
        lease: &SessionLease,
        operation: impl FnOnce(&EngineState) -> R,
    ) -> Option<R> {
        let state = self.sessions.get(&lease.generation())?;
        state.owns_session(lease).then(|| operation(state))
    }

    /// Video workers sample their own live transport, independently of the
    /// compatibility facade's selected session. Retired leases have no fallback.
    pub(crate) fn viewer_latency_ms(&self, lease: &SessionLease) -> Option<f64> {
        self.with_session(lease, |state| {
            state
                .quic_connection
                .as_ref()
                .map(lumina_transport::quic::QuicConnection::rtt_ms)
                .unwrap_or(state.latency_ms)
        })
    }

    /// Resolve the live session lease whose configured session id matches.
    #[cfg(all(test, feature = "webrtc"))]
    pub(crate) fn session_by_id(&self, session_id: &str) -> Option<SessionLease> {
        self.sessions
            .values()
            .find(|state| state.session_id.as_deref() == Some(session_id))
            .and_then(|state| state.current_session())
    }

    pub(crate) fn session_is_current(&self, lease: &SessionLease, epoch: u64) -> bool {
        self.with_session(lease, |state| state.disconnect_epoch == epoch)
            .unwrap_or(false)
    }

    #[cfg(test)]
    pub(crate) fn arm_empty_connect(&mut self) -> u64 {
        self.empty_state.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Connecting;
        self.empty_state.disconnect_epoch
    }

    pub(crate) fn clear_connecting_for(&mut self, lease: &SessionLease, epoch: u64) {
        if self
            .with_session_mut(lease, |state| {
                if state.disconnect_epoch == epoch {
                    state.connection.cancel_connect();
                }
            })
            .is_some()
        {
            return;
        }
        if !lease.is_active() && self.empty_state.disconnect_epoch == epoch {
            self.empty_state.connection.cancel_connect();
        }
    }

    #[cfg(any(test, feature = "webrtc"))]
    pub(crate) fn install_transport(
        &mut self,
        session: &SessionLease,
        kind: NativeTransportKind,
    ) -> Option<TransportLease> {
        self.sessions
            .get_mut(&session.generation())
            .and_then(|state| state.install_transport(session, kind))
    }

    pub(crate) fn owns_transport(&self, lease: &TransportLease) -> bool {
        self.sessions
            .get(&lease.session().generation())
            .is_some_and(|state| state.owns_transport(lease))
    }

    #[cfg(feature = "webrtc")]
    pub(crate) fn close_transport(&mut self, lease: &TransportLease) {
        if let Some(state) = self.sessions.get_mut(&lease.session().generation()) {
            state.close_transport(lease);
        }
    }

    pub(crate) fn credential_for(&self, lease: &SessionLease) -> Option<Vec<u8>> {
        self.sessions
            .get(&lease.generation())
            .and_then(|state| state.credential_for(lease))
    }

    #[cfg(feature = "software-decode")]
    pub(crate) fn publish_frame(&mut self, lease: &SessionLease, frame: LuminaVideoFrame) -> bool {
        self.sessions
            .get_mut(&lease.generation())
            .is_some_and(|state| state.publish_frame(lease, frame))
    }

    fn active_state(&self) -> &EngineState {
        self.active_generation
            .and_then(|generation| self.sessions.get(&generation))
            .unwrap_or(&self.empty_state)
    }

    fn active_state_mut(&mut self) -> &mut EngineState {
        if let Some(generation) = self.active_generation
            && self.sessions.contains_key(&generation)
        {
            return self
                .sessions
                .get_mut(&generation)
                .expect("session presence checked above");
        }
        &mut self.empty_state
    }
}

impl std::ops::Deref for EngineRegistry {
    type Target = EngineState;

    fn deref(&self) -> &Self::Target {
        self.active_state()
    }
}

impl std::ops::DerefMut for EngineRegistry {
    fn deref_mut(&mut self) -> &mut Self::Target {
        self.active_state_mut()
    }
}
