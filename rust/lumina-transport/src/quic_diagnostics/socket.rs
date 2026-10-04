use super::{driver_id, driver_poll, enabled};
use lumina_core::stage_trace::{self, Outcome, Stage};
use quinn::udp::{RecvMeta, Transmit};
use quinn::{AsyncUdpSocket, UdpPoller};
use std::fmt;
use std::io::{self, IoSliceMut};
use std::net::SocketAddr;
use std::pin::Pin;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::task::{Context, Poll};

pub(super) struct ProbeSocket {
    pub(super) inner: Arc<dyn AsyncUdpSocket>,
    pub(super) owner: u64,
    pub(super) receives: AtomicU64,
}

impl fmt::Debug for ProbeSocket {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("ProbeSocket")
            .field("owner", &self.owner)
            .finish()
    }
}

impl AsyncUdpSocket for ProbeSocket {
    fn create_io_poller(self: Arc<Self>) -> Pin<Box<dyn UdpPoller>> {
        Box::pin(ProbePoller {
            inner: self.inner.clone().create_io_poller(),
            owner: self.owner,
        })
    }

    // Success is OS send admission, not peer delivery. STREAM preparation and
    // socket sends may run on different drivers. Owner/poll IDs do not identify
    // a frame's exact datagram, including buffered or retransmitted packets.
    fn try_send(&self, transmit: &Transmit) -> io::Result<()> {
        if !enabled() {
            return self.inner.try_send(transmit);
        }
        let start = stage_trace::timestamp_ns().unwrap_or(0);
        let result = self.inner.try_send(transmit);
        let outcome = match &result {
            Ok(()) => Outcome::Success,
            Err(error) if error.kind() == io::ErrorKind::WouldBlock => Outcome::Rejected,
            Err(_) => Outcome::Error,
        };
        stage_trace::record_at(
            Stage::QuicSocketSend,
            self.owner,
            start,
            stage_trace::timestamp_ns()
                .unwrap_or(start)
                .saturating_sub(start),
            outcome,
            [
                driver_id(),
                driver_poll(),
                transmit.contents.len() as u64,
                transmit
                    .segment_size
                    .map_or(1, |size| transmit.contents.len().div_ceil(size.max(1)))
                    as u64,
            ],
        );
        result
    }

    fn poll_recv(
        &self,
        cx: &mut Context<'_>,
        bufs: &mut [IoSliceMut<'_>],
        meta: &mut [RecvMeta],
    ) -> Poll<io::Result<usize>> {
        if !enabled() {
            return self.inner.poll_recv(cx, bufs, meta);
        }
        let start = stage_trace::timestamp_ns().unwrap_or(0);
        let result = self.inner.poll_recv(cx, bufs, meta);
        let ordinal = self.receives.fetch_add(1, Ordering::Relaxed) + 1;
        let (outcome, bytes, segments) = match &result {
            Poll::Ready(Ok(count)) => {
                let received = &meta[..*count];
                (
                    Outcome::Success,
                    received.iter().map(|item| item.len as u64).sum(),
                    received
                        .iter()
                        .map(|item| {
                            if item.stride == 0 {
                                u64::from(item.len != 0)
                            } else {
                                item.len.div_ceil(item.stride) as u64
                            }
                        })
                        .sum(),
                )
            }
            Poll::Ready(Err(_)) => (Outcome::Error, 0, 0),
            Poll::Pending => (Outcome::NoOutput, 0, 0),
        };
        if result.is_ready() || ordinal == 1 {
            stage_trace::record_at(
                Stage::QuicSocketRecv,
                self.owner,
                start,
                stage_trace::timestamp_ns()
                    .unwrap_or(start)
                    .saturating_sub(start),
                outcome,
                [driver_id(), driver_poll(), bytes, segments],
            );
        }
        result
    }

    fn local_addr(&self) -> io::Result<SocketAddr> {
        self.inner.local_addr()
    }
    fn max_transmit_segments(&self) -> usize {
        self.inner.max_transmit_segments()
    }
    fn max_receive_segments(&self) -> usize {
        self.inner.max_receive_segments()
    }
    fn may_fragment(&self) -> bool {
        self.inner.may_fragment()
    }
}

// The driver waker is shared by protocol, timer and socket readiness. These
// records identify writable poll results; the shared wake tap cannot identify
// a unique socket-origin wake.
struct ProbePoller {
    inner: Pin<Box<dyn UdpPoller>>,
    owner: u64,
}
impl fmt::Debug for ProbePoller {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("ProbePoller")
    }
}
impl UdpPoller for ProbePoller {
    fn poll_writable(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        if !enabled() {
            return self.inner.as_mut().poll_writable(cx);
        }
        let start = stage_trace::timestamp_ns().unwrap_or(0);
        let result = self.inner.as_mut().poll_writable(cx);
        stage_trace::record_at(
            Stage::QuicSocketWritable,
            self.owner,
            start,
            stage_trace::timestamp_ns()
                .unwrap_or(start)
                .saturating_sub(start),
            match &result {
                Poll::Ready(Ok(())) => Outcome::Success,
                Poll::Ready(Err(_)) => Outcome::Error,
                Poll::Pending => Outcome::NoOutput,
            },
            [driver_id(), driver_poll(), 0, 0],
        );
        result
    }
}
