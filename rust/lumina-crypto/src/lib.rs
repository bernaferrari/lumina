//! Lumina E2EE crypto primitives.
//!
//! Session keys are established by an authenticated ephemeral X25519 ECDHE
//! handshake ([`handshake`]), then every control/video/audio channel is sealed
//! with a per-stream ChaCha20-Poly1305 key derived from the [`SessionSecret`].

pub mod access_sas;
pub mod cipher;
pub mod handshake;
pub mod keys;
pub mod session;
pub mod vault;

#[cfg(test)]
mod web_vectors;

pub use cipher::{Decryptor, Encryptor, Nonce, MIN_RECORD_LEN};
pub use handshake::{
    client_proof, client_session_secret, client_session_secret_for, host_signature_message,
    server_proof, server_session_secret, server_session_secret_for, verify_client, verify_server,
    AuthFailure, AuthProof, ClientHello, HandshakeBinding, ServerHello, HANDSHAKE_RANDOM_LEN,
    HANDSHAKE_VERSION, HANDSHAKE_VERSION_BOUND, HOST_SIGNATURE_CONTEXT,
};
pub use keys::{
    moq_salt_prefix, password_video_key, random_session_salt, salted_password_video_key,
    split_moq_salt_prefix, KeyPair, SessionSecret, LABEL_AUDIO_C2S, LABEL_AUDIO_S2C, LABEL_AUTH,
    LABEL_CTRL_C2S, LABEL_CTRL_S2C, LABEL_VIDEO_S2C, MOQ_SALT_MARKER, MOQ_SALT_PREFIX_LEN,
    MOQ_SESSION_SALT_CONTEXT, ROLE_CLIENT, ROLE_SERVER,
};
pub use session::{
    cert_fingerprint, cert_fingerprint_hex, decrypt_video_packet, decrypt_video_packet_unordered,
    encrypt_video_packet,
};
