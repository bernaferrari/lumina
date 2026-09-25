//! At-rest credential AEAD (ChaCha20-Poly1305) with a fresh random nonce.
//!
//! This is the single source of truth for sealing credential blobs persisted at
//! rest (SQLDelight rows and the JSON config file). The Kotlin side
//! (`CredentialCipher`, dependency-inverted from `domain`) routes here instead of
//! duplicating the construction across `javax.crypto` AES-GCM (JVM) and
//! CommonCrypto (iOS). The device-bound key is supplied by the caller — only the
//! AEAD lives here.
//!
//! Wire record: `nonce(12) || ciphertext + tag(16)`. Every [`secret_seal`] draws
//! a cryptographically random 12-byte nonce, so sealing the same value twice
//! never repeats a (key, nonce) pair. This is deliberately distinct from the
//! counter-based [`lumina_crypto::cipher::Encryptor`], which is safe only because
//! every transport channel derives a fresh unique key.

use crate::errors::LuminaFfiError;
use chacha20poly1305::{
    aead::{Aead, Generate, KeyInit},
    ChaCha20Poly1305, Key, Nonce,
};

/// Required key length: a raw 256-bit device-bound key (see Kotlin `DeviceKey`).
const KEY_LEN: usize = 32;
/// XChaCha/ChaCha20-Poly1305 nonce length.
const NONCE_LEN: usize = 12;
/// Poly1305 authentication tag length.
const TAG_LEN: usize = 16;

/// Seal `plaintext` under the 32-byte `key`, returning
/// `nonce(12) || ciphertext + tag(16)`.
///
/// Each call mints a fresh random nonce, so sealing the same plaintext twice
/// yields distinct ciphertexts and never reuses a (key, nonce) pair.
#[uniffi::export]
pub fn secret_seal(key: Vec<u8>, plaintext: Vec<u8>) -> Result<Vec<u8>, LuminaFfiError> {
    if key.len() != KEY_LEN {
        return Err(LuminaFfiError::Crypto);
    }
    let cipher = ChaCha20Poly1305::new(&Key::try_from(&key).expect("key length checked"));
    // Nonce::generate samples the ambient OS RNG — a unique 96-bit nonce per record.
    let nonce = Nonce::generate();
    let sealed = cipher
        .encrypt(&nonce, plaintext.as_ref())
        .map_err(|_| LuminaFfiError::Crypto)?;
    let mut out = Vec::with_capacity(NONCE_LEN + sealed.len());
    out.extend_from_slice(&nonce);
    out.extend_from_slice(&sealed);
    Ok(out)
}

/// Open a blob produced by [`secret_seal`]: `nonce(12) || ciphertext + tag(16)`.
///
/// Returns [`LuminaFfiError::Crypto`] on a bad key, a truncated blob, or any
/// authentication-tag mismatch (tampering / wrong key). The Kotlin wrapper turns
/// that into `null` so callers can fall back to a migration / plaintext path.
#[uniffi::export]
pub fn secret_open(key: Vec<u8>, ciphertext: Vec<u8>) -> Result<Vec<u8>, LuminaFfiError> {
    if key.len() != KEY_LEN || ciphertext.len() < NONCE_LEN + TAG_LEN {
        return Err(LuminaFfiError::Crypto);
    }
    let cipher = ChaCha20Poly1305::new(&Key::try_from(&key).expect("key length checked"));
    let nonce = Nonce::try_from(&ciphertext[..NONCE_LEN]).expect("nonce length checked");
    cipher
        .decrypt(&nonce, &ciphertext[NONCE_LEN..])
        .map_err(|_| LuminaFfiError::Crypto)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn devkey() -> Vec<u8> {
        let mut key = [0u8; KEY_LEN];
        for (i, b) in key.iter_mut().enumerate() {
            *b = i as u8;
        }
        key.to_vec()
    }

    #[test]
    fn seal_open_round_trips() {
        let key = devkey();
        let sealed = secret_seal(key.clone(), b"vnc-p@ss".to_vec()).unwrap();
        assert!(sealed.len() > NONCE_LEN + TAG_LEN);
        assert_eq!(secret_open(key, sealed).unwrap(), b"vnc-p@ss".to_vec());
    }

    #[test]
    fn each_seal_uses_a_fresh_random_nonce() {
        let key = devkey();
        let a = secret_seal(key.clone(), b"same".to_vec()).unwrap();
        let b = secret_seal(key, b"same".to_vec()).unwrap();
        // Distinct nonces → distinct ciphertexts for identical plaintext.
        assert_ne!(a, b);
        assert_ne!(&a[..NONCE_LEN], &b[..NONCE_LEN]);
    }

    #[test]
    fn rejects_bad_key_length() {
        assert!(matches!(
            secret_seal(vec![0; 16], b"x".to_vec()),
            Err(LuminaFfiError::Crypto)
        ));
    }

    #[test]
    fn tampered_ciphertext_fails_authentication() {
        let key = devkey();
        let mut sealed = secret_seal(key.clone(), b"real-secret".to_vec()).unwrap();
        // Flip a byte in the ciphertext body (past the nonce).
        let mid = NONCE_LEN + (sealed.len() - NONCE_LEN) / 2;
        sealed[mid] ^= 0x01;
        assert!(matches!(
            secret_open(key, sealed),
            Err(LuminaFfiError::Crypto)
        ));
    }

    #[test]
    fn wrong_key_fails_authentication() {
        let sealed = secret_seal(devkey(), b"secret".to_vec()).unwrap();
        let wrong = vec![0xff; KEY_LEN];
        assert!(matches!(
            secret_open(wrong, sealed),
            Err(LuminaFfiError::Crypto)
        ));
    }

    #[test]
    fn empty_plaintext_round_trips() {
        let key = devkey();
        let sealed = secret_seal(key.clone(), Vec::new()).unwrap();
        // nonce + 16-byte tag only.
        assert_eq!(sealed.len(), NONCE_LEN + TAG_LEN);
        assert!(secret_open(key, sealed).unwrap().is_empty());
    }
}
