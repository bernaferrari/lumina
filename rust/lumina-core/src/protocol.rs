use crate::error::{LuminaError, Result};

pub const PACKET_MAGIC: [u8; 4] = *b"LMN1";
pub const FLAG_KEYFRAME: u8 = 0x01;
pub const FLAG_ENCRYPTED: u8 = 0x02;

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
    pub fn encode(&self) -> Vec<u8> {
        let mut flags = 0u8;
        if self.keyframe {
            flags |= FLAG_KEYFRAME;
        }
        if self.encrypted {
            flags |= FLAG_ENCRYPTED;
        }
        let mut buf = Vec::with_capacity(25 + self.payload.len());
        buf.extend_from_slice(&PACKET_MAGIC);
        buf.push(flags);
        buf.extend_from_slice(&self.timestamp_us.to_le_bytes());
        buf.extend_from_slice(&self.width.to_le_bytes());
        buf.extend_from_slice(&self.height.to_le_bytes());
        buf.extend_from_slice(&u32::try_from(self.payload.len()).unwrap_or(u32::MAX).to_le_bytes());
        buf.extend_from_slice(&self.payload);
        buf
    }

    pub fn decode(bytes: &[u8]) -> Result<Self> {
        if bytes.len() < 25 {
            return Err(LuminaError::Transport("packet too short".into()));
        }
        if bytes[..4] != PACKET_MAGIC {
            return Err(LuminaError::Transport("invalid packet magic".into()));
        }
        let flags = bytes[4];
        let timestamp_us = u64::from_le_bytes(bytes[5..13].try_into().expect("timestamp"));
        let width = u32::from_le_bytes(bytes[13..17].try_into().expect("width"));
        let height = u32::from_le_bytes(bytes[17..21].try_into().expect("height"));
        let payload_len = usize::try_from(u32::from_le_bytes(bytes[21..25].try_into().expect("len")))
            .map_err(|_| LuminaError::Transport("payload length overflow".into()))?;
        if bytes.len() < 25 + payload_len {
            return Err(LuminaError::Transport("truncated payload".into()));
        }
        Ok(Self {
            timestamp_us,
            width,
            height,
            keyframe: flags & FLAG_KEYFRAME != 0,
            encrypted: flags & FLAG_ENCRYPTED != 0,
            payload: bytes[25..25 + payload_len].to_vec(),
        })
    }
}