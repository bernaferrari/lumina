//! Encoder pipeline recovery, runtime config/preference switching, and capture
//! selection for [`EncodeState`].

use std::thread;
use std::time::{Duration, Instant};

use tracing::{debug, info, warn};

use crate::capture_policy::*;
use crate::frame_analysis::FrameAnalysis;
use crate::sharing_state::VideoServiceStatus;

use super::{EncodeContext, EncodeState, FrameTimings, SelectedCapture, open_encoder};

impl EncodeState {
    pub(super) fn recover_pipeline(&mut self, ctx: &EncodeContext) {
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
    pub(super) fn apply_pending_encoder(&mut self, ctx: &EncodeContext) {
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
    pub(super) fn apply_requested_config(&mut self, ctx: &EncodeContext) {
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
    pub(super) fn capture_selected_frame(
        &mut self,
        ctx: &EncodeContext,
    ) -> Option<SelectedCapture> {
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
}
