#[cfg(test)]
mod tests {
    use crate::{session_key_from_cert, Decryptor, Encryptor};

    /// Vectors consumed by app/web/test/crypto.test.mjs (keep in sync).
    #[test]
    fn web_e2ee_roundtrip_vector() {
        let cert_der = b"LuminaFlex-test-host-cert";
        let session_key = session_key_from_cert(cert_der);
        let plaintext = b"av1-frame-payload";

        let mut encryptor = Encryptor::new(&session_key);
        let blob = encryptor.encrypt(plaintext).expect("encrypt");
        let decryptor = Decryptor::new(&session_key);
        let decoded = decryptor.decrypt_packet(&blob).expect("decrypt");

        assert_eq!(decoded, plaintext);
        assert_eq!(
            session_key,
            [
                0x7b, 0x71, 0xf4, 0xca, 0x28, 0x57, 0xd7, 0x02, 0xfd, 0x33, 0xa9, 0xec, 0xcd, 0xb8,
                0x48, 0x0d, 0x3a, 0xb7, 0x02, 0x3a, 0xe6, 0x71, 0xa7, 0x63, 0xdd, 0xc2, 0x21, 0x41,
                0x24, 0x9b, 0x0e, 0x7c,
            ],
        );
    }
}