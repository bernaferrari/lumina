//! Authenticated host smoke probe: connect, decode an encrypted video sequence,
//! disconnect, then repeat after a short idle interval.

use std::path::PathBuf;
use std::time::Duration;

use clap::Parser;
use lumina_crypto::{Decryptor, LABEL_VIDEO_S2C};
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
    /// Required decoded images. Use one for a static desktop with idle-frame suppression.
    #[arg(long, default_value_t = 3, value_parser = clap::value_parser!(u32).range(1..=32))]
    frames: u32,
    /// Save one decoded image for local quality diagnosis; never enabled by default.
    #[arg(long)]
    frame_output: Option<PathBuf>,
    #[arg(long, default_value_t = 1920)]
    max_width: u32,
    #[arg(long, default_value_t = 1080)]
    max_height: u32,
    #[arg(long, default_value_t = 12000)]
    bitrate_kbps: u32,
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
    let pin = lumina_transport::HostPin::new(cert.to_vec())?;
    let secret = lumina_transport::client_handshake_pinned(
        &mut control,
        &connection,
        credential.as_bytes(),
        &pin,
    )
    .await?;
    let (codec, _, _) = lumina_transport::session_intent::client_with_cursor_codec_and_profile(
        &mut control,
        lumina_core::control::StreamConfigPayload {
            max_width: args.max_width,
            max_height: args.max_height,
            bitrate_kbps: args.bitrate_kbps,
            max_fps: 60,
            color_space: "SRGB".into(),
        },
    )
    .await?;
    let mut video = connection.accept_video_stream().await?;
    let mut decryptor = Decryptor::new(&secret.key(LABEL_VIDEO_S2C));
    let mut decoder = lumina_decode::VideoDecoder::try_new(codec)?;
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
            if decoded_frames == args.frames {
                if let Some(path) = &args.frame_output {
                    image::save_buffer(
                        path,
                        &decoded.rgba,
                        decoded.width,
                        decoded.height,
                        image::ColorType::Rgba8,
                    )?;
                }
                eprintln!(
                    "received and decoded {} authenticated {}x{} frames",
                    decoded_frames, decoded.width, decoded.height
                );
                break;
            }
        }
    }
    anyhow::ensure!(
        decoded_frames == args.frames,
        "stream did not produce {} decoded images within 32 packets",
        args.frames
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
        if args.frame_output.is_some() {
            break;
        }
        if attempt == 1 {
            tokio::time::sleep(Duration::from_secs(1)).await;
        }
    }
    Ok(())
}
