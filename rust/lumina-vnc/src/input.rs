use std::collections::{BTreeSet, VecDeque};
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
    revision: u64,
    forwarded_pointer: (u16, u16, u8),
    forwarded_keys: BTreeSet<u32>,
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
        self.pointer_at(0, x, y, buttons)
    }

    pub fn pointer_at(&self, revision: u64, x: u16, y: u16, buttons: u8) -> Result<()> {
        let mut pending = self
            .pending
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        pending.require_revision(revision)?;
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
        self.key_at(0, symbol, pressed)
    }

    pub fn key_at(&self, revision: u64, symbol: u32, pressed: bool) -> Result<()> {
        let mut pending = self
            .pending
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        pending.require_revision(revision)?;
        pending.push(InputEvent::Key(symbol, pressed))?;
        self.work_pending.store(true, Ordering::Release);
        Ok(())
    }

    /// Discards unsent events, and releases only input already written to the old viewport.
    pub(crate) fn change_viewport(&self, revision: u64) -> Vec<InputEvent> {
        let mut pending = self
            .pending
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        let (x, y, buttons) = std::mem::take(&mut pending.forwarded_pointer);
        let mut release: Vec<_> = std::mem::take(&mut pending.forwarded_keys)
            .into_iter()
            .map(|symbol| InputEvent::Key(symbol, false))
            .collect();
        if buttons != 0 {
            release.push(InputEvent::Pointer {
                x,
                y,
                buttons: 0,
                motion: false,
            });
        }
        pending.events.clear();
        pending.buttons = 0;
        pending.revision = revision;
        self.work_pending.store(pending.closed, Ordering::Release);
        release
    }

    pub fn close(&self) {
        let mut pending = self
            .pending
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        pending.closed = true;
        pending.events.clear();
        self.work_pending.store(true, Ordering::Release);
    }

    pub(crate) fn has_work(&self) -> bool {
        self.work_pending.load(Ordering::Acquire)
    }

    pub(crate) fn pop(&self) -> Result<Option<InputEvent>> {
        let mut pending = self
            .pending
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        if pending.closed {
            return Err(LuminaError::Transport("VNC session closed".into()));
        }
        let event = pending.events.pop_front();
        match event.as_ref() {
            Some(InputEvent::Pointer { x, y, buttons, .. }) => {
                pending.forwarded_pointer = (*x, *y, *buttons)
            }
            Some(InputEvent::Key(symbol, true)) => {
                pending.forwarded_keys.insert(*symbol);
            }
            Some(InputEvent::Key(symbol, false)) => {
                pending.forwarded_keys.remove(symbol);
            }
            None => {}
        }
        self.work_pending
            .store(!pending.events.is_empty(), Ordering::Release);
        Ok(event)
    }
}

impl PendingInput {
    fn require_revision(&self, revision: u64) -> Result<()> {
        if self.closed {
            return Err(LuminaError::Transport("VNC session closed".into()));
        }
        if self.revision != revision {
            return Err(LuminaError::Config(
                "Wait until the new display is visible.".into(),
            ));
        }
        Ok(())
    }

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
