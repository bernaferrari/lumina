//! Bounded authenticated cursor metadata probe; never injects input or saves pixels.
use clap::Parser;
use lumina_transport::{
    HostPin,
    quic::{QuicClient, QuicConfig},
    tls,
};
use std::{path::PathBuf, time::Duration};
#[derive(Parser)]
struct Args {
    #[arg(long)]
    host: std::net::SocketAddr,
    #[arg(long)]
    cert: PathBuf,
    #[arg(long, env = "LUMINA_DEVICE_PASSWORD")]
    credential: String,
}
#[tokio::main]
async fn main() -> anyhow::Result<()> {
    rustls::crypto::ring::default_provider()
        .install_default()
        .ok();
    let args = Args::parse();
    let cert = tls::load_certificate(&args.cert)?;
    let pin = HostPin::new(cert.to_vec())?;
    let client = QuicClient::with_trusted_cert(QuicConfig::client_for(args.host), &cert)?;
    let connection = client.connect(args.host).await?;
    let mut control = connection.open_control_stream().await?;
    lumina_transport::client_handshake_pinned(
        &mut control,
        &connection,
        args.credential.as_bytes(),
        &pin,
    )
    .await?;
    lumina_transport::session_intent::client_with_cursor_codec_and_profile(
        &mut control,
        lumina_core::control::StreamConfigPayload {
            max_width: 1920,
            max_height: 1080,
            bitrate_kbps: 12000,
            max_fps: 60,
            color_space: "SRGB".into(),
        },
    )
    .await?;
    let mut video = connection.accept_video_stream().await?;
    let drain = tokio::spawn(async move { while video.recv_packet().await.is_ok() {} });
    let until = tokio::time::Instant::now() + Duration::from_secs(15);
    let mut shapes = 0;
    loop {
        let message = match tokio::time::timeout_at(until, control.recv_message()).await {
            Ok(message) => message?,
            Err(_) => break,
        };
        if message.kind == lumina_core::control::MSG_REMOTE_CURSOR {
            let update = lumina_core::remote_cursor::RemoteCursorUpdate::parse(&message)?;
            if update.reset {
                println!("cursor reset");
            }
            if let Some(s) = update.shape {
                let hash = s
                    .rgba
                    .iter()
                    .fold(0u64, |h, b| h.wrapping_mul(31).wrapping_add(*b as u64));
                println!(
                    "cursor shape={}x{} hotspot={},{} hash={hash:x}",
                    s.width, s.height, s.hotspot_x, s.hotspot_y
                );
                shapes += 1;
            }
        }
    }
    connection.close(0, b"cursor probe complete");
    drain.abort();
    anyhow::ensure!(shapes > 0, "No cursor image received");
    Ok(())
}
