use std::collections::{HashMap, HashSet};
use std::sync::atomic::AtomicUsize;
use std::sync::Arc;
use std::time::{Duration, Instant};

use lumina_core::protocol::VideoPacket;
use lumina_crypto::{encrypt_video_payload, Encryptor};
use lumina_encode::video::EncodedVideoFrame;
use lumina_encode::EncodedAudioFrame;
use lumina_transport::latest::accept_encoded_frame;
use lumina_transport::webrtc::{WebRtcConfig, WebRtcConnection, MAX_SCTP_MESSAGE_SIZE};
use serde::Deserialize;
use serde_json::Value;
use tokio::sync::broadcast;
use tokio::task::JoinHandle;
use tracing::{info, warn};

use crate::control::HostPermissions;
use crate::stream_runtime::StreamRuntimeConfig;
use crate::webrtc_control;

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
    /// Optional per-session E2EE secret (wormhole/support). When set, overrides
    /// the host's long-lived device password for this viewer only.
    #[serde(default)]
    e2ee_secret: Option<String>,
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
    serde_json::from_slice(body).ok()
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
    /// they are denied permanently instead of respawning forever.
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
    /// Hand the session to a viewer task. Carries the resolved per-session
    /// E2EE credential: the relay-minted wormhole secret when present and
    /// non-empty, otherwise the long-lived device password.
    Spawn { credential: Vec<u8> },
}

/// Decide what the poll loop should do with one pending session.
///
/// Extracted from the poll loop so the admission rules — suppression by
/// active/drop-cooldown/denylist, the `max_viewers` cap, QUIC/MoQ
/// pass-through, and the per-session E2EE credential override — are
/// unit-testable without a relay. Evaluation order matches the previous
/// inline loop body exactly: suppression, then the viewer cap, then the
/// transport pass-through check.
#[allow(clippy::too_many_arguments)]
fn handle_pending_session(
    session: &PendingSession,
    device_credential: &[u8],
    max_viewers: usize,
    active: &HashMap<String, JoinHandle<ViewerOutcome>>,
    dropped: &HashMap<String, Instant>,
    denied: &HashSet<String>,
    handshaked: &HashSet<String>,
    logged_passthrough: &mut HashSet<String>,
) -> SessionDecision {
    let sid = session.session_id.as_str();
    if active.contains_key(sid) || dropped.contains_key(sid) || denied.contains(sid) {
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
    // Prefer per-session wormhole secret when the relay minted one; otherwise
    // the long-lived device password (normal 9-digit connect).
    let credential = session
        .e2ee_secret
        .as_deref()
        .map(|secret| secret.as_bytes().to_vec())
        .filter(|secret| !secret.is_empty())
        .unwrap_or_else(|| device_credential.to_vec());
    SessionDecision::Spawn { credential }
}

/// Spawn the relay poll loop that fans one shared encoder out to many viewers.
///
/// Each pending session becomes its own tokio task with an independent WebRTC
/// connection subscribed to the shared `broadcast::Sender<EncodedVideoFrame>`.
/// There is **no per-viewer re-encoding**: every viewer receives the same
/// encoded stream, each re-encrypted under its own nonce counter.
///
/// `max_viewers` caps concurrent *handshaked* viewers (`0` disables fan-out
/// entirely); sessions still connecting do not starve later pending entries.
#[allow(clippy::too_many_arguments)]
pub fn spawn_relay_poll(
    relay_url: String,
    device_id: String,
    device_token: String,
    e2ee_credential: Vec<u8>,
    packet_tx: broadcast::Sender<EncodedVideoFrame>,
    audio_tx: broadcast::Sender<EncodedAudioFrame>,
    stream_config: Arc<StreamRuntimeConfig>,
    display_index: Arc<AtomicUsize>,
    max_viewers: usize,
    permissions: HostPermissions,
) {
    tokio::spawn(async move {
        let client = reqwest::Client::builder()
            .timeout(Duration::from_secs(15))
            .connect_timeout(Duration::from_secs(5))
            .pool_idle_timeout(Duration::from_secs(30))
            .build()
            .unwrap_or_else(|_| reqwest::Client::new());
        // session_id -> live viewer forwarding task (connecting or connected).
        let mut active: HashMap<String, JoinHandle<ViewerOutcome>> = HashMap::new();
        // session_id -> when it was last dropped (cooldown denylist).
        let mut dropped: HashMap<String, Instant> = HashMap::new();
        // Session ids that ended in a connect failure: never respawned. The
        // relay keeps serving stale pending rows for dead peers; without a
        // permanent denylist the poll loop resurrects them every cooldown.
        let mut denied: HashSet<String> = HashSet::new();
        // Session ids whose handshake completed and whose task is still live.
        // Only these occupy `max_viewers` slots — a session stuck connecting
        // or one that already failed must not starve real viewers.
        let mut handshaked: HashSet<String> = HashSet::new();
        // Live handshake notifications from viewer tasks.
        let (signals_tx, mut signals_rx) =
            tokio::sync::mpsc::unbounded_channel::<(String, ViewerSignal)>();
        // MOQ/QUIC session ids already logged (no WebRTC fan-out for these).
        let mut logged_passthrough: HashSet<String> = HashSet::new();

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
                            dropped.insert(sid.clone(), Instant::now());
                        }
                        outcome => {
                            // Connect/handshake failure (or a panic): the
                            // session id is burned for the lifetime of this
                            // host so a dead relay row cannot respawn it.
                            handshaked.remove(&sid);
                            denied.insert(sid.clone());
                            if let Ok(outcome) = outcome {
                                warn!("relay session {sid} ended before handshake ({outcome:?}) — denylisted");
                            } else {
                                warn!("relay session {sid} viewer task panicked — denylisted");
                            }
                        }
                    }
                }
                logged_passthrough.remove(&sid);
            }
            dropped.retain(|_, when| when.elapsed() < DROP_COOLDOWN);
            // Fold in handshake notifications that arrived mid-poll.
            while let Ok((sid, signal)) = signals_rx.try_recv() {
                match signal {
                    ViewerSignal::Handshaked => {
                        handshaked.insert(sid);
                    }
                }
            }

            let url = format!(
                "{}/v1/devices/pending?deviceId={device_id}&all=true",
                relay_url.trim_end_matches('/')
            );
            match client.get(&url).bearer_auth(&device_token).send().await {
                Ok(response) if response.status().is_success() => {
                    let pending = response
                        .bytes()
                        .await
                        .ok()
                        .and_then(|body| parse_pending_sessions(&body));
                    if let Some(pending) = pending {
                        for session in pending.sessions {
                            let sid = session.session_id.clone();
                            match handle_pending_session(
                                &session,
                                &e2ee_credential,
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
                                SessionDecision::Spawn { credential } => {
                                    info!("relay spawning viewer session {sid}");
                                    let handle = tokio::spawn(run_viewer_session(
                                        session,
                                        packet_tx.clone(),
                                        audio_tx.clone(),
                                        stream_config.clone(),
                                        display_index.clone(),
                                        credential,
                                        permissions,
                                        signals_tx.clone(),
                                    ));
                                    active.insert(sid, handle);
                                }
                            }
                        }
                    }
                }
                Ok(_) => {}
                Err(error) => warn!("relay pending poll failed: {error}"),
            }

            tokio::time::sleep(Duration::from_secs(2)).await;
        }
    });
}

/// One viewer: a single WebRTC connection subscribed to the shared broadcast
/// encoder. Each viewer gets its own [`Encryptor`] (independent nonce counter)
/// and its own control/data-channel loop, so fan-out adds no re-encoding cost.
async fn run_viewer_session(
    pending: PendingSession,
    packet_tx: broadcast::Sender<EncodedVideoFrame>,
    audio_tx: broadcast::Sender<EncodedAudioFrame>,
    stream_config: Arc<StreamRuntimeConfig>,
    display_index: Arc<AtomicUsize>,
    // Per-session E2EE credential, resolved by the poll loop's admission
    // decision: the relay-minted wormhole secret when present and non-empty,
    // otherwise the long-lived device password (normal 9-digit connect).
    session_credential: Vec<u8>,
    permissions: HostPermissions,
    signals: tokio::sync::mpsc::UnboundedSender<(String, ViewerSignal)>,
) -> ViewerOutcome {
    let session_id = pending.session_id.clone();
    let stun_url = ice_servers_json(&pending.ice_servers);
    let connection = match WebRtcConnection::connect_host(WebRtcConfig {
        signaling_url: pending.relay_endpoint.clone(),
        session_id: pending.session_id.clone(),
        session_token: Some(pending.session_token),
        stun_url,
    })
    .await
    {
        Ok(connection) => connection,
        Err(error) => {
            warn!("relay WebRTC host connect failed for session {session_id}: {error}");
            return ViewerOutcome::ConnectFailed;
        }
    };
    info!("relay WebRTC host connected for session {session_id}");
    let connection = Arc::new(connection);

    // Credential resolution lives in `handle_pending_session` so the
    // admission decision and the override rule are tested together.

    // Require native X25519 FS over the control data channel. A browser that
    // cannot authenticate is disconnected; plaintext control is never enabled.
    let video_key =
        match lumina_transport::server_handshake_webrtc(connection.as_ref(), &session_credential)
            .await
        {
            Ok(secret) => {
                info!("relay session {session_id}: browser/native FS ECDHE video key");
                // Occupies a max_viewers slot from here on; the poll loop
                // releases it when this task is reaped.
                let _ = signals.send((session_id.clone(), ViewerSignal::Handshaked));
                secret.key(lumina_crypto::LABEL_VIDEO_S2C)
            }
            Err(error) => {
                warn!("relay session {session_id}: E2EE handshake rejected viewer: {error}");
                return ViewerOutcome::ConnectFailed;
            }
        };

    // Control/data-channel loop starts AFTER handshake so MSG_HANDSHAKE frames
    // are not consumed by the input/display handler.
    let control_session_id = session_id.clone();
    let control_task = tokio::spawn({
        let connection = connection.clone();
        let display_index = display_index.clone();
        let stream_config = stream_config.clone();
        let audio_rx = audio_tx.subscribe();
        async move {
            webrtc_control::run_webrtc_control_loop(
                connection,
                display_index,
                stream_config,
                audio_rx,
                control_session_id,
                permissions,
            )
            .await;
        }
    });

    // Video forwarding: subscribe independently to the shared broadcast encoder.
    if !permissions.view {
        // Keep the authenticated control channel alive for an explicitly
        // non-viewing device, but never publish media to it.
        let _ = control_task.await;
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
        match video_rx.recv().await {
            Ok(encoded) => {
                if !accept_encoded_frame(&mut needs_keyframe, encoded.is_keyframe) {
                    continue;
                }
                let mut payload = encoded.data;
                match encrypt_video_payload(&mut encryptor, &payload) {
                    Ok(ciphertext) => payload = ciphertext,
                    Err(error) => {
                        warn!("relay video encrypt failed for session {session_id}: {error}");
                        needs_keyframe = true;
                        stream_config.request_keyframe();
                        continue;
                    }
                }
                let packet = VideoPacket {
                    width: encoded.width,
                    height: encoded.height,
                    timestamp_us: encoded.timestamp_us,
                    keyframe: encoded.is_keyframe,
                    encrypted: true,
                    payload,
                };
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
                if connection.send_video(&encoded_packet).await.is_err() {
                    info!("relay viewer session {session_id} disconnected");
                    break;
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
    ViewerOutcome::Handshaked
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Read as _, Write as _};
    use std::net::{TcpListener, TcpStream};
    use std::sync::atomic::Ordering;
    use parking_lot::Mutex;

    const DEVICE_CREDENTIAL: &[u8] = b"123456789";

    fn pending_session(sid: &str, transport: &str, e2ee_secret: Option<&str>) -> PendingSession {
        PendingSession {
            session_id: sid.to_owned(),
            session_token: format!("token-{sid}"),
            relay_endpoint: "https://relay.example.test".to_owned(),
            ice_servers: Vec::new(),
            agreed_transport: transport.to_owned(),
            e2ee_secret: e2ee_secret.map(str::to_owned),
        }
    }

    /// Admission state fixture mirroring the poll loop's bookkeeping maps.
    struct Intake {
        active: HashMap<String, JoinHandle<ViewerOutcome>>,
        dropped: HashMap<String, Instant>,
        denied: HashSet<String>,
        handshaked: HashSet<String>,
        logged_passthrough: HashSet<String>,
    }

    impl Intake {
        fn new() -> Self {
            Self {
                active: HashMap::new(),
                dropped: HashMap::new(),
                denied: HashSet::new(),
                handshaked: HashSet::new(),
                logged_passthrough: HashSet::new(),
            }
        }

        fn decide(&mut self, session: &PendingSession, max_viewers: usize) -> SessionDecision {
            handle_pending_session(
                session,
                DEVICE_CREDENTIAL,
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
        assert_eq!(pending.sessions[0].relay_endpoint, "https://relay.example.test");
        assert_eq!(pending.sessions[0].agreed_transport, "WEBRTC");
        assert_eq!(pending.sessions[0].e2ee_secret.as_deref(), Some("worm"));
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
        assert!(
            parse_pending_sessions(br#"{"sessions":[{"sessionId":"s1"}]}"#).is_none()
        );
    }

    #[tokio::test]
    async fn admission_decision_table() {
        let mut intake = Intake::new();

        // Fresh WebRTC sessions spawn with the device credential.
        assert_eq!(
            intake.decide(&pending_session("s1", "WEBRTC", None), 2),
            SessionDecision::Spawn {
                credential: DEVICE_CREDENTIAL.to_vec(),
            }
        );
        // Transport matching is case-insensitive.
        assert_eq!(
            intake.decide(&pending_session("s1b", "webrtc", None), 2),
            SessionDecision::Spawn {
                credential: DEVICE_CREDENTIAL.to_vec(),
            }
        );
        // An unknown/missing transport still goes down the WebRTC path.
        assert_eq!(
            intake.decide(&pending_session("s1c", "", None), 2),
            SessionDecision::Spawn {
                credential: DEVICE_CREDENTIAL.to_vec(),
            }
        );

        // A per-session wormhole secret overrides the device credential...
        assert_eq!(
            intake.decide(&pending_session("s2", "WEBRTC", Some("wormhole-secret")), 2),
            SessionDecision::Spawn {
                credential: b"wormhole-secret".to_vec(),
            }
        );
        // ...but an empty secret falls back to it.
        assert_eq!(
            intake.decide(&pending_session("s3", "WEBRTC", Some("")), 2),
            SessionDecision::Spawn {
                credential: DEVICE_CREDENTIAL.to_vec(),
            }
        );

        // QUIC/MoQ pass-through is logged once per session id.
        for transport in ["MOQ", "quic", "MoQ"] {
            let sid = format!("passthrough-{transport}");
            assert_eq!(
                intake.decide(&pending_session(&sid, transport, None), 2),
                SessionDecision::Passthrough { first_sighting: true }
            );
            assert_eq!(
                intake.decide(&pending_session(&sid, transport, None), 2),
                SessionDecision::Passthrough { first_sighting: false }
            );
        }

        // Active / drop-cooldown / denylist suppression wins over every
        // other rule, including pass-through transports.
        intake
            .active
            .insert("busy".to_owned(), tokio::spawn(async { ViewerOutcome::Handshaked }));
        assert_eq!(
            intake.decide(&pending_session("busy", "WEBRTC", None), 2),
            SessionDecision::Suppressed
        );
        intake.dropped.insert("cooling".to_owned(), Instant::now());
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
            SessionDecision::Spawn {
                credential: DEVICE_CREDENTIAL.to_vec(),
            }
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
            if let Some(header_end) = buffer
                .windows(4)
                .position(|window| window == b"\r\n\r\n")
            {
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

        let (packet_tx, _packet_rx) = broadcast::channel::<EncodedVideoFrame>(16);
        let (audio_tx, _audio_rx) = broadcast::channel::<EncodedAudioFrame>(16);
        spawn_relay_poll(
            relay_url,
            "test-device".to_owned(),
            "test-token".to_owned(),
            DEVICE_CREDENTIAL.to_vec(),
            packet_tx,
            audio_tx,
            Arc::new(StreamRuntimeConfig::new(640, 360, 1000, 30, "bt709")),
            Arc::new(AtomicUsize::new(0)),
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
        );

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
        let web_spawns = || {
            log.offer_polls
                .lock()
                .get("web-1")
                .copied()
                .unwrap_or(0)
        };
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
        assert!(paths.iter().all(|path| {
            path.contains("deviceId=test-device") && path.contains("all=true")
        }));
        let auth = log.pending_auth.lock().clone();
        assert!(auth.iter().all(|value| value == "Bearer test-token"));
    }
}
