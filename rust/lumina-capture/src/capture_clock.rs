//! A shared capture timeline for backends that otherwise sample wall time per frame.
//!
//! The first successful stamp anchors UNIX time once; subsequent stamps use
//! monotonic elapsed time. Backend/display replacement does not reset this clock.
//! Native sample timelines (such as valid SCK CMTime) do not call this helper.

use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use lumina_core::error::{LuminaError, Result};

const MAX_CODEC_PTS: u64 = i64::MAX as u64;

#[derive(Clone, Copy)]
struct Anchor {
    wall_us: u64,
    instant: Instant,
    last_observed: Instant,
    last_us: u64,
}

#[derive(Default)]
pub(crate) struct WallCaptureClock {
    anchor: Option<Anchor>,
}

impl WallCaptureClock {
    /// Private sampling seam: production observes Instant while holding the
    /// shared clock lock. A local test instance can supply controlled samples.
    pub(crate) fn stamp_sampled(
        &mut self,
        observed: Instant,
        wall_anchor: impl FnOnce() -> Result<u64>,
    ) -> Result<u64> {
        if let Some(anchor) = self.anchor.as_mut() {
            observed
                .checked_duration_since(anchor.last_observed)
                .ok_or_else(|| {
                    LuminaError::Capture("capture monotonic clock moved backwards".into())
                })?;
            let elapsed = observed
                .checked_duration_since(anchor.instant)
                .ok_or_else(|| {
                    LuminaError::Capture("capture monotonic clock predates anchor".into())
                })?;
            let next = next_pts(anchor.wall_us, anchor.last_us, elapsed)?;
            // A failed stamp never changes the anchor or sequence.
            anchor.last_observed = observed;
            anchor.last_us = next;
            Ok(next)
        } else {
            let wall_us = wall_anchor()?;
            if wall_us > MAX_CODEC_PTS {
                return Err(LuminaError::Capture(
                    "capture codec timestamp range exhausted".into(),
                ));
            }
            self.anchor = Some(Anchor {
                wall_us,
                instant: observed,
                last_observed: observed,
                last_us: wall_us,
            });
            Ok(wall_us)
        }
    }
}

fn next_pts(anchor_us: u64, last_us: u64, elapsed: Duration) -> Result<u64> {
    let elapsed_us = u64::try_from(elapsed.as_micros())
        .map_err(|_| LuminaError::Capture("capture elapsed timestamp range exhausted".into()))?;
    let candidate = anchor_us
        .checked_add(elapsed_us)
        .ok_or_else(|| LuminaError::Capture("capture timestamp range exhausted".into()))?;
    let floor = last_us
        .checked_add(1)
        .ok_or_else(|| LuminaError::Capture("capture timestamp sequence exhausted".into()))?;
    let next = candidate.max(floor);
    if next > MAX_CODEC_PTS {
        return Err(LuminaError::Capture(
            "capture codec timestamp range exhausted".into(),
        ));
    }
    Ok(next)
}

fn wall_now_micros() -> Result<u64> {
    let elapsed = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_err(|_| LuminaError::Capture("capture wall clock predates UNIX epoch".into()))?;
    u64::try_from(elapsed.as_micros())
        .map_err(|_| LuminaError::Capture("capture wall timestamp range exhausted".into()))
}

pub(crate) fn now_micros() -> Result<u64> {
    static CLOCK: OnceLock<Mutex<WallCaptureClock>> = OnceLock::new();
    let mut clock = CLOCK
        .get_or_init(|| Mutex::new(WallCaptureClock::default()))
        .lock()
        .map_err(|_| LuminaError::Capture("capture clock lock poisoned".into()))?;
    // Observe under this lock: a contended caller must not submit an Instant
    // sampled before a newer caller initialized/advanced the shared timeline.
    clock.stamp_sampled(Instant::now(), wall_now_micros)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::Cell;

    #[test]
    fn wall_changes_after_first_stamp_cannot_change_the_capture_timeline() {
        let base = Instant::now();
        let mut clock = WallCaptureClock::default();
        let wall_samples = Cell::new(0);
        assert_eq!(
            clock
                .stamp_sampled(base, || {
                    wall_samples.set(wall_samples.get() + 1);
                    Ok(10_000_000)
                })
                .unwrap(),
            10_000_000
        );
        assert_eq!(
            clock
                .stamp_sampled(base + Duration::from_micros(16_666), || {
                    wall_samples.set(wall_samples.get() + 1);
                    Ok(1_000_000)
                })
                .unwrap(),
            10_016_666
        );
        assert_eq!(
            clock
                .stamp_sampled(base + Duration::from_micros(33_333), || {
                    wall_samples.set(wall_samples.get() + 1);
                    Ok(90_000_000)
                })
                .unwrap(),
            10_033_333
        );
        assert_eq!(
            wall_samples.get(),
            1,
            "civil time is sampled only at the anchor"
        );
    }

    #[test]
    fn equal_samples_are_unique_and_pause_uses_elapsed_time_without_reset() {
        let base = Instant::now();
        let mut clock = WallCaptureClock::default();
        assert_eq!(
            clock.stamp_sampled(base, || Ok(10_000_000)).unwrap(),
            10_000_000
        );
        assert_eq!(
            clock
                .stamp_sampled(base, || panic!("wall time resampled"))
                .unwrap(),
            10_000_001
        );
        assert_eq!(
            clock
                .stamp_sampled(base, || panic!("wall time resampled"))
                .unwrap(),
            10_000_002
        );
        assert_eq!(
            clock
                .stamp_sampled(base + Duration::from_micros(500_001), || {
                    panic!("wall time resampled")
                })
                .unwrap(),
            10_500_001
        );
        // Reusing this provider across a capture pause keeps the original
        // anchor and advances by elapsed time, rather than one microsecond/frame.
        assert_eq!(
            clock
                .stamp_sampled(base + Duration::from_secs(2), || {
                    panic!("wall time resampled")
                })
                .unwrap(),
            12_000_000
        );
    }

    #[test]
    fn backwards_monotonic_sample_errors_without_reanchoring_or_committing() {
        let base = Instant::now();
        let mut clock = WallCaptureClock::default();
        clock.stamp_sampled(base, || Ok(10_000_000)).unwrap();
        assert_eq!(
            clock
                .stamp_sampled(base + Duration::from_micros(16_666), || {
                    panic!("wall time resampled")
                })
                .unwrap(),
            10_016_666
        );
        assert!(matches!(
            clock.stamp_sampled(base + Duration::from_micros(16_665), || {
                panic!("failed stamp must not reanchor")
            }),
            Err(LuminaError::Capture(_))
        ));
        assert_eq!(
            clock
                .stamp_sampled(base + Duration::from_micros(33_333), || {
                    panic!("failed stamp must not reanchor")
                })
                .unwrap(),
            10_033_333
        );
    }

    #[test]
    fn unsuccessful_first_wall_sample_does_not_install_an_anchor() {
        let base = Instant::now();
        let mut clock = WallCaptureClock::default();
        assert!(matches!(
            clock.stamp_sampled(base, || {
                Err(LuminaError::Capture(
                    "controlled invalid first wall sample".into(),
                ))
            }),
            Err(LuminaError::Capture(_))
        ));
        assert_eq!(
            clock
                .stamp_sampled(base + Duration::from_secs(1), || Ok(77))
                .unwrap(),
            77
        );
        assert_eq!(
            clock
                .stamp_sampled(base + Duration::from_secs(2), || {
                    panic!("first failed sample must not have installed an earlier anchor")
                })
                .unwrap(),
            1_000_077
        );
    }

    #[test]
    fn signed_codec_range_and_sequence_exhaustion_return_typed_errors() {
        let base = Instant::now();
        let mut clock = WallCaptureClock::default();
        assert!(matches!(
            clock.stamp_sampled(base, || Ok(MAX_CODEC_PTS + 1)),
            Err(LuminaError::Capture(_))
        ));
        assert_eq!(
            clock.stamp_sampled(base, || Ok(MAX_CODEC_PTS - 1)).unwrap(),
            MAX_CODEC_PTS - 1
        );
        assert_eq!(
            clock
                .stamp_sampled(base, || panic!("wall time resampled"))
                .unwrap(),
            MAX_CODEC_PTS
        );
        for _ in 0..2 {
            assert!(matches!(
                clock.stamp_sampled(base, || panic!("exhaustion must not reset")),
                Err(LuminaError::Capture(_))
            ));
        }
    }

    #[test]
    fn global_wrapper_serializes_competing_callers_and_remains_fresh_for_later_callers() {
        use std::sync::{Arc, Barrier};

        let before = now_micros().unwrap();
        let start = Arc::new(Barrier::new(3));
        let workers: Vec<_> = (0..2)
            .map(|_| {
                let start = Arc::clone(&start);
                std::thread::spawn(move || {
                    start.wait();
                    let stamps: Vec<_> = (0..64).map(|_| now_micros().unwrap()).collect();
                    assert!(stamps.windows(2).all(|pair| pair[0] < pair[1]));
                    stamps
                })
            })
            .collect();
        start.wait();
        let mut stamps: Vec<_> = workers
            .into_iter()
            .flat_map(|worker| worker.join().expect("capture clock caller must retire"))
            .collect();
        assert_eq!(stamps.len(), 128);
        stamps.sort_unstable();
        assert!(before < stamps[0]);
        assert!(
            stamps.windows(2).all(|pair| pair[0] < pair[1]),
            "one actual shared wrapper assigns unique stamps across competing callers"
        );
        let latest = *stamps.last().unwrap();
        // Later callers (including a newly constructed capture backend) use
        // the same persistent wrapper, never an independently reset timeline.
        assert!(now_micros().unwrap() > latest);
    }

    #[test]
    fn checked_elapsed_addition_and_unsigned_sequence_never_wrap_or_fabricate_pts() {
        assert!(matches!(
            next_pts(1, 1, Duration::MAX),
            Err(LuminaError::Capture(_))
        ));
        assert!(matches!(
            next_pts(u64::MAX, 0, Duration::from_micros(1)),
            Err(LuminaError::Capture(_))
        ));
        assert!(matches!(
            next_pts(0, u64::MAX, Duration::ZERO),
            Err(LuminaError::Capture(_))
        ));
        assert!(matches!(
            next_pts(MAX_CODEC_PTS, MAX_CODEC_PTS - 1, Duration::from_micros(1)),
            Err(LuminaError::Capture(_))
        ));
    }
}
