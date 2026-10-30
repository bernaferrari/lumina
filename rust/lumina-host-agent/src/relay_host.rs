use std::collections::{HashMap, HashSet, VecDeque};
use std::sync::Arc;
use std::time::{Duration, Instant};

use lumina_core::protocol::VideoPacket;
use lumina_crypto::{Encryptor, encrypt_video_packet};
use lumina_encode::EncodedAudioFrame;
use lumina_transport::latest::accept_encoded_frame;
use lumina_transport::webrtc::{MAX_SCTP_MESSAGE_SIZE, WebRtcConfig, WebRtcConnection};
use serde::Deserialize;
use serde_json::Value;
use tokio::sync::broadcast;
use tokio::task::JoinHandle;
use tracing::{debug, info, warn};

use crate::control::{HostPermissions, effective_permissions};
use crate::session_limits::SessionLimitPolicy;
use crate::trust_store::{LEGACY_DEVICE_ID, LiveTrustState, TrustedCredential};
use crate::viewer_video::ViewerVideoFactory;
use crate::webrtc_control;

const MAX_PENDING_RESPONSE_BYTES: usize = 256 * 1024;
const MAX_PENDING_SESSIONS: usize = 128;
const MAX_CONNECTING_SESSIONS: usize = 8;
const MAX_HISTORY_SESSIONS: usize = 2048;
const PRE_AUTH_TIMEOUT: Duration = Duration::from_secs(45);
const HISTORY_RETENTION: Duration = Duration::from_secs(10 * 60);

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PendingSession {
    session_id: String,
    session_token: String,
    relay_endpoint: String,
    #[serde(default)]
    ice_servers: Vec<Value>,
    #[serde(default)]
    agreed_transport: String,
}

/// `GET /v1/devices/pending?all=true` envelope: `{"sessions": [...]}`.
/// `sessions` defaults to empty so an older relay that answers with a single
/// object degrades to "no pending" instead of failing the whole poll loop.
#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PendingSessions {
    #[serde(default)]
    sessions: Vec<PendingSession>,
    /// Rows beyond [`MAX_PENDING_SESSIONS`] that this poll ignored.
    #[serde(skip)]
    overflow: usize,
}

fn ice_servers_json(servers: &[Value]) -> Option<String> {
    if servers.is_empty() {
        return None;
    }
    serde_json::to_string(servers).ok()
}

/// Deserialize the `GET /v1/devices/pending?all=true` envelope. Returns
/// `None` on any decode failure so one malformed poll body cannot take the
/// loop down; an older relay's single-object answer decodes with the
/// `sessions` default (empty) and degrades to "no pending". A list longer
/// than [`MAX_PENDING_SESSIONS`] is cut to the first `MAX_PENDING_SESSIONS`
/// rows (the rest are counted in `overflow`) so a flood of pending sessions
/// cannot hide every viewer from the host.
fn parse_pending_sessions(body: &[u8]) -> Option<PendingSessions> {
    if body.len() > MAX_PENDING_RESPONSE_BYTES {
        return None;
    }
    let mut pending: PendingSessions = serde_json::from_slice(body).ok()?;
    if pending.sessions.len() > MAX_PENDING_SESSIONS {
        pending.overflow = pending.sessions.len() - MAX_PENDING_SESSIONS;
        pending.sessions.truncate(MAX_PENDING_SESSIONS);
    }
    if pending
        .sessions
        .iter()
        .any(|session| !valid_pending_session(session))
    {
        return None;
    }
    Some(pending)
}

fn valid_pending_session(session: &PendingSession) -> bool {
    if session.session_id.is_empty()
        || session.session_id.len() > 128
        || !session
            .session_id
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || b"-_.".contains(&byte))
        || session.session_token.is_empty()
        || session.session_token.len() > 4096
        || session.session_token.chars().any(char::is_control)
        || session.relay_endpoint.len() > 2048
        || session.agreed_transport.len() > 16
        || session.ice_servers.len() > 16
        || session
            .ice_servers
            .iter()
            .any(|server| server.to_string().len() > 8192)
    {
        return false;
    }
    let Ok(endpoint) = url::Url::parse(&session.relay_endpoint) else {
        return false;
    };
    let loopback = endpoint.host_str().is_some_and(|host| {
        host == "localhost"
            || host
                .trim_matches(['[', ']'])
                .parse::<std::net::IpAddr>()
                .is_ok_and(|ip| ip.is_loopback())
    });
    endpoint.username().is_empty()
        && endpoint.password().is_none()
        && endpoint.host_str().is_some()
        && (endpoint.scheme() == "https" || (endpoint.scheme() == "http" && loopback))
}

/// Bound streamed intake before collecting the relay's untrusted JSON body.
async fn read_pending_response(mut response: reqwest::Response) -> Option<PendingSessions> {
    if response
        .content_length()
        .is_some_and(|length| length > MAX_PENDING_RESPONSE_BYTES as u64)
    {
        return None;
    }
    let mut body = Vec::new();
    while let Some(chunk) = response.chunk().await.ok()? {
        if chunk.len() > MAX_PENDING_RESPONSE_BYTES.saturating_sub(body.len()) {
            return None;
        }
        body.extend_from_slice(&chunk);
    }
    parse_pending_sessions(&body)
}

/// Bounded monotonic retention for relay-owned identifiers. Old failed rows
/// may retry after expiration or eviction, within the same pre-auth budget.
struct SessionHistory {
    entries: HashMap<String, Instant>,
    order: VecDeque<String>,
    retention: Duration,
}

impl SessionHistory {
    fn new(retention: Duration) -> Self {
        Self {
            entries: HashMap::new(),
            order: VecDeque::new(),
            retention,
        }
    }

    fn contains(&self, id: &str) -> bool {
        self.entries
            .get(id)
            .is_some_and(|added| added.elapsed() < self.retention)
    }

    fn insert(&mut self, id: String) -> bool {
        self.prune(Instant::now());
        if self.entries.contains_key(&id) {
            return false;
        }
        while self.entries.len() >= MAX_HISTORY_SESSIONS {
            if let Some(oldest) = self.order.pop_front() {
                self.entries.remove(&oldest);
            }
        }
        self.order.push_back(id.clone());
        self.entries.insert(id, Instant::now());
        true
    }

    fn remove(&mut self, id: &str) {
        self.entries.remove(id);
        self.order.retain(|entry| entry != id);
    }

    fn prune(&mut self, now: Instant) {
        while self.order.front().is_some_and(|id| {
            self.entries
                .get(id)
                .is_none_or(|added| now.saturating_duration_since(*added) >= self.retention)
        }) {
            if let Some(expired) = self.order.pop_front() {
                self.entries.remove(&expired);
            }
        }
    }

    #[cfg(test)]
    fn len(&self) -> usize {
        self.entries.len()
    }
}

/// How long a just-disconnected session id is suppressed before it can be
/// re-handed. A viewer that reconnects always opens a *new* session id, so a
/// reappearing id always means a dead peer; the cooldown keeps the host from
/// busy-spinning on it until the relay's eviction finally drops the row.
const DROP_COOLDOWN: Duration = Duration::from_secs(60);

/// Default cap on simultaneous relay viewers. Mirrors the `--max-viewers`
/// default so there is a single source of truth.
pub const DEFAULT_MAX_VIEWERS: usize = 5;

/// Outcome of one relay viewer task, reported to the poll loop when it ends.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ViewerOutcome {
    /// The WebRTC + E2EE handshake completed and the viewer was served.
    Handshaked,
    /// The task ended before the handshake completed (connect or handshake
    /// failure, or a panic). The relay keeps listing such session ids, so
    /// they are denied for bounded retention instead of respawning every poll.
    ConnectFailed,
}

/// Live signal from a viewer task to the poll loop: the handshake completed,
/// so the session now occupies one `max_viewers` slot.
enum ViewerSignal {
    Handshaked,
}

/// Admission decision for one pending relay session, produced by
/// [`handle_pending_session`] and acted on by the poll loop.
#[derive(Debug, Clone, PartialEq, Eq)]
enum SessionDecision {
    /// Session id is already live, in drop cooldown, or denylisted.
    Suppressed,
    /// `max_viewers` handshaked slots are taken; retry on a later poll once
    /// the next reap frees a slot.
    Deferred,
    /// QUIC/MoQ viewer served directly off `--bind`. `first_sighting` is set
    /// on the first poll only so the loop logs the pass-through once.
    Passthrough { first_sighting: bool },
    /// Routing authorization is not endpoint authentication. The viewer task
    /// reads endpoint-owned, independently revocable credentials locally.
    Spawn,
}

/// Decide what the poll loop should do with one pending session.
///
/// Extracted from the poll loop so the admission rules — suppression by
/// active/drop-cooldown/denylist, the `max_viewers` cap, QUIC/MoQ
/// pass-through, and admission to endpoint authentication — are
/// unit-testable without a relay. Evaluation order matches the previous
/// inline loop body exactly: suppression, then the viewer cap, then the
/// transport pass-through check.
fn handle_pending_session(
    session: &PendingSession,
    max_viewers: usize,
    active: &HashMap<String, JoinHandle<ViewerOutcome>>,
    dropped: &SessionHistory,
    denied: &SessionHistory,
    handshaked: &HashSet<String>,
    logged_passthrough: &mut SessionHistory,
) -> SessionDecision {
    let sid = session.session_id.as_str();
    if active.contains_key(sid) || dropped.contains(sid) || denied.contains(sid) {
        return SessionDecision::Suppressed;
    }
    if handshaked.len() >= max_viewers {
        return SessionDecision::Deferred;
    }
    let transport = session.agreed_transport.to_uppercase();
    // QUIC/MoQ viewers are served directly off --bind, not via the relay's
    // WebRTC path: log once and move on.
    if transport == "MOQ" || transport == "QUIC" {
        let first_sighting = logged_passthrough.insert(sid.to_owned());
        return SessionDecision::Passthrough { first_sighting };
    }
    if active.keys().filter(|id| !handshaked.contains(*id)).count() >= MAX_CONNECTING_SESSIONS {
        return SessionDecision::Deferred;
    }
    SessionDecision::Spawn
}

/// Independent endpoint secrets are enrolled on the host, never supplied by
/// signaling. Relay-observed legacy passwords and anonymous mode are excluded.
fn relay_credentials(live_trust: &LiveTrustState) -> anyhow::Result<Vec<TrustedCredential>> {
    live_trust.refresh()?;
    let active = live_trust.active_credentials();
    Ok(active
        .iter()
        .filter(|candidate| {
            candidate.device_id != LEGACY_DEVICE_ID
                && candidate.device_id != "anonymous"
                && !candidate.credential.is_empty()
                && !active.iter().any(|known| {
                    known.device_id == LEGACY_DEVICE_ID && known.credential == candidate.credential
                })
        })
        .cloned()
        .collect())
}

fn relay_grant_current(live_trust: &LiveTrustState, grant: &TrustedCredential) -> bool {
    !live_trust.session_revoked(&grant.device_id)
        && live_trust.active_credentials().iter().any(|current| {
            current.device_id == grant.device_id
                && current.credential == grant.credential
                && current.scopes == grant.scopes
        })
}

struct RelayTrustGuard(JoinHandle<()>);
impl Drop for RelayTrustGuard {
    fn drop(&mut self) {
        self.0.abort();
    }
}

/// The relay registration and host services one poll loop serves viewers with.
pub struct RelayPoll {
    /// Signs version 3 handshakes so relay viewers can check the pinned host.
    pub host_identity: Arc<lumina_transport::HostIdentity>,
    pub relay_url: String,
    pub device_id: String,
    pub device_token: String,
    pub live_trust: Arc<LiveTrustState>,
    pub video_factory: Arc<ViewerVideoFactory>,
    pub audio_tx: broadcast::Sender<EncodedAudioFrame>,
    pub display_index: Arc<crate::display_selection::DisplaySelection>,
    pub max_viewers: usize,
    pub permissions: HostPermissions,
    pub limits: SessionLimitPolicy,
}

/// Spawn the relay poll loop. Each authenticated viewer owns its encoder,
/// quality settings and encryption counter; native capture is shared.
///
/// `max_viewers` caps concurrent *handshaked* viewers (`0` disables fan-out
/// entirely); sessions still connecting do not starve later pending entries.
pub fn spawn_relay_poll(poll: RelayPoll) {
    tokio::spawn(async move {
        let client = reqwest::Client::builder()
            .timeout(Duration::from_secs(15))
            .connect_timeout(Duration::from_secs(5))
            .pool_idle_timeout(Duration::from_secs(30))
            .build();
        let Ok(client) = client else {
            warn!("relay HTTP client could not initialize; refusing unbounded fallback");
            return;
        };
        RelayPollLoop::new(poll, client).run().await;
    });
}

/// Bookkeeping for one relay poll loop. Field order is drop order and keeps
/// the teardown sequence of the loop's former locals; the registration
/// itself (`poll`) is released last.
struct RelayPollLoop {
    overflow_logged: bool,
    poll_health: PollHealth,
    // Unlike asynchronous notifications, a permit enforces the viewer
    // cap even when several endpoint proofs finish in the same poll.
    viewer_slots: Arc<tokio::sync::Semaphore>,
    // MOQ/QUIC session ids already logged (no WebRTC fan-out for these).
    logged_passthrough: SessionHistory,
    // Live handshake notifications from viewer tasks.
    signals_rx: tokio::sync::mpsc::UnboundedReceiver<(String, ViewerSignal)>,
    signals_tx: tokio::sync::mpsc::UnboundedSender<(String, ViewerSignal)>,
    // Session ids whose handshake completed and whose task is still live.
    // Only these occupy `max_viewers` slots — a session stuck connecting
    // or one that already failed must not starve real viewers.
    handshaked: HashSet<String>,
    // Retain failed rows long enough to suppress stale relay retries,
    // without retaining arbitrary relay-owned ids for process lifetime.
    denied: SessionHistory,
    // session_id -> when it was last dropped (cooldown denylist).
    dropped: SessionHistory,
    // session_id -> live viewer forwarding task (connecting or connected).
    active: HashMap<String, JoinHandle<ViewerOutcome>>,
    client: reqwest::Client,
    poll: RelayPoll,
}

impl RelayPollLoop {
    fn new(poll: RelayPoll, client: reqwest::Client) -> Self {
        let active = HashMap::new();
        let dropped = SessionHistory::new(DROP_COOLDOWN);
        let denied = SessionHistory::new(HISTORY_RETENTION);
        let handshaked = HashSet::new();
        let (signals_tx, signals_rx) =
            tokio::sync::mpsc::unbounded_channel::<(String, ViewerSignal)>();
        let logged_passthrough = SessionHistory::new(HISTORY_RETENTION);
        let viewer_slots = Arc::new(tokio::sync::Semaphore::new(poll.max_viewers));
        let poll_health = PollHealth::new();
        Self {
            overflow_logged: false,
            poll_health,
            viewer_slots,
            logged_passthrough,
            signals_rx,
            signals_tx,
            handshaked,
            denied,
            dropped,
            active,
            client,
            poll,
        }
    }

    async fn run(mut self) {
        loop {
            // Reap finished viewer tasks so their slots free up for new viewers.
            reap_finished_viewers(
                &mut self.active,
                &mut self.handshaked,
                &mut self.dropped,
                &mut self.denied,
                &mut self.logged_passthrough,
            )
            .await;
            let now = Instant::now();
            self.dropped.prune(now);
            self.denied.prune(now);
            self.logged_passthrough.prune(now);
            // Fold in handshake notifications that arrived mid-poll.
            self.fold_handshake_signals();

            let url = format!(
                "{}/v1/devices/pending?deviceId={}&all=true",
                self.poll.relay_url.trim_end_matches('/'),
                self.poll.device_id
            );
            let response = self
                .client
                .get(&url)
                .bearer_auth(&self.poll.device_token)
                .send()
                .await;
            let status = self.observe_poll_health(&response);
            if status == PollStatus::AccessRevoked {
                // The relay no longer accepts this device's token: polling
                // again cannot succeed and would hammer the relay forever.
                // Live viewers keep their own authenticated sessions.
                break;
            }
            match response {
                Ok(response) if response.status().is_success() => {
                    let pending = read_pending_response(response).await;
                    if let Some(pending) = pending {
                        self.serve_pending(pending);
                    }
                }
                Ok(_) => {}
                Err(error) => debug!("relay pending poll failed: {error}"),
            }

            tokio::time::sleep(self.poll_health.next_delay()).await;
        }
    }

    fn fold_handshake_signals(&mut self) {
        while let Ok((sid, signal)) = self.signals_rx.try_recv() {
            match signal {
                ViewerSignal::Handshaked => {
                    if self.active.contains_key(&sid) {
                        self.handshaked.insert(sid);
                    }
                }
            }
        }
    }

    /// Classify one poll response and log poll-health transitions.
    fn observe_poll_health(&mut self, response: &reqwest::Result<reqwest::Response>) -> PollStatus {
        let status = match response {
            Ok(response) => PollStatus::classify(response.status().as_u16()),
            Err(_) => PollStatus::Unreachable,
        };
        if let Some(message) = self.poll_health.observe(status) {
            let detail = match response {
                Ok(response) => format!("HTTP {}", response.status().as_u16()),
                Err(error) => error.to_string(),
            };
            match status {
                PollStatus::Ok => info!("{message}"),
                PollStatus::AccessRevoked => tracing::error!("{message} ({detail})"),
                _ => warn!("{message} ({detail})"),
            }
        }
        status
    }

    fn serve_pending(&mut self, pending: PendingSessions) {
        let max_viewers = self.poll.max_viewers;
        // Log an overflowing pending list once per episode,
        // not on every 2 s poll.
        if pending.overflow > 0 && !self.overflow_logged {
            warn!(
                "relay listed {} more pending sessions than the {MAX_PENDING_SESSIONS} this host considers per poll; serving the first {MAX_PENDING_SESSIONS}",
                pending.overflow
            );
        }
        self.overflow_logged = pending.overflow > 0;
        for session in pending.sessions {
            let sid = session.session_id.clone();
            match handle_pending_session(
                &session,
                max_viewers,
                &self.active,
                &self.dropped,
                &self.denied,
                &self.handshaked,
                &mut self.logged_passthrough,
            ) {
                SessionDecision::Suppressed => continue,
                SessionDecision::Deferred => {
                    warn!("relay max_viewers ({max_viewers}) reached; deferring session {sid}");
                    // Keep scanning: later pending entries (e.g.
                    // QUIC/MoQ pass-through logging) must not be
                    // starved by an earlier deferred session.
                    continue;
                }
                SessionDecision::Passthrough { first_sighting } => {
                    if first_sighting {
                        info!(
                            "relay session {sid} agreedTransport={} — host serves QUIC/MOQ on --bind; viewer needs direct reachability",
                            session.agreed_transport.to_uppercase()
                        );
                    }
                    continue;
                }
                SessionDecision::Spawn => self.spawn_viewer(session, sid),
            }
        }
    }

    fn spawn_viewer(&mut self, session: PendingSession, sid: String) {
        info!("relay spawning viewer session {sid}");
        let poll = &self.poll;
        let handle = tokio::spawn(run_viewer_session(
            session,
            RelayViewer {
                host_identity: poll.host_identity.clone(),
                video_factory: poll.video_factory.clone(),
                audio_tx: poll.audio_tx.clone(),
                display_index: poll.display_index.clone(),
                live_trust: poll.live_trust.clone(),
                viewer_slots: self.viewer_slots.clone(),
                permissions: poll.permissions,
                limits: poll.limits,
                signals: self.signals_tx.clone(),
            },
        ));
        self.active.insert(sid, handle);
    }
}

/// Collects finished viewer tasks: a handshaked session enters the drop
/// cooldown, one that failed before its handshake is denylisted.
async fn reap_finished_viewers(
    active: &mut HashMap<String, JoinHandle<ViewerOutcome>>,
    handshaked: &mut HashSet<String>,
    dropped: &mut SessionHistory,
    denied: &mut SessionHistory,
    logged_passthrough: &mut SessionHistory,
) {
    let finished: Vec<String> = active
        .iter()
        .filter(|(_, handle)| handle.is_finished())
        .map(|(sid, _)| sid.clone())
        .collect();
    for sid in finished {
        if let Some(handle) = active.remove(&sid) {
            match handle.await {
                Ok(ViewerOutcome::Handshaked) => {
                    handshaked.remove(&sid);
                    dropped.insert(sid.clone());
                }
                outcome => {
                    // Connect/handshake failure (or a panic): the
                    // session id is suppressed by bounded retention.
                    handshaked.remove(&sid);
                    denied.insert(sid.clone());
                    if let Ok(outcome) = outcome {
                        warn!(
                            "relay session {sid} ended before handshake ({outcome:?}) — denylisted"
                        );
                    } else {
                        warn!("relay session {sid} viewer task panicked — denylisted");
                    }
                }
            }
        }
        logged_passthrough.remove(&sid);
    }
}

/// Steady-state pending-poll cadence.
const POLL_INTERVAL: Duration = Duration::from_secs(2);
/// Upper bound for the backoff while the relay is failing.
const MAX_POLL_BACKOFF: Duration = Duration::from_secs(60);

/// Classified outcome of one pending poll.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum PollStatus {
    Ok,
    /// 401/403: the device token was revoked or is invalid. Terminal.
    AccessRevoked,
    /// 5xx (and 429): the relay is unhealthy; back off.
    ServerError,
    /// Other 4xx/unexpected statuses: misconfiguration; keep polling slowly.
    Rejected,
    /// Transport failure: DNS, connect, TLS or timeout.
    Unreachable,
}

impl PollStatus {
    fn classify(status: u16) -> Self {
        match status {
            200..=299 => Self::Ok,
            401 | 403 => Self::AccessRevoked,
            429 | 500..=599 => Self::ServerError,
            _ => Self::Rejected,
        }
    }

    fn describe(self) -> &'static str {
        match self {
            Self::Ok => "relay pending poll healthy",
            Self::AccessRevoked => {
                "relay access revoked: the relay rejected this device's token (401/403); \
                 stopping relay polling — re-register the device with the relay to restore remote access"
            }
            Self::ServerError => "relay pending poll failing with server errors; backing off",
            Self::Rejected => {
                "relay pending poll rejected by the relay; check the relay URL and device id"
            }
            Self::Unreachable => "relay unreachable; backing off",
        }
    }
}

/// Logs once per state change (never once per poll) and owns the backoff.
struct PollHealth {
    last: Option<PollStatus>,
    consecutive_failures: u32,
}

impl PollHealth {
    fn new() -> Self {
        Self {
            last: None,
            consecutive_failures: 0,
        }
    }

    /// Record one poll outcome; returns a log line only when the state changed.
    /// The very first healthy poll is not announced.
    fn observe(&mut self, status: PollStatus) -> Option<&'static str> {
        if status == PollStatus::Ok {
            self.consecutive_failures = 0;
        } else {
            self.consecutive_failures = self.consecutive_failures.saturating_add(1);
        }
        let previous = self.last.replace(status);
        match previous {
            Some(previous) if previous == status => None,
            None if status == PollStatus::Ok => None,
            _ => Some(status.describe()),
        }
    }

    /// Delay before the next poll: the normal cadence while healthy, capped
    /// exponential backoff while the relay keeps failing.
    fn next_delay(&self) -> Duration {
        if self.consecutive_failures == 0 {
            return POLL_INTERVAL;
        }
        let exponent = self.consecutive_failures.saturating_sub(1).min(16);
        POLL_INTERVAL
            .saturating_mul(1u32 << exponent)
            .min(MAX_POLL_BACKOFF)
    }
}

/// The host services and policy one relay viewer task runs with.
struct RelayViewer {
    host_identity: Arc<lumina_transport::HostIdentity>,
    video_factory: Arc<ViewerVideoFactory>,
    audio_tx: broadcast::Sender<EncodedAudioFrame>,
    display_index: Arc<crate::display_selection::DisplaySelection>,
    live_trust: Arc<LiveTrustState>,
    viewer_slots: Arc<tokio::sync::Semaphore>,
    permissions: HostPermissions,
    limits: SessionLimitPolicy,
    signals: tokio::sync::mpsc::UnboundedSender<(String, ViewerSignal)>,
}

/// One viewer: an isolated encoder, encryption counter and control loop.
async fn run_viewer_session(pending: PendingSession, viewer: RelayViewer) -> ViewerOutcome {
    let RelayViewer {
        host_identity,
        video_factory,
        audio_tx,
        display_index,
        live_trust,
        viewer_slots,
        permissions,
        limits,
        signals,
    } = viewer;
    let AdmittedRelayViewer {
        _update_guard,
        limits,
        session_id,
        connection,
        grant,
        _viewer_slot,
        host_policy,
        permissions,
        video_key,
        accepted_profile,
    } = match admit_relay_viewer(
        pending,
        &host_identity,
        &video_factory,
        &live_trust,
        viewer_slots,
        permissions,
        limits,
    )
    .await
    {
        Ok(admitted) => admitted,
        Err(outcome) => return outcome,
    };
    let _ = signals.send((session_id.clone(), ViewerSignal::Handshaked));
    let device = crate::session_media::companion_lease::DeviceClaim::for_device(&grant.device_id);
    let _trust_guard = RelayTrustGuard(tokio::spawn({
        let live_trust = live_trust.clone();
        let connection = connection.clone();
        async move {
            let mut tick = tokio::time::interval(Duration::from_millis(250));
            tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
            loop {
                tick.tick().await;
                let _ = live_trust.refresh();
                if !relay_grant_current(&live_trust, &grant) {
                    connection.close().await;
                    break;
                }
            }
        }
    }));

    let video = match video_factory.open(&session_id, accepted_profile) {
        Ok(video) => video,
        Err(error) => {
            warn!("relay viewer encoder unavailable: {error}");
            return ViewerOutcome::ConnectFailed;
        }
    };
    let stream_config = video.settings.clone();
    let packet_tx = video.packets.clone();
    // This viewer's video subscription; companion `video` actions toggle it.
    let (media_tx, mut media_rx) = tokio::sync::watch::channel(permissions.view);
    // Control/data-channel loop starts AFTER handshake so MSG_HANDSHAKE frames
    // are not consumed by the input/display handler. It is the shared
    // dispatcher: limits, permissions and input activity match direct viewers.
    let mut control_task = tokio::spawn(webrtc_control::run_webrtc_control_loop(
        connection.clone(),
        webrtc_control::RelayControl {
            display_index: display_index.clone(),
            stream_config: stream_config.clone(),
            audio_rx: audio_tx.subscribe(),
            session_id: session_id.clone(),
            device,
            permissions,
            host_policy,
            limits,
            media: media_tx,
            desktop_idle_signal: video.idle.clone(),
        },
    ));

    // Subscribe to this viewer's encoded stream.
    if !permissions.view {
        // Keep the authenticated control channel alive for an explicitly
        // non-viewing device, but never publish media to it.
        let _ = control_task.await;
        connection.close().await;
        return ViewerOutcome::Handshaked;
    }
    forward_relay_video(
        &connection,
        &mut control_task,
        &mut media_rx,
        &packet_tx,
        &stream_config,
        &video_key,
        &session_id,
    )
    .await;

    control_task.abort();
    connection.close().await;
    ViewerOutcome::Handshaked
}

/// A relay viewer that proved a locally paired credential and agreed on its
/// video profile. The guards keep the update lock and viewer slot held.
struct AdmittedRelayViewer {
    _update_guard: crate::update_guard::UpdateGuard,
    limits: crate::session_limits::SessionLimits,
    session_id: String,
    connection: Arc<WebRtcConnection>,
    grant: TrustedCredential,
    _viewer_slot: tokio::sync::OwnedSemaphorePermit,
    host_policy: HostPermissions,
    permissions: HostPermissions,
    video_key: [u8; 32],
    accepted_profile: Option<lumina_core::control::StreamConfigPayload>,
}

/// Connects the relay's WebRTC session, authenticates the viewer against
/// locally paired credentials, takes a viewer slot and negotiates the video
/// profile, re-checking the grant after each step that can race a revoke.
async fn admit_relay_viewer(
    pending: PendingSession,
    host_identity: &lumina_transport::HostIdentity,
    video_factory: &ViewerVideoFactory,
    live_trust: &LiveTrustState,
    viewer_slots: Arc<tokio::sync::Semaphore>,
    permissions: HostPermissions,
    limits: SessionLimitPolicy,
) -> Result<AdmittedRelayViewer, ViewerOutcome> {
    let _update_guard = match crate::update_guard::UpdateGuard::connection() {
        Ok(guard) => guard,
        Err(_) => return Err(ViewerOutcome::ConnectFailed),
    };
    // The same --max-session / --idle-timeout clocks as direct viewers,
    // starting when the relay hands the session to this host.
    let limits = limits.start_now();
    let session_id = pending.session_id.clone();
    let stun_url = ice_servers_json(&pending.ice_servers);
    let admission_deadline = tokio::time::Instant::now() + PRE_AUTH_TIMEOUT;
    let connection = match tokio::time::timeout_at(
        admission_deadline,
        WebRtcConnection::connect_host(WebRtcConfig {
            signaling_url: pending.relay_endpoint.clone(),
            session_id: pending.session_id.clone(),
            session_token: Some(pending.session_token),
            stun_url,
        }),
    )
    .await
    {
        Ok(Ok(connection)) => connection,
        Ok(Err(error)) => {
            warn!("relay WebRTC host connect failed for session {session_id}: {error}");
            return Err(ViewerOutcome::ConnectFailed);
        }
        Err(_) => {
            warn!("relay WebRTC host connect timed out for session {session_id}");
            return Err(ViewerOutcome::ConnectFailed);
        }
    };
    info!("relay WebRTC host connected for session {session_id}");
    let connection = Arc::new(connection);

    // Relay routing fields, certificates and minted secrets cannot confer
    // endpoint authority. Only a separately imported device pairing can.
    let candidates = match relay_credentials(live_trust) {
        Ok(candidates) if !candidates.is_empty() => candidates,
        _ => {
            warn!("relay session {session_id}: a locally paired viewer is required");
            connection.close().await;
            return Err(ViewerOutcome::ConnectFailed);
        }
    };
    let credentials: Vec<_> = candidates
        .iter()
        .map(|candidate| (candidate.device_id.clone(), candidate.credential.clone()))
        .collect();
    let authenticated = match tokio::time::timeout_at(
        admission_deadline.min(tokio::time::Instant::now() + Duration::from_secs(5)),
        lumina_transport::server_handshake_webrtc_bound(
            connection.as_ref(),
            &credentials,
            Some(host_identity),
        ),
    )
    .await
    {
        Ok(Ok(authenticated)) => authenticated,
        _ => {
            warn!("relay session {session_id}: endpoint authentication rejected viewer");
            connection.close().await;
            return Err(ViewerOutcome::ConnectFailed);
        }
    };
    let Some(grant) = candidates
        .into_iter()
        .find(|candidate| candidate.device_id == authenticated.credential_id)
    else {
        connection.close().await;
        return Err(ViewerOutcome::ConnectFailed);
    };
    // Re-read after authentication: a concurrent rotation/revoke must win.
    if live_trust.refresh().is_err() || !relay_grant_current(live_trust, &grant) {
        connection.close().await;
        return Err(ViewerOutcome::ConnectFailed);
    }
    let Ok(_viewer_slot) = viewer_slots.try_acquire_owned() else {
        connection.close().await;
        return Err(ViewerOutcome::ConnectFailed);
    };
    let host_policy = permissions;
    let permissions = effective_permissions(&permissions, &grant.scopes, &permissions);
    let video_key = authenticated.secret.key(lumina_crypto::LABEL_VIDEO_S2C);
    let mut intent_io = lumina_transport::WebRtcHandshakeIo {
        connection: connection.as_ref(),
    };
    let (width, height, bitrate, fps) = video_factory.defaults;
    let accepted_profile =
        match lumina_transport::session_intent::server_with_cursor_codec_and_profile(
            &mut intent_io,
            permissions.view,
            video_factory.codec,
            false,
            lumina_core::control::StreamConfigPayload {
                max_width: width,
                max_height: height,
                bitrate_kbps: bitrate,
                max_fps: fps,
                color_space: "SRGB".into(),
            },
        )
        .await
        {
            Ok((_, _, profile)) => profile,
            Err(_) => {
                warn!(
                    "relay session {session_id}: update both devices to negotiate video settings"
                );
                connection.close().await;
                return Err(ViewerOutcome::ConnectFailed);
            }
        };
    if live_trust.refresh().is_err() || !relay_grant_current(live_trust, &grant) {
        connection.close().await;
        return Err(ViewerOutcome::ConnectFailed);
    }
    Ok(AdmittedRelayViewer {
        _update_guard,
        limits,
        session_id,
        connection,
        grant,
        _viewer_slot,
        host_policy,
        permissions,
        video_key,
        accepted_profile,
    })
}

/// Forwards this viewer's encrypted video until control ends, the viewer
/// disconnects or stalls, or the encoder's packet source closes.
async fn forward_relay_video(
    connection: &WebRtcConnection,
    control_task: &mut JoinHandle<()>,
    media_rx: &mut tokio::sync::watch::Receiver<bool>,
    packet_tx: &broadcast::Sender<lumina_encode::video::EncodedVideoFrame>,
    stream_config: &crate::stream_runtime::StreamRuntimeConfig,
    video_key: &[u8; 32],
    session_id: &str,
) {
    let mut video_rx = packet_tx.subscribe();
    let mut encryptor = Encryptor::new(video_key);
    // A broadcast lag can discard dependent interframes. After any lag, wait
    // for the next keyframe before forwarding again so the viewer decoder can
    // recover instead of receiving an unusable partial chain.
    stream_config.request_keyframe();
    let mut needs_keyframe = true;
    loop {
        let received = tokio::select! {
            _ = &mut *control_task => break,
            changed = media_rx.changed() => {
                if changed.is_err() { break; }
                if *media_rx.borrow_and_update() {
                    // Resuming: the decoder needs a fresh reference chain.
                    needs_keyframe = true;
                    stream_config.request_keyframe();
                }
                continue;
            }
            received = video_rx.recv() => received,
        };
        match received {
            Ok(encoded) => {
                if !*media_rx.borrow() {
                    continue;
                }
                if !accept_encoded_frame(&mut needs_keyframe, encoded.is_keyframe) {
                    continue;
                }
                let mut packet = VideoPacket {
                    width: encoded.width,
                    height: encoded.height,
                    timestamp_us: encoded.timestamp_us,
                    keyframe: encoded.is_keyframe,
                    encrypted: false,
                    payload: encoded.data,
                };
                match encrypt_video_packet(&mut encryptor, &mut packet, &[]) {
                    Ok(()) => {}
                    Err(error) => {
                        warn!("relay video encrypt failed for session {session_id}: {error}");
                        needs_keyframe = true;
                        stream_config.request_keyframe();
                        continue;
                    }
                }
                let encoded_packet = packet.encode();
                if encoded_packet.len() > MAX_SCTP_MESSAGE_SIZE {
                    // An oversized frame (typically a large keyframe at high
                    // bitrate) cannot traverse the data channel's SCTP max
                    // message size. Dropping it degrades until the next
                    // keyframe; treating it as a disconnect would kill input,
                    // clipboard and file transfer for the whole session.
                    warn!(
                        "relay viewer session {session_id}: dropping {} byte video frame over SCTP max",
                        encoded_packet.len()
                    );
                    needs_keyframe = true;
                    stream_config.request_keyframe();
                    continue;
                }
                // Bounded and raced against control: a viewer that stops
                // reading cannot keep this session (and its slot) alive.
                match crate::session_media::unless_control_ended(
                    control_task,
                    tokio::time::timeout(
                        lumina_transport::quic::VIDEO_WRITE_TIMEOUT,
                        connection.send_video(&encoded_packet),
                    ),
                )
                .await
                {
                    None => break,
                    Some(Ok(Ok(()))) => {}
                    Some(Ok(Err(_))) => {
                        info!("relay viewer session {session_id} disconnected");
                        break;
                    }
                    Some(Err(_)) => {
                        warn!("relay viewer session {session_id}: video write stalled; closing");
                        break;
                    }
                }
            }
            Err(broadcast::error::RecvError::Lagged(_)) => {
                needs_keyframe = true;
                stream_config.request_keyframe();
            }
            Err(broadcast::error::RecvError::Closed) => break,
        }
    }
}

#[cfg(test)]
mod tests;
