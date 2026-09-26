//! Motion-adaptive rav1e tuning — AV1 faster than "average" via perceptual math.
//!
//! Cheats:
//! - `sqrt(motion)` bitrate curve: static UIs spend ~35% of peak bitrate
//! - Tile count scales with motion: fewer tiles when static = less sync overhead
//! - Aggressive speed_settings: no lookahead, no CDEF/LRF/multiref
//!
//! Chroma-plane reuse during low luma motion was removed: the trigger was
//! purely luma-based, so a color-only change (identical luma, different
//! chroma) would have had its U/V planes silently frozen at a stale baseline
//! and never reached the viewer. Making the reuse provably correct would
//! require proving the current chroma equals the baseline — at which point
//! reusing it is a no-op. The encoder always sends real chroma.

use crate::motion::MotionMetrics;

#[derive(Debug, Clone, Copy)]
pub struct FastAv1Tuning {
    pub speed_preset: u8,
    pub tile_count: usize,
    pub bitrate_kbps: u32,
}

/// Derive encoder knobs from motion score using sqrt compression (Weber-Fechner-ish).
pub fn tune_for_motion(
    base_bitrate_kbps: u32,
    base_speed: u8,
    motion_score: f64,
    threads: usize,
) -> FastAv1Tuning {
    let motion = motion_score.clamp(0.0, 1.0);
    // sqrt: static ≈ 0.35× bitrate, full motion ≈ 1.0× — same perceived quality, fewer bits.
    let bitrate_factor = 0.35 + 0.65 * motion.sqrt();
    let bitrate_kbps = ((f64::from(base_bitrate_kbps) * bitrate_factor).round() as u32).max(800);

    // Fewer tiles when static — tile parallelism has fixed overhead per frame.
    let tile_scale = 0.45 + 0.55 * motion;
    let tile_count = ((threads as f64 * tile_scale).round() as usize).clamp(1, threads.min(16));

    let speed_preset = if motion > 0.55 {
        base_speed.saturating_sub(1).max(8)
    } else {
        base_speed.min(10)
    };

    FastAv1Tuning {
        speed_preset,
        tile_count,
        bitrate_kbps,
    }
}

pub fn tune_from_metrics(
    base_bitrate_kbps: u32,
    base_speed: u8,
    metrics: &MotionMetrics,
    threads: usize,
) -> FastAv1Tuning {
    tune_for_motion(base_bitrate_kbps, base_speed, metrics.motion_score, threads)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn static_scene_cuts_bitrate_and_tiles() {
        let tuning = tune_for_motion(12_000, 10, 0.02, 8);
        assert!(tuning.bitrate_kbps < 6_000);
        assert!(tuning.tile_count <= 4);
    }

    #[test]
    fn full_motion_uses_peak_bitrate() {
        let tuning = tune_for_motion(12_000, 10, 1.0, 8);
        assert_eq!(tuning.bitrate_kbps, 12_000);
    }
}
