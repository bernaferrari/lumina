//! At-rest AEAD records: random nonce || ciphertext || authentication tag.
use chacha20poly1305::{
    aead::{Aead, Generate, KeyInit},
    ChaCha20Poly1305, Key, Nonce,
};
use lumina_core::error::{LuminaError, Result};

pub fn seal(key: &[u8], plaintext: &[u8]) -> Result<Vec<u8>> {
    let key = Key::try_from(key).map_err(|_| LuminaError::Crypto("Invalid vault key".into()))?;
    let nonce = Nonce::generate();
    let ciphertext = ChaCha20Poly1305::new(&key)
        .encrypt(&nonce, plaintext)
        .map_err(|_| LuminaError::Crypto("Could not seal credential".into()))?;
    Ok([nonce.as_slice(), ciphertext.as_slice()].concat())
}

pub fn open(key: &[u8], record: &[u8]) -> Result<Vec<u8>> {
    if record.len() < 28 {
        return Err(LuminaError::Crypto("Truncated credential".into()));
    }
    let key = Key::try_from(key).map_err(|_| LuminaError::Crypto("Invalid vault key".into()))?;
    let nonce =
        Nonce::try_from(&record[..12]).map_err(|_| LuminaError::Crypto("Invalid nonce".into()))?;
    ChaCha20Poly1305::new(&key)
        .decrypt(&nonce, &record[12..])
        .map_err(|_| LuminaError::Crypto("Credential authentication failed".into()))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn random_nonce_and_authentication_protect_records() {
        let a = seal(&[7; 32], b"credential").unwrap();
        let b = seal(&[7; 32], b"credential").unwrap();
        assert_ne!(a, b);
        assert_eq!(open(&[7; 32], &a).unwrap(), b"credential");
        assert!(open(&[8; 32], &a).is_err());
        let mut changed = a;
        changed[20] ^= 1;
        assert!(open(&[7; 32], &changed).is_err());
    }
}
