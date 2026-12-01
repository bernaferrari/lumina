mod access;
mod local_viewer;
mod pairing;
use access::{
    ACCESS_TOKEN_ENV, AuthBackoff, HandshakePolicy, TokenInputs, TokenSource, constant_time_eq,
    resolve_access_token, viewer_launch_url,
};
use pairing::read_pairing_profile;

use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, Instant};

use base64::{Engine as _, engine::general_purpose::STANDARD};
use clap::Parser;
use futures_util::{Sink, SinkExt, StreamExt};
use lumina_core::control::{
    ClipboardPayload, ControlMessage, MAX_CONTROL_PAYLOAD_BYTES, MSG_AUDIO_FRAME, MSG_CLIPBOARD,
    MSG_COLLAB_CURSOR, MSG_COLLAB_PARTICIPANT, MSG_DISPLAY_LIST, MSG_DISPLAY_SELECTION,
    MSG_FILE_ACK, MSG_FILE_CHUNK, MSG_FILE_START,
};
use lumina_crypto::{Decryptor, LABEL_VIDEO_S2C, decrypt_video_packet};
use lumina_encode::{AudioDecoder, pcm_i16_to_le_bytes};
use lumina_transport::latest::accept_encoded_frame;
use lumina_transport::quic::{QuicClient, QuicConfig};
use parking_lot::Mutex as ParkingMutex;
use serde::{Deserialize, Serialize};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{Mutex, mpsc};
use tokio_tungstenite::accept_hdr_async_with_config;
use tokio_tungstenite::tungstenite::Error as WsError;
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::tungstenite::handshake::server::{ErrorResponse, Request, Response};
use tokio_tungstenite::tungstenite::protocol::frame::coding::CloseCode;
use tokio_tungstenite::tungstenite::protocol::{CloseFrame, WebSocketConfig};
use tracing::{info, warn};
use tracing_subscriber::EnvFilter;

const BROWSER_WRITE_TIMEOUT: Duration = Duration::from_secs(10);

#[derive(Parser)]
#[command(
    name = "lumina-web-gateway",
    about = "Bridge Lumina QUIC hosts to browser WebSockets"
)]
struct Args {
    /// Private pairing profile exported by the host. Its certificate and
    /// independently enrolled credential authenticate this local bridge. Use - to read a pipe.
    #[arg(long)]
    pairing_file: PathBuf,

    #[arg(long, default_value = "127.0.0.1:8090")]
    ws_bind: SocketAddr,

    /// Web viewer that receives the startup launch URL
    /// (`<viewer-url>#gateway=...&gatewayToken=...`). Its origin may open the
    /// gateway.
    #[arg(
        long,
        env = "LUMINA_GATEWAY_VIEWER_URL",
        default_value = "http://127.0.0.1:8080/"
    )]
    viewer_url: String,

    /// Serve the bundled web viewer on a private loopback port.
    #[arg(long, conflicts_with = "viewer_url")]
    local_viewer: bool,

    /// Additional browser origins allowed to open the gateway (exact match,
    /// e.g. a deployed web app). Other localhost pages are rejected.
    #[arg(long, value_delimiter = ',', env = "LUMINA_GATEWAY_ALLOWED_ORIGINS")]
    allowed_origin: Vec<String>,

    /// Extra Host header names (`name` or `name:port`) accepted besides
    /// localhost, loopback IPs and the bound IP, for non-loopback binds
    /// reached by DNS name. Blocks DNS rebinding.
    #[arg(long, value_delimiter = ',', env = "LUMINA_GATEWAY_ALLOWED_HOSTS")]
    allowed_host: Vec<String>,

    /// Private (mode 0600) file holding the access token. A missing file
    /// receives a generated token. `LUMINA_GATEWAY_ACCESS_TOKEN` takes
    /// priority; without either, a fresh token is generated per run.
    #[arg(long, env = "LUMINA_GATEWAY_ACCESS_TOKEN_FILE")]
    access_token_file: Option<PathBuf>,

    /// Deprecated: process arguments are visible to other local users.
    /// Prefer `LUMINA_GATEWAY_ACCESS_TOKEN` or `--access-token-file`.
    #[arg(long)]
    access_token: Option<String>,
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

struct GatewayContext {
    client: Arc<QuicClient>,
    host: SocketAddr,
    host_pin: lumina_transport::HostPin,
    host_cert_b64: Option<String>,
    credential: String,
    policy: HandshakePolicy,
    access_token: String,
    auth_backoff: AuthBackoff,
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    let _ = rustls::crypto::ring::default_provider().install_default();
    tracing_subscriber::fmt()
        .with_env_filter(EnvFilter::from_default_env().add_directive("lumina=info".parse()?))
        .init();

    let args = Args::parse();
    let env_token = std::env::var(ACCESS_TOKEN_ENV).ok();
    let resolved = resolve_access_token(TokenInputs {
        env: env_token.as_deref(),
        file: args.access_token_file.as_deref(),
        argv: args.access_token.as_deref(),
    })?;
    for warning in &resolved.warnings {
        warn!("{warning}");
    }
    match &resolved.source {
        TokenSource::Environment => info!("gateway access token from {ACCESS_TOKEN_ENV}"),
        TokenSource::File(path) => info!("gateway access token from {}", path.display()),
        TokenSource::GeneratedFile(path) => {
            info!("generated a gateway access token in {}", path.display())
        }
        TokenSource::CommandLine => info!("gateway access token from --access-token"),
        TokenSource::Generated => info!("generated a gateway access token for this run"),
    }
    let paired = read_pairing_profile(&args.pairing_file)?;
    let host = tokio::time::timeout(
        Duration::from_secs(5),
        tokio::net::lookup_host(&paired.address),
    )
    .await??
    .next()
    .ok_or_else(|| anyhow::anyhow!("The paired host address couldn't be resolved."))?;
    let host_cert_b64 = (paired.pin.len() != 32).then(|| STANDARD.encode(&paired.pin));
    let host_pin = lumina_transport::HostPin::new(paired.pin.clone())?;
    let host_cert = rustls::pki_types::CertificateDer::from(paired.pin);
    let client = Arc::new(QuicClient::with_trusted_cert(
        QuicConfig::client_for(host),
        &host_cert,
    )?);

    let listener = TcpListener::bind(args.ws_bind).await?;
    let ws_address = listener.local_addr()?;
    let viewer_url = if args.local_viewer {
        local_viewer::start().await?
    } else {
        args.viewer_url
    };
    let policy = HandshakePolicy::new(
        ws_address,
        &args.allowed_host,
        &args.allowed_origin,
        &viewer_url,
    )?;
    info!(
        "web gateway listening on ws://{} (QUIC host {})",
        ws_address, host
    );
    // The launch URL is the only place the token is printed.
    let launch_url = viewer_launch_url(&viewer_url, ws_address, &resolved.token);
    // The URL carries the access token: print it for the operator only, never
    // through tracing (whose output is often shipped to log collectors).
    println!("Open the Lumina web viewer: {launch_url}");
    if args.ws_bind.ip().is_unspecified() {
        println!(
            "Browsers on other machines need this host's address instead of {} in the gateway address.",
            access::browser_ws_url(ws_address)
        );
    }
    // Cap concurrent WS bridges to bound memory/ FDs under connection flood.
    let max_conns = Arc::new(tokio::sync::Semaphore::new(64));
    let context = Arc::new(GatewayContext {
        client,
        host,
        host_cert_b64,
        host_pin,
        credential: paired.credential,
        policy,
        access_token: resolved.token,
        auth_backoff: AuthBackoff::default(),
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

/// How long a connection may take to finish the WebSocket upgrade. Each connection holds one of
/// the gateway's few slots from the moment it is accepted, so a silent one must not keep it.
const UPGRADE_TIMEOUT: Duration = Duration::from_secs(10);
const HOST_CONNECT_TIMEOUT: Duration = Duration::from_secs(15);

/// The largest browser message: one control message (header plus payload), which is also what
/// a file chunk or clipboard image travels in. Anything bigger is refused before it is buffered.
const MAX_BROWSER_MESSAGE_BYTES: usize = MAX_CONTROL_PAYLOAD_BYTES + 1024;

fn browser_websocket_config() -> WebSocketConfig {
    WebSocketConfig::default()
        .max_message_size(Some(MAX_BROWSER_MESSAGE_BYTES))
        .max_frame_size(Some(MAX_BROWSER_MESSAGE_BYTES))
}

/// Completes the WebSocket upgrade within `limit`, with the browser message limits.
async fn upgrade_browser(
    stream: TcpStream,
    callback: impl tokio_tungstenite::tungstenite::handshake::server::Callback + Unpin,
    limit: Duration,
) -> anyhow::Result<tokio_tungstenite::WebSocketStream<TcpStream>> {
    let upgrade = accept_hdr_async_with_config(stream, callback, Some(browser_websocket_config()));
    Ok(tokio::time::timeout(limit, upgrade)
        .await
        .map_err(|_| anyhow::anyhow!("WebSocket upgrade timed out"))??)
}

#[allow(clippy::result_large_err)] // tungstenite's handshake callback requires its large HTTP error type.
async fn handle_client(
    stream: TcpStream,
    peer: SocketAddr,
    context: Arc<GatewayContext>,
) -> anyhow::Result<()> {
    let policy = &context.policy;
    let ws = upgrade_browser(
        stream,
        |request: &Request, response: Response| validate_handshake(request, response, policy),
        UPGRADE_TIMEOUT,
    )
    .await?;
    let (sink, mut source) = ws.split();
    let sink = Arc::new(Mutex::new(sink));

    // Every bind requires the token as the first message, before a host
    // session is opened. Never log the presented or expected token.
    let message = tokio::time::timeout(Duration::from_secs(5), source.next())
        .await
        .map_err(|_| anyhow::anyhow!("gateway authentication timed out"))?
        .ok_or_else(|| anyhow::anyhow!("gateway closed before authentication"))??;
    let authenticated = match &message {
        Message::Text(text) => serde_json::from_str::<GatewayAuth>(text).is_ok_and(|auth| {
            auth.event_type == "authenticate"
                && constant_time_eq(&auth.token, &context.access_token)
        }),
        _ => false,
    };
    if !authenticated {
        let delay = context.auth_backoff.record_failure();
        tokio::time::sleep(delay).await;
        let _ = send_browser_message(
            &sink,
            Message::Close(Some(CloseFrame {
                code: CloseCode::Policy,
                reason: "gateway authentication failed".into(),
            })),
            BROWSER_WRITE_TIMEOUT,
        )
        .await;
        anyhow::bail!("gateway authentication failed");
    }
    context.auth_backoff.record_success();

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
    let (connection, control_stream, secret, video_codec, video_profile, rtt_ms) =
        tokio::time::timeout(HOST_CONNECT_TIMEOUT, async {
            let connection = context.client.connect(context.host).await?;
            let rtt_ms = connection.rtt_ms();

            // The gateway is the viewer: open control so ClientHello reaches the host,
            // then accept the host-opened video stream after authentication.
            let mut control_stream = connection.open_control_stream().await?;

            // This bridge proves an independently enrolled endpoint credential; the
            // relay or WebSocket routing token is never an endpoint authority.
            // The bound handshake also checks the host's signature against the
            // pairing file's certificate, as the native viewer does.
            info!("running native client_handshake with host (forward-secret video path)");
            let secret = lumina_transport::client_handshake_pinned(
                &mut control_stream,
                &connection,
                context.credential.as_bytes(),
                &context.host_pin,
            )
            .await?;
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
            Ok::<_, anyhow::Error>((
                connection,
                control_stream,
                secret,
                video_codec,
                video_profile,
                rtt_ms,
            ))
        })
        .await
        .map_err(|_| anyhow::anyhow!("timed out connecting to QUIC host"))??;
    let mut video_decryptor = Some(ParkingMutex::new(Decryptor::new(
        &secret.key(LABEL_VIDEO_S2C),
    )));

    let (mut control_send, mut control_recv) = control_stream.into_split()?;
    let mut tasks = tokio::task::JoinSet::new();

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
    tasks.spawn(async move {
        // A reliable QUIC stream becomes visible when the host writes its first frame.
        // Capture can warm up while the authenticated control channel is already usable.
        let mut video = match connection.accept_video_stream().await {
            Ok(stream) => stream,
            Err(error) => {
                warn!("could not open the host video stream: {error}");
                return;
            }
        };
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
    tasks.spawn(async move {
        while let Some(encoded) = video_rx.recv().await {
            if send_browser_message(
                &video_sink,
                Message::Binary(encoded.into()),
                BROWSER_WRITE_TIMEOUT,
            )
            .await
            .is_err()
            {
                break;
            }
        }
    });

    let control_sink = Arc::clone(&sink);
    let audio_decoder = Arc::new(parking_lot::Mutex::new(None::<AudioDecoder>));
    tasks.spawn(async move {
        loop {
            let message = match control_recv.recv_message().await {
                Ok(message) => message,
                Err(error) => {
                    warn!("control stream closed: {error}");
                    break;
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
                MSG_DISPLAY_LIST => display_list_payload(&message).map(|data| ("displays", data)),
                MSG_DISPLAY_SELECTION => message.parse_display_selection().ok().map(|selection| {
                    (
                        "display_selection",
                        serde_json::to_value(selection).unwrap_or_default(),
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
            if let Some((event_type, data)) = event
                && !forward_control_event(&control_sink, event_type, data).await
            {
                break;
            }
        }
    });

    let metrics_sink = Arc::clone(&sink);
    tasks.spawn(async move {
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

    let browser = async {
        while let Some(message) = source.next().await {
            match message? {
                Message::Text(text) => {
                    if serde_json::from_str::<GatewayAuth>(&text)
                        .is_ok_and(|auth| auth.event_type == "authenticate")
                    {
                        // Authentication happened once, above. Ignore re-sent
                        // authenticate messages and never forward the credential
                        // to the host as an input event.
                        continue;
                    }
                    let control_msg = ControlMessage::input(&text);
                    control_send.send_message(&control_msg).await?;
                }
                Message::Binary(data) => {
                    let control_msg = ControlMessage::decode(&data)?;
                    control_send.send_message(&control_msg).await?;
                }
                Message::Close(_) => break,
                _ => {}
            }
        }

        Ok(())
    };
    let result = tokio::select! {
        message = browser => message,
        _ = tasks.join_next() => Ok(()),
    };
    tasks.shutdown().await;
    let _ = send_browser_message(&sink, Message::Close(None), Duration::from_secs(1)).await;
    result
}

#[allow(clippy::result_large_err)]
fn validate_handshake(
    request: &Request,
    response: Response,
    policy: &HandshakePolicy,
) -> Result<Response, ErrorResponse> {
    match handshake_decision(request.headers(), policy) {
        Ok(()) => Ok(response),
        Err(reason) => Err(http::Response::builder()
            .status(http::StatusCode::FORBIDDEN)
            .body(Some(reason.into()))
            .expect("static rejection response")),
    }
}

/// Duplicate or non-UTF-8 Host/Origin headers are rejected outright.
fn handshake_decision(
    headers: &http::HeaderMap,
    policy: &HandshakePolicy,
) -> Result<(), &'static str> {
    let single = |name: http::header::HeaderName| -> Result<Option<&str>, &'static str> {
        let mut values = headers.get_all(name).iter();
        let first = values.next();
        if values.next().is_some() {
            return Err("duplicate header");
        }
        first
            .map(|value| value.to_str().map_err(|_| "invalid header"))
            .transpose()
    };
    let host = single(http::header::HOST)?;
    let origin = single(http::header::ORIGIN)?;
    policy.check(host, origin)
}

fn display_list_payload(message: &ControlMessage) -> Option<serde_json::Value> {
    Some(serde_json::json!({ "displays": message.parse_display_list().ok()? }))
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

async fn forward_control_event(
    sink: &Mutex<impl Sink<Message, Error = WsError> + Unpin>,
    event_type: &str,
    data: serde_json::Value,
) -> bool {
    send_json(sink, GatewayEvent { event_type, data })
        .await
        .is_ok()
}

async fn send_browser_message<S>(
    sink: &Mutex<S>,
    message: Message,
    limit: Duration,
) -> anyhow::Result<()>
where
    S: Sink<Message, Error = WsError> + Unpin,
{
    tokio::time::timeout(limit, async { sink.lock().await.send(message).await })
        .await
        .map_err(|_| anyhow::anyhow!("browser write timed out"))??;
    Ok(())
}

async fn send_json<T: Serialize>(
    sink: &Mutex<impl Sink<Message, Error = WsError> + Unpin>,
    event: T,
) -> anyhow::Result<()> {
    let payload = serde_json::to_string(&event)?;
    send_browser_message(sink, Message::Text(payload.into()), BROWSER_WRITE_TIMEOUT).await
}

#[cfg(test)]
mod tests {
    use super::{
        Args, HandshakePolicy, MAX_BROWSER_MESSAGE_BYTES, Message, Request, Response, WsError,
        browser_websocket_config, file_ack_payload, forward_control_event, handshake_decision,
        send_browser_message, upgrade_browser,
    };
    use clap::Parser;
    use lumina_core::control::{
        ControlMessage, FileTransferResponse, FileTransferState, MAX_CONTROL_PAYLOAD_BYTES,
    };
    use std::time::{Duration, Instant};
    use tokio::net::{TcpListener, TcpStream};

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

    #[tokio::test]
    async fn browser_write_returns_bounded_error_when_sink_lock_is_held() {
        use futures_util::{SinkExt, sink};

        let sink = tokio::sync::Mutex::new(
            sink::drain().sink_map_err(|never| -> WsError { match never {} }),
        );
        let _held = sink.lock().await;
        let error = tokio::time::timeout(
            Duration::from_secs(2),
            send_browser_message(
                &sink,
                Message::Text("held".into()),
                Duration::from_millis(20),
            ),
        )
        .await
        .expect("write must not wait forever")
        .unwrap_err();
        assert_eq!(error.to_string(), "browser write timed out");
    }

    #[test]
    fn browser_messages_are_capped_at_one_control_message() {
        let config = browser_websocket_config();
        assert_eq!(config.max_message_size, Some(MAX_BROWSER_MESSAGE_BYTES));
        assert_eq!(config.max_frame_size, Some(MAX_BROWSER_MESSAGE_BYTES));
        const { assert!(MAX_BROWSER_MESSAGE_BYTES >= MAX_CONTROL_PAYLOAD_BYTES + 9) };
        // Below tungstenite's 64 MiB default.
        const { assert!(MAX_BROWSER_MESSAGE_BYTES < 64 << 20) };
    }

    #[tokio::test]
    #[allow(clippy::result_large_err)] // tungstenite's handshake callback requires its large HTTP error type.
    async fn a_connection_that_never_upgrades_gives_its_slot_back() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = listener.local_addr().unwrap();
        let _silent = TcpStream::connect(address).await.unwrap();
        let (stream, _) = listener.accept().await.unwrap();
        let started = Instant::now();
        let upgrade = upgrade_browser(
            stream,
            |_: &Request, response: Response| Ok(response),
            Duration::from_millis(100),
        )
        .await;
        assert!(
            upgrade.is_err(),
            "The upgrade gives up instead of waiting forever"
        );
        assert!(started.elapsed() < Duration::from_secs(5));
    }

    #[tokio::test]
    async fn closed_control_sink_reports_failure_so_the_forwarding_loop_exits() {
        use futures_util::{SinkExt, StreamExt};
        use std::sync::Arc;

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = listener.local_addr().unwrap();
        let client = tokio::spawn(async move {
            tokio_tungstenite::connect_async(format!("ws://{address}/"))
                .await
                .unwrap()
                .0
        });
        let (stream, _) = listener.accept().await.unwrap();
        let server = tokio_tungstenite::accept_async(stream).await.unwrap();
        let (mut server_sink, _server_source) = server.split();
        server_sink.close().await.unwrap();
        let sink = Arc::new(tokio::sync::Mutex::new(server_sink));

        assert!(
            !forward_control_event(&sink, "clipboard", serde_json::json!({"text": "x"})).await,
            "a closed browser sink must report failure so the control loop breaks"
        );
        drop(client.await.unwrap());
    }

    #[test]
    fn host_display_list_serializes_as_a_browser_event() {
        let display = lumina_core::control::DisplayInfo {
            index: 0,
            width: 1280,
            height: 720,
            name: "Desktop".into(),
            primary: true,
        };
        let message = ControlMessage::display_list(&[display]);
        let event = serde_json::to_value(super::GatewayEvent {
            event_type: "displays",
            data: super::display_list_payload(&message).unwrap(),
        })
        .unwrap();
        assert_eq!(event["type"], "displays");
        assert_eq!(event["displays"][0]["name"], "Desktop");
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
        assert!(
            Args::try_parse_from([
                "lumina-web-gateway",
                "--pairing-file",
                "private",
                "--device-password",
                "routing-secret"
            ])
            .is_err()
        );
        assert!(Args::try_parse_from(["lumina-web-gateway"]).is_err());
    }

    fn policy(allowed_origins: &[&str]) -> HandshakePolicy {
        HandshakePolicy::new(
            "127.0.0.1:8090".parse().unwrap(),
            &[],
            &allowed_origins
                .iter()
                .map(|origin| origin.to_string())
                .collect::<Vec<_>>(),
            "http://127.0.0.1:8080/",
        )
        .unwrap()
    }

    fn headers(pairs: &[(&str, &str)]) -> http::HeaderMap {
        let mut map = http::HeaderMap::new();
        for (name, value) in pairs {
            map.append(
                http::header::HeaderName::from_bytes(name.as_bytes()).unwrap(),
                http::HeaderValue::from_str(value).unwrap(),
            );
        }
        map
    }

    #[test]
    fn viewer_origin_is_allowed_but_other_localhost_pages_and_lookalikes_are_rejected() {
        let policy = policy(&[]);
        let host = ("host", "127.0.0.1:8090");
        let decide =
            |origin: &str| handshake_decision(&headers(&[host, ("origin", origin)]), &policy);
        assert_eq!(decide("http://127.0.0.1:8080"), Ok(()));
        assert_eq!(decide("http://localhost:3000"), Err("origin not allowed"));
        assert_eq!(decide("http://[::1]:3000"), Err("origin not allowed"));
        assert_eq!(
            decide("https://localhost.evil.example"),
            Err("origin not allowed")
        );
        assert_eq!(decide("null"), Err("origin not allowed"));
        // Non-browser clients send no Origin; the token is still required.
        assert_eq!(handshake_decision(&headers(&[host]), &policy), Ok(()));
    }

    #[test]
    fn explicit_deployed_origin_is_allowed_exactly() {
        let policy = policy(&["https://app.lumina.example"]);
        let decide = |origin: &str| {
            handshake_decision(
                &headers(&[("host", "localhost:8090"), ("origin", origin)]),
                &policy,
            )
        };
        assert_eq!(decide("https://app.lumina.example"), Ok(()));
        assert_eq!(
            decide("https://app.lumina.example.evil"),
            Err("origin not allowed")
        );
    }

    #[test]
    fn rebinding_hosts_and_ambiguous_headers_are_rejected() {
        let policy = policy(&[]);
        assert_eq!(
            handshake_decision(&headers(&[("host", "evil.example:8090")]), &policy),
            Err("host not allowed")
        );
        assert_eq!(
            handshake_decision(&headers(&[]), &policy),
            Err("missing host header")
        );
        assert_eq!(
            handshake_decision(
                &headers(&[("host", "127.0.0.1:8090"), ("host", "evil.example")]),
                &policy
            ),
            Err("duplicate header")
        );
        assert_eq!(
            handshake_decision(
                &headers(&[
                    ("host", "127.0.0.1:8090"),
                    ("origin", "http://127.0.0.1:8080"),
                    ("origin", "http://evil.example"),
                ]),
                &policy
            ),
            Err("duplicate header")
        );
    }

    #[test]
    fn token_flags_are_split_between_argv_file_and_viewer() {
        let parsed = Args::try_parse_from([
            "lumina-web-gateway",
            "--pairing-file",
            "private",
            "--access-token-file",
            "/tmp/token",
            "--viewer-url",
            "http://127.0.0.1:9000/",
            "--allowed-host",
            "gateway.lan,other.lan:8090",
        ])
        .unwrap();
        assert_eq!(
            parsed.access_token_file.as_deref(),
            Some(std::path::Path::new("/tmp/token"))
        );
        assert_eq!(parsed.viewer_url, "http://127.0.0.1:9000/");
        assert_eq!(parsed.allowed_host, ["gateway.lan", "other.lan:8090"]);
        assert!(parsed.access_token.is_none());
    }
}
