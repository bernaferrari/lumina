//! MoQT viewer (cloudflare/moq-rs) — subscribe to `lumina`/`video`, feed encoded frame pump.

use std::net::{IpAddr, SocketAddr};
use std::sync::Arc;
use std::thread;

use lumina_core::capabilities::TransportKind;
use lumina_core::protocol::VideoPacket;
use lumina_core::session::SessionState;
use lumina_moq::{
    client_tls_trust_host_cert, relay_url_for_host, run_moq_subscriber, DEFAULT_NAMESPACE,
    DEFAULT_RELAY_PORT,
};
use parking_lot::Mutex;
use tokio::sync::mpsc;

use crate::{
    viewer_pump, EncodedPacketCallback, LuminaDisplay, LuminaEncodedPacket, LuminaFfiError,
    LuminaStreamMetrics, MetricsCallback, ENGINE,
};


pub(crate) fn clear_moq_flag() {
    let mut state = ENGINE.lock();
    state.moq_active = false;
    state.moq_packet_rx = None;
}

/// Connect MoQT subscriber to `https://<host-ip>:4443/` (host must run `moq-relay-ietf` or publisher relay).
pub fn connect_moq_viewer() -> Result<(), LuminaFfiError> {
    let (session_id, host_addr, cert_path) = {
        let state = ENGINE.lock();
        if state.connected {
            return Err(LuminaFfiError::AlreadyConnected);
        }
        if state.negotiated_caps.transport != TransportKind::Moq {
            return Err(LuminaFfiError::Transport);
        }
        let session_id = state
            .session_id
            .clone()
            .ok_or(LuminaFfiError::NotInitialized)?;
        let host_addr = state.host_addr.ok_or(LuminaFfiError::NotInitialized)?;
        (session_id, host_addr, state.cert_path.clone())
    };

    let relay_url = relay_url_for_host(host_addr.ip(), DEFAULT_RELAY_PORT)
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let tls = client_tls_trust_host_cert(&cert_path)
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let bind: SocketAddr = SocketAddr::new(IpAddr::V4(std::net::Ipv4Addr::UNSPECIFIED), 0);

    let runtime = Arc::new(
        tokio::runtime::Runtime::new().map_err(|_| LuminaFfiError::ConnectionFailed)?,
    );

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

    let mut state = ENGINE.lock();
    state
        .session_manager
        .set_state(&session_id, SessionState::Connected)
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    state.runtime = Some(runtime);
    state.video_stream = None;
    state.control_stream = None;
    state.quic_connection = None;
    state.moq_packet_rx = Some(packet_rx);
    state.displays = vec![LuminaDisplay {
        index: 0,
        width: 1920,
        height: 1080,
        name: "Primary".to_string(),
        primary: true,
    }];
    state.latency_ms = 0.0;
    state.decryptor = None;
    state.moq_active = true;
    state.connected = true;
    tracing::info!("MOQ (moq-transport) viewer session to {}", host_addr.ip());
    Ok(())
}

pub(crate) fn spawn_moq_encoded_packet_pump(
    packet_rx: Arc<Mutex<mpsc::Receiver<VideoPacket>>>,
    latency_ms: f64,
    metrics_callback: Option<Arc<dyn MetricsCallback>>,
    callback: Arc<dyn EncodedPacketCallback>,
) {
    use lumina_transport::latest::LatestSlot;
    use lumina_transport::StreamMetricsSampler;

    let latest = Arc::new(LatestSlot::new());
    let latest_reader = latest.clone();

    thread::spawn(move || {
        let Ok(runtime) = tokio::runtime::Runtime::new() else {
            return;
        };
        runtime.block_on(async move {
            loop {
                let packet = {
                    let mut guard = packet_rx.lock();
                    guard.recv().await
                };
                let Some(packet) = packet else {
                    break;
                };
                if packet.encrypted {
                    continue;
                }
                latest.publish(packet);
            }
        });
    });

    thread::spawn(move || {
        let mut sampler = StreamMetricsSampler::new(latency_ms);
        let mut last_timestamp = 0u64;
        loop {
            let packet = latest_reader.wait_take();
            if packet.timestamp_us <= last_timestamp {
                continue;
            }
            last_timestamp = packet.timestamp_us;
            sampler.set_latency_ms(ENGINE.lock().latency_ms);
            sampler.record_frame(packet.timestamp_us, packet.payload.len());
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
                metrics_callback.on_metrics(LuminaStreamMetrics {
                    latency_ms: snapshot.latency_ms,
                    fps: snapshot.fps,
                    bitrate_kbps: snapshot.bitrate_kbps,
                    packet_loss: snapshot.packet_loss,
                    jitter_ms: snapshot.jitter_ms,
                });
            }
        }
    });
}

pub(crate) fn spawn_moq_frame_pump(
    packet_rx: Arc<Mutex<mpsc::Receiver<VideoPacket>>>,
    frame_callback: Arc<dyn crate::FrameCallback>,
    metrics_callback: Option<Arc<dyn MetricsCallback>>,
    latency_ms: f64,
) {
    #[cfg(any(feature = "software-decode", feature = "mobile-vpx-decode"))]
    {
        use lumina_decode::VideoDecoder;
        let negotiated_codec = ENGINE.lock().negotiated_caps.video_codec;
        thread::spawn(move || {
            let Ok(runtime) = tokio::runtime::Runtime::new() else {
                return;
            };
            let Ok(mut decoder) = VideoDecoder::try_new(negotiated_codec) else {
                tracing::error!("MOQ: failed to create {:?} decoder", negotiated_codec);
                return;
            };
            let mut pump_state = viewer_pump::DecodePumpState::new();
            runtime.block_on(async move {
                loop {
                    let packet = {
                        let mut guard = packet_rx.lock();
                        guard.recv().await
                    };
                    let Some(mut packet) = packet else {
                        break;
                    };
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
    #[cfg(not(any(feature = "software-decode", feature = "mobile-vpx-decode")))]
    {
        let _ = (packet_rx, frame_callback, metrics_callback, latency_ms);
        tracing::warn!("MOQ frame pump requires software-decode feature");
    }
}