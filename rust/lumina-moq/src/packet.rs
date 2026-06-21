use bytes::Bytes;
use lumina_core::protocol::VideoPacket;

pub fn encode_packet(packet: &VideoPacket) -> Bytes {
    Bytes::from(packet.encode())
}

pub fn decode_packet(frame: Bytes) -> lumina_core::error::Result<VideoPacket> {
    VideoPacket::decode(&frame)
}