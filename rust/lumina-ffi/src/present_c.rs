//! C ABI for desktop JNA. These symbols must live in the cdylib crate so
//! `liblumina_ffi` exports them; the ObjC implementations stay hidden.
#![allow(clippy::not_unsafe_ptr_arg_deref)]

use std::ffi::c_void;

#[no_mangle]
pub extern "C" fn lumina_present_create() -> *mut c_void {
    #[cfg(feature = "software-decode")]
    {
        lumina_decode::present::create()
    }
    #[cfg(not(feature = "software-decode"))]
    {
        std::ptr::null_mut()
    }
}

#[no_mangle]
pub extern "C" fn lumina_present_destroy(view: *mut c_void) {
    #[cfg(feature = "software-decode")]
    {
        crate::presentation::close_view(view as usize);
        lumina_decode::present::destroy(view);
    }
    #[cfg(not(feature = "software-decode"))]
    {
        let _ = view;
    }
}

#[no_mangle]
pub extern "C" fn lumina_present_attach_to_parent(
    view: *mut c_void,
    parent_view: *mut c_void,
) -> i32 {
    #[cfg(feature = "software-decode")]
    {
        i32::from(lumina_decode::present::attach_to_parent(view, parent_view))
    }
    #[cfg(not(feature = "software-decode"))]
    {
        let _ = (view, parent_view);
        0
    }
}

#[no_mangle]
pub extern "C" fn lumina_present_attach_to_awt_surface(
    view: *mut c_void,
    surface: *mut c_void,
    width: f64,
    height: f64,
) -> i32 {
    #[cfg(feature = "software-decode")]
    {
        i32::from(lumina_decode::present::attach_to_awt_surface(
            view, surface, width, height,
        ))
    }
    #[cfg(not(feature = "software-decode"))]
    {
        let _ = (view, surface, width, height);
        0
    }
}

#[no_mangle]
pub extern "C" fn lumina_present_ready_for_display(view: *mut c_void) -> i32 {
    #[cfg(feature = "software-decode")]
    {
        i32::from(lumina_decode::present::ready_for_display(view))
    }
    #[cfg(not(feature = "software-decode"))]
    {
        let _ = view;
        0
    }
}

#[no_mangle]
pub extern "C" fn lumina_present_detach_from_parent(view: *mut c_void) {
    #[cfg(feature = "software-decode")]
    {
        lumina_decode::present::detach_from_parent(view);
    }
    #[cfg(not(feature = "software-decode"))]
    {
        let _ = view;
    }
}

#[no_mangle]
pub extern "C" fn lumina_present_set_bounds(
    view: *mut c_void,
    x: f64,
    y: f64,
    width: f64,
    height: f64,
) {
    #[cfg(feature = "software-decode")]
    {
        lumina_decode::present::set_bounds(view, x, y, width, height);
    }
    #[cfg(not(feature = "software-decode"))]
    {
        let _ = (view, x, y, width, height);
    }
}

#[no_mangle]
pub extern "C" fn lumina_present_set_active(view: *mut c_void) {
    #[cfg(feature = "software-decode")]
    {
        if view.is_null() {
            crate::presentation::detach_current();
        } else {
            crate::presentation::attach_current(view as usize);
        }
    }
    #[cfg(not(feature = "software-decode"))]
    {
        let _ = view;
    }
}

#[no_mangle]
pub extern "C" fn lumina_present_is_active() -> i32 {
    #[cfg(feature = "software-decode")]
    {
        let active = crate::ENGINE
            .lock()
            .current_session()
            .is_some_and(|session| crate::presentation::has_surface(&session));
        i32::from(active)
    }
    #[cfg(not(feature = "software-decode"))]
    {
        0
    }
}

#[no_mangle]
pub extern "C" fn lumina_present_enqueue(pixel_buffer: *mut c_void, pts_us: i64) -> i32 {
    #[cfg(feature = "software-decode")]
    {
        i32::from(crate::presentation::enqueue_current(pixel_buffer, pts_us))
    }
    #[cfg(not(feature = "software-decode"))]
    {
        let _ = (pixel_buffer, pts_us);
        0
    }
}
