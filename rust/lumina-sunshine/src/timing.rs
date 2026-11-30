//! Session-local media timing for Sunshine audio/video.
//!
//! Sunshine gives the viewer two useful, but different, clocks: a wrapping
//! video frame counter (plus host-side frame-processing latency) and a millisecond
//! RTP audio timestamp.  It does not put one absolute capture timestamp on
//! both streams.  This module therefore deliberately exposes an
//! arrival-anchored contract instead of claiming a remote host clock:
//!
//! * every session owns one monotonic local clock starting at session setup;
//! * video frame indices are unwrapped relative to the first assembled frame;
//! * audio RTP timestamps are unwrapped relative to the first accepted packet;
//! * the video capture estimate subtracts the wire-reported host processing
//!   latency;
//! * cross-stream decisions are advisory and report their local-arrival-only
//!   confidence explicitly.

use std::time::Instant;

pub const AUDIO_CLOCK_RATE_HZ: u32 = 1_000;
pub const AUDIO_FRAME_DURATION_US: u64 = 5_000;
pub const AUDIO_STARTUP_LATENCY_US: u64 = 20_000;
pub const MAX_AUDIO_QUEUE_AGE_US: u64 = AUDIO_FRAME_DURATION_US * 32;
pub const MAX_VIDEO_QUEUE_AGE_US: u64 = 100_000;
pub const MAX_VIDEO_QUEUE_FRAMES: usize = 3;
pub const MAX_AV_SKEW_US: i64 = 50_000;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SyncAction {
    /// The other stream has not supplied a usable anchor yet.
    AwaitOtherStream,
    /// Video is ahead of the audio media timeline; keep it queued briefly.
    HoldVideo,
    /// Video is behind the audio media timeline by more than the tolerance.
    DropVideo,
    /// The two arrival-anchored media timelines are close enough to present.
    Present,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SyncConfidence {
    /// No common absolute host capture clock exists in the supported wire
    /// metadata. Decisions use local arrival anchors and video host latency.
    LocalArrivalOnly,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct AvSyncDecision {
    pub action: SyncAction,
    /// Video capture estimate minus audio capture estimate, in microseconds.
    pub skew_us: i64,
    pub confidence: SyncConfidence,
}

impl AvSyncDecision {
    pub(crate) fn await_other_stream() -> Self {
        Self {
            action: SyncAction::AwaitOtherStream,
            skew_us: 0,
            confidence: SyncConfidence::LocalArrivalOnly,
        }
    }

    fn for_skew(skew_us: i64) -> Self {
        let action = if skew_us > MAX_AV_SKEW_US {
            SyncAction::HoldVideo
        } else if skew_us < -MAX_AV_SKEW_US {
            SyncAction::DropVideo
        } else {
            SyncAction::Present
        };
        Self {
            action,
            skew_us,
            confidence: SyncConfidence::LocalArrivalOnly,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct VideoTiming {
    pub local_timestamp_us: u64,
    pub frame_timestamp_us: i64,
    pub capture_timestamp_us: i64,
    pub host_latency_us: u64,
    pub decision: AvSyncDecision,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct AudioTiming {
    pub local_timestamp_us: u64,
    pub media_timestamp_us: i64,
    pub presentation_timestamp_us: i64,
    pub decision: AvSyncDecision,
}

#[derive(Debug, Clone, Copy)]
struct MediaAnchor {
    start_us: u64,
    latest: u32,
    ticks: i64,
}

impl MediaAnchor {
    fn observe(slot: &mut Option<Self>, raw: u32, now: u64) -> (u64, i64, bool) {
        let first = slot.is_none();
        let anchor = slot.get_or_insert(Self {
            start_us: now,
            latest: raw,
            ticks: 0,
        });
        let delta = serial_delta_u32(raw, anchor.latest);
        let ticks = anchor.ticks.saturating_add(i64::from(delta));
        if delta > 0 {
            anchor.latest = raw;
            anchor.ticks = ticks;
        }
        (anchor.start_us, ticks, first || delta > 0)
    }
}

#[derive(Debug)]
pub(crate) struct SessionMediaClock {
    origin: Instant,
    video_anchor: Option<MediaAnchor>,
    audio_anchor: Option<MediaAnchor>,
    fps: u32,
    latest_video_capture_us: Option<i64>,
    latest_audio_capture_us: Option<i64>,
}

impl SessionMediaClock {
    pub(crate) fn new(fps: u32) -> Self {
        Self {
            origin: Instant::now(),
            video_anchor: None,
            audio_anchor: None,
            fps: fps.max(1),
            latest_video_capture_us: None,
            latest_audio_capture_us: None,
        }
    }

    pub(crate) fn now_us(&self) -> u64 {
        self.origin.elapsed().as_micros().min(u128::from(u64::MAX)) as u64
    }

    pub(crate) fn observe_video(
        &mut self,
        frame_index: u32,
        host_latency_tenths_ms: u16,
        local_timestamp_us: u64,
    ) -> Option<VideoTiming> {
        let (start_us, ticks, is_new) =
            MediaAnchor::observe(&mut self.video_anchor, frame_index, local_timestamp_us);
        if !is_new {
            return None;
        }
        let frame_timestamp_us =
            i64::try_from(i128::from(ticks) * 1_000_000 / i128::from(self.fps)).unwrap_or(i64::MAX);
        let host_latency_us = u64::from(host_latency_tenths_ms).saturating_mul(100);
        let capture_timestamp_us = i64::try_from(start_us)
            .unwrap_or(i64::MAX)
            .saturating_add(frame_timestamp_us)
            .saturating_sub(i64::try_from(host_latency_us).unwrap_or(i64::MAX));
        self.latest_video_capture_us = Some(capture_timestamp_us);
        let decision = self.decision(local_timestamp_us, capture_timestamp_us);
        Some(VideoTiming {
            local_timestamp_us,
            frame_timestamp_us,
            capture_timestamp_us,
            host_latency_us,
            decision,
        })
    }

    pub(crate) fn observe_audio(
        &mut self,
        rtp_timestamp: u32,
        local_timestamp_us: u64,
    ) -> AudioTiming {
        let (start_us, ticks, is_newest) =
            MediaAnchor::observe(&mut self.audio_anchor, rtp_timestamp, local_timestamp_us);
        let media_timestamp_us = ticks.saturating_mul(1_000_000 / i64::from(AUDIO_CLOCK_RATE_HZ));
        let capture_timestamp_us = i64::try_from(start_us)
            .unwrap_or(i64::MAX)
            .saturating_add(media_timestamp_us);
        if is_newest {
            self.latest_audio_capture_us = Some(capture_timestamp_us);
        }
        let presentation_timestamp_us =
            capture_timestamp_us.saturating_add(AUDIO_STARTUP_LATENCY_US as i64);
        AudioTiming {
            local_timestamp_us,
            media_timestamp_us,
            presentation_timestamp_us,
            decision: self.decision_for_audio(capture_timestamp_us),
        }
    }

    fn decision(&self, now_us: u64, sample_capture_us: i64) -> AvSyncDecision {
        let Some(audio_anchor) = self.audio_anchor else {
            return AvSyncDecision::await_other_stream();
        };
        if now_us
            < audio_anchor
                .start_us
                .saturating_add(AUDIO_STARTUP_LATENCY_US)
        {
            return AvSyncDecision::await_other_stream();
        }
        let Some(other) = self.latest_audio_capture_us else {
            return AvSyncDecision::await_other_stream();
        };
        AvSyncDecision::for_skew(sample_capture_us.saturating_sub(other))
    }

    pub(crate) fn decision_for_audio(&self, sample_capture_us: i64) -> AvSyncDecision {
        let Some(video) = self.latest_video_capture_us else {
            return AvSyncDecision::await_other_stream();
        };
        AvSyncDecision::for_skew(video.saturating_sub(sample_capture_us))
    }

    #[cfg(test)]
    pub(crate) fn startup_ready(&self, now_us: u64) -> bool {
        self.audio_anchor.is_some_and(|anchor| {
            now_us >= anchor.start_us.saturating_add(AUDIO_STARTUP_LATENCY_US)
        })
    }
}

/// RFC 1982-style serial arithmetic for a 16-bit RTP sequence number.
pub(crate) fn serial_delta_u16(newer: u16, older: u16) -> i32 {
    i32::from(newer.wrapping_sub(older) as i16)
}

/// RFC 1982-style serial arithmetic for 32-bit video/RTP timestamps.
pub(crate) fn serial_delta_u32(newer: u32, older: u32) -> i32 {
    newer.wrapping_sub(older) as i32
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn serial_order_handles_rtp_sequence_wrap() {
        assert!(serial_delta_u16(0, u16::MAX) > 0);
        assert!(serial_delta_u16(u16::MAX, 0) < 0);
        assert_eq!(serial_delta_u16(10, 10), 0);
    }

    #[test]
    fn serial_order_handles_rtp_timestamp_wrap() {
        assert_eq!(serial_delta_u32(480, u32::MAX - 479), 960);
        assert!(serial_delta_u32(u32::MAX - 100, 100) < 0);
    }

    #[test]
    fn sync_decision_is_typed_and_bounded() {
        assert_eq!(
            AvSyncDecision::for_skew(MAX_AV_SKEW_US).action,
            SyncAction::Present
        );
        assert_eq!(
            AvSyncDecision::for_skew(MAX_AV_SKEW_US + 1).action,
            SyncAction::HoldVideo
        );
        assert_eq!(
            AvSyncDecision::for_skew(-(MAX_AV_SKEW_US + 1)).action,
            SyncAction::DropVideo
        );
    }

    #[test]
    fn first_audio_sample_waits_for_startup_latency() {
        let mut clock = SessionMediaClock::new(60);
        let sample = clock.observe_audio(0xffff_ff00, 0);
        assert_eq!(
            sample.presentation_timestamp_us,
            AUDIO_STARTUP_LATENCY_US as i64
        );
        assert!(!clock.startup_ready(AUDIO_STARTUP_LATENCY_US - 1));
        assert!(clock.startup_ready(AUDIO_STARTUP_LATENCY_US));
    }

    #[test]
    fn audio_clock_unwraps_timestamp_across_boundary() {
        let mut clock = SessionMediaClock::new(60);
        let first = clock.observe_audio(u32::MAX - 9, 0);
        let second = clock.observe_audio(10, 20_000);
        assert_eq!(first.media_timestamp_us, 0);
        assert_eq!(second.media_timestamp_us, 20_000);
    }

    #[test]
    fn late_audio_timestamp_does_not_move_the_latest_sync_anchor_backwards() {
        let mut clock = SessionMediaClock::new(60);
        clock.observe_audio(1_000, 0);
        clock.observe_audio(900, 1_000);
        assert_eq!(clock.latest_audio_capture_us, Some(0));
        assert_eq!(clock.audio_anchor.unwrap().latest, 1_000);
    }

    #[test]
    fn video_host_latency_is_retained_in_capture_estimate() {
        let mut clock = SessionMediaClock::new(60);
        let frame = clock.observe_video(9, 25, 50_000).unwrap();
        assert_eq!(frame.host_latency_us, 2_500);
        assert_eq!(frame.capture_timestamp_us, 47_500);
    }

    #[test]
    fn late_video_frame_does_not_move_the_latest_sync_anchor_backwards() {
        let mut clock = SessionMediaClock::new(60);
        clock.observe_video(1_000, 0, 0).unwrap();
        assert!(clock.observe_video(900, 0, 1_000).is_none());
        assert_eq!(clock.video_anchor.unwrap().latest, 1_000);
        assert_eq!(clock.latest_video_capture_us, Some(0));
    }

    #[test]
    fn alignment_decisions_hold_video_when_ahead_and_drop_when_behind() {
        let mut video_ahead = SessionMediaClock::new(60);
        video_ahead.observe_audio(0, 0);
        let frame = video_ahead.observe_video(6, 0, 100_000).unwrap();
        assert_eq!(frame.decision.action, SyncAction::HoldVideo);

        let mut video_behind = SessionMediaClock::new(60);
        video_behind.observe_video(0, 0, 0);
        let audio = video_behind.observe_audio(4_800, 100_000);
        assert_eq!(
            video_behind
                .decision_for_audio(
                    audio.presentation_timestamp_us - AUDIO_STARTUP_LATENCY_US as i64
                )
                .action,
            SyncAction::DropVideo
        );
    }

    #[test]
    fn rolling_video_and_audio_clocks_reach_one_hour_exactly() {
        let mut clock = SessionMediaClock::new(60);
        clock.observe_audio(0, 0);
        clock.observe_video(0, 0, 0).unwrap();
        let audio = clock.observe_audio(3_600_000, 3_600_000_000);
        let video = clock.observe_video(216_000, 0, 3_600_020_000).unwrap();
        assert_eq!(video.frame_timestamp_us, 3_600_000_000);
        assert_eq!(audio.media_timestamp_us, 3_600_000_000);
        assert_eq!(video.capture_timestamp_us, 3_600_000_000);
        assert_eq!(video.decision.action, SyncAction::Present);
        assert_eq!(
            clock.decision_for_audio(3_600_000_000).action,
            SyncAction::Present
        );
    }

    #[test]
    fn rolling_serials_progress_through_quarter_wrap_points() {
        let mut clock = SessionMediaClock::new(60);
        let serials = [0, 0x4000_0000, 0x8000_0000, 0xc000_0000, 0];
        let mut video_ticks = Vec::new();
        let mut audio_ticks = Vec::new();
        for raw in serials {
            video_ticks.push(clock.observe_video(raw, 0, 0).unwrap().frame_timestamp_us);
            audio_ticks.push(clock.observe_audio(raw, 0).media_timestamp_us);
        }
        assert_eq!(
            video_ticks,
            serials
                .iter()
                .enumerate()
                .map(|(index, _)| (index as i64) * 0x4000_0000i64 * 1_000_000 / 60)
                .collect::<Vec<_>>()
        );
        assert_eq!(
            audio_ticks,
            serials
                .iter()
                .enumerate()
                .map(|(index, _)| (index as i64) * 0x4000_0000i64 * 1_000)
                .collect::<Vec<_>>()
        );
    }

    #[test]
    fn late_and_duplicate_serials_do_not_rewind_or_consume_progress() {
        let mut clock = SessionMediaClock::new(60);
        clock.observe_video(u32::MAX - 1, 0, 0).unwrap();
        assert!(clock.observe_video(u32::MAX - 1, 0, 1).is_none());
        assert!(clock.observe_video(u32::MAX - 2, 0, 2).is_none());
        assert_eq!(
            clock.observe_video(0, 0, 3).unwrap().frame_timestamp_us,
            33_333
        );

        clock.observe_audio(u32::MAX - 1, 0);
        let duplicate = clock.observe_audio(u32::MAX - 1, 1);
        let late = clock.observe_audio(u32::MAX - 2, 2);
        let next = clock.observe_audio(0, 3);
        assert_eq!(duplicate.media_timestamp_us, 0);
        assert_eq!(late.media_timestamp_us, -1_000);
        assert_eq!(next.media_timestamp_us, 2_000);
        assert_eq!(clock.latest_audio_capture_us, Some(2_000));
    }
}
