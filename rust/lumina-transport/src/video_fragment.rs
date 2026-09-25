//! SCTP-sized fragmentation for oversized WebRTC video frames.
//!
//! Both WebRTC backends reject single data-channel sends above the negotiated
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
/// Receiver-side accumulator turning chunk messages (and plain legacy
/// packets) back into whole encoded frames, in arrival order.
///
/// SCTP data-channel delivery is ordered and reliable, so chunks of one frame
/// arrive consecutively. Anything out of sequence (a stale chunk after a new
/// frame started, a corrupt header) drops the in-flight partial instead of
/// stalling the pump; the stream recovers at the next keyframe.
#[derive(Default)]
pub struct FrameReassembler {
    expected_len: usize,
    next_index: u16,
    buffer: Vec<u8>,
}

impl FrameReassembler {
    /// Feed one inbound data-channel message. Returns the complete frame when
    /// this message finishes one — plain packets pass straight through.
    pub fn push(&mut self, message: Vec<u8>) -> Option<Vec<u8>> {
        if !message.starts_with(&FRAGMENT_MAGIC) {
            // Plain frame. Arriving while a fragmented one is mid-assembly
            // means the fragments' tail can never land: drop the partial.
            self.reset();
            return Some(message);
        }
        let Some(header) = message.get(..CHUNK_HEADER_LEN) else {
            self.reset();
            return None;
        };
        let total_len = u32::from_le_bytes([header[4], header[5], header[6], header[7]]) as usize;
        let chunk_index = u16::from_le_bytes([header[8], header[9]]);
        let final_chunk = header[10] & FLAG_FINAL_CHUNK != 0;
        let payload = &message[CHUNK_HEADER_LEN..];

        if chunk_index == 0 {
            // Start of a frame (replacing any aborted partial).
            if total_len == 0 || total_len > MAX_REASSEMBLED_BYTES {
                self.reset();
                return None;
            }
            self.reset();
            self.expected_len = total_len;
            self.buffer.reserve(total_len);
        } else if self.buffer.is_empty()
            || chunk_index != self.next_index
            || self.buffer.len() + payload.len() > self.expected_len
        {
            // Continuation that does not match the in-flight frame.
            self.reset();
            return None;
        }

        self.buffer.extend_from_slice(payload);
        self.next_index = self.next_index.wrapping_add(1);
        if !final_chunk {
            return None;
        }
        if self.buffer.len() != self.expected_len {
            self.reset();
            return None;
        }
        Some(std::mem::take(&mut self.buffer))
    }

    fn reset(&mut self) {
        self.expected_len = 0;
        self.next_index = 0;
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
            .filter_map(|message| reassembler.push(message))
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
        assert!(reassembler.push(message).is_none());
        // Still healthy for a following well-formed stream.
        let frame = synthetic_keyframe(1);
        assert_eq!(reassembler.push(frame.clone()), Some(frame));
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
}
