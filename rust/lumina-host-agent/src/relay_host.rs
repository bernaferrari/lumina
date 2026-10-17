use std::collections::{HashMap, HashSet, VecDeque};
use std::sync::Arc;
use std::time::{Duration, Instant};

use lumina_core::protocol::VideoPacket;
use lumina_crypto::{encrypt_video_packet, Encryptor};
use lumina_encode::EncodedAudioFrame;
use lumina_transport::latest::accept_encoded_frame;
use lumina_transport::webrtc::{WebRtcConfig, WebRtcConnection, MAX_SCTP_MESSAGE_SIZE};
use serde::Deserialize;
use serde_json::Value;
use tokio::sync::broadcast;
use tokio::task::JoinHandle;
use tracing::{debug, info, warn};

use crate::control::{effective_permissions, HostPermissions};
use crate::session_limits::SessionLimitPolicy;
use crate::trust_store::{LiveTrustState, TrustedCredential, LEGACY_DEVICE_ID};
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
/// `sessions` default (empty) and degrades to "no pending".
fn parse_pending_sessions(body: &[u8]) -> Option<PendingSessions> {
    if body.len() > MAX_PENDING_RESPONSE_BYTES {
        return None;
    }
    let pending: PendingSessions = serde_json::from_slice(body).ok()?;
    if pending.sessions.len() > MAX_PENDING_SESSIONS
        || pending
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
#[allow(clippy::too_many_arguments)]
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

/// Spawn the relay poll loop. Each authenticated viewer owns its encoder,
/// quality settings and encryption counter; native capture is shared.
///
/// `max_viewers` caps concurrent *handshaked* viewers (`0` disables fan-out
/// entirely); sessions still connecting do not starve later pending entries.
#[allow(clippy::too_many_arguments)]
pub fn spawn_relay_poll(
    relay_url: String,
    device_id: String,
    device_token: String,
    live_trust: Arc<LiveTrustState>,
    video_factory: Arc<ViewerVideoFactory>,
    audio_tx: broadcast::Sender<EncodedAudioFrame>,
    display_index: Arc<crate::display_selection::DisplaySelection>,
    max_viewers: usize,
    permissions: HostPermissions,
    limits: SessionLimitPolicy,
) {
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
        // session_id -> live viewer forwarding task (connecting or connected).
        let mut active: HashMap<String, JoinHandle<ViewerOutcome>> = HashMap::new();
        // session_id -> when it was last dropped (cooldown denylist).
        let mut dropped = SessionHistory::new(DROP_COOLDOWN);
        // Retain failed rows long enough to suppress stale relay retries,
        // without retaining arbitrary relay-owned ids for process lifetime.
        let mut denied = SessionHistory::new(HISTORY_RETENTION);
        // Session ids whose handshake completed and whose task is still live.
        // Only these occupy `max_viewers` slots — a session stuck connecting
        // or one that already failed must not starve real viewers.
        let mut handshaked: HashSet<String> = HashSet::new();
        // Live handshake notifications from viewer tasks.
        let (signals_tx, mut signals_rx) =
            tokio::sync::mpsc::unbounded_channel::<(String, ViewerSignal)>();
        // MOQ/QUIC session ids already logged (no WebRTC fan-out for these).
        let mut logged_passthrough = SessionHistory::new(HISTORY_RETENTION);
        // Unlike asynchronous notifications, a permit enforces the viewer
        // cap even when several endpoint proofs finish in the same poll.
        let viewer_slots = Arc::new(tokio::sync::Semaphore::new(max_viewers));
        let mut poll_health = PollHealth::new();

        loop {
            // Reap finished viewer tasks so their slots free up for new viewers.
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
            let now = Instant::now();
            dropped.prune(now);
            denied.prune(now);
            logged_passthrough.prune(now);
            // Fold in handshake notifications that arrived mid-poll.
            while let Ok((sid, signal)) = signals_rx.try_recv() {
                match signal {
                    ViewerSignal::Handshaked => {
                        if active.contains_key(&sid) {
                            handshaked.insert(sid);
                        }
                    }
                }
            }

            let url = format!(
                "{}/v1/devices/pending?deviceId={device_id}&all=true",
                relay_url.trim_end_matches('/')
            );
            let response = client.get(&url).bearer_auth(&device_token).send().await;
            let status = match &response {
                Ok(response) => PollStatus::classify(response.status().as_u16()),
                Err(_) => PollStatus::Unreachable,
            };
            if let Some(message) = poll_health.observe(status) {
                let detail = match &response {
                    Ok(response) => format!("HTTP {}", response.status().as_u16()),
                    Err(error) => error.to_string(),
                };
                match status {
                    PollStatus::Ok => info!("{message}"),
                    PollStatus::AccessRevoked => tracing::error!("{message} ({detail})"),
                    _ => warn!("{message} ({detail})"),
                }
            }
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
                        for session in pending.sessions {
                            let sid = session.session_id.clone();
                            match handle_pending_session(
                                &session,
                                max_viewers,
                                &active,
                                &dropped,
                                &denied,
                                &handshaked,
                                &mut logged_passthrough,
                            ) {
                                SessionDecision::Suppressed => continue,
                                SessionDecision::Deferred => {
                                    warn!(
                                        "relay max_viewers ({max_viewers}) reached; deferring session {sid}"
                                    );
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
                                SessionDecision::Spawn => {
                                    info!("relay spawning viewer session {sid}");
                                    let handle = tokio::spawn(run_viewer_session(
                                        session,
                                        video_factory.clone(),
                                        audio_tx.clone(),
                                        display_index.clone(),
                                        live_trust.clone(),
                                        viewer_slots.clone(),
                                        permissions,
                                        limits,
                                        signals_tx.clone(),
                                    ));
                                    active.insert(sid, handle);
                                }
                            }
                        }
                    }
                }
                Ok(_) => {}
                Err(error) => debug!("relay pending poll failed: {error}"),
            }

            tokio::time::sleep(poll_health.next_delay()).await;
        }
    });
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
            Self::Rejected => "relay pending poll rejected by the relay; check the relay URL and device id",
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

/// One viewer: an isolated encoder, encryption counter and control loop.
#[allow(clippy::too_many_arguments)]
async fn run_viewer_session(
    pending: PendingSession,
    video_factory: Arc<ViewerVideoFactory>,
    audio_tx: broadcast::Sender<EncodedAudioFrame>,
    display_index: Arc<crate::display_selection::DisplaySelection>,
    live_trust: Arc<LiveTrustState>,
    viewer_slots: Arc<tokio::sync::Semaphore>,
    permissions: HostPermissions,
    limits: SessionLimitPolicy,
    signals: tokio::sync::mpsc::UnboundedSender<(String, ViewerSignal)>,
) -> ViewerOutcome {
    let _update_guard = match crate::update_guard::UpdateGuard::connection() {
        Ok(guard) => guard,
        Err(_) => return ViewerOutcome::ConnectFailed,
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
            return ViewerOutcome::ConnectFailed;
        }
        Err(_) => {
            warn!("relay WebRTC host connect timed out for session {session_id}");
            return ViewerOutcome::ConnectFailed;
        }
    };
    info!("relay WebRTC host connected for session {session_id}");
    let connection = Arc::new(connection);

    // Relay routing fields, certificates and minted secrets cannot confer
    // endpoint authority. Only a separately imported device pairing can.
    let candidates = match relay_credentials(&live_trust) {
        Ok(candidates) if !candidates.is_empty() => candidates,
        _ => {
            warn!("relay session {session_id}: a locally paired viewer is required");
            connection.close().await;
            return ViewerOutcome::ConnectFailed;
        }
    };
    let credentials: Vec<_> = candidates
        .iter()
        .map(|candidate| (candidate.device_id.clone(), candidate.credential.clone()))
        .collect();
    let authenticated = match tokio::time::timeout_at(
        admission_deadline.min(tokio::time::Instant::now() + Duration::from_secs(5)),
        lumina_transport::server_handshake_webrtc_with_credentials(
            connection.as_ref(),
            &credentials,
        ),
    )
    .await
    {
        Ok(Ok(authenticated)) => authenticated,
        _ => {
            warn!("relay session {session_id}: endpoint authentication rejected viewer");
            connection.close().await;
            return ViewerOutcome::ConnectFailed;
        }
    };
    let Some(grant) = candidates
        .into_iter()
        .find(|candidate| candidate.device_id == authenticated.credential_id)
    else {
        connection.close().await;
        return ViewerOutcome::ConnectFailed;
    };
    // Re-read after authentication: a concurrent rotation/revoke must win.
    if live_trust.refresh().is_err() || !relay_grant_current(&live_trust, &grant) {
        connection.close().await;
        return ViewerOutcome::ConnectFailed;
    }
    let Ok(_viewer_slot) = viewer_slots.try_acquire_owned() else {
        connection.close().await;
        return ViewerOutcome::ConnectFailed;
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
                return ViewerOutcome::ConnectFailed;
            }
        };
    if live_trust.refresh().is_err() || !relay_grant_current(&live_trust, &grant) {
        connection.close().await;
        return ViewerOutcome::ConnectFailed;
    }
    let _ = signals.send((session_id.clone(), ViewerSignal::Handshaked));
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
    let mut video_rx = packet_tx.subscribe();
    let mut encryptor = Encryptor::new(&video_key);
    // A broadcast lag can discard dependent interframes. After any lag, wait
    // for the next keyframe before forwarding again so the viewer decoder can
    // recover instead of receiving an unusable partial chain.
    stream_config.request_keyframe();
    let mut needs_keyframe = true;
    loop {
        let received = tokio::select! {
            _ = &mut control_task => break,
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
                    &mut control_task,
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

    control_task.abort();
    connection.close().await;
    ViewerOutcome::Handshaked
}

#[cfg(test)]
mod tests {
    use super::*;
    use parking_lot::Mutex;
    use std::io::{Read as _, Write as _};
    use std::net::{TcpListener, TcpStream};
    use std::sync::atomic::Ordering;

    fn pending_session(sid: &str, transport: &str, _e2ee_secret: Option<&str>) -> PendingSession {
        PendingSession {
            session_id: sid.to_owned(),
            session_token: format!("token-{sid}"),
            relay_endpoint: "https://relay.example.test".to_owned(),
            ice_servers: Vec::new(),
            agreed_transport: transport.to_owned(),
        }
    }

    fn test_live_trust() -> (std::path::PathBuf, Arc<LiveTrustState>) {
        let path = std::env::temp_dir()
            .join(format!(
                "lumina-relay-auth-test-{}-{}",
                std::process::id(),
                crate::next_session_id()
            ))
            .join("trusted-devices.json");
        let store = crate::trust_store::DeviceTrustStore::load_or_migrate(
            &path,
            b"fixture-host-identity",
            Some("relay-known-password"),
        )
        .unwrap();
        (path, Arc::new(LiveTrustState::new(store, None)))
    }

    #[test]
    fn relay_credentials_exclude_relay_known_legacy_and_enforce_rotation_revocation() {
        let (path, _) = test_live_trust();
        let mut store = crate::trust_store::DeviceTrustStore::load_or_migrate(
            &path,
            b"fixture-host-identity",
            None,
        )
        .unwrap();
        store
            .enroll(
                "paired-viewer",
                "Viewer",
                "endpoint-only-fixture",
                &["view".to_owned()],
            )
            .unwrap();
        let live = LiveTrustState::new(store, None);
        let credentials = relay_credentials(&live).unwrap();
        assert_eq!(
            credentials.len(),
            1,
            "the relay-observed host password is not endpoint authority"
        );
        let grant = &credentials[0];
        assert_eq!(grant.device_id, "paired-viewer");
        assert!(relay_grant_current(&live, grant));
        let broad = HostPermissions {
            view: true,
            input: true,
            clipboard: true,
            files: true,
            app_launch: true,
            theme: true,
            system: true,
            admin: true,
        };
        let permissions = effective_permissions(&broad, &grant.scopes, &broad);
        assert!(permissions.view);
        assert!(
            !permissions.input
                && !permissions.files
                && !permissions.clipboard
                && !permissions.admin
        );
        let mut editor = crate::trust_store::DeviceTrustStore::load_or_migrate(
            &path,
            b"fixture-host-identity",
            None,
        )
        .unwrap();
        editor
            .rotate("paired-viewer", "rotated-endpoint-fixture")
            .unwrap();
        live.refresh().unwrap();
        assert!(
            !relay_grant_current(&live, grant),
            "a live session using the old secret must terminate after rotation"
        );
        let rotated = relay_credentials(&live).unwrap().pop().unwrap();
        assert!(relay_grant_current(&live, &rotated));
        editor.revoke("paired-viewer").unwrap();
        live.refresh().unwrap();
        assert!(!relay_grant_current(&live, &rotated));
        assert!(relay_credentials(&live).unwrap().is_empty());
        std::fs::remove_file(&path).unwrap();
        std::fs::remove_dir_all(path.parent().unwrap()).unwrap();
    }

    /// Admission state fixture mirroring the poll loop's bookkeeping maps.
    struct Intake {
        active: HashMap<String, JoinHandle<ViewerOutcome>>,
        dropped: SessionHistory,
        denied: SessionHistory,
        handshaked: HashSet<String>,
        logged_passthrough: SessionHistory,
    }

    impl Intake {
        fn new() -> Self {
            Self {
                active: HashMap::new(),
                dropped: SessionHistory::new(DROP_COOLDOWN),
                denied: SessionHistory::new(HISTORY_RETENTION),
                handshaked: HashSet::new(),
                logged_passthrough: SessionHistory::new(HISTORY_RETENTION),
            }
        }

        fn decide(&mut self, session: &PendingSession, max_viewers: usize) -> SessionDecision {
            handle_pending_session(
                session,
                max_viewers,
                &self.active,
                &self.dropped,
                &self.denied,
                &self.handshaked,
                &mut self.logged_passthrough,
            )
        }
    }

    #[test]
    fn envelope_parse_table() {
        // Modern envelope: full camelCase rows parse.
        let pending = parse_pending_sessions(
            br#"{"sessions":[{"sessionId":"s1","sessionToken":"t1","relayEndpoint":"https://relay.example.test","agreedTransport":"WEBRTC","e2eeSecret":"worm"}]}"#,
        )
        .expect("modern envelope parses");
        assert_eq!(pending.sessions.len(), 1);
        assert_eq!(pending.sessions[0].session_id, "s1");
        assert_eq!(pending.sessions[0].session_token, "t1");
        assert_eq!(
            pending.sessions[0].relay_endpoint,
            "https://relay.example.test"
        );
        assert_eq!(pending.sessions[0].agreed_transport, "WEBRTC");
        assert!(pending.sessions[0].ice_servers.is_empty());

        // `sessions` omitted defaults to empty.
        assert!(parse_pending_sessions(br#"{}"#)
            .expect("bare object parses")
            .sessions
            .is_empty());

        // Old relay answering a single session object degrades to "no
        // pending" instead of failing the poll loop.
        assert!(parse_pending_sessions(
            br#"{"sessionId":"s1","sessionToken":"t1","relayEndpoint":"https://relay.example.test"}"#,
        )
        .expect("old-relay single object degrades")
        .sessions
        .is_empty());

        // Malformed bodies are dropped entirely.
        assert!(parse_pending_sessions(b"not json").is_none());
        // A top-level array hits serde's positional-seq path: every field
        // falls back to its default, degrading to "no pending".
        assert!(parse_pending_sessions(b"[]")
            .expect("array envelope degrades")
            .sessions
            .is_empty());
        // One malformed row fails the whole envelope, exactly like the
        // previous inline `response.json::<PendingSessions>()` path.
        assert!(parse_pending_sessions(br#"{"sessions":[{"sessionId":"s1"}]}"#).is_none());
    }

    #[test]
    fn hostile_pending_envelopes_are_bounded_before_admission() {
        let row = serde_json::json!({
            "sessionId": "paired-viewer-session", "sessionToken": "routing-token",
            "relayEndpoint": "https://relay.example.test", "agreedTransport": "WEBRTC"
        });
        let rows = vec![row.clone(); 129];
        assert!(
            parse_pending_sessions(
                &serde_json::to_vec(&serde_json::json!({"sessions": rows})).unwrap()
            )
            .is_none(),
            "a relay must not submit an unlimited number of connection descriptors"
        );
        let mut oversized = serde_json::to_vec(
            &serde_json::json!({"sessions": [], "ignored": "x".repeat(256 * 1024)}),
        )
        .unwrap();
        assert!(
            parse_pending_sessions(&oversized).is_none(),
            "unknown fields must not bypass the response byte budget"
        );
        oversized.clear();
        for (field, value) in [
            ("sessionId", "x".repeat(129)),
            ("sessionId", "session?token=other".to_owned()),
            ("sessionToken", "x".repeat(4097)),
            ("relayEndpoint", "http://127.0.0.1.attacker.test".to_owned()),
            (
                "relayEndpoint",
                "https://user:secret@relay.example.test".to_owned(),
            ),
        ] {
            let mut bad = row.clone();
            bad[field] = serde_json::Value::String(value);
            assert!(
                parse_pending_sessions(
                    &serde_json::to_vec(&serde_json::json!({"sessions": [bad]})).unwrap()
                )
                .is_none(),
                "an invalid {field} must be rejected before its task is spawned"
            );
        }
        assert!(parse_pending_sessions(
            &serde_json::to_vec(&serde_json::json!({"sessions": vec![row; 128]})).unwrap()
        )
        .is_some());
    }

    #[tokio::test]
    async fn hostile_pending_flood_cannot_spawn_unbounded_pre_auth_tasks() {
        let mut intake = Intake::new();
        let mut tasks = Vec::new();
        for index in 0..8 {
            let handle = tokio::spawn(std::future::pending());
            tasks.push(handle.abort_handle());
            intake.active.insert(format!("connecting-{index}"), handle);
        }
        let decision = intake.decide(&pending_session("overflow", "WEBRTC", None), 32);
        for task in tasks {
            task.abort();
        }
        assert_eq!(
            decision,
            SessionDecision::Deferred,
            "failed endpoint authentication must not leave intake unbounded"
        );
        intake.active.remove("connecting-0");
        assert_eq!(
            intake.decide(&pending_session("legitimate-next", "WEBRTC", None), 32),
            SessionDecision::Spawn
        );
    }

    #[tokio::test]
    async fn untrusted_passthrough_history_does_not_grow_for_process_lifetime() {
        let mut intake = Intake::new();
        for index in 0..4096 {
            let _ = intake.decide(
                &pending_session(&format!("passthrough-{index}"), "MOQ", None),
                5,
            );
        }
        assert!(
            intake.logged_passthrough.len() <= 2048,
            "relay supplied ids need bounded retention"
        );
    }

    #[test]
    fn failed_and_dropped_session_histories_expire_without_retaining_old_ids() {
        for retention in [DROP_COOLDOWN, HISTORY_RETENTION] {
            let mut history = SessionHistory::new(retention);
            assert!(history.insert("first".into()));
            assert!(!history.insert("first".into()));
            assert_eq!(
                history.order.len(),
                1,
                "repeated relay rows cannot duplicate retained bookkeeping"
            );
            for index in 0..MAX_HISTORY_SESSIONS {
                history.insert(format!("row-{index}"));
            }
            assert_eq!(history.len(), MAX_HISTORY_SESSIONS);
            assert_eq!(history.order.len(), MAX_HISTORY_SESSIONS);
            assert!(
                !history.contains("first"),
                "oldest id is evicted at the fixed capacity"
            );
            history.prune(Instant::now() + retention);
            assert_eq!(history.len(), 0);
            assert!(history.order.is_empty());
            assert!(
                history.insert("first".into()),
                "expired rows can retry within bounded intake"
            );
            history.remove("first");
            assert_eq!(history.len(), 0);
            assert!(history.order.is_empty());
        }
    }

    #[tokio::test]
    async fn chunked_pending_body_is_bounded_without_a_content_length() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = listener.local_addr().unwrap();
        let (release, stopped) = tokio::sync::oneshot::channel();
        let server = tokio::spawn(async move {
            let (mut stream, _) = listener.accept().await.unwrap();
            let mut request = [0_u8; 2048];
            let _ = stream.read(&mut request).await.unwrap();
            stream
                .write_all(
                    b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n",
                )
                .await
                .unwrap();
            let chunk = vec![b' '; 32 * 1024];
            for _ in 0..10 {
                if stream.write_all(b"8000\r\n").await.is_err()
                    || stream.write_all(&chunk).await.is_err()
                    || stream.write_all(b"\r\n").await.is_err()
                {
                    return;
                }
            }
            // Never send EOF until intake has rejected the byte budget. A
            // collecting reader would remain stuck rather than just fail JSON.
            let _ = stopped.await;
        });
        let response = reqwest::Client::new()
            .get(format!("http://{address}"))
            .send()
            .await
            .unwrap();
        assert!(response.content_length().is_none());
        let result =
            tokio::time::timeout(Duration::from_secs(1), read_pending_response(response)).await;
        let _ = release.send(());
        assert!(
            matches!(result, Ok(None)),
            "chunked intake must reject excess bytes before waiting for the relay's EOF"
        );
        tokio::time::timeout(Duration::from_secs(2), server)
            .await
            .unwrap()
            .unwrap();
    }

    #[tokio::test]
    async fn admission_decision_table() {
        let mut intake = Intake::new();

        // Fresh WebRTC sessions spawn with the device credential.
        assert_eq!(
            intake.decide(&pending_session("s1", "WEBRTC", None), 2),
            SessionDecision::Spawn
        );
        // Transport matching is case-insensitive.
        assert_eq!(
            intake.decide(&pending_session("s1b", "webrtc", None), 2),
            SessionDecision::Spawn
        );
        // An unknown/missing transport still goes down the WebRTC path.
        assert_eq!(
            intake.decide(&pending_session("s1c", "", None), 2),
            SessionDecision::Spawn
        );

        // Relay secrets are routing metadata and never select endpoint authority.
        assert_eq!(
            intake.decide(&pending_session("s2", "WEBRTC", Some("wormhole-secret")), 2),
            SessionDecision::Spawn
        );
        // Empty relay secrets confer no authority either.
        assert_eq!(
            intake.decide(&pending_session("s3", "WEBRTC", Some("")), 2),
            SessionDecision::Spawn
        );

        // QUIC/MoQ pass-through is logged once per session id.
        for transport in ["MOQ", "quic", "MoQ"] {
            let sid = format!("passthrough-{transport}");
            assert_eq!(
                intake.decide(&pending_session(&sid, transport, None), 2),
                SessionDecision::Passthrough {
                    first_sighting: true
                }
            );
            assert_eq!(
                intake.decide(&pending_session(&sid, transport, None), 2),
                SessionDecision::Passthrough {
                    first_sighting: false
                }
            );
        }

        // Active / drop-cooldown / denylist suppression wins over every
        // other rule, including pass-through transports.
        intake.active.insert(
            "busy".to_owned(),
            tokio::spawn(async { ViewerOutcome::Handshaked }),
        );
        assert_eq!(
            intake.decide(&pending_session("busy", "WEBRTC", None), 2),
            SessionDecision::Suppressed
        );
        intake.dropped.insert("cooling".to_owned());
        assert_eq!(
            intake.decide(&pending_session("cooling", "WEBRTC", None), 2),
            SessionDecision::Suppressed
        );
        intake.denied.insert("burned".to_owned());
        assert_eq!(
            intake.decide(&pending_session("burned", "QUIC", None), 2),
            SessionDecision::Suppressed
        );

        // The handshaked-viewer cap defers new sessions of every transport
        // and does not mark pass-through ids as logged while deferring.
        intake.handshaked.insert("v1".to_owned());
        intake.handshaked.insert("v2".to_owned());
        assert_eq!(
            intake.decide(&pending_session("s4", "WEBRTC", None), 2),
            SessionDecision::Deferred
        );
        assert_eq!(
            intake.decide(&pending_session("moq-deferred", "MOQ", None), 2),
            SessionDecision::Deferred
        );
        assert!(!intake.logged_passthrough.contains("moq-deferred"));
        // `max_viewers = 0` disables fan-out entirely.
        assert_eq!(
            intake.decide(&pending_session("s4b", "WEBRTC", None), 0),
            SessionDecision::Deferred
        );
        // A freed slot admits the next session again.
        intake.handshaked.remove("v2");
        assert_eq!(
            intake.decide(&pending_session("s5", "WEBRTC", None), 2),
            SessionDecision::Spawn
        );
    }

    /// Request log of the in-process fake relay.
    #[derive(Default)]
    struct RelayLog {
        pending_polls: std::sync::atomic::AtomicUsize,
        pending_paths: Mutex<Vec<String>>,
        pending_auth: Mutex<Vec<String>>,
        /// All signaling traffic per session id (GET polls + trickle POSTs).
        signal_requests: Mutex<HashMap<String, usize>>,
        /// `GET /v1/webrtc/signal?...role=offer` polls per session id: one
        /// per spawned viewer task.
        offer_polls: Mutex<HashMap<String, usize>>,
    }

    /// Serve a minimal HTTP/1.1 relay: the pending poll plus a WebRTC
    /// signaling endpoint that always answers with an undecodable envelope
    /// (`sdp` must be a string) so viewer handshakes fail fast and the poll
    /// loop denylists the session instead of respawning forever.
    fn spawn_fake_relay(listener: TcpListener, envelope: String) -> (String, Arc<RelayLog>) {
        let address = listener.local_addr().expect("fake relay address");
        let log = Arc::new(RelayLog::default());
        let log_for_thread = log.clone();
        std::thread::spawn(move || {
            for stream in listener.incoming() {
                let Ok(stream) = stream else { continue };
                let log = log_for_thread.clone();
                let envelope = envelope.clone();
                std::thread::spawn(move || serve_relay_connection(stream, &envelope, &log));
            }
        });
        (format!("http://{address}"), log)
    }

    fn serve_relay_connection(
        mut stream: TcpStream,
        envelope: &str,
        log: &RelayLog,
    ) -> std::io::Result<()> {
        let mut buffer = Vec::new();
        let mut chunk = [0u8; 4096];
        // Read the full request: headers plus any Content-Length body.
        loop {
            let read = stream.read(&mut chunk)?;
            if read == 0 {
                return Ok(());
            }
            buffer.extend_from_slice(&chunk[..read]);
            if let Some(header_end) = buffer.windows(4).position(|window| window == b"\r\n\r\n") {
                let content_length = content_length_of(&buffer[..header_end]);
                if buffer.len() >= header_end + 4 + content_length {
                    break;
                }
            }
        }
        let header_end = buffer
            .windows(4)
            .position(|window| window == b"\r\n\r\n")
            .expect("request header terminator");
        let head = String::from_utf8_lossy(&buffer[..header_end]).to_string();
        let mut request_line = head.lines().next().expect("request line").split(' ');
        let method = request_line.next().unwrap_or_default().to_owned();
        let target = request_line.next().unwrap_or_default().to_owned();

        if target.starts_with("/v1/devices/pending") {
            log.pending_polls.fetch_add(1, Ordering::SeqCst);
            log.pending_paths.lock().push(target.clone());
            log.pending_auth
                .lock()
                .push(header_value(&head, "authorization").unwrap_or_default());
            respond(&mut stream, 200, envelope)
        } else if target.starts_with("/v1/webrtc/signal") {
            if method == "GET" {
                let sid = query_param(&target, "sessionId");
                if let Some(sid) = sid {
                    *log.signal_requests.lock().entry(sid.clone()).or_insert(0) += 1;
                    if target.contains("role=offer") {
                        *log.offer_polls.lock().entry(sid).or_insert(0) += 1;
                    }
                }
            } else {
                // Trickle-ICE POSTs carry sessionId inside the JSON body.
                let body = &buffer[header_end + 4..];
                if let Ok(value) = serde_json::from_slice::<serde_json::Value>(body) {
                    if let Some(sid) = value.get("sessionId").and_then(|v| v.as_str()) {
                        *log.signal_requests
                            .lock()
                            .entry(sid.to_owned())
                            .or_insert(0) += 1;
                    }
                }
            }
            respond(&mut stream, 200, r#"{"sdp":5}"#)
        } else {
            respond(&mut stream, 404, "{}")
        }
    }

    fn content_length_of(head: &[u8]) -> usize {
        let head = String::from_utf8_lossy(head).to_ascii_lowercase();
        for line in head.lines() {
            if let Some(value) = line.strip_prefix("content-length:") {
                return value.trim().parse().unwrap_or(0);
            }
        }
        0
    }

    fn header_value(head: &str, name: &str) -> Option<String> {
        head.lines().find_map(|line| {
            let (key, value) = line.split_once(':')?;
            key.trim()
                .eq_ignore_ascii_case(name)
                .then(|| value.trim().to_owned())
        })
    }

    fn query_param(target: &str, key: &str) -> Option<String> {
        let query = target.split_once('?')?.1;
        query.split('&').find_map(|pair| {
            let (k, v) = pair.split_once('=')?;
            (k == key).then(|| v.to_owned())
        })
    }

    fn respond(stream: &mut TcpStream, status: u16, body: &str) -> std::io::Result<()> {
        let reason = if status == 200 { "OK" } else { "Not Found" };
        let response = format!(
            "HTTP/1.1 {status} {reason}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
            body.len()
        );
        stream.write_all(response.as_bytes())
    }

    /// Drive the real poll loop against an in-process fake relay on loopback
    /// (permitted signaling transport) and observe it end to end: envelope
    /// fetch, QUIC/MoQ pass-through, viewer spawn, and the permanent
    /// denylist that keeps a dead relay row from respawning.
    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn real_poll_loop_spawns_viewers_and_denylists_failed_handshakes() {
        let listener = TcpListener::bind("127.0.0.1:0").expect("bind fake relay");
        let base = {
            let address = listener.local_addr().unwrap();
            format!("http://{address}")
        };
        let envelope = format!(
            r#"{{"sessions":[{{"sessionId":"moq-1","sessionToken":"tm","relayEndpoint":"{base}","agreedTransport":"MOQ"}},{{"sessionId":"web-1","sessionToken":"tw","relayEndpoint":"{base}","agreedTransport":"WEBRTC"}}]}}"#
        );
        let (relay_url, log) = spawn_fake_relay(listener, envelope);

        let (trust_path, live_trust) = test_live_trust();
        spawn_poll_for_test(relay_url, live_trust);

        // The loop polls every 2s. Four polls guarantee the failed viewer was
        // reaped and denylisted before the last two.
        let deadline = Instant::now() + Duration::from_secs(30);
        while log.pending_polls.load(Ordering::SeqCst) < 4 {
            assert!(
                Instant::now() < deadline,
                "relay poll loop never reached four polls"
            );
            tokio::time::sleep(Duration::from_millis(100)).await;
        }

        // web-1 was handed to exactly one viewer whose handshake failed.
        let web_spawns = || log.offer_polls.lock().get("web-1").copied().unwrap_or(0);
        while web_spawns() == 0 {
            assert!(Instant::now() < deadline, "web-1 viewer was never spawned");
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
        assert_eq!(web_spawns(), 1, "failed session spawned exactly one viewer");

        // One extra poll cycle must not respawn the denylisted session.
        tokio::time::sleep(Duration::from_millis(2_600)).await;
        assert_eq!(
            web_spawns(),
            1,
            "denylisted session id must not respawn while the relay still lists it"
        );

        // QUIC/MoQ pass-through never touches the WebRTC signaling path.
        assert_eq!(
            log.signal_requests.lock().get("moq-1").copied(),
            None,
            "MOQ session must not be handed to the WebRTC viewer path"
        );

        // Every poll authenticated with the device token and targeted this
        // device with all=true.
        let paths = log.pending_paths.lock().clone();
        assert!(!paths.is_empty());
        assert!(paths
            .iter()
            .all(|path| { path.contains("deviceId=test-device") && path.contains("all=true") }));
        let auth = log.pending_auth.lock().clone();
        assert!(auth.iter().all(|value| value == "Bearer test-token"));
        std::fs::remove_file(&trust_path).unwrap();
        std::fs::remove_dir_all(trust_path.parent().unwrap()).unwrap();
    }

    /// The production poll loop with fixture capture/encoder state.
    fn spawn_poll_for_test(relay_url: String, live_trust: Arc<LiveTrustState>) {
        let (audio_tx, _audio_rx) = broadcast::channel::<EncodedAudioFrame>(16);
        spawn_relay_poll(
            relay_url,
            "test-device".to_owned(),
            "test-token".to_owned(),
            live_trust,
            Arc::new(ViewerVideoFactory {
                capture: Arc::new(crate::capture_fanout::CaptureFanout::default()),
                display: Arc::new(crate::display_selection::DisplaySelection::new(0)),
                defaults: (640, 360, 1000, 30),
                codec: lumina_core::capabilities::VideoCodec::H264,
                speed: 10,
                preference: lumina_encode::video::EncoderPreference::Cpu,
                state: crate::sharing_state::SharingState::new(None, serde_json::json!({})),
            }),
            audio_tx,
            Arc::new(crate::display_selection::DisplaySelection::new(0)),
            DEFAULT_MAX_VIEWERS,
            HostPermissions {
                view: true,
                input: true,
                clipboard: true,
                files: true,
                app_launch: false,
                theme: true,
                system: false,
                admin: false,
            },
            SessionLimitPolicy::default(),
        );
    }

    #[test]
    fn poll_responses_are_classified() {
        assert_eq!(PollStatus::classify(200), PollStatus::Ok);
        assert_eq!(PollStatus::classify(204), PollStatus::Ok);
        assert_eq!(PollStatus::classify(401), PollStatus::AccessRevoked);
        assert_eq!(PollStatus::classify(403), PollStatus::AccessRevoked);
        assert_eq!(PollStatus::classify(500), PollStatus::ServerError);
        assert_eq!(PollStatus::classify(503), PollStatus::ServerError);
        assert_eq!(PollStatus::classify(429), PollStatus::ServerError);
        assert_eq!(PollStatus::classify(404), PollStatus::Rejected);
        assert!(PollStatus::AccessRevoked
            .describe()
            .contains("relay access revoked"));
    }

    #[test]
    fn poll_health_logs_once_per_state_change_and_backs_off_on_server_errors() {
        let mut health = PollHealth::new();
        // A healthy start is silent and polls at the normal cadence.
        assert_eq!(health.observe(PollStatus::Ok), None);
        assert_eq!(health.next_delay(), POLL_INTERVAL);
        // The first 5xx is announced; repeats are not.
        assert!(health.observe(PollStatus::ServerError).is_some());
        assert_eq!(health.next_delay(), POLL_INTERVAL);
        assert_eq!(health.observe(PollStatus::ServerError), None);
        assert_eq!(health.next_delay(), POLL_INTERVAL * 2);
        assert_eq!(health.observe(PollStatus::ServerError), None);
        assert_eq!(health.next_delay(), POLL_INTERVAL * 4);
        for _ in 0..20 {
            assert_eq!(health.observe(PollStatus::ServerError), None);
        }
        assert_eq!(health.next_delay(), MAX_POLL_BACKOFF, "backoff is capped");
        // A different failure is a state change; recovery is announced once.
        assert!(health.observe(PollStatus::Unreachable).is_some());
        assert_eq!(
            health.observe(PollStatus::Ok),
            Some(PollStatus::Ok.describe())
        );
        assert_eq!(
            health.next_delay(),
            POLL_INTERVAL,
            "recovery resets backoff"
        );
        assert_eq!(health.observe(PollStatus::Ok), None);
    }

    /// Serves every request with `status` and counts the polls.
    fn status_relay(status: u16) -> (String, Arc<std::sync::atomic::AtomicUsize>) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let polls = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let counted = polls.clone();
        std::thread::spawn(move || {
            for stream in listener.incoming() {
                let Ok(mut stream) = stream else { continue };
                let mut buffer = [0u8; 4096];
                let mut request = Vec::new();
                while !request.windows(4).any(|window| window == b"\r\n\r\n") {
                    match stream.read(&mut buffer) {
                        Ok(0) | Err(_) => break,
                        Ok(read) => request.extend_from_slice(&buffer[..read]),
                    }
                }
                counted.fetch_add(1, Ordering::SeqCst);
                let _ = stream.write_all(
                    format!(
                        "HTTP/1.1 {status} Status\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{{}}"
                    )
                    .as_bytes(),
                );
            }
        });
        (format!("http://{address}"), polls)
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn revoked_device_token_stops_relay_polling() {
        let (relay_url, polls) = status_relay(401);
        let (trust_path, live_trust) = test_live_trust();
        spawn_poll_for_test(relay_url, live_trust);
        let deadline = Instant::now() + Duration::from_secs(10);
        while polls.load(Ordering::SeqCst) == 0 {
            assert!(Instant::now() < deadline, "relay was never polled");
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
        // Two normal poll intervals later the loop must still have stopped.
        tokio::time::sleep(POLL_INTERVAL * 2 + Duration::from_millis(500)).await;
        assert_eq!(
            polls.load(Ordering::SeqCst),
            1,
            "a revoked token must stop polling instead of retrying forever"
        );
        let _ = std::fs::remove_dir_all(trust_path.parent().unwrap());
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn relay_server_errors_keep_polling_with_backoff() {
        let (relay_url, polls) = status_relay(503);
        let (trust_path, live_trust) = test_live_trust();
        spawn_poll_for_test(relay_url, live_trust);
        // Polls at t=0, +2s, +4s (backoff doubles after the second failure).
        let deadline = Instant::now() + Duration::from_secs(10);
        while polls.load(Ordering::SeqCst) < 2 {
            assert!(
                Instant::now() < deadline,
                "a 5xx relay must still be retried"
            );
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
        let _ = std::fs::remove_dir_all(trust_path.parent().unwrap());
    }
}
