//! Ordered encrypted frames over unordered, lossy datagrams. Repair and expiry
//! stay here; callers never feed a partial frame into a video decoder.
use std::collections::BTreeMap;
use std::time::{Duration, Instant};

use reed_solomon_simd::{ReedSolomonDecoder, ReedSolomonEncoder};

const MAGIC: &[u8; 4] = b"LVF1";
const HEADER: usize = 24;
const DATA_SHARDS: usize = 16;
const MAX_DATAGRAM: usize = 1200;
const MIN_SHARD: usize = 512;
const MAX_FRAME: usize = lumina_core::protocol::MAX_VIDEO_PAYLOAD_BYTES + 25;
const MAX_PENDING: u64 = 4;
pub const MAX_BUFFERED_BYTES: usize = 16 * 1024 * 1024;
pub const FRAME_DEADLINE: Duration = Duration::from_millis(35);
/// Large reference refreshes may span QUIC's initial congestion window. This
/// budget applies to keyframes only; dependent media never accumulates it.
pub const KEYFRAME_DEADLINE: Duration = Duration::from_millis(120);
pub(crate) fn deadline_budget(keyframe: bool) -> Duration {
    if keyframe {
        KEYFRAME_DEADLINE
    } else {
        FRAME_DEADLINE
    }
}

#[derive(Debug, thiserror::Error, PartialEq, Eq)]
pub enum FrameError {
    #[error("invalid video fragment")]
    InvalidFragment,
    #[error("video fragment storage limit reached")]
    StorageLimit,
    #[error("video fragment repair failed")]
    Repair,
}

/// The original serialized, encrypted VideoPacket is repaired byte for byte.
/// AEAD authentication still belongs to the existing video receive pump.
pub fn fragment(
    frame: &[u8],
    sequence: u64,
    max_datagram: usize,
) -> Result<Vec<Vec<u8>>, FrameError> {
    let shard_bytes = max_datagram.min(MAX_DATAGRAM).saturating_sub(HEADER) / 64 * 64;
    if !(25..=MAX_FRAME).contains(&frame.len())
        || sequence == 0
        || sequence == u64::MAX
        || shard_bytes < MIN_SHARD
    {
        return Err(FrameError::InvalidFragment);
    }
    let mut result = Vec::new();
    for (block_index, block) in frame.chunks(DATA_SHARDS * shard_bytes).enumerate() {
        let count = block.len().div_ceil(shard_bytes);
        let repair = count.div_ceil(4);
        let mut originals = Vec::with_capacity(count);
        let mut encoder =
            ReedSolomonEncoder::new(count, repair, shard_bytes).map_err(|_| FrameError::Repair)?;
        for chunk in block.chunks(shard_bytes) {
            let mut shard = vec![0; shard_bytes];
            shard[..chunk.len()].copy_from_slice(chunk);
            encoder
                .add_original_shard(&shard)
                .map_err(|_| FrameError::Repair)?;
            originals.push(shard);
        }
        let encoded = encoder.encode().map_err(|_| FrameError::Repair)?;
        for (index, shard) in originals
            .iter()
            .map(Vec::as_slice)
            .chain(encoded.recovery_iter())
            .enumerate()
        {
            let mut datagram = Vec::with_capacity(HEADER + shard_bytes);
            datagram.extend_from_slice(MAGIC);
            datagram.extend_from_slice(&sequence.to_le_bytes());
            datagram.extend_from_slice(&(frame.len() as u32).to_le_bytes());
            datagram.extend_from_slice(&(block_index as u16).to_le_bytes());
            datagram.extend_from_slice(&(shard_bytes as u16).to_le_bytes());
            datagram.extend_from_slice(&[
                count as u8,
                repair as u8,
                index as u8,
                u8::from(frame[4] & lumina_core::protocol::FLAG_KEYFRAME != 0),
            ]);
            datagram.extend_from_slice(shard);
            result.push(datagram);
        }
    }
    Ok(result)
}

#[derive(Clone, Copy)]
struct Geometry {
    sequence: u64,
    keyframe: bool,
    frame_len: usize,
    block: u16,
    shard_bytes: usize,
    originals: usize,
    repair: usize,
    index: usize,
}

impl Geometry {
    fn parse(datagram: &[u8]) -> Result<Self, FrameError> {
        if datagram.len() < HEADER || &datagram[..4] != MAGIC || datagram[23] > 1 {
            return Err(FrameError::InvalidFragment);
        }
        let value = Self {
            sequence: u64::from_le_bytes([
                datagram[4],
                datagram[5],
                datagram[6],
                datagram[7],
                datagram[8],
                datagram[9],
                datagram[10],
                datagram[11],
            ]),
            keyframe: datagram[23] == 1,
            frame_len: u32::from_le_bytes([datagram[12], datagram[13], datagram[14], datagram[15]])
                as usize,
            block: u16::from_le_bytes([datagram[16], datagram[17]]),
            shard_bytes: u16::from_le_bytes([datagram[18], datagram[19]]) as usize,
            originals: usize::from(datagram[20]),
            repair: usize::from(datagram[21]),
            index: usize::from(datagram[22]),
        };
        if value.sequence == 0
            || value.sequence == u64::MAX
            || !(25..=MAX_FRAME).contains(&value.frame_len)
            || value.shard_bytes < MIN_SHARD
            || !value.shard_bytes.is_multiple_of(64)
            || value.shard_bytes > MAX_DATAGRAM - HEADER
            || datagram.len() != HEADER + value.shard_bytes
            || value.block_start() >= value.frame_len
            || value.originals != value.block_len().div_ceil(value.shard_bytes)
            || value.repair != value.originals.div_ceil(4)
            || value.index >= value.originals + value.repair
        {
            return Err(FrameError::InvalidFragment);
        }
        Ok(value)
    }
    fn block_start(self) -> usize {
        usize::from(self.block) * DATA_SHARDS * self.shard_bytes
    }
    fn block_len(self) -> usize {
        self.frame_len
            .saturating_sub(self.block_start())
            .min(DATA_SHARDS * self.shard_bytes)
    }
    fn blocks(self) -> usize {
        self.frame_len.div_ceil(DATA_SHARDS * self.shard_bytes)
    }
}

enum Block {
    Pending(Vec<Option<Vec<u8>>>),
    Complete(Vec<u8>),
}

impl Block {
    fn bytes(&self) -> usize {
        match self {
            Self::Pending(shards) => shards.iter().flatten().map(Vec::len).sum(),
            Self::Complete(bytes) => bytes.len(),
        }
    }
    fn push(&mut self, geometry: Geometry, payload: &[u8]) -> Result<(), FrameError> {
        let Self::Pending(shards) = self else {
            return Ok(());
        };
        if shards[geometry.index].is_some() {
            return Ok(());
        }
        shards[geometry.index] = Some(payload.to_vec());
        if shards.iter().flatten().count() < geometry.originals {
            return Ok(());
        }
        if shards[..geometry.originals].iter().any(Option::is_none) {
            let mut decoder =
                ReedSolomonDecoder::new(geometry.originals, geometry.repair, geometry.shard_bytes)
                    .map_err(|_| FrameError::Repair)?;
            for (index, shard) in shards.iter().enumerate() {
                if let Some(shard) = shard {
                    if index < geometry.originals {
                        decoder.add_original_shard(index, shard)
                    } else {
                        decoder.add_recovery_shard(index - geometry.originals, shard)
                    }
                    .map_err(|_| FrameError::Repair)?;
                }
            }
            let decoded = decoder.decode().map_err(|_| FrameError::Repair)?;
            for (index, shard) in decoded.restored_original_iter() {
                shards[index] = Some(shard.to_vec());
            }
        }
        let mut bytes = Vec::with_capacity(geometry.block_len());
        for shard in shards[..geometry.originals].iter().flatten() {
            let remaining = geometry.block_len() - bytes.len();
            bytes.extend_from_slice(&shard[..remaining.min(shard.len())]);
        }
        *self = Self::Complete(bytes);
        Ok(())
    }
}

struct Frame {
    geometry: Geometry,
    arrived: Instant,
    blocks: BTreeMap<u16, Block>,
}

impl Frame {
    fn bytes(&self) -> usize {
        self.blocks.values().map(Block::bytes).sum()
    }
    fn complete(&self) -> bool {
        self.blocks.len() == self.geometry.blocks()
            && self
                .blocks
                .values()
                .all(|block| matches!(block, Block::Complete(_)))
    }
    fn finish(self) -> Vec<u8> {
        let mut result = Vec::with_capacity(self.geometry.frame_len);
        for block in self.blocks.into_values() {
            if let Block::Complete(bytes) = block {
                result.extend_from_slice(&bytes);
            }
        }
        result
    }
}

#[derive(Debug, PartialEq, Eq)]
pub enum FrameEvent {
    Frame(Vec<u8>),
    /// Invalidate decoder references and request a fresh keyframe. Partial
    /// or later dependent frames must not bypass that recovery step.
    Missing,
}

/// At most four frame identifiers and 16 MiB of actual shard storage. Hostile
/// declarations do not reserve a complete frame; only accepted bytes allocate.
pub struct Reassembler {
    expected: u64,
    frames: BTreeMap<u64, Frame>,
    buffered: usize,
    gap_pending: bool,
}

impl Default for Reassembler {
    fn default() -> Self {
        Self {
            expected: 1,
            frames: BTreeMap::new(),
            buffered: 0,
            gap_pending: false,
        }
    }
}

impl Reassembler {
    pub fn push(&mut self, datagram: &[u8], now: Instant) -> Result<(), FrameError> {
        let geometry = Geometry::parse(datagram)?;
        if geometry.sequence < self.expected {
            return Ok(());
        }
        if geometry.sequence - self.expected >= MAX_PENDING {
            self.frames.clear();
            self.buffered = 0;
            self.expected = geometry.sequence;
            self.gap_pending = true;
        }
        if let Some(frame) = self.frames.get(&geometry.sequence) {
            if frame.geometry.frame_len != geometry.frame_len
                || frame.geometry.shard_bytes != geometry.shard_bytes
                || frame.geometry.keyframe != geometry.keyframe
            {
                return Err(FrameError::InvalidFragment);
            }
            if let Some(block) = frame.blocks.get(&geometry.block) {
                match block {
                    Block::Complete(_) => return Ok(()),
                    Block::Pending(shards) if shards[geometry.index].is_some() => return Ok(()),
                    _ => {}
                }
            }
        }
        if self.buffered + geometry.shard_bytes > MAX_BUFFERED_BYTES {
            return Err(FrameError::StorageLimit);
        }
        let frame = self
            .frames
            .entry(geometry.sequence)
            .or_insert_with(|| Frame {
                geometry,
                arrived: now,
                blocks: BTreeMap::new(),
            });
        let block = frame
            .blocks
            .entry(geometry.block)
            .or_insert_with(|| Block::Pending(vec![None; geometry.originals + geometry.repair]));
        let before = block.bytes();
        let result = block.push(geometry, &datagram[HEADER..]);
        self.buffered = self.buffered - before + block.bytes();
        result
    }

    pub fn poll(&mut self, now: Instant) -> Option<FrameEvent> {
        if std::mem::take(&mut self.gap_pending) {
            return Some(FrameEvent::Missing);
        }
        if self.deadline().is_some_and(|deadline| now >= deadline) {
            if let Some(frame) = self.frames.remove(&self.expected) {
                self.buffered -= frame.bytes();
            }
            self.expected += 1;
            return Some(FrameEvent::Missing);
        }
        if self.frames.get(&self.expected).is_some_and(Frame::complete)
            && let Some(frame) = self.frames.remove(&self.expected)
        {
            self.buffered -= frame.bytes();
            self.expected += 1;
            return Some(FrameEvent::Frame(frame.finish()));
        }
        None
    }

    pub fn deadline(&self) -> Option<Instant> {
        if let Some(frame) = self.frames.get(&self.expected) {
            Some(frame.arrived + deadline_budget(frame.geometry.keyframe))
        } else {
            self.frames
                .values()
                .min_by_key(|frame| frame.arrived)
                .map(|frame| frame.arrived + FRAME_DEADLINE)
        }
    }
    pub(crate) fn processed_sequence(&self) -> u64 {
        self.expected - 1
    }
    pub fn buffered_bytes(&self) -> usize {
        self.buffered
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use lumina_core::protocol::VideoPacket;
    use lumina_crypto::{Decryptor, Encryptor};

    fn frame(bytes: usize, encryptor: &mut Encryptor, timestamp: u64) -> (Vec<u8>, Vec<u8>) {
        let plaintext: Vec<_> = (0..bytes)
            .map(|index| ((index * 37 + index / 97) % 256) as u8)
            .collect();
        let encoded = VideoPacket {
            timestamp_us: timestamp,
            width: 1920,
            height: 1080,
            keyframe: timestamp == 1,
            encrypted: true,
            payload: encryptor.encrypt(&plaintext).unwrap(),
        }
        .encode();
        (encoded, plaintext)
    }
    fn take_frame(receiver: &mut Reassembler, now: Instant) -> Vec<u8> {
        match receiver.poll(now) {
            Some(FrameEvent::Frame(bytes)) => bytes,
            other => panic!("expected complete frame, got {other:?}"),
        }
    }

    #[test]
    fn repaired_encrypted_keyframe_survives_loss_reordering_and_duplicates() {
        let now = Instant::now();
        let mut cipher = Encryptor::new(&[0x42; 32]);
        let (encoded, plaintext) = frame(100_000, &mut cipher, 1);
        let datagrams = fragment(&encoded, 1, 1200).unwrap();
        assert!(datagrams.len() > 20);
        let mut receiver = Reassembler::default();
        for datagram in datagrams.iter().rev() {
            assert!(datagram.len() <= 1200);
            let geometry = Geometry::parse(datagram).unwrap();
            // Erase one quarter of each block's originals. Recovery shards
            // alone must restore those bytes, including nonce and AEAD tag.
            if geometry.index < geometry.repair {
                continue;
            }
            receiver.push(datagram, now).unwrap();
            receiver.push(datagram, now).unwrap();
        }
        let recovered = take_frame(&mut receiver, now);
        assert_eq!(recovered, encoded);
        let packet = VideoPacket::decode(&recovered).unwrap();
        assert_eq!(
            Decryptor::new(&[0x42; 32])
                .decrypt_packet(&packet.payload)
                .unwrap(),
            plaintext
        );
        assert_eq!(receiver.buffered_bytes(), 0);
        assert!(receiver.poll(now).is_none());
    }

    #[test]
    fn interleaved_frames_preserve_authenticated_nonce_order() {
        let now = Instant::now();
        let mut cipher = Encryptor::new(&[7; 32]);
        let (first, _) = frame(10_000, &mut cipher, 1);
        let (second, _) = frame(900, &mut cipher, 2);
        let first_parts = fragment(&first, 1, 1200).unwrap();
        let mut receiver = Reassembler::default();
        receiver.push(&first_parts[0], now).unwrap();
        for part in fragment(&second, 2, 1200).unwrap() {
            receiver.push(&part, now).unwrap();
        }
        assert!(
            receiver.poll(now).is_none(),
            "a future dependent frame cannot bypass an unfinished reference"
        );
        for part in &first_parts[1..] {
            receiver.push(part, now).unwrap();
        }
        let mut decryptor = Decryptor::new(&[7; 32]);
        for expected in [first, second] {
            let recovered = take_frame(&mut receiver, now);
            assert_eq!(recovered, expected);
            let packet = VideoPacket::decode(&recovered).unwrap();
            decryptor.decrypt_packet(&packet.payload).unwrap();
        }
    }

    #[test]
    fn unrepaired_frame_expires_then_fresh_frame_can_resume_after_missing_signal() {
        let now = Instant::now();
        let mut cipher = Encryptor::new(&[9; 32]);
        let (first, _) = frame(20_000, &mut cipher, 2);
        let (second, _) = frame(500, &mut cipher, 2);
        let mut receiver = Reassembler::default();
        receiver
            .push(&fragment(&first, 1, 1200).unwrap()[0], now)
            .unwrap();
        for part in fragment(&second, 2, 1200).unwrap() {
            receiver
                .push(&part, now + Duration::from_millis(10))
                .unwrap();
        }
        assert!(receiver.poll(now + Duration::from_millis(34)).is_none());
        assert_eq!(
            receiver.poll(now + FRAME_DEADLINE),
            Some(FrameEvent::Missing)
        );
        assert_eq!(take_frame(&mut receiver, now + FRAME_DEADLINE), second);
        for stale in fragment(&first, 1, 1200).unwrap() {
            receiver.push(&stale, now + FRAME_DEADLINE).unwrap();
        }
        assert_eq!(receiver.buffered_bytes(), 0);
        assert!(receiver.poll(now + FRAME_DEADLINE).is_none());
    }

    #[test]
    fn a_frame_completed_after_its_deadline_is_never_delivered_stale() {
        let now = Instant::now();
        let (encoded, _) = frame(2000, &mut Encryptor::new(&[1; 32]), 2);
        let parts = fragment(&encoded, 1, 1200).unwrap();
        let mut receiver = Reassembler::default();
        receiver.push(&parts[0], now).unwrap();
        for part in &parts[1..] {
            receiver.push(part, now + FRAME_DEADLINE).unwrap();
        }
        assert_eq!(
            receiver.poll(now + FRAME_DEADLINE),
            Some(FrameEvent::Missing)
        );
        assert_eq!(receiver.buffered_bytes(), 0);
    }

    #[test]
    fn entirely_missing_frames_and_large_jumps_emit_recovery_before_later_frames() {
        let now = Instant::now();
        let (encoded, _) = frame(500, &mut Encryptor::new(&[2; 32]), 1);
        let mut receiver = Reassembler::default();
        for part in fragment(&encoded, 500, 1200).unwrap() {
            receiver.push(&part, now).unwrap();
        }
        assert_eq!(receiver.poll(now), Some(FrameEvent::Missing));
        assert_eq!(take_frame(&mut receiver, now), encoded);
        assert_eq!(receiver.buffered_bytes(), 0);
    }

    #[test]
    fn geometry_and_duplicate_checks_keep_declared_frames_from_allocating_unbounded_storage() {
        let now = Instant::now();
        let (encoded, _) = frame(10_000, &mut Encryptor::new(&[3; 32]), 1);
        let part = &fragment(&encoded, 1, 1200).unwrap()[0];
        let mut receiver = Reassembler::default();
        receiver.push(part, now).unwrap();
        let size = receiver.buffered_bytes();
        for _ in 0..100 {
            receiver.push(part, now).unwrap();
        }
        assert_eq!(receiver.buffered_bytes(), size);
        for offset in [0, 12, 18, 20, 21, 22, 23] {
            let mut invalid = part.clone();
            invalid[offset] = 255;
            assert!(
                receiver.push(&invalid, now).is_err(),
                "invalid header at {offset}"
            );
            assert_eq!(receiver.buffered_bytes(), size);
        }
        for len in 0..HEADER {
            assert!(receiver.push(&part[..len], now).is_err());
        }
        assert!(fragment(&encoded, 0, 1200).is_err());
        assert!(fragment(&encoded, 1, HEADER + 63).is_err());
        assert!(fragment(&vec![0; MAX_FRAME + 1], 1, 1200).is_err());
    }

    #[test]
    fn authentication_is_not_relaxed_by_repair() {
        let now = Instant::now();
        let (encoded, _) = frame(500, &mut Encryptor::new(&[4; 32]), 1);
        let mut parts = fragment(&encoded, 1, 1200).unwrap();
        parts[0][HEADER + 100] ^= 1;
        let mut receiver = Reassembler::default();
        receiver.push(&parts[0], now).unwrap();
        let corrupt = take_frame(&mut receiver, now);
        let packet = VideoPacket::decode(&corrupt).unwrap();
        assert!(
            Decryptor::new(&[4; 32])
                .decrypt_packet(&packet.payload)
                .is_err()
        );
    }

    #[test]
    fn incomplete_maximum_frames_hit_a_fixed_storage_limit_and_recover_after_a_jump() {
        let now = Instant::now();
        let (encoded, _) = frame(20_000, &mut Encryptor::new(&[5; 32]), 1);
        let template = fragment(&encoded, 1, 1200).unwrap()[0].clone();
        let shard_bytes = Geometry::parse(&template).unwrap().shard_bytes;
        let mut receiver = Reassembler::default();
        let mut limited = false;
        'outer: for sequence in 1u64..=4 {
            for block in 0..MAX_FRAME.div_ceil(DATA_SHARDS * shard_bytes) {
                let count = (MAX_FRAME - block * DATA_SHARDS * shard_bytes)
                    .min(DATA_SHARDS * shard_bytes)
                    .div_ceil(shard_bytes);
                for index in 0..count.saturating_sub(1) {
                    let mut part = template.clone();
                    part[4..12].copy_from_slice(&sequence.to_le_bytes());
                    part[12..16].copy_from_slice(&(MAX_FRAME as u32).to_le_bytes());
                    part[16..18].copy_from_slice(&(block as u16).to_le_bytes());
                    part[20] = count as u8;
                    part[21] = count.div_ceil(4) as u8;
                    part[22] = index as u8;
                    match receiver.push(&part, now) {
                        Ok(()) => {}
                        Err(FrameError::StorageLimit) => {
                            limited = true;
                            break 'outer;
                        }
                        error => panic!("unexpected result: {error:?}"),
                    }
                    assert!(receiver.buffered_bytes() <= MAX_BUFFERED_BYTES);
                    assert!(receiver.frames.len() <= MAX_PENDING as usize);
                }
            }
        }
        assert!(limited);
        for part in fragment(&encoded, 99, 1200).unwrap() {
            receiver.push(&part, now).unwrap();
        }
        assert_eq!(receiver.poll(now), Some(FrameEvent::Missing));
        assert_eq!(take_frame(&mut receiver, now), encoded);
        assert_eq!(receiver.buffered_bytes(), 0);
    }
}
