//! At-rest AEAD records: random nonce || ciphertext || authentication tag.
use chacha20poly1305::{
    ChaCha20Poly1305, Key, Nonce,
    aead::{Aead, Generate, KeyInit, Payload},
};
use lumina_core::error::{LuminaError, Result};
use ring::rand::{SecureRandom, SystemRandom};

pub fn seal(key: &[u8], plaintext: &[u8]) -> Result<Vec<u8>> {
    seal_with_aad(key, &[], plaintext)
}

pub fn open(key: &[u8], record: &[u8]) -> Result<Vec<u8>> {
    open_with_aad(key, &[], record)
}

/// Seal `plaintext`, authenticating `aad` (for example a versioned record
/// header naming the key) without encrypting it.
pub fn seal_with_aad(key: &[u8], aad: &[u8], plaintext: &[u8]) -> Result<Vec<u8>> {
    let key = Key::try_from(key).map_err(|_| LuminaError::Crypto("Invalid vault key".into()))?;
    let nonce = Nonce::generate();
    let ciphertext = ChaCha20Poly1305::new(&key)
        .encrypt(
            &nonce,
            Payload {
                msg: plaintext,
                aad,
            },
        )
        .map_err(|_| LuminaError::Crypto("Could not seal credential".into()))?;
    Ok([nonce.as_slice(), ciphertext.as_slice()].concat())
}

pub fn open_with_aad(key: &[u8], aad: &[u8], record: &[u8]) -> Result<Vec<u8>> {
    if record.len() < 28 {
        return Err(LuminaError::Crypto("Truncated credential".into()));
    }
    let key = Key::try_from(key).map_err(|_| LuminaError::Crypto("Invalid vault key".into()))?;
    let nonce =
        Nonce::try_from(&record[..12]).map_err(|_| LuminaError::Crypto("Invalid nonce".into()))?;
    ChaCha20Poly1305::new(&key)
        .decrypt(
            &nonce,
            Payload {
                msg: &record[12..],
                aad,
            },
        )
        .map_err(|_| LuminaError::Crypto("Credential authentication failed".into()))
}

/// A fresh 256-bit vault key from the system CSPRNG.
pub fn generate_key() -> Result<[u8; 32]> {
    let mut key = [0u8; 32];
    SystemRandom::new()
        .fill(&mut key)
        .map_err(|_| LuminaError::Crypto("failed to generate vault key".into()))?;
    Ok(key)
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

    #[test]
    fn associated_data_is_authenticated() {
        let record = seal_with_aad(&[7; 32], b"header:v3:file:abc", b"state").unwrap();
        assert_eq!(
            open_with_aad(&[7; 32], b"header:v3:file:abc", &record).unwrap(),
            b"state"
        );
        // A record cannot be re-labelled to claim a different key or format.
        assert!(open_with_aad(&[7; 32], b"header:v3:file:abd", &record).is_err());
        assert!(open(&[7; 32], &record).is_err());
    }

    #[test]
    fn generated_keys_are_distinct() {
        assert_ne!(generate_key().unwrap(), generate_key().unwrap());
    }
}
