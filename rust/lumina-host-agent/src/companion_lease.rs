//! Host-side ownership for semantic companion control.
//!
//! The registry is intentionally small: one authenticated viewer may own
//! mutation rights for a bounded period, while every other authenticated
//! viewer remains free to read snapshots and previews. The mutex protects the
//! complete check-and-update operation so two control loops cannot acquire or
//! renew the same lease concurrently.

use std::sync::OnceLock;

use lumina_core::companion::{
    CompanionLease, CompanionLeaseCommand, CompanionLeaseError, COMPANION_LEASE_MAX_TTL_MILLIS,
};
use parking_lot::Mutex;

const MAX_SESSION_ID_LENGTH: usize = 128;

#[derive(Debug, Default)]
struct LeaseState {
    active: Option<CompanionLease>,
    next_lease_id: u64,
    input_cleanups: Vec<crate::input_injection::InputCleanup>,
}

/// A process-local, bounded companion control lease registry.
#[derive(Debug, Default)]
pub(crate) struct CompanionLeaseRegistry {
    state: Mutex<LeaseState>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum AcquireOutcome {
    Acquired(CompanionLease),
    AlreadyOwned(CompanionLease),
}

impl CompanionLeaseRegistry {
    pub(crate) fn acquire(
        &self,
        session_id: &str,
        ttl_millis: u64,
        now_millis: u64,
    ) -> Result<AcquireOutcome, CompanionLeaseError> {
        validate_session_id(session_id)?;
        CompanionLeaseCommand::validate_ttl(ttl_millis)
            .map_err(|_| CompanionLeaseError::InvalidTtl)?;

        let mut state = self.state.lock();
        expire_locked(&mut state, now_millis);
        if let Some(active) = state.active.as_ref() {
            if active.owner_session_id == session_id {
                return Ok(AcquireOutcome::AlreadyOwned(active.clone()));
            }
            return Err(CompanionLeaseError::Busy);
        }

        state.input_cleanups.retain(|cleanup| !cleanup.is_done());
        if !state.input_cleanups.is_empty() {
            return Err(CompanionLeaseError::Busy);
        }

        let lease = CompanionLease {
            owner_session_id: session_id.to_owned(),
            lease_id: next_lease_id(&mut state),
            expires_at_millis: now_millis.saturating_add(ttl_millis),
        };
        state.active = Some(lease.clone());
        Ok(AcquireOutcome::Acquired(lease))
    }

    pub(crate) fn renew(
        &self,
        session_id: &str,
        ttl_millis: u64,
        now_millis: u64,
    ) -> Result<CompanionLease, CompanionLeaseError> {
        validate_session_id(session_id)?;
        CompanionLeaseCommand::validate_ttl(ttl_millis)
            .map_err(|_| CompanionLeaseError::InvalidTtl)?;

        let mut state = self.state.lock();
        renew_locked(&mut state, session_id, None, ttl_millis, now_millis)
    }

    /// Renew a previously returned lease handle. This is useful to host code
    /// that retains an ownership token across an async boundary: a lease from
    /// an earlier acquire cannot renew a newer lease for the same session.
    #[cfg(test)]
    fn renew_lease(
        &self,
        lease: &CompanionLease,
        ttl_millis: u64,
        now_millis: u64,
    ) -> Result<CompanionLease, CompanionLeaseError> {
        CompanionLeaseCommand::validate_ttl(ttl_millis)
            .map_err(|_| CompanionLeaseError::InvalidTtl)?;
        let mut state = self.state.lock();
        renew_locked(
            &mut state,
            &lease.owner_session_id,
            Some(lease.lease_id),
            ttl_millis,
            now_millis,
        )
    }

    pub(crate) fn release(
        &self,
        session_id: &str,
        now_millis: u64,
    ) -> Result<(), CompanionLeaseError> {
        validate_session_id(session_id)?;

        let mut state = self.state.lock();
        let Some(active) = state.active.as_ref() else {
            return Err(CompanionLeaseError::NotOwner);
        };
        if !active.is_active_at(now_millis) {
            retire_locked(&mut state);
            return Err(CompanionLeaseError::Expired);
        }
        if active.owner_session_id != session_id {
            return Err(CompanionLeaseError::NotOwner);
        }
        retire_locked(&mut state);
        Ok(())
    }

    #[cfg(test)]
    fn release_lease(
        &self,
        lease: &CompanionLease,
        now_millis: u64,
    ) -> Result<(), CompanionLeaseError> {
        let mut state = self.state.lock();
        let Some(active) = state.active.as_ref() else {
            return Err(CompanionLeaseError::NotOwner);
        };
        if !active.is_active_at(now_millis) {
            retire_locked(&mut state);
            return Err(CompanionLeaseError::Expired);
        }
        if active.owner_session_id != lease.owner_session_id {
            return Err(CompanionLeaseError::NotOwner);
        }
        if active.lease_id != lease.lease_id {
            return Err(CompanionLeaseError::StaleLease);
        }
        retire_locked(&mut state);
        Ok(())
    }

    /// Release only the lease belonging to this authenticated session. A late
    /// disconnect from an older session can therefore never clear a newer
    /// owner's lease.
    pub(crate) fn release_session(&self, session_id: &str, now_millis: u64) -> bool {
        let mut state = self.state.lock();
        let should_release = state
            .active
            .as_ref()
            .is_some_and(|active| active.owner_session_id == session_id);
        if should_release {
            retire_locked(&mut state);
            true
        } else {
            expire_locked(&mut state, now_millis);
            false
        }
    }

    /// Atomic registration precedes backend creation and the first injection.
    /// A lease that expired between dispatch admission and worker startup
    /// cannot create an untracked late injector.
    pub(crate) fn register_input_cleanup(
        &self,
        session_id: &str,
        cleanup: crate::input_injection::InputCleanup,
        now_millis: u64,
    ) -> Result<(), CompanionLeaseError> {
        let mut state = self.state.lock();
        expire_locked(&mut state, now_millis);
        if !state
            .active
            .as_ref()
            .is_some_and(|lease| lease.owner_session_id == session_id)
        {
            return Err(CompanionLeaseError::NotOwner);
        }
        state.input_cleanups.retain(|existing| !existing.is_done());
        if !state.input_cleanups.is_empty() {
            return Err(CompanionLeaseError::Busy);
        }
        state.input_cleanups.push(cleanup);
        Ok(())
    }

    pub(crate) fn can_mutate(&self, session_id: &str, now_millis: u64) -> bool {
        if validate_session_id(session_id).is_err() {
            return false;
        }
        let mut state = self.state.lock();
        expire_locked(&mut state, now_millis);
        state
            .active
            .as_ref()
            .is_some_and(|active| active.owner_session_id == session_id)
    }

    #[cfg(test)]
    fn active(&self, now_millis: u64) -> Option<CompanionLease> {
        let mut state = self.state.lock();
        expire_locked(&mut state, now_millis);
        state.active.clone()
    }
}

fn next_lease_id(state: &mut LeaseState) -> u64 {
    state.next_lease_id = state.next_lease_id.saturating_add(1).max(1);
    state.next_lease_id
}

fn renew_locked(
    state: &mut LeaseState,
    session_id: &str,
    expected_lease_id: Option<u64>,
    ttl_millis: u64,
    now_millis: u64,
) -> Result<CompanionLease, CompanionLeaseError> {
    let Some(active) = state.active.as_ref() else {
        return Err(CompanionLeaseError::NotOwner);
    };
    if !active.is_active_at(now_millis) {
        retire_locked(state);
        return Err(CompanionLeaseError::Expired);
    }
    if active.owner_session_id != session_id {
        return Err(CompanionLeaseError::NotOwner);
    }
    if expected_lease_id.is_some_and(|lease_id| lease_id != active.lease_id) {
        return Err(CompanionLeaseError::StaleLease);
    }

    let active = state.active.as_mut().expect("lease checked above");
    active.expires_at_millis = now_millis
        .saturating_add(ttl_millis)
        .min(now_millis.saturating_add(COMPANION_LEASE_MAX_TTL_MILLIS));
    Ok(active.clone())
}

fn retire_locked(state: &mut LeaseState) {
    for cleanup in &state.input_cleanups {
        cleanup.retire();
    }
    state.active = None;
}

fn expire_locked(state: &mut LeaseState, now_millis: u64) {
    if state
        .active
        .as_ref()
        .is_some_and(|active| !active.is_active_at(now_millis))
    {
        retire_locked(state);
    }
}

fn validate_session_id(session_id: &str) -> Result<(), CompanionLeaseError> {
    let length = session_id.chars().count();
    if session_id.is_empty()
        || length > MAX_SESSION_ID_LENGTH
        || session_id.chars().any(char::is_control)
    {
        Err(CompanionLeaseError::InvalidSessionId)
    } else {
        Ok(())
    }
}

static GLOBAL_REGISTRY: OnceLock<CompanionLeaseRegistry> = OnceLock::new();

pub(crate) fn global_registry() -> &'static CompanionLeaseRegistry {
    GLOBAL_REGISTRY.get_or_init(CompanionLeaseRegistry::default)
}

/// A control-loop guard which releases only its own session's lease on every
/// exit path, including handshake/send failures and cancellation.
pub(crate) struct SessionLeaseGuard {
    session_id: String,
}

impl SessionLeaseGuard {
    pub(crate) fn new(session_id: &str) -> Self {
        Self {
            session_id: session_id.to_owned(),
        }
    }
}

impl Drop for SessionLeaseGuard {
    fn drop(&mut self) {
        let _ = global_registry().release_session(&self.session_id, crate::now_millis());
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use lumina_core::companion::{
        COMPANION_LEASE_DEFAULT_TTL_MILLIS, COMPANION_LEASE_MIN_TTL_MILLIS,
    };
    use std::sync::Arc;
    use std::thread;

    #[test]
    fn only_one_viewer_can_mutate_and_disconnect_hands_off() {
        let registry = CompanionLeaseRegistry::default();
        let first = registry.acquire("viewer-a", 5_000, 100).unwrap();
        assert!(matches!(first, AcquireOutcome::Acquired(_)));
        assert!(registry.can_mutate("viewer-a", 101));
        assert!(!registry.can_mutate("viewer-b", 101));
        assert_eq!(
            registry.acquire("viewer-b", 5_000, 101),
            Err(CompanionLeaseError::Busy)
        );

        assert!(registry.release_session("viewer-a", 102));
        assert!(!registry.can_mutate("viewer-a", 103));
        assert!(!registry.can_mutate("viewer-b", 104));
        registry.acquire("viewer-b", 5_000, 104).unwrap();
        assert!(registry.can_mutate("viewer-b", 105));
    }

    #[test]
    fn expiry_rejects_stale_owner_and_allows_new_owner() {
        let registry = CompanionLeaseRegistry::default();
        registry
            .acquire("viewer-a", COMPANION_LEASE_MIN_TTL_MILLIS, 1_000)
            .unwrap();
        assert!(!registry.can_mutate("viewer-a", 2_000));
        assert_eq!(
            registry.renew("viewer-a", COMPANION_LEASE_DEFAULT_TTL_MILLIS, 2_000),
            Err(CompanionLeaseError::NotOwner)
        );
        registry.acquire("viewer-b", 5_000, 2_001).unwrap();
        assert!(!registry.can_mutate("viewer-a", 2_002));
        assert_eq!(
            registry.release("viewer-a", 2_003),
            Err(CompanionLeaseError::NotOwner)
        );
    }

    #[test]
    fn renew_extends_only_the_current_owner_and_keeps_ttl_bounded() {
        let registry = CompanionLeaseRegistry::default();
        let initial = match registry.acquire("viewer-a", 2_000, 10).unwrap() {
            AcquireOutcome::Acquired(lease) => lease,
            AcquireOutcome::AlreadyOwned(_) => panic!("first acquisition must be new"),
        };
        let renewed = registry.renew("viewer-a", 30_000, 1_000).unwrap();
        assert_eq!(renewed.lease_id, initial.lease_id);
        assert_eq!(renewed.expires_at_millis, 31_000);
        assert_eq!(registry.active(30_999), Some(renewed));
    }

    #[test]
    fn a_stale_handle_cannot_renew_or_release_a_reacquired_lease() {
        let registry = CompanionLeaseRegistry::default();
        let stale = match registry.acquire("viewer-a", 5_000, 10).unwrap() {
            AcquireOutcome::Acquired(lease) => lease,
            AcquireOutcome::AlreadyOwned(_) => panic!("first acquisition must be new"),
        };
        registry.release("viewer-a", 11).unwrap();
        let current = match registry.acquire("viewer-a", 5_000, 12).unwrap() {
            AcquireOutcome::Acquired(lease) => lease,
            AcquireOutcome::AlreadyOwned(_) => panic!("release must create a new lease"),
        };
        assert_ne!(stale.lease_id, current.lease_id);
        assert_eq!(
            registry.renew_lease(&stale, 5_000, 13),
            Err(CompanionLeaseError::StaleLease)
        );
        assert_eq!(
            registry.release_lease(&stale, 14),
            Err(CompanionLeaseError::StaleLease)
        );
        assert!(registry.can_mutate("viewer-a", 15));
    }

    #[test]
    fn concurrent_acquisition_has_one_winner() {
        let registry = Arc::new(CompanionLeaseRegistry::default());
        let mut workers = Vec::new();
        for index in 0..16 {
            let registry = Arc::clone(&registry);
            workers.push(thread::spawn(move || {
                registry.acquire(&format!("viewer-{index}"), 5_000, 1)
            }));
        }
        let outcomes: Vec<_> = workers
            .into_iter()
            .map(|worker| worker.join().unwrap())
            .collect();
        assert_eq!(outcomes.iter().filter(|outcome| outcome.is_ok()).count(), 1);
        assert!(registry.active(2).is_some());
    }

    #[test]
    fn invalid_session_ids_and_ttls_fail_closed() {
        let registry = CompanionLeaseRegistry::default();
        assert_eq!(
            registry.acquire("bad\nviewer", 5_000, 0),
            Err(CompanionLeaseError::InvalidSessionId)
        );
        assert_eq!(
            registry.acquire("viewer", 1, 0),
            Err(CompanionLeaseError::InvalidTtl)
        );
    }
}
