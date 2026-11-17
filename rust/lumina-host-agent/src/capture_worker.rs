//! Shared capture and encoding worker, including bounded recovery and reconfiguration.

use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

use lumina_capture::pipeline::{CaptureConfig, CapturePipeline};
use tracing::warn;

use crate::capture_policy::*;
use crate::cli::{CursorMode, Source};
use crate::sharing_state::*;
use crate::{capture_fanout, output_mapping};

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
    keep_running: &dyn Fn() -> bool,
) -> Option<(crate::display_selection::DisplayRequest, CapturePipeline)> {
    retry_selected_capture(
        keep_running,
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
    keep_running: &dyn Fn() -> bool,
    mut selected: impl FnMut() -> crate::display_selection::DisplayRequest,
    mut open: impl FnMut(&crate::display_selection::DisplayRequest) -> Result<T, String>,
    mut retry: impl FnMut(u32, &crate::display_selection::DisplayRequest, &str),
) -> Option<(crate::display_selection::DisplayRequest, T)> {
    let mut previous = None;
    let mut failures = 0u32;
    while keep_running() {
        let request = selected();
        if previous != Some(request.generation) {
            failures = 0;
            previous = Some(request.generation);
        }
        match open(&request) {
            Ok(pipeline) => return Some((request, pipeline)),
            Err(error) => {
                failures = failures.saturating_add(1);
                retry(failures, &request, &error);
            }
        }
    }
    None
}

pub(super) fn run_shared_capture_loop(
    display: Arc<crate::display_selection::DisplaySelection>,
    fps: u32,
    source: Source,
    cursor_mode: CursorMode,
    state: SharingState,
    fanout: Arc<capture_fanout::CaptureFanout>,
    keep_running: &dyn Fn() -> bool,
) -> Result<(), String> {
    let Some((mut active, mut pipeline)) =
        open_capture_pipeline(&display, fps, source, cursor_mode, &state, keep_running)
    else {
        return Ok(());
    };
    // A connection restart must retain the originally selected output even if
    // enumeration slots are reused before the first successful capture.
    bind_opened_output(
        &display,
        &mut active,
        pipeline.active_display_index(),
        pipeline.active_output_name(),
    );
    let interval = Duration::from_micros(1_000_000 / u64::from(fps.max(1)));
    let mut next = Instant::now();
    let mut failures = 0u32;
    while keep_running() {
        if !fanout.has_viewers() && state.video_offered() {
            pipeline.pause();
            fanout.wait_for_viewer();
            next = Instant::now();
            continue;
        }
        let requested = display.request();
        if requested.generation != active.generation || requested.name != active.name {
            match try_open_capture_pipeline(&requested, fps, source, cursor_mode) {
                Ok(replacement) => {
                    pipeline = replacement;
                    active = requested;
                    bind_opened_output(
                        &display,
                        &mut active,
                        pipeline.active_display_index(),
                        pipeline.active_output_name(),
                    );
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
        match crate::capture_recovery::capture_with_recovery(
            &mut pipeline,
            &mut failures,
            CAPTURE_FAILURE_REPORT_AT,
            |pipeline| pipeline.capture_frame().map_err(|error| error.to_string()),
            || try_open_capture_pipeline(&active, fps, source, cursor_mode),
        ) {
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
    Ok(())
}

/// Bind the opened identity before a viewer or first frame is available. Both
/// sides must agree: a local name alone would look like a selection change on
/// the next iteration and could reopen a reused enumeration index.
fn bind_opened_output(
    selected: &crate::display_selection::DisplaySelection,
    active: &mut crate::display_selection::DisplayRequest,
    index: Option<usize>,
    name: Option<&str>,
) {
    let index = index.unwrap_or(active.index);
    if selected.observed_capture(active, index, name) {
        active.index = index;
        if active.name.is_none() {
            active.name = name.map(str::to_owned);
        }
    }
}

#[cfg(test)]
mod selection_tests {
    use std::sync::atomic::Ordering;

    use super::*;
    #[test]
    fn opened_identity_is_bound_before_viewers_or_first_frame() {
        let selected = crate::display_selection::DisplaySelection::new(0);
        let mut opened = crate::display_selection::DisplayRequest {
            index: 0,
            name: None,
            generation: 0,
            available: true,
        };
        bind_opened_output(&selected, &mut opened, Some(0), Some("original-output"));
        assert_eq!(selected.request().name, opened.name);
        assert_eq!(opened.name.as_deref(), Some("original-output"));
        assert!(selected.select(
            0,
            &[lumina_core::control::DisplayInfo {
                index: 0,
                name: "replacement-output".into(),
                width: 800,
                height: 600,
                primary: true,
            }]
        ));
        bind_opened_output(&selected, &mut opened, Some(0), Some("original-output"));
        assert_eq!(
            selected.request().name.as_deref(),
            Some("replacement-output")
        );
        assert!(selected.with_current(&opened, || ()).is_none());
    }
    #[test]
    fn failed_initial_capture_observes_explicit_selection_before_retry() {
        let requested = std::sync::atomic::AtomicUsize::new(3);
        let mut attempted = Vec::new();
        let mut failed = Vec::new();
        let (selected, pipeline) = retry_selected_capture(
            &|| true,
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
        )
        .unwrap();
        assert_eq!(attempted, [3, 1]);
        assert_eq!(failed, [(1, 3)]);
        assert_eq!((selected.index, pipeline), (1, "working capture"));
    }
}
