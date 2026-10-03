//! One capture producer; independent, bounded latest-frame subscriptions.
//! Slow encoders skip raw frames, never encoded reference frames. Subscribers
//! borrow the same immutable pixels, so adding a viewer does not copy capture.
use std::sync::{
    atomic::{AtomicUsize, Ordering},
    Arc,
};
use std::time::{Duration, Instant};

use lumina_capture::CapturedFrame;
use parking_lot::{Condvar, Mutex};

struct Captured {
    frame: Arc<CapturedFrame>,
    display: Option<usize>,
    timing: Option<(u64, u64)>,
    published: Instant,
}
#[derive(Default)]
struct Latest {
    sequence: u64,
    captured: Option<Captured>,
    failure: Option<String>,
}
#[derive(Default)]
pub(crate) struct CaptureFanout {
    latest: Mutex<Latest>,
    changed: Condvar,
    demand: Arc<AtomicUsize>,
}
impl CaptureFanout {
    pub fn demand(&self) -> Arc<AtomicUsize> {
        self.demand.clone()
    }
    pub fn has_viewers(&self) -> bool {
        self.demand.load(Ordering::Acquire) > 0
    }
    pub fn subscribe(self: &Arc<Self>) -> CaptureSubscription {
        CaptureSubscription {
            fanout: self.clone(),
            sequence: self.latest.lock().sequence,
            active: false,
            timing: None,
            display: None,
        }
    }
    pub fn publish(
        &self,
        frame: CapturedFrame,
        display: Option<usize>,
        timing: Option<(u64, u64)>,
    ) {
        let mut latest = self.latest.lock();
        latest.sequence = latest.sequence.wrapping_add(1);
        latest.captured = Some(Captured {
            frame: Arc::new(frame),
            display,
            timing,
            published: Instant::now(),
        });
        latest.failure = None;
        self.changed.notify_all();
    }
    pub fn failed(&self, reason: String) {
        let mut latest = self.latest.lock();
        latest.failure = Some(reason);
        latest.captured = None;
        self.changed.notify_all();
    }
    pub fn clear(&self) {
        self.latest.lock().captured = None;
    }
}

pub(crate) struct CaptureSubscription {
    fanout: Arc<CaptureFanout>,
    sequence: u64,
    active: bool,
    timing: Option<(u64, u64)>,
    display: Option<usize>,
}
impl CaptureSubscription {
    pub fn capture_frame(&mut self) -> Result<Arc<CapturedFrame>, String> {
        if !self.active {
            self.sequence = self.fanout.latest.lock().sequence;
            self.fanout.demand.fetch_add(1, Ordering::AcqRel);
            self.active = true;
        }
        let deadline = Instant::now() + Duration::from_secs(1);
        let mut latest = self.fanout.latest.lock();
        loop {
            if let Some(reason) = &latest.failure {
                return Err(reason.clone());
            }
            if latest.sequence != self.sequence {
                if let Some(captured) = &latest.captured {
                    self.sequence = latest.sequence;
                    self.display = captured.display;
                    self.timing = captured.timing.map(|(source, queue)| {
                        (
                            source,
                            queue.saturating_add(captured.published.elapsed().as_micros() as u64),
                        )
                    });
                    return Ok(captured.frame.clone());
                }
            }
            if self
                .fanout
                .changed
                .wait_until(&mut latest, deadline)
                .timed_out()
            {
                return Err("shared capture did not produce a fresh frame".into());
            }
        }
    }
    pub fn pause(&mut self) {
        if self.active {
            self.fanout.demand.fetch_sub(1, Ordering::AcqRel);
            self.active = false;
        }
    }
    pub fn last_frame_timing(&self) -> Option<(u64, u64)> {
        self.timing
    }
    pub fn active_display_index(&self) -> Option<usize> {
        self.display
    }
}
impl Drop for CaptureSubscription {
    fn drop(&mut self) {
        self.pause();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use lumina_capture::PixelFormat;
    use std::thread;
    fn frame(stamp: u64) -> CapturedFrame {
        CapturedFrame::from_cpu_pixels(2, 2, 8, stamp, vec![255; 16], PixelFormat::Rgba)
    }
    #[test]
    fn viewers_borrow_one_capture_and_slow_viewer_gets_latest() {
        let fanout = Arc::new(CaptureFanout::default());
        let mut fast = fanout.subscribe();
        let mut slow = fanout.subscribe();
        let first_reader = thread::spawn(move || {
            let frame = fast.capture_frame().unwrap();
            (fast, frame)
        });
        let second_reader = thread::spawn(move || {
            let frame = slow.capture_frame().unwrap();
            (slow, frame)
        });
        let deadline = Instant::now() + Duration::from_secs(1);
        while fanout.demand.load(Ordering::Acquire) < 2 {
            assert!(Instant::now() < deadline);
            thread::yield_now();
        }
        fanout.publish(frame(1), Some(0), Some((20, 10)));
        let (mut fast, first) = first_reader.join().unwrap();
        let (mut slow, other) = second_reader.join().unwrap();
        assert!(Arc::ptr_eq(&first, &other));
        for stamp in 2..=100 {
            fanout.publish(frame(stamp), Some(0), None);
            assert_eq!(fast.capture_frame().unwrap().timestamp_us, stamp);
        }
        assert_eq!(slow.capture_frame().unwrap().timestamp_us, 100);
        assert_eq!(
            first.timestamp_us, 1,
            "borrowed pixels stay owned and immutable"
        );
        assert_eq!(fanout.demand.load(Ordering::Acquire), 2);
        fast.pause();
        assert_eq!(fanout.demand.load(Ordering::Acquire), 1);
        drop(slow);
        assert!(!fanout.has_viewers());
    }
    #[test]
    fn resume_waits_for_new_capture_and_failure_wakes_viewers() {
        let fanout = Arc::new(CaptureFanout::default());
        fanout.publish(frame(1), Some(0), None);
        let mut viewer = fanout.subscribe();
        let worker = thread::spawn(move || viewer.capture_frame());
        let deadline = Instant::now() + Duration::from_secs(1);
        while !fanout.has_viewers() {
            assert!(Instant::now() < deadline);
            thread::yield_now();
        }
        fanout.failed("output unavailable".into());
        assert_eq!(worker.join().unwrap().unwrap_err(), "output unavailable");
        assert!(!fanout.has_viewers());
    }
}
