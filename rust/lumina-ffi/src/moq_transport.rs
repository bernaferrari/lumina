//! MoQT viewer (cloudflare/moq-rs) — subscribe to `lumina`/`video`, feed encoded frame pump.
//! Opens a parallel QUIC connection for control (input, clipboard, audio).

use std::net::SocketAddr;
use std::sync::Arc;

use lumina_core::capabilities::TransportKind;
use lumina_core::control::{ControlMessage, StreamConfigPayload};
use lumina_core::protocol::VideoPacket;
use lumina_core::session::SessionState;
use lumina_crypto::{Decryptor, salted_password_video_key, split_moq_salt_prefix};
use lumina_moq::{
    DEFAULT_NAMESPACE, DEFAULT_RELAY_PORT, client_tls_trust_der, relay_url_for_host,
    run_moq_subscriber,
};
use lumina_transport::quic::{ControlStream, QuicClient, QuicConfig, QuicConnection};
use lumina_transport::tls;
use parking_lot::Mutex;
use tokio::sync::mpsc;

use crate::transport_registry::{NativeTransportKind, TransportLease};
#[cfg(feature = "software-decode")]
use crate::viewer_pump;
use crate::{ENGINE, EncodedPacketCallback, LuminaEncodedPacket, LuminaFfiError, MetricsCallback};

#[cfg(test)]
pub(crate) fn clear_moq_flag() {
    let mut state = ENGINE.lock();
    state.moq_active = false;
    state.moq_packet_rx = None;
    if let Some(lease) = state.transport_leases.remove(&NativeTransportKind::Moq) {
        let _ = state.transport_registry.close(&lease);
    }
}

/// The single-consumer MoQ packet receiver. An async-aware lock: the consumer
/// holds it across the bounded receive below.
pub(crate) type MoqPacketReceiver = Arc<tokio::sync::Mutex<mpsc::Receiver<VideoPacket>>>;

/// Receive one packet while the owning transport remains live. The bounded
/// timeout lets disconnect/replacement invalidate the lease without relying on
/// a process-global cancellation channel that could stop another session.
async fn recv_current_packet(
    packet_rx: &MoqPacketReceiver,
    transport: &TransportLease,
) -> Option<VideoPacket> {
    loop {
        if !crate::engine::transport_is_current(transport) {
            return None;
        }
        let received = {
            let mut guard = packet_rx.lock().await;
            tokio::time::timeout(std::time::Duration::from_millis(100), guard.recv()).await
        };
        match received {
            Ok(Some(packet)) if crate::engine::transport_is_current(transport) => {
                return Some(packet);
            }
            Ok(Some(_)) => return None,
            Ok(None) => return None,
            Err(_) => continue,
        }
    }
}

/// MoQT video + QUIC control (viewer opens control only; media arrives through MoQ).
/// Connect an explicitly owned MoQ session without selecting a different
/// registry entry as the legacy active session.
pub(crate) fn connect_moq_viewer_for(
    guard: crate::session_api::ConnectGuard,
    runtime: Arc<tokio::runtime::Runtime>,
    deadline: tokio::time::Instant,
) -> Result<(), LuminaFfiError> {
    let (session_id, host_addr, cert_path, negotiated_caps, moq_credential) = {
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
                    session.viewer_credential.clone().unwrap_or_default(),
                ))
            })
            .ok_or(LuminaFfiError::NotInitialized)??
    };

    let relay_url = relay_url_for_host(host_addr.ip(), DEFAULT_RELAY_PORT)
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let cert = tls::load_certificate(&cert_path).map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let tls = client_tls_trust_der(&cert).map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let bind = QuicConfig::client_for(host_addr).bind_addr;
    let stream_config = StreamConfigPayload {
        max_width: negotiated_caps.max_width,
        max_height: negotiated_caps.max_height,
        bitrate_kbps: negotiated_caps.bitrate_kbps,
        max_fps: negotiated_caps.max_fps,
        color_space: negotiated_caps.color_space,
    };
    let (quic_connection, control_stream) =
        runtime.block_on(crate::session_api::connection_step(
            deadline,
            || {
                !ENGINE
                    .lock()
                    .session_is_current(&guard.session, guard.disconnect_epoch)
            },
            async {
                open_moq_control(host_addr, cert.as_ref(), &moq_credential, &stream_config).await
            },
        ))?;
    let latency_ms = quic_connection.rtt_ms();

    // Only after the host authenticated do we start the keying/subscriber side
    // of the media path.
    let (packet_tx, packet_rx) = moq_packet_channel(runtime.handle(), moq_credential);
    let packet_rx: MoqPacketReceiver = Arc::new(tokio::sync::Mutex::new(packet_rx));

    let relay_url_spawn = relay_url.clone();
    runtime.spawn(async move {
        if let Err(e) =
            run_moq_subscriber(relay_url_spawn, bind, tls, DEFAULT_NAMESPACE, packet_tx).await
        {
            tracing::warn!("MOQ subscriber ended: {e}");
        }
    });

    let (control_sender, control_receiver) = control_stream.into_split()?;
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
            session.displays.clear();
            session.latency_ms = latency_ms;
            // No eager decryptor for MoQ: the AEAD key depends on the
            // per-publish-session salt announced inside the packet stream,
            // so the keying stage above owns decryption instead.
            session.decryptor = None;
            session.moq_active = true;
            let control_transport = session
                .install_transport(&guard.session, NativeTransportKind::Moq)
                .ok_or(LuminaFfiError::ConnectionFailed)?;
            session.control_transport = Some(control_transport);
            session.connection = lumina_core::viewer_lifecycle::ConnectionPhase::Connected;
            Ok::<(), LuminaFfiError>(())
        })
        .ok_or(LuminaFfiError::ConnectionFailed)??;
    guard.complete();
    tracing::info!(
        "MOQ viewer: video via {} control via QUIC {}",
        relay_url,
        host_addr
    );
    Ok(())
}

async fn open_moq_control(
    host_addr: SocketAddr,
    cert_der: &[u8],
    credential: &[u8],
    stream_config: &StreamConfigPayload,
) -> Result<(QuicConnection, ControlStream), LuminaFfiError> {
    let client = QuicClient::with_trusted_cert(
        QuicConfig::client_for(host_addr),
        &cert_der.to_vec().into(),
    )?;
    let quic_connection = client.connect(host_addr).await?;
    let mut control_stream = quic_connection.open_control_stream().await?;
    let host_pin = lumina_transport::HostPin::new(cert_der.to_vec())?;
    lumina_transport::client_handshake_pinned(
        &mut control_stream,
        &quic_connection,
        credential,
        &host_pin,
    )
    .await?;
    control_stream
        .send_message(&ControlMessage::stream_config(stream_config))
        .await
        .map_err(|_| LuminaFfiError::Transport)?;
    Ok((quic_connection, control_stream))
}

fn moq_packet_channel(
    runtime: &tokio::runtime::Handle,
    credential: Vec<u8>,
) -> (mpsc::Sender<VideoPacket>, mpsc::Receiver<VideoPacket>) {
    let (source, incoming) = mpsc::channel(32);
    if credential.is_empty() {
        return (source, incoming);
    }
    let (output, verified) = mpsc::channel(32);
    runtime.spawn(run_moq_keying_stage(incoming, output, credential));
    (source, verified)
}

/// Lazily-keyed MoQ AEAD state.
///
/// The publisher seals video under a per-publish-session key derived from the
/// shared credential plus a random salt announced on every encrypted payload.
/// The salt (hence the key) is unknown until the first packet arrives, so the
/// [`Decryptor`] is constructed on demand:
///
/// * a payload carrying the salt marker keys (or re-keys, after a publisher
///   restart) the session;
/// * an unmarked payload is rejected; no unsalted legacy fallback is accepted.
struct MoqKeying {
    credential: Vec<u8>,
    decryptor: Option<Decryptor>,
    salt: Option<[u8; 32]>,
}

impl MoqKeying {
    fn new(credential: Vec<u8>) -> Self {
        Self {
            credential,
            decryptor: None,
            salt: None,
        }
    }

    /// Decrypt one encrypted MoQ payload, deriving or rotating the key as the
    /// announced salt demands. `None` means drop the packet.
    fn decrypt(&mut self, packet: &VideoPacket) -> Option<Vec<u8>> {
        let (salt, _) = split_moq_salt_prefix(&packet.payload)?;
        if self.salt.as_ref() != Some(salt) {
            self.salt = Some(*salt);
            self.decryptor = Some(Decryptor::new(&salted_password_video_key(
                &self.credential,
                salt,
            )));
        }
        lumina_crypto::decrypt_video_packet_unordered(
            self.decryptor.as_ref()?,
            packet,
            lumina_crypto::MOQ_SALT_PREFIX_LEN,
        )
        .ok()
    }
}

/// Decryption seam between the MoQ subscriber and the packet pumps. Owns the
/// [`MoqKeying`] state, clears the `encrypted` flag, and forwards plaintext
/// packets in arrival order. Undecryptable packets are dropped; the pumps'
/// keyframe gating recovers the stream at the next keyframe.
async fn run_moq_keying_stage(
    mut packet_rx: mpsc::Receiver<VideoPacket>,
    keyed_tx: mpsc::Sender<VideoPacket>,
    credential: Vec<u8>,
) {
    let mut keying = MoqKeying::new(credential);
    while let Some(mut packet) = packet_rx.recv().await {
        if !packet.encrypted {
            continue;
        }
        if packet.encrypted {
            match keying.decrypt(&packet) {
                Some(plaintext) => {
                    packet.payload = plaintext;
                    packet.encrypted = false;
                }
                None => continue,
            }
        }
        if keyed_tx.send(packet).await.is_err() {
            break;
        }
    }
}

fn admit_pump_packet(packet: &mut VideoPacket, decryptor: Option<&Mutex<Decryptor>>) -> bool {
    match decryptor {
        // A negotiated key makes authentication mandatory before callback or decoder admission.
        Some(decryptor) => crate::viewer_pump::maybe_decrypt_packet(packet, decryptor),
        // MoQ's prior keying stage already authenticates and marks plaintext.
        None => !packet.encrypted,
    }
}

pub(crate) fn spawn_moq_encoded_packet_pump(
    packet_rx: MoqPacketReceiver,
    transport: TransportLease,
    decryptor: Option<Arc<Mutex<Decryptor>>>,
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

    crate::pump_guard::spawn_pump(
        "moq-encoded-receive",
        Some(receive_transport.clone()),
        move || {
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
                    if !admit_pump_packet(&mut packet, receive_decryptor.as_deref()) {
                        needs_keyframe = true;
                        continue;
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
        },
    );

    crate::pump_guard::spawn_pump("moq-encoded-delivery", Some(transport.clone()), move || {
        let mut sampler = StreamMetricsSampler::new(0.0);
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
            let Some(current_latency) = ENGINE.lock().viewer_latency_ms(&transport.session())
            else {
                break;
            };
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
    packet_rx: MoqPacketReceiver,
    transport: TransportLease,
    decryptor: Option<Arc<Mutex<Decryptor>>>,
    negotiated_codec: lumina_core::capabilities::VideoCodec,
    frame_callback: Arc<dyn crate::FrameCallback>,
    metrics_callback: Option<Arc<dyn MetricsCallback>>,
) {
    #[cfg(feature = "software-decode")]
    {
        use lumina_decode::VideoDecoder;
        crate::pump_guard::spawn_pump("moq-video-decode", Some(transport.clone()), move || {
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
                    if !admit_pump_packet(&mut packet, decryptor.as_deref()) {
                        continue;
                    }
                    let _ = viewer_pump::process_video_packet(
                        &mut packet,
                        None,
                        &mut decoder,
                        &frame_callback,
                        metrics_callback.as_ref(),
                        &mut pump_state,
                        None,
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
        );
        tracing::warn!("MOQ frame pump requires software-decode feature");
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::engine::SessionLease;
    use lumina_crypto::{
        Encryptor, encrypt_video_packet, moq_salt_prefix, random_session_salt,
        salted_password_video_key,
    };

    struct PacketProbe(std::sync::mpsc::Sender<LuminaEncodedPacket>);
    impl EncodedPacketCallback for PacketProbe {
        fn on_packet(&self, packet: LuminaEncodedPacket) {
            let _ = self.0.send(packet);
        }
    }

    #[test]
    fn encoded_pump_with_negotiated_key_rejects_plaintext_before_callback() {
        let (session, transport) = {
            let mut registry = ENGINE.lock();
            let session = registry.create_session();
            let transport = registry
                .install_transport(&session, NativeTransportKind::Moq)
                .unwrap();
            (session, transport)
        };
        struct Retire(SessionLease);
        impl Drop for Retire {
            fn drop(&mut self) {
                ENGINE.lock().close_session(&self.0);
            }
        }
        let _retire = Retire(session);
        let (tx, rx) = mpsc::channel(4);
        let (probe, delivered) = std::sync::mpsc::channel();
        let key = [3; 32];
        spawn_moq_encoded_packet_pump(
            Arc::new(tokio::sync::Mutex::new(rx)),
            transport,
            Some(Arc::new(Mutex::new(Decryptor::new(&key)))),
            None,
            Arc::new(PacketProbe(probe)),
        );
        tx.blocking_send(VideoPacket {
            timestamp_us: 1,
            width: 64,
            height: 64,
            keyframe: true,
            encrypted: false,
            payload: vec![9],
        })
        .unwrap();
        let mut authentic = VideoPacket {
            timestamp_us: 2,
            width: 64,
            height: 64,
            keyframe: true,
            encrypted: false,
            payload: vec![7],
        };
        encrypt_video_packet(&mut Encryptor::new(&key), &mut authentic, &[]).unwrap();
        tx.blocking_send(authentic).unwrap();
        drop(tx);
        let packet = delivered
            .recv_timeout(std::time::Duration::from_secs(2))
            .expect("the authentic frame must still reach the callback");
        assert_eq!(
            packet.payload,
            [7],
            "the actual pump must not publish the plaintext downgrade"
        );
        assert!(
            delivered
                .recv_timeout(std::time::Duration::from_millis(100))
                .is_err()
        );
    }

    fn seal(credential: &[u8], salt: Option<&[u8; 32]>, plaintext: &[u8]) -> VideoPacket {
        let key = match salt {
            Some(salt) => salted_password_video_key(credential, salt),
            None => lumina_crypto::password_video_key(credential),
        };
        let mut encryptor = Encryptor::new(&key);
        let mut packet = VideoPacket {
            timestamp_us: 1,
            width: 64,
            height: 64,
            keyframe: true,
            encrypted: false,
            payload: plaintext.to_vec(),
        };
        let prefix = salt
            .map(moq_salt_prefix)
            .map(|prefix| prefix.to_vec())
            .unwrap_or_default();
        encrypt_video_packet(&mut encryptor, &mut packet, &prefix).unwrap();
        packet
    }

    #[tokio::test]
    async fn credentialed_packet_channel_drops_plaintext_and_verifies_sealed_keyframe() {
        let runtime = tokio::runtime::Handle::current();
        let credential = b"device-password".to_vec();
        let salt = random_session_salt().unwrap();
        let (source, mut verified) = moq_packet_channel(&runtime, credential.clone());
        source
            .send(VideoPacket {
                timestamp_us: 0,
                width: 64,
                height: 64,
                keyframe: true,
                encrypted: false,
                payload: b"plaintext-sentinel".to_vec(),
            })
            .await
            .unwrap();
        source
            .send(seal(&credential, Some(&salt), b"authentic-keyframe"))
            .await
            .unwrap();
        drop(source);

        let packet = tokio::time::timeout(std::time::Duration::from_secs(2), verified.recv())
            .await
            .expect("keying stage must answer")
            .expect("sealed keyframe must be authenticated");
        assert_eq!(packet.payload, b"authentic-keyframe");
        assert!(!packet.encrypted);
        assert!(verified.recv().await.is_none());
    }

    #[tokio::test]
    async fn open_moq_control_authenticates_first_control_and_sends_stream_config() {
        let server = lumina_transport::quic::QuicServer::new(QuicConfig {
            bind_addr: "127.0.0.1:0".parse().unwrap(),
            ..QuicConfig::default()
        })
        .unwrap();
        let host_addr = server.local_addr().unwrap();
        let cert = server.identity().cert();
        let identity = lumina_transport::HostIdentity::new(server.identity()).unwrap();
        let credential = b"moq-control-fixture-credential".to_vec();
        let stream_config = StreamConfigPayload {
            max_width: 1280,
            max_height: 720,
            bitrate_kbps: 2_500,
            max_fps: 30,
            color_space: "SRGB".into(),
        };

        let server_task = async {
            let connection = server.accept().await.unwrap();
            let mut control = connection.accept_control_stream().await.unwrap();
            lumina_transport::server_handshake_quic(
                &mut control,
                &connection,
                &[("moq-viewer".into(), credential.clone())],
                &identity,
            )
            .await
            .unwrap();
            let message = control.recv_message().await.unwrap();
            message.parse_stream_config().unwrap()
        };
        let client_task = open_moq_control(host_addr, cert.as_ref(), &credential, &stream_config);
        let (received, established) =
            tokio::time::timeout(std::time::Duration::from_secs(3), async move {
                tokio::join!(server_task, client_task)
            })
            .await
            .expect("loopback control setup must complete within three seconds");
        let (_connection, _control) = established.unwrap();
        assert_eq!(received, stream_config);
    }

    #[test]
    fn salted_payload_round_trips_through_keying() {
        let credential = b"device-password".to_vec();
        let salt = random_session_salt().unwrap();
        let payload = seal(&credential, Some(&salt), b"keyframe-bytes");
        let mut keying = MoqKeying::new(credential);
        assert_eq!(keying.decrypt(&payload).unwrap(), b"keyframe-bytes");
    }

    #[test]
    fn legacy_unsalted_payload_is_rejected() {
        let credential = b"device-password".to_vec();
        let payload = seal(&credential, None, b"legacy-frame");
        let mut keying = MoqKeying::new(credential);
        assert!(keying.decrypt(&payload).is_none());
    }

    #[test]
    fn publisher_restart_rekeys_on_new_salt() {
        let credential = b"device-password".to_vec();
        let salt_a = random_session_salt().unwrap();
        let salt_b = random_session_salt().unwrap();
        let mut keying = MoqKeying::new(credential.clone());

        // Two publish sessions, same credential, identical plaintext: the
        // wire payloads differ because the keys differ...
        let from_a = seal(&credential, Some(&salt_a), b"same-frame");
        let from_b = seal(&credential, Some(&salt_b), b"same-frame");
        assert_ne!(from_a.payload, from_b.payload);
        // ...and the keying stage decrypts both back-to-back by re-keying.
        assert_eq!(keying.decrypt(&from_a).unwrap(), b"same-frame");
        assert_eq!(keying.decrypt(&from_b).unwrap(), b"same-frame");
    }

    #[test]
    fn wrong_credential_drops_packets() {
        let payload = seal(
            b"device-password",
            Some(&random_session_salt().unwrap()),
            b"x",
        );
        let mut keying = MoqKeying::new(b"not-the-password".to_vec());
        assert!(keying.decrypt(&payload).is_none());
    }
}
