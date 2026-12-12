//! Integration tests for the public `lumina-crypto` E2EE surface.
//!
//! These exercise the crate the way an external consumer (the QUIC transport,
//! the relay/WebRTC path) does: an authenticated post-quantum hybrid
//! (`X25519` + `ML-KEM-768`) handshake yields a [`SessionSecret`], every
//! directional channel key derives identically on both endpoints, and the
//! ChaCha20-Poly1305 record layer round-trips while enforcing strict
//! anti-replay.

use lumina_crypto::{
    ClientHello, Decryptor, Encryptor, KeyPair, LABEL_AUTH, LABEL_CTRL_C2S, LABEL_CTRL_S2C,
    LABEL_VIDEO_S2C, PqKeyPair, SessionSecret, client_session_secret, handshake::transcript,
    server_hybrid_exchange,
};

const CREDENTIAL: &[u8] = b"integration-test-password";

fn handshake_secrets(credential: &[u8]) -> (SessionSecret, SessionSecret) {
    let client_kp = KeyPair::generate().expect("client keypair");
    let client_pq = PqKeyPair::generate().expect("client PQ keypair");
    let server_kp = KeyPair::generate().expect("server keypair");
    let client_hello = ClientHello::new(&client_kp, &client_pq).expect("client hello");
    let (server_hello, server_hybrid) =
        server_hybrid_exchange(&server_kp, &client_hello).expect("server hybrid exchange");
    let t = transcript(&client_hello, &server_hello).expect("transcript");
    let client_secret = client_session_secret(
        &client_kp,
        &client_pq,
        &client_hello,
        &server_hello,
        credential,
    )
    .expect("client secret");
    let server_secret = server_hybrid.session_secret(credential, &t);
    (client_secret, server_secret)
}

const ALL_CHANNELS: [(&str, &[u8]); 4] = [
    ("ctrl-c2s", LABEL_CTRL_C2S),
    ("ctrl-s2c", LABEL_CTRL_S2C),
    ("video-s2c", LABEL_VIDEO_S2C),
    ("auth", LABEL_AUTH),
];

#[test]
fn handshake_derives_matching_keys_for_every_channel() {
    let (client, server) = handshake_secrets(CREDENTIAL);

    for (name, label) in ALL_CHANNELS {
        let client_key = client.key(label);
        let server_key = server.key(label);
        assert_ne!(client_key, [0u8; 32], "{name} key must be non-zero");
        assert_eq!(
            client_key, server_key,
            "client and server must agree on the {name} key"
        );
    }

    let all = [
        client.key(LABEL_CTRL_C2S),
        client.key(LABEL_CTRL_S2C),
        client.key(LABEL_VIDEO_S2C),
        client.key(LABEL_AUTH),
    ];
    for i in 0..all.len() {
        for j in (i + 1)..all.len() {
            assert_ne!(all[i], all[j], "channels {i} and {j} must not share a key");
        }
    }
}

#[test]
fn wrong_credential_yields_keys_that_do_not_match() {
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

    let frames: Vec<Vec<u8>> = (0..4u32)
        .map(|i| (0..64u32).map(|j| ((i * 64 + j) & 0xff) as u8).collect())
        .collect();
    let mut records = Vec::new();
    for frame in &frames {
        let record = enc.encrypt(frame).expect("encrypt");
        assert!(
            records
                .iter()
                .all(|prev: &Vec<u8>| prev[..12] != record[..12]),
            "encryptor produced a duplicate nonce"
        );
        records.push(record);
    }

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
    assert_eq!(dec.decrypt_packet(&record).expect("first decrypt"), b"once");

    let replay = dec.decrypt_packet(&record);
    assert!(
        replay.is_err(),
        "a replayed record must be rejected, got: {replay:?}"
    );

    let next = enc.encrypt(b"twice").expect("encrypt next");
    assert_eq!(dec.decrypt_packet(&next).expect("decrypt next"), b"twice");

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
    let wrong_key = client.key(LABEL_CTRL_S2C);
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
