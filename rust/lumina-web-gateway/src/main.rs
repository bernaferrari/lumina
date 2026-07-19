use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use base64::{engine::general_purpose::STANDARD, Engine as _};
use clap::Parser;
use futures_util::{SinkExt, StreamExt};
use lumina_core::control::{
    ClipboardPayload, ControlMessage, MSG_AUDIO_FRAME, MSG_CLIPBOARD, MSG_COLLAB_CURSOR,
    MSG_COLLAB_PARTICIPANT, MSG_DISPLAY_LIST, MSG_FILE_ACK, MSG_FILE_CHUNK, MSG_FILE_START,
};
use lumina_crypto::{decrypt_video_payload, Decryptor, LABEL_VIDEO_S2C};
use lumina_encode::{pcm_i16_to_le_bytes, AudioDecoder};
use lumina_transport::latest::LatestSlot;
use lumina_transport::quic::{QuicClient, QuicConfig};
use lumina_transport::tls;
use lumina_transport::client_handshake;
use parking_lot::Mutex as ParkingMutex;
use serde::Serialize;
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::Mutex;
use tokio_tungstenite::accept_async;
use tokio_tungstenite::tungstenite::Message;
use tracing::{info, warn};
use tracing_subscriber::EnvFilter;

#[derive(Parser, Debug)]
#[command(name = "lumina-web-gateway", about = "Bridge LuminaFlex QUIC hosts to browser WebSockets")]
struct Args {
    #[arg(long, default_value = "127.0.0.1:4433")]
    host: SocketAddr,

    #[arg(long, default_value = "config/host-cert.der")]
    cert: PathBuf,

    #[arg(long, default_value = "0.0.0.0:8090")]
    ws_bind: SocketAddr,

    /// Shared device password / access code for the native X25519 E2EE handshake
    /// with the host. When set, the gateway completes `client_handshake` so the
    /// host uses forward-secret video keys; the gateway decrypts frames before
    /// shipping them to the browser (gateway is a trusted local bridge).
    #[arg(long, env = "LUMINA_DEVICE_PASSWORD")]
    device_password: Option<String>,
}

#[derive(Serialize)]
struct GatewayEvent<'a> {
    #[serde(rename = "type")]
    event_type: &'a str,
    #[serde(flatten)]
    data: serde_json::Value,
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    let _ = rustls::crypto::ring::default_provider().install_default();
    tracing_subscriber::fmt()
        .with_env_filter(EnvFilter::from_default_env().add_directive("lumina=info".parse()?))
        .init();

    let args = Args::parse();
    let host_cert_der = std::fs::read(&args.cert)?;
    let host_cert = tls::load_certificate(&args.cert)?;
    let host_cert_b64 = STANDARD.encode(&host_cert_der);
    let client = Arc::new(QuicClient::with_trusted_cert(
        QuicConfig {
            bind_addr: "0.0.0.0:0".parse()?,
            ..Default::default()
        },
        &host_cert,
    )?);

    let listener = TcpListener::bind(args.ws_bind).await?;
    info!(
        "web gateway listening on ws://{} (QUIC host {})",
        args.ws_bind, args.host
    );
    // Cap concurrent WS bridges to bound memory/ FDs under connection flood.
    let max_conns = Arc::new(tokio::sync::Semaphore::new(64));
    loop {
        let (stream, peer) = listener.accept().await?;
        let permit = max_conns.clone().acquire_owned().await?;
        let client = Arc::clone(&client);
        let host = args.host;
        let cert_b64 = host_cert_b64.clone();
        let device_password = args.device_password.clone();
        tokio::spawn(async move {
            let _permit = permit;
            if let Err(error) =
                handle_client(stream, peer, client, host, cert_b64, device_password).await
            {
                warn!("web client {peer} ended: {error}");
            }
        });
    }
}

async fn handle_client(
    stream: TcpStream,
    peer: SocketAddr,
    client: Arc<QuicClient>,
    host: SocketAddr,
    host_cert_b64: String,
    device_password: Option<String>,
) -> anyhow::Result<()> {
    let ws = accept_async(stream).await?;
    let (sink, mut source) = ws.split();
    let sink = Arc::new(Mutex::new(sink));

    let credential = device_password.unwrap_or_default();
    let has_device_password = !credential.is_empty();
    let e2ee_mode = if has_device_password {
        "gateway-native-fs"
    } else {
        // Browser must derive password_video_key; only confidential if the user
        // supplies a non-empty device password. Empty IKM is NOT e2ee.
        "password-browser"
    };

    send_json(
        &sink,
        GatewayEvent {
            event_type: "gateway_ready",
            data: serde_json::json!({
                "host": host.to_string(),
                // Only claim E2EE when the gateway holds a real device password
                // for native FS, or when the browser will derive a non-empty key.
                // Empty-password password_video_key is publicly derivable — not e2ee.
                "e2ee": has_device_password,
                "e2ee_mode": e2ee_mode,
                "host_cert_b64": host_cert_b64,
            }),
        },
    )
    .await?;

    info!("browser connected from {peer}, opening QUIC session to {host}");
    let connection = client.connect(host).await?;
    let rtt_ms = connection.rtt_ms();

    // Host opens video bi-stream first, then control — accept in the same order.
    let mut video = connection.accept_video_stream().await?;
    let mut control_stream = connection.accept_control_stream().await?;

    // Immediate native X25519 handshake (host waits ≤3s for ClientHello).
    let mut video_decryptor = if !credential.is_empty() {
        info!("running native client_handshake with host (forward-secret video path)");
        let secret = client_handshake(&mut control_stream, credential.as_bytes()).await?;
        Some(ParkingMutex::new(Decryptor::new(&secret.key(LABEL_VIDEO_S2C))))
    } else {
        info!("no --device-password: host will use password-derived video E2EE; browser decrypts");
        None
    };

    let control = Arc::new(Mutex::new(control_stream));

    send_json(
        &sink,
        GatewayEvent {
            event_type: "connected",
            data: serde_json::json!({
                "rtt_ms": rtt_ms,
                "e2ee_mode": e2ee_mode,
            }),
        },
    )
    .await?;

    let latest_video = Arc::new(LatestSlot::<Vec<u8>>::new());
    let frame_count = Arc::new(AtomicU64::new(0));
    let byte_count = Arc::new(AtomicU64::new(0));
    let started = Instant::now();

    let recv_slot = Arc::clone(&latest_video);
    let frames_counter = Arc::clone(&frame_count);
    let bytes_counter = Arc::clone(&byte_count);
    let video_recv_task = tokio::spawn(async move {
        loop {
            let mut packet = match video.recv_packet().await {
                Ok(packet) => packet,
                Err(error) => {
                    warn!("video stream closed: {error}");
                    break;
                }
            };
            if let Some(dec) = video_decryptor.as_mut() {
                if packet.encrypted {
                    match decrypt_video_payload(&mut dec.lock(), &packet.payload) {
                        Ok(plain) => {
                            packet.payload = plain;
                            packet.encrypted = false;
                        }
                        Err(error) => {
                            warn!("video decrypt failed: {error}");
                            continue;
                        }
                    }
                }
            }
            frames_counter.fetch_add(1, Ordering::Relaxed);
            bytes_counter.fetch_add(
                u64::try_from(packet.payload.len()).unwrap_or(u64::MAX),
                Ordering::Relaxed,
            );
            recv_slot.publish(packet.encode());
        }
    });

    let video_sink = Arc::clone(&sink);
    let send_slot = Arc::clone(&latest_video);
    let video_send_task = tokio::spawn(async move {
        loop {
            let encoded = send_slot.wait_take();
            let mut guard = video_sink.lock().await;
            if guard.send(Message::Binary(encoded.into())).await.is_err() {
                break;
            }
        }
    });

    let control_sink = Arc::clone(&sink);
    let control_recv = Arc::clone(&control);
    let audio_decoder = Arc::new(parking_lot::Mutex::new(None::<AudioDecoder>));
    let control_task = tokio::spawn(async move {
        loop {
            let message = {
                let mut guard = control_recv.lock().await;
                match guard.recv_message().await {
                    Ok(message) => message,
                    Err(error) => {
                        warn!("control stream closed: {error}");
                        break;
                    }
                }
            };
            let event = match message.kind {
                MSG_CLIPBOARD => serde_json::from_slice::<ClipboardPayload>(&message.payload)
                    .ok()
                    .map(|payload| {
                        (
                            "clipboard",
                            serde_json::json!({
                                "text": payload.text,
                                "mime_type": payload.mime_type,
                                "image_b64": payload.image_base64,
                            }),
                        )
                    }),
                MSG_DISPLAY_LIST => message
                    .parse_display_list()
                    .ok()
                    .map(|displays| ("displays", serde_json::to_value(displays).unwrap_or_default())),
                MSG_COLLAB_CURSOR => message
                    .parse_collab_cursor()
                    .ok()
                    .map(|cursor| ("collab_cursor", serde_json::to_value(cursor).unwrap_or_default())),
                MSG_COLLAB_PARTICIPANT => message
                    .parse_collab_participant()
                    .ok()
                    .map(|participant| {
                        (
                            "collab_participant",
                            serde_json::to_value(participant).unwrap_or_default(),
                        )
                    }),
                MSG_FILE_START => message
                    .parse_file_start()
                    .ok()
                    .map(|start| ("file_start", serde_json::to_value(start).unwrap_or_default())),
                MSG_FILE_CHUNK => message
                    .parse_file_chunk()
                    .ok()
                    .map(|(transfer_id, offset, eof, data)| {
                        (
                            "file_chunk",
                            serde_json::json!({
                                "transfer_id": transfer_id,
                                "offset": offset,
                                "eof": eof,
                                "data_b64": STANDARD.encode(data),
                            }),
                        )
                    }),
                MSG_FILE_ACK => message
                    .parse_file_ack()
                    .ok()
                    .map(|ack| ("file_ack", serde_json::to_value(ack).unwrap_or_default())),
                MSG_AUDIO_FRAME => message.parse_audio_frame().ok().and_then(|payload| {
                    let mut guard = audio_decoder.lock();
                    let needs_new = guard
                        .as_ref()
                        .map(|decoder| {
                            decoder.sample_rate() != payload.sample_rate
                                || decoder.channels() != payload.channels
                        })
                        .unwrap_or(true);
                    if needs_new {
                        *guard = AudioDecoder::new(payload.sample_rate, payload.channels).ok();
                    }
                    let decoder = guard.as_mut()?;
                    let pcm = decoder.decode(&payload.samples).ok()?;
                    if pcm.is_empty() {
                        return None;
                    }
                    Some((
                        "audio_pcm",
                        serde_json::json!({
                            "timestamp_us": payload.timestamp_us,
                            "sample_rate": payload.sample_rate,
                            "channels": payload.channels,
                            "pcm_b64": STANDARD.encode(pcm_i16_to_le_bytes(&pcm)),
                        }),
                    ))
                }),
                _ => None,
            };
            if let Some((event_type, data)) = event {
                let _ = send_json(
                    &control_sink,
                    GatewayEvent {
                        event_type,
                        data,
                    },
                )
                .await;
            }
        }
    });

    let metrics_sink = Arc::clone(&sink);
    let metrics_task = tokio::spawn(async move {
        loop {
            tokio::time::sleep(Duration::from_secs(1)).await;
            let elapsed_ms = started.elapsed().as_millis().max(1) as f64;
            let frames = frame_count.load(Ordering::Relaxed);
            let bytes = byte_count.load(Ordering::Relaxed);
            let fps = frames as f64 * 1000.0 / elapsed_ms;
            let mbps = bytes as f64 * 8.0 / elapsed_ms / 1000.0;
            let _ = send_json(
                &metrics_sink,
                GatewayEvent {
                    event_type: "metrics",
                    data: serde_json::json!({
                        "fps": (fps * 10.0).round() / 10.0,
                        "bitrate_mbps": (mbps * 100.0).round() / 100.0,
                        "latency_ms": rtt_ms,
                    }),
                },
            )
            .await;
        }
    });

    while let Some(message) = source.next().await {
        match message? {
            Message::Text(text) => {
                let control_msg = ControlMessage::input(&text);
                let mut guard = control.lock().await;
                guard.send_message(&control_msg).await?;
            }
            Message::Binary(data) => {
                let control_msg = ControlMessage::decode(&data)?;
                let mut guard = control.lock().await;
                guard.send_message(&control_msg).await?;
            }
            Message::Close(_) => break,
            _ => {}
        }
    }

    video_recv_task.abort();
    video_send_task.abort();
    control_task.abort();
    metrics_task.abort();
    Ok(())
}

async fn send_json<T: Serialize>(
    sink: &Arc<Mutex<impl SinkExt<Message, Error = tokio_tungstenite::tungstenite::Error> + Unpin>>,
    event: T,
) -> anyhow::Result<()> {
    let payload = serde_json::to_string(&event)?;
    let mut guard = sink.lock().await;
    guard.send(Message::Text(payload.into())).await?;
    Ok(())
}