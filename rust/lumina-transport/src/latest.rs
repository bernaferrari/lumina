use parking_lot::{Condvar, Mutex};

/// Holds a single latest value — new publishes replace stale entries.
pub struct LatestSlot<T> {
    value: Mutex<Option<T>>,
    notify: Condvar,
}

impl<T> LatestSlot<T> {
    pub fn new() -> Self {
        Self {
            value: Mutex::new(None),
            notify: Condvar::new(),
        }
    }

    pub fn publish(&self, value: T) {
        *self.value.lock() = Some(value);
        self.notify.notify_one();
    }

    pub fn try_take(&self) -> Option<T> {
        self.value.lock().take()
    }

    pub fn wait_take(&self) -> T {
        let mut guard = self.value.lock();
        loop {
            if let Some(value) = guard.take() {
                return value;
            }
            self.notify.wait(&mut guard);
        }
    }

    /// Like [`wait_take`](Self::wait_take) but gives up after `timeout`,
    /// returning `None` so a stalled producer cannot wedge a decode thread.
    pub fn wait_take_timeout(&self, timeout: std::time::Duration) -> Option<T> {
        let mut guard = self.value.lock();
        let deadline = std::time::Instant::now() + timeout;
        loop {
            if let Some(value) = guard.take() {
                return Some(value);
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