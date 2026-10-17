//! Rust-owned native presentation views.
//!
//! Desktop JNA and the UniFFI surface used to receive the retained native view
//! pointer itself. A UI thread could then destroy the view while an IO thread
//! was still asking whether it was ready, which is a use-after-free. Callers
//! now hold a generation-checked handle from [`HandleRegistry`]: a destroyed
//! or stale handle resolves to nothing, destroy is idempotent, and every
//! in-flight call keeps the view alive through its `Arc` until it returns.
//! The native retain is released by whichever thread drops the last `Arc`.

use std::ffi::c_void;
use std::sync::{Arc, LazyLock};

use lumina_core::ffi_boundary::HandleRegistry;
use parking_lot::Mutex;

/// More views than any desktop window layout needs; bounds a leaking caller.
const MAX_PRESENT_VIEWS: usize = 64;

/// One platform presentation target. Dropping it releases the native object.
pub(crate) trait PresentTarget: Send + Sync {
    /// # Safety
    /// `parent_view` must be null or a live platform view (`NSView`/`UIView`)
    /// that the caller keeps alive for the duration of this call.
    unsafe fn attach_to_parent(&self, parent_view: *mut c_void) -> bool;

    /// # Safety
    /// `surface` must be null or the `JAWT_SurfaceLayers` platform info of a
    /// drawing surface the caller keeps locked for the duration of this call.
    unsafe fn attach_to_awt_surface(&self, surface: *mut c_void, width: f64, height: f64) -> bool;

    fn detach_from_parent(&self);

    fn set_bounds(&self, x: f64, y: f64, width: f64, height: f64);

    fn ready_for_display(&self) -> bool;

    /// `pixel_buffer` is a retained decoder buffer owned by the caller; the
    /// target retains it again if it keeps it past this call.
    // Only decoder builds (`software-decode`) produce pixel buffers.
    #[cfg_attr(not(feature = "software-decode"), allow(dead_code))]
    fn enqueue(&self, pixel_buffer: *mut c_void, pts_us: i64) -> bool;
}

pub(crate) type SharedTarget = Arc<Box<dyn PresentTarget>>;

static PRESENT_VIEWS: LazyLock<Mutex<HandleRegistry<Box<dyn PresentTarget>>>> =
    LazyLock::new(|| Mutex::new(HandleRegistry::new(MAX_PRESENT_VIEWS)));

/// Register a target and return its handle, or `0` when the table is full.
/// A rejected target is dropped (and so released) outside the registry lock.
// Builds without `software-decode` have no native view to register.
#[cfg_attr(not(feature = "software-decode"), allow(dead_code))]
pub(crate) fn register(target: Box<dyn PresentTarget>) -> u64 {
    let inserted = PRESENT_VIEWS.lock().insert(target);
    inserted.unwrap_or(0)
}

/// Resolve a live handle. Stale, destroyed and forged handles return `None`.
pub(crate) fn resolve(handle: u64) -> Option<SharedTarget> {
    PRESENT_VIEWS.lock().get(handle)
}

/// Destroy a handle once. Returns `false` for a stale or repeated destroy.
pub(crate) fn destroy(handle: u64) -> bool {
    let removed = PRESENT_VIEWS.lock().remove(handle);
    let Some(target) = removed else {
        return false;
    };
    // Reject session work bound to this handle before its native object goes.
    #[cfg(feature = "software-decode")]
    crate::presentation::close_view(handle);
    // Never release the native view while holding the registry lock: the
    // platform destroy hops to the UI thread, which may be calling in here.
    drop(target);
    true
}

/// Create a platform view and register it, or return `0` when the platform
/// has no native present path.
pub(crate) fn create_native() -> u64 {
    #[cfg(feature = "software-decode")]
    {
        let view = lumina_decode::present::create();
        if view.is_null() {
            return 0;
        }
        register(Box::new(NativeView(view as usize)))
    }
    #[cfg(not(feature = "software-decode"))]
    {
        0
    }
}

/// A retained platform view. The registry is its only owner.
#[cfg(feature = "software-decode")]
struct NativeView(usize);

#[cfg(feature = "software-decode")]
impl NativeView {
    fn ptr(&self) -> *mut c_void {
        self.0 as *mut c_void
    }
}

#[cfg(feature = "software-decode")]
impl Drop for NativeView {
    fn drop(&mut self) {
        lumina_decode::present::destroy(self.ptr());
    }
}

#[cfg(feature = "software-decode")]
impl PresentTarget for NativeView {
    unsafe fn attach_to_parent(&self, parent_view: *mut c_void) -> bool {
        lumina_decode::present::attach_to_parent(self.ptr(), parent_view)
    }

    unsafe fn attach_to_awt_surface(&self, surface: *mut c_void, width: f64, height: f64) -> bool {
        lumina_decode::present::attach_to_awt_surface(self.ptr(), surface, width, height)
    }

    fn detach_from_parent(&self) {
        lumina_decode::present::detach_from_parent(self.ptr());
    }

    fn set_bounds(&self, x: f64, y: f64, width: f64, height: f64) {
        lumina_decode::present::set_bounds(self.ptr(), x, y, width, height);
    }

    fn ready_for_display(&self) -> bool {
        lumina_decode::present::ready_for_display(self.ptr())
    }

    fn enqueue(&self, pixel_buffer: *mut c_void, pts_us: i64) -> bool {
        lumina_decode::present::enqueue_for(self.ptr(), pixel_buffer, pts_us)
    }
}

#[cfg(test)]
pub(crate) mod test_support {
    use super::*;
    use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};

    /// Stand-in for a native view that fails loudly when used after release.
    pub(crate) struct FakeView {
        pub(crate) released: Arc<AtomicBool>,
        pub(crate) calls: Arc<AtomicUsize>,
        pub(crate) panic_on_ready: bool,
    }

    impl FakeView {
        pub(crate) fn new() -> (Self, Arc<AtomicBool>, Arc<AtomicUsize>) {
            let released = Arc::new(AtomicBool::new(false));
            let calls = Arc::new(AtomicUsize::new(0));
            (
                Self {
                    released: Arc::clone(&released),
                    calls: Arc::clone(&calls),
                    panic_on_ready: false,
                },
                released,
                calls,
            )
        }

        fn touch(&self) {
            assert!(
                !self.released.load(Ordering::Acquire),
                "native view used after release"
            );
            self.calls.fetch_add(1, Ordering::Relaxed);
        }
    }

    impl Drop for FakeView {
        fn drop(&mut self) {
            assert!(
                !self.released.swap(true, Ordering::AcqRel),
                "native view released twice"
            );
        }
    }

    impl PresentTarget for FakeView {
        unsafe fn attach_to_parent(&self, parent_view: *mut c_void) -> bool {
            self.touch();
            !parent_view.is_null()
        }

        unsafe fn attach_to_awt_surface(
            &self,
            surface: *mut c_void,
            width: f64,
            height: f64,
        ) -> bool {
            self.touch();
            !surface.is_null() && width > 0.0 && height > 0.0
        }

        fn detach_from_parent(&self) {
            self.touch();
        }

        fn set_bounds(&self, _x: f64, _y: f64, _width: f64, _height: f64) {
            self.touch();
        }

        fn ready_for_display(&self) -> bool {
            self.touch();
            // Widen the window in which a racing destroy could free us.
            std::thread::yield_now();
            if self.panic_on_ready {
                panic!("fake native view failed");
            }
            true
        }

        fn enqueue(&self, _pixel_buffer: *mut c_void, _pts_us: i64) -> bool {
            self.touch();
            true
        }
    }
}

#[cfg(test)]
mod tests {
    use super::test_support::FakeView;
    use super::*;
    use std::sync::atomic::Ordering;

    #[test]
    fn destroy_is_idempotent_and_releases_exactly_once() {
        let (view, released, _) = FakeView::new();
        let handle = register(Box::new(view));
        assert_ne!(handle, 0);
        assert!(resolve(handle).is_some());
        assert!(destroy(handle));
        assert!(released.load(Ordering::Acquire));
        assert!(!destroy(handle));
        assert!(resolve(handle).is_none());
    }

    #[test]
    fn in_flight_call_outlives_destroy() {
        let (view, released, _) = FakeView::new();
        let handle = register(Box::new(view));
        let in_flight = resolve(handle).unwrap();
        assert!(destroy(handle));
        assert!(!released.load(Ordering::Acquire));
        assert!(in_flight.ready_for_display());
        drop(in_flight);
        assert!(released.load(Ordering::Acquire));
    }
}
