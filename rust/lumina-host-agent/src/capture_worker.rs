//! Shared capture and encoding worker, including bounded recovery and reconfiguration.

use super::*;

pub(super) fn try_open_capture_pipeline(
    request: &crate::display_selection::DisplayRequest,
    fps: u32,
    source: Source,
    cursor_mode: CursorMode,
) -> Result<CapturePipeline, String> {
    let pipeline = match source {
        Source::Screen => CapturePipeline::new(CaptureConfig {
            display_index: request.index,
            display_name: request.name.clone(),
            target_fps: fps,
            show_cursor: cursor_mode == CursorMode::Embedded,
            ..Default::default()
        }),
        #[cfg(feature = "e2e-test-hooks")]
        Source::TestPattern => crate::e2e_hooks::synthetic_display()
            .ok_or_else(|| {
                lumina_core::error::LuminaError::Capture("test pattern is not configured".into())
            })
            .and_then(|display| {
                lumina_capture::TestPatternBackend::new(display.width, display.height)
            })
            .map(|backend| CapturePipeline::with_backend(Box::new(backend))),
    };
    pipeline.map_err(|error| error.to_string())
}

/// Open a capture pipeline, retrying the SAME output identity until it
/// succeeds. Repeated failures never silently substitute another display
/// (that would stream the wrong screen to a viewer who selected this one):
/// the video service is reported stopped with a reason instead, and only an
/// explicit viewer selection re-targets the output.
pub(super) fn open_capture_pipeline(
    requested_display: &crate::display_selection::DisplaySelection,
    fps: u32,
    source: Source,
    cursor_mode: CursorMode,
    sharing_state: &SharingState,
) -> (crate::display_selection::DisplayRequest, CapturePipeline) {
    retry_selected_capture(
        || requested_display.request(),
        |request| try_open_capture_pipeline(request, fps, source, cursor_mode),
        |failures, request, error| {
            let display_index = request.index;
            let label = match source {
                Source::Screen => "screen",
                #[cfg(feature = "e2e-test-hooks")]
                Source::TestPattern => "test pattern",
            };
            warn!(
                "{label} capture unavailable on display {display_index} ({error}); retrying in 1s"
            );
            if let Some(status) = capture_open_failure_status(failures, display_index, error) {
                sharing_state.set_video(status);
            }
            thread::sleep(CAPTURE_RETRY_INTERVAL);
        },
    )
}

/// Re-read explicit selection between attempts. Recovery never chooses an
/// alternative itself, but a viewer need not restart the host to choose one.
fn retry_selected_capture<T>(
    mut selected: impl FnMut() -> crate::display_selection::DisplayRequest,
    mut open: impl FnMut(&crate::display_selection::DisplayRequest) -> Result<T, String>,
    mut retry: impl FnMut(u32, &crate::display_selection::DisplayRequest, &str),
) -> (crate::display_selection::DisplayRequest, T) {
    let mut previous = None;
    let mut failures = 0u32;
    loop {
        let request = selected();
        if previous != Some(request.generation) {
            failures = 0;
            previous = Some(request.generation);
        }
        match open(&request) {
            Ok(pipeline) => return (request, pipeline),
            Err(error) => {
                failures = failures.saturating_add(1);
                retry(failures, &request, &error);
            }
        }
    }
}

pub(super) fn run_shared_capture_loop(
    display: Arc<crate::display_selection::DisplaySelection>,
    fps: u32,
    source: Source,
    cursor_mode: CursorMode,
    state: SharingState,
    fanout: Arc<capture_fanout::CaptureFanout>,
) -> Result<(), String> {
    let (mut active, mut pipeline) =
        open_capture_pipeline(&display, fps, source, cursor_mode, &state);
    let interval = Duration::from_micros(1_000_000 / u64::from(fps.max(1)));
    let mut next = Instant::now();
    let mut failures = 0u32;
    loop {
        if !fanout.has_viewers() && state.video_offered() {
            pipeline.pause();
            fanout.clear();
            next = Instant::now();
            thread::sleep(Duration::from_millis(10));
            continue;
        }
        let requested = display.request();
        if requested.generation != active.generation || requested.name != active.name {
            match try_open_capture_pipeline(&requested, fps, source, cursor_mode) {
                Ok(replacement) => {
                    pipeline = replacement;
                    active = requested;
                    failures = 0;
                }
                Err(error) => {
                    fanout.failed(error.clone());
                    state.set_video(VideoServiceStatus::failed(error));
                    thread::sleep(CAPTURE_RETRY_INTERVAL);
                    continue;
                }
            }
        }
        match pipeline.capture_frame() {
            Ok(frame) => {
                failures = 0;
                if !state.video_offered() {
                    // A fresh native capture restores admission. Readiness
                    // still waits for successful encoded delivery to a viewer.
                    state.set_video(VideoServiceStatus::initializing());
                }
                let recovered = pipeline.active_display_index().unwrap_or(active.index);
                if !display.observed_capture(&active, recovered, pipeline.active_output_name()) {
                    // Selection changed while capture was in flight: the old
                    // frame cannot publish geometry or retarget the new output.
                    continue;
                }
                active.index = recovered;
                if active.name.is_none() {
                    active.name = pipeline.active_output_name().map(str::to_owned);
                }
                let timing = pipeline
                    .last_frame_timing()
                    .map(|value| (value.source_us, value.queue_us));
                let _ = display.with_current(&active, || {
                    // Every source is an output (the synthetic test pattern
                    // publishes a single output of its own size).
                    output_mapping::publish_capture_output_frame(
                        pipeline.active_output_name().or(active.name.as_deref()),
                        active.index,
                        frame.width,
                        frame.height,
                    );
                    fanout.publish(frame, Some(active.clone()), timing);
                });
            }
            Err(error) => {
                if pipeline.selected_output_available() == Some(false) {
                    display.capture_unavailable(&active);
                    state.set_video(VideoServiceStatus::failed(
                        "Selected screen is unavailable. Reconnect it or select another screen.",
                    ));
                }
                failures = failures.saturating_add(1);
                fanout.failed(error.to_string());
                if failures >= CAPTURE_FAILURE_REPORT_AT {
                    state.set_video(VideoServiceStatus::failed(format!(
                        "screen frame unavailable (display {}: {error})",
                        active.index
                    )));
                }
                thread::sleep(CAPTURE_RETRY_INTERVAL);
                continue;
            }
        }
        next += interval;
        if next < Instant::now() - interval {
            next = Instant::now();
        }
        thread::sleep(next.saturating_duration_since(Instant::now()));
    }
}

// Media pipeline wiring is inherently wide; grouped in a struct only when it grows further.
#[allow(clippy::too_many_arguments)]
pub(super) fn run_encode_loop(
    display_index: Arc<crate::display_selection::DisplaySelection>,
    stream_config: Arc<StreamRuntimeConfig>,
    packet_tx: tokio::sync::broadcast::Sender<EncodedVideoFrame>,
    speed_preset: u8,
    video_codec: VideoCodec,
    mut encoder_preference: EncoderPreference,
    encoder_runtime: Arc<encoder_runtime::EncoderRuntime>,
    sharing_state: SharingState,
    desktop_idle_signal: Arc<AtomicU64>,
    shared_capture: Arc<capture_fanout::CaptureFanout>,
    stop: Arc<AtomicBool>,
) -> Result<(), String> {
    // Control-only connections and an unused publication must not allocate an
    // encoder or activate capture. A subscription proves demand; Drop cancels
    // this bounded wait along with the viewer's media lifetime.
    while packet_tx.receiver_count() == 0 {
        if stop.load(Ordering::Acquire) {
            return Ok(());
        }
        thread::sleep(Duration::from_millis(10));
    }
    let (max_width, max_height, bitrate_kbps, fps, color_matrix) = stream_config.snapshot();
    let mut frame_interval = Duration::from_micros(1_000_000 / u64::from(fps.max(1)));
    let mut active = ActivePipeline {
        display: display_index.index(),
        max_width,
        max_height,
        bitrate_kbps,
        fps,
        matrix: color_matrix,
    };
    let mut capture = shared_capture.subscribe();
    let mut encoder = match open_encoder(
        video_codec,
        active.fps,
        active.bitrate_kbps,
        active.max_width,
        active.max_height,
        active.matrix,
        speed_preset,
        encoder_preference,
    ) {
        Ok(encoder) => encoder,
        Err(error) => {
            // Startup failure is reported through video_state=failed (the
            // supervisor publishes the returned reason) instead of exiting
            // the process or silently disabling video; control-only
            // sessions keep working.
            return Err(format!(
                "{video_codec:?} encoder failed at startup ({error}); pick a supported codec via --codec"
            ));
        }
    };
    // Capture pipeline and encoder are open, but readiness is only claimed
    // once encoded output has actually been produced (see the ready rule at
    // the encode step below). Publishing `initializing` also clears any
    // failed status left over from the bounded startup retry loop above.
    let mut video_failed = false;
    sharing_state.set_video(VideoServiceStatus::initializing());
    let mut previous: Option<Arc<CapturedFrame>> = None;
    // Encode-attempt bookkeeping: the keyframe baseline, the retry an
    // encode failure owes the viewer, and the consecutive-failure streak
    // reported past ENCODE_FAILURE_REPORT_AT (see EncodeRetryState).
    let mut retry = EncodeRetryState::fresh_pipeline();
    let mut encoder_generation_changed = false;
    let mut next_frame = Instant::now();
    // Exact static detection skips all encoding work on an unchanged desktop.
    // CPU H264 retains shared pixels; other encoders keep their tile regions.
    let mut differ = FrameAnalysis::for_encoder(&encoder);
    // Reusable encode-output buffer: cleared (not reallocated) each frame. The
    // capture loop is single-threaded, but a `parking_lot::Mutex` keeps the
    // pool borrow discipline explicit and costs only ~ns uncontended.
    let packet_pool = Mutex::new(Vec::<EncodedVideoFrame>::new());
    // Consecutive reopen failures for the currently requested display;
    // reported as a stopped video service past the threshold.
    // Consecutive capture_frame failures; same reporting threshold.
    let mut frame_failures = 0u32;
    // Pacing timestamps for the bounded reconfiguration and recovery-probe
    // retry loops below.
    let mut last_reconfig_attempt = Instant::now();
    let mut last_recovery_probe = Instant::now();
    let mut encoded_generation: Option<u64> = None;
    let mut profiled_frames = 0u64;

    while !stop.load(Ordering::Acquire) {
        if packet_tx.receiver_count() == 0 {
            capture.pause();
            // A broadcast channel without viewers is idle, not disconnected.
            // Keep the worker alive for a later connection, without capturing.
            retry.force_keyframe = true;
            next_frame = Instant::now();
            if recovery_probe_due(video_failed, last_recovery_probe.elapsed()) {
                last_recovery_probe = Instant::now();
                // Bounded recovery probe: a failed pipeline with no viewers
                // must still heal itself (reattached display, freed encoder
                // resources) instead of sleeping until the next viewer trips
                // over the corpse. One full open attempt per interval, none
                // once recovered.
                let (max_width, max_height, bitrate_kbps, fps, color_matrix) =
                    stream_config.snapshot();
                let requested_display = display_index.index();
                let probe = open_encoder(
                    video_codec,
                    fps,
                    bitrate_kbps,
                    max_width,
                    max_height,
                    color_matrix,
                    speed_preset,
                    encoder_preference,
                );
                match probe {
                    Ok(new_encoder) => {
                        capture = shared_capture.subscribe();
                        encoder = new_encoder;
                        encoded_generation = None;
                        active = ActivePipeline {
                            display: requested_display,
                            max_width,
                            max_height,
                            bitrate_kbps,
                            fps,
                            matrix: color_matrix,
                        };
                        frame_interval = Duration::from_micros(1_000_000 / u64::from(fps.max(1)));
                        next_frame = Instant::now();
                        previous = None;
                        differ = FrameAnalysis::for_encoder(&encoder);
                        retry = EncodeRetryState::fresh_pipeline();
                        frame_failures = 0;
                        video_failed = false;
                        // Not `ready`: with no subscriber nothing has been
                        // encoded yet. The first viewer's first frame will
                        // prove the reopened pipeline end to end.
                        sharing_state.set_video(VideoServiceStatus::initializing());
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
            thread::sleep(Duration::from_millis(100));
            continue;
        }
        if let Some((id, preference)) = encoder_runtime.pending() {
            match open_encoder(
                video_codec,
                active.fps,
                active.bitrate_kbps,
                active.max_width,
                active.max_height,
                active.matrix,
                speed_preset,
                preference,
            ) {
                Ok(candidate) if encoder_runtime.acknowledge(id) => {
                    encoder = candidate;
                    encoder_preference = preference;
                    encoder_generation_changed = true;
                    previous = None;
                    differ = FrameAnalysis::for_encoder(&encoder);
                    retry = EncodeRetryState::fresh_pipeline();
                }
                Ok(_) => {} // Superseded while opening; discard this candidate.
                Err(error) => encoder_runtime.fail(id, error.to_string()),
            }
        }
        retry.force_keyframe |= stream_config.take_keyframe_request();
        let (max_width, max_height, bitrate_kbps, fps, color_matrix) = stream_config.snapshot();
        let requested_display = display_index.index();
        let reconfig_requested = active.differs_from(
            requested_display,
            max_width,
            max_height,
            bitrate_kbps,
            fps,
            color_matrix,
        );
        if reconfig_retry_due(reconfig_requested, last_reconfig_attempt.elapsed()) {
            last_reconfig_attempt = Instant::now();
            let target_display = requested_display;
            // Open the replacement encoder before committing this viewer's
            // configuration. Shared capture remains open and other viewers
            // continue. Failed requests retry on the paced cadence.
            match open_encoder(
                video_codec,
                fps,
                bitrate_kbps,
                max_width,
                max_height,
                color_matrix,
                speed_preset,
                encoder_preference,
            ) {
                Ok(new_encoder) => {
                    let requested = ActivePipeline {
                        display: target_display,
                        max_width,
                        max_height,
                        bitrate_kbps,
                        fps,
                        matrix: color_matrix,
                    };
                    active = reconfig_decision(&requested, &active, true);
                    capture = shared_capture.subscribe();
                    encoder = new_encoder;
                    encoded_generation = None;
                    frame_interval = Duration::from_micros(1_000_000 / u64::from(fps.max(1)));
                    next_frame = Instant::now();
                    previous = None;
                    differ = FrameAnalysis::for_encoder(&encoder);
                    retry = EncodeRetryState::fresh_pipeline();
                    video_failed = false;
                    // The new pipeline is unproven until it encodes.
                    sharing_state.set_video(VideoServiceStatus::initializing());
                    info!(
                        "stream config updated — display={} {}x{} {}kbps {}fps {:?}",
                        active.display,
                        active.max_width,
                        active.max_height,
                        active.bitrate_kbps,
                        active.fps,
                        active.matrix
                    );
                }
                Err(error) => {
                    // Keep the working encoder and its committed settings.
                    warn!(
                        "encoder reopen failed ({error}); keeping previous capture \
                                 pipeline, encoder and config (display={} {}x{})",
                        active.display, active.max_width, active.max_height
                    );
                }
            }
        }

        let capture_started = Instant::now();
        let mut raw_frame = match capture.capture_frame() {
            Ok(frame) => {
                if frame_failures > 0 {
                    // Frames flow again after a reported outage: force a
                    // keyframe so the recovered frame is actually encoded
                    // and readiness re-proven (see the ready rule at the
                    // encode step) instead of staying `failed` on a desktop
                    // that happens to be identical to the pre-outage one.
                    retry.force_keyframe = true;
                    frame_failures = 0;
                }
                frame
            }
            Err(error) => {
                frame_failures = frame_failures.saturating_add(1);
                warn!("screen frame unavailable ({error}); retrying in 1s");
                if frame_failures >= CAPTURE_FAILURE_REPORT_AT {
                    video_failed = true;
                    sharing_state.set_video(VideoServiceStatus::failed(format!(
                        "screen frame unavailable (display {}: {error})",
                        active.display
                    )));
                }
                thread::sleep(CAPTURE_RETRY_INTERVAL);
                continue;
            }
        };
        let Some(frame_selection) = capture.selection_request().cloned() else {
            continue;
        };
        if display_index
            .with_current(&frame_selection, || ())
            .is_none()
        {
            continue;
        }
        if encoded_generation != Some(frame_selection.generation) {
            if encoded_generation.is_some() {
                // Recreate rather than merely request a keyframe: hardware
                // lookahead can otherwise release an old output's queued frame.
                match open_encoder(
                    video_codec,
                    active.fps,
                    active.bitrate_kbps,
                    active.max_width,
                    active.max_height,
                    active.matrix,
                    speed_preset,
                    encoder_preference,
                ) {
                    Ok(replacement) => encoder = replacement,
                    Err(error) => {
                        video_failed = true;
                        sharing_state.set_video(VideoServiceStatus::failed(format!(
                            "Selected screen encoder is unavailable: {error}"
                        )));
                        thread::sleep(CAPTURE_RETRY_INTERVAL);
                        continue;
                    }
                }
            }
            encoded_generation = Some(frame_selection.generation);
            previous = None;
            differ = FrameAnalysis::for_encoder(&encoder);
            retry = EncodeRetryState::fresh_pipeline();
        }
        let capture_wait_us = capture_started.elapsed().as_micros() as u64;
        let capture_us = capture
            .last_frame_timing()
            .map(|timing| timing.0.saturating_add(timing.1))
            .unwrap_or(capture_wait_us);
        let preparation_started = Instant::now();
        if let Some(recovered_display) = capture.active_display_index() {
            if recovered_display != active.display {
                info!(
                    "capture output re-enumerated: display {} -> {recovered_display}",
                    active.display
                );
                active.display = recovered_display;
                // Only the shared capture producer may update the selected
                // output index; an encoder can still hold an older frame.
                previous = None;
                differ.reset();
                retry.force_keyframe = true;
            }
        }
        let zero_copy = raw_frame.prefers_zero_copy_encode(active.max_width, active.max_height);
        if !zero_copy {
            if raw_frame.data.is_empty() {
                Arc::make_mut(&mut raw_frame).ensure_cpu_pixels();
            }
            if let Some(prev) = &mut previous {
                if prev.data.is_empty() {
                    Arc::make_mut(prev).ensure_cpu_pixels();
                }
            }
        }
        if encoder_runtime.activity_active() {
            encoder_runtime.paint_activity(Arc::make_mut(&mut raw_frame));
        }
        let frame = if raw_frame.width <= active.max_width && raw_frame.height <= active.max_height
        {
            raw_frame
        } else {
            match downscale_cpu_frame(&raw_frame, active.max_width, active.max_height) {
                Ok(frame) => Arc::new(frame),
                Err(error) => {
                    warn!("frame resize failed: {error}");
                    continue;
                }
            }
        };

        let scale_us = preparation_started.elapsed().as_micros() as u64;
        let analysis_started = Instant::now();

        // --- Exact frame differencing (static-desktop skip) ------------------
        // CPU H264 only needs exact changed/unchanged detection; it ignores
        // tile regions. Other encoders retain the exact 32×32 tile comparison.
        // A fully static desktop
        // yields zero dirty regions → we skip the encode entirely (no YUV
        // conversion, no encoder work, no packet allocation). On a differ error
        // we fall back to "everything dirty" so the frame is still encoded.
        let dirty = differ.diff(&frame).unwrap_or_else(|_| {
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
            retry.force_keyframe,
            dirty.is_empty(),
            encoder.pending_output(),
            retry.owed,
        );
        if static_action == StaticCaptureAction::Skip {
            debug!(pending = ?encoder.pending_output(), "Skipping encode: frame identical");
            // Deliberate skip on an unchanged desktop: the viewer's health
            // policy may count this as idle-but-healthy (see
            // `note_deliberate_capture_skip`).
            note_deliberate_capture_skip(&desktop_idle_signal, now_millis());
            next_frame += frame_interval;
            thread::sleep(next_frame.saturating_duration_since(Instant::now()));
            continue;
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

        let motion = if flush_pending || !encoder.uses_motion_tuning() {
            MotionMetrics::default()
        } else {
            previous
                .as_ref()
                .map(|prev| MotionMetrics::from_diff(&compute_motion_diff(prev, &frame)))
                .unwrap_or_default()
        };
        // Motion estimates tune quality; they must never discard visible
        // changes. The exact comparison above already skips unchanged
        // captures. Sampling can miss a cursor, caret or single text edit,
        // and FrameAnalysis has adopted this frame before encoding it.

        let analysis_us = analysis_started.elapsed().as_micros() as u64;
        // --- Encode into a pooled output buffer ------------------------------
        // The buffer is borrowed from `packet_pool`, filled, drained onto the
        // broadcast channel, then returned — its capacity is reused across
        // frames instead of allocating a fresh Vec every time.
        let mut packet_buf = std::mem::take(&mut *packet_pool.lock());
        let encode_started = Instant::now();
        let encode_result = if flush_pending {
            debug!("Flushing one bounded AV1 duplicate");
            encoder.flush_pending_into(&frame, &mut packet_buf)
        } else {
            encoder.encode_into(
                &frame,
                retry.force_keyframe,
                &motion,
                &dirty,
                &mut packet_buf,
            )
        };
        if let Err(error) = encode_result {
            // The retry obligation (see EncodeRetryState): the differ has
            // already adopted this capture as its baseline, so without
            // invalidating it a subsequently unchanged desktop would skip
            // the re-attempt forever and the viewer would keep the last
            // delivered frame.
            retry.note_encode_failure(&mut differ);
            warn!("video encode failed ({error}); attempt {}", retry.failures);
            // A post-ready encoder that keeps failing must not stay Ready
            // forever: past the bounded streak the service is reported
            // failed with its reason while the worker keeps retrying.
            if let Some(status) = encode_failure_status(retry.failures, &error.to_string()) {
                video_failed = true;
                sharing_state.set_video(status);
            }
            packet_buf.clear();
            *packet_pool.lock() = packet_buf;
            next_frame += frame_interval;
            thread::sleep(next_frame.saturating_duration_since(Instant::now()));
            continue;
        }
        // The encode call itself succeeded (even if the one-frame lookahead
        // has not released its packet yet): the failure streak and any owed
        // retry clear.
        retry.note_encode_success();
        let encode_us = encode_started.elapsed().as_micros() as u64;
        if !packet_buf.is_empty() {
            encoder_runtime.commit(
                &encoder,
                frame.width,
                frame.height,
                active.fps,
                active.bitrate_kbps,
                encoder_generation_changed,
            );
            encoder_generation_changed = false;
            encoder_runtime.record(
                packet_buf.len() as u64,
                packet_buf
                    .iter()
                    .map(|packet| packet.data.len() as u64)
                    .sum(),
                encode_us,
            );
        }
        profiled_frames += 1;
        if profiled_frames.is_multiple_of(60) {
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
        previous =
            if encoder.uses_motion_tuning() || encoder.pending_output() != PendingOutput::None {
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
        if display_index
            .with_current(&frame_selection, || {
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
                    let result = packet_tx.send(encoded);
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
            previous = None;
            retry.force_keyframe = true;
        }
        // Readiness rule (see `video_status_after_encode`): `ready` means
        // encoded output was actually produced and delivered — never merely
        // that the encoder opened. One delivered frame also re-proves the
        // pipeline after any recovered failure. set_video is change-gated,
        // so the steady state writes nothing.
        if delivered > 0 {
            video_failed = false;
        }
        sharing_state.set_video(video_status_after_encode(sharing_state.video(), delivered));
        *packet_pool.lock() = packet_buf;

        next_frame += frame_interval;
        thread::sleep(next_frame.saturating_duration_since(Instant::now()));
    }
    Ok(())
}

pub(super) fn even_dimension(value: u32) -> u32 {
    if value.is_multiple_of(2) {
        value
    } else {
        value.saturating_sub(1).max(2)
    }
}

#[allow(clippy::too_many_arguments)]
pub(super) fn open_encoder(
    codec: VideoCodec,
    max_fps: u32,
    target_bitrate_kbps: u32,
    encode_width: u32,
    encode_height: u32,
    color_matrix: lumina_encode::yuv::ColorMatrix,
    speed_preset: u8,
    preference: EncoderPreference,
) -> lumina_core::error::Result<VideoEncoderBackend> {
    let config = VideoEncoderConfig {
        codec,
        max_fps,
        target_bitrate_kbps,
        encode_width: even_dimension(encode_width),
        encode_height: even_dimension(encode_height),
        color_matrix,
        speed_preset,
    };
    VideoEncoderBackend::open_with_preference(config, preference)
}

#[cfg(test)]
mod selection_tests {
    use super::*;
    #[test]
    fn failed_initial_capture_observes_explicit_selection_before_retry() {
        let requested = std::sync::atomic::AtomicUsize::new(3);
        let mut attempted = Vec::new();
        let mut failed = Vec::new();
        let (selected, pipeline) = retry_selected_capture(
            || {
                let index = requested.load(Ordering::SeqCst);
                crate::display_selection::DisplayRequest {
                    index,
                    name: None,
                    generation: index as u64,
                    available: true,
                }
            },
            |request| {
                attempted.push(request.index);
                if request.index == 3 {
                    requested.store(1, Ordering::SeqCst);
                    Err("unplugged".into())
                } else {
                    Ok("working capture")
                }
            },
            |count, request, _| failed.push((count, request.index)),
        );
        assert_eq!(attempted, [3, 1]);
        assert_eq!(failed, [(1, 3)]);
        assert_eq!((selected.index, pipeline), (1, "working capture"));
    }
}
