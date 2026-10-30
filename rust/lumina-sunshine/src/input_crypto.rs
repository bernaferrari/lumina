//! Sunshine's legacy input envelope is encrypted even with unencrypted video.
//! Wire contract: Sunshine src/stream.cpp IDX_INPUT_DATA handler, src/crypto.cpp
//! gcm_t, and src/nvhttp.cpp make_launch_session. No client implementation copied.
use crate::Error;
use aes_gcm::{AeadInOut, AesGcm, KeyInit, aead::consts::U16, aes::Aes128};

type InputGcm = AesGcm<Aes128, U16>;

pub(crate) struct InputCipher {
    cipher: InputGcm,
    iv: [u8; 16],
}

impl InputCipher {
    pub(crate) fn new(key: &[u8; 16], key_id: i32) -> Self {
        let mut iv = [0; 16];
        iv[..4].copy_from_slice(&key_id.to_be_bytes());
        Self {
            cipher: InputGcm::new(key.into()),
            iv,
        }
    }

    /// The core encoder returns type:u16 + NV_INPUT_HEADER + body. Only the NV
    /// packet is encrypted; the host expects tag BEFORE ciphertext, and a BE
    /// length after the unencrypted control type (there is no u16 length here).
    pub(crate) fn seal(&mut self, input: &[u8]) -> Result<Vec<u8>, Error> {
        if input.len() < 10 || input[..2] != 0x0206u16.to_le_bytes() {
            return Err(Error::Protocol("invalid input envelope".into()));
        }
        let mut ciphertext = input[2..].to_vec();
        let tag = self
            .cipher
            .encrypt_inout_detached((&self.iv).into(), b"", ciphertext.as_mut_slice().into())
            .map_err(|_| Error::Protocol("input encryption failed".into()))?;
        let tagged_len = tag.len() + ciphertext.len();
        let mut packet = Vec::with_capacity(6 + tagged_len);
        packet.extend_from_slice(&0x0206u16.to_le_bytes());
        packet.extend_from_slice(&(tagged_len as u32).to_be_bytes());
        packet.extend_from_slice(&tag);
        packet.extend_from_slice(&ciphertext);
        // This chaining rule is part of the legacy protocol. Modern full
        // control/media encryption is a separate negotiated capability.
        if tagged_len >= 32 {
            self.iv.copy_from_slice(&packet[packet.len() - 16..]);
        }
        Ok(packet)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use starfire_core::input::{MouseButton, mouse_button, mouse_move_abs};

    #[test]
    fn encrypted_input_matches_host_tag_prefix_and_iv_chaining() {
        let key = [0x53; 16];
        let mut sender = InputCipher::new(&key, 0x01020304);
        let cipher = InputGcm::new((&key).into());
        let mut host_iv = [0; 16];
        host_iv[..4].copy_from_slice(&[1, 2, 3, 4]);
        for plain in [
            mouse_move_abs(100, 200, 1280, 720),
            mouse_button(MouseButton::Left, true),
            mouse_button(MouseButton::Left, false),
        ] {
            let wire = sender.seal(&plain).unwrap();
            assert_eq!(&wire[..2], &[6, 2]);
            assert_eq!(
                u32::from_be_bytes(wire[2..6].try_into().unwrap()) as usize,
                wire.len() - 6
            );
            let mut decrypted = wire[22..].to_vec();
            let tag = <aes_gcm::aead::Tag<AesGcm<Aes128, U16>>>::try_from(&wire[6..22]).unwrap();
            cipher
                .decrypt_inout_detached(
                    (&host_iv).into(),
                    b"",
                    decrypted.as_mut_slice().into(),
                    &tag,
                )
                .unwrap();
            assert_eq!(decrypted, plain[2..]);
            if wire.len() - 6 >= 32 {
                host_iv.copy_from_slice(&wire[wire.len() - 16..]);
            }
            assert_eq!(host_iv, sender.iv);
        }
    }

    #[test]
    fn invalid_envelope_is_rejected_before_encryption() {
        let mut cipher = InputCipher::new(&[0; 16], 0);
        assert!(cipher.seal(&[0; 9]).is_err());
        assert!(cipher.seal(&[0; 20]).is_err());
    }
}
