//! C ABI for desktop JNA. These symbols must live in the cdylib crate so
//! `liblumina_ffi` exports them; the ObjC implementations stay hidden.
//!
//! A view is named by a Rust-owned registry handle, never by its native
//! pointer (see [`crate::present_views`]). Stale or destroyed handles are
//! harmless no-ops, so a UI-thread destroy cannot free a view an IO thread is
//! still querying. Every export stops panics at the boundary.
//!
//! Status codes for `i32` exports:
//! * [`LUMINA_PRESENT_OK`] (`1`): the operation ran (or the view is ready).
//! * [`LUMINA_PRESENT_REJECTED`] (`0`): unknown/stale handle, invalid
//!   argument, or "not ready".
//! * [`FFI_PANICKED`] (`-1`): Rust panicked; nothing unwound into the caller.

use std::ffi::c_void;

use lumina_core::ffi_boundary::{FFI_PANICKED, catch_panic};

use crate::present_views;

pub const LUMINA_PRESENT_OK: i32 = 1;
pub const LUMINA_PRESENT_REJECTED: i32 = 0;

fn status(accepted: bool) -> i32 {
    if accepted {
        LUMINA_PRESENT_OK
    } else {
        LUMINA_PRESENT_REJECTED
    }
}

/// Run `operation` against a live view, or reject a stale handle.
fn with_view(
    export: &'static str,
    view: u64,
    operation: impl FnOnce(&dyn present_views::PresentTarget) -> bool,
) -> i32 {
    catch_panic(export, FFI_PANICKED, || {
        let Some(target) = present_views::resolve(view) else {
            return LUMINA_PRESENT_REJECTED;
        };
        status(operation(target.as_ref().as_ref()))
    })
}

/// Create a native view and return its handle, or `0` when the platform has
/// no GPU present path (or on failure).
#[unsafe(no_mangle)]
pub extern "C" fn lumina_present_create() -> u64 {
    catch_panic("lumina_present_create", 0, present_views::create_native)
}

/// Release a view. Returns `1` the first time, `0` for a repeated or stale
/// handle, so destroying twice is safe.
#[unsafe(no_mangle)]
pub extern "C" fn lumina_present_destroy(view: u64) -> i32 {
    catch_panic("lumina_present_destroy", FFI_PANICKED, || {
        status(present_views::destroy(view))
    })
}

/// Host the view inside a platform parent view.
///
/// # Safety
/// `parent_view` must be null or a live `NSView`/`UIView` pointer that the
/// caller keeps alive until this call returns. It is not retained by Rust.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn lumina_present_attach_to_parent(
    view: u64,
    parent_view: *mut c_void,
) -> i32 {
    if parent_view.is_null() {
        return LUMINA_PRESENT_REJECTED;
    }
    with_view("lumina_present_attach_to_parent", view, |target| {
        // SAFETY: the caller guarantees `parent_view` is live for this call.
        unsafe { target.attach_to_parent(parent_view) }
    })
}

/// Install the view's layer into a locked JAWT drawing surface.
///
/// # Safety
/// `surface` must be null or the macOS `JAWT_SurfaceLayers` platform info of
/// a drawing surface the caller keeps locked until this call returns.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn lumina_present_attach_to_awt_surface(
    view: u64,
    surface: *mut c_void,
    width: f64,
    height: f64,
) -> i32 {
    if surface.is_null() || !(width > 0.0 && height > 0.0) {
        return LUMINA_PRESENT_REJECTED;
    }
    with_view("lumina_present_attach_to_awt_surface", view, |target| {
        // SAFETY: the caller keeps the drawing surface locked for this call.
        unsafe { target.attach_to_awt_surface(surface, width, height) }
    })
}

/// `1` once the attached view has a frame ready for display; `0` otherwise,
/// including after the view was destroyed.
#[unsafe(no_mangle)]
pub extern "C" fn lumina_present_ready_for_display(view: u64) -> i32 {
    with_view("lumina_present_ready_for_display", view, |target| {
        target.ready_for_display()
    })
}

#[unsafe(no_mangle)]
pub extern "C" fn lumina_present_detach_from_parent(view: u64) -> i32 {
    with_view("lumina_present_detach_from_parent", view, |target| {
        target.detach_from_parent();
        true
    })
}

#[unsafe(no_mangle)]
pub extern "C" fn lumina_present_set_bounds(
    view: u64,
    x: f64,
    y: f64,
    width: f64,
    height: f64,
) -> i32 {
    with_view("lumina_present_set_bounds", view, |target| {
        target.set_bounds(x, y, width, height);
        true
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::present_views::test_support::FakeView;
    use std::sync::Arc;
    use std::sync::atomic::Ordering;

    #[test]
    fn stale_and_forged_handles_are_harmless_no_ops() {
        for handle in [0, 1, u64::MAX, 0xdead_beef_0000_0001] {
            assert_eq!(lumina_present_ready_for_display(handle), 0);
            assert_eq!(lumina_present_detach_from_parent(handle), 0);
            assert_eq!(lumina_present_set_bounds(handle, 0.0, 0.0, 1.0, 1.0), 0);
            assert_eq!(lumina_present_destroy(handle), 0);
            let mut marker = 0u8;
            let parent = (&mut marker as *mut u8).cast();
            assert_eq!(
                unsafe { lumina_present_attach_to_parent(handle, parent) },
                0
            );
            assert_eq!(
                unsafe { lumina_present_attach_to_awt_surface(handle, parent, 1.0, 1.0) },
                0
            );
        }
    }

    #[test]
    fn exports_reach_a_live_view_and_destroy_twice_is_safe() {
        let (view, released, calls) = FakeView::new();
        let handle = present_views::register(Box::new(view));
        let mut marker = 0u8;
        let pointer = (&mut marker as *mut u8).cast();
        assert_eq!(lumina_present_ready_for_display(handle), 1);
        assert_eq!(lumina_present_set_bounds(handle, 0.0, 0.0, 4.0, 3.0), 1);
        assert_eq!(
            unsafe { lumina_present_attach_to_parent(handle, pointer) },
            1
        );
        assert_eq!(
            unsafe { lumina_present_attach_to_awt_surface(handle, pointer, 4.0, 3.0) },
            1
        );
        // Invalid arguments are rejected before the view is touched.
        assert_eq!(
            unsafe { lumina_present_attach_to_parent(handle, std::ptr::null_mut()) },
            0
        );
        assert_eq!(
            unsafe { lumina_present_attach_to_awt_surface(handle, pointer, 0.0, 3.0) },
            0
        );
        assert_eq!(lumina_present_detach_from_parent(handle), 1);
        assert_eq!(calls.load(Ordering::Relaxed), 5);
        assert_eq!(lumina_present_destroy(handle), 1);
        assert!(released.load(Ordering::Acquire));
        assert_eq!(lumina_present_destroy(handle), 0);
        assert_eq!(lumina_present_ready_for_display(handle), 0);
        assert_eq!(calls.load(Ordering::Relaxed), 5);
    }

    #[test]
    fn panicking_view_reports_an_error_code_instead_of_unwinding() {
        let (mut view, released, _) = FakeView::new();
        view.panic_on_ready = true;
        let handle = present_views::register(Box::new(view));
        assert_eq!(lumina_present_ready_for_display(handle), FFI_PANICKED);
        // The handle stays valid and destroyable after a panic.
        assert_eq!(lumina_present_set_bounds(handle, 0.0, 0.0, 1.0, 1.0), 1);
        assert_eq!(lumina_present_destroy(handle), 1);
        assert!(released.load(Ordering::Acquire));
    }

    /// The desktop UI destroys a view on its thread while an IO coroutine may
    /// still be polling readiness. Neither order may touch a released view.
    #[test]
    fn racing_ready_and_destroy_never_uses_a_released_view() {
        for _ in 0..100 {
            let (view, released, _) = FakeView::new();
            let handle = present_views::register(Box::new(view));
            let start = Arc::new(std::sync::Barrier::new(6));
            let mut workers = Vec::new();
            for _ in 0..4 {
                let start = Arc::clone(&start);
                workers.push(std::thread::spawn(move || {
                    start.wait();
                    let mut ready = 0;
                    for _ in 0..32 {
                        match lumina_present_ready_for_display(handle) {
                            1 => ready += 1,
                            0 => {}
                            other => panic!("unexpected status {other}"),
                        }
                    }
                    ready
                }));
            }
            let destroyers: Vec<_> = (0..2)
                .map(|_| {
                    let start = Arc::clone(&start);
                    std::thread::spawn(move || {
                        start.wait();
                        lumina_present_destroy(handle)
                    })
                })
                .collect();
            for worker in workers {
                worker
                    .join()
                    .expect("ready poller observed a released view");
            }
            let destroyed: i32 = destroyers
                .into_iter()
                .map(|destroyer| destroyer.join().unwrap())
                .sum();
            assert_eq!(destroyed, 1, "exactly one destroy wins");
            assert!(released.load(Ordering::Acquire));
            assert_eq!(lumina_present_ready_for_display(handle), 0);
        }
    }
}
