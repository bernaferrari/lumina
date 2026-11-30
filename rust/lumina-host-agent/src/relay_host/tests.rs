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

#[tokio::test]
async fn relay_credentials_exclude_relay_known_legacy_and_enforce_rotation_revocation() {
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
    let live = Arc::new(LiveTrustState::new(store, None));
    let credentials = relay_credentials(&live).await.unwrap();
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
        !permissions.input && !permissions.files && !permissions.clipboard && !permissions.admin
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
    let rotated = relay_credentials(&live).await.unwrap().pop().unwrap();
    assert!(relay_grant_current(&live, &rotated));
    editor.revoke("paired-viewer").unwrap();
    live.refresh().unwrap();
    assert!(!relay_grant_current(&live, &rotated));
    assert!(relay_credentials(&live).await.unwrap().is_empty());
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
    assert!(
        parse_pending_sessions(br#"{}"#)
            .expect("bare object parses")
            .sessions
            .is_empty()
    );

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
    assert!(
        parse_pending_sessions(b"[]")
            .expect("array envelope degrades")
            .sessions
            .is_empty()
    );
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
    // An overlong list is cut to the cap instead of discarding every viewer.
    let mut rows = vec![row.clone(); 130];
    rows[0]["sessionId"] = serde_json::json!("first-viewer");
    let capped = parse_pending_sessions(
        &serde_json::to_vec(&serde_json::json!({"sessions": rows})).unwrap(),
    )
    .expect("an overlong list is truncated, not dropped");
    assert_eq!(
        capped.sessions.len(),
        128,
        "at most 128 rows are considered"
    );
    assert_eq!(capped.overflow, 2);
    assert_eq!(capped.sessions[0].session_id, "first-viewer");
    let mut oversized =
        serde_json::to_vec(&serde_json::json!({"sessions": [], "ignored": "x".repeat(256 * 1024)}))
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
    assert!(
        parse_pending_sessions(
            &serde_json::to_vec(&serde_json::json!({"sessions": vec![row; 128]})).unwrap()
        )
        .is_some()
    );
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
            if let Ok(value) = serde_json::from_slice::<serde_json::Value>(body)
                && let Some(sid) = value.get("sessionId").and_then(|v| v.as_str())
            {
                *log.signal_requests
                    .lock()
                    .entry(sid.to_owned())
                    .or_insert(0) += 1;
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
    assert!(
        paths
            .iter()
            .all(|path| { path.contains("deviceId=test-device") && path.contains("all=true") })
    );
    let auth = log.pending_auth.lock().clone();
    assert!(auth.iter().all(|value| value == "Bearer test-token"));
    std::fs::remove_file(&trust_path).unwrap();
    std::fs::remove_dir_all(trust_path.parent().unwrap()).unwrap();
}

/// The production poll loop with fixture capture/encoder state.
fn spawn_poll_for_test(relay_url: String, live_trust: Arc<LiveTrustState>) {
    let (audio_tx, _audio_rx) = broadcast::channel::<EncodedAudioFrame>(16);
    spawn_relay_poll(RelayPoll {
        host_identity: Arc::new(
            lumina_transport::HostIdentity::new(
                &lumina_transport::tls::generate_self_signed().unwrap(),
            )
            .unwrap(),
        ),
        relay_url,
        device_id: "test-device".to_owned(),
        device_token: "test-token".to_owned(),
        live_trust,
        video_factory: Arc::new(ViewerVideoFactory {
            configured: true,
            secondary: None,
            capture: Arc::new(crate::capture_fanout::CaptureFanout::default()),
            display: Arc::new(crate::display_selection::DisplaySelection::new(0)),
            defaults: (640, 360, 1000, 30),
            codec: lumina_core::capabilities::VideoCodec::H264,
            speed: 10,
            preference: lumina_encode::video::EncoderPreference::Cpu,
            state: crate::sharing_state::SharingState::new(None, serde_json::json!({})),
            disconnect_action: crate::power_action::DisconnectPowerAction::None,
        }),
        audio_tx,
        display_index: Arc::new(crate::display_selection::DisplaySelection::new(0)),
        max_viewers: DEFAULT_MAX_VIEWERS,
        permissions: HostPermissions {
            view: true,
            input: true,
            clipboard: true,
            files: true,
            app_launch: false,
            theme: true,
            system: false,
            admin: false,
        },
        limits: SessionLimitPolicy::default(),
    });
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
    assert!(
        PollStatus::AccessRevoked
            .describe()
            .contains("relay access revoked")
    );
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
