//! Ordered, bounded clipboard records on the authenticated WebRTC control lane.

use std::time::{Duration, Instant};

use lumina_core::control::{
    ControlMessage, MAX_CONTROL_PAYLOAD_BYTES, MSG_CLIPBOARD, MSG_CLIPBOARD_PART,
};
use lumina_core::error::{LuminaError, Result};

const PART_BYTES: usize = 48 * 1024;
const PART_HEADER_BYTES: usize = 8;
pub(crate) const TRANSFER_TIMEOUT: Duration = Duration::from_secs(15);

pub(crate) fn parts(payload: &[u8]) -> impl Iterator<Item = ControlMessage> + '_ {
    payload.chunks(PART_BYTES).enumerate().map(|(index, part)| {
        let mut bytes = Vec::with_capacity(PART_HEADER_BYTES + part.len());
        bytes.extend_from_slice(&(payload.len() as u32).to_le_bytes());
        bytes.extend_from_slice(&((index * PART_BYTES) as u32).to_le_bytes());
        bytes.extend_from_slice(part);
        ControlMessage {
            kind: MSG_CLIPBOARD_PART,
            payload: bytes,
        }
    })
}

#[derive(Default)]
pub(crate) struct ClipboardAssembly(Option<PendingClipboard>);

struct PendingClipboard {
    total: usize,
    started: Instant,
    bytes: Vec<u8>,
}

impl ClipboardAssembly {
    pub(crate) fn expire(&mut self) {
        if self
            .0
            .as_ref()
            .is_some_and(|pending| pending.started.elapsed() >= TRANSFER_TIMEOUT)
        {
            self.0 = None;
        }
    }

    pub(crate) fn receive(&mut self, part: &[u8]) -> Result<Option<ControlMessage>> {
        let previous = self.0.take();
        let (header, bytes) = part
            .split_at_checked(PART_HEADER_BYTES)
            .ok_or_else(invalid_part)?;
        let total =
            u32::from_le_bytes(header[..4].try_into().expect("fixed clipboard header")) as usize;
        let offset =
            u32::from_le_bytes(header[4..].try_into().expect("fixed clipboard header")) as usize;
        if total == 0
            || total > MAX_CONTROL_PAYLOAD_BYTES
            || offset >= total
            || bytes.len() != (total - offset).min(PART_BYTES)
        {
            return Err(invalid_part());
        }
        let mut pending = if offset == 0 {
            PendingClipboard {
                total,
                started: Instant::now(),
                bytes: Vec::new(),
            }
        } else {
            previous
                .filter(|pending| pending.total == total && pending.bytes.len() == offset)
                .ok_or_else(invalid_part)?
        };
        pending.bytes.extend_from_slice(bytes);
        if pending.bytes.len() == total {
            return Ok(Some(ControlMessage {
                kind: MSG_CLIPBOARD,
                payload: pending.bytes,
            }));
        }
        self.0 = Some(pending);
        Ok(None)
    }
}

fn invalid_part() -> LuminaError {
    LuminaError::Transport("incomplete WebRTC clipboard update".into())
}

#[cfg(test)]
mod tests {
    use super::*;
    use lumina_core::control::ClipboardPayload;

    #[test]
    fn large_clipboard_delivers_only_after_the_complete_record() {
        let image = vec![0x6a; 2 * 1024 * 1024];
        let clipboard = ClipboardPayload::image("image/png", &image).unwrap();
        let message = ControlMessage::clipboard_payload(&clipboard);
        let mut assembly = ClipboardAssembly::default();
        let mut parts = parts(&message.payload).peekable();
        while let Some(part) = parts.next() {
            let received = assembly.receive(&part.payload).unwrap();
            if parts.peek().is_some() {
                assert!(received.is_none());
            } else {
                assert_eq!(
                    received
                        .unwrap()
                        .parse_clipboard()
                        .unwrap()
                        .image_bytes()
                        .unwrap(),
                    image
                );
            }
        }
    }

    #[test]
    fn a_new_copy_replaces_an_interrupted_update() {
        let mut assembly = ClipboardAssembly::default();
        let first = vec![0x23; 2 * PART_BYTES];
        assert!(
            assembly
                .receive(&parts(&first).next().unwrap().payload)
                .unwrap()
                .is_none()
        );
        let new = ControlMessage::clipboard("new clipboard");
        let received = assembly
            .receive(&parts(&new.payload).next().unwrap().payload)
            .unwrap();
        assert_eq!(received.unwrap(), new);
    }
}
