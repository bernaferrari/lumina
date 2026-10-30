//! Validate real authenticated native Opus records. Reports counts/levels,
//! never records or prints audio samples.
use clap::Parser;
use lumina_transport::{
    client_handshake,
    quic::{QuicClient, QuicConfig},
    tls,
};
use std::{
    path::PathBuf,
    time::{Duration, Instant},
};
#[derive(Parser)]
struct Args {
    #[arg(long)]
    host: std::net::SocketAddr,
    #[arg(long)]
    cert: PathBuf,
    #[arg(long)]
    credential_file: PathBuf,
    #[arg(long, default_value_t = 15)]
    seconds: u64,
    /// Optional synthetic-speaker fixture acceptance floor in i16 units.
    #[arg(long, default_value_t = 0.0)]
    minimum_rms: f64,
    /// Verify that paused video stops audio and resuming restores it.
    #[arg(long)]
    exercise_pause: bool,
}

async fn set_video(
    control: &mut lumina_transport::quic::ControlStream,
    enabled: bool,
) -> anyhow::Result<()> {
    let sent = Instant::now();
    let request: lumina_core::companion::CompanionRequest = serde_json::from_value(
        serde_json::json!({"request_id":format!("audio-probe-video-{enabled}"), "action":{"type":"video_intent","target":enabled.to_string()}}),
    )?;
    control
        .send_message(&lumina_core::control::ControlMessage::companion_request(
            &request,
        ))
        .await?;
    tokio::time::timeout(Duration::from_secs(3), async {
        loop {
            let message = control.recv_message().await?;
            if message.kind == lumina_core::control::MSG_COMPANION_RESPONSE {
                let response: lumina_core::companion::CompanionResponse =
                    serde_json::from_slice(&message.payload)?;
                if response.request_id == request.request_id {
                    anyhow::ensure!(response.error.is_none(), "video intent rejected");
                    return Ok::<_, anyhow::Error>(());
                }
            }
        }
    })
    .await??;
    println!(
        "native_video_intent enabled={enabled} ack_ms={:.2}",
        sent.elapsed().as_secs_f64() * 1000.0
    );
    Ok(())
}
#[tokio::main]
async fn main() -> anyhow::Result<()> {
    rustls::crypto::ring::default_provider()
        .install_default()
        .ok();
    let args = Args::parse();
    anyhow::ensure!((1..=120).contains(&args.seconds), "seconds must be 1..120");
    let credential = std::fs::read_to_string(args.credential_file)?
        .trim()
        .to_owned();
    let cert = tls::load_certificate(&args.cert)?;
    let client = QuicClient::with_trusted_cert(QuicConfig::client_for(args.host), &cert)?;
    let connection = client.connect(args.host).await?;
    let mut control = connection.open_control_stream().await?;
    let _secret = client_handshake(&mut control, credential.as_bytes()).await?;
    lumina_transport::session_intent::client(&mut control, true).await?;
    let mut video = connection.accept_video_stream().await?;
    let drain = tokio::spawn(async move { while video.recv_packet().await.is_ok() {} });
    let mut decoder = lumina_encode::AudioDecoder::new(48_000, 2)?;
    let started = Instant::now();
    let mut packets = 0;
    let mut first_ms = None;
    let mut max_rms = 0.0f64;
    let mut previous_timestamp = 0;
    while started.elapsed() < Duration::from_secs(args.seconds) {
        let remaining = Duration::from_secs(args.seconds).saturating_sub(started.elapsed());
        let message = match tokio::time::timeout(remaining, control.recv_message()).await {
            Ok(message) => message?,
            Err(_) => break,
        };
        if message.kind != lumina_core::control::MSG_AUDIO_FRAME {
            continue;
        }
        let frame = message.parse_audio_frame()?;
        anyhow::ensure!(
            frame.sample_rate == 48_000 && frame.channels == 2,
            "unexpected native audio format"
        );
        anyhow::ensure!(
            frame.timestamp_us >= previous_timestamp,
            "audio timestamp moved backwards"
        );
        previous_timestamp = frame.timestamp_us;
        let samples = decoder.decode(&frame.samples)?;
        anyhow::ensure!(samples.len() == 1920, "expected one stereo 20ms frame");
        let mean_square =
            samples.iter().map(|v| f64::from(*v).powi(2)).sum::<f64>() / samples.len() as f64;
        max_rms = max_rms.max(mean_square.sqrt());
        first_ms.get_or_insert_with(|| started.elapsed().as_millis());
        packets += 1;
    }
    println!(
        "native_audio packets={packets} first_ms={} max_rms={max_rms:.2} sample_rate=48000 channels=2",
        first_ms.unwrap_or_default()
    );
    anyhow::ensure!(
        packets >= args.seconds * 20,
        "native audio cadence below acceptance floor"
    );
    anyhow::ensure!(
        max_rms >= args.minimum_rms,
        "speaker fixture did not reach native audio decoder"
    );
    if args.exercise_pause {
        set_video(&mut control, false).await?;
        // Drain records already enqueued before the acknowledged pause.
        let grace = Instant::now() + Duration::from_millis(500);
        while let Ok(message) = tokio::time::timeout(
            grace.saturating_duration_since(Instant::now()),
            control.recv_message(),
        )
        .await
        {
            message?;
            if Instant::now() >= grace {
                break;
            }
        }
        println!("native_audio phase=paused");
        let paused = Instant::now() + Duration::from_secs(3);
        while let Ok(message) = tokio::time::timeout(
            paused.saturating_duration_since(Instant::now()),
            control.recv_message(),
        )
        .await
        {
            anyhow::ensure!(
                message?.kind != lumina_core::control::MSG_AUDIO_FRAME,
                "audio continued while paused"
            );
            if Instant::now() >= paused {
                break;
            }
        }
        set_video(&mut control, true).await?;
        let resumed = Instant::now() + Duration::from_secs(3);
        let mut resumed_packets = 0;
        while let Ok(message) = tokio::time::timeout(
            resumed.saturating_duration_since(Instant::now()),
            control.recv_message(),
        )
        .await
        {
            let message = message?;
            if message.kind == lumina_core::control::MSG_AUDIO_FRAME {
                let frame = message.parse_audio_frame()?;
                anyhow::ensure!(
                    decoder.decode(&frame.samples)?.len() == 1920,
                    "resumed audio format changed"
                );
                resumed_packets += 1;
            }
            if Instant::now() >= resumed {
                break;
            }
        }
        anyhow::ensure!(resumed_packets >= 60, "audio did not recover after resume");
        println!("native_audio resumed_packets={resumed_packets} pause_verified=true");
    }
    connection.close(0, b"audio probe complete");
    drain.abort();
    Ok(())
}
