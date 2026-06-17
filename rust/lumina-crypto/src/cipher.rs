use chacha20poly1305::{
    ChaCha20Poly1305, Key,
    aead::{Aead, KeyInit},
};
use lumina_core::error::{LuminaError, Result};

pub type Nonce = [u8; 12];

#[derive(Clone)]
pub struct Encryptor {
    cipher: ChaCha20Poly1305,
    nonce_counter: u64,
}

impl Encryptor {
    pub fn new(key: &[u8; 32]) -> Self {
        Self {
            cipher: ChaCha20Poly1305::new(Key::from_slice(key)),
            nonce_counter: 0,
        }
    }

    pub fn encrypt(&mut self, plaintext: &[u8]) -> Result<Vec<u8>> {
        let nonce = self.next_nonce();
        let ciphertext = self
            .cipher
            .encrypt(chacha20poly1305::Nonce::from_slice(&nonce), plaintext)
            .map_err(|e| LuminaError::Crypto(e.to_string()))?;
        let mut out = Vec::with_capacity(nonce.len() + ciphertext.len());
        out.extend_from_slice(&nonce);
        out.extend_from_slice(&ciphertext);
        Ok(out)
    }

    fn next_nonce(&mut self) -> Nonce {
        let mut nonce = [0u8; 12];
        nonce[4..].copy_from_slice(&self.nonce_counter.to_le_bytes());
        self.nonce_counter += 1;
        nonce
    }
}

#[derive(Clone)]
pub struct Decryptor {
    cipher: ChaCha20Poly1305,
}

impl Decryptor {
    pub fn new(key: &[u8; 32]) -> Self {
        Self {
            cipher: ChaCha20Poly1305::new(Key::from_slice(key)),
        }
    }

    pub fn decrypt(&self, nonce: &Nonce, ciphertext: &[u8]) -> Result<Vec<u8>> {
        self.cipher
            .decrypt(chacha20poly1305::Nonce::from_slice(nonce), ciphertext)
            .map_err(|e| LuminaError::Crypto(e.to_string()))
    }

    /// Decrypt a blob produced by [Encryptor::encrypt] (12-byte nonce prefix + ciphertext).
    pub fn decrypt_packet(&self, blob: &[u8]) -> Result<Vec<u8>> {
        if blob.len() < 13 {
            return Err(LuminaError::Crypto("ciphertext too short".into()));
        }
        let (nonce_bytes, ciphertext) = blob.split_at(12);
        let mut nonce = [0u8; 12];
        nonce.copy_from_slice(nonce_bytes);
        self.decrypt(&nonce, ciphertext)
    }
}