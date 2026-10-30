//! `LVF1` datagram video: header geometry parsing, Reed-Solomon repair and
//! deadline expiry in the reassembler, plus loss/reorder round trips of
//! genuine fragmentations that must repair to the identical frame.
#![no_main]

use std::time::{Duration, Instant};

use libfuzzer_sys::fuzz_target;
use lumina_transport::frame_datagrams::{
    FRAME_DEADLINE, FrameEvent, KEYFRAME_DEADLINE, MAX_BUFFERED_BYTES, Reassembler, fragment,
};

fuzz_target!(|data: &[u8]| {
    let Some((&mode, rest)) = data.split_first() else {
        return;
    };
    if mode % 2 == 0 {
        arbitrary_datagrams(rest);
    } else {
        lossy_round_trip(rest);
    }
});

/// Each datagram is `[delay_ms, len_lo, len_hi, bytes...]`; time only moves
/// forward, and the reassembler is polled after every push.
fn arbitrary_datagrams(mut data: &[u8]) {
    let start = Instant::now();
    let mut now = start;
    let mut reassembler = Reassembler::default();
    while let Some((header, rest)) = data.split_first_chunk::<3>() {
        let len = usize::from(u16::from_le_bytes([header[1], header[2]])).min(rest.len());
        let (datagram, rest) = rest.split_at(len);
        data = rest;
        now += Duration::from_millis(u64::from(header[0]));
        let _ = reassembler.push(datagram, now);
        drain(&mut reassembler, now);
        assert!(reassembler.buffered_bytes() <= MAX_BUFFERED_BYTES);
    }
    drain(&mut reassembler, now + KEYFRAME_DEADLINE * 8);
}

fn drain(reassembler: &mut Reassembler, now: Instant) {
    // Each poll either consumes a frame, advances past one, or stops.
    for _ in 0..64 {
        if reassembler.poll(now).is_none() {
            return;
        }
    }
}

/// Fragment a real frame, drop, duplicate and reorder datagrams, and require
/// exact repair whenever every block kept at least as many shards as it has
/// originals (and no delivery otherwise).
fn lossy_round_trip(data: &[u8]) {
    let Some((control, rest)) = data.split_first_chunk::<4>() else {
        return;
    };
    let [size, mtu, rotate, drop_seed] = *control;
    if rest.is_empty() {
        return;
    }
    let len = 25 + rest.len() + usize::from(size) * 128;
    let frame: Vec<u8> = rest.iter().copied().cycle().take(len).collect();
    let max_datagram = 536 + usize::from(mtu) * 4;
    let datagrams = fragment(&frame, 1, max_datagram).expect("valid geometry fragments");
    let keyframe = frame[4] & lumina_core::protocol::FLAG_KEYFRAME != 0;

    // Drop pattern from an xorshift stream seeded by the input.
    let mut state = u32::from(drop_seed) | 0x9E37_0000;
    let mut kept = Vec::new();
    for datagram in &datagrams {
        state ^= state << 13;
        state ^= state >> 17;
        state ^= state << 5;
        if state % 5 != 0 {
            kept.push(datagram.as_slice());
        }
    }
    let rotation = usize::from(rotate) % kept.len().max(1);
    kept.rotate_left(rotation);

    // Per block: received shard count versus originals (header bytes 16..18
    // carry the block index, byte 20 the originals count).
    let mut blocks: std::collections::BTreeMap<u16, (usize, usize)> = Default::default();
    for datagram in &datagrams {
        let block = u16::from_le_bytes([datagram[16], datagram[17]]);
        blocks
            .entry(block)
            .or_insert((0, usize::from(datagram[20])));
    }
    for datagram in &kept {
        let block = u16::from_le_bytes([datagram[16], datagram[17]]);
        blocks.get_mut(&block).expect("known block").0 += 1;
    }
    let repairable = blocks
        .values()
        .all(|(received, originals)| received >= originals);

    let now = Instant::now();
    let mut reassembler = Reassembler::default();
    for datagram in &kept {
        reassembler.push(datagram, now).expect("genuine datagram");
        // Duplicates are idempotent.
        reassembler.push(datagram, now).expect("duplicate datagram");
    }
    if repairable {
        assert_eq!(reassembler.poll(now), Some(FrameEvent::Frame(frame)));
        assert_eq!(reassembler.buffered_bytes(), 0);
    } else {
        assert_eq!(reassembler.poll(now), None, "unrepairable frame delivered");
        if !kept.is_empty() {
            let late = now + deadline_budget(keyframe);
            assert_eq!(reassembler.poll(late), Some(FrameEvent::Missing));
            assert_eq!(reassembler.buffered_bytes(), 0);
        }
    }
}

fn deadline_budget(keyframe: bool) -> Duration {
    if keyframe {
        KEYFRAME_DEADLINE
    } else {
        FRAME_DEADLINE
    }
}
