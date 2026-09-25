//! MoQT viewer (cloudflare/moq-rs) — subscribe to `lumina`/`video`, feed encoded frame pump.
//! Opens a parallel QUIC connection for control (input, clipboard, audio).

use std::net::{IpAddr, SocketAddr};
use std::sync::Arc;
use std::thread;

use lumina_core::capabilities::TransportKind;
use lumina_core::control::{ControlMessage, StreamConfigPayload, MSG_DISPLAY_LIST};
use lumina_core::protocol::VideoPacket;
use lumina_core::session::SessionState;
use lumina_crypto::{password_video_key, Decryptor};
use lumina_moq::{
    client_tls_trust_host_cert, relay_url_for_host, run_moq_subscriber, DEFAULT_NAMESPACE,
    DEFAULT_RELAY_PORT,
};
use lumina_transport::quic::{QuicClient, QuicConfig};
use lumina_transport::tls;
use parking_lot::Mutex;
use tokio::sync::mpsc;

use crate::engine::SessionLease;
use crate::transport_registry::{NativeTransportKind, TransportLease};
#[cfg(feature = "software-decode")]
use crate::viewer_pump;
use crate::{
    to_lumina_display, EncodedPacketCallback, LuminaDisplay, LuminaEncodedPacket, LuminaFfiError,
    MetricsCallback, ENGINE,
};

pub(crate) fn clear_moq_flag() {
    let mut state = ENGINE.lock();
    state.moq_active = false;
    state.moq_packet_rx = None;
    if let Some(lease) = state.transport_leases.remove(&NativeTransportKind::Moq) {
        let _ = state.transport_registry.close(&lease);
    }
}

/// Receive one packet while the owning transport remains live. The bounded
/// timeout lets disconnect/replacement invalidate the lease without relying on
/// a process-global cancellation channel that could stop another session.
async fn recv_current_packet(
    packet_rx: &Arc<Mutex<mpsc::Receiver<VideoPacket>>>,
    transport: &TransportLease,
) -> Option<VideoPacket> {
    loop {
        if !crate::engine::transport_is_current(transport) {
            return None;
        }
        let received = {
            let mut guard = packet_rx.lock();
            tokio::time::timeout(std::time::Duration::from_millis(100), guard.recv()).await
        };
        match received {
            Ok(Some(packet)) if crate::engine::transport_is_current(transport) => {
                return Some(packet)
            }
            Ok(Some(_)) => return None,
            Ok(None) => return None,
            Err(_) => continue,
        }
    }
}

/// MoQT video + QUIC control (viewer opens video+control streams; host accepts control only when `--moq-relay` is set).
pub fn connect_moq_viewer() -> Result<(), LuminaFfiError> {
    let session = ENGINE
        .lock()
        .current_session()
        .ok_or(LuminaFfiError::NotInitialized)?;
    connect_moq_viewer_for(session)
}

/// Connect an explicitly owned MoQ session without selecting a different
/// registry entry as the legacy active session.
pub(crate) fn connect_moq_viewer_for(session: SessionLease) -> Result<(), LuminaFfiError> {
    // Shared in-flight gate (same flag `connect()` arms before delegating here)
    // so concurrent connects cannot race past the `connected` check.
    let guard = crate::session_api::begin_connect_for(session)?;
    let (session_id, host_addr, cert_path, negotiated_caps) = {
        let state = ENGINE.lock();
        state
            .with_session(&guard.session, |session| {
                if session.negotiated_caps.transport != TransportKind::Moq {
                    return Err(LuminaFfiError::Transport);
                }
                let session_id = session
                    .session_id
                    .clone()
                    .ok_or(LuminaFfiError::NotInitialized)?;
                let host_addr = session.host_addr.ok_or(LuminaFfiError::NotInitialized)?;
                Ok((
                    session_id,
                    host_addr,
                    session.cert_path.clone(),
                    session.negotiated_caps.clone(),
                ))
            })
            .ok_or(LuminaFfiError::NotInitialized)??
    };

    let relay_url = relay_url_for_host(host_addr.ip(), DEFAULT_RELAY_PORT)
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let tls =
        client_tls_trust_host_cert(&cert_path).map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let bind: SocketAddr = SocketAddr::new(IpAddr::V4(std::net::Ipv4Addr::UNSPECIFIED), 0);

    let runtime =
        Arc::new(tokio::runtime::Runtime::new().map_err(|_| LuminaFfiError::ConnectionFailed)?);

    let (packet_tx, packet_rx) = mpsc::channel::<VideoPacket>(32);
    let packet_rx = Arc::new(Mutex::new(packet_rx));

    let relay_url_spawn = relay_url.clone();
    let tls_spawn = tls;
    runtime.spawn(async move {
        if let Err(e) = run_moq_subscriber(
            relay_url_spawn,
            bind,
            tls_spawn,
            DEFAULT_NAMESPACE,
            packet_tx,
        )
        .await
        {
            tracing::warn!("MOQ subscriber ended: {e}");
        }
    });

    let cert = tls::load_certificate(&cert_path).map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let client = QuicClient::with_trusted_cert(QuicConfig::default(), &cert)
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let quic_connection = runtime
        .block_on(client.connect(host_addr))
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let latency_ms = quic_connection.rtt_ms();

    let _video_stream = runtime
        .block_on(quic_connection.open_video_stream())
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let mut control_stream = runtime
        .block_on(quic_connection.open_control_stream())
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;

    let stream_config = StreamConfigPayload {
        max_width: negotiated_caps.max_width,
        max_height: negotiated_caps.max_height,
        bitrate_kbps: negotiated_caps.bitrate_kbps,
        max_fps: negotiated_caps.max_fps,
        color_space: negotiated_caps.color_space,
    };
    runtime
        .block_on(control_stream.send_message(&ControlMessage::stream_config(&stream_config)))
        .map_err(|_| LuminaFfiError::Transport)?;

    let displays = runtime
        .block_on(async {
            let message = control_stream.recv_message().await.ok()?;
            if message.kind == MSG_DISPLAY_LIST {
                message.parse_display_list().ok()
            } else {
                None
            }
        })
        .unwrap_or_default()
        .iter()
        .map(to_lumina_display)
        .collect::<Vec<_>>();
    let (control_sender, control_receiver) = control_stream.into_split();
    // Async-mutex seam (see engine::send_control_message).
    let control = Arc::new(tokio::sync::Mutex::new(control_sender));

    let mut state = ENGINE.lock();
    // A disconnect that raced the handshake must win: never publish into a
    // torn-down (or restarted) session.
    if !state.session_is_current(&guard.session, guard.disconnect_epoch) {
        return Err(LuminaFfiError::ConnectionFailed);
    }
    state
        .with_session_mut(&guard.session, |session| {
            session
                .session_manager
                .set_state(&session_id, SessionState::Connected)
                .map_err(|_| LuminaFfiError::ConnectionFailed)?;
            session.runtime = Some(runtime);
            session.video_stream = None;
            session.control_stream = Some(control);
            session.control_receiver = Some(control_receiver);
            session.control_generation = session.control_generation.wrapping_add(1);
            session.quic_connection = Some(quic_connection);
            session.moq_packet_rx = Some(packet_rx);
            session.displays = if displays.is_empty() {
                vec![LuminaDisplay {
                    index: 0,
                    width: 1920,
                    height: 1080,
                    name: "Primary".to_string(),
                    primary: true,
                }]
            } else {
                displays
            };
            session.latency_ms = latency_ms;
            let moq_credential = session.viewer_credential.clone().unwrap_or_default();
            session.decryptor = if moq_credential.is_empty() {
                None
            } else {
                Some(Arc::new(Mutex::new(Decryptor::new(&password_video_key(
                    &moq_credential,
                )))))
            };
            session.moq_active = true;
            session
                .install_transport(&guard.session, NativeTransportKind::Moq)
                .ok_or(LuminaFfiError::ConnectionFailed)?;
            session.connected = true;
            session.connecting = false; // published: hand off to disconnect-time teardown
            Ok::<(), LuminaFfiError>(())
        })
        .ok_or(LuminaFfiError::ConnectionFailed)??;
    std::mem::forget(guard);
    tracing::info!(
        "MOQ viewer: video via {} control via QUIC {}",
        relay_url,
        host_addr
    );
    Ok(())
}

pub(crate) fn spawn_moq_encoded_packet_pump(
    packet_rx: Arc<Mutex<mpsc::Receiver<VideoPacket>>>,
    transport: TransportLease,
    decryptor: Option<Arc<Mutex<Decryptor>>>,
    latency_ms: f64,
    metrics_callback: Option<Arc<dyn MetricsCallback>>,
    callback: Arc<dyn EncodedPacketCallback>,
) {
    use lumina_transport::StreamMetricsSampler;

    // Preserve every encoded access unit in order. Coalescing a packet stream
    // can discard an interframe that the decoder still needs as a reference.
    let (encoded_tx, mut encoded_rx) =
        mpsc::channel(lumina_transport::latest::ENCODED_QUEUE_CAPACITY);
    let receive_transport = transport.clone();
    let receive_decryptor = decryptor.clone();

    thread::spawn(move || {
        let Ok(runtime) = tokio::runtime::Runtime::new() else {
            return;
        };
        runtime.block_on(async move {
            let mut needs_keyframe = true;
            loop {
                let packet = recv_current_packet(&packet_rx, &receive_transport).await;
                let Some(mut packet) = packet else {
                    break;
                };
                if packet.encrypted {
                    match receive_decryptor.as_ref() {
                        Some(dec) => match dec.lock().decrypt_packet_unchecked(&packet.payload) {
                            Ok(plain) => {
                                packet.payload = plain;
                                packet.encrypted = false;
                            }
                            Err(_) => {
                                needs_keyframe = true;
                                continue;
                            }
                        },
                        None => {
                            needs_keyframe = true;
                            continue;
                        }
                    }
                }
                if !lumina_transport::latest::accept_encoded_frame(
                    &mut needs_keyframe,
                    packet.keyframe,
                ) {
                    continue;
                }
                if encoded_tx.send(packet).await.is_err() {
                    break;
                }
            }
        });
    });

    thread::spawn(move || {
        let mut sampler = StreamMetricsSampler::new(latency_ms);
        let mut last_timestamp = None;
        while let Some(packet) = encoded_rx.blocking_recv() {
            if !crate::engine::transport_is_current(&transport) {
                break;
            }
            sampler.record_queue_depth(
                encoded_rx.len(),
                lumina_transport::latest::ENCODED_QUEUE_CAPACITY,
            );
            if last_timestamp.is_some_and(|last| packet.timestamp_us <= last) {
                continue;
            }
            last_timestamp = Some(packet.timestamp_us);
            let current_latency = ENGINE
                .lock()
                .with_session(&transport.session(), |state| state.latency_ms)
                .unwrap_or(latency_ms);
            sampler.set_latency_ms(current_latency);
            sampler.record_frame(packet.timestamp_us, packet.payload.len());
            if !crate::engine::transport_is_current(&transport) {
                break;
            }
            callback.on_packet(LuminaEncodedPacket {
                width: packet.width,
                height: packet.height,
                timestamp_us: packet.timestamp_us,
                keyframe: packet.keyframe,
                payload: packet.payload,
            });
            if let (Some(metrics_callback), Some(snapshot)) =
                (metrics_callback.as_ref(), sampler.maybe_snapshot(15))
            {
                metrics_callback.on_metrics(snapshot.into());
            }
        }
    });
}

pub(crate) fn spawn_moq_frame_pump(
    packet_rx: Arc<Mutex<mpsc::Receiver<VideoPacket>>>,
    transport: TransportLease,
    decryptor: Option<Arc<Mutex<Decryptor>>>,
    negotiated_codec: lumina_core::capabilities::VideoCodec,
    frame_callback: Arc<dyn crate::FrameCallback>,
    metrics_callback: Option<Arc<dyn MetricsCallback>>,
    latency_ms: f64,
) {
    #[cfg(feature = "software-decode")]
    {
        use lumina_decode::VideoDecoder;
        thread::spawn(move || {
            let Ok(runtime) = tokio::runtime::Runtime::new() else {
                return;
            };
            let Ok(mut decoder) = VideoDecoder::try_new(negotiated_codec) else {
                tracing::error!("MOQ: failed to create {:?} decoder", negotiated_codec);
                return;
            };
            let mut pump_state = viewer_pump::DecodePumpState::for_session(transport.session());
            runtime.block_on(async move {
                loop {
                    let packet = recv_current_packet(&packet_rx, &transport).await;
                    let Some(mut packet) = packet else {
                        break;
                    };
                    if packet.encrypted {
                        match decryptor.as_ref() {
                            Some(dec) => match dec.lock().decrypt_packet_unchecked(&packet.payload)
                            {
                                Ok(plain) => {
                                    packet.payload = plain;
                                    packet.encrypted = false;
                                }
                                Err(_) => continue,
                            },
                            None => continue,
                        }
                    }
                    viewer_pump::process_video_packet(
                        &mut packet,
                        None,
                        &mut decoder,
                        &frame_callback,
                        metrics_callback.as_ref(),
                        &mut pump_state,
                        latency_ms,
                    );
                }
            });
        });
    }
    #[cfg(not(feature = "software-decode"))]
    {
        let _ = (
            packet_rx,
            transport,
            decryptor,
            negotiated_codec,
            frame_callback,
            metrics_callback,
            latency_ms,
        );
        tracing::warn!("MOQ frame pump requires software-decode feature");
    }
}
