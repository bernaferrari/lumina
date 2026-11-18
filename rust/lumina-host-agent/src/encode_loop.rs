//! One viewer's encoder: waits for demand, follows the viewer's stream
//! settings and display selection, and publishes encoded frames.

use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::thread;
use std::time::{Duration, Instant};

use lumina_capture::{CapturedFrame, DirtyRect, downscale_cpu_frame};
use lumina_core::capabilities::VideoCodec;
use lumina_encode::video::{
    EncodedVideoFrame, EncoderPreference, PendingOutput, VideoEncoderBackend, VideoEncoderConfig,
};
use lumina_encode::{MotionMetrics, compute_motion_diff};
use parking_lot::Mutex;
use tracing::{debug, info, warn};

use crate::capture_fanout::{CaptureFanout, CaptureSubscription, SecondaryCaptures};
use crate::capture_policy::*;
use crate::display_selection::{DisplayRequest, DisplaySelection};
use crate::encoder_runtime::EncoderRuntime;
use crate::frame_analysis::FrameAnalysis;
use crate::now_millis;
use crate::sharing_state::{SharingState, VideoServiceStatus};
use crate::stream_runtime::StreamRuntimeConfig;

/// Everything one viewer's encode loop is wired to.
pub(crate) struct EncodeLoop {
    pub(crate) display_index: Arc<DisplaySelection>,
    pub(crate) stream_config: Arc<StreamRuntimeConfig>,
    pub(crate) packet_tx: tokio::sync::broadcast::Sender<EncodedVideoFrame>,
    pub(crate) speed_preset: u8,
    pub(crate) video_codec: VideoCodec,
    pub(crate) encoder_preference: EncoderPreference,
    pub(crate) encoder_runtime: Arc<EncoderRuntime>,
    pub(crate) sharing_state: SharingState,
    pub(crate) desktop_idle_signal: Arc<AtomicU64>,
    pub(crate) shared_capture: Arc<CaptureFanout>,
    pub(crate) default_display: Arc<DisplaySelection>,
    pub(crate) secondary: Option<Arc<SecondaryCaptures>>,
    pub(crate) stop: Arc<AtomicBool>,
}

/// The loop's fixed wiring, shared by every step.
struct EncodeContext {
    display_index: Arc<DisplaySelection>,
    stream_config: Arc<StreamRuntimeConfig>,
    packet_tx: tokio::sync::broadcast::Sender<EncodedVideoFrame>,
    speed_preset: u8,
    video_codec: VideoCodec,
    encoder_runtime: Arc<EncoderRuntime>,
    sharing_state: SharingState,
    desktop_idle_signal: Arc<AtomicU64>,
    shared_capture: Arc<CaptureFanout>,
    default_display: Arc<DisplaySelection>,
    secondary: Option<Arc<SecondaryCaptures>>,
}

impl EncodeContext {
    fn subscribe(&self, request: &DisplayRequest) -> Option<CaptureSubscription> {
        let primary = self.default_display.request();
        if request.name == primary.name
            && (request.name.is_some() || request.index == primary.index)
        {
            Some(self.shared_capture.subscribe())
        } else {
            self.secondary.as_ref()?.subscribe(request)
        }
    }
}

/// What the loop owns and replaces as settings, outputs and encoders change.
struct EncodeState {
    active: ActivePipeline,
    capture: Option<CaptureSubscription>,
    capture_request: Option<DisplayRequest>,
    encoder: VideoEncoderBackend,
    encoder_preference: EncoderPreference,
    video_failed: bool,
    previous: Option<Arc<CapturedFrame>>,
    /// Encode-attempt bookkeeping: the keyframe baseline, the retry an
    /// encode failure owes the viewer, and the consecutive-failure streak
    /// reported past ENCODE_FAILURE_REPORT_AT (see EncodeRetryState).
    retry: EncodeRetryState,
    refinement: StaticRefinement,
    encoder_generation_changed: bool,
    frame_interval: Duration,
    next_frame: Instant,
    /// Exact static detection skips all encoding work on an unchanged desktop.
    /// CPU H264 retains shared pixels; other encoders keep their tile regions.
    differ: FrameAnalysis,
    /// Reusable encode-output buffer: cleared (not reallocated) each frame. The
    /// capture loop is single-threaded, but a `parking_lot::Mutex` keeps the
    /// pool borrow discipline explicit and costs only ~ns uncontended.
    packet_pool: Mutex<Vec<EncodedVideoFrame>>,
    /// Consecutive capture_frame failures; reported as a stopped video
    /// service past the threshold.
    frame_failures: u32,
    /// Pacing timestamps for the bounded reconfiguration and recovery-probe
    /// retry loops.
    last_reconfig_attempt: Instant,
    last_recovery_probe: Instant,
    encoded_generation: Option<u64>,
    profiled_frames: u64,
}

/// A captured frame of the viewer's currently selected output.
struct SelectedCapture {
    raw_frame: Arc<CapturedFrame>,
    frame_selection: DisplayRequest,
    timings: FrameTimings,
}

/// Per-frame stage timings, in microseconds.
#[derive(Clone, Copy, Default)]
struct FrameTimings {
    capture_wait_us: u64,
    capture_us: u64,
    scale_us: u64,
    analysis_us: u64,
    encode_us: u64,
}

/// What exact differencing and motion estimation decided for one frame.
struct AnalyzedFrame {
    dirty: Vec<DirtyRect>,
    flush_pending: bool,
    motion: MotionMetrics,
    refinement: bool,
}

pub(crate) fn run_encode_loop(encode: EncodeLoop) -> Result<(), String> {
    run_encode_loop_with_open(encode, open_encoder)
}

fn run_encode_loop_with_open(
    encode: EncodeLoop,
    mut open: impl FnMut(
        VideoCodec,
        &ActivePipeline,
        u8,
        EncoderPreference,
    ) -> lumina_core::error::Result<VideoEncoderBackend>,
) -> Result<(), String> {
    let EncodeLoop {
        display_index,
        stream_config,
        packet_tx,
        speed_preset,
        video_codec,
        encoder_preference: startup_preference,
        encoder_runtime,
        sharing_state,
        desktop_idle_signal,
        shared_capture,
        default_display,
        secondary,
        stop,
    } = encode;
    let context = EncodeContext {
        display_index,
        stream_config,
        packet_tx,
        speed_preset,
        video_codec,
        encoder_runtime,
        sharing_state,
        desktop_idle_signal,
        shared_capture,
        default_display,
        secondary,
    };

    while !stop.load(Ordering::Acquire) {
        // Control-only connections and an unused publication must not allocate an
        // encoder or activate capture. A subscription proves demand; Drop cancels
        // this bounded wait along with the viewer's media lifetime.
        while context.packet_tx.receiver_count() == 0 {
            if stop.load(Ordering::Acquire) {
                return Ok(());
            }
            thread::park();
        }
        let (max_width, max_height, bitrate_kbps, fps, color_matrix) =
            context.stream_config.snapshot();
        let frame_interval = Duration::from_micros(1_000_000 / u64::from(fps.max(1)));
        let active = ActivePipeline {
            display: context.display_index.index(),
            max_width,
            max_height,
            bitrate_kbps,
            fps,
            matrix: color_matrix,
        };
        let pending = context.encoder_runtime.pending();
        let encoder_preference = pending.map_or_else(
            || {
                context
                    .encoder_runtime
                    .preference_for_open(startup_preference)
            },
            |(_, preference)| preference,
        );
        let encoder = match open(
            context.video_codec,
            &active,
            context.speed_preset,
            encoder_preference,
        ) {
            Ok(encoder) => {
                if let Some((id, preference)) = pending
                    && !context.encoder_runtime.acknowledge(id, preference)
                {
                    continue;
                }
                encoder
            }
            Err(error) => {
                if let Some((id, _)) = pending {
                    context.encoder_runtime.fail(id, error.to_string());
                }
                let reason = format!("{:?} encoder is unavailable ({error})", context.video_codec);
                context
                    .sharing_state
                    .set_video(VideoServiceStatus::failed(reason));
                let retry_at = Instant::now() + RECOVERY_PROBE_INTERVAL;
                while !stop.load(Ordering::Acquire) && context.packet_tx.receiver_count() != 0 {
                    let remaining = retry_at.saturating_duration_since(Instant::now());
                    if remaining.is_zero() {
                        break;
                    }
                    thread::park_timeout(remaining);
                }
                continue;
            }
        };
        // Capture pipeline and encoder are open, but readiness is only claimed
        // once encoded output has actually been produced (see the ready rule at
        // the encode step below). Publishing `initializing` also clears any
        // failed status left over from the bounded startup retry loop above.
        let video_failed = false;
        context
            .sharing_state
            .set_video(VideoServiceStatus::initializing());
        let retry = EncodeRetryState::fresh_pipeline();
        let next_frame = Instant::now();
        let differ = FrameAnalysis::for_encoder(&encoder);
        let packet_pool = Mutex::new(Vec::<EncodedVideoFrame>::new());
        let last_reconfig_attempt = Instant::now();
        let last_recovery_probe = Instant::now();
        let mut state = EncodeState {
            active,
            capture: None,
            capture_request: None,
            encoder,
            encoder_preference,
            video_failed,
            previous: None,
            retry,
            refinement: StaticRefinement::default(),
            encoder_generation_changed: false,
            frame_interval,
            next_frame,
            differ,
            packet_pool,
            frame_failures: 0,
            last_reconfig_attempt,
            last_recovery_probe,
            encoded_generation: None,
            profiled_frames: 0,
        };
        let mut idle_since = None;
        while !stop.load(Ordering::Acquire) {
            state.recover_pipeline(&context);
            if context.packet_tx.receiver_count() == 0 {
                let deadline = *idle_since.get_or_insert_with(|| {
                    state.idle();
                    Instant::now() + Duration::from_secs(2)
                });
                let remaining = deadline.saturating_duration_since(Instant::now());
                if remaining.is_zero() {
                    break;
                }
                thread::park_timeout(remaining);
                continue;
            }
            idle_since = None;
            state.apply_pending_encoder(&context);
            state.apply_requested_config(&context);
            let Some(SelectedCapture {
                raw_frame,
                frame_selection,
                mut timings,
            }) = state.capture_selected_frame(&context)
            else {
                continue;
            };
            let Some(frame) = state.prepare_frame(&context, raw_frame, &mut timings) else {
                continue;
            };
            let Some(analyzed) = state.analyze_frame(&context, &frame, &mut timings) else {
                continue;
            };
            let Some(packet_buf) = state.encode_frame(&context, &frame, &analyzed, &mut timings)
            else {
                continue;
            };
            state.publish_frame(&context, frame, packet_buf, &frame_selection, timings);
        }
    }
    Ok(())
}

impl EncodeState {
    /// No viewer is subscribed: stop capturing.
    fn idle(&mut self) {
        self.refinement = StaticRefinement::default();
        if let Some(capture) = self.capture.as_mut() {
            capture.pause();
        }
        // A broadcast channel without viewers is idle, not disconnected.
        // Keep the worker alive for a later connection, without capturing.
        self.retry.force_keyframe = true;
        self.next_frame = Instant::now();
    }

    fn recover_pipeline(&mut self, ctx: &EncodeContext) {
        if recovery_probe_due(self.video_failed, self.last_recovery_probe.elapsed()) {
            self.last_recovery_probe = Instant::now();
            // Retry a failed pipeline on the same cadence with or without viewers.
            let (max_width, max_height, bitrate_kbps, fps, color_matrix) =
                ctx.stream_config.snapshot();
            let requested_display = ctx.display_index.index();
            let requested = ActivePipeline {
                display: requested_display,
                max_width,
                max_height,
                bitrate_kbps,
                fps,
                matrix: color_matrix,
            };
            let probe = open_encoder(
                ctx.video_codec,
                &requested,
                ctx.speed_preset,
                self.encoder_preference,
            );
            match probe {
                Ok(new_encoder) => {
                    self.capture = None;
                    self.capture_request = None;
                    self.encoder = new_encoder;
                    self.encoded_generation = None;
                    self.encoder_generation_changed = true;
                    self.active = requested;
                    self.frame_interval = Duration::from_micros(1_000_000 / u64::from(fps.max(1)));
                    self.next_frame = Instant::now();
                    self.previous = None;
                    self.differ = FrameAnalysis::for_encoder(&self.encoder);
                    self.retry = EncodeRetryState::fresh_pipeline();
                    self.refinement = StaticRefinement::default();
                    self.frame_failures = 0;
                    self.video_failed = false;
                    // A published frame confirms that the reopened pipeline works.
                    ctx.sharing_state
                        .set_video(VideoServiceStatus::initializing());
                    info!(
                        "recovery probe reopened the video pipeline (display {requested_display})"
                    );
                }
                Err(error) => {
                    debug!(
                        "recovery probe still failing (display {requested_display}: {error}); \
                         next attempt in {:?}",
                        RECOVERY_PROBE_INTERVAL
                    );
                }
            }
        }
    }

    /// Adopts an encoder preference switch requested at runtime once its
    /// replacement encoder is open.
    fn apply_pending_encoder(&mut self, ctx: &EncodeContext) {
        if let Some((id, preference)) = ctx.encoder_runtime.pending() {
            match open_encoder(ctx.video_codec, &self.active, ctx.speed_preset, preference) {
                Ok(candidate) if ctx.encoder_runtime.acknowledge(id, preference) => {
                    self.encoder = candidate;
                    self.encoder_preference = preference;
                    self.encoder_generation_changed = true;
                    self.previous = None;
                    self.differ = FrameAnalysis::for_encoder(&self.encoder);
                    self.retry = EncodeRetryState::fresh_pipeline();
                    self.refinement = StaticRefinement::default();
                }
                Ok(_) => {} // Superseded while opening; discard this candidate.
                Err(error) => ctx.encoder_runtime.fail(id, error.to_string()),
            }
        }
    }

    /// Follows the viewer's requested display and stream settings. The
    /// encoder and the committed config switch together or not at all.
    fn apply_requested_config(&mut self, ctx: &EncodeContext) {
        self.retry.force_keyframe |= ctx.stream_config.take_keyframe_request();
        let (max_width, max_height, bitrate_kbps, fps, color_matrix) = ctx.stream_config.snapshot();
        let requested_display = ctx.display_index.index();
        let reconfig_requested = self.active.differs_from(
            requested_display,
            max_width,
            max_height,
            bitrate_kbps,
            fps,
            color_matrix,
        );
        if reconfig_retry_due(reconfig_requested, self.last_reconfig_attempt.elapsed()) {
            self.last_reconfig_attempt = Instant::now();
            let target_display = requested_display;
            let requested = ActivePipeline {
                display: target_display,
                max_width,
                max_height,
                bitrate_kbps,
                fps,
                matrix: color_matrix,
            };
            // Open the replacement encoder before committing this viewer's
            // configuration. Shared capture remains open and other viewers
            // continue. Failed requests retry on the paced cadence.
            match open_encoder(
                ctx.video_codec,
                &requested,
                ctx.speed_preset,
                self.encoder_preference,
            ) {
                Ok(new_encoder) => {
                    self.active = reconfig_decision(&requested, &self.active, true);
                    self.capture = None;
                    self.capture_request = None;
                    self.encoder = new_encoder;
                    self.encoded_generation = None;
                    self.frame_interval = Duration::from_micros(1_000_000 / u64::from(fps.max(1)));
                    self.next_frame = Instant::now();
                    self.previous = None;
                    self.differ = FrameAnalysis::for_encoder(&self.encoder);
                    self.retry = EncodeRetryState::fresh_pipeline();
                    self.refinement = StaticRefinement::default();
                    self.video_failed = false;
                    // The new pipeline is unproven until it encodes.
                    ctx.sharing_state
                        .set_video(VideoServiceStatus::initializing());
                    info!(
                        "stream config updated — display={} {}x{} {}kbps {}fps {:?}",
                        self.active.display,
                        self.active.max_width,
                        self.active.max_height,
                        self.active.bitrate_kbps,
                        self.active.fps,
                        self.active.matrix
                    );
                }
                Err(error) => {
                    // Keep the working encoder and its committed settings.
                    warn!(
                        "encoder reopen failed ({error}); keeping previous capture \
                                 pipeline, encoder and config (display={} {}x{})",
                        self.active.display, self.active.max_width, self.active.max_height
                    );
                }
            }
        }
    }

    /// Captures the next frame of the selected output. `None` skips this
    /// iteration: a capture outage, a selection still settling, or an
    /// encoder that could not be recreated for a newly selected output.
    fn capture_selected_frame(&mut self, ctx: &EncodeContext) -> Option<SelectedCapture> {
        let capture_started = Instant::now();
        let request = ctx.display_index.request();
        if !self.capture_request.as_ref().is_some_and(|previous| {
            previous.generation == request.generation && previous.name == request.name
        }) || self.capture.is_none()
        {
            self.capture = ctx.subscribe(&request);
            self.capture_request = Some(request.clone());
        }
        let Some(capture) = self.capture.as_mut() else {
            thread::sleep(CAPTURE_RETRY_INTERVAL);
            return None;
        };
        let raw_frame = match capture.capture_frame() {
            Ok(frame) => {
                if self.frame_failures > 0 {
                    // Frames flow again after a reported outage: force a
                    // keyframe so the recovered frame is actually encoded
                    // and readiness re-proven (see the ready rule at the
                    // encode step) instead of staying `failed` on a desktop
                    // that happens to be identical to the pre-outage one.
                    self.retry.force_keyframe = true;
                    self.frame_failures = 0;
                }
                frame
            }
            Err(error) => {
                self.frame_failures = self.frame_failures.saturating_add(1);
                warn!("screen frame unavailable ({error}); retrying in 1s");
                if self.frame_failures >= CAPTURE_FAILURE_REPORT_AT {
                    self.video_failed = true;
                    ctx.sharing_state
                        .set_video(VideoServiceStatus::failed(format!(
                            "screen frame unavailable (display {}: {error})",
                            self.active.display
                        )));
                }
                thread::sleep(CAPTURE_RETRY_INTERVAL);
                return None;
            }
        };
        let captured = capture.selection_request()?;
        if captured.name != request.name
            || (request.name.is_none() && captured.index != request.index)
        {
            return None;
        }
        let frame_selection = request;
        ctx.display_index.with_current(&frame_selection, || ())?;
        if self.encoded_generation != Some(frame_selection.generation) {
            if self.encoded_generation.is_some() {
                // Recreate rather than merely request a keyframe: hardware
                // lookahead can otherwise release an old output's queued frame.
                match open_encoder(
                    ctx.video_codec,
                    &self.active,
                    ctx.speed_preset,
                    self.encoder_preference,
                ) {
                    Ok(replacement) => self.encoder = replacement,
                    Err(error) => {
                        self.video_failed = true;
                        ctx.sharing_state
                            .set_video(VideoServiceStatus::failed(format!(
                                "Selected screen encoder is unavailable: {error}"
                            )));
                        thread::sleep(CAPTURE_RETRY_INTERVAL);
                        return None;
                    }
                }
            }
            self.encoded_generation = Some(frame_selection.generation);
            self.previous = None;
            self.differ = FrameAnalysis::for_encoder(&self.encoder);
            self.retry = EncodeRetryState::fresh_pipeline();
            self.refinement = StaticRefinement::default();
        }
        let capture_wait_us = capture_started.elapsed().as_micros() as u64;
        let capture_us = capture
            .last_frame_timing()
            .map(|timing| timing.0.saturating_add(timing.1))
            .unwrap_or(capture_wait_us);
        Some(SelectedCapture {
            raw_frame,
            frame_selection,
            timings: FrameTimings {
                capture_wait_us,
                capture_us,
                ..FrameTimings::default()
            },
        })
    }

    /// Follows a re-enumerated output, then brings the frame to CPU pixels
    /// and the committed size where the encoder needs them. `None` skips a
    /// frame that could not be resized.
    fn prepare_frame(
        &mut self,
        ctx: &EncodeContext,
        mut raw_frame: Arc<CapturedFrame>,
        timings: &mut FrameTimings,
    ) -> Option<Arc<CapturedFrame>> {
        let preparation_started = Instant::now();
        if let Some(recovered_display) = self
            .capture
            .as_ref()
            .and_then(CaptureSubscription::active_display_index)
            && recovered_display != self.active.display
        {
            info!(
                "capture output re-enumerated: display {} -> {recovered_display}",
                self.active.display
            );
            self.active.display = recovered_display;
            // Only the shared capture producer may update the selected
            // output index; an encoder can still hold an older frame.
            self.previous = None;
            self.differ.reset();
            self.refinement = StaticRefinement::default();
            self.retry.force_keyframe = true;
        }
        let zero_copy =
            raw_frame.prefers_zero_copy_encode(self.active.max_width, self.active.max_height);
        if !zero_copy {
            if raw_frame.data.is_empty() {
                Arc::make_mut(&mut raw_frame).ensure_cpu_pixels();
            }
            if let Some(prev) = &mut self.previous
                && prev.data.is_empty()
            {
                Arc::make_mut(prev).ensure_cpu_pixels();
            }
        }
        if ctx.encoder_runtime.activity_active() {
            ctx.encoder_runtime
                .paint_activity(Arc::make_mut(&mut raw_frame));
        }
        let frame = if raw_frame.width <= self.active.max_width
            && raw_frame.height <= self.active.max_height
        {
            raw_frame
        } else {
            match downscale_cpu_frame(&raw_frame, self.active.max_width, self.active.max_height) {
                Ok(frame) => Arc::new(frame),
                Err(error) => {
                    warn!("frame resize failed: {error}");
                    return None;
                }
            }
        };

        timings.scale_us = preparation_started.elapsed().as_micros() as u64;
        Some(frame)
    }

    /// Exact static-desktop detection and motion estimation. `None` means
    /// the capture was skipped on purpose, already paced to the next frame.
    fn analyze_frame(
        &mut self,
        ctx: &EncodeContext,
        frame: &Arc<CapturedFrame>,
        timings: &mut FrameTimings,
    ) -> Option<AnalyzedFrame> {
        let analysis_started = Instant::now();

        // --- Exact frame differencing (static-desktop skip) ------------------
        // CPU H264 only needs exact changed/unchanged detection; it ignores
        // tile regions. Other encoders retain the exact 32×32 tile comparison.
        // A fully static desktop
        // yields zero dirty regions → we skip the encode entirely (no YUV
        // conversion, no encoder work, no packet allocation). On a differ error
        // we fall back to "everything dirty" so the frame is still encoded.
        let dirty = self.differ.diff(frame).unwrap_or_else(|_| {
            vec![DirtyRect {
                x: 0,
                y: 0,
                width: frame.width,
                height: frame.height,
            }]
        });
        // Static AV1 captures may skip work, except when the encoder explicitly
        // grants a bounded duplicate budget to release a buffered real frame.
        let static_action = static_capture_action(
            self.retry.force_keyframe,
            dirty.is_empty(),
            self.encoder.pending_output(),
            self.retry.owed,
        );
        let cpu_h264 = self.encoder.runtime_name() == "openh264";
        if cpu_h264 && (!dirty.is_empty() || self.retry.force_keyframe) {
            self.refinement
                .restart(self.active.bitrate_kbps, self.active.fps);
        }
        let refinement =
            cpu_h264 && static_action == StaticCaptureAction::Skip && self.refinement.available();
        if static_action == StaticCaptureAction::Skip && !refinement {
            debug!(pending = ?self.encoder.pending_output(), "Skipping encode: frame identical");
            // Deliberate skip on an unchanged desktop: the viewer's health
            // policy may count this as idle-but-healthy (see
            // `note_deliberate_capture_skip`).
            note_deliberate_capture_skip(&ctx.desktop_idle_signal, now_millis());
            self.pace_next_frame();
            return None;
        }
        let flush_pending = static_action == StaticCaptureAction::FlushPending;
        let full_frame = dirty.len() == 1
            && dirty[0].x == 0
            && dirty[0].y == 0
            && dirty[0].width == frame.width
            && dirty[0].height == frame.height;
        if !full_frame {
            debug!(
                "Encoding {} dirty region(s) of {}×{} (partial update)",
                dirty.len(),
                frame.width,
                frame.height
            );
        }

        let motion = if flush_pending || !self.encoder.uses_motion_tuning() {
            MotionMetrics::default()
        } else {
            self.previous
                .as_ref()
                .map(|prev| MotionMetrics::from_diff(&compute_motion_diff(prev, frame)))
                .unwrap_or_default()
        };
        // Motion estimates tune quality; they must never discard visible
        // changes. The exact comparison above already skips unchanged
        // captures. Sampling can miss a cursor, caret or single text edit,
        // and FrameAnalysis has adopted this frame before encoding it.

        timings.analysis_us = analysis_started.elapsed().as_micros() as u64;
        Some(AnalyzedFrame {
            dirty,
            flush_pending,
            motion,
            refinement,
        })
    }

    /// Encodes into the pooled output buffer. A failed encode owes the
    /// viewer a retry and is paced like a frame; it yields `None`.
    fn encode_frame(
        &mut self,
        ctx: &EncodeContext,
        frame: &Arc<CapturedFrame>,
        analyzed: &AnalyzedFrame,
        timings: &mut FrameTimings,
    ) -> Option<Vec<EncodedVideoFrame>> {
        // --- Encode into a pooled output buffer ------------------------------
        // The buffer is borrowed from `packet_pool`, filled, drained onto the
        // broadcast channel, then returned — its capacity is reused across
        // frames instead of allocating a fresh Vec every time.
        let mut packet_buf = std::mem::take(&mut *self.packet_pool.lock());
        let encode_started = Instant::now();
        let encode_result = if analyzed.flush_pending {
            debug!("Flushing one bounded AV1 duplicate");
            self.encoder.flush_pending_into(frame, &mut packet_buf)
        } else {
            self.encoder.encode_into(
                frame,
                self.retry.force_keyframe || self.refinement.reference_invalid,
                &analyzed.motion,
                &analyzed.dirty,
                &mut packet_buf,
            )
        };
        if let Err(error) = encode_result {
            if analyzed.refinement {
                // Optional convergence must not turn an unchanged screen into
                // an endless retry loop. Resume with IDR on the next real update.
                self.refinement.abort();
                packet_buf.clear();
                *self.packet_pool.lock() = packet_buf;
                self.pace_next_frame();
                return None;
            }
            // The retry obligation (see EncodeRetryState): the differ has
            // already adopted this capture as its baseline, so without
            // invalidating it a subsequently unchanged desktop would skip
            // the re-attempt forever and the viewer would keep the last
            // delivered frame.
            self.retry.note_encode_failure(&mut self.differ);
            warn!(
                "video encode failed ({error}); attempt {}",
                self.retry.failures
            );
            // A post-ready encoder that keeps failing must not stay Ready
            // forever: past the bounded streak the service is reported
            // failed with its reason while the worker keeps retrying.
            if let Some(status) = encode_failure_status(self.retry.failures, &error.to_string()) {
                self.video_failed = true;
                ctx.sharing_state.set_video(status);
            }
            packet_buf.clear();
            *self.packet_pool.lock() = packet_buf;
            self.pace_next_frame();
            return None;
        }
        // The encode call itself succeeded (even if the one-frame lookahead
        // has not released its packet yet): the failure streak and any owed
        // retry clear.
        if analyzed.refinement {
            self.refinement
                .record_output(packet_buf.iter().map(|p| p.data.len() as u64).sum());
        }
        if !packet_buf.is_empty() {
            self.refinement.reference_invalid = false;
        }
        self.retry.note_encode_success();
        let encode_us = encode_started.elapsed().as_micros() as u64;
        timings.encode_us = encode_us;
        if !packet_buf.is_empty() {
            ctx.encoder_runtime.commit(
                &self.encoder,
                frame.width,
                frame.height,
                self.active.fps,
                self.active.bitrate_kbps,
                self.encoder_generation_changed,
            );
            self.encoder_generation_changed = false;
            ctx.encoder_runtime.record(
                packet_buf.len() as u64,
                packet_buf
                    .iter()
                    .map(|packet| packet.data.len() as u64)
                    .sum(),
                encode_us,
            );
        }
        Some(packet_buf)
    }

    /// Publishes the encoded packets for the selected output, applies the
    /// readiness rule, and paces to the next frame.
    fn publish_frame(
        &mut self,
        ctx: &EncodeContext,
        frame: Arc<CapturedFrame>,
        mut packet_buf: Vec<EncodedVideoFrame>,
        frame_selection: &DisplayRequest,
        timings: FrameTimings,
    ) {
        let FrameTimings {
            capture_wait_us,
            capture_us,
            scale_us,
            analysis_us,
            encode_us,
        } = timings;
        self.profiled_frames += 1;
        if self.profiled_frames.is_multiple_of(60) {
            info!(
                capture_us,
                capture_wait_us, scale_us, analysis_us, encode_us, "native pipeline timing"
            );
        }
        lumina_core::pipeline_latency::record_sample(
            lumina_core::pipeline_latency::PipelineSample {
                capture_us: Some(
                    capture_us
                        .saturating_add(scale_us)
                        .saturating_add(analysis_us),
                ),
                encode_us: Some(encode_us),
                ..Default::default()
            },
        );
        let frame_timestamp_us = frame.timestamp_us;
        self.previous = if self.encoder.uses_motion_tuning()
            || self.encoder.pending_output() != PendingOutput::None
        {
            Some(frame)
        } else {
            None
        };

        for encoded in &mut packet_buf {
            // Hardware encoders may release an earlier frame after a bounded
            // lookahead. Keep its original capture timestamp for latency and
            // presentation ordering; software backends may leave it unset.
            if encoded.timestamp_us == 0 {
                encoded.timestamp_us = frame_timestamp_us;
            }
        }
        let produced = packet_buf.len();
        let mut delivered = 0usize;
        if produced > 0 {
            debug!(
                produced,
                keyframes = packet_buf
                    .iter()
                    .filter(|packet| packet.is_keyframe)
                    .count(),
                "capture/encode produced packets"
            );
        }
        if ctx
            .display_index
            .with_current(frame_selection, || {
                for encoded in packet_buf.drain(..) {
                    // The final viewer may leave between receiver_count and send.
                    // The next loop iteration will idle until another viewer arrives.
                    let span = lumina_core::stage_trace::Span::start(
                        lumina_core::stage_trace::Stage::CapturePublish,
                        0,
                        encoded.timestamp_us,
                    );
                    let keyframe = u64::from(encoded.is_keyframe);
                    let bytes = encoded.data.len() as u64;
                    let timestamp = encoded.timestamp_us;
                    let result = ctx.packet_tx.send(encoded);
                    if result.is_ok() {
                        ctx.display_index.record_frame(timestamp, keyframe != 0);
                    }
                    span.finish(
                        if result.is_ok() {
                            lumina_core::stage_trace::Outcome::Success
                        } else {
                            lumina_core::stage_trace::Outcome::Rejected
                        },
                        [keyframe, bytes, capture_us, encode_us],
                    );
                }
                delivered = produced;
            })
            .is_none()
        {
            packet_buf.clear();
            self.previous = None;
            self.retry.force_keyframe = true;
        }
        // Readiness rule (see `video_status_after_encode`): `ready` means
        // encoded output was actually produced and delivered — never merely
        // that the encoder opened. One delivered frame also re-proves the
        // pipeline after any recovered failure. set_video is change-gated,
        // so the steady state writes nothing.
        if delivered > 0 {
            self.video_failed = false;
        }
        ctx.sharing_state.set_video(video_status_after_encode(
            ctx.sharing_state.video(),
            delivered,
        ));
        *self.packet_pool.lock() = packet_buf;

        self.pace_next_frame();
    }

    /// Sleeps until the next frame slot.
    fn pace_next_frame(&mut self) {
        self.next_frame += self.frame_interval;
        thread::sleep(self.next_frame.saturating_duration_since(Instant::now()));
    }
}

pub(crate) fn even_dimension(value: u32) -> u32 {
    if value.is_multiple_of(2) {
        value
    } else {
        value.saturating_sub(1).max(2)
    }
}

/// Opens an encoder for `pipeline`'s size, rate, bitrate and color matrix.
pub(crate) fn open_encoder(
    codec: VideoCodec,
    pipeline: &ActivePipeline,
    speed_preset: u8,
    preference: EncoderPreference,
) -> lumina_core::error::Result<VideoEncoderBackend> {
    let config = VideoEncoderConfig {
        codec,
        max_fps: pipeline.fps,
        target_bitrate_kbps: pipeline.bitrate_kbps,
        encode_width: even_dimension(pipeline.max_width),
        encode_height: even_dimension(pipeline.max_height),
        color_matrix: pipeline.matrix,
        speed_preset,
    };
    VideoEncoderBackend::open_with_preference(config, preference)
}

#[cfg(all(test, feature = "linux-software-h264"))]
#[path = "encode_refinement_tests.rs"]
mod refinement_tests;

#[cfg(test)]
mod startup_tests {
    use super::*;
    use std::sync::atomic::AtomicUsize;

    #[test]
    fn failed_initial_open_recovers_with_a_keyframe_for_the_same_receiver() {
        let display = Arc::new(DisplaySelection::new(0));
        let capture = Arc::new(CaptureFanout::default());
        let stopping = Arc::new(AtomicBool::new(false));
        let opens = Arc::new(AtomicUsize::new(0));
        let (packets, mut receiver) = tokio::sync::broadcast::channel(8);
        let codec = VideoCodec::Av1;
        let preference = EncoderPreference::Cpu;
        let worker_inputs = EncodeLoop {
            display_index: display.clone(),
            stream_config: Arc::new(StreamRuntimeConfig::new(64, 64, 900, 30, "SRGB")),
            packet_tx: packets,
            speed_preset: 10,
            video_codec: codec,
            encoder_preference: preference,
            encoder_runtime: Arc::new(EncoderRuntime::new(codec, preference)),
            sharing_state: SharingState::new(None, serde_json::json!({})),
            desktop_idle_signal: Arc::new(AtomicU64::new(0)),
            shared_capture: capture.clone(),
            default_display: display.clone(),
            secondary: None,
            stop: stopping.clone(),
        };
        let worker = thread::spawn({
            let opens = opens.clone();
            move || {
                run_encode_loop_with_open(worker_inputs, |codec, size, speed, preference| {
                    if opens.fetch_add(1, Ordering::AcqRel) == 0 {
                        Err(lumina_core::error::LuminaError::Other(
                            "temporary encoder failure".into(),
                        ))
                    } else {
                        open_encoder(codec, size, speed, preference)
                    }
                })
            }
        });
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_time()
            .build()
            .unwrap();
        let picture = runtime.block_on(async {
            tokio::time::timeout(Duration::from_secs(6), async {
                while !capture.has_viewers() {
                    tokio::time::sleep(Duration::from_millis(10)).await;
                }
                let mut serial = 0;
                let mut tick = tokio::time::interval(Duration::from_millis(35));
                loop {
                    tokio::select! {
                        packet = receiver.recv() => return packet,
                        _ = tick.tick() => {
                            serial += 1;
                            capture.publish(
                                CapturedFrame::from_cpu_pixels(64, 64, 256, 1_000_000 + 35_000 * serial,
                                    vec![(serial % 255) as u8; 64 * 64 * 4], lumina_capture::PixelFormat::Rgba),
                                Some(display.request()), None,
                            );
                        }
                    }
                }
            })
            .await
        });
        stopping.store(true, Ordering::Release);
        worker.thread().unpark();
        worker.join().unwrap().unwrap();

        assert_eq!(opens.load(Ordering::Acquire), 2);
        let frame = picture.expect("retry never produced a frame").unwrap();
        assert!(frame.is_keyframe && !frame.data.is_empty());
    }
}
