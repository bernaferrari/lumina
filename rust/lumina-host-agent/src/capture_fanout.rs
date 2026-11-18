//! One capture producer; independent, bounded latest-frame subscriptions.
//! Slow encoders skip raw frames, never encoded reference frames. Subscribers
//! borrow the same immutable pixels, so adding a viewer does not copy capture.
use std::sync::{
    Arc,
    atomic::{AtomicUsize, Ordering},
};
use std::time::{Duration, Instant};

use lumina_capture::CapturedFrame;
use parking_lot::{Condvar, Mutex};

use crate::display_selection::DisplayRequest;

struct Captured {
    frame: Arc<CapturedFrame>,
    selection: Option<DisplayRequest>,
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
    viewer_requested: Condvar,
    demand: AtomicUsize,
    audio_viewers: Arc<AtomicUsize>,
}
impl CaptureFanout {
    pub fn audio_viewers(&self) -> Arc<AtomicUsize> {
        self.audio_viewers.clone()
    }
    pub fn has_viewers(&self) -> bool {
        self.demand.load(Ordering::Acquire) > 0
    }
    pub fn subscribe(self: &Arc<Self>) -> CaptureSubscription {
        CaptureSubscription {
            fanout: self.clone(),
            _output_owner: None,
            sequence: self.latest.lock().sequence,
            active: false,
            timing: None,
            selection: None,
        }
    }
    pub fn publish(
        &self,
        frame: CapturedFrame,
        selection: Option<DisplayRequest>,
        timing: Option<(u64, u64)>,
    ) {
        let mut latest = self.latest.lock();
        latest.sequence = latest.sequence.wrapping_add(1);
        latest.captured = Some(Captured {
            frame: Arc::new(frame),
            selection,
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
    pub fn wait_for_viewer(&self) {
        let mut latest = self.latest.lock();
        latest.captured = None;
        if !self.has_viewers() {
            // Bound the wait so a retired secondary producer can exit.
            self.viewer_requested
                .wait_for(&mut latest, Duration::from_secs(1));
        }
    }
}

pub(crate) struct CaptureSubscription {
    fanout: Arc<CaptureFanout>,
    _output_owner: Option<Arc<OutputCapture>>,
    sequence: u64,
    active: bool,
    timing: Option<(u64, u64)>,
    selection: Option<DisplayRequest>,
}
impl CaptureSubscription {
    pub fn capture_frame(&mut self) -> Result<Arc<CapturedFrame>, String> {
        let deadline = Instant::now() + Duration::from_secs(1);
        let mut latest = self.fanout.latest.lock();
        if !self.active {
            self.sequence = latest.sequence;
            self.fanout.audio_viewers.fetch_add(1, Ordering::AcqRel);
            if self.fanout.demand.fetch_add(1, Ordering::AcqRel) == 0 {
                self.fanout.viewer_requested.notify_one();
            }
            self.active = true;
        }
        loop {
            if let Some(reason) = &latest.failure {
                return Err(reason.clone());
            }
            if latest.sequence != self.sequence
                && let Some(captured) = &latest.captured
            {
                self.sequence = latest.sequence;
                self.selection = captured.selection.clone();
                self.timing = captured.timing.map(|(source, queue)| {
                    (
                        source,
                        queue.saturating_add(captured.published.elapsed().as_micros() as u64),
                    )
                });
                return Ok(captured.frame.clone());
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
            self.fanout.audio_viewers.fetch_sub(1, Ordering::AcqRel);
            self.active = false;
        }
    }
    pub fn last_frame_timing(&self) -> Option<(u64, u64)> {
        self.timing
    }
    pub fn active_display_index(&self) -> Option<usize> {
        self.selection.as_ref().map(|selection| selection.index)
    }
    pub fn selection_request(&self) -> Option<&DisplayRequest> {
        self.selection.as_ref()
    }
}
impl Drop for CaptureSubscription {
    fn drop(&mut self) {
        self.pause();
    }
}

/// The primary output keeps the host's existing producer. Secondary outputs
/// get one shared producer per native identity, only while subscribed.
pub(crate) struct SecondaryCaptures {
    outputs: Mutex<std::collections::HashMap<String, std::sync::Weak<OutputCapture>>>,
    fps: u32,
    source: crate::cli::Source,
    cursor: crate::cli::CursorMode,
    state: crate::sharing_state::SharingState,
    audio_viewers: Arc<AtomicUsize>,
}

struct OutputCapture {
    fanout: Arc<CaptureFanout>,
}

impl SecondaryCaptures {
    pub fn new(
        fps: u32,
        source: crate::cli::Source,
        cursor: crate::cli::CursorMode,
        state: crate::sharing_state::SharingState,
        audio_viewers: Arc<AtomicUsize>,
    ) -> Self {
        Self {
            outputs: Mutex::default(),
            fps,
            source,
            cursor,
            state,
            audio_viewers,
        }
    }

    pub fn subscribe(&self, output: &DisplayRequest) -> Option<CaptureSubscription> {
        let name = output.name.as_ref()?;
        let mut outputs = self.outputs.lock();
        outputs.retain(|_, owner| owner.strong_count() > 0);
        let owner = if let Some(owner) = outputs.get(name).and_then(std::sync::Weak::upgrade) {
            owner
        } else {
            let owner = Arc::new(OutputCapture {
                fanout: Arc::new(CaptureFanout {
                    audio_viewers: self.audio_viewers.clone(),
                    ..Default::default()
                }),
            });
            let lifetime = Arc::downgrade(&owner);
            let fanout = owner.fanout.clone();
            let selected = Arc::new(crate::display_selection::DisplaySelection::fixed_output(
                output,
            ));
            let state = self.state.viewer();
            let (fps, source, cursor) = (self.fps, self.source, self.cursor);
            std::thread::Builder::new()
                .name("lumina-output-capture".into())
                .spawn(move || {
                    let keep_running = || lifetime.strong_count() != 0;
                    crate::capture_recovery::supervise_capture(
                        || {
                            crate::capture_worker::run_shared_capture_loop(
                                selected.clone(),
                                fps,
                                source,
                                cursor,
                                state.clone(),
                                fanout.clone(),
                                &keep_running,
                            )
                        },
                        |outcome| {
                            if !keep_running() {
                                return false;
                            }
                            let status = crate::capture_policy::capture_worker_exit_status(outcome);
                            fanout.failed(
                                status
                                    .reason
                                    .unwrap_or_else(|| "Output capture stopped".into()),
                            );
                            std::thread::sleep(crate::capture_policy::RECOVERY_PROBE_INTERVAL);
                            keep_running()
                        },
                    );
                })
                .ok()?;
            outputs.insert(name.clone(), Arc::downgrade(&owner));
            owner
        };
        let mut subscription = owner.fanout.subscribe();
        subscription._output_owner = Some(owner);
        Some(subscription)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use lumina_capture::PixelFormat;
    use std::thread;
    fn selection(index: usize) -> DisplayRequest {
        DisplayRequest {
            index,
            name: Some("DP-1".into()),
            generation: 1,
            available: true,
        }
    }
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
        fanout.publish(frame(1), Some(selection(0)), Some((20, 10)));
        let (mut fast, first) = first_reader.join().unwrap();
        let (mut slow, other) = second_reader.join().unwrap();
        assert!(Arc::ptr_eq(&first, &other));
        for stamp in 2..=100 {
            fanout.publish(frame(stamp), Some(selection(0)), None);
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
    fn secondary_capture_keeps_audio_active_without_requesting_primary_pixels() {
        let primary = CaptureFanout::default();
        let secondary = Arc::new(CaptureFanout {
            audio_viewers: primary.audio_viewers(),
            ..Default::default()
        });
        let mut viewer = secondary.subscribe();
        let worker = thread::spawn(move || {
            viewer.capture_frame().unwrap();
            viewer
        });
        let deadline = Instant::now() + Duration::from_secs(1);
        while !secondary.has_viewers() {
            assert!(Instant::now() < deadline);
            thread::yield_now();
        }
        assert!(!primary.has_viewers());
        assert_eq!(primary.audio_viewers().load(Ordering::Acquire), 1);
        secondary.publish(frame(1), Some(selection(1)), None);
        worker.join().unwrap().pause();
        assert_eq!(primary.audio_viewers().load(Ordering::Acquire), 0);
    }

    #[test]
    fn selection_identity_and_generation_stay_with_the_borrowed_frame() {
        let fanout = Arc::new(CaptureFanout::default());
        let mut viewer = fanout.subscribe();
        let worker = thread::spawn(move || {
            viewer.capture_frame().unwrap();
            viewer
        });
        let deadline = Instant::now() + Duration::from_secs(1);
        while !fanout.has_viewers() {
            assert!(Instant::now() < deadline);
            thread::yield_now();
        }
        let first = selection(0);
        fanout.publish(frame(1), Some(first.clone()), None);
        let mut viewer = worker.join().unwrap();
        assert_eq!(viewer.selection_request(), Some(&first));

        // Reusing the same catalog index never makes a new output's pixels
        // indistinguishable from a frame already borrowed by an encoder.
        let replacement = DisplayRequest {
            name: Some("HDMI-A-1".into()),
            generation: first.generation + 1,
            ..first.clone()
        };
        fanout.publish(frame(2), Some(replacement.clone()), None);
        assert_eq!(viewer.selection_request(), Some(&first));
        assert_eq!(viewer.capture_frame().unwrap().timestamp_us, 2);
        assert_eq!(viewer.active_display_index(), Some(0));
        assert_eq!(viewer.selection_request(), Some(&replacement));
    }

    #[test]
    fn resume_waits_for_new_capture_and_failure_wakes_viewers() {
        let fanout = Arc::new(CaptureFanout::default());
        fanout.publish(frame(1), Some(selection(0)), None);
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
