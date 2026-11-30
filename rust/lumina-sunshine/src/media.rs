//! Received media: encoded video frames, Opus audio packets and the bounded
//! queues that hand them to the caller.

use super::*;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EncodedFrame {
    pub payload: Vec<u8>,
    pub width: u32,
    pub height: u32,
    pub keyframe: bool,
    pub timestamp: u64,
    /// The wrapping Sunshine frame counter, retained separately from the
    /// legacy `timestamp` field which older callers treat as a frame number.
    pub frame_index: u32,
    /// Host-side processing latency from the Sunshine short-frame header.
    pub host_latency_tenths_ms: u16,
    /// Session-local monotonic arrival time when the complete access unit was
    /// assembled. This is not a wall clock or a remote host timestamp.
    pub local_timestamp_us: u64,
    /// Arrival-anchored frame timeline and capture estimate. The latter
    /// subtracts `host_latency_tenths_ms` and may be negative near startup.
    pub frame_timestamp_us: i64,
    pub capture_timestamp_us: i64,
    pub sync_decision: AvSyncDecision,
    pub codec: Codec,
}

/// The two audio RTP packet classes emitted by the pinned Sunshine protocol
/// fixtures. FEC is consumed by recovery before the audio delivery queue;
/// it is never handed to an Opus decoder as if it were audio.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum AudioPacketKind {
    Opus,
    Fec,
}

/// A validated, still-encoded Sunshine audio event.
///
/// `payload` is the RTP payload after any CSRC/extension header and padding.
/// For [`AudioPacketKind::Opus`] it is an Opus packet; for
/// [`AudioPacketKind::Fec`] it is parity data. This backend deliberately does
/// not claim to decrypt, decode, play, or synchronize these bytes. The RTP
/// sequence and timestamp are exposed so a platform audio stage can add those
/// responsibilities without having to re-parse the network datagram.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AudioPacket {
    pub kind: AudioPacketKind,
    pub sequence: u16,
    pub timestamp: u32,
    pub ssrc: u32,
    pub marker: bool,
    pub payload: Vec<u8>,
}

/// An audio packet annotated with the session-local timing contract. The RTP
/// timestamp is still the source of the media timeline; the local timestamp is
/// only the monotonic arrival anchor used because Sunshine does not transmit a
/// common absolute capture clock for audio and video.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TimedAudioPacket {
    pub packet: AudioPacket,
    pub local_timestamp_us: u64,
    pub media_timestamp_us: i64,
    pub presentation_timestamp_us: i64,
    pub sync_decision: AvSyncDecision,
}

/// Why an inbound audio datagram was rejected before it entered the bounded
/// queue. No malformed packet is allowed to reach a future decoder.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum AudioPacketError {
    #[error("RTP header is truncated")]
    TruncatedHeader,
    #[error("RTP version is not 2")]
    UnsupportedVersion,
    #[error("RTP CSRC/extension header is truncated")]
    TruncatedExtension,
    #[error("RTP extension length overflows the packet")]
    InvalidExtensionLength,
    #[error("RTP padding is invalid")]
    InvalidPadding,
    #[error("audio RTP datagram exceeds {MAX_DATAGRAM} bytes")]
    DatagramTooLarge,
    #[error("audio RTP payload type {0} is unsupported")]
    UnsupportedPayloadType(u8),
    #[error("audio RTP payload is empty")]
    EmptyPayload,
}

impl AudioPacket {
    /// Parse one Sunshine audio RTP datagram without decoding or decrypting it.
    ///
    /// Payload types 97 (Opus data) and 127 (audio FEC) are the values captured
    /// by the pinned Starfire protocol implementation. Standard RTP marker,
    /// CSRC, extension, and padding fields are honored so the returned payload
    /// cannot accidentally include transport metadata.
    pub fn parse(datagram: &[u8]) -> Result<Self, AudioPacketError> {
        if datagram.len() > MAX_DATAGRAM {
            return Err(AudioPacketError::DatagramTooLarge);
        }
        if datagram.len() < AUDIO_RTP_HEADER_LEN {
            return Err(AudioPacketError::TruncatedHeader);
        }
        if datagram[0] >> 6 != 2 {
            return Err(AudioPacketError::UnsupportedVersion);
        }

        let csrc_count = usize::from(datagram[0] & 0x0f);
        let csrc_bytes = csrc_count * 4;
        let mut payload_start = AUDIO_RTP_HEADER_LEN
            .checked_add(csrc_bytes)
            .ok_or(AudioPacketError::InvalidExtensionLength)?;
        if payload_start > datagram.len() {
            return Err(AudioPacketError::TruncatedExtension);
        }

        if datagram[0] & 0x10 != 0 {
            if datagram.len() - payload_start < 4 {
                return Err(AudioPacketError::TruncatedExtension);
            }
            let extension_words = usize::from(u16::from_be_bytes([
                datagram[payload_start + 2],
                datagram[payload_start + 3],
            ]));
            let extension_bytes = extension_words
                .checked_mul(4)
                .and_then(|n| n.checked_add(4))
                .ok_or(AudioPacketError::InvalidExtensionLength)?;
            payload_start = payload_start
                .checked_add(extension_bytes)
                .ok_or(AudioPacketError::InvalidExtensionLength)?;
            if payload_start > datagram.len() {
                return Err(AudioPacketError::InvalidExtensionLength);
            }
        }

        let mut payload_end = datagram.len();
        if datagram[0] & 0x20 != 0 {
            let padding = usize::from(*datagram.last().unwrap_or(&0));
            if padding == 0 || padding > payload_end - payload_start {
                return Err(AudioPacketError::InvalidPadding);
            }
            payload_end -= padding;
        }
        if payload_end <= payload_start {
            return Err(AudioPacketError::EmptyPayload);
        }

        let payload_type = datagram[1] & 0x7f;
        let kind = match payload_type {
            AUDIO_OPUS_PAYLOAD_TYPE => AudioPacketKind::Opus,
            AUDIO_FEC_PAYLOAD_TYPE => AudioPacketKind::Fec,
            other => return Err(AudioPacketError::UnsupportedPayloadType(other)),
        };

        Ok(Self {
            kind,
            sequence: u16::from_be_bytes([datagram[2], datagram[3]]),
            timestamp: u32::from_be_bytes([datagram[4], datagram[5], datagram[6], datagram[7]]),
            ssrc: u32::from_be_bytes([datagram[8], datagram[9], datagram[10], datagram[11]]),
            marker: datagram[1] & 0x80 != 0,
            payload: datagram[payload_start..payload_end].to_vec(),
        })
    }
}

/// Counters for the bounded audio ingest path. Invalid and overflowed packets
/// are observable rather than silently disappearing with the old drain loop.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct AudioStats {
    pub datagrams_received: u64,
    pub valid_packets: u64,
    pub delivered_packets: u64,
    pub dropped_packets: u64,
    pub malformed_packets: u64,
    pub opus_packets: u64,
    pub fec_packets: u64,
    pub recovered_packets: u64,
    pub reordered_packets: u64,
    pub duplicate_packets: u64,
    pub out_of_order_packets: u64,
    pub expired_packets: u64,
    pub startup_holds: u64,
    pub queue_depth: u32,
    pub max_queue_depth: u32,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct QueuedAudioPacket {
    pub(crate) timed: TimedAudioPacket,
}

#[derive(Debug, Default)]
pub(crate) struct AudioQueue {
    pub(crate) packets: VecDeque<QueuedAudioPacket>,
    pub(crate) stats: AudioStats,
    pub(crate) last_delivered_sequence: Option<u16>,
    pub(crate) startup_started_us: Option<u64>,
}

impl AudioQueue {
    pub(crate) fn record_datagram(&mut self) {
        self.stats.datagrams_received += 1;
    }

    pub(crate) fn record_malformed(&mut self) {
        self.stats.malformed_packets += 1;
    }

    pub(crate) fn push(&mut self, timed: TimedAudioPacket) {
        self.stats.valid_packets += 1;
        match timed.packet.kind {
            AudioPacketKind::Opus => self.stats.opus_packets += 1,
            AudioPacketKind::Fec => {
                self.stats.fec_packets += 1;
                return;
            }
        }

        self.evict_expired(timed.local_timestamp_us);
        self.startup_started_us
            .get_or_insert(timed.local_timestamp_us);

        if self
            .last_delivered_sequence
            .is_some_and(|last| timing::serial_delta_u16(timed.packet.sequence, last) <= 0)
        {
            self.stats.out_of_order_packets += 1;
            self.stats.dropped_packets += 1;
            return;
        }
        if self.packets.iter().any(|queued| {
            queued.timed.packet.sequence == timed.packet.sequence
                && queued.timed.packet.ssrc == timed.packet.ssrc
        }) {
            self.stats.duplicate_packets += 1;
            self.stats.dropped_packets += 1;
            return;
        }

        let insert_at = self.packets.iter().position(|queued| {
            timing::serial_delta_u16(timed.packet.sequence, queued.timed.packet.sequence) < 0
        });
        if insert_at.is_some() {
            self.stats.reordered_packets += 1;
        }
        // If the queue is full and this packet belongs before its oldest
        // member, dropping the packet is preferable to evicting a newer one.
        if self.packets.len() == MAX_AUDIO_QUEUE && insert_at == Some(0) {
            self.stats.dropped_packets += 1;
            return;
        }
        match insert_at {
            Some(index) => self.packets.insert(index, QueuedAudioPacket { timed }),
            None => self.packets.push_back(QueuedAudioPacket { timed }),
        }
        if self.packets.len() > MAX_AUDIO_QUEUE {
            self.packets.pop_front();
            self.stats.dropped_packets += 1;
        }
        self.stats.max_queue_depth = self.stats.max_queue_depth.max(self.packets.len() as u32);
        self.stats.queue_depth = self.packets.len() as u32;
    }

    pub(crate) fn pop_ready(&mut self, now_us: u64) -> Option<TimedAudioPacket> {
        self.evict_expired(now_us);
        if !self.startup_started_us.is_some_and(|started| {
            now_us >= started.saturating_add(timing::AUDIO_STARTUP_LATENCY_US)
        }) {
            if !self.packets.is_empty() {
                self.stats.startup_holds += 1;
            }
            return None;
        }
        let packet = self.packets.pop_front().map(|queued| queued.timed);
        if let Some(packet) = packet.as_ref() {
            self.last_delivered_sequence = Some(packet.packet.sequence);
            self.stats.delivered_packets += 1;
        }
        self.stats.queue_depth = self.packets.len() as u32;
        packet
    }

    pub(crate) fn evict_expired(&mut self, now_us: u64) {
        while let Some(index) = self.packets.iter().position(|queued| {
            now_us.saturating_sub(queued.timed.local_timestamp_us) > timing::MAX_AUDIO_QUEUE_AGE_US
        }) {
            self.packets.remove(index);
            self.stats.expired_packets += 1;
            self.stats.dropped_packets += 1;
        }
        self.stats.queue_depth = self.packets.len() as u32;
    }

    pub(crate) fn stats(&self) -> AudioStats {
        self.stats
    }
}

/// Bounded encoded-video delivery. If pressure or expiry can remove any frame
/// from a dependency chain, the queue is flushed, interframes are withheld
/// until a fresh keyframe arrives, and the session asks the host for one at its
/// normal rate limit.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct VideoStats {
    pub queue_depth: u32,
    pub delivered_frames: u64,
    pub dropped_frames: u64,
    pub stale_frames: u64,
    pub expired_frames: u64,
    pub max_queue_depth: u32,
    pub keyframe_requests: u64,
}

/// Cumulative receive-path counters for one Sunshine session. Reassembly
/// loss events count broken reference chains rather than every withheld P-frame.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct VideoTransportStats {
    pub datagrams_received: u64,
    pub authentication_failures: u64,
    pub reassembly_loss_events: u64,
    pub assembled_frames: u64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct QueuedVideoFrame {
    pub(crate) frame: EncodedFrame,
}

#[derive(Debug, Default)]
pub(crate) struct VideoQueue {
    pub(crate) frames: VecDeque<QueuedVideoFrame>,
    pub(crate) stats: VideoStats,
    pub(crate) last_delivered_frame: Option<u32>,
    pub(crate) awaiting_keyframe: bool,
    pub(crate) pending_keyframe_request: bool,
}

impl VideoQueue {
    pub(crate) fn push(&mut self, frame: EncodedFrame) {
        self.evict_expired(frame.local_timestamp_us);
        if self
            .last_delivered_frame
            .is_some_and(|last| timing::serial_delta_u32(frame.frame_index, last) <= 0)
        {
            self.stats.stale_frames += 1;
            self.stats.dropped_frames += 1;
            return;
        }
        if self.awaiting_keyframe && !frame.keyframe {
            self.stats.dropped_frames += 1;
            return;
        }
        if frame.keyframe {
            if self.awaiting_keyframe {
                self.frames.clear();
            }
            self.awaiting_keyframe = false;
            self.pending_keyframe_request = false;
        }

        if self.frames.len() >= timing::MAX_VIDEO_QUEUE_FRAMES {
            if frame.keyframe {
                self.stats.dropped_frames += self.frames.len() as u64;
                self.frames.clear();
            } else {
                self.stats.dropped_frames += 1;
                self.invalidate_chain();
                return;
            }
        }

        self.frames.push_back(QueuedVideoFrame { frame });
        self.stats.max_queue_depth = self.stats.max_queue_depth.max(self.frames.len() as u32);
        self.stats.queue_depth = self.frames.len() as u32;
    }

    pub(crate) fn pop(&mut self, now_us: u64) -> Option<EncodedFrame> {
        self.evict_expired(now_us);
        if self.awaiting_keyframe {
            self.frames.clear();
            self.stats.queue_depth = 0;
            return None;
        }
        let frame = self.frames.pop_front().map(|queued| queued.frame);
        if let Some(frame) = frame.as_ref() {
            self.last_delivered_frame = Some(frame.frame_index);
            self.stats.delivered_frames += 1;
        }
        self.stats.queue_depth = self.frames.len() as u32;
        frame
    }

    pub(crate) fn evict_expired(&mut self, now_us: u64) {
        let mut evicted = false;
        while let Some(index) = self.frames.iter().position(|queued| {
            now_us.saturating_sub(queued.frame.local_timestamp_us) > timing::MAX_VIDEO_QUEUE_AGE_US
        }) {
            if self.frames.remove(index).is_none() {
                break;
            }
            self.stats.expired_frames += 1;
            self.stats.dropped_frames += 1;
            evicted = true;
        }
        if evicted {
            self.invalidate_chain();
        }
        self.stats.queue_depth = self.frames.len() as u32;
    }

    /// Dropping any encoded frame can invalidate later reference pictures when
    /// dependency metadata is unavailable. Flush the whole chain and request
    /// one fresh random-access frame; repeated drops stay rate-limited until it
    /// arrives.
    pub(crate) fn invalidate_chain(&mut self) {
        self.stats.dropped_frames += self.frames.len() as u64;
        self.frames.clear();
        if !self.awaiting_keyframe {
            self.awaiting_keyframe = true;
            self.stats.keyframe_requests += 1;
            self.pending_keyframe_request = true;
        }
        self.stats.queue_depth = 0;
    }

    pub(crate) fn recovery_due(&self, reassembly_needs_keyframe: bool, elapsed: Duration) -> bool {
        if self.pending_keyframe_request {
            elapsed >= Duration::from_millis(250)
        } else {
            (self.awaiting_keyframe || reassembly_needs_keyframe)
                && elapsed >= Duration::from_millis(500)
        }
    }

    pub(crate) fn clear_keyframe_request(&mut self) {
        self.pending_keyframe_request = false;
    }

    pub(crate) fn stats(&self) -> VideoStats {
        self.stats
    }
}
