//! Bounded native transport ownership.
//!
//! Transport workers outlive the FFI call that started them.  A lease gives a
//! worker an instance identity it must present before publishing callbacks or
//! frames.  Replacing one transport invalidates only that session/transport
//! pair; another live session is unaffected.

use parking_lot::Mutex;
use std::collections::HashMap;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};

use crate::engine::SessionLease;

pub(crate) const MAX_TRANSPORTS: usize = 8;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub(crate) enum NativeTransportKind {
    Quic,
    Moq,
    WebRtc,
}

#[derive(Clone, Debug)]
pub(crate) struct TransportLease {
    session: SessionLease,
    kind: NativeTransportKind,
    generation: u64,
    active: Arc<AtomicBool>,
    publication: Arc<Mutex<()>>,
    retired: Arc<tokio::sync::Notify>,
}

impl TransportLease {
    pub(crate) fn kind(&self) -> NativeTransportKind {
        self.kind
    }

    pub(crate) fn session(&self) -> SessionLease {
        self.session.clone()
    }

    pub(crate) fn generation(&self) -> u64 {
        self.generation
    }

    pub(crate) fn is_active(&self) -> bool {
        self.session.is_active() && self.active.load(Ordering::Acquire)
    }

    pub(crate) async fn cancelled(&self) {
        let notified = self.retired.notified();
        tokio::pin!(notified);
        notified.as_mut().enable();
        if !self.is_active() {
            return;
        }
        notified.await;
    }

    /// Session then transport gates share the same order for every local-data publication.
    /// Only bounded memory insertion belongs here; descriptor I/O and retirement stay outside.
    pub(crate) fn publish_if_active<T>(&self, publish: impl FnOnce() -> T) -> Option<T> {
        self.session
            .publish_if_active(|| {
                let _publication = self.publication.lock();
                self.active.load(Ordering::Acquire).then(publish)
            })
            .flatten()
    }
    fn invalidate(&self) {
        {
            let _publication = self.publication.lock();
            self.active.store(false, Ordering::Release);
        }
        self.retired.notify_waiters();
    }
}

struct TransportBinding {
    lease: TransportLease,
}

#[derive(Default)]
pub(crate) struct TransportRegistry {
    next_generation: u64,
    transports: HashMap<u64, TransportBinding>,
}

impl TransportRegistry {
    pub(crate) fn open(
        &mut self,
        session: SessionLease,
        kind: NativeTransportKind,
    ) -> Option<TransportLease> {
        self.prune_inactive();
        if !session.is_active() {
            return None;
        }

        // A reconnect/replacement for one session and transport must never
        // leave two workers competing for the same callback stream.
        let replaced: Vec<_> = self
            .transports
            .iter()
            .filter(|(_, binding)| {
                binding.lease.kind == kind && binding.lease.session.same_identity(&session)
            })
            .map(|(generation, _)| *generation)
            .collect();
        for generation in replaced {
            self.remove(generation);
        }

        if self.transports.len() >= MAX_TRANSPORTS {
            return None;
        }

        let generation = self.next_generation();
        let lease = TransportLease {
            session,
            kind,
            generation,
            active: Arc::new(AtomicBool::new(true)),
            publication: Arc::new(Mutex::new(())),
            retired: Arc::new(tokio::sync::Notify::new()),
        };
        self.transports.insert(
            generation,
            TransportBinding {
                lease: lease.clone(),
            },
        );
        Some(lease)
    }

    pub(crate) fn close(&mut self, lease: &TransportLease) -> bool {
        let Some(binding) = self.transports.get(&lease.generation) else {
            return false;
        };
        if !same_lease(&binding.lease, lease) {
            return false;
        }
        self.remove(lease.generation);
        true
    }

    pub(crate) fn invalidate_session(&mut self, session: &SessionLease) {
        let generations: Vec<_> = self
            .transports
            .iter()
            .filter(|(_, binding)| binding.lease.session.same_identity(session))
            .map(|(generation, _)| *generation)
            .collect();
        for generation in generations {
            self.remove(generation);
        }
    }

    pub(crate) fn accepts(&self, lease: &TransportLease) -> bool {
        let Some(binding) = self.transports.get(&lease.generation) else {
            return false;
        };
        same_lease(&binding.lease, lease) && lease.is_active()
    }

    #[cfg(test)]
    pub(crate) fn active_count(&self) -> usize {
        self.transports.len()
    }

    fn remove(&mut self, generation: u64) {
        if let Some(binding) = self.transports.remove(&generation) {
            binding.lease.invalidate();
        }
    }

    fn prune_inactive(&mut self) {
        let inactive: Vec<_> = self
            .transports
            .iter()
            .filter(|(_, binding)| !binding.lease.is_active())
            .map(|(generation, _)| *generation)
            .collect();
        for generation in inactive {
            self.remove(generation);
        }
    }

    fn next_generation(&mut self) -> u64 {
        loop {
            self.next_generation = self.next_generation.wrapping_add(1);
            if self.next_generation != 0 && !self.transports.contains_key(&self.next_generation) {
                return self.next_generation;
            }
        }
    }
}

fn same_lease(left: &TransportLease, right: &TransportLease) -> bool {
    left.generation == right.generation && Arc::ptr_eq(&left.active, &right.active)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn session(generation: u64) -> SessionLease {
        SessionLease::new(generation)
    }

    #[test]
    fn two_sessions_have_independent_transport_leases() {
        let mut registry = TransportRegistry::default();
        let first = registry
            .open(session(1), NativeTransportKind::Quic)
            .unwrap();
        let second = registry.open(session(2), NativeTransportKind::Moq).unwrap();

        assert!(registry.accepts(&first));
        assert!(registry.accepts(&second));
        assert_ne!(first.generation(), second.generation());
        assert_eq!(registry.active_count(), 2);
    }

    #[test]
    fn reconnect_replaces_only_the_same_session_transport() {
        let mut registry = TransportRegistry::default();
        let session_10 = session(10);
        let other = session(20);
        let old = registry
            .open(session_10.clone(), NativeTransportKind::Quic)
            .unwrap();
        let other_lease = registry.open(other, NativeTransportKind::Quic).unwrap();
        let replacement = registry
            .open(session_10, NativeTransportKind::Quic)
            .unwrap();

        assert!(!registry.accepts(&old));
        assert!(registry.accepts(&replacement));
        assert!(registry.accepts(&other_lease));
        assert_eq!(registry.active_count(), 2);
    }

    #[test]
    fn delayed_worker_callback_is_rejected_after_reconnect() {
        let mut registry = TransportRegistry::default();
        let session = session(50);
        let old = registry
            .open(session.clone(), NativeTransportKind::Quic)
            .unwrap();
        let replacement = registry.open(session, NativeTransportKind::Quic).unwrap();
        let mut callbacks = Vec::new();

        if registry.accepts(&old) {
            callbacks.push("old");
        }
        if registry.accepts(&replacement) {
            callbacks.push("replacement");
        }

        assert_eq!(callbacks, vec!["replacement"]);
    }

    #[test]
    fn replacement_and_close_order_do_not_cross_talk() {
        let mut registry = TransportRegistry::default();
        let first_session = session(30);
        let second_session = session(40);
        let first = registry
            .open(first_session.clone(), NativeTransportKind::WebRtc)
            .unwrap();
        let second = registry
            .open(second_session.clone(), NativeTransportKind::WebRtc)
            .unwrap();
        let replacement = registry
            .open(first_session, NativeTransportKind::WebRtc)
            .unwrap();

        assert!(!registry.close(&first));
        assert!(registry.accepts(&second));
        assert!(registry.close(&replacement));
        assert!(registry.accepts(&second));
        assert!(registry.close(&second));
        assert_eq!(registry.active_count(), 0);
    }

    #[test]
    fn invalidated_session_reclaims_bounded_slots() {
        let mut registry = TransportRegistry::default();
        let sessions: Vec<_> = (0..MAX_TRANSPORTS)
            .map(|generation| session(generation as u64 + 1))
            .collect();
        let leases: Vec<_> = sessions
            .iter()
            .enumerate()
            .map(|(index, session)| {
                registry
                    .open(
                        session.clone(),
                        if index % 2 == 0 {
                            NativeTransportKind::Quic
                        } else {
                            NativeTransportKind::Moq
                        },
                    )
                    .unwrap()
            })
            .collect();

        assert!(
            registry
                .open(session(99), NativeTransportKind::Quic)
                .is_none()
        );
        sessions[0].invalidate();
        assert!(
            registry
                .open(session(99), NativeTransportKind::Quic)
                .is_some()
        );
        assert!(!registry.accepts(&leases[0]));
    }
}
