//! Host-certificate fingerprinting and thin video AEAD wrappers.
//!
//! NOTE: the old `session_key_from_cert` (key = SHA-256 of the *public* host
//! certificate) has been removed — it was derivable by the relay and any TLS
//! observer, so it provided no end-to-end confidentiality. Session keys now
//! come from the authenticated ECDHE handshake (see [`crate::handshake`]).

use ring::digest::{digest, SHA256};

use crate::{Decryptor, Encryptor};
use lumina_core::error::Result;

/// SHA-256 fingerprint of the host certificate (hex) for trust-on-first-use UI.
pub fn cert_fingerprint_hex(cert_der: &[u8]) -> String {
    let hash = digest(&SHA256, cert_der);
    hash.as_ref()
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect()
}

/// Encrypt a video payload with the session's host→viewer video channel.
pub fn encrypt_video_payload(encryptor: &mut Encryptor, plaintext: &[u8]) -> Result<Vec<u8>> {
    if plaintext.is_empty() {
        return Ok(Vec::new());
    }
    encryptor.encrypt(plaintext)
}

/// Decrypt a video payload produced by [`encrypt_video_payload`].
pub fn decrypt_video_payload(decryptor: &mut Decryptor, ciphertext: &[u8]) -> Result<Vec<u8>> {
    if ciphertext.is_empty() {
        return Ok(Vec::new());
    }
    decryptor.decrypt_packet(ciphertext)
}
