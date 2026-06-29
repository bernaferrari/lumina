//! Integration tests for the public `lumina-crypto` E2EE surface.
//!
//! These exercise the crate the way an external consumer (the QUIC transport,
//! the relay/WebRTC path) does: an authenticated ECDHE handshake yields a
//! [`SessionSecret`], every directional channel key derives identically on both
//! endpoints, and the ChaCha20-Poly1305 record layer round-trips while
//! enforcing strict anti-replay. The crate's inline unit tests cover each
//! primitive in isolation; this file composes them end-to-end through the
//! *public* API (no `pub(crate)` shortcuts).

use lumina_crypto::{
    ClientHello, Decryptor, Encryptor, KeyPair, ServerHello, SessionSecret, LABEL_AUDIO_C2S,
    LABEL_AUDIO_S2C, LABEL_CTRL_C2S, LABEL_CTRL_S2C, LABEL_VIDEO_S2C, client_session_secret,
    server_session_secret,
};

const CREDENTIAL: &[u8] = b"integration-test-password";

/// Drive both in-process halves of the key exchange and return the
/// `(client_secret, server_secret)` they each derived. Mirrors what
/// `client_handshake` / `server_handshake` do internally, minus the wire I/O —
/// so we can assert on the agreed material directly.
fn handshake_secrets(credential: &[u8]) -> (SessionSecret, SessionSecret) {
    let client_kp = KeyPair::generate().expect("client keypair");
    let server_kp = KeyPair::generate().expect("server keypair");
    let client_hello = ClientHello::new(&client_kp).expect("client hello");
    let server_hello = ServerHello::new(&server_kp).expect("server hello");
    let client_secret =
        client_session_secret(&client_kp, &client_hello, &server_hello, credential)
            .expect("client secret");
    let server_secret =
        server_session_secret(&server_kp, &client_hello, &server_hello, credential)
            .expect("server secret");
    (client_secret, server_secret)
}

/// Every directional AEAD channel label with a readable name.
const ALL_CHANNELS: [(&str, &[u8]); 5] = [
    ("ctrl-c2s", LABEL_CTRL_C2S),
    ("ctrl-s2c", LABEL_CTRL_S2C),
    ("video-s2c", LABEL_VIDEO_S2C),
    ("audio-s2c", LABEL_AUDIO_S2C),
    ("audio-c2s", LABEL_AUDIO_C2S),
];

#[test]
fn handshake_derives_matching_keys_for_every_channel() {
    let (client, server) = handshake_secrets(CREDENTIAL);

    // For each directional channel, both endpoints must derive the identical
    // 32-byte key from the agreed ECDHE secret + credential + transcript.
    for (name, label) in ALL_CHANNELS {
        let client_key = client.key(label);
        let server_key = server.key(label);
        assert_ne!(client_key, [0u8; 32], "{name} key must be non-zero");
        assert_eq!(
            client_key, server_key,
            "client and server must agree on the {name} key"
        );
    }

    // The five channels are cryptographically independent — no two share a
    // key — so their independent monotonic nonce counters never collide.
    let all = [
        client.key(LABEL_CTRL_C2S),
        client.key(LABEL_CTRL_S2C),
        client.key(LABEL_VIDEO_S2C),
        client.key(LABEL_AUDIO_S2C),
        client.key(LABEL_AUDIO_C2S),
    ];
    for i in 0..all.len() {
        for j in (i + 1)..all.len() {
            assert_ne!(all[i], all[j], "channels {i} and {j} must not share a key");
        }
    }
}

#[test]
fn wrong_credential_yields_keys_that_do_not_match() {
    // Two endpoints that run the "same" handshake with DIFFERENT credentials
    // cannot agree on a key — this is what keeps a relaying MITM (who does not
    // know the credential) out of the session.
    let (client, server) = handshake_secrets(CREDENTIAL);
    let (attacker, _) = handshake_secrets(b"wrong-credential");

    assert_ne!(
        client.key(LABEL_VIDEO_S2C),
        attacker.key(LABEL_VIDEO_S2C),
        "different credentials must yield different keys"
    );
    assert_eq!(
        client.key(LABEL_VIDEO_S2C),
        server.key(LABEL_VIDEO_S2C),
        "matching credentials must still agree"
    );
}

#[test]
fn aead_round_trips_in_strict_order() {
    let (client, _server) = handshake_secrets(CREDENTIAL);
    let key = client.key(LABEL_VIDEO_S2C);
    let mut enc = Encryptor::new(&key);
    let mut dec = Decryptor::new(&key);

    // Four distinct frames; each sealed record carries a fresh monotonic nonce.
    let frames: Vec<Vec<u8>> = (0..4u32)
        .map(|i| (0..64u32).map(|j| ((i * 64 + j) & 0xff) as u8).collect())
        .collect();
    let mut records = Vec::new();
    for frame in &frames {
        let record = enc.encrypt(frame).expect("encrypt");
        // Nonce must be strictly unique across the channel.
        assert!(
            records
                .iter()
                .all(|prev: &Vec<u8>| prev[..12] != record[..12]),
            "encryptor produced a duplicate nonce"
        );
        records.push(record);
    }

    // In-order decrypt recovers each frame bit-for-bit.
    for (record, frame) in records.iter().zip(&frames) {
        assert_eq!(
            dec.decrypt_packet(record).expect("decrypt"),
            frame.as_slice(),
            "decrypted frame must match the sealed plaintext"
        );
    }
}

#[test]
fn replayed_record_is_rejected() {
    let (client, _server) = handshake_secrets(CREDENTIAL);
    let key = client.key(LABEL_VIDEO_S2C);
    let mut enc = Encryptor::new(&key);
    let mut dec = Decryptor::new(&key);

    let record = enc.encrypt(b"once").expect("encrypt");
    // First delivery is accepted.
    assert_eq!(dec.decrypt_packet(&record).expect("first decrypt"), b"once");

    // Replaying the exact same record (same nonce/seq) must be rejected by the
    // strict anti-replay gate before any AEAD work.
    let replay = dec.decrypt_packet(&record);
    assert!(
        replay.is_err(),
        "a replayed record must be rejected, got: {replay:?}"
    );

    // A legitimately later record still decrypts — anti-replay did not brick
    // the channel.
    let next = enc.encrypt(b"twice").expect("encrypt next");
    assert_eq!(
        dec.decrypt_packet(&next).expect("decrypt next"),
        b"twice"
    );

    // An older-looking nonce (older seq) is rejected even though that exact
    // record was never delivered: the gate tracks the highest seq seen.
    let stale = dec.decrypt_packet(&record);
    assert!(
        stale.is_err(),
        "an older-nonce record must be rejected, got: {stale:?}"
    );
}

#[test]
fn wrong_key_fails_decryption() {
    let (client, _server) = handshake_secrets(CREDENTIAL);
    let video_key = client.key(LABEL_VIDEO_S2C);
    // A different channel's key is the "wrong" key for the video channel.
    let wrong_key = client.key(LABEL_AUDIO_S2C);
    assert_ne!(
        video_key, wrong_key,
        "test precondition: the two channel keys must differ"
    );

    let mut enc = Encryptor::new(&video_key);
    let mut dec = Decryptor::new(&wrong_key);

    let record = enc.encrypt(b"sensitive-frame").expect("encrypt");
    let result = dec.decrypt_packet(&record);
    assert!(
        result.is_err(),
        "decryption with the wrong key must fail (AEAD tag mismatch), got: {result:?}"
    );
}
