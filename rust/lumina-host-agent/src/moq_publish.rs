//! Bridge encoded capture frames → Lumina `VideoPacket` → MoQT publisher.

use lumina_core::protocol::VideoPacket;
use lumina_encode::video::EncodedVideoFrame;
use lumina_moq::{spawn_moq_publisher, DEFAULT_NAMESPACE, DEFAULT_RELAY_PORT};
use std::path::PathBuf;
use tokio::sync::broadcast;
use url::Url;

pub fn spawn_if_enabled(
    moq_relay: Option<&str>,
    cert_out: &PathBuf,
    packet_tx: &broadcast::Sender<EncodedVideoFrame>,
) {
    let Some(relay) = moq_relay else {
        return;
    };
    let relay_url = parse_relay_url(relay).unwrap_or_else(|| {
        Url::parse(&format!("https://127.0.0.1:{DEFAULT_RELAY_PORT}/")).expect("valid")
    });
    let (video_tx, video_rx) = broadcast::channel::<VideoPacket>(32);
    let mut encoded_rx = packet_tx.subscribe();
    std::thread::spawn(move || {
        let rt = tokio::runtime::Runtime::new().expect("tokio");
        rt.block_on(async move {
            loop {
                match encoded_rx.recv().await {
                    Ok(encoded) => {
                        let packet = VideoPacket {
                            timestamp_us: encoded.timestamp_us,
                            width: encoded.width,
                            height: encoded.height,
                            keyframe: encoded.is_keyframe,
                            encrypted: false,
                            payload: encoded.data,
                        };
                        let _ = video_tx.send(packet);
                    }
                    Err(broadcast::error::RecvError::Lagged(_)) => continue,
                    Err(broadcast::error::RecvError::Closed) => break,
                }
            }
        });
    });
    spawn_moq_publisher(relay_url, cert_out.clone(), DEFAULT_NAMESPACE, video_rx);
    tracing::info!("MOQ publisher started (namespace={DEFAULT_NAMESPACE}, relay={relay})");
}

fn parse_relay_url(relay: &str) -> Option<Url> {
    if relay.starts_with("http://") || relay.starts_with("https://") {
        Url::parse(relay).ok()
    } else {
        Url::parse(&format!("https://{relay}/")).ok()
    }
}