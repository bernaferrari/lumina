//! Session-owned pixels for the desktop Compose renderer. Frame callbacks stay
//! small; RGBA travels directly into Skia's native backing store, not JVM arrays.

use std::ffi::c_void;

use lumina_core::ffi_boundary::{FFI_PANICKED, catch_panic};

/// Opt this session into native frame delivery. Returns `1` on success, `0`
/// for an unknown session and `-1` if Rust panicked.
#[unsafe(no_mangle)]
pub extern "C" fn lumina_frames_enable(generation: u64) -> i32 {
    catch_panic("lumina_frames_enable", FFI_PANICKED, || {
        frames_enable(generation)
    })
}

fn frames_enable(generation: u64) -> i32 {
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

/// Copy a complete current frame belonging to this exact owner, returning the
/// timestamp of the pixels copied rather than the caller's minimum timestamp.
///
/// # Safety
/// `destination` must point to a writable allocation of at least `capacity`
/// bytes that remains alive for this call. No pointer is retained.
/// The destination must not overlap the session's source pixel allocation.
/// `out_timestamp_us` must point to an aligned writable `u64`, must not overlap
/// `destination`, and remains unchanged if this call fails.
///
/// Returns `1` after a copy, `0` when no matching frame is available and `-1`
/// if Rust panicked (no partial result is reported in that case).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn lumina_frames_copy_with_timestamp(
    generation: u64,
    width: u32,
    height: u32,
    minimum_timestamp_us: u64,
    destination: *mut c_void,
    capacity: usize,
    out_timestamp_us: *mut u64,
) -> i32 {
    catch_panic("lumina_frames_copy_with_timestamp", FFI_PANICKED, || {
        // SAFETY: forwarded verbatim; the caller upholds this function's contract.
        unsafe {
            frames_copy_with_timestamp(
                generation,
                width,
                height,
                minimum_timestamp_us,
                destination,
                capacity,
                out_timestamp_us,
            )
        }
    })
}

/// # Safety
/// Same contract as [`lumina_frames_copy_with_timestamp`].
unsafe fn frames_copy_with_timestamp(
    generation: u64,
    width: u32,
    height: u32,
    minimum_timestamp_us: u64,
    destination: *mut c_void,
    capacity: usize,
    out_timestamp_us: *mut u64,
) -> i32 {
    #[cfg(feature = "software-decode")]
    {
        if destination.is_null() || out_timestamp_us.is_null() || width == 0 || height == 0 {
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
        if !unsafe { pixels.copy_to_raw(destination.cast(), capacity) } {
            return 0;
        }
        // Pixels and metadata come from the same retained Arc, even if frame
        // callbacks coalesced and the caller supplied an older notice.
        unsafe { out_timestamp_us.write(frame.timestamp_us) };
        1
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
            out_timestamp_us,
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
            assert!(
                registry
                    .with_session_mut(&lease, |state| {
                        state.last_frame = Some(std::sync::Arc::new(LuminaVideoFrame {
                            width: 2,
                            height: 2,
                            timestamp_us: 42,
                            data: vec![color; 16],
                            stride: 8,
                        }));
                    })
                    .is_some()
            );
        }
        drop(registry);
        second.activate().unwrap();
        let mut pixels = vec![0u8; 16];
        let copy = |generation, width, timestamp, pixels: &mut Vec<u8>, capacity| unsafe {
            lumina_frames_copy_with_timestamp(
                generation,
                width,
                2,
                timestamp,
                pixels.as_mut_ptr().cast(),
                capacity,
                &mut 0,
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

    #[test]
    fn native_pixel_copy_returns_actual_retained_frame_timestamp() {
        let _guard = crate::engine::lock_engine_tests();
        let owner =
            NativeViewerSession::open("pixels-provenance".into(), None, "{}".into()).unwrap();
        {
            let mut registry = crate::ENGINE.lock();
            let lease = registry.session_by_generation(owner.generation()).unwrap();
            assert!(
                registry
                    .with_session_mut(&lease, |state| {
                        state.last_frame = Some(std::sync::Arc::new(LuminaVideoFrame {
                            width: 2,
                            height: 2,
                            timestamp_us: 42,
                            data: vec![42; 16],
                            stride: 8,
                        }));
                    })
                    .is_some()
            );
        }
        let mut pixels = [17u8; 16];
        let mut actual_timestamp = 99;
        let copy = |generation,
                    width,
                    minimum,
                    capacity,
                    pixels: &mut [u8; 16],
                    timestamp: &mut u64| unsafe {
            lumina_frames_copy_with_timestamp(
                generation,
                width,
                2,
                minimum,
                pixels.as_mut_ptr().cast(),
                capacity,
                timestamp,
            )
        };
        assert_eq!(
            copy(
                owner.generation(),
                2,
                41,
                16,
                &mut pixels,
                &mut actual_timestamp
            ),
            1
        );
        assert_eq!(pixels, [42; 16]);
        assert_eq!(
            actual_timestamp, 42,
            "newer copied pixels must not inherit the older notice timestamp"
        );
        for (generation, width, minimum, capacity) in [
            (owner.generation(), 2, 43, 16),
            (owner.generation(), 3, 41, 16),
            (owner.generation(), 2, 41, 15),
            (u64::MAX, 2, 41, 16),
        ] {
            pixels.fill(17);
            actual_timestamp = 99;
            assert_eq!(
                copy(
                    generation,
                    width,
                    minimum,
                    capacity,
                    &mut pixels,
                    &mut actual_timestamp
                ),
                0
            );
            assert_eq!(pixels, [17; 16]);
            assert_eq!(actual_timestamp, 99);
        }
        assert_eq!(
            unsafe {
                lumina_frames_copy_with_timestamp(
                    owner.generation(),
                    2,
                    2,
                    41,
                    pixels.as_mut_ptr().cast(),
                    16,
                    std::ptr::null_mut(),
                )
            },
            0
        );
        assert_eq!(pixels, [17; 16]);
        assert_eq!(
            unsafe {
                lumina_frames_copy_with_timestamp(
                    owner.generation(),
                    2,
                    2,
                    41,
                    std::ptr::null_mut(),
                    16,
                    &mut actual_timestamp,
                )
            },
            0
        );
        assert_eq!(actual_timestamp, 99);
        assert_eq!(
            copy(
                owner.generation(),
                2,
                42,
                16,
                &mut pixels,
                &mut actual_timestamp
            ),
            1
        );
        assert_eq!(actual_timestamp, 42);
        {
            let mut registry = crate::ENGINE.lock();
            let lease = registry.session_by_generation(owner.generation()).unwrap();
            assert!(
                registry
                    .with_session_mut(&lease, |state| {
                        state.last_frame = Some(std::sync::Arc::new(LuminaVideoFrame {
                            width: 2,
                            height: 2,
                            timestamp_us: 42,
                            data: vec![42; 15],
                            stride: 8,
                        }));
                    })
                    .is_some()
            );
        }
        pixels.fill(17);
        actual_timestamp = 99;
        assert_eq!(
            copy(
                owner.generation(),
                2,
                41,
                16,
                &mut pixels,
                &mut actual_timestamp
            ),
            0
        );
        assert_eq!(pixels, [17; 16]);
        assert_eq!(actual_timestamp, 99);
        owner.disconnect().unwrap();
        assert_eq!(
            copy(
                owner.generation(),
                2,
                41,
                16,
                &mut pixels,
                &mut actual_timestamp
            ),
            0
        );
        assert_eq!(pixels, [17; 16]);
        assert_eq!(actual_timestamp, 99);
    }
}
