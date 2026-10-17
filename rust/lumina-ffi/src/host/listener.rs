//! The embedded host listener owns every handshake and worker it starts.
use super::*;
use lumina_core::error::{LuminaError, Result};
use std::future::Future;
use std::sync::mpsc::RecvTimeoutError;
use std::time::Duration;

const NEGOTIATION_TIMEOUT: Duration = Duration::from_secs(3);

async fn negotiate<T>(
    lifetime: &HostLifetime,
    grant: &HostGrantSnapshot,
    operation: impl Future<Output = Result<T>>,
) -> Result<T> {
    tokio::select! {
        biased;
        _ = lifetime.cancelled() => Err(LuminaError::Transport("Sharing ended.".into())),
        _ = grant.cancelled() => Err(LuminaError::Auth("Invitation ended.".into())),
        result = tokio::time::timeout(NEGOTIATION_TIMEOUT, operation) =>
            result.map_err(|_| LuminaError::Transport("Connection setup timed out.".into()))?,
    }
}

fn spawn_packet_sender(
    runtime: Arc<tokio::runtime::Runtime>,
    mut stream: VideoStream,
    receiver: std::sync::mpsc::Receiver<VideoPacket>,
    lifetime: Arc<HostLifetime>,
    grant: HostGrantSnapshot,
) {
    // A synchronous bounded mailbox belongs on a dedicated thread, never a
    // Tokio worker. Cancellation also interrupts an outstanding network send.
    thread::spawn(move || {
        while !lifetime.stopped.load(Ordering::SeqCst) && host_grant_is_current(&grant) {
            let packet = match receiver.recv_timeout(Duration::from_millis(50)) {
                Ok(packet) => packet,
                Err(RecvTimeoutError::Timeout) => continue,
                Err(RecvTimeoutError::Disconnected) => break,
            };
            let sent = runtime.block_on(async {
                tokio::select! {
                    biased;
                    _ = lifetime.cancelled() => false,
                    _ = grant.cancelled() => false,
                    result = stream.send_packet(&packet) => result.is_ok(),
                }
            });
            if !sent {
                break;
            }
        }
        lifetime.stop();
    });
}

/// Connections authenticating at once; later ones are refused until a slot
/// frees, so unauthenticated peers cannot hold the listener.
const MAX_CONCURRENT_SETUPS: usize = 4;

/// A live viewer is replaced only once it has gone silent for this long. The
/// peers exchange keep-alives every 2 s, so a connected viewer always shows
/// traffic within the window, while one whose network dropped does not.
pub(super) const REPLACEMENT_LIVENESS_WINDOW: Duration = Duration::from_secs(4);

/// One authenticated-to-be connection and what its setup needs.
struct AdmittingViewer {
    workers: Arc<tokio::runtime::Runtime>,
    lifetime: Arc<HostLifetime>,
    host_identity: Arc<lumina_transport::HostIdentity>,
    connection: lumina_transport::QuicConnection,
    grant: HostGrantSnapshot,
    _setup_slot: tokio::sync::OwnedSemaphorePermit,
}

/// An invitation has one viewer place. A live viewer is never taken over by
/// another holder of the invitation; one that went silent (its network
/// dropped) is replaced, so the owner can reconnect. Returns the generation
/// of the session this viewer may replace, if there is one.
async fn wait_for_viewer_place(
    lifetime: &HostLifetime,
    grant: &HostGrantSnapshot,
) -> Result<Option<u64>> {
    let current = {
        let state = HOST.lock();
        state.session.as_ref().map(|session| {
            (
                session.connection.clone(),
                state.session_generation.load(Ordering::SeqCst),
            )
        })
    };
    let Some((previous, generation)) = current else {
        return Ok(None);
    };
    let live = tokio::select! {
        biased;
        _ = lifetime.cancelled() => return Err(LuminaError::Transport("Sharing ended.".into())),
        _ = grant.cancelled() => return Err(LuminaError::Auth("Invitation ended.".into())),
        live = peer_is_live(&previous) => live,
    };
    if live {
        return Err(LuminaError::Transport(
            "Another device is already viewing this screen.".into(),
        ));
    }
    Ok(Some(generation))
}

/// Whether `connection` still shows traffic over the liveness window.
async fn peer_is_live(connection: &lumina_transport::QuicConnection) -> bool {
    let before = connection.datagrams_received();
    tokio::time::sleep(REPLACEMENT_LIVENESS_WINDOW).await;
    !connection.is_closed() && connection.datagrams_received() > before
}

/// Authenticates one viewer, negotiates its session and, if it may take the
/// invitation's single viewer place, publishes it and starts its workers.
async fn admit_viewer(admitting: AdmittingViewer) {
    let AdmittingViewer {
        workers,
        lifetime,
        host_identity,
        connection,
        grant,
        _setup_slot,
    } = admitting;
    let negotiated = match negotiate_viewer(&lifetime, &grant, &connection, &host_identity).await {
        Ok(negotiated) => negotiated,
        Err(error) => {
            tracing::warn!("host setup failed: {error}");
            if !connection.is_closed() {
                if matches!(error, LuminaError::Auth(_)) {
                    connection.close_authentication_failed();
                } else {
                    connection.close(1, b"host negotiation ended");
                }
            }
            #[cfg(test)]
            lifetime.setup_closed.fetch_add(1, Ordering::SeqCst);
            return;
        }
    };
    let session_lifetime = Arc::new(HostLifetime::default());
    let (packet_tx, packet_rx) = sync_channel(PACKET_QUEUE_DEPTH);
    let (audio_tx, audio_rx) = tokio::sync::mpsc::channel(8);
    let Some(generation) = publish_viewer_session(
        &lifetime,
        &grant,
        &connection,
        &negotiated,
        &session_lifetime,
        packet_tx,
        audio_tx,
    ) else {
        return;
    };
    // Publish the complete session before any worker may clear it.
    spawn_session_control(
        negotiated.control,
        negotiated.ready,
        generation,
        grant.clone(),
        audio_rx,
        session_lifetime.clone(),
    );
    spawn_packet_sender(
        workers.clone(),
        negotiated.video,
        packet_rx,
        session_lifetime.clone(),
        grant.clone(),
    );
    spawn_authority_watch(
        grant,
        session_lifetime,
        lifetime.clone(),
        connection,
        generation,
    );
}

/// What a viewer that authenticated and agreed to the session brings.
/// Field order is drop order (the video stream before the control stream),
/// matching the former tuple of locals.
struct NegotiatedViewer {
    probed_generation: Option<u64>,
    accepted_profile: lumina_core::control::StreamConfigPayload,
    ready: HostVideoReady,
    video_key: [u8; 32],
    video: VideoStream,
    control: ControlStream,
}

/// Accepts control, runs the bound E2EE handshake, agrees on the session
/// intent and, once the viewer may take the place, opens its video stream.
async fn negotiate_viewer(
    lifetime: &HostLifetime,
    grant: &HostGrantSnapshot,
    connection: &lumina_transport::QuicConnection,
    host_identity: &lumina_transport::HostIdentity,
) -> Result<NegotiatedViewer> {
    let mut control = negotiate(lifetime, grant, connection.accept_control_stream()).await?;
    let secret = negotiate(
        lifetime,
        grant,
        lumina_transport::server_handshake_quic(
            &mut control,
            connection,
            &[(grant.id.clone(), grant.credential.clone())],
            host_identity,
        ),
    )
    .await?
    .secret;
    let ready = HOST
        .lock()
        .video_ready
        .ok_or_else(|| LuminaError::NegotiationFailed("Screen sharing isn't ready.".into()))?;
    let (video_requested, _, accepted_profile) = negotiate(
        lifetime,
        grant,
        lumina_transport::session_intent::server_with_cursor_codec_and_profile(
            &mut control,
            true,
            ready.codec,
            false,
            lumina_core::control::StreamConfigPayload {
                max_width: ready.limits.max_width,
                max_height: ready.limits.max_height,
                bitrate_kbps: ready.limits.bitrate_kbps,
                max_fps: ready.limits.max_fps,
                color_space: "SRGB".into(),
            },
        ),
    )
    .await?;
    if !video_requested {
        connection.close_video_required();
        return Err(LuminaError::NegotiationFailed(
            lumina_transport::quic::VIDEO_REQUIRED_MESSAGE.into(),
        ));
    }
    let accepted_profile = accepted_profile.ok_or_else(|| {
        LuminaError::NegotiationFailed("Update Lumina on the viewing device.".into())
    })?;
    // Before the video stream, so a refused viewer never looks connected.
    let probed_generation = wait_for_viewer_place(lifetime, grant).await?;
    let video = negotiate(lifetime, grant, connection.open_video_stream()).await?;
    Ok(NegotiatedViewer {
        probed_generation,
        accepted_profile,
        ready,
        video_key: secret.key(LABEL_VIDEO_S2C),
        video,
        control,
    })
}

/// Under one HOST hold: re-checks that this listener and grant still own
/// hosting, applies the agreed profile and installs the session in the
/// invitation's viewer place. Returns its generation, or `None` (after
/// closing the connection) when the viewer may not take the place.
fn publish_viewer_session(
    lifetime: &Arc<HostLifetime>,
    grant: &HostGrantSnapshot,
    connection: &lumina_transport::QuicConnection,
    negotiated: &NegotiatedViewer,
    session_lifetime: &Arc<HostLifetime>,
    packet_tx: std::sync::mpsc::SyncSender<VideoPacket>,
    audio_tx: tokio::sync::mpsc::Sender<AudioFramePayload>,
) -> Option<u64> {
    let mut state = HOST.lock();
    let owns_listener = state.running.load(Ordering::SeqCst)
        && state
            .listener_lifetime
            .as_ref()
            .is_some_and(|current| Arc::ptr_eq(current, lifetime));
    let owns_grant = !grant.stop.stopped.load(Ordering::SeqCst)
        && Instant::now() < grant.deadline
        && grant.allows("view")
        && state
            .host_grant
            .as_ref()
            .is_some_and(|current| Arc::ptr_eq(&current.stop, &grant.stop));
    if !owns_listener || !owns_grant {
        if !owns_grant {
            connection.close_authentication_failed();
        } else {
            connection.close(1, b"owner invitation ended");
        }
        return None;
    }
    let accepted_profile = &negotiated.accepted_profile;
    state.apply_stream_config(
        accepted_profile.max_width,
        accepted_profile.max_height,
        accepted_profile.bitrate_kbps,
        accepted_profile.max_fps,
    );
    state.keyframe_requested.store(true, Ordering::SeqCst);
    // Another viewer may have been admitted while this one probed.
    if state.session.is_some()
        && negotiated.probed_generation != Some(state.session_generation.load(Ordering::SeqCst))
    {
        connection.close(1, b"another viewer is connected");
        return None;
    }
    if let Some(previous) = state.session.take() {
        previous.lifetime.stop();
        previous.connection.close(1, b"viewer replaced");
    }
    let generation = state.session_generation.fetch_add(1, Ordering::SeqCst) + 1;
    state.session = Some(HostSession {
        connection: connection.clone(),
        grant: grant.clone(),
        lifetime: session_lifetime.clone(),
        packets: crate::host_packets::HostPackets::new(packet_tx),
        encryptor: Mutex::new(Encryptor::new(&negotiated.video_key)),
        switched_sides: AtomicBool::new(false),
    });
    *HOST_AUDIO_TX.lock() = Some(audio_tx);
    Some(generation)
}

/// Runs the published session's control loop; its end stops the session.
fn spawn_session_control(
    control: ControlStream,
    ready: HostVideoReady,
    generation: u64,
    control_grant: HostGrantSnapshot,
    audio_rx: tokio::sync::mpsc::Receiver<AudioFramePayload>,
    control_lifetime: Arc<HostLifetime>,
) {
    tokio::spawn(async move {
        let displays = vec![DisplayInfo {
            index: 0,
            width: ready.limits.max_width,
            height: ready.limits.max_height,
            name: "Shared screen".into(),
            primary: true,
        }];
        if let Err(error) = run_host_control_loop(
            control,
            displays,
            generation,
            control_grant,
            audio_rx,
            control_lifetime.clone(),
        )
        .await
        {
            tracing::debug!("host control loop ended: {error}");
        }
        control_lifetime.stop();
    });
}

/// Closes the viewer and clears its session once the grant, the session or
/// the listener ends.
fn spawn_authority_watch(
    grant: HostGrantSnapshot,
    session_lifetime: Arc<HostLifetime>,
    host_lifetime: Arc<HostLifetime>,
    connection: lumina_transport::QuicConnection,
    generation: u64,
) {
    tokio::spawn(async move {
        tokio::select! {
            _ = grant.cancelled() => {},
            _ = session_lifetime.cancelled() => {},
            _ = host_lifetime.cancelled() => {},
        }
        connection.close(1, b"host authority ended");
        HOST.lock().clear_session_if_current(generation);
    });
}

pub(super) fn spawn_listener(
    runtime: Arc<tokio::runtime::Runtime>,
    server: QuicServer,
    host_identity: Arc<lumina_transport::HostIdentity>,
    lifetime: Arc<HostLifetime>,
) {
    thread::spawn(move || {
        let workers = runtime.clone();
        let setup_slots = Arc::new(tokio::sync::Semaphore::new(MAX_CONCURRENT_SETUPS));
        runtime.block_on(async move {
            loop {
                let accepted = tokio::select! {
                    biased;
                    _ = lifetime.cancelled() => {
                        #[cfg(test)]
                        lifetime.accept_cancelled.store(true, Ordering::SeqCst);
                        break;
                    },
                    accepted = server.accept() => accepted,
                };
                let connection = match accepted {
                    Ok(connection) => connection,
                    Err(error) => {
                        tracing::warn!("host accept failed: {error}");
                        continue;
                    }
                };
                #[cfg(test)]
                lifetime.accepted.fetch_add(1, Ordering::SeqCst);
                let Some(grant) = current_host_grant() else {
                    connection.close_authentication_failed();
                    continue;
                };
                // Setup runs beside the accept loop, so a stalled or slow
                // peer never delays the next one. Peers beyond the setup
                // budget are refused instead of queued.
                let Ok(setup_slot) = setup_slots.clone().try_acquire_owned() else {
                    connection.close(1, b"host busy; retry shortly");
                    continue;
                };
                tokio::spawn(admit_viewer(AdmittingViewer {
                    workers: workers.clone(),
                    lifetime: lifetime.clone(),
                    host_identity: host_identity.clone(),
                    connection,
                    grant,
                    _setup_slot: setup_slot,
                }));
            }
            // Closing a connection only queues its terminal packet. Keep this
            // exact listener's endpoint and reactor alive while it drains;
            // dropping them here can strand an unpublished authenticated peer
            // until the idle timeout. A restarted listener has separate owners.
            let _ = tokio::time::timeout(
                Duration::from_secs(1),
                server.close_and_drain(1, b"host sharing ended"),
            )
            .await;
            #[cfg(test)]
            lifetime.listener_ended.store(true, Ordering::SeqCst);
        });
    });
}
