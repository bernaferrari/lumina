//! Bridge encoded capture frames → Lumina `VideoPacket` → MoQT publisher.
//!
//! When an E2EE credential (device password) is supplied, payloads are sealed
//! with a per-publish-session video key — the password-derived key re-keyed
//! through HKDF with a random 32-byte salt — before publishing, so the MoQ
//! relay never sees plaintext video and a restarted publisher never reuses a
//! (key, nonce) pair. Every encrypted payload carries the salt as a 36-byte
//! `LMS1` prefix (see `lumina_crypto::split_moq_salt_prefix`); subscribers
//! derive the same key from it before constructing their decryptor.

use anyhow::anyhow;
use lumina_core::protocol::VideoPacket;
use lumina_crypto::{
    encrypt_video_payload, moq_salt_prefix, random_session_salt, salted_password_video_key,
    Encryptor, MOQ_SALT_PREFIX_LEN,
};
use lumina_encode::video::EncodedVideoFrame;
use lumina_moq::{spawn_moq_publisher, DEFAULT_NAMESPACE, DEFAULT_RELAY_PORT};
use lumina_transport::latest::accept_encoded_frame;
use std::path::Path;
use tokio::sync::broadcast;
use url::Url;

/// Per-publish-session E2EE state: the AEAD key is bound to a random salt
/// (see `salted_password_video_key`) so a restarted publisher — whose nonce
/// counter restarts at 0 — never reuses a (key, nonce) pair. The salt is
/// mandatory: there is no unsalted fallback, because a publisher restarted
/// on it would replay (key, nonce) pairs.
struct MoqEncryptor {
    salt: [u8; 32],
    encryptor: Encryptor,
}

impl std::fmt::Debug for MoqEncryptor {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        // The salt is public (it prefixes every encrypted payload); the
        // encryptor itself has no observable state worth printing.
        f.debug_struct("MoqEncryptor")
            .field("salt", &self.salt)
            .finish()
    }
}

/// Fresh key material is mandatory: if the OS CSPRNG cannot provide a
/// session salt, encrypted publication must refuse to start rather than
/// fall back to the unsalted legacy key.
fn new_moq_encryptor(credential: &[u8]) -> anyhow::Result<MoqEncryptor> {
    moq_encryptor_from_salt(credential, random_session_salt())
}

/// Test seam: the salt result is injected so a failing RNG is exercisable.
fn moq_encryptor_from_salt(
    credential: &[u8],
    salt: lumina_core::error::Result<[u8; 32]>,
) -> anyhow::Result<MoqEncryptor> {
    let salt = salt.map_err(|error| {
        anyhow!("session salt generation failed ({error}); refusing to start encrypted publication")
    })?;
    Ok(MoqEncryptor {
        encryptor: Encryptor::new(&salted_password_video_key(credential, &salt)),
        salt,
    })
}

/// Encryption state for a publication start: `None` when E2EE is disabled
/// (empty credential), a freshly salted encryptor otherwise. RNG failure is
/// an error — the caller aborts publication; it must never fall back.
fn publication_encryptor(credential: &[u8]) -> anyhow::Result<Option<MoqEncryptor>> {
    if credential.is_empty() {
        return Ok(None);
    }
    new_moq_encryptor(credential).map(Some)
}

/// Test seam mirroring [`publication_encryptor`] with an injected salt.
#[cfg(test)]
fn publication_encryptor_with(
    credential: &[u8],
    salt: lumina_core::error::Result<[u8; 32]>,
) -> anyhow::Result<Option<MoqEncryptor>> {
    if credential.is_empty() {
        return Ok(None);
    }
    moq_encryptor_from_salt(credential, salt).map(Some)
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
    // Build the encryptor BEFORE anything is spawned. Without fresh key
    // material, encrypted publication refuses to start outright — no
    // publisher thread, no relay connection — instead of publishing with
    // reused key material.
    let encryptor = match publication_encryptor(e2ee_credential) {
        Ok(encryptor) => encryptor,
        Err(error) => {
            tracing::error!("not starting MOQ publication for {relay}: {error:#}");
            return;
        }
    };
    let relay_url = parse_relay_url(relay).unwrap_or_else(|| {
        Url::parse(&format!("https://127.0.0.1:{DEFAULT_RELAY_PORT}/")).expect("valid")
    });
    let (video_tx, video_rx) = broadcast::channel::<VideoPacket>(32);
    let mut encoded_rx = packet_tx.subscribe();

    std::thread::spawn(move || {
        let rt = tokio::runtime::Runtime::new().expect("tokio");
        let mut encryptor = encryptor;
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
                                        let mut payload = Vec::with_capacity(
                                            MOQ_SALT_PREFIX_LEN + ciphertext.len(),
                                        );
                                        payload.extend_from_slice(&moq_salt_prefix(&moq.salt));
                                        payload.extend_from_slice(&ciphertext);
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

#[cfg(test)]
mod tests {
    use super::*;
    use lumina_core::error::LuminaError;

    #[test]
    fn rng_failure_refuses_publication_start() {
        // Injected CSPRNG failure: no encryptor is constructed and the
        // publication-level decision is an error — spawn_if_enabled aborts
        // before spawning the publisher thread or dialing the relay.
        let decision = publication_encryptor_with(
            b"device-credential",
            Err(LuminaError::Crypto("injected RNG failure".into())),
        );
        let error = decision.expect_err("publication must refuse without fresh key material");
        assert!(
            error.to_string().contains("refusing"),
            "error should state the refusal: {error}"
        );
    }

    #[test]
    fn empty_credential_publishes_unencrypted_without_rng() {
        // E2EE disabled stays allowed; it draws no RNG and cannot fail.
        assert!(
            publication_encryptor_with(b"", Err(LuminaError::Crypto("injected".into())))
                .unwrap()
                .is_none()
        );
    }

    #[test]
    fn fresh_salt_builds_salted_encryptor() {
        let moq = publication_encryptor_with(b"device-credential", Ok([7u8; 32]))
            .unwrap()
            .expect("encryptor constructed from fresh salt");
        assert_eq!(moq.salt, [7u8; 32]);
    }
}
