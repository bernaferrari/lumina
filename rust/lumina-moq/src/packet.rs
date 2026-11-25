use bytes::Bytes;
use lumina_core::protocol::VideoPacket;

pub fn encode_packet(packet: &VideoPacket) -> Bytes {
    Bytes::from(packet.encode())
}

pub fn decode_packet(frame: Bytes) -> lumina_core::error::Result<VideoPacket> {
    VideoPacket::decode(&frame)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn video_packet_roundtrip_through_moq_framing() {
        let original = VideoPacket {
            timestamp_us: 1_234_567,
            width: 1280,
            height: 720,
            keyframe: true,
            encrypted: false,
            payload: vec![0xde, 0xad, 0xbe, 0xef],
        };
        let wire = encode_packet(&original);
        let decoded = decode_packet(wire).expect("decode");
        assert_eq!(decoded.timestamp_us, original.timestamp_us);
        assert_eq!(decoded.width, original.width);
        assert_eq!(decoded.height, original.height);
        assert_eq!(decoded.keyframe, original.keyframe);
        assert_eq!(decoded.encrypted, original.encrypted);
        assert_eq!(decoded.payload, original.payload);
    }

    #[test]
    fn round_trips_delta_encrypted_empty_and_4k_packets() {
        let cases = [
            VideoPacket {
                timestamp_us: 0,
                width: 3840,
                height: 2160,
                keyframe: false,
                encrypted: true,
                payload: vec![0xAA; 1024],
            },
            VideoPacket {
                timestamp_us: u64::MAX,
                width: 1,
                height: 1,
                keyframe: true,
                encrypted: true,
                payload: Vec::new(),
            },
            VideoPacket {
                timestamp_us: 99_999,
                width: 2560,
                height: 1440,
                keyframe: false,
                encrypted: false,
                payload: vec![0x00, 0x00, 0x00, 0x01, 0x41],
            },
        ];
        for original in cases {
            let wire = encode_packet(&original);
            let decoded = decode_packet(wire).expect("valid packet must decode");
            assert_eq!(decoded.timestamp_us, original.timestamp_us);
            assert_eq!(decoded.width, original.width);
            assert_eq!(decoded.height, original.height);
            assert_eq!(decoded.keyframe, original.keyframe);
            assert_eq!(decoded.encrypted, original.encrypted);
            assert_eq!(decoded.payload, original.payload);
        }
    }

    #[test]
    fn decode_packet_rejects_short_bad_magic_and_reserved_flag_bits() {
        assert!(decode_packet(Bytes::new()).is_err());
        assert!(decode_packet(Bytes::from(vec![0u8; 24])).is_err());

        let valid = encode_packet(&VideoPacket {
            timestamp_us: 42,
            width: 1920,
            height: 1080,
            keyframe: true,
            encrypted: true,
            payload: vec![1, 2, 3, 4],
        });

        let mut bad_magic = valid.to_vec();
        bad_magic[3] ^= 0x01;
        assert!(decode_packet(Bytes::from(bad_magic)).is_err());

        for bad_flag in [0x04u8, 0x08, 0x10, 0x80, 0xFF] {
            let mut tampered = valid.to_vec();
            tampered[4] |= bad_flag;
            assert!(
                decode_packet(Bytes::from(tampered)).is_err(),
                "reserved flag bit {bad_flag:#x} must be rejected"
            );
        }
    }

    #[test]
    fn decode_packet_rejects_truncated_trailing_and_oversized_payloads() {
        let wire = encode_packet(&VideoPacket {
            timestamp_us: 10,
            width: 640,
            height: 480,
            keyframe: false,
            encrypted: false,
            payload: vec![9; 16],
        });

        // Truncated by 1 byte
        assert!(decode_packet(wire.slice(..wire.len() - 1)).is_err());

        // Trailing 1 byte
        let mut with_trailing = wire.to_vec();
        with_trailing.push(0x00);
        assert!(decode_packet(Bytes::from(with_trailing)).is_err());

        // Declared payload exceeding MAX_VIDEO_PAYLOAD_BYTES
        let mut oversized = wire.slice(..25).to_vec();
        let over_limit = (lumina_core::protocol::MAX_VIDEO_PAYLOAD_BYTES as u32) + 1;
        oversized[21..25].copy_from_slice(&over_limit.to_le_bytes());
        assert!(decode_packet(Bytes::from(oversized)).is_err());

        let mut max_u32 = wire.slice(..25).to_vec();
        max_u32[21..25].copy_from_slice(&u32::MAX.to_le_bytes());
        assert!(decode_packet(Bytes::from(max_u32)).is_err());
    }

    #[test]
    fn authenticated_header_matches_wire_prefix_and_enforces_payload_bounds() {
        let packet = VideoPacket {
            timestamp_us: 0x0102_0304_0506_0708,
            width: 1920,
            height: 1080,
            keyframe: true,
            encrypted: true,
            payload: vec![0x11; 32],
        };
        let wire = encode_packet(&packet);
        let aad = packet
            .authenticated_header(packet.payload.len())
            .expect("aad");
        assert_eq!(&wire[..25], &aad);

        // Changing any authenticated metadata field must alter the AAD header.
        let mut mutated = packet.clone();
        mutated.timestamp_us += 1;
        assert_ne!(mutated.authenticated_header(32).unwrap(), aad);

        let mut mutated = packet.clone();
        mutated.width += 1;
        assert_ne!(mutated.authenticated_header(32).unwrap(), aad);

        let mut mutated = packet.clone();
        mutated.height += 1;
        assert_ne!(mutated.authenticated_header(32).unwrap(), aad);

        let mut mutated = packet.clone();
        mutated.keyframe = false;
        assert_ne!(mutated.authenticated_header(32).unwrap(), aad);

        let mut mutated = packet.clone();
        mutated.encrypted = false;
        assert_ne!(mutated.authenticated_header(32).unwrap(), aad);

        assert_ne!(packet.authenticated_header(33).unwrap(), aad);

        // Exceeding MAX_VIDEO_PAYLOAD_BYTES must fail AAD construction.
        assert!(
            packet
                .authenticated_header(lumina_core::protocol::MAX_VIDEO_PAYLOAD_BYTES + 1)
                .is_err()
        );
    }
}
