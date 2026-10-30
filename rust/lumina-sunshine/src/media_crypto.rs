//! Sunshine's RI-key media/control cryptography.
//!
//! The wire formats here intentionally follow the pinned Sunshine server
//! implementation rather than the unrelated Lumina E2EE record format:
//! control v2 is AES-128-GCM, video is AES-128-GCM per FEC shard, and audio is
//! AES-128-CBC with PKCS#7 padding. The RI key is obtained only from the
//! certificate-authenticated launch response.

use aes::Aes128;
use aes_gcm::{
    AesGcm,
    aead::{AeadInOut, KeyInit, Tag, consts::U12, consts::U16},
};
use cbc::cipher::{BlockModeDecrypt, KeyIvInit, block_padding::Pkcs7};
use std::collections::{HashSet, VecDeque};

use crate::Error;

type SunshineGcm = AesGcm<Aes128, U12, U16>;
type Aes128CbcDec = cbc::Decryptor<Aes128>;

const CONTROL_HEADER_LEN: usize = 4;
const CONTROL_ENVELOPE_HEADER_LEN: usize = 8;
const GCM_TAG_LEN: usize = 16;
pub(crate) const VIDEO_PREFIX_LEN: usize = 32;
const MAX_CONTROL_PACKET: usize = u16::MAX as usize + 4;
const MAX_VIDEO_DATAGRAM: usize = 2048;
const MAX_AUDIO_CIPHERTEXT: usize = 1400;
const MAX_SEEN_VIDEO_NONCES: usize = 8192;

/// Sunshine's encrypted control envelope, with `CC` (client → host) nonces.
pub(crate) struct ControlCipher {
    cipher: SunshineGcm,
    next_send_seq: u32,
    highest_received_seq: Option<u32>,
}

impl ControlCipher {
    pub(crate) fn new(key: &[u8; 16]) -> Self {
        Self {
            cipher: SunshineGcm::new(key.into()),
            next_send_seq: 0,
            highest_received_seq: None,
        }
    }

    pub(crate) fn seal(&mut self, plaintext: &[u8]) -> Result<Vec<u8>, Error> {
        validate_control_plaintext(plaintext)?;
        if self.next_send_seq == u32::MAX {
            return Err(Error::Protocol(
                "Sunshine control sequence space exhausted; restart required".into(),
            ));
        }
        let seq = self.next_send_seq;
        self.next_send_seq += 1;
        let nonce = control_nonce(seq, b"CC");
        let mut ciphertext = plaintext.to_vec();
        let tag = self
            .cipher
            .encrypt_inout_detached((&nonce).into(), b"", ciphertext.as_mut_slice().into())
            .map_err(|_| Error::Protocol("Sunshine control encryption failed".into()))?;
        let length = 4usize
            .checked_add(GCM_TAG_LEN)
            .and_then(|n| n.checked_add(ciphertext.len()))
            .ok_or_else(|| Error::Protocol("Sunshine control envelope length overflow".into()))?;
        if length > u16::MAX as usize {
            return Err(Error::Protocol(
                "Sunshine control envelope is too large".into(),
            ));
        }

        let mut packet =
            Vec::with_capacity(CONTROL_ENVELOPE_HEADER_LEN + GCM_TAG_LEN + ciphertext.len());
        packet.extend_from_slice(&0x0001u16.to_le_bytes());
        packet.extend_from_slice(&(length as u16).to_le_bytes());
        packet.extend_from_slice(&seq.to_le_bytes());
        packet.extend_from_slice(&tag);
        packet.extend_from_slice(&ciphertext);
        Ok(packet)
    }

    pub(crate) fn open(&mut self, packet: &[u8]) -> Result<Vec<u8>, Error> {
        if packet.len() > MAX_CONTROL_PACKET
            || packet.len() < CONTROL_ENVELOPE_HEADER_LEN + GCM_TAG_LEN + CONTROL_HEADER_LEN
        {
            return Err(Error::Protocol(
                "Sunshine control envelope is truncated".into(),
            ));
        }
        let header_type = u16::from_le_bytes([packet[0], packet[1]]);
        if header_type != 1 {
            return Err(Error::Protocol(
                "Sunshine control packet is not encrypted v2".into(),
            ));
        }
        let declared = usize::from(u16::from_le_bytes([packet[2], packet[3]]));
        if declared != packet.len() - 4 || declared < 4 + GCM_TAG_LEN + CONTROL_HEADER_LEN {
            return Err(Error::Protocol(
                "Sunshine control envelope length is invalid".into(),
            ));
        }
        let seq = u32::from_le_bytes(packet[4..8].try_into().expect("bounded control header"));
        if self
            .highest_received_seq
            .is_some_and(|highest| seq <= highest)
        {
            return Err(Error::Protocol(
                "Sunshine control replay or reordering rejected".into(),
            ));
        }
        let nonce = control_nonce(seq, b"HC");
        let mut plaintext = packet[8 + GCM_TAG_LEN..].to_vec();
        let tag = Tag::<SunshineGcm>::try_from(&packet[8..8 + GCM_TAG_LEN])
            .expect("control packet length checked above");
        self.cipher
            .decrypt_inout_detached((&nonce).into(), b"", plaintext.as_mut_slice().into(), &tag)
            .map_err(|_| Error::Protocol("Sunshine control authentication failed".into()))?;
        validate_control_plaintext(&plaintext)?;
        self.highest_received_seq = Some(seq);
        Ok(plaintext)
    }
}

fn control_nonce(seq: u32, direction: &[u8; 2]) -> [u8; 12] {
    let mut nonce = [0u8; 12];
    nonce[..4].copy_from_slice(&seq.to_le_bytes());
    nonce[10..].copy_from_slice(direction);
    nonce
}

/// Adapt Starfire's legacy type + NV packet to control v2's four-byte
/// header. Sunshine removes that header before passing the NV packet onward.
pub(crate) fn control_input_packet(input: &[u8]) -> Result<Vec<u8>, Error> {
    if input.len() < 10 || input[..2] != 0x0206u16.to_le_bytes() {
        return Err(Error::Protocol("invalid input envelope".into()));
    }
    let payload_len = input.len() - 2;
    let control_len = u16::try_from(payload_len)
        .map_err(|_| Error::Protocol("Sunshine input payload is too large".into()))?;
    let mut packet = Vec::with_capacity(input.len() + 2);
    packet.extend_from_slice(&input[..2]);
    packet.extend_from_slice(&control_len.to_le_bytes());
    packet.extend_from_slice(&input[2..]);
    validate_control_plaintext(&packet)?;
    Ok(packet)
}

fn validate_control_plaintext(plaintext: &[u8]) -> Result<(), Error> {
    if plaintext.len() < CONTROL_HEADER_LEN {
        return Err(Error::Protocol(
            "Sunshine control payload is truncated".into(),
        ));
    }
    let payload_len = usize::from(u16::from_le_bytes([plaintext[2], plaintext[3]]));
    if payload_len != plaintext.len() - CONTROL_HEADER_LEN {
        return Err(Error::Protocol(
            "Sunshine control payload length is invalid".into(),
        ));
    }
    let packet_type = u16::from_le_bytes([plaintext[0], plaintext[1]]);
    if packet_type == 0x0206 {
        if payload_len < 8 {
            return Err(Error::Protocol(
                "Sunshine input payload is truncated".into(),
            ));
        }
        let nv_len =
            u32::from_be_bytes(plaintext[4..8].try_into().expect("bounded input header")) as usize;
        if nv_len != payload_len - 4 {
            return Err(Error::Protocol(
                "Sunshine input payload length is invalid".into(),
            ));
        }
    }
    Ok(())
}

/// Decrypts Sunshine's per-shard encrypted video packet.
pub(crate) struct VideoDecryptor {
    cipher: SunshineGcm,
    seen_nonces: HashSet<[u8; 12]>,
    nonce_order: VecDeque<[u8; 12]>,
}

impl VideoDecryptor {
    pub(crate) fn new(key: &[u8; 16]) -> Self {
        Self {
            cipher: SunshineGcm::new(key.into()),
            seen_nonces: HashSet::new(),
            nonce_order: VecDeque::new(),
        }
    }

    pub(crate) fn open(&mut self, packet: &[u8]) -> Result<Vec<u8>, Error> {
        if packet.len() < VIDEO_PREFIX_LEN + 1 || packet.len() > MAX_VIDEO_DATAGRAM {
            return Err(Error::Protocol(
                "encrypted Sunshine video datagram is invalid".into(),
            ));
        }
        let mut nonce = [0u8; 12];
        nonce.copy_from_slice(&packet[..12]);
        if nonce[11] != b'V' || self.seen_nonces.contains(&nonce) {
            return Err(Error::Protocol(
                "encrypted Sunshine video replay rejected".into(),
            ));
        }
        let tag =
            Tag::<SunshineGcm>::try_from(&packet[16..VIDEO_PREFIX_LEN]).expect("prefix length");
        let mut plaintext = packet[VIDEO_PREFIX_LEN..].to_vec();
        self.cipher
            .decrypt_inout_detached((&nonce).into(), b"", plaintext.as_mut_slice().into(), &tag)
            .map_err(|_| {
                Error::Protocol("encrypted Sunshine video authentication failed".into())
            })?;
        self.seen_nonces.insert(nonce);
        self.nonce_order.push_back(nonce);
        if self.nonce_order.len() > MAX_SEEN_VIDEO_NONCES
            && let Some(old) = self.nonce_order.pop_front()
        {
            self.seen_nonces.remove(&old);
        }
        Ok(plaintext)
    }
}

/// Sunshine audio encryption is AES-CBC with PKCS#7 padding, not AEAD. The
/// surrounding authenticated pairing and control stream remain mandatory, but
/// CBC cannot provide tamper authentication; callers must not treat successful
/// padding as proof that an audio packet came from the host.
pub(crate) struct AudioDecryptor {
    key: [u8; 16],
    base_key_id: u32,
}

impl AudioDecryptor {
    pub(crate) fn new(key: &[u8; 16], key_id: i32) -> Self {
        Self {
            key: *key,
            base_key_id: u32::from_be_bytes(key_id.to_be_bytes()),
        }
    }

    pub(crate) fn open(&self, sequence: u16, ciphertext: &[u8]) -> Result<Vec<u8>, Error> {
        if ciphertext.is_empty()
            || ciphertext.len() > MAX_AUDIO_CIPHERTEXT
            || !ciphertext.len().is_multiple_of(16)
        {
            return Err(Error::Protocol(
                "encrypted Sunshine audio packet is invalid".into(),
            ));
        }
        let mut iv = [0u8; 16];
        let counter = self.base_key_id.wrapping_add(u32::from(sequence));
        iv[..4].copy_from_slice(&counter.to_be_bytes());
        let mut plaintext = ciphertext.to_vec();
        let plaintext = Aes128CbcDec::new((&self.key).into(), (&iv).into())
            .decrypt_padded::<Pkcs7>(&mut plaintext)
            .map_err(|_| {
                Error::Protocol("encrypted Sunshine audio authentication failed".into())
            })?;
        Ok(plaintext.to_vec())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use aes::cipher::{BlockModeEncrypt, KeyIvInit, block_padding::Pkcs7};
    use starfire_core::input::{MouseButton, key, mouse_button, mouse_move_abs, mouse_move_rel};

    type Aes128CbcEnc = cbc::Encryptor<Aes128>;

    fn control_plaintext() -> Vec<u8> {
        vec![0x02, 0x03, 0x00, 0x00]
    }

    fn encrypted_control_packet(
        key: &[u8; 16],
        seq: u32,
        direction: &[u8; 2],
        plaintext: &[u8],
    ) -> Vec<u8> {
        let nonce = control_nonce(seq, direction);
        let cipher = SunshineGcm::new(key.into());
        let mut ciphertext = plaintext.to_vec();
        let tag = cipher
            .encrypt_inout_detached((&nonce).into(), b"", ciphertext.as_mut_slice().into())
            .unwrap();
        let length = 4 + GCM_TAG_LEN + ciphertext.len();
        let mut packet = vec![1, 0, length as u8, (length >> 8) as u8];
        packet.extend_from_slice(&seq.to_le_bytes());
        packet.extend_from_slice(&tag);
        packet.extend_from_slice(&ciphertext);
        packet
    }

    #[test]
    fn control_v2_roundtrip_replay_and_direction() {
        let key = [0x42; 16];
        let mut sender = ControlCipher::new(&key);
        let client_packet = sender.seal(&control_plaintext()).unwrap();
        assert_eq!(&client_packet[..2], &[1, 0]);
        // A client-originated envelope is not accepted as host-originated.
        let mut receiver = ControlCipher::new(&key);
        assert!(receiver.open(&client_packet).is_err());

        let host_packet = encrypted_control_packet(&key, 0, b"HC", &control_plaintext());
        assert_eq!(receiver.open(&host_packet).unwrap(), control_plaintext());
        assert!(
            receiver.open(&host_packet).is_err(),
            "replay must be rejected"
        );
    }

    #[test]
    fn encrypted_input_preserves_nv_header_after_sunshine_strips_control_header() {
        // Installed Sunshine commit 14ffa6fd strips FOUR decrypted bytes
        // before input::passthrough, including the u16 control payload length.
        let key_bytes = [0x24; 16];
        let cipher = SunshineGcm::new((&key_bytes).into());
        let mut sender = ControlCipher::new(&key_bytes);
        for raw_input in [
            mouse_button(MouseButton::Left, true),
            mouse_button(MouseButton::Left, false),
            mouse_move_abs(100, 200, 1280, 720),
            mouse_move_rel(10, -5),
            key(0x5B, 0, true),
            key(0x0D, 0, false),
            crate::encode_text_input("é").unwrap(),
        ] {
            let plaintext = control_input_packet(&raw_input).unwrap();
            let packet = sender.seal(&plaintext).unwrap();
            let seq = u32::from_le_bytes(packet[4..8].try_into().unwrap());
            let nonce = control_nonce(seq, b"CC");
            let mut decrypted = packet[24..].to_vec();
            let tag = Tag::<SunshineGcm>::try_from(&packet[8..24]).unwrap();
            cipher
                .decrypt_inout_detached((&nonce).into(), b"", decrypted.as_mut_slice().into(), &tag)
                .unwrap();
            assert_eq!(&decrypted[4..], &raw_input[2..]);
            assert_eq!(
                u16::from_le_bytes(decrypted[2..4].try_into().unwrap()) as usize,
                decrypted.len() - 4
            );
        }
    }

    #[test]
    fn control_v2_rejects_legacy_or_malformed_input_framing() {
        let raw = mouse_button(MouseButton::Left, true);
        assert!(ControlCipher::new(&[0; 16]).seal(&raw).is_err());
        assert!(control_input_packet(&[0; 9]).is_err());
        let mut malformed = control_input_packet(&raw).unwrap();
        malformed[7] ^= 1;
        assert!(ControlCipher::new(&[0; 16]).seal(&malformed).is_err());
    }

    #[test]
    fn control_v2_rejects_tamper_wrong_host_replay_and_bad_lengths() {
        // Construct a host-direction packet using the same wire contract.
        let packet = encrypted_control_packet(&[0x10; 16], 0, b"HC", &control_plaintext());
        let mut receiver = ControlCipher::new(&[0x10; 16]);
        assert_eq!(receiver.open(&packet).unwrap(), control_plaintext());
        assert!(receiver.open(&packet).is_err());

        let mut tampered = packet.clone();
        *tampered.last_mut().unwrap() ^= 1;
        assert!(ControlCipher::new(&[0x10; 16]).open(&tampered).is_err());
        assert!(ControlCipher::new(&[0x11; 16]).open(&packet).is_err());
        let mut malformed = packet;
        malformed[2..4].copy_from_slice(&u16::MAX.to_le_bytes());
        assert!(ControlCipher::new(&[0x10; 16]).open(&malformed).is_err());
    }

    fn encrypted_video_packet(key: &[u8; 16], seq: u64, plaintext: &[u8]) -> Vec<u8> {
        let mut nonce = [0u8; 12];
        nonce[..8].copy_from_slice(&seq.to_le_bytes());
        nonce[11] = b'V';
        let cipher = SunshineGcm::new(key.into());
        let mut ciphertext = plaintext.to_vec();
        let tag = cipher
            .encrypt_inout_detached((&nonce).into(), b"", ciphertext.as_mut_slice().into())
            .unwrap();
        let mut packet = Vec::new();
        packet.extend_from_slice(&nonce);
        packet.extend_from_slice(&7u32.to_le_bytes());
        packet.extend_from_slice(&tag);
        packet.extend_from_slice(&ciphertext);
        packet
    }

    #[test]
    fn video_gcm_rejects_replay_tamper_and_wrong_host() {
        let key = [0x23; 16];
        let packet = encrypted_video_packet(&key, 1, &[0x80, 0x01, 0x02]);
        let mut decryptor = VideoDecryptor::new(&key);
        assert_eq!(decryptor.open(&packet).unwrap(), &[0x80, 0x01, 0x02]);
        assert!(decryptor.open(&packet).is_err());

        let mut tampered = encrypted_video_packet(&key, 2, &[0x80, 0x03]);
        *tampered.last_mut().unwrap() ^= 1;
        assert!(VideoDecryptor::new(&key).open(&tampered).is_err());
        assert!(VideoDecryptor::new(&[0x24; 16]).open(&packet).is_err());
    }

    #[test]
    fn audio_cbc_uses_rikey_id_and_rejects_wrong_key_or_tamper_padding() {
        let key = [0x31; 16];
        let key_id = 0x01020304i32;
        let mut iv = [0u8; 16];
        iv[..4].copy_from_slice(&key_id.to_be_bytes());
        let mut ciphertext = vec![0u8; 32];
        ciphertext[..5].copy_from_slice(b"opus!");
        let len = Aes128CbcEnc::new((&key).into(), (&iv).into())
            .encrypt_padded::<Pkcs7>(&mut ciphertext, 5)
            .unwrap()
            .len();
        ciphertext.truncate(len);
        let decryptor = AudioDecryptor::new(&key, key_id);
        assert_eq!(decryptor.open(0, &ciphertext).unwrap(), b"opus!");

        let mut tampered = ciphertext.clone();
        *tampered.last_mut().unwrap() ^= 1;
        assert!(
            AudioDecryptor::new(&key, key_id)
                .open(0, &tampered)
                .is_err()
        );
        assert!(
            AudioDecryptor::new(&[0x32; 16], key_id)
                .open(0, &ciphertext)
                .is_err()
        );
    }
}
