use super::host::host_session_authorization;
use super::*;

/// A relay test host's identity and the pin file a paired viewer would hold.
fn pinned_relay_host(name: &str) -> (lumina_transport::HostIdentity, String) {
    let identity = lumina_transport::tls::generate_self_signed().unwrap();
    let path = std::env::temp_dir().join(format!(
        "lumina-relay-pin-{}-{name}.der",
        std::process::id()
    ));
    std::fs::write(&path, identity.cert().as_ref()).unwrap();
    (
        lumina_transport::HostIdentity::new(&identity).unwrap(),
        path.to_string_lossy().into_owned(),
    )
}

/// Exercises the production dispatch against real local QUIC/WebRTC
/// peers. The relay is confined to loopback; no public STUN or host is
/// involved. Dropping the fixture retires every registry entry and task,
/// including when an assertion fails.
struct ControlPeers {
    runtime: Arc<Runtime>,
    relay_url: String,
    relay: tokio::task::JoinHandle<()>,
    sessions: Vec<crate::engine::SessionLease>,
    previous_active: Option<crate::engine::SessionLease>,
}

impl ControlPeers {
    fn new() -> Self {
        let runtime = Arc::new(
            tokio::runtime::Builder::new_multi_thread()
                .worker_threads(2)
                .enable_all()
                .build()
                .unwrap(),
        );
        let listener = runtime.block_on(tokio::net::TcpListener::bind("127.0.0.1:0"));
        let listener = listener.unwrap();
        let relay_url = format!("http://{}", listener.local_addr().unwrap());
        let signals = Arc::new(Mutex::new(Vec::<serde_json::Value>::new()));
        let relay = runtime.spawn(async move {
            let mut requests = tokio::task::JoinSet::new();
            loop {
                tokio::select! {
                    connection = listener.accept() => {
                        let Ok((socket, _)) = connection else { break };
                        let signals = Arc::clone(&signals);
                        requests.spawn(async move {
                            let _ = tokio::time::timeout(
                                std::time::Duration::from_secs(2),
                                serve_control_signal(socket, signals),
                            ).await;
                        });
                    }
                    _ = requests.join_next(), if !requests.is_empty() => {}
                }
            }
        });
        Self {
            runtime,
            relay_url,
            relay,
            sessions: Vec::new(),
            previous_active: crate::engine::ENGINE.lock().current_session(),
        }
    }

    fn webrtc_owner(&mut self, room: &str) -> (crate::engine::SessionLease, Arc<WebRtcConnection>) {
        self.webrtc_owner_with_video_probe(room, true)
    }

    fn webrtc_owner_with_video_probe(
        &mut self,
        room: &str,
        probe_video: bool,
    ) -> (crate::engine::SessionLease, Arc<WebRtcConnection>) {
        let config = WebRtcConfig {
            signaling_url: self.relay_url.clone(),
            session_id: room.into(),
            session_token: None,
            stun_url: Some("stun:127.0.0.1:9".into()),
        };
        let (viewer, peer) = self.runtime.block_on(async {
            tokio::time::timeout(std::time::Duration::from_secs(10), async {
                let (viewer, peer) = tokio::try_join!(
                    WebRtcConnection::connect_viewer(config.clone()),
                    WebRtcConnection::connect_host(config),
                )
                .expect("local WebRTC peers must negotiate");
                let viewer = Arc::new(viewer);
                let peer = Arc::new(peer);
                // A returned connection must immediately support the
                // native handshake. Exercise both directions plus the
                // host's video sender before testing registry ownership.
                tokio::time::timeout(std::time::Duration::from_secs(2), async {
                    // Before authentication only handshake-phase frames pass.
                    let probe = |text: &[u8]| {
                        lumina_core::control::ControlMessage {
                            kind: lumina_core::control::MSG_HANDSHAKE,
                            payload: text.to_vec(),
                        }
                        .encode()
                    };
                    viewer.send_control(&probe(b"ready")).await.unwrap();
                    assert_eq!(peer.recv_control().await.unwrap(), probe(b"ready"));
                    peer.send_control(&probe(b"host-ready")).await.unwrap();
                    assert_eq!(viewer.recv_control().await.unwrap(), probe(b"host-ready"));
                    assert!(
                        viewer
                            .send_control(&vec![
                                0;
                                lumina_transport::webrtc::MAX_SCTP_MESSAGE_SIZE + 1
                            ])
                            .await
                            .is_err()
                    );
                    if probe_video {
                        let mut video = viewer.take_video_receiver().unwrap();
                        assert!(viewer.take_video_receiver().is_err());
                        let frame = vec![0x5a; 70 * 1024];
                        peer.send_video(&frame).await.unwrap();
                        let mut reassembler = FrameReassembler::default();
                        loop {
                            let fragment = video.recv().await.unwrap();
                            assert!(
                                fragment.len() <= lumina_transport::webrtc::MAX_SCTP_MESSAGE_SIZE
                            );
                            if let ReassemblyOutcome::Complete(received) =
                                reassembler.push(fragment)
                            {
                                assert_eq!(received, frame);
                                break;
                            }
                        }
                    }
                })
                .await
                .expect("local WebRTC channels must deliver control and fragmented video");
                // Fixture keys stand in for the handshake: authenticated
                // kinds never travel in plaintext.
                viewer
                    .enable_control_crypto(&[0x11; 32], &[0x22; 32])
                    .unwrap();
                peer.enable_control_crypto(&[0x22; 32], &[0x11; 32])
                    .unwrap();
                (viewer, peer)
            })
            .await
            .expect("local WebRTC pair must connect within the fixture budget")
        });
        let (session, transport) = {
            let mut registry = crate::engine::ENGINE.lock();
            let session = registry
                .session_by_id(room)
                .unwrap_or_else(|| registry.create_session());
            self.sessions.push(session.clone());
            let transport = registry
                .install_transport(&session, NativeTransportKind::WebRtc)
                .unwrap();
            (session, transport)
        };
        let mut registry = WEBRTC.lock();
        let state = registry.ensure_state(session.clone()).unwrap();
        state.connection = Some(viewer);
        state.runtime = Some(Arc::clone(&self.runtime));
        state.transport = Some(transport);
        state.role = Some(WebRtcRole::Viewer);
        (session, peer)
    }

    fn quic_owner(
        &mut self,
    ) -> (
        crate::engine::SessionLease,
        std::sync::mpsc::Receiver<ControlMessage>,
    ) {
        self.quic_owner_for(None)
    }

    fn quic_owner_for(
        &mut self,
        owner_id: Option<&str>,
    ) -> (
        crate::engine::SessionLease,
        std::sync::mpsc::Receiver<ControlMessage>,
    ) {
        use lumina_transport::quic::{QuicClient, QuicConfig, QuicServer};

        let (connection, control, received) = self.runtime.block_on(async {
            let server = QuicServer::new(QuicConfig {
                bind_addr: "127.0.0.1:0".parse().unwrap(),
                ..QuicConfig::default()
            })
            .unwrap();
            let address = server.local_addr().unwrap();
            let client =
                QuicClient::new(QuicConfig::client_for(address), server.identity()).unwrap();
            let (received_tx, received_rx) = std::sync::mpsc::channel();
            self.runtime.spawn(async move {
                let connection = server.accept().await.unwrap();
                let mut control = connection.accept_control_stream().await.unwrap();
                // Fixture keys: authenticated kinds never travel in plaintext.
                control.enable_crypto(&[0x22; 32], &[0x11; 32]);
                while let Ok(message) = control.recv_message().await {
                    if received_tx.send(message).is_err() {
                        break;
                    }
                }
            });
            let connection = client.connect(address).await.unwrap();
            let mut control = connection.open_control_stream().await.unwrap();
            control.enable_crypto(&[0x11; 32], &[0x22; 32]);
            let (control, _) = control.into_split().unwrap();
            (connection, control, received_rx)
        });
        let mut registry = crate::engine::ENGINE.lock();
        let session = owner_id
            .and_then(|id| registry.session_by_id(id))
            .unwrap_or_else(|| registry.create_session());
        self.sessions.push(session.clone());
        let transport = registry
            .install_transport(&session, NativeTransportKind::Quic)
            .unwrap();
        registry
            .with_session_mut(&session, |state| {
                state.runtime = Some(Arc::clone(&self.runtime));
                state.quic_connection = Some(connection);
                state.control_stream = Some(Arc::new(tokio::sync::Mutex::new(control)));
                state.control_transport = Some(transport);
            })
            .unwrap();
        (session, received)
    }

    fn assert_no_webrtc_control(&self, peer: &WebRtcConnection) {
        assert!(self.runtime.block_on(async {
            tokio::time::timeout(std::time::Duration::from_millis(100), peer.recv_control())
                .await
                .is_err()
        }));
    }
}

impl Drop for ControlPeers {
    fn drop(&mut self) {
        self.relay.abort();
        for session in &self.sessions {
            // A deliberately retired lease fails state_for, so remove
            // its test entry by identity even after invalidation.
            let mut registry = WEBRTC.lock();
            if registry
                .sessions
                .get(&session.generation())
                .is_some_and(|state| state.session.same_identity(session))
            {
                registry.sessions.remove(&session.generation());
            }
            drop(registry);
            crate::engine::ENGINE.lock().close_session(session);
        }
        if let Some(previous) = &self.previous_active {
            crate::engine::ENGINE.lock().activate_session(previous);
        }
    }
}

async fn serve_control_signal(
    mut socket: tokio::net::TcpStream,
    signals: Arc<Mutex<Vec<serde_json::Value>>>,
) -> std::io::Result<()> {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    let mut request = Vec::new();
    let header_end = loop {
        if let Some(end) = request.windows(4).position(|bytes| bytes == b"\r\n\r\n") {
            break end + 4;
        }
        if request.len() > 64 * 1024 || socket.read_buf(&mut request).await? == 0 {
            return Ok(());
        }
    };
    let header = String::from_utf8_lossy(&request[..header_end]);
    let mut parts = header.lines().next().unwrap().split_whitespace();
    let method = parts.next().unwrap().to_owned();
    let target = parts.next().unwrap().to_owned();
    let content_length: usize = header
        .lines()
        .filter_map(|line| line.split_once(':'))
        .find(|(name, _)| name.eq_ignore_ascii_case("content-length"))
        .map(|(_, value)| value.trim().parse().unwrap())
        .unwrap_or(0);
    if content_length > 64 * 1024 {
        return Ok(());
    }
    while request.len() < header_end + content_length {
        if socket.read_buf(&mut request).await? == 0 {
            return Ok(());
        }
    }
    let (status, body) = if method == "POST" {
        let envelope: serde_json::Value =
            serde_json::from_slice(&request[header_end..header_end + content_length])?;
        signals.lock().push(envelope);
        (200, serde_json::json!({}))
    } else {
        let query: HashMap<_, _> = target
            .split_once('?')
            .map(|(_, query)| query)
            .unwrap_or("")
            .split('&')
            .filter_map(|part| part.split_once('='))
            .collect();
        let room = query.get("sessionId").copied().unwrap_or("");
        let role = query.get("role").copied().unwrap_or("");
        let signals = signals.lock();
        if role == "ice" {
            let candidates: Vec<_> = signals
                .iter()
                .filter(|entry| entry["sessionId"] == room && entry["role"] == role)
                .cloned()
                .collect();
            (200, serde_json::json!({"candidates": candidates}))
        } else if let Some(envelope) = signals
            .iter()
            .find(|entry| entry["sessionId"] == room && entry["role"] == role)
        {
            (200, envelope.clone())
        } else {
            (404, serde_json::json!({}))
        }
    };
    let body = body.to_string();
    socket
        .write_all(
            format!(
                "HTTP/1.1 {status} Fixture\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                body.len(),
            )
            .as_bytes(),
        )
        .await
}

#[test]
fn default_webrtc_pair_negotiates_bidirectional_control_and_fragmented_host_video() {
    let _guard = crate::engine::lock_engine_tests();
    let mut peers = ControlPeers::new();
    let (session, _) = peers.webrtc_owner("native-channel-contract");
    assert!(is_connected_for(&session));
}

#[test]
fn native_webrtc_negotiates_and_transfers_large_clipboards_in_both_directions() {
    use lumina_core::control::ClipboardPayload;
    use lumina_transport::{handshake::WebRtcHandshakeIo, session_intent};

    let _guard = crate::engine::lock_engine_tests();
    let mut peers = ControlPeers::new();
    let (session, host) = peers.webrtc_owner("clipboard-parts-contract");
    let viewer = WEBRTC
        .lock()
        .state_for(&session)
        .unwrap()
        .connection
        .clone()
        .unwrap();
    peers.runtime.block_on(async {
        let mut viewer_io = WebRtcHandshakeIo {
            connection: &viewer,
        };
        let mut host_io = WebRtcHandshakeIo { connection: &host };
        let (_, video) = tokio::try_join!(
            session_intent::client(&mut viewer_io, true),
            session_intent::server(&mut host_io)
        )
        .unwrap();
        assert!(video && viewer.clipboard_parts_enabled() && host.clipboard_parts_enabled());

        let png = vec![0x32; 2 * 1024 * 1024];
        let image =
            ControlMessage::clipboard_payload(&ClipboardPayload::image("image/png", &png).unwrap())
                .encode();
        let text = ControlMessage::clipboard("a subsequent small copy").encode();
        for (sender, receiver) in [(&viewer, &host), (&host, &viewer)] {
            let (_, received) =
                tokio::try_join!(sender.send_control(&image), receiver.recv_control()).unwrap();
            assert_eq!(received, image);
            let (_, received) =
                tokio::try_join!(sender.send_control(&text), receiver.recv_control()).unwrap();
            assert_eq!(received, text);
        }
    });
}

#[test]
fn relay_viewer_refuses_a_credential_holder_that_is_not_the_pinned_host() {
    let _guard = crate::engine::lock_engine_tests();
    let room = "relay-impostor-call";
    let viewer =
        crate::session_api::NativeViewerSession::open(room.into(), None, "{}".into()).unwrap();
    let credential = "leaked-relay-pairing-fixture";
    viewer.set_credential(Some(credential.into())).unwrap();
    let peers = ControlPeers::new();
    let config = WebRtcConfig {
        signaling_url: peers.relay_url.clone(),
        session_id: room.into(),
        session_token: None,
        stun_url: Some("stun:127.0.0.1:9".into()),
    };
    // The viewer pinned one computer; the peer behind the relay knows the
    // credential but holds another computer's key.
    let (_, pin_path) = pinned_relay_host(room);
    let (impostor, _) = pinned_relay_host("relay-impostor-key");
    let peer = peers.runtime.spawn(async move {
        let peer = Arc::new(WebRtcConnection::connect_host(config).await.unwrap());
        let _ = lumina_transport::server_handshake_webrtc_bound(
            peer.as_ref(),
            &[("fixture".to_owned(), credential.as_bytes().to_vec())],
            Some(&impostor),
        )
        .await;
        peer
    });
    let result = viewer.webrtc_connect_viewer(
        peers.relay_url.clone(),
        room.into(),
        None,
        pin_path.clone(),
        Some("stun:127.0.0.1:9".into()),
    );
    assert!(
        result.is_err(),
        "a relay viewer must never accept a host other than the pinned one"
    );
    assert!(!viewer.webrtc_is_connected());
    let peer = peers.runtime.block_on(async {
        tokio::time::timeout(std::time::Duration::from_secs(5), peer)
            .await
            .unwrap()
            .unwrap()
    });
    peers.runtime.block_on(peer.close());

    // A pin file that cannot be read fails closed instead of running the
    // unbound handshake.
    assert!(matches!(
        viewer.webrtc_connect_viewer(
            peers.relay_url.clone(),
            room.into(),
            None,
            "missing-pin-file.der".into(),
            None,
        ),
        Err(LuminaFfiError::AuthFailed)
    ));
    let _ = std::fs::remove_file(pin_path);
}

#[test]
fn owned_connect_uses_its_credential_and_rejects_foreign_session_id() {
    let _guard = crate::engine::lock_engine_tests();
    let owned = crate::session_api::NativeViewerSession::open(
        "owned-connect-call".into(),
        None,
        "{}".into(),
    )
    .unwrap();
    let foreign = crate::session_api::NativeViewerSession::open(
        "foreign-facade-call".into(),
        None,
        "{}".into(),
    )
    .unwrap();
    let credential = "local-owned-connect-pairing-fixture";
    owned.set_credential(Some(credential.into())).unwrap();
    foreign
        .set_credential(Some("wrong-foreign-credential".into()))
        .unwrap();
    foreign.activate().unwrap();
    assert!(matches!(
        owned.webrtc_connect_viewer(
            "invalid-unused-endpoint".into(),
            "foreign-facade-call".into(),
            None,
            "unused-cert".into(),
            None
        ),
        Err(LuminaFfiError::InvalidInput(_))
    ));
    let mut peers = ControlPeers::new();
    let config = WebRtcConfig {
        signaling_url: peers.relay_url.clone(),
        session_id: "owned-connect-call".into(),
        session_token: None,
        stun_url: Some("stun:127.0.0.1:9".into()),
    };
    let (identity, pin_path) = pinned_relay_host("owned-connect-call");
    let peer = peers.runtime.spawn(async move {
        let peer = Arc::new(WebRtcConnection::connect_host(config).await.unwrap());
        lumina_transport::server_handshake_webrtc_bound(
            peer.as_ref(),
            &[("fixture".to_owned(), credential.as_bytes().to_vec())],
            Some(&identity),
        )
        .await
        .unwrap();
        let mut io = lumina_transport::WebRtcHandshakeIo {
            connection: peer.as_ref(),
        };
        lumina_transport::session_intent::server_with_cursor_codec_and_profile(
            &mut io,
            true,
            lumina_core::capabilities::VideoCodec::Vp8,
            false,
            lumina_core::control::StreamConfigPayload {
                max_width: 1920,
                max_height: 1080,
                bitrate_kbps: 4_000,
                max_fps: 30,
                color_space: "SRGB".into(),
            },
        )
        .await
        .unwrap();
        peer
    });
    owned
        .webrtc_connect_viewer(
            peers.relay_url.clone(),
            "owned-connect-call".into(),
            None,
            pin_path.clone(),
            Some("stun:127.0.0.1:9".into()),
        )
        .unwrap();
    let peer = peers.runtime.block_on(async {
        tokio::time::timeout(std::time::Duration::from_secs(2), peer)
            .await
            .unwrap()
            .unwrap()
    });
    peers.sessions.push(
        crate::engine::ENGINE
            .lock()
            .session_by_id("owned-connect-call")
            .unwrap(),
    );
    assert!(owned.webrtc_is_connected());
    assert!(!foreign.webrtc_is_connected());
    let command = ControlMessage::input("owned-authenticated-peer-command");
    owned
        .send_input("owned-authenticated-peer-command".into())
        .unwrap();
    let received = peers.runtime.block_on(async {
        tokio::time::timeout(std::time::Duration::from_secs(1), peer.recv_control())
            .await
            .unwrap()
            .unwrap()
    });
    assert_eq!(received, command.encode());
    owned.webrtc_disconnect().unwrap();
    assert!(!owned.webrtc_is_connected());
}

struct EmbeddedHostFixture {
    certificate: std::path::PathBuf,
    _encoder: lumina_encode::vpx::VpxEncoder,
}

impl EmbeddedHostFixture {
    fn start() -> Self {
        let certificate =
            std::env::temp_dir().join(format!("lumina-webrtc-owner-{}.der", std::process::id(),));
        crate::host::start_host(
            "127.0.0.1:0".into(),
            certificate.to_string_lossy().into_owned(),
            60,
        )
        .unwrap();
        let encoder = lumina_encode::vpx::VpxEncoder::new(lumina_encode::VideoEncoderConfig {
            codec: lumina_core::capabilities::VideoCodec::Vp8,
            encode_width: 1920,
            encode_height: 1080,
            target_bitrate_kbps: 4_000,
            max_fps: 30,
            ..Default::default()
        })
        .unwrap();
        crate::host::configure_host_video("VP8".into(), 1920, 1080, 4_000, 30).unwrap();
        Self {
            certificate,
            _encoder: encoder,
        }
    }

    fn invitation(&self, scopes: &[&str]) -> String {
        let invitation: serde_json::Value = serde_json::from_str(
            &crate::host::create_host_invitation(
                30,
                scopes.iter().map(|scope| (*scope).to_owned()).collect(),
            )
            .unwrap(),
        )
        .unwrap();
        invitation["credential"].as_str().unwrap().to_owned()
    }
}

impl Drop for EmbeddedHostFixture {
    fn drop(&mut self) {
        let _ = crate::host::stop_host();
        let _ = std::fs::remove_file(&self.certificate);
    }
}

struct EmbeddedInputProbe(std::sync::mpsc::Sender<String>);

impl crate::host::HostInputCallback for EmbeddedInputProbe {
    fn on_input_json(&self, json: String, _admission: Arc<crate::host::NativeHostInputAdmission>) {
        let _ = self.0.send(json);
    }
}

impl ControlPeers {
    fn authenticated_host_owner(
        &mut self,
        room: &str,
        credential: String,
    ) -> (
        Arc<crate::session_api::NativeViewerSession>,
        Arc<WebRtcConnection>,
        Decryptor,
    ) {
        let owner =
            crate::session_api::NativeViewerSession::open(room.into(), None, "{}".into()).unwrap();
        let config = WebRtcConfig {
            signaling_url: self.relay_url.clone(),
            session_id: room.into(),
            session_token: Some("routing-only-fixture-token".into()),
            stun_url: Some("stun:127.0.0.1:9".into()),
        };
        let viewer = self.runtime.spawn(async move {
            let peer = Arc::new(WebRtcConnection::connect_viewer(config).await.unwrap());
            let mut io = lumina_transport::WebRtcHandshakeIo {
                connection: peer.as_ref(),
            };
            let secret =
                lumina_transport::handshake::client_handshake_io(&mut io, credential.as_bytes())
                    .await
                    .unwrap();
            lumina_transport::session_intent::client_with_cursor_codec_and_profile(
                &mut io,
                lumina_core::control::StreamConfigPayload {
                    max_width: 1920,
                    max_height: 1080,
                    bitrate_kbps: 4_000,
                    max_fps: 30,
                    color_space: "SRGB".into(),
                },
            )
            .await
            .unwrap();
            (peer, Decryptor::new(&secret.key(LABEL_VIDEO_S2C)))
        });
        let authorization =
            crate::host::host_relay_authorization("routing-only-fixture-token".into()).unwrap();
        // This public owned call must resolve the actual running capture owner's grant.
        owner
            .webrtc_connect_host(
                self.relay_url.clone(),
                room.into(),
                Some(authorization),
                Some("stun:127.0.0.1:9".into()),
            )
            .unwrap();
        let (viewer, decryptor) = self.runtime.block_on(async {
            tokio::time::timeout(std::time::Duration::from_secs(3), viewer)
                .await
                .unwrap()
                .unwrap()
        });
        self.sessions
            .push(crate::engine::ENGINE.lock().session_by_id(room).unwrap());
        (owner, viewer, decryptor)
    }

    fn request_host_displays(&self, viewer: &WebRtcConnection) {
        self.runtime.block_on(async {
            viewer
                .send_control(&ControlMessage::list_displays().encode())
                .await
                .unwrap();
            let bytes = tokio::time::timeout(
                std::time::Duration::from_secs(2),
                viewer.recv_control(),
            )
            .await
            .expect("An authorized display request must receive a reply, even before capture publishes displays")
            .unwrap();
            let reply = ControlMessage::decode(&bytes).unwrap();
            assert_eq!(reply.kind, MSG_DISPLAY_LIST);
            assert!(reply.parse_display_list().unwrap().is_empty());
        });
    }
}

#[cfg(feature = "software-decode")]
#[test]
fn public_webrtc_viewer_receives_the_embedded_hosts_actual_codec() {
    let _serial = crate::engine::lock_engine_tests();
    let mut host = EmbeddedHostFixture::start();
    let credential = host.invitation(&["view"]);
    let peers = ControlPeers::new();
    let room = "public-actual-encoder-codec";
    let viewer =
        crate::session_api::NativeViewerSession::open(room.into(), None, "{}".into()).unwrap();
    viewer.set_credential(Some(credential)).unwrap();
    let owner =
        crate::session_api::NativeViewerSession::open(room.into(), None, "{}".into()).unwrap();
    let relay = peers.relay_url.clone();
    let viewer_copy = viewer.clone();
    // The paired viewer pins the certificate the invitation carries.
    let pin_path = host.certificate.to_string_lossy().into_owned();
    let connect = std::thread::spawn(move || {
        viewer_copy.webrtc_connect_viewer(
            relay,
            room.into(),
            Some("routing-only-fixture-token".into()),
            pin_path,
            Some("stun:127.0.0.1:9".into()),
        )
    });
    owner
        .webrtc_connect_host(
            peers.relay_url.clone(),
            room.into(),
            Some(
                crate::host::host_relay_authorization("routing-only-fixture-token".into()).unwrap(),
            ),
            Some("stun:127.0.0.1:9".into()),
        )
        .unwrap();
    connect.join().unwrap().unwrap();
    assert!(viewer.webrtc_is_connected());
    assert_eq!(
        viewer.negotiated_video_codec().as_deref(),
        Some("VP8"),
        "authenticated SCTP alone cannot replace the actual encoder's codec report"
    );
    struct Picture(std::sync::mpsc::Sender<crate::LuminaVideoFrame>);
    impl FrameCallback for Picture {
        fn on_frame(&self, frame: crate::LuminaVideoFrame) {
            let _ = self.0.send(frame);
        }
    }
    struct Metrics;
    impl MetricsCallback for Metrics {
        fn on_metrics(&self, _: crate::LuminaStreamMetrics) {}
    }
    let (pictures, received) = std::sync::mpsc::channel();
    viewer
        .webrtc_start_frame_pump(Box::new(Picture(pictures)), Box::new(Metrics))
        .unwrap();
    let source = lumina_capture::CapturedFrame::from_cpu_pixels(
        1920,
        1080,
        1920 * 4,
        1_234_567,
        [120, 120, 120, 255].repeat(1920 * 1080),
        lumina_capture::PixelFormat::Rgba,
    );
    for packet in host
        ._encoder
        .encode(
            &source,
            true,
            &lumina_encode::MotionMetrics {
                change_percentage: 0.0,
                luma_change_percentage: 0.0,
                motion_score: 0.0,
            },
        )
        .unwrap()
    {
        crate::host::host_send_video_packet(LuminaEncodedPacket {
            width: packet.width,
            height: packet.height,
            timestamp_us: source.timestamp_us,
            keyframe: packet.is_keyframe,
            payload: packet.data,
        })
        .unwrap();
    }
    let picture = received
        .recv_timeout(std::time::Duration::from_secs(3))
        .unwrap();
    assert_eq!(
        (picture.width, picture.height, picture.timestamp_us),
        (1920, 1080, 1_234_567)
    );
    assert_eq!(picture.data.len(), 1920 * 1080 * 4);
    owner.webrtc_disconnect().unwrap();
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(10);
    while viewer.webrtc_is_connected() {
        assert!(
            std::time::Instant::now() < deadline,
            "remote transport retirement must clear public connected state without a control pump"
        );
        std::thread::sleep(std::time::Duration::from_millis(5));
    }
}

#[test]
fn embedded_owner_grant_authenticates_real_webrtc_controls_media_and_revocation() {
    let _serial = crate::engine::lock_engine_tests();
    let host = EmbeddedHostFixture::start();
    let (inputs, received) = std::sync::mpsc::channel();
    crate::host::set_host_input_callback(Box::new(EmbeddedInputProbe(inputs)));
    let mut peers = ControlPeers::new();
    let (foreign, foreign_peer) = peers.webrtc_owner("foreign-viewer-facade");
    let credential = host.invitation(&["view"]);
    let (owner, viewer, mut decryptor) =
        peers.authenticated_host_owner("view-only-native-owner", credential);
    assert!(owner.webrtc_is_connected());
    assert!(crate::engine::ENGINE.lock().activate_session(&foreign));
    peers.request_host_displays(&viewer);

    let expected = lumina_core::protocol::VideoPacket {
        timestamp_us: 123_456,
        width: 1920,
        height: 1080,
        keyframe: true,
        encrypted: false,
        payload: vec![7; 96 * 1024],
    };
    webrtc_host_send_video_packet(expected.clone()).unwrap();
    let mut video = viewer.take_video_receiver().unwrap();
    let packet = peers.runtime.block_on(async {
        tokio::time::timeout(std::time::Duration::from_secs(3), async {
            let mut reassembler = FrameReassembler::default();
            loop {
                if let ReassemblyOutcome::Complete(frame) =
                    reassembler.push(video.recv().await.unwrap())
                {
                    break lumina_core::protocol::VideoPacket::decode(&frame).unwrap();
                }
            }
        })
        .await
        .unwrap()
    });
    assert!(packet.encrypted);
    assert_eq!(packet.timestamp_us, expected.timestamp_us);
    assert_eq!(
        (packet.width, packet.height),
        (expected.width, expected.height)
    );
    let mut forged = packet.clone();
    forged.width += 1;
    assert!(lumina_crypto::decrypt_video_packet(&mut decryptor, &forged).is_err());
    assert_eq!(
        lumina_crypto::decrypt_video_packet(&mut decryptor, &packet).unwrap(),
        expected.payload,
    );
    assert!(lumina_crypto::decrypt_video_packet(&mut decryptor, &packet).is_err());
    let audio = ControlMessage::audio_frame(&lumina_core::control::AudioFramePayload {
        timestamp_us: 654_321,
        sample_rate: 48_000,
        channels: 2,
        samples: vec![0, 1, 0, 2],
    });
    webrtc_host_send_control(&audio).unwrap();
    assert_eq!(
        peers.runtime.block_on(async {
            tokio::time::timeout(std::time::Duration::from_secs(2), viewer.recv_control())
                .await
                .unwrap()
                .unwrap()
        }),
        audio.encode(),
    );
    peers.assert_no_webrtc_control(&foreign_peer);
    peers.runtime.block_on(async {
        viewer
            .send_control(
                &ControlMessage::input(r#"{"type":"key","key":"A","marker":"view-only-denied"}"#)
                    .encode(),
            )
            .await
            .unwrap();
    });
    peers.request_host_displays(&viewer);
    assert!(
        received
            .recv_timeout(std::time::Duration::from_millis(100))
            .is_err()
    );

    let credential = host.invitation(&["view", "input", "clipboard"]);
    assert!(peers.runtime.block_on(async {
        tokio::time::timeout(std::time::Duration::from_secs(2), viewer.recv_control())
            .await
            .unwrap()
            .is_err()
    }));
    let (owner_with_input, controlling, _) =
        peers.authenticated_host_owner("controlled-native-owner", credential);
    peers.runtime.block_on(async {
        controlling
            .send_control(
                &ControlMessage::input(r#"{"type":"key","key":"A","marker":"granted-real-input"}"#)
                    .encode(),
            )
            .await
            .unwrap();
    });
    assert!(
        received
            .recv_timeout(std::time::Duration::from_secs(2))
            .unwrap()
            .contains("granted-real-input")
    );
    // Input JSON cannot smuggle a separately scoped clipboard mutation.
    peers.runtime.block_on(async {
        controlling
            .send_control(
                &ControlMessage::input(r#"{"type":"clipboard","text":"input-lane-denied"}"#)
                    .encode(),
            )
            .await
            .unwrap();
    });
    peers.request_host_displays(&controlling);
    assert!(
        received
            .recv_timeout(std::time::Duration::from_millis(100))
            .is_err()
    );
    peers.runtime.block_on(async {
        controlling
            .send_control(&ControlMessage::clipboard("typed-granted-clipboard").encode())
            .await
            .unwrap();
    });
    assert!(
        received
            .recv_timeout(std::time::Duration::from_secs(2))
            .unwrap()
            .contains("typed-granted-clipboard")
    );
    crate::host::revoke_host_invitation().unwrap();
    assert!(!webrtc_host_is_connected());
    assert!(webrtc_host_send_control(&audio).is_err());
    assert!(webrtc_host_send_video_packet(expected).is_err());
    assert!(peers.runtime.block_on(async {
        tokio::time::timeout(
            std::time::Duration::from_secs(2),
            controlling.recv_control(),
        )
        .await
        .unwrap()
        .is_err()
    }));
    assert!(!owner_with_input.webrtc_is_connected());
    assert!(is_connected_for(&foreign));
    let command = ControlMessage::input("unrelated-viewer-remains-connected");
    send_control_for(&foreign, command.clone()).unwrap();
    assert_eq!(
        peers.runtime.block_on(async {
            tokio::time::timeout(
                std::time::Duration::from_secs(2),
                foreign_peer.recv_control(),
            )
            .await
            .unwrap()
            .unwrap()
        }),
        command.encode(),
    );
}

#[test]
fn retiring_webrtc_viewer_does_not_disconnect_replacement() {
    let _guard = crate::engine::lock_engine_tests();
    let retiring_handle = crate::session_api::NativeViewerSession::open(
        "retiring-viewer-call".into(),
        None,
        "{}".into(),
    )
    .unwrap();
    let replacement_handle = crate::session_api::NativeViewerSession::open(
        "replacement-viewer-call".into(),
        None,
        "{}".into(),
    )
    .unwrap();
    let mut peers = ControlPeers::new();
    let (retiring, _) = peers.webrtc_owner("retiring-viewer-call");
    let (replacement, replacement_peer) = peers.webrtc_owner("replacement-viewer-call");
    assert!(crate::engine::ENGINE.lock().activate_session(&replacement));

    // Platform viewer teardown now captures this exact native handle.
    // It cannot consult the active facade while retiring its transport.
    retiring_handle.webrtc_disconnect().unwrap();

    assert!(
        !is_connected_for(&retiring),
        "retiring owner remained connected"
    );
    assert!(replacement_handle.webrtc_is_connected());
    assert!(
        is_connected_for(&replacement),
        "retiring call closed the replacement"
    );
    let command = ControlMessage::input("replacement-still-alive");
    send_control_for(&replacement, command.clone()).unwrap();
    let received = peers.runtime.block_on(async {
        tokio::time::timeout(
            std::time::Duration::from_secs(1),
            replacement_peer.recv_control(),
        )
        .await
        .unwrap()
        .unwrap()
    });
    assert_eq!(received, command.encode());
}

#[test]
fn stopping_idle_encoded_pump_releases_its_callback_without_a_network_frame() {
    struct Packets(std::sync::mpsc::Sender<()>);
    impl EncodedPacketCallback for Packets {
        fn on_packet(&self, _: LuminaEncodedPacket) {}
    }
    impl Drop for Packets {
        fn drop(&mut self) {
            let _ = self.0.send(());
        }
    }
    struct Metrics;
    impl MetricsCallback for Metrics {
        fn on_metrics(&self, _: crate::types::LuminaStreamMetrics) {}
    }
    let _guard = crate::engine::lock_engine_tests();
    let handle =
        crate::session_api::NativeViewerSession::open("idle-pump-owner".into(), None, "{}".into())
            .unwrap();
    let mut peers = ControlPeers::new();
    let (_owner, _) = peers.webrtc_owner_with_video_probe("idle-pump-owner", false);
    let (dropped, observed) = std::sync::mpsc::channel();
    handle
        .webrtc_start_encoded_frame_pump(Box::new(Packets(dropped)), Box::new(Metrics))
        .unwrap();
    handle.webrtc_stop_pumps();
    observed
        .recv_timeout(std::time::Duration::from_secs(2))
        .expect(
            "idle stopped pump must release callback and peer without requiring another packet",
        );
}

#[test]
fn owned_control_dispatch_ignores_another_transports_active_facade() {
    let _guard = crate::engine::lock_engine_tests();
    let mut peers = ControlPeers::new();
    let (quic, quic_peer) = peers.quic_owner();
    let (webrtc, webrtc_peer) = peers.webrtc_owner("cross-transport");
    assert!(crate::engine::ENGINE.lock().activate_session(&webrtc));
    assert!(is_connected(), "the unrelated facade must really be WebRTC");

    let quic_command = ControlMessage::input("owned-quic-command");
    crate::engine::dispatch_control_message_for(&quic, quic_command.clone())
        .expect("an unrelated WebRTC facade must not disable an owned QUIC send");
    assert_eq!(
        quic_peer
            .recv_timeout(std::time::Duration::from_secs(1))
            .unwrap()
            .encode(),
        quic_command.encode(),
    );
    peers.assert_no_webrtc_control(&webrtc_peer);

    assert!(crate::engine::ENGINE.lock().activate_session(&quic));
    assert!(!is_connected(), "the legacy facade must now refer to QUIC");
    let webrtc_command = ControlMessage::input("owned-webrtc-command");
    crate::engine::dispatch_control_message_for(&webrtc, webrtc_command.clone())
        .expect("an owned WebRTC send must not consult the active QUIC facade");
    let received = peers.runtime.block_on(async {
        tokio::time::timeout(
            std::time::Duration::from_secs(1),
            webrtc_peer.recv_control(),
        )
        .await
        .unwrap()
        .unwrap()
    });
    assert_eq!(received, webrtc_command.encode());
    assert!(
        quic_peer
            .recv_timeout(std::time::Duration::from_millis(100))
            .is_err()
    );
}

#[test]
fn owned_video_recovery_does_not_block_behind_a_held_control_writer() {
    let _guard = crate::engine::lock_engine_tests();
    let handle = crate::session_api::NativeViewerSession::open(
        "held-recovery-owner".into(),
        None,
        "{}".into(),
    )
    .unwrap();
    let mut peers = ControlPeers::new();
    let (session, received) = peers.quic_owner_for(Some("held-recovery-owner"));
    let control = crate::engine::ENGINE
        .lock()
        .with_session(&session, |state| state.control_stream.clone())
        .flatten()
        .unwrap();
    let held = peers.runtime.block_on(control.lock());
    let (done, observed) = std::sync::mpsc::channel();
    let requester_handle = Arc::clone(&handle);
    let requester = std::thread::spawn(move || {
        let result = requester_handle.request_video_recovery();
        done.send(result).unwrap();
    });
    let admitted = observed.recv_timeout(std::time::Duration::from_millis(150));
    drop(held);
    requester.join().unwrap();
    assert!(
        admitted.is_ok(),
        "recovery admission blocked the decoder behind a busy writer"
    );
    admitted.unwrap().unwrap();
    for _ in 0..256 {
        handle.request_video_recovery().unwrap();
    }
    assert_eq!(
        received
            .recv_timeout(std::time::Duration::from_secs(1))
            .unwrap()
            .kind,
        lumina_core::control::MSG_REQUEST_KEYFRAME
    );
    assert!(
        received
            .recv_timeout(std::time::Duration::from_millis(100))
            .is_err(),
        "recovery storm queued a second request"
    );
}

#[test]
fn owned_video_recovery_targets_real_peers_and_rejects_retired_handles() {
    let _guard = crate::engine::lock_engine_tests();
    let quic = crate::NativeViewerSession::open("recovery-quic".into(), None, "{}".into()).unwrap();
    let webrtc =
        crate::NativeViewerSession::open("recovery-webrtc".into(), None, "{}".into()).unwrap();
    let mut peers = ControlPeers::new();
    let (quic_session, received) = peers.quic_owner_for(Some("recovery-quic"));
    let (webrtc_session, peer) = peers.webrtc_owner("recovery-webrtc");
    assert!(crate::ENGINE.lock().activate_session(&webrtc_session));
    quic.request_video_recovery().unwrap();
    assert_eq!(
        received
            .recv_timeout(std::time::Duration::from_secs(1))
            .unwrap()
            .kind,
        lumina_core::control::MSG_REQUEST_KEYFRAME
    );
    peers.assert_no_webrtc_control(&peer);
    assert!(crate::ENGINE.lock().activate_session(&quic_session));
    webrtc.request_video_recovery().unwrap();
    assert_eq!(
        peers.runtime.block_on(async {
            tokio::time::timeout(std::time::Duration::from_secs(1), peer.recv_control())
                .await
                .unwrap()
                .unwrap()
        }),
        ControlMessage {
            kind: lumina_core::control::MSG_REQUEST_KEYFRAME,
            payload: Vec::new()
        }
        .encode()
    );
    for _ in 0..256 {
        webrtc.request_video_recovery().unwrap();
    }
    peers.assert_no_webrtc_control(&peer);
    std::thread::sleep(crate::video_recovery::RECOVERY_INTERVAL);
    webrtc.request_video_recovery().unwrap();
    assert_eq!(
        peers.runtime.block_on(async {
            tokio::time::timeout(std::time::Duration::from_secs(1), peer.recv_control())
                .await
                .unwrap()
                .unwrap()
        }),
        ControlMessage {
            kind: lumina_core::control::MSG_REQUEST_KEYFRAME,
            payload: Vec::new()
        }
        .encode()
    );
    assert!(
        received
            .recv_timeout(std::time::Duration::from_millis(100))
            .is_err()
    );

    quic.disconnect().unwrap();
    assert!(matches!(
        quic.request_video_recovery(),
        Err(LuminaFfiError::NotInitialized)
    ));
    let replacement =
        crate::NativeViewerSession::open("recovery-quic".into(), None, "{}".into()).unwrap();
    let (_, replacement_received) = peers.quic_owner_for(Some("recovery-quic"));
    assert!(matches!(
        quic.request_video_recovery(),
        Err(LuminaFfiError::NotInitialized)
    ));
    assert!(
        replacement_received
            .recv_timeout(std::time::Duration::from_millis(100))
            .is_err()
    );
    replacement.request_video_recovery().unwrap();
    assert_eq!(
        replacement_received
            .recv_timeout(std::time::Duration::from_secs(1))
            .unwrap()
            .kind,
        lumina_core::control::MSG_REQUEST_KEYFRAME
    );

    // A relay host owner cannot ask its viewer to recover a host picture.
    WEBRTC.lock().state_for_mut(&webrtc_session).unwrap().role = Some(WebRtcRole::Host);
    assert!(matches!(
        webrtc.request_video_recovery(),
        Err(LuminaFfiError::NotInitialized)
    ));
    peers.assert_no_webrtc_control(&peer);

    WEBRTC.lock().state_for_mut(&webrtc_session).unwrap().role = Some(WebRtcRole::Viewer);
    let (_, older_quic) = peers.quic_owner_for(Some("recovery-webrtc"));
    crate::ENGINE
        .lock()
        .install_transport(&webrtc_session, NativeTransportKind::WebRtc)
        .unwrap();
    assert!(
        matches!(
            webrtc.request_video_recovery(),
            Err(LuminaFfiError::NotInitialized)
        ),
        "an unpublished replacement WebRTC transport must not use an older QUIC writer"
    );
    assert!(
        older_quic
            .recv_timeout(std::time::Duration::from_millis(100))
            .is_err()
    );
    peers.assert_no_webrtc_control(&peer);
}

#[test]
fn owned_video_recovery_cancels_replaced_writer_and_rejects_unpublished_resources() {
    let _guard = crate::engine::lock_engine_tests();
    let handle =
        crate::NativeViewerSession::open("recovery-replaced".into(), None, "{}".into()).unwrap();
    let mut peers = ControlPeers::new();
    let (session, old_received) = peers.quic_owner_for(Some("recovery-replaced"));
    let control = crate::ENGINE
        .lock()
        .with_session(&session, |state| state.control_stream.clone())
        .flatten()
        .unwrap();
    let held = peers.runtime.block_on(control.lock());
    handle.request_video_recovery().unwrap();
    crate::ENGINE
        .lock()
        .install_transport(&session, NativeTransportKind::Quic)
        .unwrap();
    assert!(
        matches!(
            handle.request_video_recovery(),
            Err(LuminaFfiError::NotInitialized)
        ),
        "replacement lease must not authorize its predecessor's writer"
    );
    drop(held);
    assert!(
        old_received
            .recv_timeout(std::time::Duration::from_millis(100))
            .is_err()
    );
    let (_, replacement_received) = peers.quic_owner_for(Some("recovery-replaced"));
    std::thread::sleep(crate::video_recovery::RECOVERY_INTERVAL);
    handle.request_video_recovery().unwrap();
    assert_eq!(
        replacement_received
            .recv_timeout(std::time::Duration::from_secs(1))
            .unwrap()
            .kind,
        lumina_core::control::MSG_REQUEST_KEYFRAME
    );
    assert!(
        old_received
            .recv_timeout(std::time::Duration::from_millis(100))
            .is_err()
    );
}

#[test]
fn owned_video_recovery_deadline_releases_admission_without_queued_requests() {
    let _guard = crate::engine::lock_engine_tests();
    let handle =
        crate::NativeViewerSession::open("recovery-deadline".into(), None, "{}".into()).unwrap();
    let mut peers = ControlPeers::new();
    let (session, received) = peers.quic_owner_for(Some("recovery-deadline"));
    let control = crate::ENGINE
        .lock()
        .with_session(&session, |state| state.control_stream.clone())
        .flatten()
        .unwrap();
    let held = peers.runtime.block_on(control.lock());
    for _ in 0..512 {
        handle.request_video_recovery().unwrap();
    }
    std::thread::sleep(std::time::Duration::from_millis(300));
    drop(held);
    assert!(
        received
            .recv_timeout(std::time::Duration::from_millis(100))
            .is_err(),
        "expired recovery must not send after the writer becomes available"
    );
    handle.request_video_recovery().unwrap();
    assert_eq!(
        received
            .recv_timeout(std::time::Duration::from_secs(1))
            .unwrap()
            .kind,
        lumina_core::control::MSG_REQUEST_KEYFRAME
    );
}

#[test]
fn owned_control_dispatch_rejects_retired_webrtc_instead_of_using_replacement() {
    let _guard = crate::engine::lock_engine_tests();
    let mut peers = ControlPeers::new();
    let (retired, _) = peers.webrtc_owner("retired-owner");
    assert!(crate::engine::ENGINE.lock().activate_session(&retired));
    disconnect_for_session(&retired);
    assert!(crate::engine::ENGINE.lock().close_session(&retired));
    let (replacement, replacement_peer) = peers.webrtc_owner("replacement-owner");
    assert!(crate::engine::ENGINE.lock().activate_session(&replacement));
    assert!(is_connected());
    assert!(!is_connected_for(&retired));
    let foreign = crate::engine::SessionLease::new(replacement.generation());
    assert!(!is_connected_for(&foreign));
    assert!(matches!(
        crate::engine::dispatch_control_message_for(
            &foreign,
            ControlMessage::input("foreign-generation"),
        ),
        Err(LuminaFfiError::NotInitialized)
    ));

    assert!(matches!(
        crate::engine::dispatch_control_message_for(
            &retired,
            ControlMessage::input("stale-dispatch"),
        ),
        Err(LuminaFfiError::NotInitialized)
    ));
    assert!(matches!(
        send_control_for(&retired, ControlMessage::input("stale-direct-send")),
        Err(LuminaFfiError::NotInitialized)
    ));
    peers.assert_no_webrtc_control(&replacement_peer);

    let current = ControlMessage::input("replacement-owned-command");
    crate::engine::dispatch_control_message_for(&replacement, current.clone()).unwrap();
    assert_eq!(
        peers.runtime.block_on(async {
            tokio::time::timeout(
                std::time::Duration::from_secs(1),
                replacement_peer.recv_control(),
            )
            .await
            .unwrap()
            .unwrap()
        }),
        current.encode(),
    );

    // Keep the session live but replace its transport generation before
    // WEBRTC can publish replacement resources. Captured old resources
    // must fail validation rather than sending after retirement.
    crate::engine::ENGINE
        .lock()
        .install_transport(&replacement, NativeTransportKind::WebRtc)
        .unwrap();
    assert!(!is_connected_for(&replacement));
    assert!(matches!(
        send_control_for(&replacement, ControlMessage::input("retired-transport")),
        Err(LuminaFfiError::NotInitialized)
    ));
    assert!(matches!(
        crate::engine::dispatch_control_message_for(
            &replacement,
            ControlMessage::input("retired-transport-dispatch"),
        ),
        Err(LuminaFfiError::NotInitialized)
    ));
    peers.assert_no_webrtc_control(&replacement_peer);
}

#[test]
fn relay_supplied_auth_envelopes_cannot_create_local_host_authority() {
    for token in [
        None,
        Some("relay-known-routing-token".to_string()),
        Some(r#"{"luminaHostAuth":1,"sessionToken":"signal-token","credential":"relay-known-secret"}"#.to_string()),
    ] {
        assert!(host_session_authorization(token).is_err(),
            "routing tokens and relay-provided credentials cannot create an owner grant");
    }
}

#[test]
fn malformed_or_relay_created_host_grants_fail_closed() {
    for encoded in [
        r#"{"luminaHostAuth":2,"sessionToken":"routing","grantId":"not-owner-created"}"#,
        r#"{"luminaHostAuth":2,"sessionToken":"routing","grantId":"missing","credential":"relay-provided"}"#,
        r#"{"luminaHostAuth":1,"sessionToken":"routing","credential":"relay-provided"}"#,
        "{",
    ] {
        assert!(host_session_authorization(Some(encoded.into())).is_err());
    }
}

#[test]
fn owner_host_scope_policy_does_not_authorize_reverse_control_or_unknown_actions() {
    use lumina_core::control::*;
    let route = lumina_core::host_authorization::EmbeddedControlRoute::WebRtc;
    assert_eq!(
        lumina_core::host_authorization::embedded_control_scope(MSG_INPUT, route),
        Some("input")
    );
    assert_eq!(
        lumina_core::host_authorization::embedded_control_scope(MSG_CLIPBOARD, route),
        Some("clipboard")
    );
    assert_eq!(
        lumina_core::host_authorization::embedded_control_scope(MSG_FILE_DOWNLOAD_REQUEST, route),
        Some("file_transfer")
    );
    assert_eq!(
        lumina_core::host_authorization::embedded_control_scope(MSG_LIST_DISPLAYS, route),
        Some("view")
    );
    assert_eq!(
        lumina_core::host_authorization::embedded_control_scope(MSG_SWITCH_SIDES, route),
        None
    );
    assert_eq!(
        lumina_core::host_authorization::embedded_control_scope(MSG_CHAT, route),
        None
    );
}

#[cfg(feature = "software-decode")]
struct NativeVideoPeer {
    viewer: Arc<crate::session_api::NativeViewerSession>,
    host: Arc<WebRtcConnection>,
    runtime: Arc<Runtime>,
    encryptor: Encryptor,
    pictures: std::sync::mpsc::Receiver<u64>,
    retired: std::sync::mpsc::Receiver<()>,
    _stun_guard: std::net::UdpSocket,
}

#[cfg(feature = "software-decode")]
impl ControlPeers {
    fn native_video_peer(&mut self, room: &str) -> NativeVideoPeer {
        self.native_video_peer_with_pump(room, false)
    }

    fn native_encoded_video_peer(&mut self, room: &str) -> NativeVideoPeer {
        self.native_video_peer_with_pump(room, true)
    }

    fn native_video_peer_with_pump(&mut self, room: &str, encoded: bool) -> NativeVideoPeer {
        // Reserve a silent loopback destination for this fixture only.
        let stun_guard = std::net::UdpSocket::bind("127.0.0.1:0")
            .expect("fixture must own its loopback STUN destination");
        let stun_url = format!("stun:{}", stun_guard.local_addr().unwrap());
        let viewer =
            crate::session_api::NativeViewerSession::open(room.into(), None, "{}".into()).unwrap();
        let credential = format!("owned-native-video-fixture-{room}");
        viewer.set_credential(Some(credential.clone())).unwrap();
        let config = WebRtcConfig {
            signaling_url: self.relay_url.clone(),
            session_id: room.into(),
            session_token: None,
            stun_url: Some(stun_url.clone()),
        };
        let (identity, pin_path) = pinned_relay_host(room);
        let host = self.runtime.spawn(async move {
            tokio::time::timeout(std::time::Duration::from_secs(10), async {
                let host = Arc::new(WebRtcConnection::connect_host(config).await.unwrap());
                let secret = lumina_transport::server_handshake_webrtc_bound(
                    host.as_ref(),
                    &[("fixture".to_owned(), credential.as_bytes().to_vec())],
                    Some(&identity),
                )
                .await
                .unwrap()
                .secret;
                let mut io = lumina_transport::WebRtcHandshakeIo {
                    connection: host.as_ref(),
                };
                //320×240 is the production protocol's smallest valid profile.
                lumina_transport::session_intent::server_with_cursor_codec_and_profile(
                    &mut io,
                    true,
                    lumina_core::capabilities::VideoCodec::Vp8,
                    false,
                    lumina_core::control::StreamConfigPayload {
                        max_width: 320,
                        max_height: 240,
                        bitrate_kbps: 4_000,
                        max_fps: 30,
                        color_space: "SRGB".into(),
                    },
                )
                .await
                .unwrap();
                (host, Encryptor::new(&secret.key(LABEL_VIDEO_S2C)))
            })
            .await
            .expect("real authenticated fixture must negotiate before video assertions")
        });
        viewer
            .webrtc_connect_viewer(
                self.relay_url.clone(),
                room.into(),
                None,
                pin_path,
                Some(stun_url),
            )
            .unwrap();
        let (host, encryptor) = self.runtime.block_on(async {
            tokio::time::timeout(std::time::Duration::from_secs(2), host)
                .await
                .unwrap()
                .unwrap()
        });
        assert_eq!(viewer.negotiated_video_codec().as_deref(), Some("VP8"));
        assert!(host.control_crypto_enabled());

        struct Picture {
            sender: std::sync::mpsc::SyncSender<u64>,
            retired: std::sync::mpsc::SyncSender<()>,
        }
        impl FrameCallback for Picture {
            fn on_frame(&self, frame: crate::LuminaVideoFrame) {
                assert_eq!((frame.width, frame.height, frame.stride), (320, 240, 1280));
                assert_eq!(frame.data.len(), 320 * 240 * 4);
                self.sender
                    .try_send(frame.timestamp_us)
                    .expect("bounded18-AU fixture callback storage must not overflow");
            }
        }
        impl EncodedPacketCallback for Picture {
            fn on_packet(&self, packet: LuminaEncodedPacket) {
                assert_eq!((packet.width, packet.height), (320, 240));
                assert!(!packet.payload.is_empty());
                // The actual decrypted libvpx VP8 frame tag must agree with
                // the authenticated packet header; this is callback admission,
                // not an assertion that a hardware decoder presented output.
                assert_eq!(packet.keyframe, packet.payload[0] & 1 == 0);
                self.sender
                    .try_send(packet.timestamp_us)
                    .expect("bounded18-AU encoded callback storage must not overflow");
            }
        }
        impl Drop for Picture {
            fn drop(&mut self) {
                let _ = self.retired.try_send(());
            }
        }
        struct Metrics;
        impl MetricsCallback for Metrics {
            fn on_metrics(&self, _: crate::LuminaStreamMetrics) {}
        }
        let (sender, pictures) = std::sync::mpsc::sync_channel(32);
        let (retired_sender, retired) = std::sync::mpsc::sync_channel(1);
        let picture = Box::new(Picture {
            sender,
            retired: retired_sender,
        });
        if encoded {
            viewer
                .webrtc_start_encoded_frame_pump(picture, Box::new(Metrics))
                .unwrap();
        } else {
            viewer
                .webrtc_start_frame_pump(picture, Box::new(Metrics))
                .unwrap();
        }
        NativeVideoPeer {
            viewer,
            host,
            runtime: Arc::clone(&self.runtime),
            encryptor,
            pictures,
            retired,
            _stun_guard: stun_guard,
        }
    }
}

#[cfg(feature = "software-decode")]
impl NativeVideoPeer {
    fn seal(&mut self, mut packet: lumina_core::protocol::VideoPacket) -> Vec<u8> {
        lumina_crypto::encrypt_video_packet(&mut self.encryptor, &mut packet, &[]).unwrap();
        packet.encode()
    }

    fn send_wire(&self, wire: &[u8]) {
        self.runtime.block_on(async {
            tokio::time::timeout(
                std::time::Duration::from_secs(2),
                self.host.send_video(wire),
            )
            .await
            .expect("real SCTP video sender must make fixture progress")
            .unwrap();
        });
    }

    fn send(&mut self, packet: lumina_core::protocol::VideoPacket) {
        let wire = self.seal(packet);
        self.send_wire(&wire);
    }

    fn pictures_through(&self, barrier: u64) -> Vec<u64> {
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(3);
        let mut observed = Vec::with_capacity(18);
        loop {
            let pts = self
                .pictures
                .recv_timeout(deadline.saturating_duration_since(std::time::Instant::now()))
                .unwrap_or_else(|error| {
                    panic!("missing actual callback PTS{barrier} barrier: {error}; observed={observed:?}")
                });
            observed.push(pts);
            assert!(
                observed.len() <= 18,
                "fixture published more pictures than sent AUs"
            );
            if pts == barrier {
                return observed;
            }
        }
    }

    fn controls_through_recovery_request(&self) -> Vec<u8> {
        self.runtime.block_on(async {
            let deadline = tokio::time::Instant::now() + std::time::Duration::from_secs(3);
            let mut kinds = Vec::with_capacity(4);
            loop {
                let wire = tokio::time::timeout_at(deadline, self.host.recv_control())
                    .await
                    .expect("owned peer must receive recovery before the fresh keyframe")
                    .unwrap();
                let message = ControlMessage::decode(&wire).unwrap();
                kinds.push(message.kind);
                assert!(
                    kinds.len() <= 32,
                    "fixture control stream exceeded its bounded record budget"
                );
                if message.kind == lumina_core::control::MSG_REQUEST_KEYFRAME {
                    return kinds;
                }
            }
        })
    }

    fn controls_through(&self, marker: &str) -> Vec<u8> {
        let expected = ControlMessage::input(marker);
        self.viewer.send_input(marker.into()).unwrap();
        self.runtime.block_on(async {
            let deadline = tokio::time::Instant::now() + std::time::Duration::from_secs(3);
            let mut kinds = Vec::with_capacity(4);
            loop {
                let wire = tokio::time::timeout_at(deadline, self.host.recv_control())
                    .await
                    .expect("owned control channel must reach the positive input barrier")
                    .unwrap();
                let message = ControlMessage::decode(&wire).unwrap();
                kinds.push(message.kind);
                assert!(
                    kinds.len() <= 32,
                    "fixture control stream exceeded its bounded record budget"
                );
                if message == expected {
                    return kinds;
                }
            }
        })
    }

    fn remaining_controls(&self) -> Vec<u8> {
        self.runtime.block_on(async {
            // A recovery admitted before the decoded barrier has the unchanged
            //400ms deadline; allow it to send or retire before counting messages.
            let deadline = tokio::time::Instant::now() + std::time::Duration::from_millis(450);
            let mut kinds = Vec::with_capacity(4);
            while let Ok(result) = tokio::time::timeout_at(deadline, self.host.recv_control()).await
            {
                let message = ControlMessage::decode(&result.unwrap()).unwrap();
                kinds.push(message.kind);
                assert!(
                    kinds.len() <= 32,
                    "recovery storm exceeded fixture control storage"
                );
            }
            kinds
        })
    }
}

#[cfg(feature = "software-decode")]
impl Drop for NativeVideoPeer {
    fn drop(&mut self) {
        self.viewer.webrtc_stop_pumps();
        let _ = self.viewer.webrtc_disconnect();
        // Retire the exact callback before allowing its decoder/runtime to
        // outlive fixture cleanup. Avoid a second panic during assertion unwind.
        let _ = self.retired.recv_timeout(std::time::Duration::from_secs(2));
        self.host.retire();
    }
}

#[cfg(feature = "software-decode")]
fn native_vp8_packets() -> Vec<lumina_core::protocol::VideoPacket> {
    use lumina_capture::{CapturedFrame, PixelFormat};
    use lumina_encode::{MotionMetrics, VideoEncoderConfig};
    let mut encoder = lumina_encode::vpx::VpxEncoder::new(VideoEncoderConfig {
        codec: lumina_core::capabilities::VideoCodec::Vp8,
        encode_width: 320,
        encode_height: 240,
        target_bitrate_kbps: 4_000,
        max_fps: 30,
        ..Default::default()
    })
    .unwrap();
    let packets: Vec<_> = (1_u64..=18)
        .map(|pts| {
            let source = CapturedFrame::from_cpu_pixels(
                320,
                240,
                1280,
                pts,
                [pts as u8, 128, 64, 255].repeat(320 * 240),
                PixelFormat::Rgba,
            );
            let mut outputs = encoder
                .encode(
                    &source,
                    (pts - 1).is_multiple_of(6),
                    &MotionMetrics::default(),
                )
                .unwrap();
            assert_eq!(
                outputs.len(),
                1,
                "real VP8 fixture must produce one AU per input"
            );
            let output = outputs.remove(0);
            lumina_core::protocol::VideoPacket {
                timestamp_us: pts,
                width: output.width,
                height: output.height,
                keyframe: output.is_keyframe,
                encrypted: false,
                payload: output.data,
            }
        })
        .collect();
    assert!(packets[0].keyframe && packets[6].keyframe && packets[12].keyframe);
    assert!(packets[1..6].iter().all(|packet| !packet.keyframe));
    assert!(packets[7..12].iter().all(|packet| !packet.keyframe));
    packets
}

#[cfg(feature = "software-decode")]
fn native_complete_gap(framing: bool) {
    let _serial = crate::engine::lock_engine_tests();
    let packets = native_vp8_packets();
    let mut peers = ControlPeers::new();
    let mut tested = peers.native_video_peer("native-complete-gap-tested");
    let mut unrelated = peers.native_video_peer("native-complete-gap-unrelated");
    tested.send(packets[0].clone());
    assert_eq!(tested.pictures_through(1), vec![1]);
    unrelated.send(packets[0].clone());
    assert_eq!(unrelated.pictures_through(1), vec![1]);
    unrelated.viewer.activate().unwrap();

    let mut rejected = tested.seal(packets[1].clone());
    if framing {
        rejected[0] ^= 1; // Whole LMN1 packet, not an incomplete fragment.
    } else {
        *rejected.last_mut().unwrap() ^= 1; // AEAD tag only; later records remain valid.
    }
    tested.send_wire(&rejected);
    for packet in &packets[2..8] {
        tested.send(packet.clone());
    }
    let observed = tested.pictures_through(8);
    unrelated.send(packets[1].clone());
    assert_eq!(unrelated.pictures_through(2), vec![2]);
    let mut controls = tested.controls_through("tested-gap-control-barrier");
    controls.extend(tested.remaining_controls());
    let mut unrelated_controls = unrelated.controls_through("unrelated-control-barrier");
    unrelated_controls.extend(unrelated.remaining_controls());
    eprintln!(
        "native WebRTC complete gap framing={framing}: callback_pts={observed:?}; control_kinds={controls:?}; unrelated_kinds={unrelated_controls:?}"
    );
    // K7/P8 are positive ordered decoded barriers, so any earlier callback
    // belongs to a dependent AU actually dispatched by this production pump.
    assert_eq!(
        observed,
        vec![7, 8],
        "dependent pictures crossed a rejected complete AU"
    );
    assert_eq!(
        controls
            .iter()
            .filter(|&&kind| kind == lumina_core::control::MSG_REQUEST_KEYFRAME)
            .count(),
        1,
        "the tested owner must request one fresh keyframe"
    );
    assert!(
        !unrelated_controls.contains(&lumina_core::control::MSG_REQUEST_KEYFRAME),
        "a different active facade received recovery for the tested chain"
    );
}

#[cfg(feature = "software-decode")]
#[test]
fn native_webrtc_authentication_gap_withholds_dependents_and_recovers_exact_owner() {
    native_complete_gap(false);
}

#[cfg(feature = "software-decode")]
#[test]
fn native_webrtc_complete_framing_gap_withholds_dependents_and_recovers_exact_owner() {
    native_complete_gap(true);
}

#[cfg(feature = "software-decode")]
#[test]
fn native_webrtc_normal_incomplete_fragments_preserve_the_authenticated_chain() {
    let _serial = crate::engine::lock_engine_tests();
    let packets = native_vp8_packets();
    let mut peers = ControlPeers::new();
    let mut tested = peers.native_video_peer("native-valid-fragment-chain");
    tested.send(packets[0].clone());
    assert_eq!(tested.pictures_through(1), vec![1]);
    let wire = tested.seal(packets[1].clone());
    assert!(wire.len() < lumina_transport::video_fragment::MAX_CHUNK_MESSAGE);
    let split = wire.len() / 2;
    for (index, chunk) in [wire[..split].to_vec(), wire[split..].to_vec()]
        .into_iter()
        .enumerate()
    {
        let mut fragment = Vec::with_capacity(11 + chunk.len());
        fragment.extend_from_slice(&lumina_transport::video_fragment::FRAGMENT_MAGIC);
        fragment.extend_from_slice(&(wire.len() as u32).to_le_bytes());
        fragment.extend_from_slice(&(index as u16).to_le_bytes());
        fragment.push(if index == 1 {
            lumina_transport::video_fragment::FLAG_FINAL_CHUNK
        } else {
            0
        });
        fragment.extend_from_slice(&chunk);
        tested.send_wire(&fragment);
    }
    tested.send(packets[2].clone());
    assert_eq!(tested.pictures_through(3), vec![2, 3]);
    let mut controls = tested.controls_through("valid-fragment-control-barrier");
    controls.extend(tested.remaining_controls());
    assert!(
        !controls.contains(&lumina_core::control::MSG_REQUEST_KEYFRAME),
        "normal incomplete assembly must not invent a chain break"
    );
}

#[cfg(feature = "software-decode")]
#[test]
fn native_webrtc_fresh_decoded_keyframe_refills_recovery_for_the_next_known_gap() {
    let _serial = crate::engine::lock_engine_tests();
    let packets = native_vp8_packets();
    let mut peers = ControlPeers::new();
    let mut tested = peers.native_video_peer("native-repeated-complete-gap");
    tested.send(packets[0].clone());
    assert_eq!(tested.pictures_through(1), vec![1]);
    let mut observed = Vec::new();
    let mut controls = Vec::new();
    for (rejected_index, barrier) in [(1, 7), (7, 14)] {
        let mut wire = tested.seal(packets[rejected_index].clone());
        *wire.last_mut().unwrap() ^= 1;
        tested.send_wire(&wire);
        // Observe the actual first request before its trusted recovery keyframe.
        controls.extend(tested.controls_through_recovery_request());
        for packet in &packets[rejected_index + 1..barrier as usize] {
            tested.send(packet.clone());
        }
        observed.extend(tested.pictures_through(barrier));
    }
    controls.extend(tested.controls_through("two-gap-control-barrier"));
    controls.extend(tested.remaining_controls());
    eprintln!(
        "native WebRTC two complete gaps: callback_pts={observed:?}; control_kinds={controls:?}"
    );
    assert_eq!(
        observed,
        vec![7, 13, 14],
        "only fresh trusted reference chains may publish"
    );
    assert_eq!(
        controls
            .iter()
            .filter(|&&kind| kind == lumina_core::control::MSG_REQUEST_KEYFRAME)
            .count(),
        2,
        "each known gap needs an owned request after actual keyframe recovery"
    );
}

#[cfg(feature = "software-decode")]
#[derive(Clone, Copy, Debug)]
enum NativePartialGap {
    PlainSupersedesPartial,
    MissingMiddleFragment,
    NewFirstFragmentSupersedesPartial,
}

#[cfg(feature = "software-decode")]
fn native_fragment_of(wire: &[u8], index: u16, final_chunk: bool, bytes: &[u8]) -> Vec<u8> {
    let mut fragment = Vec::with_capacity(11 + bytes.len());
    fragment.extend_from_slice(&lumina_transport::video_fragment::FRAGMENT_MAGIC);
    fragment.extend_from_slice(&(wire.len() as u32).to_le_bytes());
    fragment.extend_from_slice(&index.to_le_bytes());
    fragment.push(if final_chunk {
        lumina_transport::video_fragment::FLAG_FINAL_CHUNK
    } else {
        0
    });
    fragment.extend_from_slice(bytes);
    fragment
}

#[cfg(feature = "software-decode")]
fn native_known_partial_gap(mode: NativePartialGap) {
    let _serial = crate::engine::lock_engine_tests();
    let packets = native_vp8_packets();
    let mut peers = ControlPeers::new();
    let mut tested = peers.native_video_peer("native-partial-gap-tested");
    let mut unrelated = peers.native_video_peer("native-partial-gap-unrelated");
    // Actual credential proof, SESSION_OPEN, software VP8 keyframe decode
    // and independent owner progress must precede the loss hypothesis.
    tested.send(packets[0].clone());
    assert_eq!(tested.pictures_through(1), vec![1]);
    unrelated.send(packets[0].clone());
    assert_eq!(unrelated.pictures_through(1), vec![1]);
    unrelated.viewer.activate().unwrap();

    let omitted = tested.seal(packets[1].clone());
    assert!(omitted.len() < lumina_transport::video_fragment::MAX_CHUNK_MESSAGE);
    let split = omitted.len() / 3;
    assert!(
        split > 0,
        "real encrypted VP8 AU must have fragmentable content"
    );
    // This is deliberate APPLICATION-level multipart omission over a real
    // reliable/ordered SCTP channel, not a claim of UDP losing SCTP records.
    // The existing positive native fragment fixture uses this same legal
    // native LMF1 framing with compact chunks of a real encrypted VP8 AU.
    tested.send_wire(&native_fragment_of(&omitted, 0, false, &omitted[..split]));
    let mut next = 2;
    match mode {
        NativePartialGap::PlainSupersedesPartial => {}
        NativePartialGap::MissingMiddleFragment => {
            tested.send_wire(&native_fragment_of(
                &omitted,
                2,
                true,
                &omitted[split * 2..],
            ));
        }
        NativePartialGap::NewFirstFragmentSupersedesPartial => {
            let replacement = tested.seal(packets[2].clone());
            let midpoint = replacement.len() / 2;
            tested.send_wire(&native_fragment_of(
                &replacement,
                0,
                false,
                &replacement[..midpoint],
            ));
            tested.send_wire(&native_fragment_of(
                &replacement,
                1,
                true,
                &replacement[midpoint..],
            ));
            next = 3;
        }
    }
    for packet in &packets[next..8] {
        tested.send(packet.clone());
    }
    // Real K7/P8 decode is a positive ordered media barrier. A timeout
    // before it is a fixture/progress failure, not the expected bug RED.
    let observed = tested.pictures_through(8);
    unrelated.send(packets[1].clone());
    assert_eq!(unrelated.pictures_through(2), vec![2]);
    let mut controls = tested.controls_through("tested-partial-gap-control-barrier");
    controls.extend(tested.remaining_controls());
    let mut unrelated_controls = unrelated.controls_through("unrelated-partial-control-barrier");
    unrelated_controls.extend(unrelated.remaining_controls());
    eprintln!(
        "native WebRTC application multipart omission mode={mode:?}: callback_pts={observed:?}; tested_kinds={controls:?}; unrelated_kinds={unrelated_controls:?}"
    );
    assert_eq!(
        observed,
        vec![7, 8],
        "dependents crossed a known discarded partial AU"
    );
    assert_eq!(
        controls
            .iter()
            .filter(|&&kind| kind == lumina_core::control::MSG_REQUEST_KEYFRAME)
            .count(),
        1,
        "the tested owner must request one fresh keyframe after abandoning a partial AU"
    );
    assert!(
        !unrelated_controls.contains(&lumina_core::control::MSG_REQUEST_KEYFRAME),
        "the active unrelated facade must not receive another owner's recovery"
    );
}

#[cfg(feature = "software-decode")]
#[test]
fn native_webrtc_abandoned_partial_withholds_dependents_and_recovers_exact_owner() {
    native_known_partial_gap(NativePartialGap::PlainSupersedesPartial);
}

#[cfg(feature = "software-decode")]
#[test]
fn native_webrtc_missing_middle_fragment_withholds_dependents_and_recovers_exact_owner() {
    native_known_partial_gap(NativePartialGap::MissingMiddleFragment);
}

#[cfg(feature = "software-decode")]
#[test]
fn native_webrtc_replaced_partial_withholds_dependents_and_recovers_exact_owner() {
    native_known_partial_gap(NativePartialGap::NewFirstFragmentSupersedesPartial);
}

#[cfg(feature = "software-decode")]
#[test]
fn native_webrtc_duplicate_first_after_continuation_preserves_authenticated_chain() {
    let _serial = crate::engine::lock_engine_tests();
    let packets = native_vp8_packets();
    let mut peers = ControlPeers::new();
    let mut tested = peers.native_video_peer("native-duplicate-first-after-continuation");
    tested.send(packets[0].clone());
    assert_eq!(tested.pictures_through(1), vec![1]);
    let wire = tested.seal(packets[1].clone());
    let split = wire.len() / 3;
    assert!(split > 0);
    let fragments = [
        native_fragment_of(&wire, 0, false, &wire[..split]),
        native_fragment_of(&wire, 1, false, &wire[split..split * 2]),
        native_fragment_of(&wire, 2, true, &wire[split * 2..]),
    ];
    // Repeating the byte-identical start after two accepted parts restarts
    // the same bytes, without claiming any cryptographic AU identity.
    for index in [0, 1, 0, 1, 2] {
        tested.send_wire(&fragments[index]);
    }
    tested.send(packets[2].clone());
    assert_eq!(tested.pictures_through(3), vec![2, 3]);
    let mut controls = tested.controls_through("duplicate-first-control-barrier");
    controls.extend(tested.remaining_controls());
    assert!(
        !controls.contains(&lumina_core::control::MSG_REQUEST_KEYFRAME),
        "byte-identical first-fragment restart must preserve normal assembly"
    );
}

#[cfg(feature = "software-decode")]
fn native_encoded_partial_gap_with_stale_keyframe(stale_keyframe_pts: u64) {
    let _serial = crate::engine::lock_engine_tests();
    assert!(stale_keyframe_pts <= 100);
    let packets = native_vp8_packets();
    let mut peers = ControlPeers::new();
    let mut tested = peers.native_encoded_video_peer("native-encoded-stale-tested");
    let mut unrelated = peers.native_video_peer("native-encoded-stale-unrelated");
    let mut initial = packets[0].clone();
    initial.timestamp_us = 100;
    tested.send(initial);
    assert_eq!(tested.pictures_through(100), vec![100]);
    unrelated.send(packets[0].clone());
    assert_eq!(unrelated.pictures_through(1), vec![1]);
    unrelated.viewer.activate().unwrap();

    let mut omitted = packets[1].clone();
    omitted.timestamp_us = 101;
    let omitted = tested.seal(omitted);
    let split = omitted.len() / 3;
    assert!(split > 0);
    tested.send_wire(&native_fragment_of(&omitted, 0, false, &omitted[..split]));

    // The genuine K7 bitstream uses a NEW AEAD nonce but stale/equal PTS.
    // It supersedes the partial P2. If admission trusts this header before
    // the later timestamp discard, its following P8 crosses the known gap.
    let mut stale = packets[6].clone();
    assert!(stale.keyframe);
    stale.timestamp_us = stale_keyframe_pts;
    tested.send(stale);
    let mut dependent = packets[7].clone();
    assert!(!dependent.keyframe);
    dependent.timestamp_us = 102;
    tested.send(dependent);

    let mut fresh = packets[12].clone();
    assert!(fresh.keyframe);
    fresh.timestamp_us = 103;
    tested.send(fresh);
    let mut following = packets[13].clone();
    assert!(!following.keyframe);
    following.timestamp_us = 104;
    tested.send(following);
    // Positive fresh K13/P14 callback barrier distinguishes behavior RED
    // from negotiation, encrypted video, callback or progress SETUP failure.
    let observed = tested.pictures_through(104);
    unrelated.send(packets[1].clone());
    assert_eq!(unrelated.pictures_through(2), vec![2]);
    let mut controls = tested.controls_through("encoded-stale-control-barrier");
    controls.extend(tested.remaining_controls());
    let mut unrelated_controls = unrelated.controls_through("encoded-unrelated-control-barrier");
    unrelated_controls.extend(unrelated.remaining_controls());
    eprintln!(
        "native encrypted encoded admission staleKF={stale_keyframe_pts}: callback_pts={observed:?}; tested_kinds={controls:?}; unrelated_kinds={unrelated_controls:?}"
    );
    assert_eq!(
        observed,
        vec![103, 104],
        "a stale/equal PTS keyframe dropped before callback reopened a broken encoded chain"
    );
    assert_eq!(
        controls
            .iter()
            .filter(|&&kind| kind == lumina_core::control::MSG_REQUEST_KEYFRAME)
            .count(),
        1,
        "the tested encoded owner must request one fresh keyframe after the known gap"
    );
    assert!(!unrelated_controls.contains(&lumina_core::control::MSG_REQUEST_KEYFRAME));
}

#[cfg(feature = "software-decode")]
#[test]
fn native_webrtc_encoded_stale_pts_keyframe_does_not_reopen_partial_gap() {
    native_encoded_partial_gap_with_stale_keyframe(99);
}

#[cfg(feature = "software-decode")]
#[test]
fn native_webrtc_encoded_equal_pts_keyframe_does_not_reopen_partial_gap() {
    native_encoded_partial_gap_with_stale_keyframe(100);
}

#[cfg(feature = "software-decode")]
#[test]
fn native_webrtc_encoded_timestamp_zero_bootstrap_is_admitted() {
    let _serial = crate::engine::lock_engine_tests();
    let packets = native_vp8_packets();
    let mut peers = ControlPeers::new();
    let mut tested = peers.native_encoded_video_peer("native-encoded-zero-bootstrap");
    let mut initial = packets[0].clone();
    initial.timestamp_us = 0;
    tested.send(initial);
    assert_eq!(tested.pictures_through(0), vec![0]);
    let mut dependent = packets[1].clone();
    dependent.timestamp_us = 1;
    tested.send(dependent);
    assert_eq!(tested.pictures_through(1), vec![1]);
    let mut controls = tested.controls_through("encoded-zero-control-barrier");
    controls.extend(tested.remaining_controls());
    assert!(!controls.contains(&lumina_core::control::MSG_REQUEST_KEYFRAME));
}

#[cfg(feature = "software-decode")]
#[test]
fn native_webrtc_mismatching_continuation_total_withholds_dependents_and_recovers_exact_owner() {
    let _serial = crate::engine::lock_engine_tests();
    let packets = native_vp8_packets();
    let mut peers = ControlPeers::new();
    let mut tested = peers.native_video_peer("native-mismatching-total-tested");
    let mut unrelated = peers.native_video_peer("native-mismatching-total-unrelated");
    tested.send(packets[0].clone());
    assert_eq!(tested.pictures_through(1), vec![1]);
    unrelated.send(packets[0].clone());
    assert_eq!(unrelated.pictures_through(1), vec![1]);
    unrelated.viewer.activate().unwrap();

    // Both fragments contain one genuine encrypted VP8 P2. The matching
    // index/final payload would reconstruct and authenticate perfectly if
    // the transport ignored its contradictory continuation total header.
    // This is malformed application framing on reliable ordered SCTP;
    // neither UDP packet loss nor a corrupted AEAD tag is being simulated.
    let wire = tested.seal(packets[1].clone());
    let split = wire.len() / 2;
    assert!(split > 0);
    tested.send_wire(&native_fragment_of(&wire, 0, false, &wire[..split]));
    let mut continuation = native_fragment_of(&wire, 1, true, &wire[split..]);
    continuation[4..8].copy_from_slice(&(wire.len() as u32 + 1).to_le_bytes());
    tested.send_wire(&continuation);
    for packet in &packets[2..8] {
        tested.send(packet.clone());
    }
    // Genuine K7/P8 decode is the positive barrier. Missing this barrier
    // is a setup/progress failure; receiving earlier dependents is RED.
    let observed = tested.pictures_through(8);
    unrelated.send(packets[1].clone());
    assert_eq!(unrelated.pictures_through(2), vec![2]);
    let mut controls = tested.controls_through("mismatching-total-control-barrier");
    controls.extend(tested.remaining_controls());
    let mut unrelated_controls = unrelated.controls_through("mismatching-total-unrelated-barrier");
    unrelated_controls.extend(unrelated.remaining_controls());
    eprintln!(
        "native encrypted VP8 conflicting continuation total: callback_pts={observed:?}; tested_kinds={controls:?}; unrelated_kinds={unrelated_controls:?}"
    );
    assert_eq!(
        observed,
        vec![7, 8],
        "dependents crossed a rejected transport reference AU"
    );
    assert_eq!(
        controls
            .iter()
            .filter(|&&kind| kind == lumina_core::control::MSG_REQUEST_KEYFRAME)
            .count(),
        1,
        "the tested owner must request one fresh keyframe after rejecting malformed continuation"
    );
    assert!(!unrelated_controls.contains(&lumina_core::control::MSG_REQUEST_KEYFRAME));
}

#[cfg(feature = "software-decode")]
#[test]
fn native_webrtc_retired_decoder_does_not_capture_replacement_callbacks_or_recovery() {
    let _serial = crate::engine::lock_engine_tests();
    let packets = native_vp8_packets();
    let mut peers = ControlPeers::new();
    let mut old = peers.native_video_peer("native-replacement-chain");
    old.send(packets[0].clone());
    assert_eq!(old.pictures_through(1), vec![1]);
    old.viewer.webrtc_stop_pumps();
    old.retired
        .recv_timeout(std::time::Duration::from_secs(2))
        .expect("idle actual decoder must drop its exact callback on stop");
    old.viewer.webrtc_disconnect().unwrap();
    // Keep the public session name identical while isolating replacement SDP.
    let mut replacement_peers = ControlPeers::new();
    let mut replacement = replacement_peers.native_video_peer("native-replacement-chain");
    assert!(matches!(
        old.viewer.request_video_recovery(),
        Err(LuminaFfiError::NotInitialized)
    ));
    replacement.send(packets[0].clone());
    replacement.send(packets[1].clone());
    assert_eq!(replacement.pictures_through(2), vec![1, 2]);
    assert!(matches!(
        old.pictures.try_recv(),
        Err(std::sync::mpsc::TryRecvError::Disconnected)
    ));
    let mut controls = replacement.controls_through("replacement-control-barrier");
    controls.extend(replacement.remaining_controls());
    assert!(
        !controls.contains(&lumina_core::control::MSG_REQUEST_KEYFRAME),
        "retired decoder recovery must not target its replacement"
    );
}

fn session(generation: u64) -> crate::engine::SessionLease {
    crate::engine::SessionLease::new(generation)
}

#[test]
fn stale_session_cannot_resolve_into_replacement_state() {
    let old = session(101);
    let replacement = session(102);
    let mut registry = WebRtcEngineRegistry::default();
    registry.insert(old.clone());
    registry.insert(replacement.clone());

    registry
        .state_for_mut(&replacement)
        .expect("replacement state")
        .displays = vec![LuminaDisplay {
        index: 7,
        width: 1920,
        height: 1080,
        name: "replacement".into(),
        primary: true,
    }];
    old.invalidate();

    assert!(registry.state_for(&old).is_none());
    assert!(registry.state_for_mut(&old).is_none());
    assert_eq!(
        registry
            .state_for(&replacement)
            .expect("replacement must remain isolated")
            .displays[0]
            .name,
        "replacement"
    );
}

#[test]
fn disconnecting_one_session_does_not_remove_another_session_state() {
    let first = session(201);
    let second = session(202);
    let mut registry = WebRtcEngineRegistry::default();
    registry.insert(first.clone());
    registry.insert(second.clone());

    assert!(registry.remove(&first).is_some());
    assert!(registry.state_for(&first).is_none());
    assert!(registry.state_for(&second).is_some());
}

#[test]
fn same_generation_with_a_foreign_lease_cannot_mutate_state() {
    let owner = session(301);
    let foreign = session(301);
    let mut registry = WebRtcEngineRegistry::default();
    registry.insert(owner.clone());

    assert!(registry.state_for(&foreign).is_none());
    assert!(registry.state_for_mut(&foreign).is_none());
    assert!(registry.state_for(&owner).is_some());
}
