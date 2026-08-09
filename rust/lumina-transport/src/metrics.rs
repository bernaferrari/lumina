use std::time::Instant;

#[derive(Debug, Clone, Copy)]
pub struct StreamMetricsSnapshot {
    pub latency_ms: f64,
    pub fps: f64,
    pub bitrate_kbps: f64,
    pub packet_loss: f64,
    pub jitter_ms: f64,
}

/// Rolling viewer-side stream metrics from frame arrivals.
pub struct StreamMetricsSampler {
    started: Instant,
    frames: u64,
    bytes: u64,
    last_timestamp_us: u64,
    last_arrival: Option<Instant>,
    jitter_ema_ms: f64,
    inferred_loss_frames: u64,
    latency_ms: f64,
    expected_frame_interval_us: u64,
}

impl StreamMetricsSampler {
    pub fn new(latency_ms: f64) -> Self {
        Self {
            started: Instant::now(),
            frames: 0,
            bytes: 0,
            last_timestamp_us: 0,
            last_arrival: None,
            jitter_ema_ms: 0.0,
            inferred_loss_frames: 0,
            latency_ms: latency_ms.max(0.0),
            expected_frame_interval_us: 16_667,
        }
    }

    pub fn set_latency_ms(&mut self, latency_ms: f64) {
        self.latency_ms = latency_ms.max(0.0);
    }

    pub fn record_frame(&mut self, timestamp_us: u64, payload_len: usize) {
        let now = Instant::now();
        if self.last_timestamp_us > 0 && timestamp_us > self.last_timestamp_us {
            let delta_us = timestamp_us - self.last_timestamp_us;
            if delta_us > self.expected_frame_interval_us.saturating_mul(2) {
                let expected = delta_us / self.expected_frame_interval_us.max(1);
                self.inferred_loss_frames = self
                    .inferred_loss_frames
                    .saturating_add(expected.saturating_sub(1));
            }
        }
        if let Some(previous) = self.last_arrival {
            let gap_ms = now.duration_since(previous).as_secs_f64() * 1000.0;
            self.jitter_ema_ms = if self.frames <= 1 {
                gap_ms
            } else {
                self.jitter_ema_ms * 0.85 + gap_ms * 0.15
            };
        }
        self.last_arrival = Some(now);
        self.last_timestamp_us = timestamp_us;
        self.frames += 1;
        self.bytes = self
            .bytes
            .saturating_add(u64::try_from(payload_len).unwrap_or(u64::MAX));
    }

    pub fn maybe_snapshot(&self, every_n_frames: u64) -> Option<StreamMetricsSnapshot> {
        if !self.frames.is_multiple_of(every_n_frames.max(1)) {
            return None;
        }
        let elapsed_secs = self.started.elapsed().as_secs_f64().max(0.001);
        let expected_frames =
            (elapsed_secs * 1_000_000.0 / self.expected_frame_interval_us as f64).max(1.0);
        let loss = (self.inferred_loss_frames as f64 / expected_frames * 100.0).clamp(0.0, 100.0);
        Some(StreamMetricsSnapshot {
            latency_ms: self.latency_ms,
            fps: f64::from(self.frames as u32) / elapsed_secs,
            bitrate_kbps: (f64::from(self.bytes as u32) * 8.0) / elapsed_secs / 1000.0,
            packet_loss: loss,
            jitter_ms: self.jitter_ema_ms.max(0.0),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sampler_emits_after_interval() {
        let mut sampler = StreamMetricsSampler::new(12.0);
        for index in 0..15u64 {
            sampler.record_frame(index * 16_667, 4_096);
        }
        let snapshot = sampler.maybe_snapshot(15).expect("metrics snapshot");
        assert!(snapshot.fps > 0.0);
        assert_eq!(snapshot.latency_ms, 12.0);
    }
}
