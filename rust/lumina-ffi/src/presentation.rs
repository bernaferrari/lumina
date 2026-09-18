//! Session-owned native presentation surfaces.
//!
//! A native view is an external resource, so a raw pointer alone is not a
//! safe identity for asynchronous decoder work. A presentation lease combines
//! the owning session lease with a bounded surface generation and an identity
//! token. Replacing or closing a surface invalidates only that lease; another
//! live session's surface remains usable.

use std::collections::HashMap;
use std::ffi::c_void;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;

use parking_lot::Mutex;

use crate::engine::{SessionLease, ENGINE};

const MAX_SURFACES: usize = 8;

#[derive(Clone, Debug)]
pub(crate) struct PresentationLease {
    session: SessionLease,
    generation: u64,
    active: Arc<AtomicBool>,
}

struct SurfaceBinding {
    lease: PresentationLease,
    view: usize,
}

#[derive(Default)]
pub(crate) struct PresentationRegistry {
    next_generation: u64,
    surfaces: HashMap<u64, SurfaceBinding>,
}

impl PresentationRegistry {
    pub(crate) fn open(&mut self, session: SessionLease, view: usize) -> Option<PresentationLease> {
        self.prune_inactive();
        if view == 0 || !session.is_active() {
            return None;
        }

        // A session owns one active surface. Opening another one is a
        // replacement boundary for that session only.
        let replaced: Vec<_> = self
            .surfaces
            .iter()
            .filter(|(_, binding)| binding.lease.session.same_identity(&session))
            .map(|(generation, _)| *generation)
            .collect();
        for generation in replaced {
            if let Some(binding) = self.surfaces.remove(&generation) {
                binding.lease.active.store(false, Ordering::Release);
            }
        }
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

    pub(crate) fn close_view_for(&mut self, session: &SessionLease, view: usize) -> bool {
        let generations: Vec<_> = self
            .surfaces
            .iter()
            .filter(|(_, binding)| {
                binding.view == view && binding.lease.session.same_identity(session)
            })
            .map(|(generation, _)| *generation)
            .collect();
        let mut closed = false;
        for generation in generations {
            if let Some(binding) = self.surfaces.remove(&generation) {
                binding.lease.active.store(false, Ordering::Release);
                closed = true;
            }
        }
        closed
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

    pub(crate) fn view_for(&self, lease: &PresentationLease) -> Option<usize> {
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

pub(crate) fn attach_current(view: usize) -> bool {
    let Some(session) = ENGINE.lock().current_session() else {
        return false;
    };
    PRESENTATION.lock().open(session, view).is_some()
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

pub(crate) fn close_view(view: usize) {
    let Some(session) = ENGINE.lock().current_session() else {
        return;
    };
    let _ = PRESENTATION.lock().close_view_for(&session, view);
}

pub(crate) fn has_surface(session: &SessionLease) -> bool {
    surface_for(session).is_some()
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
    let registry = PRESENTATION.lock();
    let Some(view) = registry.view_for(lease) else {
        return false;
    };
    lumina_decode::present::enqueue_for(view as *mut c_void, pixel_buffer, pts_us)
}

pub(crate) fn enqueue_current(pixel_buffer: *mut c_void, pts_us: i64) -> bool {
    let Some(session) = ENGINE.lock().current_session() else {
        return false;
    };
    let Some(lease) = surface_for(&session) else {
        return false;
    };
    enqueue(&lease, pixel_buffer, pts_us)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn session(generation: u64) -> SessionLease {
        SessionLease::new(generation)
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
            .map(|(index, session)| registry.open(session.clone(), index + 1).unwrap())
            .collect();

        assert!(registry.open(session(99), 99).is_none());
        sessions[0].invalidate();
        assert!(registry.open(session(99), 99).is_some());
        assert!(!registry.accepts_frame(&leases[0]));
    }

    #[test]
    fn closing_a_view_only_removes_the_owning_session_binding() {
        let mut registry = PresentationRegistry::default();
        let first = session(1);
        let second = session(2);
        let first_surface = registry.open(first.clone(), 77).unwrap();
        let second_surface = registry.open(second.clone(), 77).unwrap();

        assert!(registry.close_view_for(&first, 77));
        assert!(!registry.accepts_frame(&first_surface));
        assert!(registry.accepts_frame(&second_surface));
        assert!(!registry.close_view_for(&first, 77));
        assert!(registry.close_view_for(&second, 77));
    }
}
