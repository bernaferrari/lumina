//! Test-only seams for the headless end-to-end session test.
//!
//! Compiled only with the `e2e-test-hooks` cargo feature, which no shipping
//! build or packaging script enables. Two seams replace the parts of a real
//! desktop that a CI runner does not have:
//!
//! - `--source test-pattern` streams [`lumina_capture::TestPatternBackend`]
//!   frames and publishes one synthetic output of the same size, so display
//!   selection and input mapping behave as on a single-monitor host.
//! - `--test-input-log PATH` replaces the native input injector with a
//!   recorder that appends one JSON object per injected event to `PATH`, so a
//!   test can assert exactly what the host would have delivered to the OS.
//!
//! Everything between those seams (pairing, QUIC, authentication, control
//! dispatch, permissions, encode, session lifecycle) is the production path.

use std::path::PathBuf;
use std::sync::OnceLock;

use lumina_core::control::DisplayInfo;

/// Output name published for the synthetic display.
pub(crate) const TEST_PATTERN_OUTPUT: &str = "lumina-test-pattern";

#[derive(Debug)]
struct Hooks {
    pattern: Option<(u32, u32)>,
    input_log: Option<PathBuf>,
}

static HOOKS: OnceLock<Hooks> = OnceLock::new();

/// Record the hook selection once, before any capture or metadata worker runs.
pub(crate) fn configure(args: &crate::cli::Args) {
    let pattern = (args.source == crate::cli::Source::TestPattern)
        .then_some((args.max_width, args.max_height));
    let hooks = Hooks {
        pattern,
        input_log: args.test_input_log.clone(),
    };
    if hooks.pattern.is_some() || hooks.input_log.is_some() {
        tracing::warn!(
            "e2e test hooks active: synthetic capture={} recorded input={}",
            hooks.pattern.is_some(),
            hooks.input_log.is_some()
        );
    }
    let _ = HOOKS.set(hooks);
}

/// The single synthetic output that replaces display enumeration.
pub(crate) fn synthetic_display() -> Option<DisplayInfo> {
    let (width, height) = HOOKS.get()?.pattern?;
    Some(DisplayInfo {
        index: 0,
        width,
        height,
        name: TEST_PATTERN_OUTPUT.to_owned(),
        primary: true,
    })
}

/// Where recorded input goes, when the recorder replaces native injection.
pub(crate) fn input_log() -> Option<PathBuf> {
    HOOKS.get()?.input_log.clone()
}
