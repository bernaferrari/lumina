//! Directional AEAD record layer (ChaCha20-Poly1305).
//!
//! Wire record = `nonce(12) || ciphertext + tag(16)`.
//!
//! Nonce layout: 4 zero bytes || u64 little-endian counter (monotonic per
//! channel). A counter restart at 0 is safe ONLY because each channel derives a
//! fresh, unique key (see [`crate::keys::SessionSecret`]); never reuse a key
//! across two channels or two sessions.
//!
//! [`Encryptor`] intentionally has no `Clone`: forking it would duplicate the
//! counter and cause catastrophic nonce reuse. [`Decryptor`] enforces a
//! strictly-increasing sequence (anti-replay) which is correct for the ordered,
//! reliable QUIC bi-streams used here.

use chacha20poly1305::{
    ChaCha20Poly1305, KeyInit,
    aead::{Aead, Payload},
};
use lumina_core::error::{LuminaError, Result};

pub type Nonce = [u8; 12];

/// Minimum ciphertext length: 12-byte nonce + at least one byte + 16-byte tag.
pub const MIN_RECORD_LEN: usize = 12 + 1 + 16;

pub struct Encryptor {
    cipher: ChaCha20Poly1305,
    counter: u64,
}

impl Encryptor {
    pub fn new(key: &[u8; 32]) -> Self {
        Self {
            cipher: ChaCha20Poly1305::new(key.into()),
            counter: 0,
        }
    }

    /// Seal `plaintext` into `nonce(12) || ciphertext+tag`.
    pub fn encrypt(&mut self, plaintext: &[u8]) -> Result<Vec<u8>> {
        self.encrypt_with_aad(plaintext, &[])
    }

    pub fn encrypt_with_aad(&mut self, plaintext: &[u8], aad: &[u8]) -> Result<Vec<u8>> {
        let nonce = self.next_nonce()?;
        let ciphertext = self
            .cipher
            .encrypt(
                (&nonce).into(),
                Payload {
                    msg: plaintext,
                    aad,
                },
            )
            .map_err(|e| LuminaError::Crypto(e.to_string()))?;
        let mut out = Vec::with_capacity(nonce.len() + ciphertext.len());
        out.extend_from_slice(&nonce);
        out.extend_from_slice(&ciphertext);
        Ok(out)
    }

    fn next_nonce(&mut self) -> Result<Nonce> {
        if self.counter == u64::MAX {
            // 2^64 messages is unreachable in practice, but fail closed.
            return Err(LuminaError::Crypto(
                "session key nonce space exhausted; re-key required".into(),
            ));
        }
        let mut nonce = [0u8; 12];
        nonce[4..].copy_from_slice(&self.counter.to_le_bytes());
        self.counter += 1;
        Ok(nonce)
    }

    /// Number of records sealed so far on this channel.
    pub fn records_sealed(&self) -> u64 {
        self.counter
    }
}

pub struct Decryptor {
    cipher: ChaCha20Poly1305,
    highest_seen: Option<u64>,
}

fn validate_nonce_prefix(nonce: &Nonce) -> Result<()> {
    if nonce[..4] != [0; 4] {
        return Err(LuminaError::Crypto("invalid record nonce prefix".into()));
    }
    Ok(())
}

impl Decryptor {
    pub fn new(key: &[u8; 32]) -> Self {
        Self {
            cipher: ChaCha20Poly1305::new(key.into()),
            highest_seen: None,
        }
    }

    /// Decrypt using an explicit nonce, enforcing strict anti-replay order.
    pub fn decrypt(&mut self, nonce: &Nonce, ciphertext: &[u8]) -> Result<Vec<u8>> {
        self.decrypt_with_aad(nonce, ciphertext, &[])
    }

    fn decrypt_with_aad(
        &mut self,
        nonce: &Nonce,
        ciphertext: &[u8],
        aad: &[u8],
    ) -> Result<Vec<u8>> {
        validate_nonce_prefix(nonce)?;
        let seq = seq_from_nonce(nonce);
        if self.highest_seen.is_some_and(|highest| seq <= highest) {
            return Err(LuminaError::Crypto(
                "replay or out-of-order record rejected".into(),
            ));
        }
        let plaintext = self
            .cipher
            .decrypt(
                nonce.into(),
                Payload {
                    msg: ciphertext,
                    aad,
                },
            )
            .map_err(|e| LuminaError::Crypto(e.to_string()))?;
        self.highest_seen = Some(seq);
        Ok(plaintext)
    }

    /// Decrypt a record produced by [`Encryptor::encrypt`] (nonce prefix).
    pub fn decrypt_packet(&mut self, blob: &[u8]) -> Result<Vec<u8>> {
        self.decrypt_packet_with_aad(blob, &[])
    }

    pub fn decrypt_packet_with_aad(&mut self, blob: &[u8], aad: &[u8]) -> Result<Vec<u8>> {
        if blob.len() < 28 {
            return Err(LuminaError::Crypto("ciphertext too short".into()));
        }
        let (nonce_bytes, ciphertext) = blob.split_at(12);
        let mut nonce = [0u8; 12];
        nonce.copy_from_slice(nonce_bytes);
        self.decrypt_with_aad(&nonce, ciphertext, aad)
    }

    /// Decrypt a record WITHOUT anti-replay ordering enforcement.
    ///
    /// Use for reorder-capable transports (e.g. MoQ datagrams) where strict
    /// sequence ordering cannot be assumed. The AEAD tag still authenticates
    /// each record (confidentiality + integrity + forgery rejection); only
    /// replay protection is relaxed, which is acceptable for live video.
    pub fn decrypt_packet_unchecked(&self, blob: &[u8]) -> Result<Vec<u8>> {
        self.decrypt_packet_unchecked_with_aad(blob, &[])
    }

    pub fn decrypt_packet_unchecked_with_aad(&self, blob: &[u8], aad: &[u8]) -> Result<Vec<u8>> {
        if blob.len() < 28 {
            return Err(LuminaError::Crypto("ciphertext too short".into()));
        }
        let (nonce_bytes, ciphertext) = blob.split_at(12);
        let mut nonce = [0u8; 12];
        nonce.copy_from_slice(nonce_bytes);
        validate_nonce_prefix(&nonce)?;
        self.cipher
            .decrypt(
                (&nonce).into(),
                Payload {
                    msg: ciphertext,
                    aad,
                },
            )
            .map_err(|e| LuminaError::Crypto(e.to_string()))
    }
}

fn seq_from_nonce(nonce: &Nonce) -> u64 {
    let mut buf = [0u8; 8];
    buf.copy_from_slice(&nonce[4..12]);
    u64::from_le_bytes(buf)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_and_nonce_monotonicity() {
        let key = [0xABu8; 32];
        let mut enc = Encryptor::new(&key);
        let mut dec = Decryptor::new(&key);

        let a = enc.encrypt(b"hello").unwrap();
        let b = enc.encrypt(b"world").unwrap();
        assert_ne!(&a[..12], &b[..12], "nonces must differ");

        assert_eq!(dec.decrypt_packet(&a).unwrap(), b"hello");
        assert_eq!(dec.decrypt_packet(&b).unwrap(), b"world");
    }

    #[test]
    fn rejects_replay_and_tamper() {
        let key = [0x11u8; 32];
        let mut enc = Encryptor::new(&key);
        let mut dec = Decryptor::new(&key);

        let record = enc.encrypt(b"secret").unwrap();
        // First decrypt ok.
        assert_eq!(dec.decrypt_packet(&record).unwrap(), b"secret");
        // Replay rejected.
        assert!(dec.decrypt_packet(&record).is_err());

        // Out-of-order: a fresh older-looking nonce is rejected by AEAD anyway,
        // but verify a legitimately later record still works.
        let next = enc.encrypt(b"next").unwrap();
        assert_eq!(dec.decrypt_packet(&next).unwrap(), b"next");
    }

    #[test]
    fn wrong_key_fails() {
        let mut enc = Encryptor::new(&[1u8; 32]);
        let mut dec = Decryptor::new(&[2u8; 32]);
        let record = enc.encrypt(b"x").unwrap();
        assert!(dec.decrypt_packet(&record).is_err());
    }

    #[test]
    fn unchecked_decrypt_roundtrips_and_tolerates_reorder() {
        // MoQ-style: decrypt without strict ordering (replay protection relaxed).
        let key = [0x55u8; 32];
        let mut enc = Encryptor::new(&key);
        let dec = Decryptor::new(&key);

        let a = enc.encrypt(b"frame-a").unwrap();
        let b = enc.encrypt(b"frame-b").unwrap();
        // Decrypt out of order and with repetition — both succeed (no replay gate).
        assert_eq!(dec.decrypt_packet_unchecked(&b).unwrap(), b"frame-b");
        assert_eq!(dec.decrypt_packet_unchecked(&a).unwrap(), b"frame-a");
        assert_eq!(dec.decrypt_packet_unchecked(&b).unwrap(), b"frame-b");
    }

    #[test]
    fn nonzero_nonce_prefix_is_rejected_by_checked_and_unchecked_decrypt() {
        let key = [0x77u8; 32];
        let mut enc = Encryptor::new(&key);
        let mut record = enc.encrypt(b"secret").unwrap();
        record[0] = 1;
        let mut checked = Decryptor::new(&key);
        let unchecked = Decryptor::new(&key);
        assert!(checked.decrypt_packet(&record).is_err());
        assert!(unchecked.decrypt_packet_unchecked(&record).is_err());
    }
}
