use super::{enabled, ConnectionProbe};
use lumina_core::stage_trace::{self, Outcome, Stage};
use parking_lot::Mutex;
use std::future::Future;
use std::pin::Pin;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::task::{Context, Poll, Wake, Waker};

#[derive(Default)]
pub(super) struct WakeTap {
    parent: Mutex<Option<Waker>>,
    pub(super) at_ns: AtomicU64,
    pub(super) wakes: AtomicU64,
}

impl WakeTap {
    pub(super) fn context_waker(self: &Arc<Self>, parent: &Waker) -> Waker {
        let mut current = self.parent.lock();
        if current
            .as_ref()
            .is_none_or(|current| !current.will_wake(parent))
        {
            *current = Some(parent.clone());
        }
        Waker::from(self.clone())
    }

    fn signal(&self) {
        if enabled() {
            if let Some(now) = stage_trace::timestamp_ns() {
                let _ =
                    self.at_ns
                        .compare_exchange(0, now.max(1), Ordering::AcqRel, Ordering::Relaxed);
                self.wakes.fetch_add(1, Ordering::Relaxed);
            }
        }
        let parent = self.parent.lock().clone();
        if let Some(parent) = parent {
            parent.wake();
        }
    }
}

impl Wake for WakeTap {
    fn wake(self: Arc<Self>) {
        self.signal();
    }
    fn wake_by_ref(self: &Arc<Self>) {
        self.signal();
    }
}

pub(crate) async fn receipt_read<F: Future>(
    future: F,
    probe: Option<&Arc<ConnectionProbe>>,
    video_owner: u64,
    stream_id: u64,
    offset: u64,
) -> F::Output {
    if probe.is_some() && enabled() {
        ReadFuture {
            inner: Box::pin(future),
            wake: Arc::new(WakeTap::default()),
            owner: video_owner,
            stream_id,
            offset,
            polls: 0,
        }
        .await
    } else {
        future.await
    }
}

struct ReadFuture<F> {
    inner: Pin<Box<F>>,
    wake: Arc<WakeTap>,
    owner: u64,
    stream_id: u64,
    offset: u64,
    polls: u64,
}
impl<F: Future> Future for ReadFuture<F> {
    type Output = F::Output;
    fn poll(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Self::Output> {
        if !enabled() {
            return self.inner.as_mut().poll(cx);
        }
        let start = stage_trace::timestamp_ns().unwrap_or(0);
        self.polls += 1;
        let wake = self.wake.at_ns.swap(0, Ordering::AcqRel);
        let waker = self.wake.context_waker(cx.waker());
        let result = self.inner.as_mut().poll(&mut Context::from_waker(&waker));
        stage_trace::record_at(
            Stage::ReceiptPoll,
            self.owner,
            start,
            stage_trace::timestamp_ns()
                .unwrap_or(start)
                .saturating_sub(start),
            if result.is_ready() {
                Outcome::Success
            } else {
                Outcome::NoOutput
            },
            [self.stream_id, self.offset, self.polls, wake],
        );
        result
    }
}
