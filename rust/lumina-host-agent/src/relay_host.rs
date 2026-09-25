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
                    if let Ok(pending) = response.json::<PendingSessions>().await {
                        for session in pending.sessions {
                            let sid = session.session_id.clone();
                            if active.contains_key(&sid)
                                || dropped.contains_key(&sid)
                                || denied.contains(&sid)
                            {
                                continue;
                            }
                            if handshaked.len() >= max_viewers {
                                warn!(
                                    "relay max_viewers ({max_viewers}) reached; deferring session {sid}"
                                );
                                // Keep scanning: later pending entries (e.g.
                                // QUIC/MoQ pass-through logging) must not be
                                // starved by an earlier deferred session.
                                continue;
                            }
                            let transport = session.agreed_transport.to_uppercase();
                            // QUIC/MoQ viewers are served directly off --bind, not
                            // via the relay's WebRTC path: log once and move on.
                            if transport == "MOQ" || transport == "QUIC" {
                                if logged_passthrough.insert(sid.clone()) {
                                    info!(
                                        "relay session {sid} agreedTransport={transport} — host serves QUIC/MOQ on --bind; viewer needs direct reachability"
                                    );
                                }
                                continue;
                            }
                            info!("relay spawning viewer session {sid}");
                            let handle = tokio::spawn(run_viewer_session(
                                session,
                                packet_tx.clone(),
                                audio_tx.clone(),
                                stream_config.clone(),
                                display_index.clone(),
                                e2ee_credential.clone(),
                                permissions,
                                signals_tx.clone(),
                            ));
                            active.insert(sid, handle);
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
    e2ee_credential: Vec<u8>,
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

    // Prefer per-session wormhole secret when the relay minted one; otherwise
    // the long-lived device password (normal 9-digit connect).
    let session_credential: Vec<u8> = pending
        .e2ee_secret
        .as_deref()
        .map(|s| s.as_bytes().to_vec())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| e2ee_credential.clone());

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
