//! Session-owned native presentation surfaces.
//!
//! A native view is an external resource, so a raw pointer alone is not a
//! safe identity for asynchronous decoder work. A presentation lease combines
//! the owning session lease with a bounded surface generation and an identity
//! token. Views are named by their [`crate::present_views`] handle, so a
//! destroyed view can never be resolved by late decoder work. Replacing or closing a surface invalidates only that lease; another
//! live session's surface remains usable.

use std::collections::HashMap;
use std::ffi::c_void;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};

use parking_lot::Mutex;

use crate::engine::{ENGINE, SessionLease};

const MAX_SURFACES: usize = 8;

#[derive(Clone, Debug)]
pub(crate) struct PresentationLease {
    session: SessionLease,
    generation: u64,
    active: Arc<AtomicBool>,
}

struct SurfaceBinding {
    lease: PresentationLease,
    view: u64,
}

#[derive(Default)]
pub(crate) struct PresentationRegistry {
    next_generation: u64,
    surfaces: HashMap<u64, SurfaceBinding>,
}

impl PresentationRegistry {
    pub(crate) fn open(&mut self, session: SessionLease, view: u64) -> Option<PresentationLease> {
        self.prune_inactive();
        if view == 0 || !session.is_active() {
            return None;
        }

        if let Some(binding) = self
            .surfaces
            .values()
            .find(|binding| binding.view == view && binding.lease.session.same_identity(&session))
        {
            return Some(binding.lease.clone());
        }

        // A view has one owner, and a session owns one active surface. Either
        // conflict is a replacement boundary for the stale lease only.
        self.surfaces.retain(|_, binding| {
            let replaced = binding.view == view || binding.lease.session.same_identity(&session);
            if replaced {
                binding.lease.active.store(false, Ordering::Release);
            }
            !replaced
        });
        if self.surfaces.len() >= MAX_SURFACES {
            return None;
        }

        let generation = self.next_generation();
        let lease = PresentationLease {
            session,
            generation,
            active: Arc::new(AtomicBool::new(true)),
        };
        self.surfaces.insert(
            generation,
            SurfaceBinding {
                lease: lease.clone(),
                view,
            },
        );
        Some(lease)
    }

    pub(crate) fn close(&mut self, lease: &PresentationLease) -> bool {
        let Some(binding) = self.surfaces.get(&lease.generation) else {
            return false;
        };
        if !same_lease(&binding.lease, lease) {
            return false;
        }
        let binding = self
            .surfaces
            .remove(&lease.generation)
            .expect("surface checked above");
        binding.lease.active.store(false, Ordering::Release);
        true
    }

    pub(crate) fn close_view(&mut self, view: u64) {
        self.surfaces.retain(|_, binding| {
            if binding.view == view {
                binding.lease.active.store(false, Ordering::Release);
                false
            } else {
                true
            }
        });
    }

    pub(crate) fn current(&self, session: &SessionLease) -> Option<PresentationLease> {
        self.surfaces
            .values()
            .find(|binding| binding.lease.session.same_identity(session))
            .map(|binding| binding.lease.clone())
    }

    // Frame and callback work use the same admission rule. Keeping these
    // checks on the registry rejects stale work after its stream task exits.
    pub(crate) fn accepts_frame(&self, lease: &PresentationLease) -> bool {
        self.accepts(lease)
    }

    pub(crate) fn accepts_callback(&self, lease: &PresentationLease) -> bool {
        self.accepts(lease)
    }

    pub(crate) fn view_for(&self, lease: &PresentationLease) -> Option<u64> {
        self.accepts(lease)
            .then(|| {
                self.surfaces
                    .get(&lease.generation)
                    .map(|binding| binding.view)
            })
            .flatten()
    }

    fn accepts(&self, lease: &PresentationLease) -> bool {
        let Some(binding) = self.surfaces.get(&lease.generation) else {
            return false;
        };
        same_lease(&binding.lease, lease)
            && lease.session.is_active()
            && lease.active.load(Ordering::Acquire)
    }

    fn prune_inactive(&mut self) {
        self.surfaces.retain(|_, binding| {
            let active =
                binding.lease.session.is_active() && binding.lease.active.load(Ordering::Acquire);
            if !active {
                binding.lease.active.store(false, Ordering::Release);
            }
            active
        });
    }

    fn next_generation(&mut self) -> u64 {
        loop {
            self.next_generation = self.next_generation.wrapping_add(1);
            if self.next_generation != 0 && !self.surfaces.contains_key(&self.next_generation) {
                return self.next_generation;
            }
        }
    }
}

fn same_lease(left: &PresentationLease, right: &PresentationLease) -> bool {
    left.generation == right.generation && Arc::ptr_eq(&left.active, &right.active)
}

pub(crate) static PRESENTATION: std::sync::LazyLock<Mutex<PresentationRegistry>> =
    std::sync::LazyLock::new(|| Mutex::new(PresentationRegistry::default()));

pub(crate) fn attach_current(view: u64) -> bool {
    let Some(session) = ENGINE.lock().current_session() else {
        return false;
    };
    let mut registry = PRESENTATION.lock();
    crate::present_views::resolve(view).is_some() && registry.open(session, view).is_some()
}

pub(crate) fn detach_current() {
    let Some(session) = ENGINE.lock().current_session() else {
        return;
    };
    let Some(lease) = PRESENTATION.lock().current(&session) else {
        return;
    };
    let _ = PRESENTATION.lock().close(&lease);
}

pub(crate) fn close_view(view: u64) {
    PRESENTATION.lock().close_view(view);
}

pub(crate) fn surface_for(session: &SessionLease) -> Option<PresentationLease> {
    let registry = PRESENTATION.lock();
    let lease = registry.current(session)?;
    registry.accepts_frame(&lease).then_some(lease)
}

pub(crate) fn accepts_frame(lease: &PresentationLease) -> bool {
    PRESENTATION.lock().accepts_frame(lease)
}

pub(crate) fn accepts_callback(lease: &PresentationLease) -> bool {
    PRESENTATION.lock().accepts_callback(lease)
}

pub(crate) fn enqueue(lease: &PresentationLease, pixel_buffer: *mut c_void, pts_us: i64) -> bool {
    // Hold the binding lock across the enqueue so a surface closed by the UI
    // receives no frame after its detach returns. Lock order is always
    // PRESENTATION, then the view registry; destroy never nests them.
    let registry = PRESENTATION.lock();
    let Some(view) = registry
        .view_for(lease)
        .and_then(crate::present_views::resolve)
    else {
        return false;
    };
    view.enqueue(pixel_buffer, pts_us)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn session(generation: u64) -> SessionLease {
        SessionLease::new(generation)
    }

    #[test]
    fn repeated_binding_preserves_pending_frame_lease() {
        let mut registry = PresentationRegistry::default();
        let owner = session(1);
        let first = registry.open(owner.clone(), 101).unwrap();
        let again = registry.open(owner, 101).unwrap();
        assert!(same_lease(&first, &again));
        assert!(registry.accepts_frame(&first));
    }

    #[test]
    fn destroying_a_view_invalidates_its_explicit_owner_only() {
        let mut registry = PresentationRegistry::default();
        let first = registry.open(session(1), 101).unwrap();
        let second = registry.open(session(2), 202).unwrap();
        registry.close_view(101);
        assert!(!registry.accepts_frame(&first));
        assert!(!registry.accepts_callback(&first));
        assert_eq!(registry.view_for(&second), Some(202));
    }

    #[test]
    fn two_sessions_keep_independent_surfaces() {
        let mut registry = PresentationRegistry::default();
        let first = session(1);
        let second = session(2);
        let first_surface = registry.open(first, 101).unwrap();
        let second_surface = registry.open(second, 202).unwrap();

        assert_eq!(registry.view_for(&first_surface), Some(101));
        assert_eq!(registry.view_for(&second_surface), Some(202));
        assert!(registry.accepts_frame(&first_surface));
        assert!(registry.accepts_callback(&second_surface));
    }

    #[test]
    fn replacing_one_surface_rejects_only_its_stale_work() {
        let mut registry = PresentationRegistry::default();
        let first = session(1);
        let second = session(2);
        let old_first = registry.open(first.clone(), 101).unwrap();
        let second_surface = registry.open(second, 202).unwrap();
        let new_first = registry.open(first, 303).unwrap();

        assert!(!registry.accepts_frame(&old_first));
        assert!(!registry.accepts_callback(&old_first));
        assert_eq!(registry.view_for(&new_first), Some(303));
        assert_eq!(registry.view_for(&second_surface), Some(202));
    }

    #[test]
    fn rebinding_a_view_retires_prior_view_and_session_leases_only() {
        let mut registry = PresentationRegistry::default();
        let a = session(1);
        let b = session(2);
        let c = session(3);
        let stale_a = registry.open(a, 101).unwrap();
        let stale_b = registry.open(b.clone(), 202).unwrap();
        let unaffected_c = registry.open(c, 303).unwrap();

        let replacement_b = registry.open(b, 101).unwrap();
        assert!(!registry.accepts_frame(&stale_a));
        assert!(!registry.accepts_callback(&stale_a));
        assert!(!registry.accepts_frame(&stale_b));
        assert!(!registry.accepts_callback(&stale_b));
        assert!(!registry.close(&stale_b));
        assert!(registry.accepts_frame(&replacement_b));
        assert!(registry.accepts_callback(&replacement_b));
        assert_eq!(registry.view_for(&replacement_b), Some(101));
        assert_eq!(registry.view_for(&unaffected_c), Some(303));
        assert!(registry.accepts_frame(&unaffected_c));
        assert!(registry.accepts_callback(&unaffected_c));
    }

    #[test]
    fn surfaces_close_in_either_order_without_cross_session_cleanup() {
        for close_first in [0usize, 1] {
            let mut registry = PresentationRegistry::default();
            let first_surface = registry.open(session(10), 1001).unwrap();
            let second_surface = registry.open(session(20), 2002).unwrap();
            let (first_close, second_close) = if close_first == 0 {
                (&first_surface, &second_surface)
            } else {
                (&second_surface, &first_surface)
            };

            assert!(registry.close(first_close));
            assert!(!registry.accepts_frame(first_close));
            assert!(registry.accepts_frame(second_close));
            assert!(registry.close(second_close));
            assert!(!registry.accepts_callback(second_close));
        }
    }

    #[test]
    fn invalidated_session_rejects_late_frame_and_callback_work() {
        let mut registry = PresentationRegistry::default();
        let session = session(7);
        let surface = registry.open(session.clone(), 707).unwrap();
        session.invalidate();

        assert!(!registry.accepts_frame(&surface));
        assert!(!registry.accepts_callback(&surface));
        assert!(registry.close(&surface));
    }

    #[test]
    fn surface_slots_are_bounded_and_reclaimed_after_session_close() {
        let mut registry = PresentationRegistry::default();
        let sessions: Vec<_> = (0..MAX_SURFACES)
            .map(|generation| session(generation as u64 + 1))
            .collect();
        let leases: Vec<_> = sessions
            .iter()
            .enumerate()
            .map(|(index, session)| registry.open(session.clone(), index as u64 + 1).unwrap())
            .collect();

        assert!(registry.open(session(99), 99).is_none());
        sessions[0].invalidate();
        assert!(registry.open(session(99), 99).is_some());
        assert!(!registry.accepts_frame(&leases[0]));
    }
}
