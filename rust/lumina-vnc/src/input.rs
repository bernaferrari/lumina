use std::collections::VecDeque;
use std::sync::Mutex;
use std::sync::atomic::{AtomicBool, Ordering};

use lumina_core::error::{LuminaError, Result};

const MAX_PENDING_INPUT: usize = 256;

pub(crate) enum InputEvent {
    Pointer {
        x: u16,
        y: u16,
        buttons: u8,
        motion: bool,
    },
    Key(u32, bool),
}

#[derive(Default)]
struct PendingInput {
    events: VecDeque<InputEvent>,
    buttons: u8,
    closed: bool,
}

/// Input mailbox for a client whose reader and caller run on different threads.
#[derive(Default)]
pub struct VncInputQueue {
    pending: Mutex<PendingInput>,
    work_pending: AtomicBool,
}

impl VncInputQueue {
    pub fn pointer(&self, x: u16, y: u16, buttons: u8) -> Result<()> {
        let mut pending = self.pending.lock().unwrap();
        let motion = pending.buttons == buttons;
        if motion
            && let Some(InputEvent::Pointer {
                x: last_x,
                y: last_y,
                motion: true,
                ..
            }) = pending.events.back_mut()
        {
            *last_x = x;
            *last_y = y;
            return Ok(());
        }

        pending.push(InputEvent::Pointer {
            x,
            y,
            buttons,
            motion,
        })?;
        pending.buttons = buttons;
        self.work_pending.store(true, Ordering::Release);
        Ok(())
    }

    pub fn key(&self, symbol: u32, pressed: bool) -> Result<()> {
        let mut pending = self.pending.lock().unwrap();
        pending.push(InputEvent::Key(symbol, pressed))?;
        self.work_pending.store(true, Ordering::Release);
        Ok(())
    }

    pub fn close(&self) {
        let mut pending = self.pending.lock().unwrap();
        pending.closed = true;
        pending.events.clear();
        self.work_pending.store(true, Ordering::Release);
    }

    pub(crate) fn has_work(&self) -> bool {
        self.work_pending.load(Ordering::Acquire)
    }

    pub(crate) fn pop(&self) -> Result<Option<InputEvent>> {
        let mut pending = self.pending.lock().unwrap();
        if pending.closed {
            return Err(LuminaError::Transport("VNC session closed".into()));
        }
        let event = pending.events.pop_front();
        self.work_pending
            .store(!pending.events.is_empty(), Ordering::Release);
        Ok(event)
    }
}

impl PendingInput {
    fn push(&mut self, event: InputEvent) -> Result<()> {
        if self.closed {
            return Err(LuminaError::Transport("VNC session closed".into()));
        }
        if self.events.len() >= MAX_PENDING_INPUT {
            if matches!(event, InputEvent::Pointer { motion: true, .. }) {
                return Ok(());
            }
            if let Some(index) = self
                .events
                .iter()
                .position(|event| matches!(event, InputEvent::Pointer { motion: true, .. }))
            {
                self.events.remove(index);
            } else {
                return Err(LuminaError::Transport("VNC input queue is full".into()));
            }
        }
        self.events.push_back(event);
        Ok(())
    }
}
