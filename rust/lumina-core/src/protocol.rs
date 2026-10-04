use crate::error::{LuminaError, Result};

pub const PACKET_MAGIC: [u8; 4] = *b"LMN1";
pub const FLAG_KEYFRAME: u8 = 0x01;
pub const FLAG_ENCRYPTED: u8 = 0x02;

/// Upper bound for a single video payload (prevents unbounded allocation on hostile input).
/// Large enough for 4K AV1 keyframes; rejects multi‑MB garbage before copy.
pub const MAX_VIDEO_PAYLOAD_BYTES: usize = 8 * 1024 * 1024;

const HEADER_LEN: usize = 25;

#[derive(Debug, Clone)]
pub struct VideoPacket {
    pub timestamp_us: u64,
    pub width: u32,
    pub height: u32,
    pub keyframe: bool,
    pub encrypted: bool,
    pub payload: Vec<u8>,
}

impl VideoPacket {
    /// Canonical complete wire header used as AEAD additional authenticated data.
    pub fn authenticated_header(&self, payload_len: usize) -> Result<[u8; HEADER_LEN]> {
        if payload_len > MAX_VIDEO_PAYLOAD_BYTES {
            return Err(LuminaError::Transport("video payload exceeds limit".into()));
        }
        let mut header = [0; HEADER_LEN];
        header[..4].copy_from_slice(&PACKET_MAGIC);
        header[4] =
            (u8::from(self.keyframe) * FLAG_KEYFRAME) | (u8::from(self.encrypted) * FLAG_ENCRYPTED);
        header[5..13].copy_from_slice(&self.timestamp_us.to_le_bytes());
        header[13..17].copy_from_slice(&self.width.to_le_bytes());
        header[17..21].copy_from_slice(&self.height.to_le_bytes());
        header[21..25].copy_from_slice(&(payload_len as u32).to_le_bytes());
        Ok(header)
    }

    pub fn encode(&self) -> Vec<u8> {
        let mut flags = 0u8;
        if self.keyframe {
            flags |= FLAG_KEYFRAME;
        }
        if self.encrypted {
            flags |= FLAG_ENCRYPTED;
        }
        let payload_len = u32::try_from(self.payload.len()).unwrap_or(u32::MAX);
        let mut buf = Vec::with_capacity(HEADER_LEN.saturating_add(self.payload.len()));
        buf.extend_from_slice(&PACKET_MAGIC);
        buf.push(flags);
        buf.extend_from_slice(&self.timestamp_us.to_le_bytes());
        buf.extend_from_slice(&self.width.to_le_bytes());
        buf.extend_from_slice(&self.height.to_le_bytes());
        buf.extend_from_slice(&payload_len.to_le_bytes());
        buf.extend_from_slice(&self.payload);
        buf
    }

    pub fn decode(bytes: &[u8]) -> Result<Self> {
        if bytes.len() < HEADER_LEN {
            return Err(LuminaError::Transport("packet too short".into()));
        }
        if bytes[..4] != PACKET_MAGIC {
            return Err(LuminaError::Transport("invalid packet magic".into()));
        }
        let flags = bytes[4];
        if flags & !(FLAG_KEYFRAME | FLAG_ENCRYPTED) != 0 {
            return Err(LuminaError::Transport("unsupported video flags".into()));
        }
        let timestamp_us = read_u64_le(bytes, 5)?;
        let width = read_u32_le(bytes, 13)?;
        let height = read_u32_le(bytes, 17)?;
        let payload_len = usize::try_from(read_u32_le(bytes, 21)?)
            .map_err(|_| LuminaError::Transport("payload length overflow".into()))?;
        if payload_len > MAX_VIDEO_PAYLOAD_BYTES {
            return Err(LuminaError::Transport(format!(
                "payload exceeds {MAX_VIDEO_PAYLOAD_BYTES} byte limit"
            )));
        }
        let frame_len = HEADER_LEN
            .checked_add(payload_len)
            .ok_or_else(|| LuminaError::Transport("packet length overflow".into()))?;
        if bytes.len() < frame_len {
            return Err(LuminaError::Transport("truncated payload".into()));
        }
        if bytes.len() != frame_len {
            return Err(LuminaError::Transport(
                "trailing bytes after payload".into(),
            ));
        }
        Ok(Self {
            timestamp_us,
            width,
            height,
            keyframe: flags & FLAG_KEYFRAME != 0,
            encrypted: flags & FLAG_ENCRYPTED != 0,
            payload: bytes[HEADER_LEN..frame_len].to_vec(),
        })
    }
}

fn read_u32_le(bytes: &[u8], offset: usize) -> Result<u32> {
    let chunk = bytes
        .get(offset..offset.saturating_add(4))
        .ok_or_else(|| LuminaError::Transport("packet header truncated".into()))?;
    let arr: [u8; 4] = chunk
        .try_into()
        .map_err(|_| LuminaError::Transport("packet header truncated".into()))?;
    Ok(u32::from_le_bytes(arr))
}

fn read_u64_le(bytes: &[u8], offset: usize) -> Result<u64> {
    let chunk = bytes
        .get(offset..offset.saturating_add(8))
        .ok_or_else(|| LuminaError::Transport("packet header truncated".into()))?;
    let arr: [u8; 8] = chunk
        .try_into()
        .map_err(|_| LuminaError::Transport("packet header truncated".into()))?;
    Ok(u64::from_le_bytes(arr))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trips_packet() {
        let packet = VideoPacket {
            timestamp_us: 42,
            width: 1920,
            height: 1080,
            keyframe: true,
            encrypted: false,
            payload: b"av1-nal".to_vec(),
        };
        let decoded = VideoPacket::decode(&packet.encode()).expect("decode");
        assert_eq!(decoded.timestamp_us, 42);
        assert_eq!(decoded.payload, b"av1-nal");
        assert!(decoded.keyframe);
    }

    #[test]
    fn rejects_oversized_payload_length() {
        let mut header = vec![0u8; HEADER_LEN];
        header[..4].copy_from_slice(&PACKET_MAGIC);
        header[21..25].copy_from_slice(&(u32::MAX).to_le_bytes());
        let err = VideoPacket::decode(&header).unwrap_err();
        assert!(err.to_string().contains("limit"));
    }

    #[test]
    fn rejects_truncated_payload() {
        let packet = VideoPacket {
            timestamp_us: 1,
            width: 640,
            height: 480,
            keyframe: false,
            encrypted: false,
            payload: vec![0u8; 32],
        };
        let mut bytes = packet.encode();
        bytes.truncate(HEADER_LEN + 8);
        assert!(VideoPacket::decode(&bytes).is_err());
    }

    #[test]
    fn rejects_trailing_bytes_after_declared_payload() {
        let packet = VideoPacket {
            timestamp_us: 1,
            width: 640,
            height: 480,
            keyframe: false,
            encrypted: false,
            payload: vec![0u8; 4],
        };
        let mut bytes = packet.encode();
        bytes.extend_from_slice(&[0xaa, 0xbb]);
        assert!(VideoPacket::decode(&bytes).is_err());
    }
}
