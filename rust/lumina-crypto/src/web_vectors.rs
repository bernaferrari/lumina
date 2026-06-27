#[cfg(test)]
mod tests {
    use serde::Deserialize;

    use crate::{Decryptor, Encryptor};

    #[derive(Deserialize)]
    struct ParityVector {
        plaintext: String,
    }

    /// Locks the on-wire AEAD record format shared with the browser viewer
    /// (`app/web/src/crypto.js`): record = nonce(12) || ciphertext+tag, with
    /// nonce = 4 zero bytes || u64 little-endian counter (counter 0 here).
    #[test]
    fn record_format_roundtrip() {
        let raw = include_str!("../../../shared/test-vectors/e2ee.json");
        let vector: ParityVector = serde_json::from_str(raw).expect("parse parity vector");
        let plaintext = vector.plaintext.as_bytes();
        let key = [0x42u8; 32];

        let mut encryptor = Encryptor::new(&key);
        let record = encryptor.encrypt(plaintext).expect("encrypt");

        // Counter-0 nonce layout (4 zero bytes || 8 zero bytes).
        assert_eq!(&record[..12], &[0u8; 12]);
        // 12-byte nonce + plaintext len + 16-byte Poly1305 tag.
        assert_eq!(record.len(), 12 + plaintext.len() + 16);

        let mut decryptor = Decryptor::new(&key);
        let decoded = decryptor.decrypt_packet(&record).expect("decrypt");
        assert_eq!(decoded, plaintext);
    }
}
