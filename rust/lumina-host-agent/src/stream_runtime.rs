use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};

use lumina_encode::yuv::ColorMatrix;

#[derive(Debug)]
pub struct StreamRuntimeConfig {
    keyframe_requested: AtomicBool,
    max_width: AtomicU32,
    max_height: AtomicU32,
    bitrate_kbps: AtomicU32,
    max_fps: AtomicU32,
    color_space: std::sync::atomic::AtomicU8,
}

impl StreamRuntimeConfig {
    pub fn new(
        max_width: u32,
        max_height: u32,
        bitrate_kbps: u32,
        max_fps: u32,
        color_space: &str,
    ) -> Self {
        let matrix = if color_space.eq_ignore_ascii_case("DISPLAY_P3") {
            1u8
        } else {
            0u8
        };
        Self {
            keyframe_requested: AtomicBool::new(true),
            max_width: AtomicU32::new(max_width),
            max_height: AtomicU32::new(max_height),
            bitrate_kbps: AtomicU32::new(bitrate_kbps),
            max_fps: AtomicU32::new(max_fps),
            color_space: std::sync::atomic::AtomicU8::new(matrix),
        }
    }

    /// A new viewer needs a decoder entry point even when the desktop is static.
    pub fn request_keyframe(&self) {
        self.keyframe_requested.store(true, Ordering::Release);
    }

    pub fn take_keyframe_request(&self) -> bool {
        self.keyframe_requested.swap(false, Ordering::AcqRel)
    }

    pub fn apply(
        &self,
        max_width: u32,
        max_height: u32,
        bitrate_kbps: u32,
        max_fps: u32,
        color_space: &str,
    ) {
        self.max_width.store(max_width.max(320), Ordering::SeqCst);
        self.max_height.store(max_height.max(240), Ordering::SeqCst);
        self.bitrate_kbps
            .store(bitrate_kbps.max(1_000), Ordering::SeqCst);
        self.max_fps.store(max_fps.max(1), Ordering::SeqCst);
        let matrix = if color_space.eq_ignore_ascii_case("DISPLAY_P3") {
            1u8
        } else {
            0u8
        };
        self.color_space.store(matrix, Ordering::SeqCst);
    }

    pub fn snapshot(&self) -> (u32, u32, u32, u32, ColorMatrix) {
        let matrix = if self.color_space.load(Ordering::SeqCst) == 1 {
            ColorMatrix::DisplayP3
        } else {
            ColorMatrix::Bt709
        };
        (
            self.max_width.load(Ordering::SeqCst),
            self.max_height.load(Ordering::SeqCst),
            self.bitrate_kbps.load(Ordering::SeqCst),
            self.max_fps.load(Ordering::SeqCst),
            matrix,
        )
    }
}
