//! One negotiated envelope for large desktop replies. Compression precedes
//! AEAD sealing; expansion happens only after authentication and stays bounded.
//! Input, audio, credentials, clipboard and file records are never compressed.
use std::io::Write;

use lumina_core::control::{
    ControlMessage, MAX_CONTROL_PAYLOAD_BYTES, MSG_COMPANION_RESPONSE,
    MSG_COMPANION_RESPONSE_DEFLATE,
};
use lumina_core::error::{LuminaError, Result};

pub(crate) const MIN_COMPRESS_BYTES: usize = 32 * 1024;

pub(crate) fn encode(message: &ControlMessage, negotiated: bool) -> Result<Vec<u8>> {
    if message.payload.len() > MAX_CONTROL_PAYLOAD_BYTES
        || message.kind == MSG_COMPANION_RESPONSE_DEFLATE
    {
        return Err(LuminaError::Transport(
            "invalid outbound control payload".into(),
        ));
    }
    if !negotiated
        || message.kind != MSG_COMPANION_RESPONSE
        || message.payload.len() < MIN_COMPRESS_BYTES
    {
        return Ok(message.encode());
    }
    let mut encoder = flate2::write::ZlibEncoder::new(Vec::new(), flate2::Compression::fast());
    encoder
        .write_all(&message.payload)
        .map_err(|_| LuminaError::Transport("desktop reply compression failed".into()))?;
    let payload = encoder
        .finish()
        .map_err(|_| LuminaError::Transport("desktop reply compression failed".into()))?;
    // Keep incompressible replies in their ordinary shape. A small saving is
    // insufficient to justify client expansion work on every metadata poll.
    if payload.len() > message.payload.len() - message.payload.len() / 8 {
        return Ok(message.encode());
    }
    let mut envelope = (message.payload.len() as u32).to_le_bytes().to_vec();
    envelope.extend_from_slice(&payload);
    Ok(ControlMessage {
        kind: MSG_COMPANION_RESPONSE_DEFLATE,
        payload: envelope,
    }
    .encode())
}

pub(crate) fn decode(encoded: &[u8], negotiated: bool) -> Result<ControlMessage> {
    let message = ControlMessage::decode(encoded)?;
    if message.kind != MSG_COMPANION_RESPONSE_DEFLATE {
        return Ok(message);
    }
    if !negotiated {
        return Err(LuminaError::Transport(
            "unnegotiated compressed desktop reply".into(),
        ));
    }
    let (length, compressed) = message
        .payload
        .split_at_checked(4)
        .ok_or_else(|| LuminaError::Transport("invalid compressed desktop reply".into()))?;
    let length = u32::from_le_bytes([length[0], length[1], length[2], length[3]]) as usize;
    if length > MAX_CONTROL_PAYLOAD_BYTES {
        return Err(LuminaError::Transport(
            "compressed desktop reply expansion exceeds its limit".into(),
        ));
    }
    // One byte of spare output detects dishonest declared lengths. Requiring
    // StreamEnd verifies the footer too: truncated zlib must not look successful.
    let mut payload = vec![0; length + 1];
    let mut decoder = flate2::Decompress::new(true);
    let status = decoder
        .decompress(compressed, &mut payload, flate2::FlushDecompress::Finish)
        .map_err(|_| LuminaError::Transport("invalid compressed desktop reply".into()))?;
    if status != flate2::Status::StreamEnd
        || decoder.total_out() != length as u64
        || decoder.total_in() != compressed.len() as u64
    {
        return Err(LuminaError::Transport(
            "compressed desktop reply exceeds its bounded record".into(),
        ));
    }
    payload.truncate(length);
    Ok(ControlMessage {
        kind: MSG_COMPANION_RESPONSE,
        payload,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn reply(payload: Vec<u8>) -> ControlMessage {
        ControlMessage {
            kind: MSG_COMPANION_RESPONSE,
            payload,
        }
    }

    #[test]
    fn large_reply_round_trips_only_after_negotiation() {
        let original = reply(br#"{"menu":"a repetitive desktop catalog"}"#.repeat(16_000));
        let encoded = encode(&original, true).unwrap();
        assert!(encoded.len() < original.payload.len() / 4);
        assert_eq!(decode(&encoded, true).unwrap(), original);
        assert!(decode(&encoded, false).is_err());
        assert_eq!(encode(&original, false).unwrap(), original.encode());
    }

    #[test]
    fn small_and_non_reply_records_keep_their_wire_shape() {
        for kind in [
            MSG_COMPANION_RESPONSE,
            lumina_core::control::MSG_INPUT,
            lumina_core::control::MSG_CLIPBOARD,
            lumina_core::control::MSG_AUDIO_FRAME,
            lumina_core::control::MSG_FILE_CHUNK,
        ] {
            let original = ControlMessage {
                kind,
                payload: vec![
                    0;
                    if kind == MSG_COMPANION_RESPONSE {
                        100
                    } else {
                        50_000
                    }
                ],
            };
            assert_eq!(encode(&original, true).unwrap(), original.encode());
        }
    }

    #[test]
    fn bounded_expansion_rejects_bombs_corruption_and_trailing_data() {
        let encoded = encode(&reply(vec![0; MAX_CONTROL_PAYLOAD_BYTES]), true).unwrap();
        assert_eq!(
            decode(&encoded, true).unwrap().payload.len(),
            MAX_CONTROL_PAYLOAD_BYTES
        );
        let mut envelope = ControlMessage::decode(&encoded).unwrap();
        envelope.payload.pop();
        assert!(decode(&envelope.encode(), true).is_err());
        envelope = ControlMessage::decode(&encoded).unwrap();
        envelope.payload.push(0);
        assert!(decode(&envelope.encode(), true).is_err());
        envelope.payload = b"not zlib".to_vec();
        assert!(decode(&envelope.encode(), true).is_err());
        let mut encoder = flate2::write::ZlibEncoder::new(Vec::new(), flate2::Compression::fast());
        encoder
            .write_all(&vec![0; MAX_CONTROL_PAYLOAD_BYTES + 1])
            .unwrap();
        envelope.payload = (MAX_CONTROL_PAYLOAD_BYTES as u32).to_le_bytes().to_vec();
        envelope
            .payload
            .extend_from_slice(&encoder.finish().unwrap());
        assert!(decode(&envelope.encode(), true).is_err());
        assert!(encode(&reply(vec![0; MAX_CONTROL_PAYLOAD_BYTES + 1]), true).is_err());
        assert!(encode(&envelope, true).is_err());
    }
}
