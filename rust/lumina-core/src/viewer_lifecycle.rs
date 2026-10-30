//! Viewer ownership and mutually exclusive connection phases, independent of native APIs.
use parking_lot::Mutex;
use std::sync::{
    Arc,
    atomic::{AtomicBool, Ordering},
};

#[derive(Clone, Debug)]
pub struct SessionLease {
    generation: u64,
    active: Arc<AtomicBool>,
    publication: Arc<Mutex<()>>,
}

impl SessionLease {
    pub fn new(generation: u64) -> Self {
        Self {
            generation,
            active: Arc::new(AtomicBool::new(true)),
            publication: Arc::new(Mutex::new(())),
        }
    }
    pub fn detached(generation: u64) -> Self {
        let lease = Self::new(generation);
        lease.invalidate();
        lease
    }
    pub fn generation(&self) -> u64 {
        self.generation
    }
    pub fn is_active(&self) -> bool {
        self.active.load(Ordering::Acquire)
    }
    /// Linearizes short in-memory publication with this owner's retirement.
    /// The closure must not perform I/O, wait on task state, or acquire ENGINE.
    pub fn publish_if_active<T>(&self, publish: impl FnOnce() -> T) -> Option<T> {
        let _publication = self.publication.lock();
        self.is_active().then(publish)
    }
    pub fn invalidate(&self) {
        let _publication = self.publication.lock();
        self.active.store(false, Ordering::Release);
    }
    pub fn same_identity(&self, other: &Self) -> bool {
        self.generation == other.generation && Arc::ptr_eq(&self.active, &other.active)
    }
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub enum ConnectionPhase {
    #[default]
    Disconnected,
    Connecting,
    Connected,
}

impl ConnectionPhase {
    pub fn is_connected(self) -> bool {
        self == Self::Connected
    }
    pub fn is_connecting(self) -> bool {
        self == Self::Connecting
    }
    pub fn is_busy(self) -> bool {
        self != Self::Disconnected
    }
    pub fn cancel_connect(&mut self) {
        if self.is_connecting() {
            *self = Self::Disconnected;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn retired_and_same_numbered_foreign_leases_cannot_impersonate_the_owner() {
        let owner = SessionLease::new(7);
        let worker = owner.clone();
        let foreign = SessionLease::new(7);
        assert!(owner.same_identity(&worker));
        assert!(!owner.same_identity(&foreign));
        owner.invalidate();
        assert!(!worker.is_active());
        assert!(foreign.is_active());
        assert!(!SessionLease::detached(8).is_active());
    }
    #[test]
    fn retirement_propagates_to_workers_without_leaking_the_shared_token() {
        let owner = SessionLease::new(1);
        let weak = Arc::downgrade(&owner.active);
        let worker = owner.clone();
        std::thread::scope(|scope| {
            scope.spawn(|| owner.invalidate()).join().unwrap();
            assert!(!worker.is_active());
        });
        drop(owner);
        drop(worker);
        assert!(weak.upgrade().is_none());
    }
    #[test]
    fn failed_connect_cleanup_cannot_disconnect_a_published_connection() {
        let mut phase = ConnectionPhase::Connecting;
        phase.cancel_connect();
        assert_eq!(phase, ConnectionPhase::Disconnected);
        phase = ConnectionPhase::Connected;
        phase.cancel_connect();
        assert!(phase.is_connected());
        assert!(!phase.is_connecting());
    }
}
