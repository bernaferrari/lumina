//! Host-certificate fingerprinting and thin video AEAD wrappers.
//!
//! NOTE: the old `session_key_from_cert` (key = SHA-256 of the *public* host
//! certificate) has been removed — it was derivable by the relay and any TLS
//! observer, so it provided no end-to-end confidentiality. Session keys now
//! come from the authenticated ECDHE handshake (see [`crate::handshake`]).

use ring::digest::{digest, SHA256};

use crate::{Decryptor, Encryptor};
use lumina_core::error::{LuminaError, Result};
use lumina_core::protocol::VideoPacket;

/// SHA-256 of `data`.
pub fn sha256(data: &[u8]) -> [u8; 32] {
    let mut hash = [0u8; 32];
    hash.copy_from_slice(digest(&SHA256, data).as_ref());
    hash
}

/// SHA-256 fingerprint of a certificate DER, the raw form of a 32-byte pin.
pub fn cert_fingerprint(cert_der: &[u8]) -> [u8; 32] {
    sha256(cert_der)
}

/// SHA-256 fingerprint of the host certificate (hex) for trust-on-first-use UI.
pub fn cert_fingerprint_hex(cert_der: &[u8]) -> String {
    let hash = digest(&SHA256, cert_der);
    hash.as_ref()
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect()
}

/// Seal pixels with the complete canonical wire header. Optional MoQ salt stays
/// outside ciphertext but is included in the authenticated wire payload length.
pub fn encrypt_video_packet(
    encryptor: &mut Encryptor,
    packet: &mut VideoPacket,
    prefix: &[u8],
) -> Result<()> {
    if packet.payload.is_empty() {
        return Err(LuminaError::Crypto("empty encoded video packet".into()));
    }
    let wire_len = packet
        .payload
        .len()
        .checked_add(28)
        .and_then(|len| len.checked_add(prefix.len()))
        .ok_or_else(|| LuminaError::Crypto("video length overflow".into()))?;
    packet.encrypted = true;
    let aad = packet.authenticated_header(wire_len)?;
    let record = encryptor.encrypt_with_aad(&packet.payload, &aad)?;
    packet.payload = Vec::with_capacity(wire_len);
    packet.payload.extend_from_slice(prefix);
    packet.payload.extend_from_slice(&record);
    Ok(())
}

pub fn decrypt_video_packet(decryptor: &mut Decryptor, packet: &VideoPacket) -> Result<Vec<u8>> {
    if !packet.encrypted || packet.payload.len() < 29 {
        return Err(LuminaError::Crypto("authenticated video required".into()));
    }
    decryptor.decrypt_packet_with_aad(
        &packet.payload,
        &packet.authenticated_header(packet.payload.len())?,
    )
}

/// MoQ may reorder access units; retain its existing unordered record policy
/// while authenticating the complete header before the decoder sees it.
pub fn decrypt_video_packet_unordered(
    decryptor: &Decryptor,
    packet: &VideoPacket,
    prefix_len: usize,
) -> Result<Vec<u8>> {
    let record = packet
        .payload
        .get(prefix_len..)
        .filter(|record| record.len() >= 29)
        .ok_or_else(|| LuminaError::Crypto("authenticated video required".into()))?;
    if !packet.encrypted {
        return Err(LuminaError::Crypto("authenticated video required".into()));
    }
    decryptor.decrypt_packet_unchecked_with_aad(
        record,
        &packet.authenticated_header(packet.payload.len())?,
    )
}

#[cfg(test)]
mod video_metadata_tests {
    use super::*;
    #[test]
    fn video_header_tamper_does_not_consume_authentication_sequence() {
        let mut encoder = Encryptor::new(&[7; 32]);
        let mut packet = VideoPacket {
            width: 1920,
            height: 1080,
            timestamp_us: 47,
            keyframe: true,
            encrypted: false,
            payload: vec![1, 2, 3],
        };
        encrypt_video_packet(&mut encoder, &mut packet, &[]).unwrap();
        let mut decoder = Decryptor::new(&[7; 32]);
        for field in 0..4 {
            let mut forged = packet.clone();
            match field {
                0 => forged.width += 1,
                1 => forged.height += 1,
                2 => forged.timestamp_us += 1,
                _ => forged.keyframe = false,
            }
            assert!(decrypt_video_packet(&mut decoder, &forged).is_err());
        }
        assert_eq!(
            decrypt_video_packet(&mut decoder, &packet).unwrap(),
            [1, 2, 3]
        );
        assert!(decrypt_video_packet(&mut decoder, &packet).is_err());
        let mut plaintext = packet.clone();
        plaintext.encrypted = false;
        assert!(decrypt_video_packet(&mut decoder, &plaintext).is_err());
    }
}
