//! Pure-Rust building blocks for hand-written C exports.
//!
//! Foreign callers (JNA, Swift, Kotlin/Native) hold plain integers and may
//! race calls from several threads, including a destroy on the UI thread while
//! an IO thread still queries the same object. Two rules keep those exports
//! sound:
//!
//! * [`HandleRegistry`] hands out generation-checked IDs instead of raw
//!   pointers. A destroyed or stale ID resolves to nothing, so late calls are
//!   harmless no-ops, destroy is idempotent, and in-flight users keep the
//!   object alive through an [`Arc`] until they return.
//! * [`catch_panic`] stops a Rust panic at the C boundary. Unwinding into a
//!   foreign frame is undefined behaviour; the export reports an error code
//!   instead.
//!
//! Everything here is free of FFI and platform code so it runs under Miri.

use std::any::Any;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::Arc;

/// Status every guarded export returns when the Rust side panicked.
pub const FFI_PANICKED: i32 = -1;

/// Run `body` and convert a panic into `on_panic`.
///
/// The panic message is logged so a failure is diagnosable even though the
/// foreign caller only sees an error code.
pub fn catch_panic<R>(export: &'static str, on_panic: R, body: impl FnOnce() -> R) -> R {
    match catch_unwind(AssertUnwindSafe(body)) {
        Ok(value) => value,
        Err(payload) => {
            tracing::error!(
                export,
                "panic stopped at the C boundary: {}",
                panic_message(payload.as_ref())
            );
            on_panic
        }
    }
}

/// Best-effort text of a panic payload, for logs only.
pub fn panic_message(payload: &(dyn Any + Send)) -> &str {
    if let Some(message) = payload.downcast_ref::<&'static str>() {
        message
    } else if let Some(message) = payload.downcast_ref::<String>() {
        message
    } else {
        "non-string panic payload"
    }
}

struct Slot<T> {
    generation: u32,
    value: Option<Arc<T>>,
}

/// Bounded table of foreign-visible handles.
///
/// A handle packs `slot index + 1` into the low 32 bits and the slot's
/// generation into the high 32 bits, so `0` is never a valid handle and a
/// reused slot never revives an old handle. A slot whose generation would wrap
/// is retired instead of reused.
pub struct HandleRegistry<T> {
    slots: Vec<Slot<T>>,
    free: Vec<u32>,
    capacity: usize,
}

impl<T> HandleRegistry<T> {
    /// An empty registry that never holds more than `capacity` live values.
    pub const fn new(capacity: usize) -> Self {
        Self {
            slots: Vec::new(),
            free: Vec::new(),
            capacity,
        }
    }

    /// Number of live values.
    pub fn len(&self) -> usize {
        self.slots
            .iter()
            .filter(|slot| slot.value.is_some())
            .count()
    }

    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }

    /// Store `value` and return its handle, or give the value back when the
    /// registry is full so the caller can release it.
    pub fn insert(&mut self, value: T) -> Result<u64, T> {
        if self.len() >= self.capacity {
            return Err(value);
        }
        let index = match self.free.pop() {
            Some(index) => index,
            None => {
                let Ok(index) = u32::try_from(self.slots.len()) else {
                    return Err(value);
                };
                if index == u32::MAX {
                    return Err(value);
                }
                self.slots.push(Slot {
                    generation: 1,
                    value: None,
                });
                index
            }
        };
        let slot = &mut self.slots[index as usize];
        slot.value = Some(Arc::new(value));
        Ok(encode(index, slot.generation))
    }

    /// The live value for `handle`. The returned [`Arc`] keeps it alive while
    /// the caller uses it, even if another thread removes the handle.
    pub fn get(&self, handle: u64) -> Option<Arc<T>> {
        let (index, generation) = decode(handle)?;
        let slot = self.slots.get(index)?;
        if slot.generation != generation {
            return None;
        }
        slot.value.clone()
    }

    /// Detach `handle`. Only the first call for a handle returns the value;
    /// repeated or stale removals return `None`. The value is dropped once the
    /// last in-flight [`Arc`] from [`get`](Self::get) is released.
    pub fn remove(&mut self, handle: u64) -> Option<Arc<T>> {
        let (index, generation) = decode(handle)?;
        let slot = self.slots.get_mut(index)?;
        if slot.generation != generation {
            return None;
        }
        let value = slot.value.take()?;
        match slot.generation.checked_add(1) {
            Some(next) => {
                slot.generation = next;
                self.free.push(index as u32);
            }
            // Retire the slot: a wrapped generation could match an old handle.
            None => slot.generation = 0,
        }
        Some(value)
    }

    /// Every live handle, in slot order.
    pub fn handles(&self) -> Vec<u64> {
        self.slots
            .iter()
            .enumerate()
            .filter(|(_, slot)| slot.value.is_some())
            .map(|(index, slot)| encode(index as u32, slot.generation))
            .collect()
    }
}

fn encode(index: u32, generation: u32) -> u64 {
    (u64::from(generation) << 32) | (u64::from(index) + 1)
}

fn decode(handle: u64) -> Option<(usize, u32)> {
    let low = handle as u32;
    let generation = (handle >> 32) as u32;
    if low == 0 || generation == 0 {
        return None;
    }
    Some(((low - 1) as usize, generation))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Mutex;
    use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};

    /// Mirrors a native view: using it after destruction is the bug under test.
    struct View {
        destroyed: Arc<AtomicBool>,
        uses: AtomicUsize,
    }

    impl View {
        fn ready(&self) -> bool {
            assert!(
                !self.destroyed.load(Ordering::Acquire),
                "used a destroyed view"
            );
            self.uses.fetch_add(1, Ordering::Relaxed);
            true
        }
    }

    impl Drop for View {
        fn drop(&mut self) {
            assert!(!self.destroyed.swap(true, Ordering::AcqRel), "double free");
        }
    }

    fn view() -> (View, Arc<AtomicBool>) {
        let destroyed = Arc::new(AtomicBool::new(false));
        (
            View {
                destroyed: Arc::clone(&destroyed),
                uses: AtomicUsize::new(0),
            },
            destroyed,
        )
    }

    #[test]
    fn zero_and_forged_handles_never_resolve() {
        let mut registry = HandleRegistry::new(4);
        let handle = registry.insert(7u8).unwrap();
        assert_ne!(handle, 0);
        for forged in [
            0,
            u64::MAX,
            handle + 1,
            handle ^ (1 << 32),
            handle & 0xffff_ffff,
        ] {
            assert!(registry.get(forged).is_none(), "{forged:#x}");
            assert!(registry.remove(forged).is_none(), "{forged:#x}");
        }
        assert_eq!(registry.get(handle).as_deref(), Some(&7));
    }

    #[test]
    fn destroy_is_idempotent_and_stale_handles_stay_dead_after_slot_reuse() {
        let mut registry = HandleRegistry::new(1);
        let (first_view, first_destroyed) = view();
        let first = registry.insert(first_view).ok().expect("registry has room");
        drop(registry.remove(first).unwrap());
        assert!(first_destroyed.load(Ordering::Acquire));
        assert!(registry.remove(first).is_none());
        assert!(registry.get(first).is_none());

        let (second_view, second_destroyed) = view();
        let second = registry
            .insert(second_view)
            .ok()
            .expect("registry has room");
        assert_ne!(first, second, "a reused slot must carry a new generation");
        assert!(registry.get(first).is_none());
        assert!(registry.remove(first).is_none());
        assert!(!second_destroyed.load(Ordering::Acquire));
        assert!(registry.get(second).unwrap().ready());
    }

    #[test]
    fn capacity_is_bounded_and_returns_the_rejected_value() {
        let mut registry = HandleRegistry::new(2);
        let first = registry.insert(1).unwrap();
        registry.insert(2).unwrap();
        assert_eq!(registry.insert(3), Err(3));
        registry.remove(first).unwrap();
        assert!(registry.insert(4).is_ok());
        assert_eq!(registry.len(), 2);
    }

    #[test]
    fn exhausted_generation_retires_the_slot() {
        let mut registry = HandleRegistry::new(1);
        let handle = registry.insert(1).unwrap();
        registry.slots[0].generation = u32::MAX;
        let last = encode(0, u32::MAX);
        let _ = handle;
        assert!(registry.remove(last).is_some());
        assert!(registry.free.is_empty());
        let fresh = registry.insert(2).unwrap();
        assert_eq!(decode(fresh).unwrap().0, 1, "retired slot is not reused");
        assert!(registry.get(last).is_none());
    }

    #[test]
    fn in_flight_user_keeps_the_value_alive_until_it_returns() {
        let mut registry = HandleRegistry::new(1);
        let (value, destroyed) = view();
        let handle = registry.insert(value).ok().expect("registry has room");
        let in_flight = registry.get(handle).unwrap();
        drop(registry.remove(handle));
        assert!(!destroyed.load(Ordering::Acquire));
        assert!(in_flight.ready());
        drop(in_flight);
        assert!(destroyed.load(Ordering::Acquire));
    }

    #[test]
    fn racing_ready_and_destroy_never_touch_a_destroyed_value() {
        // Small under Miri, which explores schedules across seeds instead.
        let rounds = if cfg!(miri) { 4 } else { 200 };
        let readers = if cfg!(miri) { 2 } else { 4 };
        for _ in 0..rounds {
            let registry = Arc::new(Mutex::new(HandleRegistry::new(4)));
            let (value, destroyed) = view();
            let handle = registry
                .lock()
                .unwrap()
                .insert(value)
                .ok()
                .expect("registry has room");
            let threads: Vec<_> = (0..readers)
                .map(|_| {
                    let registry = Arc::clone(&registry);
                    std::thread::spawn(move || {
                        for _ in 0..8 {
                            // Same shape as the C export: resolve under the
                            // lock, use the native object without it.
                            let view = registry.lock().unwrap().get(handle);
                            if let Some(view) = view {
                                assert!(view.ready());
                            }
                        }
                    })
                })
                .chain((0..2).map(|_| {
                    let registry = Arc::clone(&registry);
                    std::thread::spawn(move || {
                        let removed = registry.lock().unwrap().remove(handle);
                        drop(removed);
                    })
                }))
                .collect();
            for thread in threads {
                thread.join().unwrap();
            }
            assert!(destroyed.load(Ordering::Acquire));
            assert!(registry.lock().unwrap().get(handle).is_none());
        }
    }

    #[test]
    fn panics_become_the_error_value() {
        assert_eq!(catch_panic("test_ok", FFI_PANICKED, || 1), 1);
        assert_eq!(
            catch_panic("test_panic", FFI_PANICKED, || -> i32 { panic!("boom") }),
            FFI_PANICKED
        );
        let owned = String::from("owned");
        assert_eq!(
            catch_panic("test_owned", 0u64, move || -> u64 { panic!("{owned}") }),
            0
        );
    }

    #[test]
    fn panic_messages_are_readable() {
        let literal = catch_unwind(|| panic!("literal")).unwrap_err();
        assert_eq!(panic_message(literal.as_ref()), "literal");
        let formatted = catch_unwind(|| panic!("{}", 42)).unwrap_err();
        assert_eq!(panic_message(formatted.as_ref()), "42");
        let other = catch_unwind(|| std::panic::panic_any(7u8)).unwrap_err();
        assert_eq!(panic_message(other.as_ref()), "non-string panic payload");
    }
}
