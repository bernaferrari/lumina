//! Measured local work and transport RTT. Missing stages stay unmeasured.
//! Not glass-to-glass and not a competitor bakeoff.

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
    pub capture_us: Option<u64>,
    pub encode_us: Option<u64>,
    pub send_queue_us: Option<u64>,
    /// Transport RTT, not one-way delivery time.
    pub transport_us: Option<u64>,
    pub decode_us: Option<u64>,
    /// Local enqueue/cache or probe work, not display presentation.
    pub present_us: Option<u64>,
    /// Sum of measured in-process stages only. Remote clocks are not synchronized.
    pub capture_to_present_us: Option<u64>,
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
    pub capture: Option<StagePercentiles>,
    pub encode: Option<StagePercentiles>,
    pub send_queue: Option<StagePercentiles>,
    pub transport: Option<StagePercentiles>,
    pub decode: Option<StagePercentiles>,
    pub present: Option<StagePercentiles>,
    pub capture_to_present: Option<StagePercentiles>,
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
            schema: 2,
            claim: "local-stage-durations-and-transport-rtt",
            not_glass_to_glass: true,
            not_competitor_bakeoff: true,
            path: path.to_string(),
            samples: self.samples.len(),
            stages_us: PipelineStages {
                capture: percentiles(self.samples.iter().filter_map(|s| s.capture_us)),
                encode: percentiles(self.samples.iter().filter_map(|s| s.encode_us)),
                send_queue: percentiles(self.samples.iter().filter_map(|s| s.send_queue_us)),
                transport: percentiles(self.samples.iter().filter_map(|s| s.transport_us)),
                decode: percentiles(self.samples.iter().filter_map(|s| s.decode_us)),
                present: percentiles(self.samples.iter().filter_map(|s| s.present_us)),
                capture_to_present: percentiles(
                    self.samples.iter().filter_map(|s| s.capture_to_present_us),
                ),
            },
            notes: "Null means unmeasured; only measured local durations contribute to stage percentiles. Transport is RTT, or an explicit zero when the in-process probe traverses no transport. Present is local enqueue/cache or probe work, not compositor presentation or scan-out. Capture-to-present is only an in-process stage-duration sum; unsynchronized host/viewer clocks are never subtracted. These numbers are not glass-to-glass and must not be compared to AnyDesk or RustDesk in-app latency.",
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

fn percentiles(values: impl Iterator<Item = u64>) -> Option<StagePercentiles> {
    let mut values: Vec<u64> = values.collect();
    let samples = values.len();
    if samples == 0 {
        return None;
    }
    values.sort_unstable();
    Some(StagePercentiles {
        p50_us: percentile(&values, 50),
        p95_us: percentile(&values, 95),
        p99_us: percentile(&values, 99),
        samples,
    })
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
    fn unmeasured_stages_are_null_in_json() {
        let mut recorder = Recorder::new();
        recorder.record(PipelineSample::default());
        let json = serde_json::to_value(recorder.snapshot("viewer-session")).unwrap();
        assert_eq!(json["schema"], 2);
        assert_eq!(json["claim"], "local-stage-durations-and-transport-rtt");
        assert!(json["notes"].as_str().unwrap().contains("unsynchronized"));
        for stage in [
            "capture",
            "encode",
            "send_queue",
            "transport",
            "decode",
            "present",
            "capture_to_present",
        ] {
            assert!(
                json["stages_us"][stage].is_null(),
                "unmeasured {stage} must not export numeric percentiles: {}",
                json["stages_us"][stage]
            );
        }
    }

    #[test]
    fn missing_samples_are_excluded_and_measured_zero_is_preserved() {
        let mut recorder = Recorder::new();
        recorder.record(PipelineSample::default());
        recorder.record(PipelineSample {
            encode_us: Some(0),
            present_us: Some(0),
            ..Default::default()
        });
        for encode_us in [40, 80] {
            recorder.record(PipelineSample {
                encode_us: Some(encode_us),
                ..Default::default()
            });
        }
        let json = serde_json::to_value(recorder.snapshot("local-work")).unwrap();
        assert_eq!(json["samples"], 4);
        assert_eq!(
            json["stages_us"]["encode"],
            serde_json::json!({"p50_us": 40, "p95_us": 40, "p99_us": 40, "samples": 3})
        );
        assert_eq!(
            json["stages_us"]["present"],
            serde_json::json!({"p50_us": 0, "p95_us": 0, "p99_us": 0, "samples": 1})
        );
        assert!(json["stages_us"]["capture_to_present"].is_null());
    }

    #[test]
    fn snapshot_reports_percentiles() {
        let mut recorder = Recorder::new();
        for i in 1..=20 {
            recorder.record(PipelineSample {
                capture_us: Some(100),
                encode_us: Some(i * 10),
                send_queue_us: Some(20),
                transport_us: Some(0),
                decode_us: Some(i * 5),
                present_us: Some(30),
                capture_to_present_us: Some(1_000 + i),
            });
        }
        let snap = recorder.snapshot("test-loopback");
        assert!(snap.not_glass_to_glass);
        assert!(snap.not_competitor_bakeoff);
        assert_eq!(snap.samples, 20);
        assert_eq!(snap.stages_us.capture.unwrap().p50_us, 100);
        assert_eq!(snap.stages_us.encode.unwrap().p50_us, 100);
        assert_eq!(snap.stages_us.decode.unwrap().p95_us, 95);
        assert_eq!(snap.stages_us.send_queue.unwrap().p99_us, 20);
        assert_eq!(snap.stages_us.present.unwrap().p50_us, 30);
        assert_eq!(snap.stages_us.transport.unwrap().p95_us, 0);
        assert_eq!(snap.stages_us.capture_to_present.unwrap().p99_us, 1_019);
    }
}
