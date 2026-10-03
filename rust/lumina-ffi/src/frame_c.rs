//! Session-owned pixels for the desktop Compose renderer. Frame callbacks stay
//! small; RGBA travels directly into Skia's native backing store, not JVM arrays.

use std::ffi::c_void;

#[no_mangle]
pub extern "C" fn lumina_frames_enable(generation: u64) -> i32 {
    #[cfg(feature = "software-decode")]
    {
        let mut registry = crate::ENGINE.lock();
        let Some(session) = registry.session_by_generation(generation) else {
            return 0;
        };
        i32::from(
            registry
                .with_session_mut(&session, |state| {
                    state.native_frame_delivery = true;
                })
                .is_some(),
        )
    }
    #[cfg(not(feature = "software-decode"))]
    {
        let _ = generation;
        0
    }
}

/// Copy a complete current frame belonging to this exact owner.
///
/// # Safety
/// `destination` must point to a writable allocation of at least `capacity`
/// bytes that remains alive for this call. No pointer is retained.
/// The destination must not overlap the session's source pixel allocation.
#[no_mangle]
pub unsafe extern "C" fn lumina_frames_copy(
    generation: u64,
    width: u32,
    height: u32,
    minimum_timestamp_us: u64,
    destination: *mut c_void,
    capacity: usize,
) -> i32 {
    #[cfg(feature = "software-decode")]
    {
        if destination.is_null() || width == 0 || height == 0 {
            return 0;
        }
        let Some(bytes) = (width as usize)
            .checked_mul(height as usize)
            .and_then(|n| n.checked_mul(4))
        else {
            return 0;
        };
        if bytes > capacity || bytes > 128 * 1024 * 1024 {
            return 0;
        }
        let frame = {
            let registry = crate::ENGINE.lock();
            let Some(session) = registry.session_by_generation(generation) else {
                return 0;
            };
            registry
                .with_session(&session, |state| state.last_frame.clone())
                .flatten()
        };
        let Some(frame) = frame else {
            return 0;
        };
        if frame.width != width
            || frame.height != height
            || frame.timestamp_us < minimum_timestamp_us
        {
            return 0;
        }
        let Ok(pixels) =
            lumina_core::frame_layout::PackedRgba::new(width, height, frame.stride, &frame.data)
        else {
            return 0;
        };
        // The Arc keeps the exact checked source plane alive after unlocking the engine.
        i32::from(unsafe { pixels.copy_to_raw(destination.cast(), capacity) })
    }
    #[cfg(not(feature = "software-decode"))]
    {
        let _ = (
            generation,
            width,
            height,
            minimum_timestamp_us,
            destination,
            capacity,
        );
        0
    }
}

#[cfg(all(test, feature = "software-decode"))]
mod tests {
    use super::*;
    use crate::session_api::NativeViewerSession;
    use crate::types::LuminaVideoFrame;

    #[test]
    fn native_pixels_follow_exact_owner_and_reject_stale_or_incomplete_copies() {
        let _guard = crate::engine::lock_engine_tests();
        let first = NativeViewerSession::open("pixels-first".into(), None, "{}".into()).unwrap();
        let second = NativeViewerSession::open("pixels-second".into(), None, "{}".into()).unwrap();
        assert_eq!(lumina_frames_enable(first.generation()), 1);
        assert_eq!(lumina_frames_enable(second.generation()), 1);
        let mut registry = crate::ENGINE.lock();
        for (session, color) in [(&first, 17), (&second, 29)] {
            let lease = registry
                .session_by_generation(session.generation())
                .unwrap();
            assert!(registry
                .with_session_mut(&lease, |state| {
                    state.last_frame = Some(std::sync::Arc::new(LuminaVideoFrame {
                        width: 2,
                        height: 2,
                        timestamp_us: 42,
                        data: vec![color; 16],
                        stride: 8,
                    }));
                })
                .is_some());
        }
        drop(registry);
        second.activate().unwrap();
        let mut pixels = vec![0u8; 16];
        let copy = |generation, width, timestamp, pixels: &mut Vec<u8>, capacity| unsafe {
            lumina_frames_copy(
                generation,
                width,
                2,
                timestamp,
                pixels.as_mut_ptr().cast(),
                capacity,
            )
        };
        assert_eq!(copy(first.generation(), 2, 42, &mut pixels, 16), 1);
        assert_eq!(pixels, vec![17; 16]);
        assert_eq!(copy(second.generation(), 2, 42, &mut pixels, 16), 1);
        assert_eq!(pixels, vec![29; 16]);
        for (width, timestamp, capacity) in [(2, 43, 16), (3, 42, 16), (2, 42, 15)] {
            assert_eq!(
                copy(first.generation(), width, timestamp, &mut pixels, capacity),
                0
            );
            assert_eq!(pixels, vec![29; 16]);
        }
        first.disconnect().unwrap();
        assert_eq!(lumina_frames_enable(first.generation()), 0);
        assert_eq!(copy(first.generation(), 2, 42, &mut pixels, 16), 0);
        assert_eq!(copy(second.generation(), 2, 42, &mut pixels, 16), 1);
        second.disconnect().unwrap();
    }
}
