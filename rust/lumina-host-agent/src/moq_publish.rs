//! Bridge encoded capture frames → Lumina `VideoPacket` → MoQT publisher.
//!
//! When an E2EE credential (device password) is supplied, payloads are sealed
//! with a per-publish-session video key — the password-derived key re-keyed
//! through HKDF with a random 32-byte salt — before publishing, so the MoQ
//! relay never sees plaintext video and a restarted publisher never reuses a
//! (key, nonce) pair. Every encrypted payload carries the salt as a 36-byte
//! `LMS1` prefix (see `lumina_crypto::split_moq_salt_prefix`); subscribers
//! derive the same key from it before constructing their decryptor.

use lumina_core::protocol::VideoPacket;
use lumina_crypto::{
    encrypt_video_payload, moq_salt_prefix, password_video_key, random_session_salt,
    salted_password_video_key, Encryptor, MOQ_SALT_PREFIX_LEN,
};
use lumina_encode::video::EncodedVideoFrame;
use lumina_moq::{spawn_moq_publisher, DEFAULT_NAMESPACE, DEFAULT_RELAY_PORT};
use lumina_transport::latest::accept_encoded_frame;
use std::path::Path;
use tokio::sync::broadcast;
use url::Url;

/// Per-publish-session E2EE state: the AEAD key is bound to a random salt
/// (see `salted_password_video_key`) so a restarted publisher — whose nonce
/// counter restarts at 0 — never reuses a (key, nonce) pair. `salt: None` is
/// the documented legacy fallback used only if the OS CSPRNG fails.
struct MoqEncryptor {
    salt: Option<[u8; 32]>,
    encryptor: Encryptor,
}

fn new_moq_encryptor(credential: &[u8]) -> MoqEncryptor {
    match random_session_salt() {
        Ok(salt) => MoqEncryptor {
            encryptor: Encryptor::new(&salted_password_video_key(credential, &salt)),
            salt: Some(salt),
        },
        Err(error) => {
            tracing::error!(
                "MOQ session salt generation failed ({error}); falling back to the \
                 unsalted legacy key — restarts may reuse (key, nonce) pairs"
            );
            MoqEncryptor {
                encryptor: Encryptor::new(&password_video_key(credential)),
                salt: None,
            }
        }
    }
}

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
        let mut encryptor = (!credential.is_empty()).then(|| new_moq_encryptor(&credential));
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
                            Some(moq) => {
                                match encrypt_video_payload(&mut moq.encryptor, &encoded.data) {
                                    Ok(ciphertext) => {
                                        // Announce the session salt on EVERY
                                        // encrypted payload (36 bytes): a
                                        // mid-stream subscriber — or one re-keying
                                        // after a publisher restart — derives the
                                        // key without waiting for a keyframe.
                                        let payload = match &moq.salt {
                                            Some(salt) => {
                                                let mut salted = Vec::with_capacity(
                                                    MOQ_SALT_PREFIX_LEN + ciphertext.len(),
                                                );
                                                salted.extend_from_slice(&moq_salt_prefix(salt));
                                                salted.extend_from_slice(&ciphertext);
                                                salted
                                            }
                                            None => ciphertext,
                                        };
                                        (payload, true)
                                    }
                                    Err(error) => {
                                        tracing::warn!("MOQ payload encrypt failed: {error}");
                                        needs_keyframe = true;
                                        continue;
                                    }
                                }
                            }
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
