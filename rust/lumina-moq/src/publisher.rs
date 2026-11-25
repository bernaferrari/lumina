//! MoQT publisher — mirrors `moq-clock-ietf` with Lumina `VideoPacket` payloads.
//!
//! The publisher survives relay drops: every session end other than the
//! source closing schedules a reconnect with capped exponential backoff.
//! Connecting is time-bounded, and whenever the reader cannot forward a
//! decodable chain (start of a session, broadcast lag) it asks the encoder
//! for a keyframe instead of silently waiting for the next natural one.

use std::future::Future;
use std::net::SocketAddr;
use std::sync::Arc;
use std::time::Duration;

use anyhow::Context;
use tracing::{info, warn};

use moq_native_ietf::quic;
use moq_transport::{coding::TrackNamespace, serve, session::Publisher};
use tokio::sync::broadcast;
use url::Url;

use crate::catalog::{DEFAULT_NAMESPACE, TRACK_VIDEO};
use crate::packet::encode_packet;
use lumina_core::protocol::VideoPacket;
use lumina_transport::latest::accept_encoded_frame;

/// Asks the encoder feeding the publisher for a fresh keyframe.
pub type KeyframeRequester = Arc<dyn Fn() + Send + Sync>;

/// Upper bound for QUIC + MoQT session setup with the relay.
pub const DEFAULT_CONNECT_TIMEOUT: Duration = Duration::from_secs(10);

/// Capped exponential backoff between publisher sessions.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ReconnectPolicy {
    /// Delay after the first failure.
    pub initial: Duration,
    /// Cap for the delay.
    pub max: Duration,
    /// A session that lasted at least this long resets the backoff.
    pub stable_after: Duration,
}

impl Default for ReconnectPolicy {
    fn default() -> Self {
        Self {
            initial: Duration::from_millis(500),
            max: Duration::from_secs(30),
            stable_after: Duration::from_secs(10),
        }
    }
}

impl ReconnectPolicy {
    /// Delay before reconnecting after `failures` consecutive failures (>= 1).
    pub fn delay(&self, failures: u32) -> Duration {
        let exponent = failures.saturating_sub(1).min(20);
        self.initial.saturating_mul(1u32 << exponent).min(self.max)
    }
}

/// Publisher behaviour knobs.
#[derive(Clone)]
pub struct PublisherOptions {
    pub connect_timeout: Duration,
    pub reconnect: ReconnectPolicy,
    pub request_keyframe: Option<KeyframeRequester>,
}

impl Default for PublisherOptions {
    fn default() -> Self {
        Self {
            connect_timeout: DEFAULT_CONNECT_TIMEOUT,
            reconnect: ReconnectPolicy::default(),
            request_keyframe: None,
        }
    }
}

/// Decodability gate for the published track, shared across sessions.
struct FrameGate {
    needs_keyframe: bool,
    request_keyframe: Option<KeyframeRequester>,
}

impl FrameGate {
    fn new(request_keyframe: Option<KeyframeRequester>) -> Self {
        Self {
            needs_keyframe: true,
            request_keyframe,
        }
    }

    /// The chain is broken (new session, or the reader lagged): drop frames
    /// until a keyframe, and ask the encoder for one now.
    fn resync(&mut self) {
        self.needs_keyframe = true;
        if let Some(request) = &self.request_keyframe {
            request();
        }
    }

    fn accept(&mut self, keyframe: bool) -> bool {
        accept_encoded_frame(&mut self.needs_keyframe, keyframe)
    }
}

/// State carried from one publisher session to the next.
struct PublishState {
    video_rx: broadcast::Receiver<VideoPacket>,
    gate: FrameGate,
}

/// Why one publisher session ended.
#[derive(Debug)]
enum SessionEnd {
    /// The packet source closed: stop publishing.
    SourceClosed,
    /// The relay connection failed or dropped after running for `ran`.
    Dropped { error: anyhow::Error, ran: Duration },
}

/// Publish encoded frames to a MoQT relay (or peer) at `relay_url` until the
/// packet source closes, reconnecting after relay drops.
///
/// Example: `https://127.0.0.1:4443/` with TLS trusting the relay/host cert.
pub async fn run_moq_publisher(
    relay_url: Url,
    bind: SocketAddr,
    tls: moq_native_ietf::tls::Config,
    namespace: &str,
    video_rx: broadcast::Receiver<VideoPacket>,
) -> anyhow::Result<()> {
    run_moq_publisher_with(
        relay_url,
        bind,
        tls,
        namespace,
        video_rx,
        PublisherOptions::default(),
    )
    .await
}

/// [`run_moq_publisher`] with explicit options (keyframe requests, timeouts).
pub async fn run_moq_publisher_with(
    relay_url: Url,
    bind: SocketAddr,
    tls: moq_native_ietf::tls::Config,
    namespace: &str,
    video_rx: broadcast::Receiver<VideoPacket>,
    options: PublisherOptions,
) -> anyhow::Result<()> {
    let state = PublishState {
        video_rx,
        gate: FrameGate::new(options.request_keyframe.clone()),
    };
    let connect_timeout = options.connect_timeout;
    reconnect_loop(options.reconnect, state, |state| {
        publish_session(
            relay_url.clone(),
            bind,
            tls.clone(),
            namespace.to_owned(),
            connect_timeout,
            state,
        )
    })
    .await;
    Ok(())
}

/// Run sessions until the source closes, backing off between failures.
async fn reconnect_loop<F, Fut>(policy: ReconnectPolicy, mut state: PublishState, mut session: F)
where
    F: FnMut(PublishState) -> Fut,
    Fut: Future<Output = (PublishState, SessionEnd)>,
{
    let mut failures = 0u32;
    loop {
        let (returned, end) = session(state).await;
        state = returned;
        match end {
            SessionEnd::SourceClosed => return,
            SessionEnd::Dropped { error, ran } => {
                if ran >= policy.stable_after {
                    failures = 0;
                }
                failures = failures.saturating_add(1);
                let delay = policy.delay(failures);
                warn!("MOQ publisher session ended ({error:#}); reconnecting in {delay:?}");
                tokio::time::sleep(delay).await;
                if state.video_rx.is_closed() && state.video_rx.is_empty() {
                    return;
                }
            }
        }
    }
}

/// Bound a connect step so an unresponsive relay cannot hang the publisher.
async fn connect_within<T>(
    timeout: Duration,
    step: &str,
    connect: impl Future<Output = anyhow::Result<T>>,
) -> anyhow::Result<T> {
    tokio::time::timeout(timeout, connect)
        .await
        .map_err(|_| anyhow::anyhow!("{step} timed out after {timeout:?}"))?
}

async fn publish_session(
    relay_url: Url,
    bind: SocketAddr,
    tls: moq_native_ietf::tls::Config,
    namespace: String,
    connect_timeout: Duration,
    mut state: PublishState,
) -> (PublishState, SessionEnd) {
    let started = tokio::time::Instant::now();
    let result = publish_once(
        &relay_url,
        bind,
        tls,
        &namespace,
        connect_timeout,
        &mut state,
    )
    .await;
    let end = match result {
        Ok(()) => SessionEnd::SourceClosed,
        Err(error) => SessionEnd::Dropped {
            error,
            ran: started.elapsed(),
        },
    };
    (state, end)
}

/// One relay session. `Ok` only when the packet source closed.
async fn publish_once(
    relay_url: &Url,
    bind: SocketAddr,
    tls: moq_native_ietf::tls::Config,
    namespace: &str,
    connect_timeout: Duration,
    state: &mut PublishState,
) -> anyhow::Result<()> {
    let quic = quic::Endpoint::new(quic::Config::new(bind, None, tls)?)?;

    info!(%relay_url, "MOQ publisher connecting");
    let (session, _cid, transport) = connect_within(
        connect_timeout,
        "MoQT relay connect",
        quic.client.connect(relay_url, None),
    )
    .await?;
    let (moq_session, mut publisher) =
        connect_within(connect_timeout, "MoQT publisher setup", async {
            Publisher::connect(session, transport)
                .await
                .context("MoQT publisher session")
        })
        .await?;
    info!(%relay_url, "MOQ publisher connected");

    let ns = TrackNamespace::from_utf8_path(namespace);
    let (mut tracks_writer, _, tracks_reader) = serve::Tracks { namespace: ns }.produce();
    let track_writer = tracks_writer
        .create(TRACK_VIDEO)
        .context("create video track")?;
    let mut subgroups = track_writer.subgroups().context("video subgroups")?;

    // Subscribers of a fresh session need a decodable starting point now.
    state.gate.resync();
    let mut group_id: u64 = 0;
    let publish_loop = async {
        loop {
            match next_publishable(&mut state.video_rx, &mut state.gate).await {
                Some(packet) => {
                    let payload = encode_packet(&packet);
                    let mut subgroup = subgroups
                        .create(moq_transport::serve::Subgroup {
                            group_id,
                            subgroup_id: 0,
                            priority: 0,
                        })
                        .context("create subgroup")?;
                    subgroup.write(payload).context("write video frame")?;
                    group_id = group_id.saturating_add(1);
                }
                None => return Ok::<(), anyhow::Error>(()),
            }
        }
    };

    tokio::select! {
        res = moq_session.run() => {
            res.context("moq session")?;
            anyhow::bail!("relay closed the MoQT session")
        }
        res = publish_loop => res,
        res = publisher.publish_namespace(tracks_reader) => {
            res.context("announce tracks")?;
            anyhow::bail!("relay ended the namespace announcement")
        }
    }
}

/// Next packet that keeps the published chain decodable; `None` once the
/// source closed. A lag drops the broken chain and requests a keyframe.
async fn next_publishable(
    video_rx: &mut broadcast::Receiver<VideoPacket>,
    gate: &mut FrameGate,
) -> Option<VideoPacket> {
    loop {
        match video_rx.recv().await {
            Ok(packet) => {
                if gate.accept(packet.keyframe) {
                    return Some(packet);
                }
            }
            Err(broadcast::error::RecvError::Lagged(_)) => gate.resync(),
            Err(broadcast::error::RecvError::Closed) => return None,
        }
    }
}

/// Default namespace for Lumina desktop sessions.
pub fn default_namespace() -> &'static str {
    DEFAULT_NAMESPACE
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicUsize, Ordering};

    fn packet(timestamp_us: u64, keyframe: bool) -> VideoPacket {
        VideoPacket {
            timestamp_us,
            width: 16,
            height: 16,
            keyframe,
            encrypted: false,
            payload: vec![1, 2, 3],
        }
    }

    fn counting_requester() -> (KeyframeRequester, Arc<AtomicUsize>) {
        let count = Arc::new(AtomicUsize::new(0));
        let counted = count.clone();
        (
            Arc::new(move || {
                counted.fetch_add(1, Ordering::SeqCst);
            }),
            count,
        )
    }

    #[test]
    fn reconnect_backoff_is_exponential_and_capped() {
        let policy = ReconnectPolicy {
            initial: Duration::from_millis(500),
            max: Duration::from_secs(30),
            stable_after: Duration::from_secs(10),
        };
        assert_eq!(policy.delay(1), Duration::from_millis(500));
        assert_eq!(policy.delay(2), Duration::from_secs(1));
        assert_eq!(policy.delay(3), Duration::from_secs(2));
        assert_eq!(policy.delay(7), Duration::from_secs(30), "capped");
        assert_eq!(policy.delay(u32::MAX), Duration::from_secs(30));
    }

    #[tokio::test]
    async fn lagging_reader_requests_a_keyframe_and_skips_the_broken_chain() {
        let (requester, requests) = counting_requester();
        let mut gate = FrameGate::new(Some(requester));
        let (tx, mut rx) = broadcast::channel(2);
        // Start of stream: the gate needs a keyframe; deltas are dropped.
        tx.send(packet(1, false)).unwrap();
        tx.send(packet(2, true)).unwrap();
        let first = next_publishable(&mut rx, &mut gate).await.unwrap();
        assert_eq!(first.timestamp_us, 2);
        assert_eq!(requests.load(Ordering::SeqCst), 0);

        // The reader falls behind: four sends into a two-slot channel.
        for timestamp in 3..=6 {
            tx.send(packet(timestamp, false)).unwrap();
        }
        tx.send(packet(7, true)).unwrap();
        let resumed = next_publishable(&mut rx, &mut gate).await.unwrap();
        assert_eq!(
            resumed.timestamp_us, 7,
            "frames after a lag are dropped until a keyframe"
        );
        assert_eq!(
            requests.load(Ordering::SeqCst),
            1,
            "a lag asks the encoder for a keyframe instead of waiting for one"
        );

        drop(tx);
        assert!(next_publishable(&mut rx, &mut gate).await.is_none());
    }

    #[tokio::test]
    async fn connect_is_time_bounded() {
        let result = connect_within(
            Duration::from_millis(20),
            "MoQT relay connect",
            std::future::pending::<anyhow::Result<()>>(),
        )
        .await;
        let error = result.expect_err("a silent relay must not hang the publisher");
        assert!(error.to_string().contains("timed out"), "{error}");
    }

    #[tokio::test(start_paused = true)]
    async fn publisher_reconnects_with_backoff_until_the_source_closes() {
        let (requester, requests) = counting_requester();
        let (tx, rx) = broadcast::channel::<VideoPacket>(4);
        let state = PublishState {
            video_rx: rx,
            gate: FrameGate::new(Some(requester)),
        };
        let policy = ReconnectPolicy {
            initial: Duration::from_millis(100),
            max: Duration::from_millis(400),
            stable_after: Duration::from_secs(10),
        };
        let attempts = Arc::new(std::sync::Mutex::new(Vec::new()));
        let recorded = attempts.clone();
        let started = tokio::time::Instant::now();
        let mut tx = Some(tx);
        reconnect_loop(policy, state, move |mut state| {
            let attempt = {
                let mut attempts = recorded.lock().unwrap();
                attempts.push(started.elapsed());
                attempts.len()
            };
            // Four relay drops, then the source closes during session five.
            let closing = (attempt == 5).then(|| tx.take()).flatten();
            async move {
                state.gate.resync();
                if attempt < 5 {
                    return (
                        state,
                        SessionEnd::Dropped {
                            error: anyhow::anyhow!("relay dropped"),
                            ran: Duration::ZERO,
                        },
                    );
                }
                drop(closing);
                let end = match next_publishable(&mut state.video_rx, &mut state.gate).await {
                    None => SessionEnd::SourceClosed,
                    Some(_) => unreachable!("no packets were sent"),
                };
                (state, end)
            }
        })
        .await;
        let attempts = attempts.lock().unwrap().clone();
        assert_eq!(attempts.len(), 5, "reconnected after every drop");
        let gaps: Vec<_> = attempts.windows(2).map(|pair| pair[1] - pair[0]).collect();
        assert_eq!(
            gaps,
            vec![
                Duration::from_millis(100),
                Duration::from_millis(200),
                Duration::from_millis(400),
                Duration::from_millis(400),
            ],
            "capped exponential backoff between attempts"
        );
        assert_eq!(
            requests.load(Ordering::SeqCst),
            5,
            "every new session asks for a keyframe"
        );
    }

    #[tokio::test(start_paused = true)]
    async fn a_stable_session_resets_the_backoff() {
        let (tx, rx) = broadcast::channel::<VideoPacket>(1);
        let state = PublishState {
            video_rx: rx,
            gate: FrameGate::new(None),
        };
        let policy = ReconnectPolicy {
            initial: Duration::from_millis(100),
            max: Duration::from_secs(5),
            stable_after: Duration::from_secs(1),
        };
        let attempts = Arc::new(std::sync::Mutex::new(Vec::new()));
        let recorded = attempts.clone();
        let started = tokio::time::Instant::now();
        let mut tx = Some(tx);
        reconnect_loop(policy, state, move |state| {
            let attempt = {
                let mut attempts = recorded.lock().unwrap();
                attempts.push(started.elapsed());
                attempts.len()
            };
            let closing = (attempt == 4).then(|| tx.take()).flatten();
            async move {
                drop(closing);
                let end = if attempt == 4 {
                    SessionEnd::SourceClosed
                } else {
                    SessionEnd::Dropped {
                        error: anyhow::anyhow!("relay dropped"),
                        // The third session ran long enough to be stable.
                        ran: if attempt == 3 {
                            Duration::from_secs(2)
                        } else {
                            Duration::ZERO
                        },
                    }
                };
                (state, end)
            }
        })
        .await;
        let attempts = attempts.lock().unwrap().clone();
        let gaps: Vec<_> = attempts.windows(2).map(|pair| pair[1] - pair[0]).collect();
        assert_eq!(
            gaps,
            vec![
                Duration::from_millis(100),
                Duration::from_millis(200),
                Duration::from_millis(100),
            ]
        );
    }

    #[test]
    fn reconnect_policy_handles_zero_failures_and_defaults_are_bounded() {
        let defaults = PublisherOptions::default();
        assert_eq!(defaults.connect_timeout, DEFAULT_CONNECT_TIMEOUT);
        assert!(defaults.request_keyframe.is_none());
        assert_eq!(defaults.reconnect.delay(0), defaults.reconnect.initial);
        assert_eq!(defaults.reconnect.delay(1), defaults.reconnect.initial);
        assert!(defaults.reconnect.max >= defaults.reconnect.initial);
    }

    #[test]
    fn frame_gate_allows_deltas_after_keyframe_and_resyncs_on_demand() {
        let (requester, requests) = counting_requester();
        let mut gate = FrameGate::new(Some(requester));
        assert!(!gate.accept(false), "initial delta must be dropped");
        assert!(gate.accept(true), "initial keyframe must be accepted");
        assert!(gate.accept(false), "delta after keyframe must pass");
        assert_eq!(requests.load(Ordering::SeqCst), 0);

        gate.resync();
        assert_eq!(requests.load(Ordering::SeqCst), 1);
        assert!(!gate.accept(false), "delta after resync must be dropped");
        assert!(gate.accept(true), "keyframe after resync must pass");
    }
}
