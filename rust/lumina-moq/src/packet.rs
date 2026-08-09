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
}
