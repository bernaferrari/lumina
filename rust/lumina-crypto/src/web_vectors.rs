#[cfg(test)]
mod tests {
    use serde::Deserialize;

    use crate::{session_key_from_cert, Decryptor, Encryptor};

    #[derive(Deserialize)]
    struct E2eeVectors {
        cert_der: String,
        expected_session_key: Vec<u8>,
        plaintext: String,
    }

    /// Vectors from shared/test-vectors/e2ee.json (keep in sync).
    #[test]
    fn web_e2ee_roundtrip_vector() {
        let raw = include_str!("../../../shared/test-vectors/e2ee.json");
        let vectors: E2eeVectors = serde_json::from_str(raw).expect("parse e2ee vectors");
        let cert_der = vectors.cert_der.as_bytes();
        let session_key = session_key_from_cert(cert_der);
        let plaintext = vectors.plaintext.as_bytes();

        let mut encryptor = Encryptor::new(&session_key);
        let blob = encryptor.encrypt(plaintext).expect("encrypt");
        let decryptor = Decryptor::new(&session_key);
        let decoded = decryptor.decrypt_packet(&blob).expect("decrypt");

        assert_eq!(decoded, plaintext);
        assert_eq!(session_key, vectors.expected_session_key.as_slice());
    }
}