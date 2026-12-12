//! Lumina E2EE crypto primitives.
//!
//! Session keys are established by an authenticated post-quantum hybrid
//! (`X25519` + FIPS 203 `ML-KEM-768`) handshake ([`handshake`]), then every
//! control/video/audio channel is sealed with a per-stream ChaCha20-Poly1305
//! key derived from the [`SessionSecret`].

pub mod access_sas;
pub mod cipher;
pub mod handshake;
pub mod keys;
pub mod pq;
pub mod session;
pub mod vault;

#[cfg(test)]
mod web_vectors;

pub use cipher::{Decryptor, Encryptor, MIN_RECORD_LEN, Nonce};
pub use handshake::{
    AuthFailure, AuthProof, ClientHello, HANDSHAKE_RANDOM_LEN, HANDSHAKE_VERSION,
    HOST_SIGNATURE_CONTEXT, HandshakeBinding, ServerHello, client_proof, client_session_secret,
    client_session_secret_for, host_signature_message, server_hybrid_exchange, server_proof,
    verify_client, verify_server,
};
pub use keys::{
    EcdhSecret, HYBRID_COMBINER_CONTEXT, HybridSecret, KeyPair, LABEL_AUTH, LABEL_CTRL_C2S,
    LABEL_CTRL_S2C, LABEL_VIDEO_S2C, MOQ_SALT_MARKER, MOQ_SALT_PREFIX_LEN,
    MOQ_SESSION_SALT_CONTEXT, ROLE_CLIENT, ROLE_SERVER, SessionSecret, moq_salt_prefix,
    password_video_key, random_session_salt, salted_password_video_key, split_moq_salt_prefix,
};
pub use pq::{
    ML_KEM_768_CT_LEN, ML_KEM_768_EK_LEN, ML_KEM_768_SS_LEN, PqKeyPair, PqSharedSecret,
    pq_encapsulate,
};
pub use session::{
    cert_fingerprint, cert_fingerprint_hex, decrypt_video_packet, decrypt_video_packet_unordered,
    encrypt_video_packet, sha256,
};
