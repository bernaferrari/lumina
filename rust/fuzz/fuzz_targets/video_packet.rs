//! Video packet header (`LMN1`) decoding and the `LMF1` WebRTC fragment
//! reassembler, fed arbitrary message sequences and genuine fragmentations.
#![no_main]

use libfuzzer_sys::fuzz_target;
use lumina_core::protocol::VideoPacket;
use lumina_transport::video_fragment::{fragment_frame, FrameReassembler, ReassemblyOutcome};

fuzz_target!(|data: &[u8]| {
    let Some((&mode, rest)) = data.split_first() else {
        return;
    };
    match mode % 3 {
        0 => decode_packet(rest),
        1 => reassemble_messages(rest),
        _ => fragment_round_trip(rest),
    }
});

fn decode_packet(data: &[u8]) {
    let Ok(packet) = VideoPacket::decode(data) else {
        return;
    };
    // The header is canonical: decode then encode reproduces the wire bytes.
    assert_eq!(packet.encode(), data);
    let _ = packet.authenticated_header(packet.payload.len());
}

/// `u16` little-endian length-prefixed messages as they leave the data channel.
fn reassemble_messages(mut data: &[u8]) {
    let mut reassembler = FrameReassembler::default();
    while let Some((len, rest)) = data.split_first_chunk::<2>() {
        let len = usize::from(u16::from_le_bytes(*len)).min(rest.len());
        let (message, rest) = rest.split_at(len);
        data = rest;
        match reassembler.push(message.to_vec()) {
            ReassemblyOutcome::Complete(frame)
            | ReassemblyOutcome::Discontinuity {
                complete: Some(frame),
            } => {
                let _ = VideoPacket::decode(&frame);
            }
            ReassemblyOutcome::Pending | ReassemblyOutcome::Discontinuity { complete: None } => {}
        }
    }
}

/// Any encoded packet the sender fragments reassembles to the identical bytes.
fn fragment_round_trip(data: &[u8]) {
    let Some((&scale, seed)) = data.split_first() else {
        return;
    };
    if seed.is_empty() {
        return;
    }
    // Grow the input past the 60 KiB single-message limit so fragmentation runs.
    let len = seed.len() + usize::from(scale) * 1024;
    let frame = VideoPacket {
        timestamp_us: u64::from(scale),
        width: 1920,
        height: 1080,
        keyframe: scale & 1 != 0,
        encrypted: true,
        payload: seed.iter().copied().cycle().take(len).collect(),
    }
    .encode();
    let messages = fragment_frame(&frame);
    let mut reassembler = FrameReassembler::default();
    let last = messages.len() - 1;
    for (index, message) in messages.into_iter().enumerate() {
        let outcome = reassembler.push(message);
        if index == last {
            assert_eq!(outcome, ReassemblyOutcome::Complete(frame.clone()));
        } else {
            assert_eq!(outcome, ReassemblyOutcome::Pending);
        }
    }
}
