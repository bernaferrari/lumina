//! Pure decisions of the shared capture/encode worker: failure reporting,
//! static-desktop skips, owed encode retries and reconfiguration pacing.

use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;

use lumina_encode::video::PendingOutput;

use crate::frame_analysis::FrameAnalysis;
use crate::sharing_state::VideoServiceStatus;

pub(crate) const CAPTURE_RETRY_INTERVAL: Duration = Duration::from_secs(1);

/// After how many consecutive failures the capture worker reports the video
/// service as stopped with a reason (it keeps retrying regardless).
pub(crate) const CAPTURE_FAILURE_REPORT_AT: u32 = 5;

/// After how many consecutive encode failures the capture worker reports the
/// video service as failed with a reason (it keeps retrying regardless).
pub(crate) const ENCODE_FAILURE_REPORT_AT: u32 = 10;

/// Minimum spacing between viewer-driven reconfiguration attempts once one
/// has failed: the requested config keeps differing from the committed one,
/// and reopening the pipeline + encoder every frame would burn a core.
pub(crate) const RECONFIG_RETRY_INTERVAL: Duration = Duration::from_secs(1);

/// While the video service is failed and no viewer is subscribed, re-attempt
/// the full pipeline open on this cadence so a recovered display or encoder
/// brings video back without waiting for a new viewer to trip over the
/// corpse. Bounded work: one attempt per interval, none once recovered.
pub(crate) const RECOVERY_PROBE_INTERVAL: Duration = Duration::from_secs(5);

/// Repeated failures to open the requested display never re-target another
/// output: the worker keeps retrying the SAME output identity and only an
/// explicit viewer selection re-targets. Past the threshold, the video
/// service is reported stopped with the underlying error.
pub(crate) fn capture_open_failure_status(
    failures: u32,
    display: usize,
    error: &str,
) -> Option<VideoServiceStatus> {
    (failures >= CAPTURE_FAILURE_REPORT_AT).then(|| {
        VideoServiceStatus::failed(format!(
            "selected display unavailable (display {display}: {error})"
        ))
    })
}

/// Readiness rule for the shared capture/encode worker: `ready` means
/// encoded output was actually produced and delivered — never merely that
/// the encoder opened. One delivered frame is the bound (the smallest count
/// for which the claim is true); a frame that only fed the encoder's
/// one-frame lookahead (zero packets) leaves the current status untouched.
pub(crate) fn video_status_after_encode(
    current: VideoServiceStatus,
    delivered_packets: usize,
) -> VideoServiceStatus {
    if delivered_packets > 0 {
        VideoServiceStatus::ready()
    } else {
        current
    }
}

/// Map a capture worker termination to the published video status. The
/// encode loop never returns normally, so any exit — clean return, startup
/// error, or panic caught at the thread boundary — means video is down
/// while control-only sessions keep working.
pub(crate) fn capture_worker_exit_status(
    outcome: std::thread::Result<Result<(), String>>,
) -> VideoServiceStatus {
    match outcome {
        Ok(Ok(())) => VideoServiceStatus::failed("capture worker exited unexpectedly"),
        Ok(Err(reason)) => VideoServiceStatus::failed(reason),
        Err(payload) => VideoServiceStatus::failed(format!(
            "capture worker panicked: {}",
            panic_message(payload.as_ref())
        )),
    }
}

pub(crate) fn panic_message(payload: &(dyn std::any::Any + Send)) -> String {
    if let Some(message) = payload.downcast_ref::<&'static str>() {
        (*message).to_owned()
    } else if let Some(message) = payload.downcast_ref::<String>() {
        message.clone()
    } else {
        "unknown panic payload".to_owned()
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum StaticCaptureAction {
    Encode,
    FlushPending,
    Skip,
}

/// Optional CPU-H264 convergence: hard eight-frame limit and soft byte allowance.
/// Every encoded reference is sent; the final packet may exceed the allowance.
#[derive(Default)]
pub(crate) struct StaticRefinement {
    pub(crate) frames_left: u8,
    pub(crate) bytes_left: u64,
    pub(crate) reference_invalid: bool,
}
impl StaticRefinement {
    pub(crate) fn restart(&mut self, bitrate_kbps: u32, fps: u32) {
        self.frames_left = 8;
        self.bytes_left = u64::from(bitrate_kbps) * 1000 / u64::from(fps.max(1));
    }
    pub(crate) fn available(&self) -> bool {
        self.frames_left > 0 && self.bytes_left > 0
    }
    pub(crate) fn abort(&mut self) {
        self.frames_left = 0;
        self.bytes_left = 0;
        self.reference_invalid = true;
    }
    pub(crate) fn record_output(&mut self, bytes: u64) {
        self.frames_left = self.frames_left.saturating_sub(1);
        self.bytes_left = self.bytes_left.saturating_sub(bytes);
    }
}

/// The capture/encode loop's encode-attempt bookkeeping.
///
/// `FrameAnalysis::diff` adopts every capture as its comparison baseline
/// BEFORE the encode of that capture runs. When an encode then fails, the
/// baseline describes a frame the viewer never received: if the desktop
/// stays unchanged from there on, every later capture compares as static,
/// the skip branches never re-attempt, and the viewer keeps the last
/// delivered frame forever — with readiness retained and the failure
/// streak frozen, because no second attempt ever happens to grow it.
///
/// Every failed encode therefore owes a retry that cannot be skipped away:
///
/// - [`Self::note_encode_failure`] invalidates the differ baseline (the
///   next identical capture compares as fully dirty), forces the retry to
///   be encoded as a keyframe — a fresh reference after the dropped frame —
///   and sets the owed flag that both skip decisions consult before any
///   skip, for every backend. That explicitly includes the
///   `pending_output() == None` encoders, which have no flush budget that
///   would otherwise force the issue.
/// - The retry happens on the very next captured frame at the normal frame
///   pacing (the failure branch already sleeps exactly one frame interval).
/// - The consecutive-failure streak is kept, so a persistent failure still
///   crosses [`ENCODE_FAILURE_REPORT_AT`] and reports the video service as
///   failed while the worker keeps retrying.
#[derive(Debug)]
pub(crate) struct EncodeRetryState {
    /// Encode the next attempt as a keyframe.
    pub(crate) force_keyframe: bool,
    /// A previously failed encode still owes the viewer its frame.
    pub(crate) owed: bool,
    /// Consecutive failed encode attempts.
    pub(crate) failures: u32,
}

impl EncodeRetryState {
    /// Fresh loop start, and every committed pipeline replacement: the
    /// first frame of a pipeline is always a keyframe baseline and owes
    /// nothing.
    pub(crate) fn fresh_pipeline() -> Self {
        Self {
            force_keyframe: true,
            owed: false,
            failures: 0,
        }
    }

    pub(crate) fn note_encode_failure(&mut self, differ: &mut FrameAnalysis) {
        self.failures = self.failures.saturating_add(1);
        differ.reset();
        self.force_keyframe = true;
        self.owed = true;
    }

    /// The encode call itself succeeded (even if the one-frame lookahead
    /// has not released its packet yet): the streak and any owed retry
    /// clear, and later frames follow the normal skip rules again.
    pub(crate) fn note_encode_success(&mut self) {
        self.failures = 0;
        self.force_keyframe = false;
        self.owed = false;
    }
}

pub(crate) fn static_capture_action(
    force_keyframe: bool,
    dirty_empty: bool,
    pending_output: PendingOutput,
    encode_retry_owed: bool,
) -> StaticCaptureAction {
    if force_keyframe || encode_retry_owed || !dirty_empty {
        StaticCaptureAction::Encode
    } else if pending_output.can_flush() {
        StaticCaptureAction::FlushPending
    } else {
        StaticCaptureAction::Skip
    }
}

/// Stamps the shared idle-healthy signal ([`AtomicU64`] of UNIX millis) at
/// the moment the capture/encode loop takes a DELIBERATE skip branch:
/// capture succeeded, the desktop is unchanged, and the encode is skipped
/// on purpose. Called on the exact static-skip branch, never on encode,
/// flush, capture-failure, or
/// encode-failure paths — the control loop relays a fresh stamp to viewers
/// as [`lumina_core::control::MSG_DESKTOP_IDLE`] so their video-health
/// policy can say "idle but healthy" instead of "interrupted".
pub(crate) fn note_deliberate_capture_skip(idle_signal: &AtomicU64, now_ms: u64) {
    idle_signal.store(now_ms, Ordering::Relaxed);
}

/// The capture/encoder configuration the capture/encode loop is currently
/// committed to. A viewer-driven reconfiguration swaps this **atomically**:
/// the replacement pipeline and encoder are both opened first, and all
/// fields (plus the objects they describe) switch together or not at all.
/// On a failed reopen the struct keeps describing the OLD pipeline, so the
/// published config never lies about what is streaming, and the still-pending
/// request retries on the [`RECONFIG_RETRY_INTERVAL`] cadence.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct ActivePipeline {
    pub(crate) display: usize,
    pub(crate) max_width: u32,
    pub(crate) max_height: u32,
    pub(crate) bitrate_kbps: u32,
    pub(crate) fps: u32,
    pub(crate) matrix: lumina_encode::yuv::ColorMatrix,
}

impl ActivePipeline {
    pub(crate) fn differs_from(
        &self,
        display: usize,
        max_width: u32,
        max_height: u32,
        bitrate_kbps: u32,
        fps: u32,
        matrix: lumina_encode::yuv::ColorMatrix,
    ) -> bool {
        self.display != display
            || self.max_width != max_width
            || self.max_height != max_height
            || self.bitrate_kbps != bitrate_kbps
            || self.fps != fps
            || self.matrix != matrix
    }
}

/// Pure reconfiguration decision: which config is committed after a
/// reconfiguration attempt. A successful replacement open commits the
/// requested config; a failed one keeps the previous config (and with it the
/// previous encoder — the two are only ever swapped together).
pub(crate) fn reconfig_decision(
    requested: &ActivePipeline,
    active: &ActivePipeline,
    opened: bool,
) -> ActivePipeline {
    if opened {
        *requested
    } else {
        *active
    }
}

/// Consecutive-encode-failure threshold crossing, mirroring
/// [`capture_open_failure_status`]: below the threshold the worker keeps
/// trying silently; at it the video service is reported failed with the
/// underlying error.
pub(crate) fn encode_failure_status(
    encode_failures: u32,
    error: &str,
) -> Option<VideoServiceStatus> {
    (encode_failures >= ENCODE_FAILURE_REPORT_AT)
        .then(|| VideoServiceStatus::failed(format!("video encode failed repeatedly ({error})")))
}

/// A pending viewer-driven reconfiguration is retried at most once per
/// [`RECONFIG_RETRY_INTERVAL`], and only while the request still differs
/// from the committed config.
pub(crate) fn reconfig_retry_due(config_differs: bool, since_last_attempt: Duration) -> bool {
    config_differs && since_last_attempt >= RECONFIG_RETRY_INTERVAL
}

/// While the worker is failed, the idle loop (zero video subscribers)
/// re-attempts the full pipeline open once per [`RECOVERY_PROBE_INTERVAL`].
/// A healthy or initializing worker never probes.
pub(crate) fn recovery_probe_due(video_failed: bool, since_last_probe: Duration) -> bool {
    video_failed && since_last_probe >= RECOVERY_PROBE_INTERVAL
}
