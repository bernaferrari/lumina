// Shared-dispatcher regressions: every transport runs `run_control_loop`, so
// message handling, session limits and input activity are identical. The
// in-memory transport stands in for the relay WebRTC adapter (whose only
// differences — record decode, data-channel send, `retire()` as closer — live
// in `control_transport::WebRtcControl`); QUIC covers direct and MoQ
// sessions, and `moq_control` tests its accept path end to end.

use crate::control_transport::memory::{self, MemoryPeer};
use crate::session_limits::SessionLimitPolicy;

/// A display selection that never resolves to a real output, so admitted
/// raw input is recorded as activity but never reaches the host's pointer.
fn unavailable_display() -> Arc<crate::display_selection::DisplaySelection> {
    let display = Arc::new(crate::display_selection::DisplaySelection::new(usize::MAX));
    display.capture_unavailable(&display.request());
    display
}

fn admin_permissions() -> HostPermissions {
    HostPermissions {
        view: true,
        input: true,
        clipboard: false,
        files: false,
        app_launch: false,
        theme: false,
        system: false,
        admin: true,
    }
}

fn scripted_session(session_id: &str, limits: SessionLimits) -> ControlSession {
    let (_audio, audio_rx) = broadcast::channel(1);
    ControlSession {
        display_index: unavailable_display(),
        limits,
        ..test_session(
            session_id,
            Arc::new(StreamRuntimeConfig::viewer(1920, 1080, 12000, 60)),
            audio_rx,
            admin_permissions(),
        )
    }
}

trait ScriptPeer {
    async fn send(&mut self, message: ControlMessage);
    async fn recv(&mut self) -> ControlMessage;
}

impl ScriptPeer for MemoryPeer {
    async fn send(&mut self, message: ControlMessage) {
        self.to_host.send(message).unwrap();
    }
    async fn recv(&mut self) -> ControlMessage {
        time::timeout(Duration::from_secs(5), self.from_host.recv())
            .await
            .expect("memory reply")
            .expect("memory host alive")
    }
}

impl ScriptPeer for PeerControl {
    async fn send(&mut self, message: ControlMessage) {
        self.send_message(&message).await.unwrap();
    }
    async fn recv(&mut self) -> ControlMessage {
        time::timeout(Duration::from_secs(5), self.recv_message())
            .await
            .expect("quic reply")
            .expect("quic host alive")
    }
}

fn malformed_companion(request_id: &str) -> ControlMessage {
    ControlMessage {
        kind: lumina_core::control::MSG_COMPANION_REQUEST,
        payload: format!(r#"{{"request_id":"{request_id}"}}"#).into_bytes(),
    }
}

/// Transport-independent view of one reply (chat carries a timestamp).
fn normalize(message: &ControlMessage) -> String {
    match message.kind {
        MSG_CHAT => format!("chat:{}", message.parse_chat().unwrap().text),
        MSG_COMPANION_RESPONSE => {
            let response = message.parse_companion_response().unwrap();
            format!(
                "companion:{}:{:?}:{:?}",
                response.request_id, response.outcome, response.error
            )
        }
        kind => format!("kind {kind}: {} bytes", message.payload.len()),
    }
}

/// One message of every class the dispatcher distinguishes: lease-gated
/// input and mutations (rejected, then admitted), replies, admin-gated
/// denials, ignored viewer notices, an unknown kind and a malformed
/// companion request. Returns the normalized reply transcript.
async fn run_script(peer: &mut impl ScriptPeer) -> Vec<String> {
    let input = ControlMessage::input(r#"{"type":"mouse_move","x":0.5,"y":0.5}"#);
    peer.send(input.clone()).await; // no lease: rejected, no reply
    peer.send(ControlMessage::select_display(0)).await; // no lease: rejected
    peer.send(ControlMessage::list_displays()).await;
    peer.send(lease_request(COMPANION_LEASE_ACQUIRE_ACTION, "acquire"))
        .await;
    peer.send(ControlMessage::power_action("lock")).await; // power disabled
    peer.send(ControlMessage::vpn_start(&Default::default()))
        .await; // VPN disabled
    peer.send(ControlMessage {
        kind: MSG_REQUEST_KEYFRAME,
        payload: Vec::new(),
    })
    .await;
    peer.send(ControlMessage::chat("hello host", false)).await;
    peer.send(ControlMessage {
        kind: 0xEE,
        payload: b"unknown".to_vec(),
    })
    .await;
    peer.send(input).await; // lease held: admitted (display unavailable)
    peer.send(malformed_companion("bad")).await;
    peer.send(lease_request(COMPANION_LEASE_RELEASE_ACTION, "release"))
        .await;
    peer.send(malformed_companion("sentinel")).await;
    let mut transcript = Vec::new();
    loop {
        let reply = normalize(&peer.recv().await);
        let done = reply.starts_with("companion:sentinel:");
        transcript.push(reply);
        if done {
            return transcript;
        }
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn every_transport_dispatches_each_message_type_identically() {
    let _serial = LIVE_TEST_LOCK.lock().await;
    let pid = std::process::id();

    let (transport, mut memory_peer) = memory::pair();
    let memory_host = tokio::spawn(run_control_loop(
        transport,
        scripted_session(&format!("script-memory-{pid}"), SessionLimits::unlimited()),
    ));
    let memory_transcript = run_script(&mut memory_peer).await;

    let (_server, _endpoint, connection, mut quic_peer, host_connection, host_control) =
        connected_peer().await;
    let quic_host = tokio::spawn(run_control_loop(
        QuicControl::new(host_control, host_connection),
        scripted_session(&format!("script-quic-{pid}"), SessionLimits::unlimited()),
    ));
    let quic_transcript = run_script(&mut quic_peer).await;

    assert_eq!(
        memory_transcript, quic_transcript,
        "the relay-shaped and QUIC transports must run identical dispatch"
    );
    let applied = |id: &str| {
        normalize(&ControlMessage::companion_response(
            &CompanionResponse::applied(id),
        ))
    };
    let display_list = normalize(&ControlMessage::display_list(&available_displays()));
    assert_eq!(
        memory_transcript,
        vec![
            display_list.clone(), // session start
            display_list,         // MSG_LIST_DISPLAYS
            applied("acquire"),
            "chat:Power action 'lock' denied — remote power actions are disabled on the host."
                .to_owned(),
            "chat:VPN tunneling is disabled on this host (requires --enable-vpn).".to_owned(),
            memory_transcript[5].clone(),
            applied("release"),
            memory_transcript[7].clone(),
        ]
    );
    assert!(memory_transcript[5].starts_with("companion:bad:Some(Rejected)"));
    assert!(memory_transcript[7].starts_with("companion:sentinel:Some(Rejected)"));

    memory_host.abort();
    quic_host.abort();
    connection.close(0u32.into(), b"script complete");
}

/// Viewer audio, scroll direction and session transfers act on the host,
/// so each needs its own grant; a view-only session is never heard and
/// cannot flip the host's scrolling or write transfer records.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn viewer_audio_and_host_mutations_need_their_grant() {
    use std::sync::atomic::Ordering;
    let _serial = LIVE_TEST_LOCK.lock().await;
    let pid = std::process::id();
    let audio = ControlMessage::audio_frame(&lumina_core::control::AudioFramePayload {
        timestamp_us: 1,
        sample_rate: 48_000,
        channels: 2,
        samples: vec![0; 64],
    });
    for (name, input, expected) in [("view-only", false, 0), ("input", true, 1)] {
        let before = VIEWER_AUDIO_PLAYED.load(Ordering::SeqCst);
        let (transport, mut peer) = memory::pair();
        let (_audio, audio_rx) = broadcast::channel(1);
        let host = tokio::spawn(run_control_loop(
            transport,
            ControlSession {
                display_index: unavailable_display(),
                limits: SessionLimits::unlimited(),
                ..test_session(
                    &format!("audio-grant-{name}-{pid}"),
                    Arc::new(StreamRuntimeConfig::viewer(1920, 1080, 12000, 60)),
                    audio_rx,
                    HostPermissions {
                        input,
                        view: true,
                        clipboard: false,
                        files: false,
                        app_launch: false,
                        theme: false,
                        system: false,
                        admin: false,
                    },
                )
            },
        ));
        peer.send(audio.clone()).await;
        peer.send(malformed_companion("sentinel")).await;
        // Replies arrive in order, so the audio frame was handled first.
        loop {
            if normalize(&peer.recv().await).starts_with("companion:sentinel:") {
                break;
            }
        }
        assert_eq!(
            VIEWER_AUDIO_PLAYED.load(Ordering::SeqCst) - before,
            expected,
            "{name} session"
        );
        host.abort();
    }
}

async fn wait_closed_memory(peer: &mut MemoryPeer, within: Duration) {
    time::timeout(within, async {
        while !*peer.closed.borrow_and_update() {
            peer.closed.changed().await.unwrap();
        }
    })
    .await
    .expect("session limit must close the memory transport");
}

async fn quic_closed_reason(connection: &quinn::Connection, within: Duration) -> Vec<u8> {
    match time::timeout(within, connection.closed())
        .await
        .expect("session limit must close the QUIC connection")
    {
        quinn::ConnectionError::ApplicationClosed(close) => close.reason.to_vec(),
        other => panic!("expected an application close, got {other}"),
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn max_session_limit_ends_the_session_on_every_transport() {
    let _serial = LIVE_TEST_LOCK.lock().await;
    let policy = SessionLimitPolicy {
        max_session_millis: Some(100),
        idle_timeout_millis: None,
    };

    let (transport, mut memory_peer) = memory::pair();
    let memory_host = tokio::spawn(run_control_loop(
        transport,
        scripted_session("max-memory", policy.start_now()),
    ));
    wait_closed_memory(&mut memory_peer, Duration::from_secs(3)).await;
    time::timeout(Duration::from_secs(2), memory_host)
        .await
        .expect("the dispatcher unwinds after the limit closes its transport")
        .unwrap()
        .expect("a limit close is an orderly session end");

    let (_server, _endpoint, connection, _peer, host_connection, host_control) =
        connected_peer().await;
    let quic_host = tokio::spawn(run_control_loop(
        QuicControl::new(host_control, host_connection),
        scripted_session("max-quic", policy.start_now()),
    ));
    assert_eq!(
        quic_closed_reason(&connection, Duration::from_secs(3)).await,
        b"session_timeout"
    );
    let _ = time::timeout(Duration::from_secs(2), quic_host)
        .await
        .expect("the dispatcher unwinds after the limit closes its transport")
        .unwrap();
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn idle_timeout_ends_an_inactive_session_on_every_transport() {
    let _serial = LIVE_TEST_LOCK.lock().await;
    let policy = SessionLimitPolicy {
        max_session_millis: None,
        idle_timeout_millis: Some(200),
    };

    let (transport, mut memory_peer) = memory::pair();
    let _memory_host = tokio::spawn(run_control_loop(
        transport,
        scripted_session("idle-memory", policy.start_now()),
    ));
    wait_closed_memory(&mut memory_peer, Duration::from_secs(3)).await;

    let (_server, _endpoint, connection, _peer, host_connection, host_control) =
        connected_peer().await;
    let _quic_host = tokio::spawn(run_control_loop(
        QuicControl::new(host_control, host_connection),
        scripted_session("idle-quic", policy.start_now()),
    ));
    assert_eq!(
        quic_closed_reason(&connection, Duration::from_secs(3)).await,
        b"session_timeout"
    );
}

/// Admitted raw input refreshes the idle clock; input rejected for lack of
/// the control lease does not. Same rule on every transport.
async fn input_activity_script(peer: &mut impl ScriptPeer, limits: &SessionLimits, id: &str) {
    assert_eq!(peer.recv().await.kind, MSG_DISPLAY_LIST);
    let input = ControlMessage::input(r#"{"type":"mouse_move","x":0.25,"y":0.75}"#);
    let started = limits.last_input_millis();
    tokio::time::sleep(Duration::from_millis(20)).await;
    peer.send(input.clone()).await;
    // Round-trip a reply so the rejected input has certainly been processed.
    peer.send(malformed_companion("fence-1")).await;
    peer.recv().await;
    assert_eq!(
        limits.last_input_millis(),
        started,
        "{id}: input without the control lease is not viewer activity"
    );
    peer.send(lease_request(COMPANION_LEASE_ACQUIRE_ACTION, "acquire"))
        .await;
    peer.recv().await;
    let before = limits.last_input_millis();
    tokio::time::sleep(Duration::from_millis(20)).await;
    peer.send(input).await;
    peer.send(malformed_companion("fence-2")).await;
    peer.recv().await;
    assert!(
        limits.last_input_millis() > before,
        "{id}: admitted input must refresh the idle clock"
    );
    peer.send(lease_request(COMPANION_LEASE_RELEASE_ACTION, "release"))
        .await;
    peer.recv().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn admitted_input_refreshes_idle_clock_on_every_transport() {
    let _serial = LIVE_TEST_LOCK.lock().await;
    let pid = std::process::id();

    let limits = SessionLimits::unlimited();
    let (transport, mut memory_peer) = memory::pair();
    let memory_host = tokio::spawn(run_control_loop(
        transport,
        scripted_session(&format!("activity-memory-{pid}"), limits.clone()),
    ));
    input_activity_script(&mut memory_peer, &limits, "memory").await;
    memory_host.abort();

    let limits = SessionLimits::unlimited();
    let (_server, _endpoint, connection, mut quic_peer, host_connection, host_control) =
        connected_peer().await;
    let quic_host = tokio::spawn(run_control_loop(
        QuicControl::new(host_control, host_connection),
        scripted_session(&format!("activity-quic-{pid}"), limits.clone()),
    ));
    input_activity_script(&mut quic_peer, &limits, "quic").await;
    quic_host.abort();
    connection.close(0u32.into(), b"activity complete");
}

/// Releases the listing gate even when an assertion fails.
struct ReleaseListings;
impl Drop for ReleaseListings {
    fn drop(&mut self) {
        super::dir_listing_gate::release();
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn slow_directory_listing_never_stalls_the_dispatcher() {
    let _serial = LIVE_TEST_LOCK.lock().await;
    let mut permissions = admin_permissions();
    permissions.files = true;
    let (_audio, audio_rx) = broadcast::channel(1);
    let (transport, mut peer) = memory::pair();
    let host = tokio::spawn(run_control_loop(
        transport,
        ControlSession {
            display_index: unavailable_display(),
            ..test_session(
                &format!("held-listing-{}", std::process::id()),
                Arc::new(StreamRuntimeConfig::viewer(1920, 1080, 12000, 60)),
                audio_rx,
                permissions,
            )
        },
    ));
    assert_eq!(peer.recv().await.kind, MSG_DISPLAY_LIST);

    super::dir_listing_gate::hold();
    let _release = ReleaseListings;
    for index in 0..MAX_PENDING_DIR_LISTINGS {
        peer.send(ControlMessage::list_dir(format!("held-listing-{index}")))
            .await;
    }
    // While every allowed listing is parked on the "filesystem", the
    // dispatcher still answers, and a further listing is refused at once.
    peer.send(malformed_companion("still-responsive")).await;
    assert!(normalize(&peer.recv().await).starts_with("companion:still-responsive:"));
    peer.send(ControlMessage::list_dir("held-listing-overflow"))
        .await;
    let refused = peer.recv().await;
    assert_eq!(refused.kind, MSG_DIR_LIST);
    let refused = refused.parse_dir_list().unwrap();
    assert_eq!(refused.current_path, "held-listing-overflow");
    assert!(refused.error.unwrap().contains("still listing"));

    super::dir_listing_gate::release();
    for _ in 0..MAX_PENDING_DIR_LISTINGS {
        let listing = peer.recv().await;
        assert_eq!(
            listing.kind, MSG_DIR_LIST,
            "held listings complete after release"
        );
    }
    host.abort();
}

/// Replies until the companion response for `request_id`, skipping the
/// display list and other unsolicited messages.
async fn companion_reply(peer: &mut MemoryPeer, request_id: &str) -> CompanionResponse {
    loop {
        let message = peer.recv().await;
        if message.kind == MSG_COMPANION_RESPONSE {
            let response = message.parse_companion_response().unwrap();
            if response.request_id == request_id {
                return response;
            }
        }
    }
}

fn device_session(session_id: &str, device_id: &str) -> ControlSession {
    ControlSession {
        device: companion_lease::DeviceClaim::for_device(device_id),
        ..scripted_session(session_id, SessionLimits::unlimited())
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_reconnecting_device_takes_control_from_its_stale_session() {
    let _serial = LIVE_TEST_LOCK.lock().await;
    let pid = std::process::id();
    let stale_id = format!("takeover-stale-{pid}");
    let fresh_id = format!("takeover-fresh-{pid}");
    let other_id = format!("takeover-other-{pid}");
    let registry = companion_lease::global_registry();

    // The phone's first session holds control, then its app is killed
    // without releasing: the session stays open until it times out.
    let (transport, mut stale) = memory::pair();
    let stale_host = tokio::spawn(run_control_loop(
        transport,
        device_session(&stale_id, "phone"),
    ));
    stale
        .send(lease_request(COMPANION_LEASE_ACQUIRE_ACTION, "stale"))
        .await;
    assert_eq!(companion_reply(&mut stale, "stale").await.error, None);

    // A different paired device is still told to wait.
    let (transport, mut other) = memory::pair();
    let other_host = tokio::spawn(run_control_loop(
        transport,
        device_session(&other_id, "laptop"),
    ));
    other
        .send(lease_request(COMPANION_LEASE_ACQUIRE_ACTION, "other"))
        .await;
    assert_eq!(
        companion_reply(&mut other, "other").await.error.as_deref(),
        Some("companion control lease is held by another viewer")
    );

    // The same phone reopening the app gets control on its first request.
    let (transport, mut fresh) = memory::pair();
    let fresh_host = tokio::spawn(run_control_loop(
        transport,
        device_session(&fresh_id, "phone"),
    ));
    fresh
        .send(lease_request(COMPANION_LEASE_ACQUIRE_ACTION, "fresh"))
        .await;
    assert_eq!(companion_reply(&mut fresh, "fresh").await.error, None);
    assert!(registry.can_mutate(&fresh_id, now_millis()));
    assert!(!registry.can_mutate(&stale_id, now_millis()));

    // The stale session going away later leaves the new owner in control.
    stale_host.abort();
    let _ = stale_host.await;
    assert!(registry.can_mutate(&fresh_id, now_millis()));

    fresh
        .send(lease_request(COMPANION_LEASE_RELEASE_ACTION, "release"))
        .await;
    companion_reply(&mut fresh, "release").await;
    drop((fresh, other));
    let _ = fresh_host.await;
    let _ = other_host.await;
}
