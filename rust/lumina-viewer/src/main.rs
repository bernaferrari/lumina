use std::net::SocketAddr;
use std::path::PathBuf;
use std::time::Instant;

use clap::Parser;
use lumina_crypto::{Decryptor, LABEL_VIDEO_S2C};
use lumina_decode::VideoDecoder;
use lumina_transport::client_handshake;
use lumina_transport::latest::LatestSlot;
use lumina_transport::quic::{QuicClient, QuicConfig};
use lumina_transport::tls;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::Duration;
use tracing::{info, warn};
use tracing_subscriber::EnvFilter;

#[derive(Parser, Debug)]
#[command(name = "lumina-viewer", about = "LuminaFlex QUIC + AV1 viewer demo")]
struct Args {
    #[arg(long, default_value = "127.0.0.1:4433")]
    host: SocketAddr,

    #[arg(long, default_value = "0.0.0.0:0")]
    bind: SocketAddr,

    #[arg(long, default_value = "config/host-cert.der")]
    cert: PathBuf,

    #[arg(long, env = "LUMINA_DEVICE_PASSWORD")]
    device_password: Option<String>,
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(EnvFilter::from_default_env().add_directive("lumina=info".parse()?))
        .init();

    let args = Args::parse();
    info!("connecting to host at {}", args.host);

    let host_cert = tls::load_certificate(&args.cert)?;
    let client = QuicClient::with_trusted_cert(
        QuicConfig {
            bind_addr: args.bind,
            ..Default::default()
        },
        &host_cert,
    )?;
    let connection = client.connect(args.host).await?;
    let mut control = connection.open_control_stream().await?;
    let secret = client_handshake(
        &mut control,
        args.device_password
            .as_deref()
            .unwrap_or_default()
            .as_bytes(),
    )
    .await?;
    lumina_transport::session_intent::client(&mut control, true).await?;
    let mut stream = connection.accept_video_stream().await?;
    let latest = Arc::new(LatestSlot::new());
    let latest_reader = latest.clone();
    let shutdown = Arc::new(AtomicBool::new(false));

    let shutdown_flag = shutdown.clone();
    let mut decryptor = Decryptor::new(&secret.key(LABEL_VIDEO_S2C));
    tokio::spawn(async move {
        loop {
            match stream.recv_packet().await {
                Ok(mut packet) if packet.encrypted => {
                    match decryptor.decrypt_packet(&packet.payload) {
                        Ok(payload) if !payload.is_empty() => {
                            packet.payload = payload;
                            packet.encrypted = false;
                            latest.publish(packet);
                        }
                        _ => {
                            warn!("encrypted video packet failed authentication");
                            shutdown_flag.store(true, Ordering::Relaxed);
                            break;
                        }
                    }
                }
                Ok(_) => {
                    warn!("refusing unencrypted video packet");
                    shutdown_flag.store(true, Ordering::Relaxed);
                    break;
                }
                Err(error) => {
                    warn!("stream closed: {error}");
                    shutdown_flag.store(true, Ordering::Relaxed);
                    break;
                }
            }
        }
    });

    use lumina_core::capabilities::VideoCodec;
    let mut decoder = VideoDecoder::try_new(VideoCodec::Av1)
        .map_err(|error| anyhow::anyhow!("software AV1 decoder unavailable: {error}"))?;
    if decoder.uses_hardware_decode() {
        info!("macOS VideoToolbox hardware decode active");
    } else {
        info!("software decode active (dav1d/libvpx)");
    }
    let started = Instant::now();
    let mut frames = 0u64;
    let mut bytes = 0u64;
    let mut last_timestamp = 0u64;

    loop {
        let Some(packet) = latest_reader.try_take() else {
            if shutdown.load(Ordering::Relaxed) {
                break;
            }
            thread::sleep(Duration::from_millis(2));
            continue;
        };
        if packet.timestamp_us <= last_timestamp {
            continue;
        }
        last_timestamp = packet.timestamp_us;
        bytes += u64::try_from(packet.payload.len()).unwrap_or(u64::MAX);
        if let Some(decoded) = decoder.decode(
            &packet.payload,
            packet.timestamp_us,
            packet.width,
            packet.height,
            packet.keyframe,
        )? {
            frames += 1;
            if frames.is_multiple_of(30) {
                let elapsed_ms = started.elapsed().as_millis().max(1);
                let fps_times_10 =
                    frames.saturating_mul(10_000) / u64::try_from(elapsed_ms).unwrap_or(u64::MAX);
                let mbps_times_100 =
                    bytes.saturating_mul(800) / u64::try_from(elapsed_ms).unwrap_or(u64::MAX);
                info!(
                    "decoded {}x{} frame #{frames} · {}.{} fps · {}.{} Mbps · rtt {:.1} ms",
                    decoded.width,
                    decoded.height,
                    fps_times_10 / 10,
                    fps_times_10 % 10,
                    mbps_times_100 / 100,
                    mbps_times_100 % 100,
                    connection.rtt_ms()
                );
            }
        }
    }

    Ok(())
}
