//! LuminaFlex E2EE crypto primitives.
//!
//! Session keys are established by an authenticated ephemeral X25519 ECDHE
//! handshake ([`handshake`]), then every control/video/audio channel is sealed
//! with a per-stream ChaCha20-Poly1305 key derived from the [`SessionSecret`].

pub mod cipher;
pub mod handshake;
pub mod keys;
pub mod session;

#[cfg(test)]
mod web_vectors;

pub use cipher::{Decryptor, Encryptor, Nonce, MIN_RECORD_LEN};
pub use handshake::{
    client_proof, client_session_secret, server_proof, server_session_secret, verify_client,
    verify_server, AuthFailure, AuthProof, ClientHello, ServerHello, HANDSHAKE_RANDOM_LEN,
    HANDSHAKE_VERSION,
};
pub use keys::{
    KeyPair, SessionSecret, LABEL_AUDIO_C2S, LABEL_AUDIO_S2C, LABEL_AUTH, LABEL_CTRL_C2S,
    LABEL_CTRL_S2C, LABEL_VIDEO_S2C, ROLE_CLIENT, ROLE_SERVER, password_video_key,
};
pub use session::{cert_fingerprint_hex, decrypt_video_payload, encrypt_video_payload};
