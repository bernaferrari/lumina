//! One viewer's encoder: waits for demand, follows the viewer's stream
//! settings and display selection, and publishes encoded frames.

use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::thread;
use std::time::{Duration, Instant};

use lumina_capture::{CapturedFrame, DirtyRect};
use lumina_core::capabilities::VideoCodec;
use lumina_encode::MotionMetrics;
use lumina_encode::video::{
    EncodedVideoFrame, EncoderPreference, VideoEncoderBackend, VideoEncoderConfig,
};
use parking_lot::Mutex;

#[path = "encode_loop_config.rs"]
mod config;
#[path = "encode_loop_frame.rs"]
mod frame;

use crate::capture_fanout::{CaptureFanout, CaptureSubscription, SecondaryCaptures};
use crate::capture_policy::*;
use crate::display_selection::{DisplayRequest, DisplaySelection};
use crate::encoder_runtime::EncoderRuntime;
use crate::frame_analysis::FrameAnalysis;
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
#[path = "encode_loop_startup_tests.rs"]
mod startup_tests;
