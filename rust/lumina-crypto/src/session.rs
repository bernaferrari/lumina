use ring::digest::{digest, SHA256};

use crate::{Decryptor, Encryptor};

/// SHA-256 fingerprint of the host certificate (hex, for trust-on-first-use UI).
pub fn cert_fingerprint_hex(cert_der: &[u8]) -> String {
    let hash = digest(&SHA256, cert_der);
    hash.as_ref()
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect()
}

/// Derive a symmetric session key from the trusted host certificate (LAN trust model).
pub fn session_key_from_cert(cert_der: &[u8]) -> [u8; 32] {
    let hash = digest(&SHA256, cert_der);
    let mut key = [0u8; 32];
    key.copy_from_slice(&hash.as_ref()[..32]);
    key
}

pub fn encrypt_video_payload(
    encryptor: &mut Encryptor,
    plaintext: &[u8],
) -> lumina_core::error::Result<Vec<u8>> {
    if plaintext.is_empty() {
        return Ok(Vec::new());
    }
    encryptor
        .encrypt(plaintext)
        .map_err(|error| lumina_core::error::LuminaError::Crypto(error.to_string()))
}

pub fn decrypt_video_payload(
    decryptor: &Decryptor,
    ciphertext: &[u8],
) -> lumina_core::error::Result<Vec<u8>> {
    if ciphertext.is_empty() {
        return Ok(Vec::new());
    }
    decryptor
        .decrypt_packet(ciphertext)
        .map_err(|error| lumina_core::error::LuminaError::Crypto(error.to_string()))
}