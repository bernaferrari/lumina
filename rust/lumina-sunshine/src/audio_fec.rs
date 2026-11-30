//! Sunshine's audio parity is a separate RTP sequence space. Recover on the
//! encrypted bytes before CBC/Opus decoding; never admit parity as an audio
//! packet. The 4+2 coding coefficients and 12-byte parity header are wire facts
//! from Sunshine's sender, not a dependency on Moonlight client code.
use crate::{AudioPacket, AudioPacketKind};
use std::collections::VecDeque;

const PARITY: [[u8; 4]; 2] = [[0x77, 0x40, 0x38, 0x0e], [0xc7, 0xa7, 0x0d, 0x6c]];
const MAX_BLOCKS: usize = 8;
const MAX_AGE_US: u64 = 100_000;
const PACKET_DURATION_MS: u32 = 5; // rtsp.rs advertises x-nv-aqos.packetDuration:5

struct Block {
    base: u16,
    ssrc: u32,
    timestamp: Option<u32>,
    received_us: u64,
    shards: [Option<Vec<u8>>; 6],
}

#[derive(Default)]
pub(crate) struct AudioFec {
    blocks: VecDeque<Block>,
}

impl AudioFec {
    /// Returns ordinary packets plus recovered packets (marked true).
    pub(crate) fn offer(&mut self, packet: AudioPacket, now_us: u64) -> Vec<(AudioPacket, bool)> {
        self.blocks
            .retain(|b| now_us.saturating_sub(b.received_us) <= MAX_AGE_US);
        let (base, ssrc, index, timestamp, data) = if packet.kind == AudioPacketKind::Fec {
            let p = &packet.payload;
            if p.len() <= 12 || p[0] >= 2 || p[1] != 97 {
                return Vec::new();
            }
            let base = u16::from_be_bytes([p[2], p[3]]);
            if !base.is_multiple_of(4) {
                return Vec::new();
            }
            (
                base,
                u32::from_be_bytes([p[8], p[9], p[10], p[11]]),
                4 + p[0] as usize,
                u32::from_be_bytes([p[4], p[5], p[6], p[7]]),
                p[12..].to_vec(),
            )
        } else {
            let index = packet.sequence as usize % 4;
            (
                packet.sequence & !3,
                packet.ssrc,
                index,
                packet
                    .timestamp
                    .wrapping_sub(index as u32 * PACKET_DURATION_MS),
                packet.payload.clone(),
            )
        };
        let block_index = self
            .blocks
            .iter()
            .position(|b| b.base == base && b.ssrc == ssrc)
            .unwrap_or_else(|| {
                if self.blocks.len() == MAX_BLOCKS {
                    self.blocks.pop_front();
                }
                self.blocks.push_back(Block {
                    base,
                    ssrc,
                    timestamp: None,
                    received_us: now_us,
                    shards: std::array::from_fn(|_| None),
                });
                self.blocks.len() - 1
            });
        let block = &mut self.blocks[block_index];
        // Conflicting clock/length metadata cannot authorize reconstruction.
        if block
            .timestamp
            .is_some_and(|previous| previous != timestamp)
        {
            return if packet.kind == AudioPacketKind::Opus {
                vec![(packet, false)]
            } else {
                Vec::new()
            };
        }
        block.timestamp = Some(timestamp);
        if block.shards[index].is_none() {
            block.shards[index] = Some(data);
        }
        let mut output = if packet.kind == AudioPacketKind::Opus {
            vec![(packet, false)]
        } else {
            Vec::new()
        };
        for (slot, bytes) in recover(&block.shards) {
            block.shards[slot] = Some(bytes.clone());
            output.push((
                AudioPacket {
                    kind: AudioPacketKind::Opus,
                    sequence: base.wrapping_add(slot as u16),
                    timestamp: timestamp.wrapping_add(slot as u32 * PACKET_DURATION_MS),
                    ssrc,
                    marker: false,
                    payload: bytes,
                },
                true,
            ));
        }
        output
    }
}

fn multiply(mut a: u8, mut b: u8) -> u8 {
    let mut result = 0;
    while b != 0 {
        if b & 1 != 0 {
            result ^= a;
        }
        b >>= 1;
        let high = a & 0x80;
        a <<= 1;
        if high != 0 {
            a ^= 0x1d;
        } // GF(256), polynomial 0x11d
    }
    result
}

fn inverse(value: u8) -> u8 {
    let mut result = 1;
    let mut base = value;
    let mut power = 254;
    while power != 0 {
        if power & 1 != 0 {
            result = multiply(result, base);
        }
        base = multiply(base, base);
        power >>= 1;
    }
    result
}

fn recover(shards: &[Option<Vec<u8>>; 6]) -> Vec<(usize, Vec<u8>)> {
    let missing: Vec<_> = (0..4).filter(|&i| shards[i].is_none()).collect();
    let parity: Vec<_> = (0..2).filter(|&i| shards[4 + i].is_some()).collect();
    if missing.is_empty() || missing.len() > 2 || missing.len() > parity.len() {
        return Vec::new();
    }
    let Some(first_parity) = shards[4 + parity[0]].as_ref() else {
        return Vec::new();
    };
    let length = first_parity.len();
    // Sunshine negotiates CBR packets; refuse unequal shards instead of
    // guessing a missing payload length and passing corrupt bytes to Opus.
    if shards.iter().flatten().any(|s| s.len() != length) {
        return Vec::new();
    }
    let residuals: Vec<Vec<u8>> = parity
        .iter()
        .map(|&row| {
            let Some(shard) = shards[4 + row].as_ref() else {
                return Vec::new();
            };
            let mut bytes = shard.clone();
            for (slot, data) in shards[..4].iter().enumerate() {
                if let Some(data) = data {
                    for (byte, known) in bytes.iter_mut().zip(data) {
                        *byte ^= multiply(PARITY[row][slot], *known);
                    }
                }
            }
            bytes
        })
        .collect();
    if missing.len() == 1 {
        let factor = inverse(PARITY[parity[0]][missing[0]]);
        return vec![(
            missing[0],
            residuals[0].iter().map(|&v| multiply(v, factor)).collect(),
        )];
    }
    let (a, b) = (PARITY[0][missing[0]], PARITY[0][missing[1]]);
    let (c, d) = (PARITY[1][missing[0]], PARITY[1][missing[1]]);
    let determinant = multiply(a, d) ^ multiply(b, c);
    if determinant == 0 {
        return Vec::new();
    }
    let factor = inverse(determinant);
    let x = residuals[0]
        .iter()
        .zip(&residuals[1])
        .map(|(&r, &s)| multiply(multiply(r, d) ^ multiply(b, s), factor))
        .collect();
    let y = residuals[0]
        .iter()
        .zip(&residuals[1])
        .map(|(&r, &s)| multiply(multiply(a, s) ^ multiply(r, c), factor))
        .collect();
    vec![(missing[0], x), (missing[1], y)]
}

#[cfg(test)]
mod tests {
    use super::*;
    fn data(slot: u16) -> AudioPacket {
        AudioPacket {
            kind: AudioPacketKind::Opus,
            sequence: slot,
            timestamp: u32::from(slot) * 5,
            ssrc: 0,
            marker: false,
            payload: vec![slot as u8 + 1, 10 + slot as u8],
        }
    }
    fn parity(row: usize) -> AudioPacket {
        let mut payload = vec![row as u8, 97, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0];
        // Golden parity produced by the installed Sunshine sender's nanors
        // encoder for [1,10], [2,11], [3,12], [4,13] (Oct 2, 2026).
        payload.extend_from_slice(&[[0x87, 0xf0], [0x2e, 0x9a]][row]);
        AudioPacket {
            kind: AudioPacketKind::Fec,
            sequence: 4 + row as u16,
            timestamp: 0,
            ssrc: 0,
            marker: false,
            payload,
        }
    }
    #[test]
    fn every_one_and_two_missing_combination_recovers_before_decryption() {
        for first in 0..4 {
            for second in first..4 {
                let mut fec = AudioFec::default();
                for slot in 0..4 {
                    if slot != first && slot != second {
                        fec.offer(data(slot), 0);
                    }
                }
                let mut recovered = fec.offer(parity(0), 15_000);
                recovered.extend(fec.offer(parity(1), 15_000));
                recovered.sort_by_key(|(p, _)| p.sequence);
                let expected: Vec<_> = (0..4)
                    .filter(|&s| s == first || s == second)
                    .map(|s| (data(s), true))
                    .collect();
                assert_eq!(recovered, expected);
            }
        }
    }
    #[test]
    fn parity_sequence_numbers_never_replace_the_next_blocks_data() {
        let mut fec = AudioFec::default();
        for slot in 0..4 {
            fec.offer(data(slot), 0);
        }
        assert!(fec.offer(parity(0), 15_000).is_empty());
        assert!(fec.offer(parity(1), 15_000).is_empty());
        assert_eq!(fec.offer(data(4), 20_000), vec![(data(4), false)]);
        assert_eq!(fec.offer(data(5), 25_000), vec![(data(5), false)]);
    }
    #[test]
    fn malformed_and_expired_parity_cannot_grow_storage_or_reconstruct() {
        let mut fec = AudioFec::default();
        for slot in 0..100 {
            fec.offer(data(slot), 0);
        }
        assert!(fec.blocks.len() <= MAX_BLOCKS);
        let mut bad = parity(0);
        bad.payload[0] = 2;
        assert!(fec.offer(bad, 0).is_empty());
        fec.offer(parity(0), MAX_AGE_US + 1);
        assert_eq!(fec.blocks.len(), 1);
    }
}
