//! In-process pipeline stage timings. Not glass-to-glass and not a competitor bakeoff.

use parking_lot::Mutex;
use serde::Serialize;
use std::sync::LazyLock;

const MAX_SAMPLES: usize = 256;

#[derive(Debug, Clone, Copy, Default, Serialize)]
pub struct StagePercentiles {
    pub p50_us: u64,
    pub p95_us: u64,
    pub p99_us: u64,
    pub samples: usize,
}

#[derive(Debug, Clone, Copy, Default)]
pub struct PipelineSample {
    pub capture_us: u64,
    pub encode_us: u64,
    pub send_queue_us: u64,
    pub transport_us: u64,
    pub decode_us: u64,
    pub present_us: u64,
    /// Viewer-local now − host capture timestamp. Clocks are not synchronized.
    pub capture_to_present_us: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct PipelineLatencySnapshot {
    pub schema: u32,
    pub claim: &'static str,
    pub not_glass_to_glass: bool,
    pub not_competitor_bakeoff: bool,
    pub path: String,
    pub samples: usize,
    pub stages_us: PipelineStages,
    pub notes: &'static str,
}

#[derive(Debug, Clone, Serialize)]
pub struct PipelineStages {
    pub capture: StagePercentiles,
    pub encode: StagePercentiles,
    pub send_queue: StagePercentiles,
    pub transport: StagePercentiles,
    pub decode: StagePercentiles,
    pub present: StagePercentiles,
    pub capture_to_present: StagePercentiles,
}

struct Recorder {
    samples: Vec<PipelineSample>,
}

impl Recorder {
    fn new() -> Self {
        Self {
            samples: Vec::with_capacity(64),
        }
    }

    fn record(&mut self, sample: PipelineSample) {
        if self.samples.len() >= MAX_SAMPLES {
            self.samples.remove(0);
        }
        self.samples.push(sample);
    }

    fn snapshot(&self, path: &str) -> PipelineLatencySnapshot {
        PipelineLatencySnapshot {
            schema: 1,
            claim: "loopback-pipeline-stages",
            not_glass_to_glass: true,
            not_competitor_bakeoff: true,
            path: path.to_string(),
            samples: self.samples.len(),
            stages_us: PipelineStages {
                capture: percentiles(self.samples.iter().map(|s| s.capture_us)),
                encode: percentiles(self.samples.iter().map(|s| s.encode_us)),
                send_queue: percentiles(self.samples.iter().map(|s| s.send_queue_us)),
                transport: percentiles(self.samples.iter().map(|s| s.transport_us)),
                decode: percentiles(self.samples.iter().map(|s| s.decode_us)),
                present: percentiles(self.samples.iter().map(|s| s.present_us)),
                capture_to_present: percentiles(self.samples.iter().map(|s| s.capture_to_present_us)),
            },
            notes: "In-process stage times only. Transport is QUIC RTT or 0 on encode/decode loopback. These numbers are not glass-to-glass and must not be compared to AnyDesk or RustDesk in-app latency.",
        }
    }
}

static RECORDER: LazyLock<Mutex<Recorder>> = LazyLock::new(|| Mutex::new(Recorder::new()));

pub fn record_sample(sample: PipelineSample) {
    RECORDER.lock().record(sample);
}

pub fn snapshot(path: impl Into<String>) -> PipelineLatencySnapshot {
    RECORDER.lock().snapshot(&path.into())
}

pub fn reset() {
    RECORDER.lock().samples.clear();
}

pub fn snapshot_json(path: impl Into<String>) -> String {
    serde_json::to_string_pretty(&snapshot(path)).unwrap_or_else(|_| "{}".into())
}

fn percentiles(values: impl Iterator<Item = u64>) -> StagePercentiles {
    let mut values: Vec<u64> = values.collect();
    let samples = values.len();
    if samples == 0 {
        return StagePercentiles::default();
    }
    values.sort_unstable();
    StagePercentiles {
        p50_us: percentile(&values, 50),
        p95_us: percentile(&values, 95),
        p99_us: percentile(&values, 99),
        samples,
    }
}

fn percentile(sorted: &[u64], pct: usize) -> u64 {
    if sorted.is_empty() {
        return 0;
    }
    let idx = ((pct.saturating_mul(sorted.len().saturating_sub(1))) / 100).min(sorted.len() - 1);
    sorted[idx]
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn snapshot_reports_percentiles() {
        reset();
        for i in 1..=20 {
            record_sample(PipelineSample {
                capture_us: 100,
                encode_us: i * 10,
                send_queue_us: 20,
                transport_us: 0,
                decode_us: i * 5,
                present_us: 30,
                capture_to_present_us: 1_000 + i,
            });
        }
        let snap = snapshot("test-loopback");
        assert!(snap.not_glass_to_glass);
        assert!(snap.not_competitor_bakeoff);
        assert_eq!(snap.samples, 20);
        assert!(snap.stages_us.encode.p50_us > 0);
        assert!(snap.stages_us.decode.p95_us >= snap.stages_us.decode.p50_us);
    }
}
