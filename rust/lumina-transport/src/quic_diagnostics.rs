//! Private, opt-in causal transport probe. No transport policy or wire changes.
//! All events use stage_trace's existing hard bounds and final drop accounting.

use std::cell::RefCell;
use std::fmt;
use std::future::Future;
use std::io;
use std::net::SocketAddr;
use std::pin::Pin;
use std::sync::atomic::{AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, OnceLock};
use std::task::{Context, Poll};
use std::time::Duration;

use lumina_core::stage_trace::{self, Outcome, Span, Stage};
use quinn::{AsyncTimer, AsyncUdpSocket, Connection, Endpoint, Runtime};
use tracing::instrument::WithSubscriber;
use tracing::Dispatch;

mod socket;
mod stream_subscriber;
mod wake;
use socket::ProbeSocket;
use stream_subscriber::StreamSubscriber;
pub(crate) use wake::receipt_read;
use wake::WakeTap;

static OPT_IN: OnceLock<bool> = OnceLock::new();
const HEARTBEAT: Duration = Duration::from_millis(20);
const SLOW_POLL_NS: u64 = 2_000_000;

pub(crate) fn enabled() -> bool {
    *OPT_IN.get_or_init(|| std::env::var_os("LUMINA_QUIC_DIAGNOSTICS").is_some_and(|v| v == "1"))
        && stage_trace::enabled()
}

thread_local! {
    static BIND: RefCell<Option<Binding>> = const { RefCell::new(None) };
    static DRIVER: RefCell<Option<Arc<Driver>>> = const { RefCell::new(None) };
}

#[derive(Clone)]
struct Binding {
    endpoint: u64,
    driver: Arc<OnceLock<Arc<Driver>>>,
}

struct BindScope(Option<Binding>);
impl Drop for BindScope {
    fn drop(&mut self) {
        BIND.with(|slot| *slot.borrow_mut() = self.0.take());
    }
}

struct DriverScope(Option<Arc<Driver>>);
impl Drop for DriverScope {
    fn drop(&mut self) {
        DRIVER.with(|slot| *slot.borrow_mut() = self.0.take());
    }
}

fn driver_id() -> u64 {
    DRIVER.with(|slot| slot.borrow().as_ref().map_or(0, |driver| driver.owner))
}

fn driver_poll() -> u64 {
    DRIVER.with(|slot| {
        slot.borrow()
            .as_ref()
            .map_or(0, |driver| driver.polls.load(Ordering::Relaxed))
    })
}

pub(crate) struct EndpointProbe {
    owner: u64,
    handle: tokio::runtime::Handle,
    dispatch: Dispatch,
}

impl EndpointProbe {
    fn new() -> io::Result<Arc<Self>> {
        let forward = tracing::dispatcher::get_default(Clone::clone);
        let probe = Arc::new(Self {
            owner: stage_trace::owner_id(),
            handle: tokio::runtime::Handle::try_current().map_err(io::Error::other)?,
            dispatch: Dispatch::new(StreamSubscriber::new(forward)),
        });
        Span::start(Stage::QuicEndpoint, probe.owner, 0).finish(Outcome::Success, [0; 4]);
        Ok(probe)
    }

    /// Quinn spawns its connection driver synchronously in connect()/accept().
    /// Capture that exact spawn, instead of guessing driver IDs by creation order.
    pub(crate) fn bind<T>(self: &Arc<Self>, create: impl FnOnce() -> T) -> (T, PendingProbe) {
        let driver = Arc::new(OnceLock::new());
        let binding = Binding {
            endpoint: self.owner,
            driver: driver.clone(),
        };
        let _scope = BindScope(BIND.with(|slot| slot.replace(Some(binding))));
        (
            create(),
            PendingProbe {
                endpoint: self.clone(),
                driver,
            },
        )
    }
}

pub(crate) struct PendingProbe {
    endpoint: Arc<EndpointProbe>,
    driver: Arc<OnceLock<Arc<Driver>>>,
}

impl PendingProbe {
    pub(crate) fn connected(self, connection: &Connection) -> Option<Arc<ConnectionProbe>> {
        if !enabled() {
            return None;
        }
        let driver = match self.driver.get() {
            Some(driver) => driver.clone(),
            None => {
                // Missing ownership evidence must be explicit, never guessed.
                Span::start(Stage::QuicConnection, self.endpoint.owner, 0)
                    .finish(Outcome::Rejected, [0; 4]);
                return None;
            }
        };
        Span::start(Stage::QuicConnection, driver.owner, 0)
            .finish(Outcome::Success, [self.endpoint.owner, 0, 0, 0]);
        let probe = Arc::new(ConnectionProbe {
            endpoint: self.endpoint,
            driver,
            fps: AtomicU32::new(60),
        });
        let weak = Arc::downgrade(&probe);
        let connection = connection.clone();
        // This is the runtime that constructed the endpoint, not a video pump's
        // separate runtime. The task retains only a Weak probe and ends when the
        // owner retires or the existing recorder closes admission.
        probe.endpoint.handle.spawn(async move {
            let mut deadline = tokio::time::Instant::now() + HEARTBEAT;
            let mut tick = 0u64;
            loop {
                tokio::time::sleep_until(deadline).await;
                let Some(probe) = weak.upgrade().filter(|_| enabled()) else {
                    break;
                };
                let now = tokio::time::Instant::now();
                let lateness = nanos(now.saturating_duration_since(deadline));
                let allowance = super::video_receipts::allowance(
                    connection.rtt(),
                    probe.fps.load(Ordering::Relaxed),
                );
                Span::start(Stage::QuicHeartbeat, probe.driver.owner, 0).finish(
                    Outcome::Success,
                    [
                        probe.driver.polls.load(Ordering::Relaxed),
                        probe.driver.wake.wakes.load(Ordering::Relaxed),
                        lateness,
                        allowance,
                    ],
                );
                // 80ms snapshots distinguish reverse-path RTT/loss while keeping
                // the probe bounded. Blocked waits take an additional entry sample.
                if tick.is_multiple_of(4) {
                    probe.snapshot(&connection);
                }
                tick = tick.saturating_add(1);
                deadline = now + HEARTBEAT;
            }
        });
        Some(probe)
    }
}

pub(crate) struct ConnectionProbe {
    endpoint: Arc<EndpointProbe>,
    driver: Arc<Driver>,
    fps: AtomicU32,
}

impl ConnectionProbe {
    pub(crate) fn stream(&self, video_owner: u64, stream_id: u64, sending: bool) {
        Span::start(Stage::QuicStream, video_owner, 0).finish(
            Outcome::Success,
            [
                self.endpoint.owner,
                self.driver.owner,
                stream_id,
                u64::from(sending),
            ],
        );
    }

    pub(crate) fn set_fps(&self, fps: u32) {
        if enabled() {
            self.fps.store(fps, Ordering::Relaxed);
        }
    }

    pub(crate) fn snapshot(&self, connection: &Connection) {
        if !enabled() {
            return;
        }
        let stats = connection.stats();
        let owner = self.driver.owner;
        for (stage, detail) in [
            (
                Stage::QuicPath,
                [
                    nanos(stats.path.rtt),
                    nanos(stats.path.min_rtt),
                    stats.path.cwnd,
                    stats.path.lost_packets,
                ],
            ),
            (
                Stage::QuicLoss,
                [
                    stats.path.lost_bytes,
                    stats.path.congestion_events,
                    stats.path.sent_packets,
                    u64::from(stats.path.current_mtu),
                ],
            ),
            (
                Stage::QuicUdpCounters,
                [
                    stats.udp_tx.datagrams,
                    stats.udp_rx.datagrams,
                    stats.udp_tx.bytes,
                    stats.udp_rx.bytes,
                ],
            ),
            (
                Stage::QuicStreamCounters,
                [
                    stats.frame_tx.stream,
                    stats.frame_rx.stream,
                    stats.frame_tx.acks,
                    stats.frame_rx.acks,
                ],
            ),
            (
                Stage::QuicCreditCounters,
                [
                    stats.frame_tx.max_data,
                    stats.frame_rx.max_data,
                    stats.frame_tx.max_stream_data,
                    stats.frame_rx.max_stream_data,
                ],
            ),
            (
                Stage::FlowCredit,
                [
                    stats.frame_tx.data_blocked,
                    stats.frame_tx.stream_data_blocked,
                    stats.frame_rx.data_blocked,
                    stats.frame_rx.stream_data_blocked,
                ],
            ),
        ] {
            Span::start(stage, owner, 0).finish(Outcome::Success, detail);
        }
    }
}

/// Disabled construction uses Quinn's helpers verbatim. Enabled construction
/// reproduces their socket setup, including the client dual-stack attempt.
pub(crate) fn client(addr: SocketAddr) -> io::Result<(Endpoint, Option<Arc<EndpointProbe>>)> {
    if !enabled() {
        return Endpoint::client(addr).map(|endpoint| (endpoint, None));
    }
    let socket = socket2::Socket::new(
        socket2::Domain::for_address(addr),
        socket2::Type::DGRAM,
        Some(socket2::Protocol::UDP),
    )?;
    if addr.is_ipv6() {
        let _ = socket.set_only_v6(false);
    }
    socket.bind(&addr.into())?;
    endpoint(socket.into(), None)
}

pub(crate) fn server(
    config: quinn::ServerConfig,
    addr: SocketAddr,
) -> io::Result<(Endpoint, Option<Arc<EndpointProbe>>)> {
    if !enabled() {
        return Endpoint::server(config, addr).map(|endpoint| (endpoint, None));
    }
    endpoint(std::net::UdpSocket::bind(addr)?, Some(config))
}

fn endpoint(
    socket: std::net::UdpSocket,
    config: Option<quinn::ServerConfig>,
) -> io::Result<(Endpoint, Option<Arc<EndpointProbe>>)> {
    let probe = EndpointProbe::new()?;
    let inner =
        quinn::default_runtime().ok_or_else(|| io::Error::other("no async runtime found"))?;
    let runtime: Arc<dyn Runtime> = Arc::new(ProbeRuntime {
        inner,
        probe: probe.clone(),
    });
    let endpoint = Endpoint::new(quinn::EndpointConfig::default(), config, socket, runtime)?;
    Ok((endpoint, Some(probe)))
}

struct ProbeRuntime {
    inner: Arc<dyn Runtime>,
    probe: Arc<EndpointProbe>,
}

impl fmt::Debug for ProbeRuntime {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("ProbeRuntime")
            .field("owner", &self.probe.owner)
            .finish()
    }
}

impl Runtime for ProbeRuntime {
    fn new_timer(&self, at: std::time::Instant) -> Pin<Box<dyn AsyncTimer>> {
        self.inner.new_timer(at)
    }

    fn now(&self) -> std::time::Instant {
        self.inner.now()
    }

    fn wrap_udp_socket(&self, socket: std::net::UdpSocket) -> io::Result<Arc<dyn AsyncUdpSocket>> {
        Ok(Arc::new(ProbeSocket {
            inner: self.inner.wrap_udp_socket(socket)?,
            owner: self.probe.owner,
            receives: AtomicU64::new(0),
        }))
    }

    fn spawn(&self, future: Pin<Box<dyn Future<Output = ()> + Send>>) {
        if !enabled() {
            self.inner.spawn(future);
            return;
        }
        let driver = Arc::new(Driver {
            owner: stage_trace::owner_id(),
            polls: AtomicU64::new(0),
            wake: Arc::new(WakeTap::default()),
        });
        BIND.with(|slot| {
            if let Some(binding) = slot
                .borrow()
                .as_ref()
                .filter(|b| b.endpoint == self.probe.owner)
            {
                let _ = binding.driver.set(driver.clone());
            }
        });
        self.inner.spawn(Box::pin(
            DriverFuture {
                inner: future,
                driver,
            }
            .with_subscriber(self.probe.dispatch.clone()),
        ));
    }
}

struct Driver {
    owner: u64,
    polls: AtomicU64,
    wake: Arc<WakeTap>,
}

struct DriverFuture {
    inner: Pin<Box<dyn Future<Output = ()> + Send>>,
    driver: Arc<Driver>,
}

impl Future for DriverFuture {
    type Output = ();
    // WakeTap measures an aggregated first pending driver wake. Protocol,
    // timer, application and socket signals all share this waker.
    fn poll(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<()> {
        if !enabled() {
            return self.inner.as_mut().poll(cx);
        }
        let start = stage_trace::timestamp_ns().unwrap_or(0);
        let ordinal = self.driver.polls.fetch_add(1, Ordering::Relaxed) + 1;
        let wake = self.driver.wake.at_ns.swap(0, Ordering::AcqRel);
        let waker = self.driver.wake.context_waker(cx.waker());
        let _scope = DriverScope(DRIVER.with(|slot| slot.replace(Some(self.driver.clone()))));
        let result = self.inner.as_mut().poll(&mut Context::from_waker(&waker));
        let end = stage_trace::timestamp_ns().unwrap_or(start);
        let delay = if wake == 0 {
            0
        } else {
            start.saturating_sub(wake)
        };
        if ordinal == 1 || delay >= SLOW_POLL_NS || end.saturating_sub(start) >= SLOW_POLL_NS {
            stage_trace::record_at(
                Stage::QuicDriverSchedule,
                self.driver.owner,
                start,
                end.saturating_sub(start),
                if result.is_ready() {
                    Outcome::Success
                } else {
                    Outcome::NoOutput
                },
                [ordinal, wake, delay, end.saturating_sub(start)],
            );
        }
        result
    }
}

fn nanos(value: Duration) -> u64 {
    value.as_nanos().try_into().unwrap_or(u64::MAX)
}

#[cfg(test)]
#[path = "quic_diagnostics/tests.rs"]
mod tests;
