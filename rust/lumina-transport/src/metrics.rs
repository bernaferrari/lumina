use std::time::{Duration, Instant};

const MAX_FRAME_AGE_MS: f64 = 60_000.0;
const MAX_QUEUE_DEPTH: usize = 65_535;
const MAX_BACKPRESSURE_MS: f64 = 60_000.0;
const UNIX_TIMESTAMP_MIN_US: u64 = 1_000_000_000_000;
const RATE_BUCKET_MS: u64 = 50;
const RATE_BUCKETS: usize = 40;
const RATE_WINDOW: Duration = Duration::from_secs(2);
// The first few frames can arrive as a buffered burst. Wait a quarter-second
// worth of observation before allowing that burst to imply an enormous FPS.
const MIN_RATE_OBSERVATION: Duration = Duration::from_millis(250);

#[derive(Clone, Copy, Default)]
struct RateBucket {
    id: Option<u64>,
    delivered: u64,
    decoded: u64,
    presented: u64,
    bytes: u64,
}

#[derive(Debug, Clone, Copy)]
pub struct StreamMetricsSnapshot {
    pub latency_ms: f64,
    pub fps: f64,
    pub bitrate_kbps: f64,
    /// Packet-loss fraction when observed by a transport. The frame-arrival
    /// sampler has no inbound packet-loss measurement and reports 0.0 as
    /// no measured evidence, not proof that the network is loss-free.
    pub packet_loss: f64,
    pub jitter_ms: f64,
    /// Saturating count of frames accepted by the viewer-side delivery stage.
    pub delivered_frames: u64,
    /// Recent delivery rate over at most two seconds, quantized to 50ms buckets.
    pub delivered_fps: f64,
    /// Saturating count of frames for which decoding produced an output.
    pub decoded_frames: u64,
    /// Recent decode-output rate over the same bounded observation window.
    pub decoded_fps: f64,
    /// Saturating count of frames accepted by the presentation stage.
    pub presented_frames: u64,
    /// Recent presentation-acceptance rate, not a display-vsync measurement.
    pub presented_fps: f64,
    /// Bounded age at the most recently observed decode/presentation stage.
    /// Wall-clock source timestamps use source age; other timestamp domains
    /// fall back to viewer-local delivery-to-stage age.
    pub frame_age_ms: f64,
    /// Most recently observed bounded queue depth and configured capacity.
    pub queue_depth: u32,
    pub queue_capacity: u32,
    /// Cumulative bounded time spent waiting on a backpressured stage.
    pub backpressure_ms: f64,
    pub backpressure_events: u64,
    /// True ONLY on the relayed host production statement
    /// ([`StreamMetricsSnapshot::desktop_idle_healthy_heartbeat`]): the host
    /// captured the desktop, found it unchanged, and deliberately skipped
    /// the encode. Every measured snapshot carries false — this field is an
    /// additive optional signal, never a measurement.
    pub desktop_idle_healthy: bool,
}

impl StreamMetricsSnapshot {
    /// The host's explicit idle-but-healthy production statement, relayed
    /// over the control channel when the capture loop takes a deliberate
    /// static-skip branch (capture succeeded, desktop unchanged, encode
    /// skipped). All measurement fields are zero on purpose: this is a
    /// statement about the SENDER's media production, not an observation of
    /// the viewer's decode/presentation pipeline, and consumers must treat
    /// only [`Self::desktop_idle_healthy`] as meaningful.
    pub fn desktop_idle_healthy_heartbeat() -> Self {
        Self {
            latency_ms: 0.0,
            fps: 0.0,
            bitrate_kbps: 0.0,
            packet_loss: 0.0,
            jitter_ms: 0.0,
            delivered_frames: 0,
            delivered_fps: 0.0,
            decoded_frames: 0,
            decoded_fps: 0.0,
            presented_frames: 0,
            presented_fps: 0.0,
            frame_age_ms: 0.0,
            queue_depth: 0,
            queue_capacity: 0,
            backpressure_ms: 0.0,
            backpressure_events: 0,
            desktop_idle_healthy: true,
        }
    }
}

/// Viewer-side stream metrics from frame arrivals.
///
/// A timestamp gap describes sender production cadence, which may change with
/// configured FPS or intentional unchanged-desktop skips. It cannot establish
/// whether an incoming network packet was lost, so this sampler reports no
/// measured packet-loss evidence rather than estimating loss from frame gaps.
pub struct StreamMetricsSampler {
    started: Instant,
    // Fixed storage: rates must neither retain a whole session nor grow with
    // frame rate. A bucket represents no more than 50ms of boundary uncertainty.
    rates: [RateBucket; RATE_BUCKETS],
    frames: u64,
    bytes: u64,
    last_timestamp_us: u64,
    last_arrival: Option<Instant>,
    jitter_ema_ms: f64,
    latency_ms: f64,
    delivered_frames: u64,
    decoded_frames: u64,
    presented_frames: u64,
    frame_age_ms: f64,
    last_delivered_at: Option<Instant>,
    last_delivered_timestamp_us: u64,
    queue_depth: u32,
    queue_capacity: u32,
    backpressure_ms: f64,
    backpressure_events: u64,
}

impl StreamMetricsSampler {
    pub fn new(latency_ms: f64) -> Self {
        Self {
            started: Instant::now(),
            rates: [RateBucket::default(); RATE_BUCKETS],
            frames: 0,
            bytes: 0,
            last_timestamp_us: 0,
            last_arrival: None,
            jitter_ema_ms: 0.0,
            latency_ms: latency_ms.max(0.0),
            delivered_frames: 0,
            decoded_frames: 0,
            presented_frames: 0,
            frame_age_ms: 0.0,
            last_delivered_at: None,
            last_delivered_timestamp_us: 0,
            queue_depth: 0,
            queue_capacity: 0,
            backpressure_ms: 0.0,
            backpressure_events: 0,
        }
    }

    pub fn set_latency_ms(&mut self, latency_ms: f64) {
        self.latency_ms = latency_ms.max(0.0);
    }

    pub fn record_frame(&mut self, timestamp_us: u64, payload_len: usize) {
        // Keep the original method as a delivery-stage alias for callers that
        // predate the stage-specific API.
        self.record_delivered(timestamp_us, payload_len);
    }

    /// Record a frame entering the viewer pipeline.
    pub fn record_delivered(&mut self, timestamp_us: u64, payload_len: usize) {
        self.record_delivered_at(timestamp_us, payload_len, Instant::now());
    }

    fn record_delivered_at(&mut self, timestamp_us: u64, payload_len: usize, now: Instant) {
        let sender_gap_ms = if self.last_timestamp_us > 0 && timestamp_us > self.last_timestamp_us {
            Some((timestamp_us - self.last_timestamp_us) as f64 / 1_000.0)
        } else {
            None
        };
        if let (Some(previous), Some(sender_gap_ms)) = (self.last_arrival, sender_gap_ms) {
            let arrival_gap_ms = now.duration_since(previous).as_secs_f64() * 1_000.0;
            let variation_ms = (arrival_gap_ms - sender_gap_ms).abs();
            self.jitter_ema_ms = if self.frames <= 1 {
                variation_ms
            } else {
                self.jitter_ema_ms * 0.85 + variation_ms * 0.15
            };
        }
        self.last_arrival = Some(now);
        self.last_timestamp_us = timestamp_us;
        self.frames += 1;
        self.bytes = self
            .bytes
            .saturating_add(u64::try_from(payload_len).unwrap_or(u64::MAX));
        self.delivered_frames = self.delivered_frames.saturating_add(1);
        self.last_delivered_at = Some(now);
        self.last_delivered_timestamp_us = timestamp_us;
        let bucket = self.rate_bucket(now);
        bucket.delivered = bucket.delivered.saturating_add(1);
        bucket.bytes = bucket
            .bytes
            .saturating_add(u64::try_from(payload_len).unwrap_or(u64::MAX));
    }

    /// Record a frame that produced a decoded output.
    pub fn record_decoded(&mut self) {
        self.record_decoded_at(Instant::now());
    }

    fn record_decoded_at(&mut self, now: Instant) {
        self.decoded_frames = self.decoded_frames.saturating_add(1);
        let bucket = self.rate_bucket(now);
        bucket.decoded = bucket.decoded.saturating_add(1);
        self.observe_frame_age(now);
    }

    /// Record a frame accepted by the presentation stage.
    pub fn record_presented(&mut self) {
        self.record_presented_at(Instant::now());
    }

    fn record_presented_at(&mut self, now: Instant) {
        self.presented_frames = self.presented_frames.saturating_add(1);
        let bucket = self.rate_bucket(now);
        bucket.presented = bucket.presented.saturating_add(1);
        self.observe_frame_age(now);
    }

    /// Record the current occupancy of a bounded queue.
    pub fn record_queue_depth(&mut self, depth: usize, capacity: usize) {
        let bounded_capacity = capacity.min(MAX_QUEUE_DEPTH);
        let bounded_depth = depth.min(bounded_capacity).min(MAX_QUEUE_DEPTH);
        self.queue_depth = u32::try_from(bounded_depth).unwrap_or(u32::MAX);
        self.queue_capacity = u32::try_from(bounded_capacity).unwrap_or(u32::MAX);
    }

    /// Record time spent waiting for a bounded stage to accept work.
    pub fn record_backpressure(&mut self, waited: std::time::Duration) {
        let waited_ms = (waited.as_secs_f64() * 1_000.0).clamp(0.0, MAX_BACKPRESSURE_MS);
        self.backpressure_ms = (self.backpressure_ms + waited_ms).min(MAX_BACKPRESSURE_MS);
        if waited_ms > 0.0 {
            self.backpressure_events = self.backpressure_events.saturating_add(1);
        }
    }

    fn observe_frame_age(&mut self, now: Instant) {
        let Some(delivered_at) = self.last_delivered_at else {
            return;
        };
        let local_age_ms = now
            .saturating_duration_since(delivered_at)
            .as_secs_f64()
            .mul_add(1_000.0, 0.0)
            .clamp(0.0, MAX_FRAME_AGE_MS);
        let source_age_ms = if self.last_delivered_timestamp_us >= UNIX_TIMESTAMP_MIN_US {
            let now_us = std::time::SystemTime::now()
                .duration_since(std::time::SystemTime::UNIX_EPOCH)
                .map(|elapsed| elapsed.as_micros().min(u128::from(u64::MAX)) as u64)
                .unwrap_or(0);
            now_us
                .saturating_sub(self.last_delivered_timestamp_us)
                .saturating_div(1_000) as f64
        } else {
            local_age_ms
        };
        self.frame_age_ms = source_age_ms.clamp(0.0, MAX_FRAME_AGE_MS);
    }

    fn rate_bucket_id(&self, now: Instant) -> u64 {
        (now.saturating_duration_since(self.started).as_millis() / u128::from(RATE_BUCKET_MS))
            .min(u128::from(u64::MAX)) as u64
    }

    fn rate_bucket(&mut self, now: Instant) -> &mut RateBucket {
        let id = self.rate_bucket_id(now);
        let slot = (id % RATE_BUCKETS as u64) as usize;
        let bucket = &mut self.rates[slot];
        if bucket.id != Some(id) {
            *bucket = RateBucket {
                id: Some(id),
                ..RateBucket::default()
            };
        }
        bucket
    }

    fn recent_rates(&self, now: Instant) -> RateBucket {
        let current_id = self.rate_bucket_id(now);
        let mut recent = RateBucket::default();
        for bucket in &self.rates {
            if bucket
                .id
                .is_some_and(|id| id <= current_id && current_id - id < RATE_BUCKETS as u64)
            {
                recent.delivered = recent.delivered.saturating_add(bucket.delivered);
                recent.decoded = recent.decoded.saturating_add(bucket.decoded);
                recent.presented = recent.presented.saturating_add(bucket.presented);
                recent.bytes = recent.bytes.saturating_add(bucket.bytes);
            }
        }
        recent
    }

    pub fn maybe_snapshot(&self, every_n_frames: u64) -> Option<StreamMetricsSnapshot> {
        self.maybe_snapshot_at(every_n_frames, Instant::now())
    }

    fn maybe_snapshot_at(
        &self,
        every_n_frames: u64,
        now: Instant,
    ) -> Option<StreamMetricsSnapshot> {
        if !self.frames.is_multiple_of(every_n_frames.max(1)) {
            return None;
        }
        let elapsed_secs = now
            .saturating_duration_since(self.started)
            .min(RATE_WINDOW)
            .max(MIN_RATE_OBSERVATION)
            .as_secs_f64();
        let recent = self.recent_rates(now);
        Some(StreamMetricsSnapshot {
            latency_ms: self.latency_ms,
            fps: recent.delivered as f64 / elapsed_secs,
            bitrate_kbps: (recent.bytes as f64 * 8.0) / elapsed_secs / 1_000.0,
            // No inbound packet-loss counter is available at this seam. Do not
            // turn valid variable-rate production into network-loss evidence.
            packet_loss: 0.0,
            jitter_ms: self.jitter_ema_ms.max(0.0),
            delivered_frames: self.delivered_frames,
            delivered_fps: recent.delivered as f64 / elapsed_secs,
            decoded_frames: self.decoded_frames,
            decoded_fps: recent.decoded as f64 / elapsed_secs,
            presented_frames: self.presented_frames,
            presented_fps: recent.presented as f64 / elapsed_secs,
            frame_age_ms: self.frame_age_ms,
            queue_depth: self.queue_depth,
            queue_capacity: self.queue_capacity,
            backpressure_ms: self.backpressure_ms,
            backpressure_events: self.backpressure_events,
            // Measured snapshots never claim the idle-healthy production
            // statement; only the heartbeat constructor sets it.
            desktop_idle_healthy: false,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;

    #[test]
    fn recent_frame_rate_recovers_after_a_long_idle_period() {
        let end = Instant::now();
        let mut sampler = StreamMetricsSampler::new(8.0);
        sampler.started = end - Duration::from_secs(12);
        for index in 0..120u64 {
            let at = end - Duration::from_secs(2) + Duration::from_micros(index * 16_667);
            sampler.record_delivered_at(1_000_000 + index * 16_667, 1_000, at);
        }
        let snapshot = sampler.maybe_snapshot(1).unwrap();
        assert!(
            (55.0..=65.0).contains(&snapshot.delivered_fps),
            "recent 60fps activity must not retain twelve seconds of idle history: {}",
            snapshot.delivered_fps
        );
        assert_eq!(snapshot.delivered_frames, 120);
        assert_eq!(snapshot.latency_ms, 8.0);
        assert_eq!(snapshot.packet_loss, 0.0);
    }

    #[test]
    fn recent_rates_keep_stage_counts_independent_and_expire_after_idle() {
        let start = Instant::now();
        let mut sampler = StreamMetricsSampler::new(19.0);
        sampler.started = start;
        for index in 0..120u64 {
            let at = start + Duration::from_secs(10) + Duration::from_micros(index * 16_667);
            sampler.record_delivered_at(1_000_000 + index * 16_667, 1_000, at);
            if index % 2 == 0 {
                sampler.record_decoded_at(at);
            }
            if index % 4 == 0 {
                sampler.record_presented_at(at);
            }
        }
        let active = sampler
            .maybe_snapshot_at(
                1,
                start + Duration::from_secs(12) - Duration::from_micros(1),
            )
            .unwrap();
        assert_eq!(active.fps, 60.0);
        assert_eq!(active.delivered_fps, 60.0);
        assert_eq!(active.decoded_fps, 30.0);
        assert_eq!(active.presented_fps, 15.0);
        assert_eq!(active.bitrate_kbps, 480.0);
        assert_eq!(active.latency_ms, 19.0);
        assert_eq!(active.packet_loss, 0.0);

        let idle = sampler
            .maybe_snapshot_at(1, start + Duration::from_secs(14))
            .unwrap();
        assert_eq!(idle.fps, 0.0);
        assert_eq!(idle.delivered_fps, 0.0);
        assert_eq!(idle.decoded_fps, 0.0);
        assert_eq!(idle.presented_fps, 0.0);
        assert_eq!(idle.bitrate_kbps, 0.0);
        assert_eq!(idle.delivered_frames, 120);
        assert_eq!(idle.decoded_frames, 60);
        assert_eq!(idle.presented_frames, 30);
        assert_eq!(idle.latency_ms, 19.0);
        assert_eq!(idle.packet_loss, 0.0);
        assert!(
            !idle.desktop_idle_healthy,
            "No arrival alone cannot prove a healthy idle desktop"
        );
    }

    #[test]
    fn startup_bursts_use_a_quarter_second_observation_floor() {
        let start = Instant::now();
        let mut sampler = StreamMetricsSampler::new(0.0);
        sampler.started = start;
        for index in 0..15u64 {
            sampler.record_delivered_at(index * 1_000, 1_000, start + Duration::from_millis(index));
        }
        let snapshot = sampler
            .maybe_snapshot_at(15, start + Duration::from_millis(15))
            .unwrap();
        assert_eq!(snapshot.fps, 60.0);
        assert_eq!(snapshot.bitrate_kbps, 480.0);
        assert_eq!(snapshot.delivered_frames, 15);
    }

    #[test]
    fn rate_storage_stays_fixed_as_the_session_and_frame_count_grow() {
        let start = Instant::now();
        let mut sampler = StreamMetricsSampler::new(0.0);
        sampler.started = start;
        for index in 0..20_000u64 {
            sampler.record_delivered_at(index * 1_000, 100, start + Duration::from_millis(index));
        }
        let snapshot = sampler
            .maybe_snapshot_at(1, start + Duration::from_millis(19_999))
            .unwrap();
        assert_eq!(sampler.rates.len(), 40);
        assert!(sampler.rates.iter().all(|bucket| bucket.id.unwrap() >= 360));
        assert_eq!(snapshot.delivered_frames, 20_000);
        assert_eq!(snapshot.delivered_fps, 1_000.0);
        assert_eq!(snapshot.bitrate_kbps, 800.0);
    }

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

    #[test]
    fn healthy_30fps_sender_cadence_does_not_report_packet_loss() {
        let mut sampler = StreamMetricsSampler::new(12.0);
        for index in 1..=30u64 {
            sampler.record_frame(index * 33_334, 4_096);
        }
        let snapshot = sampler.maybe_snapshot(30).expect("metrics snapshot");
        assert_eq!(
            snapshot.packet_loss, 0.0,
            "delivering every produced 30fps frame is not packet loss"
        );
        assert_eq!(snapshot.delivered_frames, 30);
    }

    #[test]
    fn sparse_sender_timestamps_do_not_establish_packet_loss() {
        let mut sampler = StreamMetricsSampler::new(0.0);
        sampler.record_frame(16_667, 1_000);
        sampler.record_frame(50_001, 1_000);
        let snapshot = sampler.maybe_snapshot(2).expect("metrics snapshot");
        assert_eq!(snapshot.packet_loss, 0.0);
    }

    #[test]
    fn variable_production_cadence_preserves_zero_loss_and_zero_jitter() {
        let mut sampler = StreamMetricsSampler::new(12.0);
        let start = Instant::now();
        // Sender production changes from 60fps to 30fps, 10fps, then 24fps.
        // Every produced frame arrives with the same timing as it was sent.
        for offset_us in [0, 16_667, 50_001, 150_001, 191_668] {
            sampler.record_delivered_at(
                1_000_000 + offset_us,
                1_000,
                start + Duration::from_micros(offset_us),
            );
        }
        let snapshot = sampler.maybe_snapshot(5).expect("metrics snapshot");
        assert_eq!(snapshot.packet_loss, 0.0);
        assert!(snapshot.jitter_ms < 0.001);
        assert_eq!(snapshot.delivered_frames, 5);
    }

    #[test]
    fn intentionally_static_desktop_gap_is_not_packet_loss_or_jitter() {
        let mut sampler = StreamMetricsSampler::new(12.0);
        let start = Instant::now();
        sampler.record_delivered_at(1_000_000, 1_000, start);
        // The host skips unchanged captures; the next produced frame arrives
        // thirty seconds later. No sixty-fps frames were promised in between.
        sampler.record_delivered_at(31_000_000, 1_000, start + Duration::from_secs(30));
        let snapshot = sampler.maybe_snapshot(2).expect("metrics snapshot");
        assert_eq!(snapshot.packet_loss, 0.0);
        assert!(snapshot.jitter_ms < 0.001);
        assert_eq!(snapshot.delivered_frames, 2);
    }

    #[test]
    fn healthy_arrivals_do_not_retain_loss_from_prior_slow_production() {
        let mut sampler = StreamMetricsSampler::new(200.0);
        for index in 1..=10_000u64 {
            sampler.record_frame(index * 100_000, 1_000);
        }
        sampler.set_latency_ms(8.0);
        for index in 1..=30u64 {
            sampler.record_frame(1_000_000_000 + index * 16_667, 1_000);
        }
        let snapshot = sampler.maybe_snapshot(1).expect("metrics snapshot");
        assert_eq!(
            snapshot.packet_loss, 0.0,
            "slow production history cannot prevent recovery on healthy arrivals"
        );
        assert_eq!(snapshot.latency_ms, 8.0);
        assert_eq!(snapshot.delivered_frames, 10_030);
    }

    #[test]
    fn jitter_tracks_timing_variation_not_frame_interval() {
        let mut sampler = StreamMetricsSampler::new(0.0);
        let start = Instant::now();
        sampler.record_delivered_at(16_667, 1_000, start);
        sampler.record_delivered_at(33_334, 1_000, start + Duration::from_micros(16_667));
        let snapshot = sampler.maybe_snapshot(2).expect("metrics snapshot");
        assert!(
            snapshot.jitter_ms < 0.001,
            "jitter was {}ms",
            snapshot.jitter_ms
        );
    }

    #[test]
    fn stage_counters_are_independent_and_recorded_in_snapshots() {
        let mut sampler = StreamMetricsSampler::new(0.0);
        sampler.record_frame(1, 10);
        sampler.record_decoded();
        sampler.record_presented();
        sampler.record_frame(2, 10);
        sampler.record_decoded();

        let snapshot = sampler.maybe_snapshot(2).expect("metrics snapshot");
        assert_eq!(snapshot.delivered_frames, 2);
        assert!(snapshot.delivered_fps > 0.0);
        assert_eq!(snapshot.decoded_frames, 2);
        assert!(snapshot.decoded_fps > 0.0);
        assert_eq!(snapshot.presented_frames, 1);
        assert!(snapshot.presented_fps > 0.0);
        assert!(snapshot.frame_age_ms >= 0.0);
    }

    #[test]
    fn queue_and_backpressure_measurements_are_bounded() {
        let mut sampler = StreamMetricsSampler::new(0.0);
        sampler.record_frame(1, 1);
        sampler.record_queue_depth(usize::MAX, usize::MAX);
        sampler.record_backpressure(std::time::Duration::from_secs(90_000));

        let snapshot = sampler.maybe_snapshot(1).expect("metrics snapshot");
        assert_eq!(snapshot.queue_depth, 65_535);
        assert_eq!(snapshot.queue_capacity, 65_535);
        assert_eq!(snapshot.backpressure_ms, MAX_BACKPRESSURE_MS);
        assert_eq!(snapshot.backpressure_events, 1);
    }

    #[test]
    fn idle_heartbeat_snapshot_carries_only_the_production_statement() {
        let snapshot = StreamMetricsSnapshot::desktop_idle_healthy_heartbeat();
        assert!(snapshot.desktop_idle_healthy);
        // The heartbeat is a statement, not a measurement: every stage
        // reading is zero so it can never be mistaken for pipeline
        // activity by a consumer.
        assert_eq!(snapshot.fps, 0.0);
        assert_eq!(snapshot.delivered_frames, 0);
        assert_eq!(snapshot.decoded_frames, 0);
        assert_eq!(snapshot.presented_frames, 0);
        assert_eq!(snapshot.queue_depth, 0);
        assert_eq!(snapshot.backpressure_events, 0);
    }

    #[test]
    fn measured_snapshots_never_claim_idle_healthy() {
        let mut sampler = StreamMetricsSampler::new(12.0);
        for index in 0..15u64 {
            sampler.record_frame(index * 16_667, 4_096);
        }
        let snapshot = sampler.maybe_snapshot(15).expect("metrics snapshot");
        assert!(
            !snapshot.desktop_idle_healthy,
            "a measured snapshot must not carry the host production statement"
        );
    }
}
