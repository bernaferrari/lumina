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
}

fn percentile(values: &mut [f64], quantile: f64) -> f64 {
    if values.is_empty() {
        return 0.0;
    }
    values.sort_by(f64::total_cmp);
    values[((values.len() - 1) as f64 * quantile).round() as usize]
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    rustls::crypto::ring::default_provider()
        .install_default()
        .ok();
    let args = Args::parse();
    let codec = match args.codec.as_str() {
        "av1" => lumina_core::capabilities::VideoCodec::Av1,
        "h264" => lumina_core::capabilities::VideoCodec::H264,
        "hevc" => lumina_core::capabilities::VideoCodec::H265,
        _ => anyhow::bail!("codec must be av1, h264, or hevc"),
    };
    anyhow::ensure!(
        (1..=300).contains(&args.seconds),
        "seconds must be between 1 and 300"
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
    let mut video = connection.accept_video_stream().await?;
    let mut decryptor = Decryptor::new(&secret.key(LABEL_VIDEO_S2C));
    let mut decoder = lumina_decode::VideoDecoder::try_new(codec)?;
    let mut packets = 0u64;
    let mut decoded = 0u64;
    let mut bytes = 0u64;
    let mut first_decoded_ms = None;
    let mut last_frame = None;
    let mut intervals_ms = Vec::new();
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
        let plaintext = decryptor.decrypt_packet(&packet.payload)?;
        if let Some(frame) = decoder.decode(
            &plaintext,
            packet.timestamp_us,
            packet.width,
            packet.height,
            packet.keyframe,
        )? {
            let now = Instant::now();
            if let Some(previous) = last_frame {
                intervals_ms.push(now.duration_since(previous).as_secs_f64() * 1000.0);
            }
            last_frame = Some(now);
            first_decoded_ms.get_or_insert_with(|| now.duration_since(start).as_millis());
            dimensions = (frame.width, frame.height);
            decoded += 1;
        }
    }
    let elapsed = start.elapsed().as_secs_f64();
    anyhow::ensure!(decoded > 0, "no frames decoded");
    let p50 = percentile(&mut intervals_ms, 0.50);
    let p95 = percentile(&mut intervals_ms, 0.95);
    println!(
        "native codec={codec:?} decoded={} packets={} width={} height={} elapsed_s={:.2} fps={:.2} first_decoded_ms={} interval_p50_ms={:.2} interval_p95_ms={:.2} payload_mbps={:.2} quic_rtt_ms={:.2} silent_5s_intervals={silent_intervals}",
        decoded, packets, dimensions.0, dimensions.1, elapsed, decoded as f64 / elapsed,
        first_decoded_ms.unwrap_or_default(), p50, p95,
        (bytes as f64 * 8.0) / elapsed / 1_000_000.0, connection.rtt_ms(),
    );
    connection.close(0, b"video bakeoff complete");
    Ok(())
}
