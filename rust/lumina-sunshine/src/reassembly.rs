//! Bounded Sunshine video assembly. Wire layout is documented by Sunshine's
//! stream.cpp; FEC mathematics comes from the pinned Apache-2.0 Starfire core.
use starfire_core::video::{AccessUnit, Codec, fec, rtp};

const MAX_PACKET: usize = 2048;
const MAX_FRAME: usize = 8 * 1024 * 1024;

struct Block {
    data_count: usize,
    parity_count: usize,
    shards: Vec<Option<Vec<u8>>>,
    received: usize,
}

impl Block {
    fn new(data_count: usize, parity_count: usize) -> Self {
        Self {
            data_count,
            parity_count,
            shards: vec![None; data_count + parity_count],
            received: 0,
        }
    }

    fn complete(&mut self) -> bool {
        if self.received < self.data_count {
            return false;
        }
        if self.shards[..self.data_count].iter().all(Option::is_some) {
            return true;
        }
        // GF(256) cannot represent more than 255 distinct shards. Sunshine
        // sends huge no-FEC blocks separately; never pass those to the solver.
        if self.shards.len() > 255 || self.parity_count == 0 {
            return false;
        }
        let size = self
            .shards
            .iter()
            .flatten()
            .map(Vec::len)
            .max()
            .unwrap_or(0);
        // A short final data packet is implicitly padded to the negotiated size.
        for shard in self.shards.iter_mut().flatten() {
            shard.resize(size, 0);
        }
        fec::recover(self.data_count, self.parity_count, &mut self.shards)
    }
}

pub struct Reassembler {
    codec: Codec,
    frame_index: Option<u32>,
    block_count: usize,
    blocks: [Option<Block>; 4],
    emitted: bool,
    need_keyframe: bool,
    loss: bool,
    loss_latched: bool,
    loss_events: u64,
}

impl Reassembler {
    pub fn new(codec: Codec) -> Self {
        Self {
            codec,
            frame_index: None,
            block_count: 0,
            blocks: std::array::from_fn(|_| None),
            emitted: false,
            need_keyframe: true,
            loss: false,
            loss_latched: false,
            loss_events: 0,
        }
    }

    pub fn take_loss(&mut self) -> bool {
        std::mem::take(&mut self.loss)
    }

    /// Counts broken reference chains, not every dependent frame withheld
    /// while waiting for a keyframe.
    pub fn loss_events(&self) -> u64 {
        self.loss_events
    }

    pub fn needs_keyframe(&self) -> bool {
        self.need_keyframe
    }

    fn mark_loss(&mut self) {
        self.need_keyframe = true;
        if !self.loss_latched {
            self.loss = true;
            self.loss_latched = true;
            self.loss_events = self.loss_events.saturating_add(1);
        }
    }

    pub fn push(&mut self, packet: &[u8]) -> Option<AccessUnit> {
        if packet.len() <= rtp::PAYLOAD_OFFSET
            || packet.len() > MAX_PACKET
            || packet.first().copied()? >> 6 != 2
        {
            return None;
        }
        let header = rtp::parse_header(packet)?;
        if header.flags & rtp::FLAG_PIC_DATA == 0 {
            return None;
        }
        let multi = packet[27];
        let block_index = ((multi >> 4) & 3) as usize;
        let block_count = ((multi >> 6) & 3) as usize + 1;
        let data_count = header.data_shards as usize;
        let parity_count = (data_count * header.fec_percentage as usize).div_ceil(100);
        if data_count == 0
            || block_index >= block_count
            || (parity_count != 0 && data_count + parity_count > 255)
        {
            return None;
        }
        let max_frame_bytes = block_count
            .checked_mul(data_count)
            .and_then(|blocks| blocks.checked_mul(MAX_PACKET - rtp::PAYLOAD_OFFSET))?;
        if max_frame_bytes > MAX_FRAME {
            return None;
        }
        if let Some(previous) = self.frame_index {
            let delta = header.frame_index.wrapping_sub(previous) as i32;
            if delta < 0 {
                return None;
            } // late packets must not rewind assembly
            if delta > 0 && (!self.emitted || delta > 1) {
                self.mark_loss();
            }
        }
        if self.frame_index != Some(header.frame_index) {
            self.frame_index = Some(header.frame_index);
            self.block_count = block_count;
            self.blocks = std::array::from_fn(|_| None);
            self.emitted = false;
        }
        if self.emitted || self.block_count != block_count {
            return None;
        }
        let block =
            self.blocks[block_index].get_or_insert_with(|| Block::new(data_count, parity_count));
        if block.data_count != data_count || block.parity_count != parity_count {
            return None;
        }
        let slot = block.shards.get_mut(header.shard_index as usize)?;
        if slot.is_none() {
            *slot = Some(packet[rtp::PAYLOAD_OFFSET..].to_vec());
            block.received += 1;
        }
        if !block.complete() {
            return None;
        }
        for block in &mut self.blocks[..self.block_count] {
            if !block.as_mut()?.complete() {
                return None;
            }
        }
        let first = self.blocks[0].as_ref()?.shards[0].as_ref()?;
        if first.len() < rtp::SHORT_FRAME_HEADER_LEN {
            return None;
        }
        let is_keyframe = first[3] == 2;
        let host_latency_tenths_ms = u16::from_le_bytes([first[1], first[2]]);
        let last_payload_len = u16::from_le_bytes([first[4], first[5]]) as usize;
        let mut data = Vec::new();
        for (index, block) in self.blocks[..self.block_count].iter().enumerate() {
            let block = block.as_ref()?;
            for (shard_index, shard) in block.shards[..block.data_count].iter().enumerate() {
                let shard = shard.as_ref()?;
                let is_last = index + 1 == self.block_count && shard_index + 1 == block.data_count;
                let bytes = if is_last {
                    let Some(bytes) = shard.get(..last_payload_len) else {
                        self.mark_loss();
                        self.emitted = true;
                        return None;
                    };
                    bytes
                } else {
                    shard.as_slice()
                };
                let Some(new_len) = data.len().checked_add(bytes.len()) else {
                    self.mark_loss();
                    return None;
                };
                if new_len > MAX_FRAME {
                    self.mark_loss();
                    return None;
                }
                data.extend_from_slice(bytes);
            }
        }
        if data.len() <= rtp::SHORT_FRAME_HEADER_LEN {
            self.mark_loss();
            return None;
        }
        if !matches!(first[3], 1 | 2 | 4 | 5) {
            self.mark_loss();
            return None;
        }
        if self.need_keyframe && !is_keyframe {
            self.mark_loss();
            return None;
        }
        data.drain(..rtp::SHORT_FRAME_HEADER_LEN);
        self.need_keyframe = false;
        self.loss_latched = false;
        self.emitted = true;
        Some(AccessUnit {
            codec: self.codec,
            frame_index: header.frame_index,
            is_keyframe,
            host_latency_tenths_ms,
            data,
            // Lumina records ingress timing and recovery counters separately.
            meta: Default::default(),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn packet(frame: u32, block: u8, blocks: u8, payload: &[u8]) -> Vec<u8> {
        let mut out = vec![0u8; 32];
        out[0] = 0x90;
        out[20..24].copy_from_slice(&frame.to_le_bytes());
        out[24] = 7;
        out[27] = (block << 4) | ((blocks - 1) << 6);
        out[28..32].copy_from_slice(&(1u32 << 22).to_le_bytes());
        out.extend_from_slice(payload);
        out
    }

    #[test]
    fn assembles_multiple_blocks_out_of_order_and_ignores_late_frames() {
        let mut r = Reassembler::new(Codec::Av1);
        assert!(r.push(&packet(5, 1, 2, &[3, 4])).is_none());
        let frame = r
            .push(&packet(5, 0, 2, &[0, 0, 0, 2, 2, 0, 0, 0, 1, 2]))
            .unwrap();
        assert_eq!(frame.data, [1, 2, 3, 4]);
        assert!(
            r.push(&packet(4, 0, 1, &[0, 0, 0, 2, 9, 0, 0, 0, 8]))
                .is_none()
        );
        assert!(!r.take_loss());
        assert!(
            r.push(&packet(6, 0, 1, &[0, 0, 0, 1, 9, 0, 0, 0, 8]))
                .is_some()
        );
    }

    #[test]
    fn suppresses_interframes_after_loss_until_new_keyframe() {
        let mut r = Reassembler::new(Codec::Hevc);
        assert!(
            r.push(&packet(1, 0, 1, &[0, 0, 0, 2, 9, 0, 0, 0, 8]))
                .is_some()
        );
        assert!(
            r.push(&packet(3, 0, 1, &[0, 0, 0, 1, 9, 0, 0, 0, 8]))
                .is_none()
        );
        assert!(r.take_loss());
        assert!(
            r.push(&packet(4, 0, 1, &[0, 0, 0, 2, 9, 0, 0, 0, 8]))
                .is_some()
        );
    }

    #[test]
    fn one_broken_reference_chain_reports_one_loss_until_keyframe() {
        let mut r = Reassembler::new(Codec::H264);
        assert!(
            r.push(&packet(1, 0, 1, &[0, 0, 0, 2, 9, 0, 0, 0, 8]))
                .is_some()
        );
        // Frame 2 was lost. Frames 3 and 4 depend on it and must be withheld,
        // but they are not additional network loss events.
        assert!(
            r.push(&packet(3, 0, 1, &[0, 0, 0, 1, 9, 0, 0, 0, 8]))
                .is_none()
        );
        assert!(r.take_loss());
        assert!(
            r.push(&packet(4, 0, 1, &[0, 0, 0, 1, 9, 0, 0, 0, 8]))
                .is_none()
        );
        assert!(!r.take_loss());
        assert!(
            r.push(&packet(5, 0, 1, &[0, 0, 0, 1, 9, 0, 0, 0, 8]))
                .is_none()
        );
        assert!(!r.take_loss());
        assert!(
            r.push(&packet(6, 0, 1, &[0, 0, 0, 2, 9, 0, 0, 0, 8]))
                .is_some()
        );
        assert!(
            r.push(&packet(8, 0, 1, &[0, 0, 0, 1, 9, 0, 0, 0, 8]))
                .is_none()
        );
        assert!(r.take_loss());
        assert_eq!(r.loss_events(), 2);
        assert!(r.needs_keyframe());
    }

    #[test]
    fn malformed_datagrams_do_not_panic_or_allocate_unbounded_shards() {
        let mut r = Reassembler::new(Codec::Av1);
        for size in 0..40 {
            assert!(r.push(&vec![255; size]).is_none());
        }
        let mut hostile = packet(1, 0, 1, &[0; 8]);
        hostile[28..32].copy_from_slice(&((1023u32 << 22) | (255 << 4)).to_le_bytes());
        assert!(r.push(&hostile).is_none());
    }

    #[test]
    fn deterministic_malformed_datagram_sweep_never_panics() {
        let mut state = 0x243f_6a88u32;
        for length in 0..=MAX_PACKET + 32 {
            let mut bytes = Vec::with_capacity(length);
            for _ in 0..length {
                state ^= state << 13;
                state ^= state >> 17;
                state ^= state << 5;
                bytes.push(state as u8);
            }
            let mut reassembler = Reassembler::new(Codec::Hevc);
            let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                let _ = reassembler.push(&bytes);
            }));
            assert!(result.is_ok(), "random video datagram panicked at {length}");
        }
    }

    #[test]
    fn malformed_frame_metadata_is_rejected_and_cannot_poison_the_next_frame() {
        let mut r = Reassembler::new(Codec::Hevc);
        let mut malformed = packet(1, 0, 1, &[0, 0, 0, 2, 9, 0, 0, 0, 8]);
        malformed[32 + 4..32 + 6].copy_from_slice(&u16::MAX.to_le_bytes());
        assert!(r.push(&malformed).is_none());
        assert!(r.take_loss());

        assert!(
            r.push(&packet(2, 0, 1, &[0, 0, 0, 2, 9, 0, 0, 0, 8]))
                .is_some()
        );
    }

    #[test]
    fn non_picture_rtp_packets_are_ignored_before_state_allocation() {
        let mut r = Reassembler::new(Codec::Av1);
        let mut packet = packet(1, 0, 1, &[0, 0, 0, 2, 9, 0, 0, 0, 8]);
        packet[24] &= !rtp::FLAG_PIC_DATA;
        assert!(r.push(&packet).is_none());
        assert!(!r.take_loss());
    }

    #[test]
    fn captured_sunshine_frame_matches_upstream_with_and_without_packet_loss() {
        // First frame from Starfire's Apache-2.0 Sunshine capture fixture at
        // a3d4e9157a026fe3a8ee3df4c8fad9105ab92478. See NOTICE-STARFIRE.
        let mut bytes = include_bytes!("../tests/fixtures/first-hevc-frame.bin").as_slice();
        let mut reference = starfire_core::video::reassembly::Depacketizer::new(Codec::Hevc);
        let mut ours = Reassembler::new(Codec::Hevc);
        let mut lossy = Reassembler::new(Codec::Hevc);
        let (mut expected, mut actual, mut recovered) = (None, None, None);
        while bytes.len() >= 2 {
            let n = u16::from_le_bytes([bytes[0], bytes[1]]) as usize;
            let packet = &bytes[2..2 + n];
            bytes = &bytes[2 + n..];
            if let Some(frame) = reference.push(packet) {
                expected = Some(frame);
            }
            if let Some(frame) = ours.push(packet) {
                actual = Some(frame);
            }
            let h = rtp::parse_header(packet).unwrap();
            if h.shard_index != 0
                && h.shard_index != 20
                && let Some(frame) = lossy.push(packet)
            {
                recovered = Some(frame);
            }
        }
        let expected_frame = expected.as_mut().unwrap();
        assert!(!expected_frame.data.is_empty());
        // Upstream now includes observation timestamps and FEC counters. Our
        // transport records these separately; compare the complete wire frame
        // without comparing non-deterministic local observation metadata.
        expected_frame.meta = Default::default();
        assert_eq!(actual, expected);
        assert_eq!(recovered, expected);
    }

    #[test]
    fn loss_beyond_captured_parity_budget_does_not_emit_partial_frame() {
        let mut bytes = include_bytes!("../tests/fixtures/first-hevc-frame.bin").as_slice();
        let mut reassembler = Reassembler::new(Codec::Hevc);
        let mut emitted = None;
        let first_frame = rtp::parse_header(&bytes[2..]).unwrap().frame_index;
        while bytes.len() >= 2 {
            let n = u16::from_le_bytes([bytes[0], bytes[1]]) as usize;
            let packet = &bytes[2..2 + n];
            bytes = &bytes[2 + n..];
            let header = rtp::parse_header(packet).unwrap();
            if header.frame_index != first_frame {
                break;
            }
            // The fixture has 35 data and 7 parity shards. Removing eight
            // data shards leaves fewer than the k=35 shards required for a
            // Reed-Solomon solve, so a partial frame must never be emitted.
            if header.shard_index < 8 {
                continue;
            }
            emitted = emitted.or_else(|| reassembler.push(packet));
        }
        assert!(emitted.is_none());
    }
}
