//! Retry capture with bounded recreation of a failed backend connection.

/// The callback reports a stopped producer and paces its next incarnation.
/// Recreating the whole producer also retires a panicked backend's resources.
pub(crate) fn supervise_capture(
    mut run: impl FnMut() -> Result<(), String>,
    mut stopped: impl FnMut(std::thread::Result<Result<(), String>>) -> bool,
) {
    loop {
        let outcome = std::panic::catch_unwind(std::panic::AssertUnwindSafe(&mut run));
        if !stopped(outcome) {
            return;
        }
    }
}

pub(crate) fn capture_with_recovery<P, F>(
    pipeline: &mut P,
    failures: &mut u32,
    retry_after: u32,
    mut capture: impl FnMut(&mut P) -> Result<F, String>,
    mut reopen: impl FnMut() -> Result<P, String>,
) -> Result<F, String> {
    match capture(pipeline) {
        Ok(frame) => {
            *failures = 0;
            Ok(frame)
        }
        Err(error) => {
            *failures = failures.saturating_add(1);
            if failures.is_multiple_of(retry_after.max(1)) {
                match reopen() {
                    Ok(replacement) => *pipeline = replacement,
                    Err(reopen_error) => {
                        return Err(format!("{error}; capture restart failed: {reopen_error}"));
                    }
                }
            }
            Err(error)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn producer_is_restarted_after_panic_error_and_unexpected_return() {
        let mut attempts = 0;
        let mut outcomes = Vec::new();
        supervise_capture(
            || {
                attempts += 1;
                match attempts {
                    1 => panic!("capture backend stopped"),
                    2 => Err("connection stopped".into()),
                    _ => Ok(()),
                }
            },
            |outcome| {
                outcomes.push(match outcome {
                    Err(_) => "panic",
                    Ok(Err(_)) => "error",
                    Ok(Ok(())) => "return",
                });
                outcomes.len() < 3
            },
        );
        assert_eq!(attempts, 3);
        assert_eq!(outcomes, ["panic", "error", "return"]);
    }

    #[test]
    fn dead_connection_is_recreated_and_fresh_frames_resume() {
        let mut connected = false;
        let mut failures = 0;
        let mut opens = 0;
        for _ in 0..5 {
            assert!(
                capture_with_recovery(
                    &mut connected,
                    &mut failures,
                    5,
                    |connected| connected
                        .then_some("fresh pixels")
                        .ok_or("dead connection".into()),
                    || {
                        opens += 1;
                        Ok(true)
                    },
                )
                .is_err()
            );
        }
        assert_eq!(
            opens, 1,
            "the dead connection must be replaced, not retried forever"
        );
        assert_eq!(
            capture_with_recovery(
                &mut connected,
                &mut failures,
                5,
                |connected| connected
                    .then_some("fresh pixels")
                    .ok_or("dead connection".into()),
                || panic!("a recovered pipeline must not be reopened"),
            )
            .unwrap(),
            "fresh pixels"
        );
        assert_eq!(failures, 0);
    }

    #[test]
    fn failed_reopen_is_paced_and_never_replaces_the_selected_source() {
        let mut selected = "DP-1";
        let mut failures = 0;
        let mut opens = 0;
        for _ in 0..12 {
            let _ = capture_with_recovery(
                &mut selected,
                &mut failures,
                5,
                |_| Err::<(), _>("capture unavailable".into()),
                || {
                    opens += 1;
                    Err("selected output unavailable".into())
                },
            );
        }
        assert_eq!(opens, 2);
        assert_eq!(selected, "DP-1");
        assert_eq!(failures, 12);
    }
}
