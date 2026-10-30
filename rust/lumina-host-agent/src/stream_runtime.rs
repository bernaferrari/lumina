use std::sync::atomic::{AtomicBool, Ordering};

use lumina_core::stream_settings::{StreamSettings, StreamSettingsStore};
use lumina_encode::yuv::ColorMatrix;

#[derive(Debug)]
pub struct StreamRuntimeConfig {
    keyframe_requested: AtomicBool,
    settings: StreamSettingsStore,
    viewer_limit: Option<StreamSettings>,
}

impl StreamRuntimeConfig {
    pub fn new(
        max_width: u32,
        max_height: u32,
        bitrate_kbps: u32,
        max_fps: u32,
        _color_space: &str,
    ) -> Self {
        Self {
            viewer_limit: None,
            keyframe_requested: AtomicBool::new(true),
            settings: StreamSettingsStore::new(StreamSettings::new(
                max_width,
                max_height,
                bitrate_kbps,
                max_fps,
            )),
        }
    }

    pub fn viewer(width: u32, height: u32, bitrate: u32, fps: u32) -> Self {
        let mut config = Self::new(width, height, bitrate, fps, "SRGB");
        config.viewer_limit = Some(config.settings.snapshot());
        config
    }
    pub fn viewer_owned(&self) -> bool {
        self.viewer_limit.is_some()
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
        _color_space: &str,
    ) {
        let (max_width, max_height, bitrate_kbps, max_fps) = if let Some(limit) = self.viewer_limit
        {
            let (width, height, bitrate, fps) = limit.values();
            (
                max_width.min(width),
                max_height.min(height),
                bitrate_kbps.min(bitrate),
                max_fps.min(fps),
            )
        } else {
            (max_width, max_height, bitrate_kbps, max_fps)
        };
        self.settings.apply(StreamSettings::new(
            max_width,
            max_height,
            bitrate_kbps,
            max_fps,
        ));
    }

    pub fn snapshot(&self) -> (u32, u32, u32, u32, ColorMatrix) {
        let (width, height, bitrate, fps) = self.settings.snapshot().values();
        (
            width,
            height,
            bitrate,
            fps,
            // Runtime updates must not switch to unverified capture primaries.
            ColorMatrix::Bt709,
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use lumina_encode::yuv::ColorMatrix;
    use parking_lot::Mutex;
    use std::sync::Arc;
    use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
    use std::time::Duration;

    #[test]
    fn viewer_quality_stays_inside_its_grant_and_never_changes_another_viewer() {
        let normal = StreamRuntimeConfig::viewer(1920, 1080, 12000, 60);
        let limited = StreamRuntimeConfig::viewer(1280, 720, 2000, 30);
        limited.apply(3840, 2160, 50000, 144, "SRGB");
        assert_eq!(
            limited.snapshot(),
            (1280, 720, 2000, 30, ColorMatrix::Bt709)
        );
        limited.apply(640, 360, 1000, 10, "SRGB");
        assert_eq!(limited.snapshot(), (640, 360, 1000, 10, ColorMatrix::Bt709));
        assert_eq!(
            normal.snapshot(),
            (1920, 1080, 12000, 60, ColorMatrix::Bt709)
        );
        limited.request_keyframe();
        assert!(limited.take_keyframe_request());
        assert!(normal.take_keyframe_request());
        assert!(!normal.take_keyframe_request());
        limited.request_keyframe();
        assert!(!normal.take_keyframe_request());
    }

    #[test]
    fn new_snapshot_validates_settings_like_apply() {
        let config = StreamRuntimeConfig::new(100, 50, 0, 0, "DISPLAY_P3");
        assert_eq!(config.snapshot(), (320, 240, 1000, 1, ColorMatrix::Bt709));
        let config = StreamRuntimeConfig::new(1920, 1080, 8000, 60, "bt709");
        assert_eq!(
            config.snapshot(),
            (1920, 1080, 8000, 60, ColorMatrix::Bt709)
        );
        // Unsupported wide color requests retain the supported SDR pipeline.
        let config = StreamRuntimeConfig::new(640, 360, 1000, 30, "display_p3");
        assert_eq!(config.snapshot(), (640, 360, 1000, 30, ColorMatrix::Bt709));
    }

    #[test]
    fn apply_clamps_floors_and_updates_the_snapshot() {
        let config = StreamRuntimeConfig::new(640, 360, 1000, 30, "bt709");
        for (max_width, max_height, bitrate_kbps, max_fps, color_space, expected) in [
            (
                100u32,
                50u32,
                0u32,
                0u32,
                "bt709",
                (320u32, 240u32, 1000u32, 1u32, ColorMatrix::Bt709),
            ),
            (
                320,
                240,
                1000,
                1,
                "display_p3",
                (320, 240, 1000, 1, ColorMatrix::Bt709),
            ),
            (
                3840,
                2160,
                50000,
                144,
                "DISPLAY_P3",
                (3840, 2160, 50000, 144, ColorMatrix::Bt709),
            ),
            (
                1920,
                1080,
                8000,
                60,
                "srgb",
                (1920, 1080, 8000, 60, ColorMatrix::Bt709),
            ),
        ] {
            config.apply(max_width, max_height, bitrate_kbps, max_fps, color_space);
            assert_eq!(
                config.snapshot(),
                expected,
                "apply({max_width}, {max_height}, {bitrate_kbps}, {max_fps}, {color_space})"
            );
        }
    }

    #[test]
    fn keyframe_request_is_edge_triggered() {
        let config = StreamRuntimeConfig::new(640, 360, 1000, 30, "bt709");
        // A fresh config arms one keyframe so a new viewer can join a static
        // desktop; taking it clears the request until someone re-arms it.
        assert!(config.take_keyframe_request());
        assert!(!config.take_keyframe_request());
        assert!(!config.take_keyframe_request());
        config.request_keyframe();
        assert!(config.take_keyframe_request());
        assert!(!config.take_keyframe_request());
    }

    /// std::thread stress (no tokio): requesters race takers and appliers.
    /// Invariants after joining: the number of granted keyframes never
    /// exceeds the number of requests plus the initial arm (no phantom
    /// requests), and every snapshot field holds a value some applier wrote
    /// (a snapshot must be one complete request).
    #[test]
    fn concurrent_request_take_and_apply_stay_consistent() {
        let config = Arc::new(StreamRuntimeConfig::new(1280, 720, 4000, 30, "bt709"));
        let requests = Arc::new(AtomicUsize::new(0));
        let granted = Arc::new(AtomicUsize::new(0));
        type AppliedSnapshots = Arc<Mutex<Vec<(u32, u32, u32, u32)>>>;
        let applied: AppliedSnapshots = Arc::new(Mutex::new(Vec::new()));
        let stop = Arc::new(AtomicBool::new(false));

        let mut threads = Vec::new();
        for _ in 0..3 {
            let config = Arc::clone(&config);
            let requests = Arc::clone(&requests);
            let stop = Arc::clone(&stop);
            threads.push(std::thread::spawn(move || {
                while !stop.load(Ordering::Relaxed) {
                    config.request_keyframe();
                    requests.fetch_add(1, Ordering::Relaxed);
                }
            }));
        }
        for _ in 0..3 {
            let config = Arc::clone(&config);
            let granted = Arc::clone(&granted);
            let stop = Arc::clone(&stop);
            threads.push(std::thread::spawn(move || {
                while !stop.load(Ordering::Relaxed) {
                    if config.take_keyframe_request() {
                        granted.fetch_add(1, Ordering::Relaxed);
                    }
                }
            }));
        }
        for worker in 0..2u32 {
            let config = Arc::clone(&config);
            let applied = Arc::clone(&applied);
            let stop = Arc::clone(&stop);
            threads.push(std::thread::spawn(move || {
                let values = if worker == 0 {
                    (1920u32, 1080u32, 8000u32, 60u32, "display_p3")
                } else {
                    (640u32, 360u32, 1000u32, 15u32, "bt709")
                };
                while !stop.load(Ordering::Relaxed) {
                    config.apply(values.0, values.1, values.2, values.3, values.4);
                    applied
                        .lock()
                        .push((values.0, values.1, values.2, values.3));
                }
            }));
        }

        std::thread::sleep(Duration::from_millis(300));
        stop.store(true, Ordering::Relaxed);
        for thread in threads {
            thread.join().expect("stress thread panicked");
        }

        let final_take = config.take_keyframe_request();
        let total_granted = granted.load(Ordering::Relaxed) + usize::from(final_take);
        let total_requests = requests.load(Ordering::Relaxed);
        assert!(total_granted >= 1, "stress must make keyframe progress");
        assert!(
            total_granted <= total_requests + 1,
            "granted {total_granted} keyframes from {total_requests} requests + the initial arm"
        );

        let (width, height, bitrate, fps, _matrix) = config.snapshot();
        let applied = applied.lock().clone();
        assert!(!applied.is_empty());
        assert!(
            applied.contains(&(width, height, bitrate, fps)),
            "snapshot combined fields from different requests: {width}x{height}/{bitrate}/{fps}"
        );
    }
}
