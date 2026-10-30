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

/// A decoder FIFO that never backpressures the network reader. On overflow,
/// retain the already-admitted contiguous prefix, reject the overflowing AU and
/// all subsequent dependents, and resume at a new keyframe. Dropping only the
/// oldest interframe would corrupt every dependent frame after it.
pub struct EncodedQueue<T> {
    state: Mutex<EncodedQueueState<T>>,
    notify: Condvar,
}

struct EncodedQueueState<T> {
    frames: std::collections::VecDeque<(T, u64)>,
    epoch: u64,
    needs_keyframe: bool,
    closed: bool,
}

impl<T> Default for EncodedQueue<T> {
    fn default() -> Self {
        Self {
            state: Mutex::new(EncodedQueueState {
                frames: std::collections::VecDeque::with_capacity(ENCODED_QUEUE_CAPACITY),
                epoch: 1,
                needs_keyframe: true,
                closed: false,
            }),
            notify: Condvar::new(),
        }
    }
}

impl<T> EncodedQueue<T> {
    pub fn push(&self, frame: T, keyframe: bool) -> bool {
        self.push_inner(frame, keyframe, None)
    }

    /// Record exact admission state while preserving the same queue policy.
    pub fn push_traced(&self, frame: T, keyframe: bool, owner: u64, pts: u64) -> bool {
        self.push_inner(
            frame,
            keyframe,
            Some(lumina_core::stage_trace::Span::start(
                lumina_core::stage_trace::Stage::QueueAdmit,
                owner,
                pts,
            )),
        )
    }

    fn push_inner(
        &self,
        frame: T,
        keyframe: bool,
        trace: Option<lumina_core::stage_trace::Span>,
    ) -> bool {
        let mut state = self.state.lock();
        if state.closed {
            if let Some(trace) = trace {
                trace.finish(
                    lumina_core::stage_trace::Outcome::Rejected,
                    [
                        state.frames.len() as u64,
                        0,
                        u64::from(state.needs_keyframe),
                        1,
                    ],
                );
            }
            return false;
        }
        // A full preserved prefix is already broken for future admission.
        // Reject further dependents without erasing that prefix or advancing
        // its replacement epoch again.
        let overflow = !state.needs_keyframe && state.frames.len() == ENCODED_QUEUE_CAPACITY;
        if overflow {
            state.needs_keyframe = true;
            if let Some(next) = state.epoch.checked_add(1) {
                state.epoch = next;
            } else {
                state.frames.clear();
                state.closed = true;
            }
        }
        let replaces_prefix = state.needs_keyframe && keyframe;
        if state.closed || !accept_encoded_frame(&mut state.needs_keyframe, keyframe) {
            if let Some(trace) = trace {
                trace.finish(
                    lumina_core::stage_trace::Outcome::Rejected,
                    [
                        state.frames.len() as u64,
                        u64::from(overflow),
                        1,
                        u64::from(state.closed),
                    ],
                );
            }
            if state.closed {
                self.notify.notify_all();
            }
            return false;
        }
        if replaces_prefix {
            // A fresh self-contained AU supersedes retained older work even
            // after the decoder has partially drained that old prefix.
            state.frames.clear();
        }
        let epoch = state.epoch;
        state.frames.push_back((frame, epoch));
        if let Some(trace) = trace {
            trace.finish(
                lumina_core::stage_trace::Outcome::Success,
                [state.frames.len() as u64, u64::from(overflow), 0, 0],
            );
        }
        drop(state);
        self.notify.notify_one();
        true
    }

    /// Authentication or framing failed: references after that gap are unusable.
    pub fn invalidate(&self) {
        let mut state = self.state.lock();
        if !state.needs_keyframe {
            if let Some(next) = state.epoch.checked_add(1) {
                state.epoch = next;
            } else {
                state.closed = true;
                self.notify.notify_all();
            }
        }
        state.frames.clear();
        state.needs_keyframe = true;
    }

    /// Reference-chain identity survives popping a keyframe while the receiver
    /// invalidates its queued dependents during that keyframe's decode.
    pub fn epoch(&self) -> u64 {
        self.state.lock().epoch
    }

    pub fn close(&self) {
        self.state.lock().closed = true;
        self.notify.notify_all();
    }

    /// Return a frame and the remaining bounded queue depth for telemetry.
    pub fn wait_take(&self) -> Option<(T, usize, u64)> {
        let mut state = self.state.lock();
        loop {
            if let Some((frame, epoch)) = state.frames.pop_front() {
                return Some((frame, state.frames.len(), epoch));
            }
            if state.closed {
                return None;
            }
            self.notify.wait(&mut state);
        }
    }
}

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
    use super::{ENCODED_QUEUE_CAPACITY, EncodedQueue, LatestSlot, accept_encoded_frame};
    use std::sync::Arc;
    use std::time::Duration;

    #[test]
    fn decoder_overflow_rejects_future_dependents_until_a_fresh_keyframe() {
        let queue = EncodedQueue::default();
        assert!(!queue.push(0, false));
        assert!(queue.push(1, true));
        for i in 2..=ENCODED_QUEUE_CAPACITY {
            assert!(queue.push(i, false));
        }
        assert!(!queue.push(5, false));
        assert!(!queue.push(6, false));
        assert!(queue.push(7, true));
        assert!(queue.push(8, false));
        queue.close();
        assert_eq!(queue.wait_take(), Some((7, 1, 2)));
        assert_eq!(queue.wait_take(), Some((8, 0, 2)));
        assert_eq!(queue.wait_take(), None);
        assert!(!queue.push(9, true));
    }

    #[test]
    fn keyframe_at_overflow_resumes_immediately_and_authentication_gap_resets() {
        let queue = EncodedQueue::default();
        for i in 0..ENCODED_QUEUE_CAPACITY {
            assert!(queue.push(i, i == 0));
        }
        assert!(queue.push(10, true));
        assert_eq!(queue.wait_take(), Some((10, 0, 2)));
        assert!(queue.push(11, false));
        queue.invalidate();
        assert!(!queue.push(12, false));
        queue.close();
        assert_eq!(queue.wait_take(), None);
    }

    #[test]
    fn closing_decoder_queue_wakes_a_waiting_decoder() {
        let queue = Arc::new(EncodedQueue::<u8>::default());
        let consumer = Arc::clone(&queue);
        let (tx, rx) = std::sync::mpsc::channel();
        let worker = std::thread::spawn(move || tx.send(consumer.wait_take()).unwrap());
        queue.close();
        assert_eq!(rx.recv_timeout(Duration::from_secs(1)).unwrap(), None);
        worker.join().unwrap();
    }

    #[test]
    fn popped_keyframe_keeps_its_epoch_when_a_new_chain_breaks() {
        let queue = EncodedQueue::default();
        assert!(queue.push(1, true));
        let popped = queue.wait_take().unwrap();
        queue.invalidate();
        let broken = queue.epoch();
        assert!(broken > popped.2);
        for _ in 0..256 {
            assert!(!queue.push(2, false));
            queue.invalidate();
        }
        assert_eq!(queue.epoch(), broken);
        assert!(queue.push(3, true));
        assert_eq!(queue.wait_take(), Some((3, 0, broken)));
    }

    #[test]
    fn invalidation_clears_retained_prefix_even_when_overflow_already_broke_admission() {
        let queue = EncodedQueue::default();
        for i in 0..ENCODED_QUEUE_CAPACITY {
            assert!(queue.push(i, i == 0));
        }
        assert!(!queue.push(4, false));
        let broken = queue.epoch();
        queue.invalidate();
        assert_eq!(queue.epoch(), broken);
        assert!(!queue.push(5, false));
        queue.close();
        assert_eq!(
            queue.wait_take(),
            None,
            "authenticated framing loss retires even a preserved prefix"
        );
    }

    #[test]
    fn close_drains_only_the_original_admitted_prefix_and_never_reopens_admission() {
        let queue = EncodedQueue::default();
        let original_epoch = queue.epoch();
        for i in 0..ENCODED_QUEUE_CAPACITY {
            assert!(queue.push(i, i == 0));
        }
        assert!(!queue.push(4, false));
        let broken = queue.epoch();
        queue.close();
        assert!(!queue.push(5, true));
        for i in 0..ENCODED_QUEUE_CAPACITY {
            assert_eq!(
                queue.wait_take(),
                Some((i, ENCODED_QUEUE_CAPACITY - i - 1, original_epoch))
            );
            assert!(!queue.push(6, false));
            assert_eq!(queue.epoch(), broken);
        }
        assert_eq!(queue.wait_take(), None);
    }

    #[test]
    fn exhausted_reference_epoch_retires_prefix_and_admits_nothing() {
        let queue = Arc::new(EncodedQueue::default());
        // Boundary setup avoids u64::MAX actual overflows; all admission and
        // retirement behavior below goes through the production queue methods.
        queue.state.lock().epoch = u64::MAX;
        for i in 0..ENCODED_QUEUE_CAPACITY {
            assert!(queue.push(i, i == 0));
        }
        assert!(!queue.push(4, false));
        assert_eq!(queue.epoch(), u64::MAX);
        assert!(!queue.push(5, true));
        let watched = Arc::clone(&queue);
        let (sent, received) = std::sync::mpsc::channel();
        let worker = std::thread::spawn(move || sent.send(watched.wait_take()).unwrap());
        let observed = received.recv_timeout(Duration::from_millis(150));
        if observed.is_err() {
            queue.close();
        }
        worker.join().expect("exhausted queue observer must retire");
        assert_eq!(observed.unwrap(), None);
    }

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
