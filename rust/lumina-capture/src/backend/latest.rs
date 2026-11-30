//! One latest frame, captured independently of a slow encoder.
//! The backend is constructed and destroyed on its owning thread. Pausing
//! invalidates in-flight results; cancellation interrupts compositor waits.
use super::{CaptureBackend, CaptureTiming};
use crate::CapturedFrame;
use lumina_core::error::{LuminaError, Result};
use std::{
    panic::{AssertUnwindSafe, catch_unwind},
    sync::{
        Arc, Condvar, Mutex,
        atomic::{AtomicBool, Ordering},
        mpsc,
    },
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};

#[derive(Default)]
struct OutputState {
    index: Option<usize>,
    name: Option<String>,
    available: Option<bool>,
}
impl OutputState {
    fn capture(backend: &impl CaptureBackend) -> Self {
        Self {
            index: backend.active_display_index(),
            name: backend.active_output_name().map(str::to_owned),
            available: backend.selected_output_available(),
        }
    }
}

struct Sample {
    frame: Result<CapturedFrame>,
    output: OutputState,
    source_us: u64,
    completed: Instant,
}
#[derive(Default)]
struct State {
    active: bool,
    generation: u64,
    latest: Option<Sample>,
    closed: bool,
}
#[derive(Default)]
struct Shared {
    state: Mutex<State>,
    changed: Condvar,
    cancelled: Arc<AtomicBool>,
}

pub(super) struct LatestCapture {
    shared: Arc<Shared>,
    worker: Option<JoinHandle<()>>,
    output: OutputState,
    timing: Option<CaptureTiming>,
}
impl LatestCapture {
    /// `factory` receives the cancellation flag that its bounded waits must
    /// observe. The backend itself does not need to implement Send.
    pub(super) fn open<B, F>(fps: u32, factory: F) -> Result<Self>
    where
        B: CaptureBackend + 'static,
        F: FnOnce(Arc<AtomicBool>) -> Result<B> + Send + 'static,
    {
        let shared = Arc::new(Shared::default());
        let producer = shared.clone();
        let (ready_tx, ready_rx) = mpsc::sync_channel(1);
        let worker = thread::Builder::new()
            .name("lumina-cpu-capture".into())
            .spawn(move || {
                let result = catch_unwind(AssertUnwindSafe(|| {
                    let mut backend = match factory(producer.cancelled.clone()) {
                        Ok(backend) => backend,
                        Err(error) => {
                            let _ = ready_tx.send(Err(error));
                            return;
                        }
                    };
                    if ready_tx.send(Ok(OutputState::capture(&backend))).is_err() {
                        return;
                    }
                    produce(&mut backend, &producer, fps);
                }));
                let mut state = producer
                    .state
                    .lock()
                    .unwrap_or_else(|error| error.into_inner());
                state.closed = true;
                if result.is_err() {
                    state.latest = Some(Sample {
                        frame: Err(error("capture worker panicked")),
                        output: OutputState::default(),
                        source_us: 0,
                        completed: Instant::now(),
                    });
                }
                producer.changed.notify_all();
            })
            .map_err(|e| error(e.to_string()))?;
        let mut capture = Self {
            shared,
            worker: Some(worker),
            output: OutputState::default(),
            timing: None,
        };
        capture.output = ready_rx
            .recv_timeout(Duration::from_secs(5))
            .map_err(|e| error(format!("capture startup failed: {e}")))??;
        Ok(capture)
    }
}

fn produce(backend: &mut impl CaptureBackend, shared: &Shared, fps: u32) {
    let interval = Duration::from_micros(1_000_000 / u64::from(fps.clamp(1, 120)));
    let mut paced_generation = None;
    let mut deadline = Instant::now();
    loop {
        let generation = {
            let mut state = shared
                .state
                .lock()
                .unwrap_or_else(|error| error.into_inner());
            while !state.active && !shared.cancelled.load(Ordering::Acquire) {
                state = shared
                    .changed
                    .wait(state)
                    .unwrap_or_else(|error| error.into_inner());
            }
            if shared.cancelled.load(Ordering::Acquire) {
                return;
            }
            state.generation
        };
        let started = Instant::now();
        if paced_generation != Some(generation) {
            paced_generation = Some(generation);
            deadline = started;
        }
        let frame = backend.capture_frame();
        let source_us = started.elapsed().as_micros().min(u64::MAX as u128) as u64;
        let failed = frame.is_err();
        let output = OutputState::capture(backend);
        let mut state = shared
            .state
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        if shared.cancelled.load(Ordering::Acquire) {
            return;
        }
        if state.active && state.generation == generation {
            // Replace instead of enqueue: a slow consumer sees the freshest
            // pixels, with at most one waiting frame and one in-flight copy.
            state.latest = Some(Sample {
                frame,
                output,
                source_us,
                completed: Instant::now(),
            });
            shared.changed.notify_all();
        }
        // Accumulate cadence rather than rebasing on each slightly late
        // wakeup. Repeated timer drift crosses compositor vblanks and can
        // turn a 60Hz request into alternate one/two-refresh waits.
        deadline = if failed {
            Instant::now() + Duration::from_secs(1)
        } else {
            deadline + interval
        };
        // Discard debt after a large stall; never run a burst to catch up.
        if !failed && Instant::now().saturating_duration_since(deadline) > interval {
            deadline = Instant::now();
        }
        while state.active
            && state.generation == generation
            && !shared.cancelled.load(Ordering::Acquire)
        {
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero() {
                break;
            }
            state = shared
                .changed
                .wait_timeout(state, remaining)
                .unwrap_or_else(|error| error.into_inner())
                .0;
        }
    }
}

impl CaptureBackend for LatestCapture {
    fn capture_frame(&mut self) -> Result<CapturedFrame> {
        let deadline = Instant::now() + Duration::from_secs(8);
        let mut state = self
            .shared
            .state
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        if !state.active {
            state.active = true;
            state.generation = state.generation.wrapping_add(1);
            state.latest = None;
            self.shared.changed.notify_all();
        }
        loop {
            if let Some(sample) = state.latest.take() {
                // A failed capture carries output availability too. Keeping
                // only successful metadata would hide unplug events from the
                // host and leave input enabled against its stale catalog.
                self.output = sample.output;
                if sample.frame.is_ok() {
                    self.timing = Some(CaptureTiming {
                        source_us: sample.source_us,
                        queue_us: sample.completed.elapsed().as_micros().min(u64::MAX as u128)
                            as u64,
                    });
                }
                return sample.frame;
            }
            if state.closed {
                return Err(error("capture worker stopped"));
            }
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero() {
                return Err(error("timed out waiting for latest capture"));
            }
            state = self
                .shared
                .changed
                .wait_timeout(state, remaining)
                .unwrap_or_else(|error| error.into_inner())
                .0;
        }
    }

    fn active_display_index(&self) -> Option<usize> {
        self.output.index
    }

    fn active_output_name(&self) -> Option<&str> {
        self.output.name.as_deref()
    }

    fn selected_output_available(&self) -> Option<bool> {
        self.output.available
    }

    fn last_frame_timing(&self) -> Option<CaptureTiming> {
        self.timing
    }

    fn pause(&mut self) {
        let mut state = self
            .shared
            .state
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        state.active = false;
        state.generation = state.generation.wrapping_add(1);
        state.latest = None;
        self.shared.changed.notify_all();
    }
}
impl Drop for LatestCapture {
    fn drop(&mut self) {
        {
            // Pair cancellation with the wait mutex: notifying between a
            // producer's predicate check and Condvar::wait would lose the
            // wakeup and leave an idle worker stuck during join.
            let mut state = self
                .shared
                .state
                .lock()
                .unwrap_or_else(|error| error.into_inner());
            self.shared.cancelled.store(true, Ordering::Release);
            state.active = false;
            state.latest = None;
            self.shared.changed.notify_all();
        }
        if let Some(worker) = self.worker.take() {
            let _ = worker.join();
        }
    }
}
fn error(message: impl Into<String>) -> LuminaError {
    LuminaError::Capture(message.into())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::PixelFormat;
    struct Scripted {
        requests: mpsc::Sender<()>,
        replies: mpsc::Receiver<u64>,
        cancelled: Arc<AtomicBool>,
        last_timestamp: Option<u64>,
    }
    impl CaptureBackend for Scripted {
        fn capture_frame(&mut self) -> Result<CapturedFrame> {
            self.requests
                .send(())
                .map_err(|_| error("test request receiver gone"))?;
            loop {
                if self.cancelled.load(Ordering::Acquire) {
                    return Err(error("cancelled"));
                }
                match self.replies.recv_timeout(Duration::from_millis(5)) {
                    Ok(timestamp) => {
                        self.last_timestamp = Some(timestamp);
                        if timestamp == 0 {
                            return Err(error("scripted capture failure"));
                        }
                        return Ok(CapturedFrame::from_cpu_pixels(
                            2,
                            2,
                            8,
                            timestamp,
                            vec![0; 16],
                            PixelFormat::Rgba,
                        ));
                    }
                    Err(mpsc::RecvTimeoutError::Timeout) => {}
                    Err(_) => return Err(error("source disconnected")),
                }
            }
        }
        fn active_display_index(&self) -> Option<usize> {
            Some(if self.last_timestamp.is_some_and(|value| value >= 4) {
                1
            } else {
                3
            })
        }
        fn active_output_name(&self) -> Option<&str> {
            Some("DP-1")
        }
        fn selected_output_available(&self) -> Option<bool> {
            Some(self.last_timestamp != Some(0))
        }
    }
    fn scripted() -> (LatestCapture, mpsc::Receiver<()>, mpsc::Sender<u64>) {
        let (requests, seen) = mpsc::channel();
        let (send, replies) = mpsc::channel();
        let capture = LatestCapture::open(120, move |cancelled| {
            Ok(Scripted {
                requests,
                replies,
                cancelled,
                last_timestamp: None,
            })
        })
        .unwrap();
        (capture, seen, send)
    }
    fn wait_pending(capture: &LatestCapture, timestamp: u64) {
        let deadline = Instant::now() + Duration::from_secs(1);
        let mut state = capture
            .shared
            .state
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        while !state.latest.as_ref().is_some_and(|sample| {
            sample
                .frame
                .as_ref()
                .is_ok_and(|frame| frame.timestamp_us == timestamp)
        }) {
            let remaining = deadline.saturating_duration_since(Instant::now());
            assert!(
                !remaining.is_zero(),
                "producer did not publish expected frame"
            );
            state = capture
                .shared
                .changed
                .wait_timeout(state, remaining)
                .unwrap_or_else(|error| error.into_inner())
                .0;
        }
    }
    #[test]
    fn slow_encoder_overlaps_capture_and_receives_only_the_latest_frame() {
        let (mut capture, requests, replies) = scripted();
        replies.send(1).unwrap();
        assert_eq!(capture.capture_frame().unwrap().timestamp_us, 1);
        requests.recv_timeout(Duration::from_secs(1)).unwrap();
        // No second consumer call: producer must already capture while the
        // encoder is busy with frame 1. A synchronous adapter fails here.
        requests.recv_timeout(Duration::from_secs(1)).unwrap();
        replies.send(2).unwrap();
        wait_pending(&capture, 2);
        requests.recv_timeout(Duration::from_secs(1)).unwrap();
        replies.send(3).unwrap();
        wait_pending(&capture, 3);
        assert_eq!(capture.capture_frame().unwrap().timestamp_us, 3);
        assert_eq!(capture.active_display_index(), Some(3));
    }
    #[test]
    fn pause_discards_in_flight_pixels_and_resumes_with_fresh_capture() {
        let (mut capture, requests, replies) = scripted();
        replies.send(1).unwrap();
        capture.capture_frame().unwrap();
        requests.recv_timeout(Duration::from_secs(1)).unwrap();
        requests.recv_timeout(Duration::from_secs(1)).unwrap();
        capture.pause();
        replies.send(2).unwrap();
        // Wait until the old in-flight capture has returned and parked.
        assert!(requests.recv_timeout(Duration::from_millis(30)).is_err());
        replies.send(3).unwrap();
        assert_eq!(capture.capture_frame().unwrap().timestamp_us, 3);
    }
    #[test]
    fn output_identity_and_availability_follow_startup_failure_and_recovery() {
        let (mut capture, _requests, replies) = scripted();
        assert_eq!(capture.active_output_name(), Some("DP-1"));
        assert_eq!(capture.active_display_index(), Some(3));
        assert_eq!(capture.selected_output_available(), Some(true));
        replies.send(0).unwrap();
        assert!(
            capture
                .capture_frame()
                .unwrap_err()
                .to_string()
                .contains("scripted capture failure")
        );
        assert_eq!(capture.active_output_name(), Some("DP-1"));
        assert_eq!(capture.selected_output_available(), Some(false));
        capture.pause();
        replies.send(4).unwrap();
        assert_eq!(capture.capture_frame().unwrap().timestamp_us, 4);
        assert_eq!(capture.active_output_name(), Some("DP-1"));
        assert_eq!(capture.active_display_index(), Some(1));
        assert_eq!(capture.selected_output_available(), Some(true));
    }

    #[test]
    fn drop_interrupts_a_blocked_capture_without_leaking_worker() {
        let (mut capture, requests, replies) = scripted();
        replies.send(1).unwrap();
        capture.capture_frame().unwrap();
        requests.recv_timeout(Duration::from_secs(1)).unwrap();
        requests.recv_timeout(Duration::from_secs(1)).unwrap();
        let started = Instant::now();
        drop(capture);
        assert!(started.elapsed() < Duration::from_millis(200));
    }
    #[test]
    fn idle_worker_shutdown_joins_without_starting_capture() {
        let (capture, requests, _replies) = scripted();
        drop(capture);
        assert!(requests.try_recv().is_err());
    }

    #[test]
    fn factory_failure_and_worker_panic_are_visible_errors() {
        assert!(LatestCapture::open::<Scripted, _>(60, |_| Err(error("no display"))).is_err());
        struct Panic;
        impl CaptureBackend for Panic {
            fn capture_frame(&mut self) -> Result<CapturedFrame> {
                panic!("fake compositor failure")
            }
        }
        let mut capture = LatestCapture::open(60, |_| Ok(Panic)).unwrap();
        assert!(
            capture
                .capture_frame()
                .unwrap_err()
                .to_string()
                .contains("panicked")
        );
    }
}
