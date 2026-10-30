//! E2EE record layer under a fixed key: parse+open of arbitrary ciphertext
//! records, a tamper model that must never authenticate a modified record,
//! encrypted video packets, and the pre-authentication handshake frames.
#![no_main]

use libfuzzer_sys::fuzz_target;
use lumina_core::protocol::VideoPacket;
use lumina_crypto::handshake::{decode_frame, transcript};
use lumina_crypto::{
    AuthProof, ClientHello, Decryptor, Encryptor, HANDSHAKE_VERSION, KeyPair, MOQ_SALT_PREFIX_LEN,
    ServerHello, decrypt_video_packet, decrypt_video_packet_unordered, encrypt_video_packet,
    server_session_secret, split_moq_salt_prefix, verify_client,
};

const KEY: [u8; 32] = [0x42; 32];

fuzz_target!(|data: &[u8]| {
    let Some((&mode, rest)) = data.split_first() else {
        return;
    };
    match mode % 5 {
        0 => open_records(rest),
        1 => tamper_record(rest),
        2 => open_video(rest),
        3 => tamper_video(rest),
        _ => handshake(rest),
    }
});

/// `u16` little-endian length-prefixed records, as on an ordered stream.
fn records(mut data: &[u8]) -> impl Iterator<Item = &[u8]> {
    std::iter::from_fn(move || {
        let (len, rest) = data.split_first_chunk::<2>()?;
        let len = usize::from(u16::from_le_bytes(*len)).min(rest.len());
        let (record, rest) = rest.split_at(len);
        data = rest;
        Some(record)
    })
}

fn open_records(data: &[u8]) {
    let mut ordered = Decryptor::new(&KEY);
    let unordered = Decryptor::new(&KEY);
    for record in records(data) {
        if let Ok(plaintext) = ordered.decrypt_packet(record) {
            // Only reachable with a forged tag; still feed the control decode.
            let _ = lumina_transport::decode_control_plaintext(&plaintext, true);
        }
        let _ = unordered.decrypt_packet_unchecked(record);
        let _ = lumina_crypto::vault::open(&KEY, record);
    }
}

/// Seal real plaintext, apply fuzz-chosen edits, and require that the record
/// opens exactly when it is byte-identical to what was sealed.
fn tamper_record(data: &[u8]) {
    let Some((&split, rest)) = data.split_first() else {
        return;
    };
    let (plaintext, edits) = rest.split_at(usize::from(split).min(rest.len()));
    let (aad, edits) = edits.split_at(edits.len().min(8));
    let mut encryptor = Encryptor::new(&KEY);
    let sealed = encryptor
        .encrypt_with_aad(plaintext, aad)
        .expect("fresh encryptor seals");
    let mut forged = sealed.clone();
    apply_edits(&mut forged, edits);
    let mut decryptor = Decryptor::new(&KEY);
    let opened = decryptor.decrypt_packet_with_aad(&forged, aad);
    if forged == sealed {
        assert_eq!(opened.expect("untouched record opens"), plaintext);
        // Anti-replay: the same record never opens twice on an ordered channel.
        assert!(decryptor.decrypt_packet_with_aad(&forged, aad).is_err());
    } else {
        assert!(opened.is_err(), "modified record authenticated");
        assert!(
            Decryptor::new(&KEY)
                .decrypt_packet_unchecked_with_aad(&forged, aad)
                .is_err()
        );
    }
}

/// Edits are 3-byte ops: `[op, position, value]`. Op 0 xors a byte, op 1
/// truncates, op 2 appends.
fn apply_edits(record: &mut Vec<u8>, edits: &[u8]) {
    for &[op, position, value] in edits.as_chunks::<3>().0 {
        let (op, position) = (op % 3, usize::from(position));
        match op {
            0 if !record.is_empty() => {
                let index = position % record.len();
                record[index] ^= value;
            }
            1 => record.truncate(position),
            _ => record.push(value),
        }
    }
}

fn open_video(data: &[u8]) {
    let Ok(packet) = VideoPacket::decode(data) else {
        return;
    };
    let mut decryptor = Decryptor::new(&KEY);
    let _ = decrypt_video_packet(&mut decryptor, &packet);
    let _ = decrypt_video_packet_unordered(&decryptor, &packet, 0);
    if split_moq_salt_prefix(&packet.payload).is_some() {
        let _ = decrypt_video_packet_unordered(&decryptor, &packet, MOQ_SALT_PREFIX_LEN);
    }
}

/// An authentic encrypted packet whose header or record is then edited must
/// be rejected: the whole canonical header is authenticated data.
fn tamper_video(data: &[u8]) {
    let Some((header, rest)) = data.split_first_chunk::<10>() else {
        return;
    };
    let (payload, edits) = rest.split_at(rest.len().min(usize::from(header[9]) + 1));
    let mut packet = VideoPacket {
        timestamp_us: u64::from(u32::from_le_bytes([
            header[0], header[1], header[2], header[3],
        ])),
        width: u32::from(u16::from_le_bytes([header[4], header[5]])),
        height: u32::from(u16::from_le_bytes([header[6], header[7]])),
        keyframe: header[8] & 1 != 0,
        encrypted: false,
        payload: payload.to_vec(),
    };
    let mut encryptor = Encryptor::new(&KEY);
    if encrypt_video_packet(&mut encryptor, &mut packet, &[]).is_err() {
        assert!(payload.is_empty(), "non-empty packet failed to seal");
        return;
    }
    let original = packet.encode();
    let mut wire = original.clone();
    apply_edits(&mut wire, edits);
    let Ok(received) = VideoPacket::decode(&wire) else {
        return;
    };
    let opened = decrypt_video_packet(&mut Decryptor::new(&KEY), &received);
    if wire == original {
        assert_eq!(opened.expect("authentic packet opens"), payload);
    } else {
        assert!(opened.is_err(), "modified video packet authenticated");
    }
}

/// Host side of the pre-auth handshake: a viewer hello then a proof, both
/// length-prefixed JSON. Without the credential no proof may verify.
fn handshake(data: &[u8]) {
    let Ok((hello, used)) = decode_frame::<ClientHello>(data) else {
        let _ = decode_frame::<ServerHello>(data);
        let _ = decode_frame::<AuthProof>(data);
        return;
    };
    let server = KeyPair {
        public_key: vec![9; 32],
        secret_key: vec![7; 32],
    };
    let server_hello = ServerHello {
        version: HANDSHAKE_VERSION,
        pubkey: server.public_key_base64(),
        random: "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=".into(),
    };
    let _ = transcript(&hello, &server_hello);
    let Ok(secret) = server_session_secret(&server, &hello, &server_hello, b"fuzz-credential")
    else {
        return;
    };
    if let Ok((proof, _)) = decode_frame::<AuthProof>(&data[used..]) {
        assert!(
            !verify_client(&secret, &proof),
            "forged client proof verified"
        );
    }
}
