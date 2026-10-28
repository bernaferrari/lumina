//! Opt-in local stage tracing. Events contain numeric metadata, never payloads.
//! `source_pts_us` joins existing access units; it is not a synchronized clock.

use parking_lot::Mutex;
use serde::Serialize;
use std::io::{BufWriter, Write};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, OnceLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

const BUFFER_CAPACITY: usize = 32_768;
const FILE_EVENT_LIMIT: u64 = 262_144;
const TRACE_LIFETIME: Duration = Duration::from_secs(600);
const CLOSED: u64 = 1 << 63;

#[derive(Clone, Copy, Serialize)]
#[repr(u8)]
pub enum Stage {
    CapturePublish,
    CreditWait,
    ReceiptRead,
    BroadcastRead,
    KeyframeSkip,
    VideoWrite,
    Pacing,
    VideoHeaderRead,
    VideoBodyRead,
    ReceiptWrite,
    Decrypt,
    RecoveryEnqueue,
    QueueAdmit,
    QueuePop,
    Decode,
    FramePublish,
    ConnectionStats,
    FlowCredit,
    QuicEndpoint,
    QuicConnection,
    QuicStream,
    QuicDriverSchedule,
    QuicHeartbeat,
    QuicPath,
    QuicLoss,
    QuicUdpCounters,
    QuicStreamCounters,
    QuicCreditCounters,
    QuicSocketSend,
    QuicSocketRecv,
    QuicSocketWritable,
    QuicStreamPrepared,
    QuicStreamIngress,
    ReceiptRange,
    ReceiptReadRange,
    ReceiptPoll,
}

#[derive(Clone, Copy, Serialize)]
pub enum Outcome {
    Success,
    NoOutput,
    Rejected,
    Error,
    Cancelled,
}

#[derive(Clone, Copy, Serialize)]
struct Event {
    start_ns: u64,
    duration_ns: u64,
    owner: u64,
    source_pts_us: u64,
    stage: Stage,
    outcome: Outcome,
    /// Stage-specific numeric counters, documented at each call site.
    detail: [u64; 4],
}

struct Recorder {
    origin: Instant,
    events: Mutex<Vec<Event>>,
    dropped: AtomicU64,
    /// The high bit closes admission atomically with the final attempt count.
    attempts: AtomicU64,
    owners: AtomicU64,
}

impl Recorder {
    fn new(capacity: usize) -> Self {
        Self {
            origin: Instant::now(),
            events: Mutex::new(Vec::with_capacity(capacity)),
            dropped: AtomicU64::new(0),
            attempts: AtomicU64::new(0),
            owners: AtomicU64::new(1),
        }
    }

    fn record(&self, event: Event) {
        if !self.is_open() {
            return;
        }
        if self
            .attempts
            .try_update(Ordering::AcqRel, Ordering::Acquire, |count| {
                if count & CLOSED == 0 && count < CLOSED - 1 {
                    Some(count + 1)
                } else {
                    None
                }
            })
            .is_err()
        {
            return;
        }
        // A writer or another media thread must never stall this producer.
        if let Some(mut buffer) = self.events.try_lock() {
            if !self.is_open() {
                return;
            }
            if buffer.len() < buffer.capacity() {
                buffer.push(event);
                return;
            }
        }
        self.dropped.fetch_add(1, Ordering::Relaxed);
    }

    fn is_open(&self) -> bool {
        if self.attempts.load(Ordering::Acquire) & CLOSED != 0 {
            return false;
        }
        // A blocked disk writer cannot extend media-thread clock/counter work.
        // Producer closure only changes an atomic; buffer cleanup belongs to
        // the writer, and never takes a blocking lock on the media thread.
        if self.origin.elapsed() >= TRACE_LIFETIME {
            self.attempts.fetch_or(CLOSED, Ordering::AcqRel);
            return false;
        }
        true
    }

    fn close(&self) -> u64 {
        let attempts = self.attempts.fetch_or(CLOSED, Ordering::AcqRel) & !CLOSED;
        self.events.lock().clear();
        attempts
    }
}

static RECORDER: OnceLock<Option<Arc<Recorder>>> = OnceLock::new();

#[cfg(feature = "stage-trace-test-hooks")]
static TEST_WRITER_START: Mutex<()> = Mutex::new(());

/// Defer the real writer until a single-threaded fixture's producers stop.
///
/// Call before any recorder access, then drop the guard after all producers
/// retire. Admission, capacity limits and drop accounting remain unchanged;
/// this only prevents the writer from contending with a lossless test window.
#[cfg(feature = "stage-trace-test-hooks")]
#[doc(hidden)]
pub fn defer_writer_for_test() -> parking_lot::MutexGuard<'static, ()> {
    assert!(
        RECORDER.get().is_none(),
        "defer writer before recorder access"
    );
    TEST_WRITER_START.lock()
}

fn recorder() -> Option<&'static Arc<Recorder>> {
    RECORDER
        .get_or_init(|| {
            let path = std::env::var_os("LUMINA_STAGE_TRACE_PATH")?;
            let mut options = std::fs::OpenOptions::new();
            options.write(true).create_new(true);
            #[cfg(unix)]
            {
                use std::os::unix::fs::OpenOptionsExt;
                options.mode(0o600);
            }
            // Never overwrite an existing artifact or follow its final symlink.
            let file = options.open(path).ok()?;
            let recorder = Arc::new(Recorder::new(BUFFER_CAPACITY));
            let worker = Arc::clone(&recorder);
            std::thread::Builder::new()
                .name("lumina-stage-trace".into())
                .spawn(move || {
                    #[cfg(feature = "stage-trace-test-hooks")]
                    {
                        // The exact-coverage fixture releases this after its
                        // single producer thread and runtime have retired.
                        let _start = TEST_WRITER_START.lock();
                    }
                    let _ = write_trace(worker, BufWriter::new(file));
                })
                .ok()?;
            Some(recorder)
        })
        .as_ref()
}

fn nanos(duration: Duration) -> u64 {
    u64::try_from(duration.as_nanos()).unwrap_or(u64::MAX)
}

/// The optional transport probe shares this recorder's admission and limits.
/// A caller must gate this before allocating a probe or spawning a task.
pub fn enabled() -> bool {
    recorder().is_some_and(|recorder| recorder.is_open())
}

/// Process-local recorder clock; never a network or synchronized timestamp.
pub fn timestamp_ns() -> Option<u64> {
    recorder()
        .filter(|recorder| recorder.is_open())
        .map(|recorder| nanos(recorder.origin.elapsed()))
}

/// Record an already measured synchronous boundary through the same bounded
/// admission, dropping and final accounting used by ordinary spans.
pub fn record_at(
    stage: Stage,
    owner: u64,
    start_ns: u64,
    duration_ns: u64,
    outcome: Outcome,
    detail: [u64; 4],
) {
    if let Some(recorder) = recorder().filter(|recorder| recorder.is_open()) {
        recorder.record(Event {
            start_ns,
            duration_ns,
            owner,
            source_pts_us: 0,
            stage,
            outcome,
            detail,
        });
    }
}

/// Owner ordinals are local to this process. Zero denotes the shared producer.
pub fn owner_id() -> u64 {
    recorder()
        .filter(|recorder| recorder.is_open())
        .map(|recorder| recorder.owners.fetch_add(1, Ordering::Relaxed))
        .unwrap_or(0)
}

/// RAII preserves an interrupted async wait as `Cancelled` when its future drops.
/// With tracing absent, no clocks, buffers, locks or writer thread are touched
/// after the one-time environment check.
pub struct Span {
    state: Option<(&'static Recorder, Event)>,
}

impl Span {
    pub fn start(stage: Stage, owner: u64, source_pts_us: u64) -> Self {
        Self {
            state: recorder()
                .filter(|recorder| recorder.is_open())
                .map(|recorder| {
                    (
                        recorder.as_ref(),
                        Event {
                            start_ns: nanos(recorder.origin.elapsed()),
                            duration_ns: 0,
                            owner,
                            source_pts_us,
                            stage,
                            outcome: Outcome::Cancelled,
                            detail: [0; 4],
                        },
                    )
                }),
        }
    }

    pub fn finish(mut self, outcome: Outcome, detail: [u64; 4]) {
        if let Some((recorder, mut event)) = self.state.take() {
            if !recorder.is_open() {
                return;
            }
            event.outcome = outcome;
            event.detail = detail;
            event.duration_ns = nanos(recorder.origin.elapsed()).saturating_sub(event.start_ns);
            recorder.record(event);
        }
    }

    pub fn detail(mut self, detail: [u64; 4]) -> Self {
        if let Some((_, event)) = self.state.as_mut() {
            event.detail = detail;
        }
        self
    }

    pub fn source_pts(mut self, source_pts_us: u64) -> Self {
        if let Some((_, event)) = self.state.as_mut() {
            event.source_pts_us = source_pts_us;
        }
        self
    }

    pub fn exceeds(&self, threshold: Duration) -> bool {
        self.state.as_ref().is_some_and(|(recorder, event)| {
            recorder.is_open()
                && nanos(recorder.origin.elapsed()).saturating_sub(event.start_ns)
                    > nanos(threshold)
        })
    }
}

impl Drop for Span {
    fn drop(&mut self) {
        if let Some((recorder, mut event)) = self.state.take() {
            if !recorder.is_open() {
                return;
            }
            event.duration_ns = nanos(recorder.origin.elapsed()).saturating_sub(event.start_ns);
            recorder.record(event);
        }
    }
}

fn write_trace(recorder: Arc<Recorder>, mut output: impl Write) -> std::io::Result<()> {
    write_trace_with_limits(recorder, &mut output, FILE_EVENT_LIMIT, TRACE_LIFETIME)
}

fn write_trace_with_limits(
    recorder: Arc<Recorder>,
    mut output: impl Write,
    event_limit: u64,
    lifetime: Duration,
) -> std::io::Result<()> {
    struct CloseOnExit<'a>(&'a Recorder);
    impl Drop for CloseOnExit<'_> {
        fn drop(&mut self) {
            self.0.close();
        }
    }
    // Sink errors also stop all future clocks/buffer work and release pending rows.
    let _close = CloseOnExit(&recorder);
    let before_ns = nanos(recorder.origin.elapsed());
    let wall_ns = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(nanos)
        .unwrap_or(0);
    let after_ns = nanos(recorder.origin.elapsed());
    let header = serde_json::json!({
        "schema": 1, "kind": "header", "clock": "process-local-monotonic",
        "wall_anchor_ns": wall_ns, "anchor_before_ns": before_ns,
        "anchor_after_ns": after_ns, "event_limit": event_limit,
        "buffer_capacity": BUFFER_CAPACITY, "lifetime_seconds": lifetime.as_secs(),
        "claim": "local spans and existing PTS joins; not one-way or first-changed capture",
        "accounting": "completed spans admitted before closure; footer drops include pending/unwritten rows; in-flight spans ending after closure are outside the recording"
    });
    serde_json::to_writer(&mut output, &header)?;
    output.write_all(b"\n")?;
    let mut drain = Vec::with_capacity(BUFFER_CAPACITY);
    let mut written = 0u64;
    loop {
        {
            let mut buffer = recorder.events.lock();
            std::mem::swap(&mut *buffer, &mut drain);
        }
        for event in drain.drain(..) {
            if written < event_limit {
                serde_json::to_writer(&mut output, &event)?;
                output.write_all(b"\n")?;
                written += 1;
            } else {
                recorder.dropped.fetch_add(1, Ordering::Relaxed);
            }
        }
        let ended =
            !recorder.is_open() || recorder.origin.elapsed() >= lifetime || written >= event_limit;
        let attempts = if ended {
            recorder.close()
        } else {
            recorder.attempts.load(Ordering::Acquire) & !CLOSED
        };
        let dropped = if ended {
            attempts.saturating_sub(written)
        } else {
            recorder.dropped.load(Ordering::Relaxed)
        };
        let summary = serde_json::json!({
            "kind": if ended { "footer" } else { "checkpoint" },
            "monotonic_ns": nanos(recorder.origin.elapsed()), "written": written,
            "dropped": dropped, "completed_attempts": attempts
        });
        serde_json::to_writer(&mut output, &summary)?;
        output.write_all(b"\n")?;
        output.flush()?;
        if ended {
            return Ok(());
        }
        std::thread::sleep(Duration::from_millis(250));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn event() -> Event {
        Event {
            start_ns: 1,
            duration_ns: 2,
            owner: 3,
            source_pts_us: 4,
            stage: Stage::VideoWrite,
            outcome: Outcome::Success,
            detail: [5, 6, 7, 8],
        }
    }

    #[test]
    fn full_or_contended_buffer_drops_without_allocating_or_waiting() {
        let recorder = Recorder::new(2);
        recorder.record(event());
        recorder.record(event());
        recorder.record(event());
        assert_eq!(recorder.events.lock().len(), 2);
        assert_eq!(recorder.events.lock().capacity(), 2);
        let lock = recorder.events.lock();
        recorder.record(event());
        assert_eq!(recorder.dropped.load(Ordering::Relaxed), 2);
        drop(lock);
    }

    #[test]
    fn dropped_wait_and_completed_span_preserve_distinct_outcomes() {
        let recorder: &'static Recorder = Box::leak(Box::new(Recorder::new(4)));
        let make = || Span {
            state: Some((recorder, event())),
        };
        let mut cancelled = make();
        cancelled.state.as_mut().unwrap().1.outcome = Outcome::Cancelled;
        drop(cancelled);
        make().finish(Outcome::Error, [9, 0, 0, 0]);
        let records = recorder.events.lock();
        assert!(matches!(records[0].outcome, Outcome::Cancelled));
        assert!(matches!(records[1].outcome, Outcome::Error));
        assert_eq!(records[1].detail[0], 9);
        assert_eq!(records[1].source_pts_us, 4);
    }

    #[test]
    fn capped_writer_closes_admission_and_accounts_for_all_completed_attempts() {
        let recorder = Arc::new(Recorder::new(4));
        for _ in 0..3 {
            recorder.record(event());
        }
        let mut output = Vec::new();
        write_trace_with_limits(Arc::clone(&recorder), &mut output, 1, TRACE_LIFETIME).unwrap();
        assert!(!recorder.is_open());
        assert!(recorder.events.lock().is_empty());
        let count = recorder.attempts.load(Ordering::Acquire);
        recorder.record(event());
        assert_eq!(recorder.attempts.load(Ordering::Acquire), count);
        let records: Vec<serde_json::Value> = output
            .split(|byte| *byte == b'\n')
            .filter(|line| !line.is_empty())
            .map(|line| serde_json::from_slice(line).unwrap())
            .collect();
        let footer = records.last().unwrap();
        assert_eq!(footer["kind"], "footer");
        assert_eq!(footer["completed_attempts"], 3);
        assert_eq!(footer["written"], 1);
        assert_eq!(footer["dropped"], 2);
    }

    #[test]
    fn sink_failure_and_time_limit_close_the_recorder() {
        struct FailedSink;
        impl Write for FailedSink {
            fn write(&mut self, _: &[u8]) -> std::io::Result<usize> {
                Err(std::io::Error::other("fixture sink failure"))
            }
            fn flush(&mut self) -> std::io::Result<()> {
                Ok(())
            }
        }
        let recorder = Arc::new(Recorder::new(4));
        recorder.record(event());
        assert!(
            write_trace_with_limits(Arc::clone(&recorder), FailedSink, 5, TRACE_LIFETIME).is_err()
        );
        assert!(!recorder.is_open());
        assert!(recorder.events.lock().is_empty());
        let recorder = Arc::new(Recorder::new(4));
        write_trace_with_limits(Arc::clone(&recorder), Vec::new(), 5, Duration::ZERO).unwrap();
        assert!(!recorder.is_open());
    }

    #[test]
    fn blocked_output_cannot_extend_media_admission_past_its_lifetime() {
        // Put the recorder beyond its real production lifetime without sleeping
        // ten minutes. A sink then stalls the actual writer's first write.
        let mut recorder = Recorder::new(4);
        recorder.origin = Instant::now() - TRACE_LIFETIME - Duration::from_secs(1);
        let recorder = Arc::new(recorder);
        let (started_tx, started_rx) = std::sync::mpsc::channel();
        let (release_tx, release_rx) = std::sync::mpsc::channel();
        struct BlockedSink {
            started: Option<std::sync::mpsc::Sender<()>>,
            release: std::sync::mpsc::Receiver<()>,
        }
        impl Write for BlockedSink {
            fn write(&mut self, bytes: &[u8]) -> std::io::Result<usize> {
                if let Some(started) = self.started.take() {
                    started.send(()).unwrap();
                    self.release.recv_timeout(Duration::from_secs(3)).unwrap();
                }
                Ok(bytes.len())
            }
            fn flush(&mut self) -> std::io::Result<()> {
                Ok(())
            }
        }
        let worker = {
            let recorder = Arc::clone(&recorder);
            std::thread::spawn(move || {
                write_trace(
                    recorder,
                    BlockedSink {
                        started: Some(started_tx),
                        release: release_rx,
                    },
                )
            })
        };
        started_rx.recv_timeout(Duration::from_secs(3)).unwrap();
        recorder.record(event());
        let stopped = !recorder.is_open();
        let attempts = recorder.attempts.load(Ordering::Acquire) & !CLOSED;
        release_tx.send(()).unwrap();
        worker.join().unwrap().unwrap();
        assert!(
            stopped,
            "blocked output extended media tracing beyond its lifetime"
        );
        assert_eq!(attempts, 0, "expired producer still admitted a trace row");
    }

    #[test]
    fn opt_in_writer_creates_private_numeric_artifact_and_never_overwrites() {
        let path = std::env::temp_dir().join(format!(
            "lumina-stage-trace-test-{}-{}",
            std::process::id(),
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        let child = |enabled: bool| {
            std::process::Command::new(std::env::current_exe().unwrap())
                .args([
                    "--exact",
                    "stage_trace::tests::isolated_process_fixture",
                    "--ignored",
                ])
                .env("LUMINA_STAGE_TRACE_PATH", &path)
                .env("LUMINA_TRACE_TEST_ENABLED", if enabled { "1" } else { "0" })
                .output()
                .unwrap()
        };
        let result = child(true);
        assert!(
            result.status.success(),
            "{}",
            String::from_utf8_lossy(&result.stdout)
        );
        let before = std::fs::read(&path).unwrap();
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            assert_eq!(
                std::fs::metadata(&path).unwrap().permissions().mode() & 0o777,
                0o600
            );
        }
        let records: Vec<serde_json::Value> = before
            .split(|byte| *byte == b'\n')
            .filter(|line| !line.is_empty())
            .map(|line| serde_json::from_slice(line).unwrap())
            .collect();
        assert_eq!(records[0]["schema"], 1);
        let event = records
            .iter()
            .find(|record| record["stage"] == "VideoWrite")
            .unwrap();
        assert_eq!(event["source_pts_us"], 4242);
        assert_eq!(event["detail"], serde_json::json!([7, 0, 0, 0]));
        assert!(event["owner"].as_u64().unwrap() > 0);
        let boundary = records
            .iter()
            .find(|record| record["stage"] == "QuicSocketSend")
            .unwrap();
        assert_eq!(boundary["duration_ns"], 17);
        assert_eq!(boundary["source_pts_us"], 0);
        assert_eq!(boundary["detail"], serde_json::json!([1, 2, 3, 4]));
        assert!(records.iter().any(|record| record["kind"] == "checkpoint"));
        assert!(child(false).status.success());
        assert_eq!(std::fs::read(&path).unwrap(), before);
        std::fs::remove_file(path).unwrap();
    }

    #[test]
    #[ignore = "isolated child process sets the opt-in environment"]
    fn isolated_process_fixture() {
        let expected = std::env::var("LUMINA_TRACE_TEST_ENABLED").unwrap() == "1";
        let owner = owner_id();
        assert_eq!(owner != 0, expected);
        Span::start(Stage::VideoWrite, owner, 4242).finish(Outcome::Success, [7, 0, 0, 0]);
        assert_eq!(enabled(), expected);
        let timestamp = timestamp_ns();
        assert_eq!(timestamp.is_some(), expected);
        record_at(
            Stage::QuicSocketSend,
            owner,
            timestamp.unwrap_or(0),
            17,
            Outcome::Success,
            [1, 2, 3, 4],
        );
        if expected {
            let path = std::env::var_os("LUMINA_STAGE_TRACE_PATH").unwrap();
            let deadline = Instant::now() + Duration::from_secs(3);
            loop {
                let contents = std::fs::read_to_string(&path).unwrap_or_default();
                if contents.contains("VideoWrite")
                    && contents.contains("QuicSocketSend")
                    && contents.contains("checkpoint")
                {
                    break;
                }
                assert!(
                    Instant::now() < deadline,
                    "off-thread writer did not flush event"
                );
                std::thread::sleep(Duration::from_millis(10));
            }
        }
    }
}
