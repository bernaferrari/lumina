use parking_lot::{Condvar, Mutex};

/// Holds a single latest value — new publishes replace stale entries.
pub struct LatestSlot<T> {
    state: Mutex<SlotState<T>>,
    notify: Condvar,
}

struct SlotState<T> {
    value: Option<T>,
    closed: bool,
}

impl<T> LatestSlot<T> {
    pub fn new() -> Self {
        Self {
            state: Mutex::new(SlotState {
                value: None,
                closed: false,
            }),
            notify: Condvar::new(),
        }
    }

    pub fn publish(&self, value: T) {
        let mut state = self.state.lock();
        if state.closed {
            return;
        }
        state.value = Some(value);
        drop(state);
        self.notify.notify_one();
    }

    pub fn try_take(&self) -> Option<T> {
        self.state.lock().value.take()
    }

    /// Close the slot and wake every waiter. The freshest pending value remains
    /// consumable before waiters observe closure.
    pub fn close(&self) {
        self.state.lock().closed = true;
        self.notify.notify_all();
    }

    pub fn is_closed(&self) -> bool {
        self.state.lock().closed
    }

    pub fn wait_take(&self) -> T {
        let mut guard = self.state.lock();
        loop {
            if let Some(value) = guard.value.take() {
                return value;
            }
            self.notify.wait(&mut guard);
        }
    }

    /// Wait for the freshest value, returning `None` once all producers have
    /// closed the slot and no pending value remains.
    pub fn wait_take_or_closed(&self) -> Option<T> {
        let mut guard = self.state.lock();
        loop {
            if let Some(value) = guard.value.take() {
                return Some(value);
            }
            if guard.closed {
                return None;
            }
            self.notify.wait(&mut guard);
        }
    }

    /// Like [`wait_take`](Self::wait_take) but gives up after `timeout`,
    /// returning `None` so a stalled producer cannot wedge a decode thread.
    pub fn wait_take_timeout(&self, timeout: std::time::Duration) -> Option<T> {
        let mut guard = self.state.lock();
        let deadline = std::time::Instant::now() + timeout;
        loop {
            if let Some(value) = guard.value.take() {
                return Some(value);
            }
            if guard.closed {
                return None;
            }
            let now = std::time::Instant::now();
            if now >= deadline {
                return None;
            }
            let _ = self.notify.wait_until(&mut guard, deadline);
        }
    }
}

impl<T> Default for LatestSlot<T> {
    fn default() -> Self {
        Self::new()
    }
}

/// After reading one item, drain any newer queued items and return the freshest.
pub fn coalesce_latest<T>(receiver: &mut tokio::sync::mpsc::Receiver<T>, mut latest: T) -> T {
    while let Ok(next) = receiver.try_recv() {
        latest = next;
    }
    latest
}

pub fn coalesce_latest_broadcast<T: Clone>(
    receiver: &mut tokio::sync::broadcast::Receiver<T>,
    mut latest: T,
) -> T {
    loop {
        match receiver.try_recv() {
            Ok(next) => latest = next,
            Err(tokio::sync::broadcast::error::TryRecvError::Lagged(_)) => {}
            Err(tokio::sync::broadcast::error::TryRecvError::Closed) => break,
            Err(tokio::sync::broadcast::error::TryRecvError::Empty) => break,
        }
    }
    latest
}

/// Small FIFO window for encoded access units; larger queues add avoidable delay.
pub const ENCODED_QUEUE_CAPACITY: usize = 4;

/// Decide whether an encoded access unit may enter a decoder chain.
///
/// Once a receiver has lagged or rejected a packet, dependent interframes are
/// unusable until the next keyframe. Keeping this gate next to the queue
/// primitives makes every transport apply the same recovery rule.
pub fn accept_encoded_frame(needs_keyframe: &mut bool, keyframe: bool) -> bool {
    if *needs_keyframe && !keyframe {
        return false;
    }
    *needs_keyframe = false;
    true
}

#[cfg(test)]
mod tests {
    use super::{accept_encoded_frame, LatestSlot};
    use std::sync::Arc;
    use std::time::Duration;

    #[test]
    fn close_wakes_waiter_and_preserves_last_value() {
        let slot = Arc::new(LatestSlot::new());
        slot.publish(7);
        slot.close();

        assert_eq!(slot.wait_take_or_closed(), Some(7));
        assert_eq!(slot.wait_take_or_closed(), None);
        assert!(slot.is_closed());
    }

    #[test]
    fn close_wakes_a_blocked_waiter() {
        let slot = Arc::new(LatestSlot::<u8>::new());
        let waiter = Arc::clone(&slot);
        let handle = std::thread::spawn(move || waiter.wait_take_or_closed());
        std::thread::sleep(Duration::from_millis(10));

        slot.close();

        assert_eq!(handle.join().expect("waiter exits"), None);
    }

    #[test]
    fn encoded_gate_drops_dependents_after_loss_until_keyframe() {
        let mut needs_keyframe = true;
        assert!(!accept_encoded_frame(&mut needs_keyframe, false));
        assert!(accept_encoded_frame(&mut needs_keyframe, true));
        assert!(accept_encoded_frame(&mut needs_keyframe, false));

        needs_keyframe = true;
        assert!(!accept_encoded_frame(&mut needs_keyframe, false));
        assert!(accept_encoded_frame(&mut needs_keyframe, true));
    }
}
