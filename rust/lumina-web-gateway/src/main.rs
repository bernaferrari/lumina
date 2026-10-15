mod pairing;
use pairing::read_pairing_profile;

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
use lumina_crypto::{decrypt_video_packet, Decryptor, LABEL_VIDEO_S2C};
use lumina_encode::{pcm_i16_to_le_bytes, AudioDecoder};
use lumina_transport::client_handshake;
use lumina_transport::latest::accept_encoded_frame;
use lumina_transport::quic::{QuicClient, QuicConfig};
use parking_lot::Mutex as ParkingMutex;
use serde::{Deserialize, Serialize};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{mpsc, Mutex};
use tokio_tungstenite::accept_hdr_async;
use tokio_tungstenite::tungstenite::handshake::server::{ErrorResponse, Request, Response};
use tokio_tungstenite::tungstenite::Message;
use tracing::{info, warn};
use tracing_subscriber::EnvFilter;

#[derive(Parser)]
#[command(
    name = "lumina-web-gateway",
    about = "Bridge Lumina QUIC hosts to browser WebSockets"
)]
struct Args {
    /// Private pairing profile exported by the host. Its certificate and
    /// independently enrolled credential authenticate this local bridge.
    #[arg(long)]
    pairing_file: PathBuf,

    #[arg(long, default_value = "127.0.0.1:8090")]
    ws_bind: SocketAddr,

    /// Browser origins allowed to open the gateway. Loopback HTTP(S) origins
    /// are always allowed; add deployed web-app origins explicitly.
    #[arg(long, value_delimiter = ',', env = "LUMINA_GATEWAY_ALLOWED_ORIGINS")]
    allowed_origin: Vec<String>,

    /// Required for any non-loopback bind. The browser sends it as the first
    /// WebSocket message, before the gateway opens a host session.
    #[arg(long, env = "LUMINA_GATEWAY_ACCESS_TOKEN")]
    access_token: Option<String>,
}

/// Aborts every spawned bridge task for one browser session when it goes out
/// of scope. Without this, any early `?` return between the spawns and the
/// explicit shutdown at the end of [`handle_client`] would leak the video,
/// control and metrics tasks (the metrics task in particular would keep
/// running forever once its sends started failing).
struct BridgeGuard {
    tasks: Vec<tokio::task::JoinHandle<()>>,
}

impl Drop for BridgeGuard {
    fn drop(&mut self) {
        for task in &self.tasks {
            task.abort();
        }
    }
}

#[derive(Serialize)]
struct GatewayEvent<'a> {
    #[serde(rename = "type")]
    event_type: &'a str,
    #[serde(flatten)]
    data: serde_json::Value,
}

#[derive(Deserialize)]
struct GatewayAuth {
    #[serde(rename = "type")]
    event_type: String,
    token: String,
}

#[derive(Clone)]
struct GatewayContext {
    client: Arc<QuicClient>,
    host: SocketAddr,
    host_cert_b64: String,
    credential: String,
    allowed_origins: Vec<String>,
    access_token: Option<String>,
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    let _ = rustls::crypto::ring::default_provider().install_default();
    tracing_subscriber::fmt()
        .with_env_filter(EnvFilter::from_default_env().add_directive("lumina=info".parse()?))
        .init();

    let args = Args::parse();
    if !args.ws_bind.ip().is_loopback() && args.access_token.as_deref().is_none_or(str::is_empty) {
        anyhow::bail!("--access-token is required when --ws-bind is not loopback");
    }
    let paired = read_pairing_profile(&args.pairing_file)?;
    let host = tokio::time::timeout(
        Duration::from_secs(5),
        tokio::net::lookup_host(&paired.address),
    )
    .await??
    .next()
    .ok_or_else(|| anyhow::anyhow!("The paired host address couldn't be resolved."))?;
    let host_cert_b64 = STANDARD.encode(&paired.certificate);
    let host_cert = rustls::pki_types::CertificateDer::from(paired.certificate);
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
        args.ws_bind, host
    );
    // Cap concurrent WS bridges to bound memory/ FDs under connection flood.
    let max_conns = Arc::new(tokio::sync::Semaphore::new(64));
    let context = Arc::new(GatewayContext {
        client,
        host,
        host_cert_b64,
        credential: paired.credential,
        allowed_origins: args.allowed_origin,
        access_token: args.access_token,
    });
    loop {
        let (stream, peer) = listener.accept().await?;
        let permit = max_conns.clone().acquire_owned().await?;
        let context = Arc::clone(&context);
        tokio::spawn(async move {
            let _permit = permit;
            if let Err(error) = handle_client(stream, peer, context).await {
                warn!("web client {peer} ended: {error}");
            }
        });
    }
}

#[allow(clippy::result_large_err)] // tungstenite's handshake callback requires its large HTTP error type.
async fn handle_client(
    stream: TcpStream,
    peer: SocketAddr,
    context: Arc<GatewayContext>,
) -> anyhow::Result<()> {
    let allowed_origins = context.allowed_origins.clone();
    let ws = accept_hdr_async(stream, move |request: &Request, response: Response| {
        validate_origin(request, response, &allowed_origins)
    })
    .await?;
    let (sink, mut source) = ws.split();
    let sink = Arc::new(Mutex::new(sink));

    if let Some(expected) = context
        .access_token
        .as_deref()
        .filter(|token| !token.is_empty())
    {
        let message = tokio::time::timeout(Duration::from_secs(5), source.next())
            .await
            .map_err(|_| anyhow::anyhow!("gateway authentication timed out"))?
            .ok_or_else(|| anyhow::anyhow!("gateway closed before authentication"))??;
        let Message::Text(text) = message else {
            anyhow::bail!("gateway authentication must be a JSON text message");
        };
        let auth: GatewayAuth = serde_json::from_str(&text)?;
        if auth.event_type != "authenticate" || !constant_time_eq(&auth.token, expected) {
            anyhow::bail!("gateway authentication failed");
        }
    }

    let e2ee_mode = "gateway-native-fs";

    send_json(
        &sink,
        GatewayEvent {
            event_type: "gateway_ready",
            data: serde_json::json!({
                "host": context.host.to_string(),
                "e2ee": true,
                "e2ee_mode": e2ee_mode,
                "host_cert_b64": context.host_cert_b64,
            }),
        },
    )
    .await?;

    info!(
        "browser connected from {peer}, opening QUIC session to {}",
        context.host
    );
    let connection = context.client.connect(context.host).await?;
    let rtt_ms = connection.rtt_ms();

    // The gateway is the viewer: open control so ClientHello reaches the host,
    // then accept the host-opened video stream after authentication.
    let mut control_stream = connection.open_control_stream().await?;

    // This bridge proves an independently enrolled endpoint credential; the
    // relay or WebSocket routing token is never an endpoint authority.
    info!("running native client_handshake with host (forward-secret video path)");
    let secret = client_handshake(&mut control_stream, context.credential.as_bytes()).await?;
    let (video_codec, _, video_profile) =
        lumina_transport::session_intent::client_with_cursor_codec_and_profile(
            &mut control_stream,
            lumina_core::control::StreamConfigPayload {
                max_width: 1920,
                max_height: 1080,
                max_fps: 30,
                bitrate_kbps: 4_000,
                color_space: "SRGB".into(),
            },
        )
        .await?;
    let mut video = connection.accept_video_stream().await?;
    let mut video_decryptor = Some(ParkingMutex::new(Decryptor::new(
        &secret.key(LABEL_VIDEO_S2C),
    )));

    let control = Arc::new(Mutex::new(control_stream));

    send_json(
        &sink,
        GatewayEvent {
            event_type: "connected",
            data: serde_json::json!({
                "rtt_ms": rtt_ms,
                "e2ee_mode": e2ee_mode,
                "video_codec": video_codec,
                "video_profile": video_profile,
            }),
        },
    )
    .await?;

    // The websocket carries encoded access units. Coalescing them would drop
    // interframes and leave browsers decoding against a missing reference.
    // Keep a bounded FIFO and let the QUIC reader apply backpressure.
    let (video_tx, mut video_rx) =
        mpsc::channel::<Vec<u8>>(lumina_transport::latest::ENCODED_QUEUE_CAPACITY);
    let frame_count = Arc::new(AtomicU64::new(0));
    let byte_count = Arc::new(AtomicU64::new(0));
    let started = Instant::now();

    let video_sender = video_tx;
    let frames_counter = Arc::clone(&frame_count);
    let bytes_counter = Arc::clone(&byte_count);
    let video_recv_task = tokio::spawn(async move {
        let mut needs_keyframe = true;
        loop {
            let mut packet = match video.recv_packet().await {
                Ok(packet) => packet,
                Err(error) => {
                    warn!("video stream closed: {error}");
                    break;
                }
            };
            if let Some(dec) = video_decryptor.as_mut() {
                match decrypt_video_packet(&mut dec.lock(), &packet) {
                    Ok(plain) => {
                        packet.payload = plain;
                        packet.encrypted = false;
                    }
                    Err(error) => {
                        warn!("video decrypt failed: {error}");
                        needs_keyframe = true;
                        continue;
                    }
                }
            }
            if !accept_encoded_frame(&mut needs_keyframe, packet.keyframe) {
                continue;
            }
            frames_counter.fetch_add(1, Ordering::Relaxed);
            bytes_counter.fetch_add(
                u64::try_from(packet.payload.len()).unwrap_or(u64::MAX),
                Ordering::Relaxed,
            );
            if video_sender.send(packet.encode()).await.is_err() {
                break;
            }
        }
    });

    let video_sink = Arc::clone(&sink);
    let video_send_task = tokio::spawn(async move {
        while let Some(encoded) = video_rx.recv().await {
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
                MSG_DISPLAY_LIST => message.parse_display_list().ok().map(|displays| {
                    (
                        "displays",
                        serde_json::to_value(displays).unwrap_or_default(),
                    )
                }),
                MSG_COLLAB_CURSOR => message.parse_collab_cursor().ok().map(|cursor| {
                    (
                        "collab_cursor",
                        serde_json::to_value(cursor).unwrap_or_default(),
                    )
                }),
                MSG_COLLAB_PARTICIPANT => {
                    message.parse_collab_participant().ok().map(|participant| {
                        (
                            "collab_participant",
                            serde_json::to_value(participant).unwrap_or_default(),
                        )
                    })
                }
                MSG_FILE_START => message.parse_file_start().ok().map(|start| {
                    (
                        "file_start",
                        serde_json::to_value(start).unwrap_or_default(),
                    )
                }),
                MSG_FILE_CHUNK => {
                    message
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
                        })
                }
                MSG_FILE_ACK => file_ack_payload(&message).map(|ack| ("file_ack", ack)),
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
                let _ = send_json(&control_sink, GatewayEvent { event_type, data }).await;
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
            // Exit when the browser is gone: a failing send means the socket
            // closed, and looping forever would keep the session's counters
            // alive after disconnect.
            if send_json(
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
            .await
            .is_err()
            {
                break;
            }
        }
    });

    // Owns every bridge task for the rest of this client session; Drop (on
    // any exit path, including the early `?` returns in the loop above)
    // aborts them all.
    let _bridge = BridgeGuard {
        tasks: vec![video_recv_task, video_send_task, control_task, metrics_task],
    };

    while let Some(message) = source.next().await {
        match message? {
            Message::Text(text) => {
                if serde_json::from_str::<GatewayAuth>(&text)
                    .is_ok_and(|auth| auth.event_type == "authenticate")
                {
                    // Browsers may retain a gateway credential in local storage
                    // after reconnecting to a loopback gateway that no longer
                    // requires one. Never forward that credential to the host as
                    // an input event.
                    continue;
                }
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

    Ok(())
}

#[allow(clippy::result_large_err)]
fn validate_origin(
    request: &Request,
    response: Response,
    allowed_origins: &[String],
) -> Result<Response, ErrorResponse> {
    let origin = request
        .headers()
        .get("origin")
        .and_then(|value| value.to_str().ok());
    if origin.is_none_or(|value| origin_allowed(value, allowed_origins)) {
        Ok(response)
    } else {
        Err(http::Response::builder()
            .status(http::StatusCode::FORBIDDEN)
            .body(Some("origin not allowed".into()))
            .expect("static rejection response"))
    }
}

fn origin_allowed(origin: &str, allowed_origins: &[String]) -> bool {
    if allowed_origins.iter().any(|allowed| allowed == origin) {
        return true;
    }
    let Some((scheme, remainder)) = origin.split_once("://") else {
        return false;
    };
    if scheme != "http" && scheme != "https" {
        return false;
    }
    let authority = remainder.split('/').next().unwrap_or_default();
    let host = if authority.starts_with('[') {
        authority.split(']').next().map(|value| format!("{value}]"))
    } else {
        Some(authority.split(':').next().unwrap_or_default().to_string())
    };
    matches!(host.as_deref(), Some("localhost" | "127.0.0.1" | "[::1]"))
}

fn file_ack_payload(message: &ControlMessage) -> Option<serde_json::Value> {
    // Preserve receiver state: zero-byte acceptance is not completion. Legacy
    // byte-count-only responses remain available to older hosts.
    let payload: serde_json::Value = serde_json::from_slice(&message.payload).ok()?;
    if payload.get("state").is_some() {
        serde_json::to_value(message.parse_file_transfer_response().ok()?).ok()
    } else {
        serde_json::to_value(message.parse_file_ack().ok()?).ok()
    }
}

fn constant_time_eq(left: &str, right: &str) -> bool {
    let left = left.as_bytes();
    let right = right.as_bytes();
    let mut difference = u8::from(left.len() != right.len());
    for index in 0..left.len().min(right.len()) {
        difference |= left[index] ^ right[index];
    }
    difference == 0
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

#[cfg(test)]
mod tests {
    use super::{file_ack_payload, origin_allowed, Args};
    use clap::Parser;
    use lumina_core::control::{ControlMessage, FileTransferResponse, FileTransferState};

    #[test]
    fn file_status_survives_gateway_translation_including_empty_files() {
        for state in [FileTransferState::Accepted, FileTransferState::Completed] {
            let response = FileTransferResponse {
                transfer_id: "empty-upload".into(),
                bytes_received: 0,
                total_bytes: 0,
                state,
                error: None,
            };
            let payload =
                file_ack_payload(&ControlMessage::file_transfer_response(&response)).unwrap();
            assert_eq!(payload, serde_json::to_value(response).unwrap());
        }
        let legacy = ControlMessage::file_ack("old-host", 12);
        assert_eq!(file_ack_payload(&legacy).unwrap()["bytes_received"], 12);
    }

    #[test]
    fn malformed_status_cannot_be_downgraded_into_a_legacy_success() {
        let message = ControlMessage::file_transfer_response(&FileTransferResponse {
            transfer_id: "invalid-upload".into(),
            bytes_received: 12,
            total_bytes: 12,
            state: FileTransferState::Accepted,
            error: None,
        });
        assert!(file_ack_payload(&message).is_none());
    }

    #[test]
    fn public_cli_accepts_a_private_pairing_file() {
        let parsed = Args::try_parse_from([
            "lumina-web-gateway",
            "--pairing-file",
            "/tmp/private-owner-profile",
        ]);
        assert!(
            parsed.is_ok(),
            "The packaged gateway must accept the actual private pairing export"
        );
        assert!(Args::try_parse_from([
            "lumina-web-gateway",
            "--pairing-file",
            "private",
            "--device-password",
            "routing-secret"
        ])
        .is_err());
        assert!(Args::try_parse_from(["lumina-web-gateway"]).is_err());
    }

    #[test]
    fn loopback_origins_are_allowed_but_lookalikes_are_rejected() {
        assert!(origin_allowed("http://localhost:8080", &[]));
        assert!(origin_allowed("https://127.0.0.1", &[]));
        assert!(origin_allowed("http://[::1]:3000", &[]));
        assert!(!origin_allowed("https://localhost.evil.example", &[]));
        assert!(!origin_allowed("null", &[]));
    }

    #[test]
    fn explicit_deployed_origin_is_allowed_exactly() {
        let allowed = vec!["https://app.lumina.example".to_string()];
        assert!(origin_allowed("https://app.lumina.example", &allowed));
        assert!(!origin_allowed("https://app.lumina.example.evil", &allowed));
    }
}
