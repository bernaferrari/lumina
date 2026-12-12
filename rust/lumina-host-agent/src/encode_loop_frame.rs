//! Per-frame preparation, static-desktop differencing, encoding, packet
//! publication, and pacing for [`EncodeState`].

use std::sync::Arc;
use std::thread;
use std::time::Instant;

use lumina_capture::{CapturedFrame, DirtyRect, downscale_cpu_frame};
use lumina_encode::video::{EncodedVideoFrame, PendingOutput};
use lumina_encode::{MotionMetrics, compute_motion_diff};
use tracing::{debug, info, warn};

use crate::capture_fanout::CaptureSubscription;
use crate::capture_policy::*;
use crate::display_selection::DisplayRequest;
use crate::now_millis;

use super::{AnalyzedFrame, EncodeContext, EncodeState, FrameTimings};

impl EncodeState {
    /// Follows a re-enumerated output, then brings the frame to CPU pixels
    /// and the committed size where the encoder needs them. `None` skips a
    /// frame that could not be resized.
    pub(super) fn prepare_frame(
        &mut self,
        ctx: &EncodeContext,
        mut raw_frame: Arc<CapturedFrame>,
        timings: &mut FrameTimings,
    ) -> Option<Arc<CapturedFrame>> {
        if !raw_frame.has_valid_dimensions() {
            return None;
        }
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
    pub(super) fn analyze_frame(
        &mut self,
        ctx: &EncodeContext,
        frame: &Arc<CapturedFrame>,
        timings: &mut FrameTimings,
    ) -> Option<AnalyzedFrame> {
        let analysis_started = Instant::now();

        // --- Exact frame differencing (static-desktop skip) ------------------
        // CPU H264 only needs exact changed/unchanged detection; it ignores
        // tile regions. Other encoders retain the exact 32×32 tile comparison.
        // A fully static desktop yields zero dirty regions -> we skip the encode
        // entirely (no YUV conversion, no encoder work, no packet allocation).
        // On a differ error we fall back to "everything dirty".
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
    pub(super) fn encode_frame(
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
    pub(super) fn publish_frame(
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
        self.previous = if self.encoder.uses_motion_tuning()
            || self.encoder.pending_output() != PendingOutput::None
        {
            Some(frame)
        } else {
            None
        };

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
                delivered = publish_packets(
                    &ctx.packet_tx,
                    &ctx.display_index,
                    &mut packet_buf,
                    capture_us,
                    encode_us,
                );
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
    pub(super) fn pace_next_frame(&mut self) {
        self.next_frame += self.frame_interval;
        thread::sleep(self.next_frame.saturating_duration_since(Instant::now()));
    }
}

fn publish_packets(
    packets: &tokio::sync::broadcast::Sender<EncodedVideoFrame>,
    display: &crate::display_selection::DisplaySelection,
    packet_buf: &mut Vec<EncodedVideoFrame>,
    capture_us: u64,
    encode_us: u64,
) -> usize {
    let mut delivered = 0;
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
        let result = packets.send(encoded);
        if result.is_ok() {
            delivered += 1;
            display.record_frame(timestamp, keyframe != 0);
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
    delivered
}

#[test]
fn a_departing_last_viewer_cannot_clear_video_failure() {
    use crate::sharing_state::VideoServiceStatus;
    let (packets, receiver) = tokio::sync::broadcast::channel(1);
    let display = crate::display_selection::DisplaySelection::new(0);
    let frame = EncodedVideoFrame {
        data: vec![1],
        is_keyframe: true,
        timestamp_us: 123,
        width: 64,
        height: 64,
        codec: lumina_core::capabilities::VideoCodec::Av1,
    };
    let mut pending = vec![frame.clone()];
    drop(receiver);
    let failed = VideoServiceStatus::failed("capture lost");
    let delivered = publish_packets(&packets, &display, &mut pending, 0, 0);
    assert_eq!(video_status_after_encode(failed.clone(), delivered), failed);
    let mut replacement = packets.subscribe();
    pending.push(frame);
    let delivered = publish_packets(&packets, &display, &mut pending, 0, 0);
    assert_eq!(delivered, 1);
    assert!(video_status_after_encode(failed, delivered).is_ready());
    assert_eq!(replacement.try_recv().unwrap().timestamp_us, 123);
}
