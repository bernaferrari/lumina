//! Bridge encoded capture frames → Lumina `VideoPacket` → MoQT publisher.
//!
//! When an E2EE credential (device password) is supplied, payloads are sealed
//! with the password-derived video key before publishing, so the MoQ relay
//! never sees plaintext video. Subscribers decrypt with the same key.

use lumina_core::protocol::VideoPacket;
use lumina_crypto::{encrypt_video_payload, password_video_key, Encryptor};
use lumina_encode::video::EncodedVideoFrame;
use lumina_moq::{spawn_moq_publisher, DEFAULT_NAMESPACE, DEFAULT_RELAY_PORT};
use lumina_transport::latest::accept_encoded_frame;
use std::path::Path;
use tokio::sync::broadcast;
use url::Url;

pub fn spawn_if_enabled(
    moq_relay: Option<&str>,
    cert_out: &Path,
    packet_tx: &broadcast::Sender<EncodedVideoFrame>,
    e2ee_credential: &[u8],
) {
    let Some(relay) = moq_relay else {
        return;
    };
    let relay_url = parse_relay_url(relay).unwrap_or_else(|| {
        Url::parse(&format!("https://127.0.0.1:{DEFAULT_RELAY_PORT}/")).expect("valid")
    });
    let (video_tx, video_rx) = broadcast::channel::<VideoPacket>(32);
    let mut encoded_rx = packet_tx.subscribe();
    let credential = e2ee_credential.to_vec();

    std::thread::spawn(move || {
        let rt = tokio::runtime::Runtime::new().expect("tokio");
        let mut encryptor =
            (!credential.is_empty()).then(|| Encryptor::new(&password_video_key(&credential)));
        // A broadcast lag or a failed payload transform can lose a decoder
        // reference. Keep the stream silent until a keyframe re-establishes
        // a decodable chain.
        let mut needs_keyframe = true;
        rt.block_on(async move {
            loop {
                match encoded_rx.recv().await {
                    Ok(encoded) => {
                        if !accept_encoded_frame(&mut needs_keyframe, encoded.is_keyframe) {
                            continue;
                        }
                        let (payload, encrypted) = match encryptor.as_mut() {
                            Some(enc) => match encrypt_video_payload(enc, &encoded.data) {
                                Ok(ciphertext) => (ciphertext, true),
                                Err(error) => {
                                    tracing::warn!("MOQ payload encrypt failed: {error}");
                                    needs_keyframe = true;
                                    continue;
                                }
                            },
                            None => (encoded.data, false),
                        };
                        let packet = VideoPacket {
                            timestamp_us: encoded.timestamp_us,
                            width: encoded.width,
                            height: encoded.height,
                            keyframe: encoded.is_keyframe,
                            encrypted,
                            payload,
                        };
                        let _ = video_tx.send(packet);
                    }
                    Err(broadcast::error::RecvError::Lagged(_)) => {
                        needs_keyframe = true;
                    }
                    Err(broadcast::error::RecvError::Closed) => break,
                }
            }
        });
    });
    spawn_moq_publisher(
        relay_url,
        cert_out.to_path_buf(),
        DEFAULT_NAMESPACE,
        video_rx,
    );
    tracing::info!(
        "MOQ publisher started (namespace={DEFAULT_NAMESPACE}, relay={relay}, e2ee={})",
        !e2ee_credential.is_empty()
    );
}

fn parse_relay_url(relay: &str) -> Option<Url> {
    if relay.starts_with("http://") || relay.starts_with("https://") {
        Url::parse(relay).ok()
    } else {
        Url::parse(&format!("https://{relay}/")).ok()
    }
}
