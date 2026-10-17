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

pub(super) fn spawn_listener(
    runtime: Arc<tokio::runtime::Runtime>,
    server: QuicServer,
    host_identity: Arc<lumina_transport::HostIdentity>,
    lifetime: Arc<HostLifetime>,
) {
    thread::spawn(move || {
        let workers = runtime.clone();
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
                let setup = async {
                    let mut control =
                        negotiate(&lifetime, &grant, connection.accept_control_stream()).await?;
                    let secret = negotiate(
                        &lifetime,
                        &grant,
                        lumina_transport::server_handshake_quic(
                            &mut control,
                            &connection,
                            &[(grant.id.clone(), grant.credential.clone())],
                            &host_identity,
                        ),
                    )
                    .await?
                    .secret;
                    let ready = HOST.lock().video_ready.ok_or_else(|| {
                        LuminaError::NegotiationFailed("Screen sharing isn't ready.".into())
                    })?;
                    let (video_requested, _, accepted_profile) = negotiate(
                        &lifetime,
                        &grant,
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
                        LuminaError::NegotiationFailed(
                            "Update Lumina on the viewing device.".into(),
                        )
                    })?;
                    let video =
                        negotiate(&lifetime, &grant, connection.open_video_stream()).await?;
                    Ok::<_, LuminaError>((
                        control,
                        video,
                        secret.key(LABEL_VIDEO_S2C),
                        ready,
                        accepted_profile,
                    ))
                }
                .await;
                let (control, video, video_key, ready, accepted_profile) = match setup {
                    Ok(setup) => setup,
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
                        continue;
                    }
                };
                let session_lifetime = Arc::new(HostLifetime::default());
                let (packet_tx, packet_rx) = sync_channel(PACKET_QUEUE_DEPTH);
                let (audio_tx, audio_rx) = tokio::sync::mpsc::channel(8);
                let generation = {
                    let mut state = HOST.lock();
                    let owns_listener = state.running.load(Ordering::SeqCst)
                        && state
                            .listener_lifetime
                            .as_ref()
                            .is_some_and(|current| Arc::ptr_eq(current, &lifetime));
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
                        continue;
                    }
                    state.apply_stream_config(
                        accepted_profile.max_width,
                        accepted_profile.max_height,
                        accepted_profile.bitrate_kbps,
                        accepted_profile.max_fps,
                    );
                    state.keyframe_requested.store(true, Ordering::SeqCst);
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
                        encryptor: Mutex::new(Encryptor::new(&video_key)),
                        switched_sides: AtomicBool::new(false),
                    });
                    *HOST_AUDIO_TX.lock() = Some(audio_tx);
                    generation
                };
                // Publish the complete session before any worker may clear it.
                let control_grant = grant.clone();
                let control_lifetime = session_lifetime.clone();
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
                spawn_packet_sender(
                    workers.clone(),
                    video,
                    packet_rx,
                    session_lifetime.clone(),
                    grant.clone(),
                );
                let host_lifetime = lifetime.clone();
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
