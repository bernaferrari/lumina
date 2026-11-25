use std::io::{self, Read, Write};
use std::time::Instant;

use crate::input::{InputEvent, VncInputQueue};
use crate::protocol::{PixelFormat, write_u16_be, write_u32_be};
use crate::transport::VncTransport;

#[derive(Clone, Copy)]
pub(super) struct PointerBounds {
    pub(super) offset_x: u16,
    pub(super) offset_y: u16,
    pub(super) width: u16,
    pub(super) height: u16,
}

pub(super) fn pointer_message(bounds: PointerBounds, x: u16, y: u16, buttons: u8) -> [u8; 6] {
    let mut message = [5, buttons, 0, 0, 0, 0];
    let x = bounds
        .offset_x
        .saturating_add(x.min(bounds.width.saturating_sub(1)));
    let y = bounds
        .offset_y
        .saturating_add(y.min(bounds.height.saturating_sub(1)));
    write_u16_be(&mut message[2..4], x);
    write_u16_be(&mut message[4..6], y);
    message
}

pub(super) fn key_message(symbol: u32, pressed: bool) -> [u8; 8] {
    let mut message = [4, u8::from(pressed), 0, 0, 0, 0, 0, 0];
    write_u32_be(&mut message[4..8], symbol);
    message
}

pub(super) fn flush_queued_input(
    stream: &mut VncTransport,
    queue: Option<&VncInputQueue>,
    bounds: PointerBounds,
) -> io::Result<()> {
    let Some(queue) = queue.filter(|queue| queue.has_work()) else {
        return Ok(());
    };
    for _ in 0..32 {
        match queue.pop().map_err(io::Error::other)? {
            Some(InputEvent::Pointer { x, y, buttons, .. }) => {
                stream.write_all(&pointer_message(bounds, x, y, buttons))?
            }
            Some(InputEvent::Key(symbol, pressed)) => {
                stream.write_all(&key_message(symbol, pressed))?
            }
            None => break,
        }
    }
    Ok(())
}

/// Reader for all server message bodies, including streaming decoders such as Tight.
pub(super) struct VncMessageReader<'a> {
    pub(super) stream: &'a mut VncTransport,
    pub(super) input: Option<&'a VncInputQueue>,
    pub(super) bounds: PointerBounds,
    pub(super) deadline: Option<Instant>,
}

impl Read for VncMessageReader<'_> {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        let Some(deadline) = self.deadline else {
            return self.stream.read(buffer);
        };
        let chunk = buffer.len().min(64 * 1024);
        loop {
            if Instant::now() >= deadline {
                return Err(io::Error::new(
                    io::ErrorKind::TimedOut,
                    "VNC message read timed out",
                ));
            }
            flush_queued_input(self.stream, self.input, self.bounds)?;
            match self.stream.read(&mut buffer[..chunk]) {
                Err(error) if is_read_retry(&error) => continue,
                result => return result,
            }
        }
    }
}

pub(super) fn is_read_retry(error: &std::io::Error) -> bool {
    matches!(
        error.kind(),
        std::io::ErrorKind::WouldBlock
            | std::io::ErrorKind::TimedOut
            | std::io::ErrorKind::Interrupted
    )
}

pub(super) fn write_pixel_format(out: &mut [u8], format: &PixelFormat) {
    out[0] = format.bits_per_pixel;
    out[1] = format.depth;
    out[2] = u8::from(format.big_endian);
    out[3] = u8::from(format.true_color);
    write_u16_be(&mut out[4..6], format.red_max);
    write_u16_be(&mut out[6..8], format.green_max);
    write_u16_be(&mut out[8..10], format.blue_max);
    out[10] = format.red_shift;
    out[11] = format.green_shift;
    out[12] = format.blue_shift;
}
