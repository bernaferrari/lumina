//! Bounded, lossless cursor metadata on the authenticated control stream.
use crate::control::{ControlMessage, MSG_REMOTE_CURSOR};
use crate::error::{LuminaError, Result};

pub const MAX_CURSOR_EDGE: u32 = 256;
const HEADER: usize = 16;
const SHAPE_HEADER: usize = 16;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct CursorShape {
    pub width: u32,
    pub height: u32,
    pub hotspot_x: u32,
    pub hotspot_y: u32,
    /// Straight-alpha RGBA, tightly packed. No PNG decoder or filesystem access.
    pub rgba: Vec<u8>,
}

impl CursorShape {
    pub fn validate(&self) -> Result<()> {
        if self.width == 0
            || self.height == 0
            || self.width > MAX_CURSOR_EDGE
            || self.height > MAX_CURSOR_EDGE
            || self.hotspot_x >= self.width
            || self.hotspot_y >= self.height
            || self.rgba.len() != (self.width * self.height * 4) as usize
        {
            return Err(invalid());
        }
        Ok(())
    }
}

#[derive(Clone, Debug, PartialEq)]
pub struct RemoteCursorUpdate {
    pub display_index: u32,
    pub visible: bool,
    /// Position in the captured output's logical, normalized coordinates.
    pub x: f32,
    pub y: f32,
    /// None retains the preceding shape; reset clears it on capture failure/rebind.
    pub shape: Option<CursorShape>,
    pub reset: bool,
}

impl RemoteCursorUpdate {
    pub fn message(&self) -> Result<ControlMessage> {
        self.validate()?;
        let mut bytes = Vec::with_capacity(
            HEADER
                + self
                    .shape
                    .as_ref()
                    .map_or(0, |s| SHAPE_HEADER + s.rgba.len()),
        );
        bytes.extend_from_slice(&[
            1,
            u8::from(self.visible)
                | (u8::from(self.shape.is_some()) << 1)
                | (u8::from(self.reset) << 2),
            0,
            0,
        ]);
        bytes.extend_from_slice(&self.display_index.to_be_bytes());
        bytes.extend_from_slice(&self.x.to_be_bytes());
        bytes.extend_from_slice(&self.y.to_be_bytes());
        if let Some(shape) = &self.shape {
            for value in [shape.width, shape.height, shape.hotspot_x, shape.hotspot_y] {
                bytes.extend_from_slice(&value.to_be_bytes());
            }
            bytes.extend_from_slice(&shape.rgba);
        }
        Ok(ControlMessage {
            kind: MSG_REMOTE_CURSOR,
            payload: bytes,
        })
    }

    pub fn parse(message: &ControlMessage) -> Result<Self> {
        let b = &message.payload;
        if message.kind != MSG_REMOTE_CURSOR
            || b.len() < HEADER
            || b[0] != 1
            || b[1] & !7 != 0
            || b[2..4] != [0, 0]
        {
            return Err(invalid());
        }
        let number = |offset| {
            u32::from_be_bytes(b[offset..offset + 4].try_into().expect("validated header"))
        };
        let shape = if b[1] & 2 != 0 {
            if b.len() < HEADER + SHAPE_HEADER
                || b.len()
                    > HEADER + SHAPE_HEADER + (MAX_CURSOR_EDGE * MAX_CURSOR_EDGE * 4) as usize
            {
                return Err(invalid());
            }
            // Validate dimensions before copying any peer-supplied pixels.
            let shape = CursorShape {
                width: number(16),
                height: number(20),
                hotspot_x: number(24),
                hotspot_y: number(28),
                rgba: Vec::new(),
            };
            if shape.width == 0
                || shape.height == 0
                || shape.width > MAX_CURSOR_EDGE
                || shape.height > MAX_CURSOR_EDGE
                || shape.hotspot_x >= shape.width
                || shape.hotspot_y >= shape.height
                || b.len() != HEADER + SHAPE_HEADER + (shape.width * shape.height * 4) as usize
            {
                return Err(invalid());
            }
            Some(CursorShape {
                rgba: b[32..].to_vec(),
                ..shape
            })
        } else {
            if b.len() != HEADER {
                return Err(invalid());
            }
            None
        };
        let update = Self {
            display_index: number(4),
            visible: b[1] & 1 != 0,
            x: f32::from_bits(number(8)),
            y: f32::from_bits(number(12)),
            shape,
            reset: b[1] & 4 != 0,
        };
        update.validate()?;
        Ok(update)
    }

    fn validate(&self) -> Result<()> {
        if !self.x.is_finite()
            || !self.y.is_finite()
            || !(-1.0..=2.0).contains(&self.x)
            || !(-1.0..=2.0).contains(&self.y)
            || self.reset && (self.visible || self.shape.is_some())
        {
            return Err(invalid());
        }
        if let Some(shape) = &self.shape {
            shape.validate()?;
        }
        Ok(())
    }
}
fn invalid() -> LuminaError {
    LuminaError::Transport("invalid remote cursor metadata".into())
}

#[cfg(test)]
mod tests {
    use super::*;
    fn update() -> RemoteCursorUpdate {
        RemoteCursorUpdate {
            display_index: 2,
            visible: true,
            x: 0.25,
            y: 0.75,
            shape: Some(CursorShape {
                width: 2,
                height: 1,
                hotspot_x: 1,
                hotspot_y: 0,
                rgba: vec![0, 255, 0, 128, 0, 0, 255, 255],
            }),
            reset: false,
        }
    }
    #[test]
    fn pixels_alpha_and_hotspot_roundtrip_without_loss() {
        let u = update();
        assert_eq!(RemoteCursorUpdate::parse(&u.message().unwrap()).unwrap(), u);
    }
    #[test]
    fn rejects_truncation_trailing_bytes_and_oversized_dimensions() {
        let good = update().message().unwrap();
        for length in 0..good.payload.len() {
            let mut m = good.clone();
            m.payload.truncate(length);
            assert!(RemoteCursorUpdate::parse(&m).is_err());
        }
        let mut m = good.clone();
        m.payload.push(0);
        assert!(RemoteCursorUpdate::parse(&m).is_err());
        let mut m = good;
        m.payload[16..20].copy_from_slice(&u32::MAX.to_be_bytes());
        assert!(RemoteCursorUpdate::parse(&m).is_err());
    }
    #[test]
    fn rejects_invalid_hotspot_nonfinite_position_and_visible_reset() {
        let mut u = update();
        u.shape.as_mut().unwrap().hotspot_x = 2;
        assert!(u.message().is_err());
        let mut u = update();
        u.x = f32::NAN;
        assert!(u.message().is_err());
        let mut u = update();
        u.reset = true;
        assert!(u.message().is_err());
    }
    #[test]
    fn position_only_is_sixteen_bytes() {
        let mut u = update();
        u.shape = None;
        assert_eq!(u.message().unwrap().payload.len(), 16);
        assert_eq!(RemoteCursorUpdate::parse(&u.message().unwrap()).unwrap(), u);
    }
}
