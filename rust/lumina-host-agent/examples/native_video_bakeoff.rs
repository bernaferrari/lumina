//! Measures a real direct host session over the selected network route.
//! This reports decoded frame cadence and startup time, not display latency.

use std::{
    path::PathBuf,
    time::{Duration, Instant},
};

use clap::Parser;
use lumina_crypto::{Decryptor, LABEL_VIDEO_S2C};
use lumina_transport::{
    client_handshake,
    quic::{QuicClient, QuicConfig},
    tls,
};

#[derive(Parser)]
struct Args {
    #[arg(long)]
    host: std::net::SocketAddr,
    #[arg(long)]
    cert: PathBuf,
    #[arg(long)]
    credential_file: PathBuf,
    #[arg(long, default_value_t = 30)]
    seconds: u64,
    /// Codec configured on the temporary native host.
    #[arg(long, default_value = "av1")]
    codec: String,
    /// Move the remote pointer through the encrypted input path (no clicks).
    #[arg(long)]
    exercise_pointer: bool,
    /// Send harmless F24 press/release through the native keyboard path.
    #[arg(long, requires = "exercise_pointer")]
    exercise_keyboard: bool,
    /// Retain VideoToolbox pixel buffers without a CPU RGBA conversion.
    #[arg(long)]
    zero_copy: bool,
    /// Explicitly save one decoded PNG for visual inspection. Off by default.
    #[arg(long, conflicts_with = "zero_copy")]
    frame_out: Option<PathBuf>,
    /// Apply a real viewer-requested profile through the leased control path.
    #[arg(long, value_parser = ["720p30", "1080p60"])]
    profile: Option<String>,
    /// Pointer workload cadence; use 16ms to exercise a 60Hz source.
    #[arg(long, default_value_t = 33)]
    input_interval_ms: u64,
}

fn percentile(values: &mut [f64], quantile: f64) -> f64 {
    if values.is_empty() {
        return 0.0;
    }
    values.sort_by(f64::total_cmp);
    values[((values.len() - 1) as f64 * quantile).round() as usize]
}

async fn lease(
    control: &mut lumina_transport::quic::ControlStream,
    action: &str,
) -> anyhow::Result<()> {
    let request: lumina_core::companion::CompanionRequest =
        serde_json::from_value(serde_json::json!({
            "request_id": action,
            "action": {"type": action, "target": "{\"ttl_millis\":30000}"}
        }))?;
    control
        .send_message(&lumina_core::control::ControlMessage::companion_request(
            &request,
        ))
        .await?;
    tokio::time::timeout(Duration::from_secs(5), async {
        loop {
            let message = control.recv_message().await?;
            if message.kind == lumina_core::control::MSG_COMPANION_RESPONSE {
                let response: lumina_core::companion::CompanionResponse =
                    serde_json::from_slice(&message.payload)?;
                if response.request_id == action {
                    anyhow::ensure!(
                        response.error.is_none(),
                        "input lease failed: {:?}",
                        response.error
                    );
                    return Ok::<_, anyhow::Error>(());
                }
            }
            anyhow::ensure!(
                !String::from_utf8_lossy(&message.payload).starts_with("input_failed"),
                "host reported input failure"
            );
        }
    })
    .await??;
    Ok(())
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    rustls::crypto::ring::default_provider()
        .install_default()
        .ok();
    let args = Args::parse();
    let codec = match args.codec.as_str() {
        "av1" => lumina_core::capabilities::VideoCodec::Av1,
        "vp9" => lumina_core::capabilities::VideoCodec::Vp9,
        "vp8" => lumina_core::capabilities::VideoCodec::Vp8,
        "h264" => lumina_core::capabilities::VideoCodec::H264,
        "hevc" => lumina_core::capabilities::VideoCodec::H265,
        _ => anyhow::bail!("codec must be av1, vp9, vp8, h264, or hevc"),
    };
    anyhow::ensure!(
        (1..=300).contains(&args.seconds),
        "seconds must be between 1 and 300"
    );
    anyhow::ensure!(
        (8..=1000).contains(&args.input_interval_ms),
        "input interval must be 8..1000 ms"
    );
    let credential = std::fs::read_to_string(&args.credential_file)?
        .trim()
        .to_owned();
    anyhow::ensure!(!credential.is_empty(), "credential file is empty");
    let cert = tls::load_certificate(&args.cert)?;
    let client = QuicClient::with_trusted_cert(QuicConfig::client_for(args.host), &cert)?;
    let start = Instant::now();
    let connection = client.connect(args.host).await?;
    let mut control = connection.open_control_stream().await?;
    let secret = client_handshake(&mut control, credential.as_bytes()).await?;
    lumina_transport::session_intent::client(&mut control, true).await?;
    if std::env::var("NATIVE_WIRE_PROBE").as_deref() == Ok("1") {
        let (_, mut raw) = connection.accept_bi_stream().await?;
        let mut header = [0u8; 25];
        tokio::time::timeout(Duration::from_secs(5), raw.read_exact(&mut header)).await??;
        let payload_len = u32::from_le_bytes(header[21..25].try_into()?) as usize;
        anyhow::ensure!(
            payload_len <= lumina_core::protocol::MAX_VIDEO_PAYLOAD_BYTES,
            "video payload length exceeds limit"
        );
        println!(
            "native_wire magic_ok={} keyframe={} encrypted={} payload_len={payload_len}",
            &header[..4] == b"LMN1",
            header[4] & 1 != 0,
            header[4] & 2 != 0
        );
        let mut payload = vec![0u8; payload_len];
        tokio::time::timeout(Duration::from_secs(5), raw.read_exact(&mut payload)).await??;
        println!("native_wire payload_received={}", payload.len());
        return Ok(());
    }
    if args.exercise_pointer || args.profile.is_some() {
        lease(&mut control, "control_lease_acquire").await?;
    }
    if let Some(profile) = &args.profile {
        let (max_width, max_height, max_fps, bitrate_kbps) = if profile == "720p30" {
            (1280, 720, 30, 2000)
        } else {
            (1920, 1080, 60, 12000)
        };
        control
            .send_message(&lumina_core::control::ControlMessage::stream_config(
                &lumina_core::control::StreamConfigPayload {
                    max_width,
                    max_height,
                    max_fps,
                    bitrate_kbps,
                    color_space: "srgb".to_owned(),
                },
            ))
            .await?;
    }
    let input_task = if args.exercise_pointer || args.profile.is_some() {
        Some(tokio::spawn(async move {
            let deadline = Instant::now() + Duration::from_secs(args.seconds);
            let mut index = 0u32;
            let mut renewal = Instant::now() + Duration::from_secs(10);
            while Instant::now() < deadline {
                if Instant::now() >= renewal {
                    lease(&mut control, "control_lease_renew").await?;
                    renewal = Instant::now() + Duration::from_secs(10);
                }
                if args.exercise_pointer {
                    let payload = serde_json::json!({
                        "type": "mouse_move", "x": 128 + (index * 17) % 768, "y": 360,
                        "ref_width": 1280, "ref_height": 720,
                    });
                    tokio::time::timeout(
                        Duration::from_secs(2),
                        control.send_message(&lumina_core::control::ControlMessage::input(
                            payload.to_string(),
                        )),
                    )
                    .await??;
                }
                if args.exercise_keyboard && index == 60 {
                    for pressed in [true, false] {
                        let payload =
                            serde_json::json!({"type":"key", "code":135, "pressed":pressed});
                        control
                            .send_message(&lumina_core::control::ControlMessage::input(
                                payload.to_string(),
                            ))
                            .await?;
                    }
                }
                index += u32::from(args.exercise_pointer);
                tokio::time::sleep(Duration::from_millis(args.input_interval_ms)).await;
            }
            lease(&mut control, "control_lease_release").await?;
            Ok::<_, anyhow::Error>((index, control))
        }))
    } else {
        None
    };
    let mut video = connection.accept_video_stream().await?;
    let mut decryptor = Decryptor::new(&secret.key(LABEL_VIDEO_S2C));
    let mut decoder = lumina_decode::VideoDecoder::try_new(codec)?;
    let mut packets = 0u64;
    let mut decoded = 0u64;
    let mut bytes = 0u64;
    let mut first_decoded_ms = None;
    let mut last_frame = None;
    let mut intervals_ms = Vec::new();
    let mut decode_ms = Vec::new();
    let mut dimensions = (0u32, 0u32);
    let mut silent_intervals = 0u64;
    let deadline = start + Duration::from_secs(args.seconds);
    while Instant::now() < deadline {
        let wait = deadline
            .saturating_duration_since(Instant::now())
            .min(Duration::from_secs(5));
        if wait.is_zero() {
            break;
        }
        let packet = match tokio::time::timeout(wait, video.recv_packet()).await {
            Ok(Ok(packet)) => packet,
            Ok(Err(error)) => return Err(error.into()),
            Err(_) => {
                if Instant::now() < deadline {
                    // A static desktop can legitimately stop sending frames.
                    // The benchmark has no control-stream idle signal, so keep
                    // the ambiguity visible instead of claiming a stall.
                    silent_intervals += 1;
                }
                continue;
            }
        };
        anyhow::ensure!(packet.encrypted, "video packet was not encrypted");
        packets += 1;
        bytes += packet.payload.len() as u64;
        let plaintext = lumina_crypto::decrypt_video_packet(&mut decryptor, &packet)?;
        let decode_started = Instant::now();
        let dimensions_decoded = if args.zero_copy {
            let frame = decoder.decode_zero_copy(
                &plaintext,
                packet.timestamp_us,
                packet.width,
                packet.height,
                packet.keyframe,
            )?;
            anyhow::ensure!(
                decoder.uses_hardware_decode(),
                "zero-copy requires a hardware decoder"
            );
            frame.map(|frame| (frame.width, frame.height))
        } else {
            let frame = decoder.decode(
                &plaintext,
                packet.timestamp_us,
                packet.width,
                packet.height,
                packet.keyframe,
            )?;
            if let (Some(frame), Some(path)) = (&frame, &args.frame_out)
                && decoded == 0
            {
                let mut options = std::fs::OpenOptions::new();
                options.write(true).create_new(true);
                #[cfg(unix)]
                {
                    use std::os::unix::fs::OpenOptionsExt;
                    options.mode(0o600);
                }
                let file = options.open(path)?;
                image::ImageEncoder::write_image(
                    image::codecs::png::PngEncoder::new(file),
                    &frame.rgba,
                    frame.width,
                    frame.height,
                    image::ExtendedColorType::Rgba8,
                )?;
            }
            frame.map(|frame| (frame.width, frame.height))
        };
        decode_ms.push(decode_started.elapsed().as_secs_f64() * 1000.0);
        if let Some(frame_dimensions) = dimensions_decoded {
            let now = Instant::now();
            if let Some(previous) = last_frame {
                intervals_ms.push(now.duration_since(previous).as_secs_f64() * 1000.0);
            }
            last_frame = Some(now);
            first_decoded_ms.get_or_insert_with(|| now.duration_since(start).as_millis());
            dimensions = frame_dimensions;
            decoded += 1;
        }
    }
    if let Some(task) = input_task {
        let (sent, _control) = tokio::time::timeout(Duration::from_secs(6), task).await???;
        println!("native encrypted_pointer_moves_sent={sent}");
    }
    let elapsed = start.elapsed().as_secs_f64();
    anyhow::ensure!(decoded > 0, "no frames decoded");
    let p50 = percentile(&mut intervals_ms, 0.50);
    let p95 = percentile(&mut intervals_ms, 0.95);
    let decode_p50 = percentile(&mut decode_ms, 0.50);
    let decode_p95 = percentile(&mut decode_ms, 0.95);
    println!(
        "native codec={codec:?} zero_copy={} decoded={} packets={} width={} height={} elapsed_s={:.2} fps={:.2} first_decoded_ms={} interval_p50_ms={:.2} interval_p95_ms={:.2} payload_mbps={:.2} quic_rtt_ms={:.2} decode_p50_ms={decode_p50:.2} decode_p95_ms={decode_p95:.2} silent_5s_intervals={silent_intervals}",
        args.zero_copy,
        decoded,
        packets,
        dimensions.0,
        dimensions.1,
        elapsed,
        decoded as f64 / elapsed,
        first_decoded_ms.unwrap_or_default(),
        p50,
        p95,
        (bytes as f64 * 8.0) / elapsed / 1_000_000.0,
        connection.rtt_ms(),
    );
    connection.close(0, b"video bakeoff complete");
    Ok(())
}
