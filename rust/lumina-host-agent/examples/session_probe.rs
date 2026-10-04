//! Authenticated host smoke probe: connect, decode an encrypted video sequence,
//! disconnect, then repeat after a short idle interval.

use std::path::PathBuf;
use std::time::Duration;

use clap::Parser;
use lumina_crypto::{Decryptor, LABEL_VIDEO_S2C};
use lumina_transport::client_handshake;
use lumina_transport::quic::{QuicClient, QuicConfig};
use lumina_transport::tls;

#[derive(Parser, Debug)]
struct Args {
    #[arg(long)]
    host: std::net::SocketAddr,
    #[arg(long, default_value = "config/host-cert.der")]
    cert: PathBuf,
    #[arg(long, env = "LUMINA_DEVICE_PASSWORD")]
    credential: Option<String>,
    #[arg(long)]
    credential_file: Option<PathBuf>,
}

async fn probe_once(args: &Args) -> anyhow::Result<()> {
    let cert = tls::load_certificate(&args.cert)?;
    let client = QuicClient::with_trusted_cert(QuicConfig::client_for(args.host), &cert)?;
    let connection = client.connect(args.host).await?;
    let mut control = connection.open_control_stream().await?;
    let credential = if let Some(path) = &args.credential_file {
        std::fs::read_to_string(path)?.trim().to_owned()
    } else {
        args.credential.clone().unwrap_or_default()
    };
    let secret = client_handshake(&mut control, credential.as_bytes()).await?;
    lumina_transport::session_intent::client(&mut control, true).await?;
    let mut video = connection.accept_video_stream().await?;
    let mut decryptor = Decryptor::new(&secret.key(LABEL_VIDEO_S2C));
    let mut decoder =
        lumina_decode::VideoDecoder::try_new(lumina_core::capabilities::VideoCodec::Av1)?;
    let mut decoded_frames = 0;
    // dav1d also buffers frames for threaded decoding. Verify a short decoded
    // sequence, retaining every encoded reference frame along the way.
    for index in 0..32 {
        let packet = video.recv_packet().await?;
        anyhow::ensure!(
            packet.encrypted,
            "host returned an unencrypted video packet"
        );
        if index == 0 {
            anyhow::ensure!(packet.keyframe, "first host packet was not a keyframe");
        }
        let plaintext = lumina_crypto::decrypt_video_packet(&mut decryptor, &packet)?;
        anyhow::ensure!(!plaintext.is_empty(), "decrypted frame is empty");
        if let Some(decoded) = decoder.decode(
            &plaintext,
            packet.timestamp_us,
            packet.width,
            packet.height,
            packet.keyframe,
        )? {
            anyhow::ensure!(
                decoded.width == packet.width && decoded.height == packet.height,
                "decoded dimensions differ from packet"
            );
            decoded_frames += 1;
            if decoded_frames == 3 {
                eprintln!(
                    "received and decoded 3 authenticated {}x{} AV1 frames",
                    decoded.width, decoded.height
                );
                break;
            }
        }
    }
    anyhow::ensure!(
        decoded_frames == 3,
        "stream did not produce 3 decoded images within 32 packets"
    );
    connection.close(0, b"session probe complete");
    Ok(())
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    rustls::crypto::ring::default_provider()
        .install_default()
        .ok();
    let args = Args::parse();
    for attempt in 1..=2 {
        tokio::time::timeout(Duration::from_secs(30), probe_once(&args))
            .await
            .map_err(|_| anyhow::anyhow!("session probe timed out on attempt {attempt}"))??;
        if attempt == 1 {
            tokio::time::sleep(Duration::from_secs(1)).await;
        }
    }
    Ok(())
}
