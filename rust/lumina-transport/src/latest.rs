use std::sync::{Condvar, Mutex};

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
        *self.value.lock().expect("latest slot lock") = Some(value);
        self.notify.notify_one();
    }

    pub fn try_take(&self) -> Option<T> {
        self.value.lock().expect("latest slot lock").take()
    }

    pub fn wait_take(&self) -> T {
        let mut guard = self.value.lock().expect("latest slot lock");
        loop {
            if let Some(value) = guard.take() {
                return value;
            }
            guard = self
                .notify
                .wait(guard)
                .expect("latest slot condvar");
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