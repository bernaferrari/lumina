//! Native AVSampleBufferDisplayLayer present target.

#![allow(clippy::not_unsafe_ptr_arg_deref)]

use std::ffi::c_void;

#[cfg(all(feature = "videotoolbox", target_os = "macos"))]
mod ffi {
    use std::ffi::c_void;

    unsafe extern "C" {
        pub fn lumina_present_impl_create() -> *mut c_void;
        pub fn lumina_present_impl_destroy(view: *mut c_void);
        pub fn lumina_present_impl_attach_to_parent(
            view: *mut c_void,
            parent_view: *mut c_void,
        ) -> i32;
        pub fn lumina_present_impl_detach_from_parent(view: *mut c_void);
        pub fn lumina_present_impl_set_bounds(
            view: *mut c_void,
            x: f64,
            y: f64,
            width: f64,
            height: f64,
        );
        pub fn lumina_present_impl_set_active(view: *mut c_void);
        pub fn lumina_present_impl_is_active() -> i32;
        pub fn lumina_present_impl_enqueue(pixel_buffer: *mut c_void, pts_us: i64) -> i32;
    }
}

/// Create a native present view. Returns null when the platform has no GPU present path.
pub fn create() -> *mut c_void {
    #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
    {
        unsafe { ffi::lumina_present_impl_create() }
    }
    #[cfg(not(all(feature = "videotoolbox", target_os = "macos")))]
    {
        std::ptr::null_mut()
    }
}

pub fn destroy(view: *mut c_void) {
    #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
    {
        if !view.is_null() {
            unsafe { ffi::lumina_present_impl_destroy(view) };
        }
    }
    #[cfg(not(all(feature = "videotoolbox", target_os = "macos")))]
    {
        let _ = view;
    }
}

pub fn attach_to_parent(view: *mut c_void, parent_view: *mut c_void) -> bool {
    #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
    {
        if view.is_null() || parent_view.is_null() {
            return false;
        }
        unsafe { ffi::lumina_present_impl_attach_to_parent(view, parent_view) != 0 }
    }
    #[cfg(not(all(feature = "videotoolbox", target_os = "macos")))]
    {
        let _ = (view, parent_view);
        false
    }
}

pub fn detach_from_parent(view: *mut c_void) {
    #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
    {
        if !view.is_null() {
            unsafe { ffi::lumina_present_impl_detach_from_parent(view) };
        }
    }
    #[cfg(not(all(feature = "videotoolbox", target_os = "macos")))]
    {
        let _ = view;
    }
}

pub fn set_bounds(view: *mut c_void, x: f64, y: f64, width: f64, height: f64) {
    #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
    {
        if !view.is_null() {
            unsafe { ffi::lumina_present_impl_set_bounds(view, x, y, width, height) };
        }
    }
    #[cfg(not(all(feature = "videotoolbox", target_os = "macos")))]
    {
        let _ = (view, x, y, width, height);
    }
}

pub fn set_active(view: *mut c_void) {
    #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
    {
        unsafe { ffi::lumina_present_impl_set_active(view) };
    }
    #[cfg(not(all(feature = "videotoolbox", target_os = "macos")))]
    {
        let _ = view;
    }
}

pub fn clear_active() {
    #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
    {
        unsafe { ffi::lumina_present_impl_set_active(std::ptr::null_mut()) };
    }
}

pub fn is_active() -> bool {
    #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
    {
        unsafe { ffi::lumina_present_impl_is_active() != 0 }
    }
    #[cfg(not(all(feature = "videotoolbox", target_os = "macos")))]
    {
        false
    }
}

/// Enqueue a retained CVPixelBuffer. The caller still owns the buffer.
pub fn enqueue(pixel_buffer: *mut c_void, pts_us: i64) -> bool {
    #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
    {
        if pixel_buffer.is_null() {
            return false;
        }
        unsafe { ffi::lumina_present_impl_enqueue(pixel_buffer, pts_us) != 0 }
    }
    #[cfg(not(all(feature = "videotoolbox", target_os = "macos")))]
    {
        let _ = (pixel_buffer, pts_us);
        false
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn inactive_without_attach() {
        clear_active();
        assert!(!is_active());
        assert!(!enqueue(std::ptr::null_mut(), 0));
    }
}
