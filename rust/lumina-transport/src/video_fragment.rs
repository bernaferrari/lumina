//! SCTP-sized fragmentation for oversized WebRTC video frames.
//!
//! The WebRTC transport rejects single data-channel sends above the negotiated
//! SCTP max message size (64 KiB). Control messages hard-error at that bound
//! (see [`crate::webrtc::MAX_SCTP_MESSAGE_SIZE`]); an encoded video frame —
//! typically a large keyframe — must still reach the viewer, so the video
//! send path fragments instead of dropping.
//!
//! # Wire format (video data channel only)
//!
//! * unfragmented frame: the encoded [`VideoPacket`] verbatim (always starts
//!   with the `LMN1` packet magic)
//! * fragment: `LMF1` || total_len `u32` LE || chunk_index `u16` LE ||
//!   flags `u8` (bit 0 = final chunk) || payload bytes
//!
//! The `LMF1` magic can never collide with a plain packet, so old senders
//! interoperate with a reassembling receiver unchanged, and frames that fit
//! one message are sent raw (zero extra copies on the common path).

use lumina_core::protocol::MAX_VIDEO_PAYLOAD_BYTES;

/// Magic opening every fragmented chunk message (`Lumina Fragment v1`).
pub const FRAGMENT_MAGIC: [u8; 4] = *b"LMF1";

/// Set on the final chunk of a frame.
pub const FLAG_FINAL_CHUNK: u8 = 0x01;

/// Largest single data-channel message this framing emits (header + payload).
/// 60 KiB leaves headroom below the 64 KiB SCTP max message size both WebRTC
/// backends enforce.
pub const MAX_CHUNK_MESSAGE: usize = 60 * 1024;

/// `LMF1` || total_len || chunk_index || flags.
const CHUNK_HEADER_LEN: usize = 4 + 4 + 2 + 1;

/// Upper bound for one reassembled frame: the 25-byte encoded `VideoPacket`
/// header plus the protocol's payload cap. Mirrors what
/// [`VideoPacket::decode`] accepts, so the reassembler never allocates more
/// than a decodable frame can occupy.
const MAX_REASSEMBLED_BYTES: usize = MAX_VIDEO_PAYLOAD_BYTES + 25;

/// True when a frame of `frame_len` bytes cannot traverse the data channel as
/// a single message and must be fragmented.
pub fn needs_fragmentation(frame_len: usize) -> bool {
    frame_len > MAX_CHUNK_MESSAGE
}

/// Split an encoded video frame into chunk messages, each at most
/// [`MAX_CHUNK_MESSAGE`] bytes including its header.
pub fn fragment_frame(frame: &[u8]) -> Vec<Vec<u8>> {
    if !needs_fragmentation(frame.len()) {
        return vec![frame.to_vec()];
    }
    let chunk_payload = MAX_CHUNK_MESSAGE - CHUNK_HEADER_LEN;
    let total_chunks = frame.len().div_ceil(chunk_payload);
    let mut messages = Vec::with_capacity(total_chunks);
    for (index, chunk) in frame.chunks(chunk_payload).enumerate() {
        let mut message = Vec::with_capacity(CHUNK_HEADER_LEN + chunk.len());
        message.extend_from_slice(&FRAGMENT_MAGIC);
        message.extend_from_slice(&(frame.len() as u32).to_le_bytes());
        message.extend_from_slice(&(index as u16).to_le_bytes());
        message.push(if index + 1 == total_chunks {
            FLAG_FINAL_CHUNK
        } else {
            0
        });
        message.extend_from_slice(chunk);
        messages.push(message);
    }
    messages
}
/// One inbound message may remain pending, complete an AU, or disclose that
/// an earlier partial was discarded. A replacing complete packet is retained.
#[derive(Debug, PartialEq, Eq)]
pub enum ReassemblyOutcome {
    Pending,
    Complete(Vec<u8>),
    Discontinuity { complete: Option<Vec<u8>> },
}

/// Receiver-side accumulator for ordered/reliable SCTP video messages.
/// Application-level omission/replacement or malformed assembly is reported;
/// ordinary incomplete assembly is pending, not evidence of network loss.
#[derive(Default)]
pub struct FrameReassembler {
    expected_len: usize,
    next_index: u16,
    first_chunk_len: usize,
    buffer: Vec<u8>,
}

impl FrameReassembler {
    /// Feed one message without hiding an abandoned earlier partial.
    pub fn push(&mut self, message: Vec<u8>) -> ReassemblyOutcome {
        if !message.starts_with(&FRAGMENT_MAGIC) {
            let discarded = self.expected_len != 0;
            self.reset();
            return if discarded {
                ReassemblyOutcome::Discontinuity {
                    complete: Some(message),
                }
            } else {
                ReassemblyOutcome::Complete(message)
            };
        }
        let Some(header) = message.get(..CHUNK_HEADER_LEN) else {
            self.reset();
            return ReassemblyOutcome::Discontinuity { complete: None };
        };
        let total_len = u32::from_le_bytes([header[4], header[5], header[6], header[7]]) as usize;
        let chunk_index = u16::from_le_bytes([header[8], header[9]]);
        let final_chunk = header[10] & FLAG_FINAL_CHUNK != 0;
        let payload = &message[CHUNK_HEADER_LEN..];
        if header[10] & !FLAG_FINAL_CHUNK != 0 || (payload.is_empty() && !final_chunk) {
            self.reset();
            return ReassemblyOutcome::Discontinuity { complete: None };
        }
        let mut discarded = false;

        if chunk_index == 0 {
            if total_len == 0 || total_len > MAX_REASSEMBLED_BYTES || payload.len() > total_len {
                self.reset();
                return ReassemblyOutcome::Discontinuity { complete: None };
            }
            // LMF1 has no AU ID. Preserve its existing byte-identical first
            // fragment restart, including after accepted continuations. This
            // byte comparison is compatibility, not authenticated identity.
            let repeated_start = self.expected_len == total_len
                && self.first_chunk_len == payload.len()
                && self.buffer.get(..payload.len()) == Some(payload);
            discarded = self.expected_len != 0 && !repeated_start;
            self.reset();
            self.expected_len = total_len;
            self.first_chunk_len = payload.len();
            self.buffer.reserve(total_len);
        } else if self.buffer.is_empty()
            || total_len != self.expected_len
            || chunk_index != self.next_index
            || self
                .buffer
                .len()
                .checked_add(payload.len())
                .is_none_or(|n| n > self.expected_len)
        {
            self.reset();
            return ReassemblyOutcome::Discontinuity { complete: None };
        }

        self.buffer.extend_from_slice(payload);
        self.next_index = self.next_index.wrapping_add(1);
        if !final_chunk {
            return if discarded {
                ReassemblyOutcome::Discontinuity { complete: None }
            } else {
                ReassemblyOutcome::Pending
            };
        }
        if self.buffer.len() != self.expected_len {
            self.reset();
            return ReassemblyOutcome::Discontinuity { complete: None };
        }
        let complete = std::mem::take(&mut self.buffer);
        self.reset();
        if discarded {
            ReassemblyOutcome::Discontinuity {
                complete: Some(complete),
            }
        } else {
            ReassemblyOutcome::Complete(complete)
        }
    }

    fn reset(&mut self) {
        self.expected_len = 0;
        self.next_index = 0;
        self.first_chunk_len = 0;
        self.buffer.clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use lumina_core::protocol::VideoPacket;
    // The SCTP bound this framing exists to fit under is 64 KiB, one step
    // above the chunk-message budget.
    const MAX_SCTP_FRAME: usize = 64 * 1024;

    fn synthetic_keyframe(len: usize) -> Vec<u8> {
        let mut payload = Vec::with_capacity(len);
        let mut state = 0x243F_6A88_u32;
        for _ in 0..len {
            state = state.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
            payload.push((state >> 24) as u8);
        }
        VideoPacket {
            timestamp_us: 1,
            width: 1_920,
            height: 1_080,
            keyframe: true,
            encrypted: false,
            payload,
        }
        .encode()
    }

    fn reassemble_all(messages: Vec<Vec<u8>>) -> Vec<Vec<u8>> {
        let mut reassembler = FrameReassembler::default();
        messages
            .into_iter()
            .filter_map(|message| match reassembler.push(message) {
                ReassemblyOutcome::Complete(frame)
                | ReassemblyOutcome::Discontinuity {
                    complete: Some(frame),
                } => Some(frame),
                ReassemblyOutcome::Pending
                | ReassemblyOutcome::Discontinuity { complete: None } => None,
            })
            .collect()
    }

    #[test]
    fn oversized_keyframe_round_trips_byte_identical() {
        let frame = synthetic_keyframe(MAX_SCTP_FRAME + 1);
        let messages = fragment_frame(&frame);
        assert!(messages.len() > 1);
        for message in &messages {
            assert!(message.len() <= MAX_CHUNK_MESSAGE);
        }
        assert_eq!(reassemble_all(messages), vec![frame]);
    }

    #[test]
    fn exact_sctp_max_frame_round_trips() {
        // 64 KiB does not fit one message; it must fragment and reassemble.
        let frame = synthetic_keyframe(64 * 1024);
        let messages = fragment_frame(&frame);
        assert!(messages.len() > 1);
        assert_eq!(reassemble_all(messages), vec![frame]);
    }

    #[test]
    fn max_chunk_message_stays_plain() {
        // A frame that fits one chunk message is sent verbatim (no header).
        let frame = synthetic_keyframe(MAX_CHUNK_MESSAGE - 25 - 1);
        let messages = fragment_frame(&frame);
        assert_eq!(messages.len(), 1);
        assert_eq!(&messages[0][..4], b"LMN1");
        assert_eq!(reassemble_all(messages), vec![frame]);
    }

    #[test]
    fn one_over_chunk_bound_fragments_into_two() {
        let frame = synthetic_keyframe(MAX_CHUNK_MESSAGE - 25 + 1);
        let messages = fragment_frame(&frame);
        assert_eq!(messages.len(), 2);
        assert_eq!(reassemble_all(messages), vec![frame]);
    }

    #[test]
    fn plain_packet_passes_through_and_resets_partial() {
        let frame = synthetic_keyframe(MAX_CHUNK_MESSAGE * 2);
        let mut messages = fragment_frame(&frame);
        // Drop the final chunk: the partial must not leak.
        messages.pop();
        let plain = synthetic_keyframe(512);
        messages.push(plain.clone());
        assert_eq!(reassemble_all(messages), vec![plain]);
    }

    #[test]
    fn stale_continuation_chunk_drops_partial() {
        let frame = synthetic_keyframe(MAX_CHUNK_MESSAGE * 3);
        let mut messages = fragment_frame(&frame);
        // A duplicated continuation chunk breaks the in-flight sequence; the
        // partial is dropped and the frame is never falsely delivered.
        let duplicate = messages[1].clone();
        messages.insert(2, duplicate);
        assert!(reassemble_all(messages).is_empty());
    }

    #[test]
    fn duplicate_first_chunk_restarts_the_frame() {
        let frame = synthetic_keyframe(MAX_CHUNK_MESSAGE * 2);
        let mut messages = fragment_frame(&frame);
        // A repeated chunk 0 restarts assembly from scratch; the frame is
        // still delivered intact once its real final chunk lands.
        let restart = messages[0].clone();
        messages.insert(1, restart);
        assert_eq!(reassemble_all(messages), vec![frame]);
    }

    #[test]
    fn hostile_total_length_is_rejected() {
        let mut message = Vec::new();
        message.extend_from_slice(&FRAGMENT_MAGIC);
        message.extend_from_slice(&u32::MAX.to_le_bytes());
        message.extend_from_slice(&0u16.to_le_bytes());
        message.push(FLAG_FINAL_CHUNK);
        message.extend_from_slice(&[0xAB; 64]);
        let mut reassembler = FrameReassembler::default();
        assert_eq!(
            reassembler.push(message),
            ReassemblyOutcome::Discontinuity { complete: None }
        );
        // Still healthy for a following well-formed stream.
        let frame = synthetic_keyframe(1);
        assert_eq!(
            reassembler.push(frame.clone()),
            ReassemblyOutcome::Complete(frame)
        );
    }

    #[test]
    fn every_chunk_respects_message_bound() {
        for len in [
            MAX_CHUNK_MESSAGE + 1,
            MAX_CHUNK_MESSAGE * 2,
            MAX_VIDEO_PAYLOAD_BYTES - 1,
        ] {
            let frame = synthetic_keyframe(len);
            for message in fragment_frame(&frame) {
                assert!(message.len() <= MAX_CHUNK_MESSAGE, "len {len}");
            }
        }
    }

    #[test]
    fn plain_replacement_reports_discontinuity_without_losing_its_packet() {
        let old = synthetic_keyframe(MAX_CHUNK_MESSAGE * 3);
        let chunks = fragment_frame(&old);
        let mut reassembler = FrameReassembler::default();
        assert_eq!(
            reassembler.push(chunks[0].clone()),
            ReassemblyOutcome::Pending
        );
        let replacement = synthetic_keyframe(512);
        assert_eq!(
            reassembler.push(replacement.clone()),
            ReassemblyOutcome::Discontinuity {
                complete: Some(replacement)
            }
        );
    }

    #[test]
    fn different_first_reports_discontinuity_and_preserves_new_assembly() {
        let old = synthetic_keyframe(MAX_CHUNK_MESSAGE * 3);
        let mut new = old.clone();
        new[25] ^= 1;
        let old_chunks = fragment_frame(&old);
        let new_chunks = fragment_frame(&new);
        let mut reassembler = FrameReassembler::default();
        assert_eq!(
            reassembler.push(old_chunks[0].clone()),
            ReassemblyOutcome::Pending
        );
        assert_eq!(
            reassembler.push(new_chunks[0].clone()),
            ReassemblyOutcome::Discontinuity { complete: None }
        );
        for chunk in &new_chunks[1..new_chunks.len() - 1] {
            assert_eq!(reassembler.push(chunk.clone()), ReassemblyOutcome::Pending);
        }
        assert_eq!(
            reassembler.push(new_chunks.last().unwrap().clone()),
            ReassemblyOutcome::Complete(new)
        );
    }

    #[test]
    fn identical_first_after_continuation_restarts_without_discontinuity() {
        let frame = synthetic_keyframe(MAX_CHUNK_MESSAGE * 3);
        let chunks = fragment_frame(&frame);
        let mut reassembler = FrameReassembler::default();
        assert_eq!(
            reassembler.push(chunks[0].clone()),
            ReassemblyOutcome::Pending
        );
        assert_eq!(
            reassembler.push(chunks[1].clone()),
            ReassemblyOutcome::Pending
        );
        assert_eq!(
            reassembler.push(chunks[0].clone()),
            ReassemblyOutcome::Pending
        );
        for chunk in &chunks[1..chunks.len() - 1] {
            assert_eq!(reassembler.push(chunk.clone()), ReassemblyOutcome::Pending);
        }
        assert_eq!(
            reassembler.push(chunks.last().unwrap().clone()),
            ReassemblyOutcome::Complete(frame)
        );
    }

    #[test]
    fn missing_middle_reports_discontinuity_and_cannot_publish_old_partial() {
        let old = synthetic_keyframe(MAX_CHUNK_MESSAGE * 3);
        let chunks = fragment_frame(&old);
        let mut reassembler = FrameReassembler::default();
        assert_eq!(
            reassembler.push(chunks[0].clone()),
            ReassemblyOutcome::Pending
        );
        assert_eq!(
            reassembler.push(chunks[2].clone()),
            ReassemblyOutcome::Discontinuity { complete: None }
        );
        let fresh = synthetic_keyframe(512);
        assert_eq!(
            reassembler.push(fresh.clone()),
            ReassemblyOutcome::Complete(fresh)
        );
    }

    #[test]
    fn matching_total_two_fragments_publish_exact_frame() {
        let frame = synthetic_keyframe(MAX_CHUNK_MESSAGE - 25 + 1);
        let chunks = fragment_frame(&frame);
        assert_eq!(chunks.len(), 2);
        let mut reassembler = FrameReassembler::default();
        assert_eq!(
            reassembler.push(chunks[0].clone()),
            ReassemblyOutcome::Pending
        );
        assert_eq!(
            reassembler.push(chunks[1].clone()),
            ReassemblyOutcome::Complete(frame)
        );
    }

    #[test]
    fn mismatching_total_continuation_reports_discontinuity_and_resets() {
        let frame = synthetic_keyframe(MAX_CHUNK_MESSAGE - 25 + 1);
        let chunks = fragment_frame(&frame);
        assert_eq!(chunks.len(), 2);
        for declared_total in [0, frame.len() as u32 + 1, u32::MAX] {
            let mut reassembler = FrameReassembler::default();
            assert_eq!(
                reassembler.push(chunks[0].clone()),
                ReassemblyOutcome::Pending
            );
            let mut continuation = chunks[1].clone();
            continuation[4..8].copy_from_slice(&declared_total.to_le_bytes());
            assert_eq!(
                reassembler.push(continuation),
                ReassemblyOutcome::Discontinuity { complete: None },
                "matching index/final/payload cannot override a conflicting declared total"
            );
            let fresh = synthetic_keyframe(512);
            assert_eq!(
                reassembler.push(fresh.clone()),
                ReassemblyOutcome::Complete(fresh)
            );
        }
    }

    #[test]
    fn reserved_fragment_flags_reset_as_discontinuity() {
        let mut message = Vec::new();
        message.extend_from_slice(&FRAGMENT_MAGIC);
        message.extend_from_slice(&10u32.to_le_bytes());
        message.extend_from_slice(&0u16.to_le_bytes());
        message.push(FLAG_FINAL_CHUNK | 0x80);
        message.extend_from_slice(b"0123456789");
        let mut reassembler = FrameReassembler::default();
        assert_eq!(
            reassembler.push(message),
            ReassemblyOutcome::Discontinuity { complete: None }
        );
    }

    #[test]
    fn empty_non_final_fragment_is_rejected() {
        let mut message = Vec::new();
        message.extend_from_slice(&FRAGMENT_MAGIC);
        message.extend_from_slice(&10u32.to_le_bytes());
        message.extend_from_slice(&0u16.to_le_bytes());
        message.push(0);
        let mut reassembler = FrameReassembler::default();
        assert_eq!(
            reassembler.push(message),
            ReassemblyOutcome::Discontinuity { complete: None }
        );
    }
}
