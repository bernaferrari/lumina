//! A stream request is one value, never a collection of independently updated fields.
use std::sync::Mutex;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct StreamSettings {
    width: u32,
    height: u32,
    bitrate_kbps: u32,
    fps: u32,
}

impl StreamSettings {
    pub fn new(width: u32, height: u32, bitrate_kbps: u32, fps: u32) -> Self {
        Self {
            width: width.max(320),
            height: height.max(240),
            bitrate_kbps: bitrate_kbps.max(1_000),
            fps: fps.max(1),
        }
    }

    pub fn values(self) -> (u32, u32, u32, u32) {
        (self.width, self.height, self.bitrate_kbps, self.fps)
    }
}

#[derive(Debug)]
pub struct StreamSettingsStore(Mutex<StreamSettings>);

impl StreamSettingsStore {
    pub fn new(settings: StreamSettings) -> Self {
        Self(Mutex::new(settings))
    }

    pub fn apply(&self, settings: StreamSettings) {
        *self
            .0
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner()) = settings;
    }

    pub fn snapshot(&self) -> StreamSettings {
        *self
            .0
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::{Arc, Barrier};

    #[test]
    fn invalid_initial_settings_use_the_same_floors_as_updates() {
        assert_eq!(
            StreamSettings::new(0, 0, 0, 0).values(),
            (320, 240, 1_000, 1)
        );
    }

    #[test]
    fn concurrent_snapshots_are_always_one_complete_request() {
        let requests = [
            StreamSettings::new(1280, 720, 4000, 30),
            StreamSettings::new(1920, 1080, 8000, 60),
            StreamSettings::new(640, 360, 1000, 15),
        ];
        let store = Arc::new(StreamSettingsStore::new(requests[0]));
        let barrier = Arc::new(Barrier::new(4));
        std::thread::scope(|scope| {
            for request in &requests[1..] {
                let store = &store;
                let barrier = &barrier;
                scope.spawn(move || {
                    barrier.wait();
                    for _ in 0..64 {
                        store.apply(*request);
                        std::thread::yield_now();
                    }
                });
            }
            scope.spawn(|| {
                barrier.wait();
                for _ in 0..128 {
                    assert!(requests.contains(&store.snapshot()));
                    std::thread::yield_now();
                }
            });
            barrier.wait();
        });
    }
}
