//! Key exchange and session-secret derivation for LuminaFlex E2EE.
//!
//! Security properties (this is the fix for the old "session key = SHA-256 of
//! the public host certificate" design, which was decryptable by the relay and
//! any TLS observer):
//!
//! * Keys come from an ephemeral X25519 ECDHE shared secret (forward secrecy).
//! * A **credential** the relay cannot see is mixed into HKDF-Extract, so only
//!   the two endpoints (who both know the credential) can derive the traffic
//!   keys. For relay sessions the credential is the plaintext device password
//!   (the relay stores only its scrypt hash); for direct LAN it is an access
//!   code; for attended support it may be empty (ECDHE-only / TOFU).
//! * The handshake transcript binds the exchanged public keys, preventing
//!   downgrade/reflection.
//! * Per-stream subkeys (see [`LABEL_*`]) give every AEAD channel its own key,
//!   so a monotonic per-channel nonce counter can safely restart at 0 with no
//!   cross-channel nonce collision.

use ring::hkdf::{KeyType, Prk, Salt, HKDF_SHA256};
use ring::rand::{SecureRandom, SystemRandom};
use serde::{Deserialize, Serialize};
use x25519_dalek::{PublicKey, StaticSecret};

use lumina_core::error::{LuminaError, Result};

/// Per-stream key labels. Each AEAD channel derives its own 32-byte key from
/// the session secret so independent monotonic nonce counters never collide.
pub const LABEL_CTRL_C2S: &[u8] = b"lumina-flex-v1/ctrl/c2s";
pub const LABEL_CTRL_S2C: &[u8] = b"lumina-flex-v1/ctrl/s2c";
pub const LABEL_VIDEO_S2C: &[u8] = b"lumina-flex-v1/video/s2c";
pub const LABEL_AUDIO_S2C: &[u8] = b"lumina-flex-v1/audio/s2c";
pub const LABEL_AUDIO_C2S: &[u8] = b"lumina-flex-v1/audio/c2s";
pub const LABEL_AUTH: &[u8] = b"lumina-flex-v1/auth";

/// Length of the proof label appended to the transcript when computing auth.
pub const ROLE_CLIENT: &[u8] = b"client";
pub const ROLE_SERVER: &[u8] = b"server";

struct KeyMaterial(usize);

impl KeyType for KeyMaterial {
    fn len(&self) -> usize {
        self.0
    }
}

/// An X25519 keypair. May be used as a long-lived host identity or generated
/// fresh per handshake for forward secrecy.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct KeyPair {
    pub public_key: Vec<u8>,
    pub secret_key: Vec<u8>,
}

impl KeyPair {
    /// Generate a fresh keypair using the system CSPRNG.
    pub fn generate() -> Result<Self> {
        let rng = SystemRandom::new();
        let mut secret_bytes = [0u8; 32];
        rng.fill(&mut secret_bytes)
            .map_err(|_| LuminaError::Crypto("failed to generate key material".into()))?;
        let secret = StaticSecret::from(secret_bytes);
        let public = PublicKey::from(&secret);
        Ok(Self {
            public_key: public.as_bytes().to_vec(),
            secret_key: secret.to_bytes().to_vec(),
        })
    }

    pub fn public_key_base64(&self) -> String {
        base64::Engine::encode(&base64::engine::general_purpose::STANDARD, &self.public_key)
    }
}

/// The symmetric secret material agreed by a handshake. Every AEAD channel
/// derives an independent key from this via [`SessionSecret::key`].
pub struct SessionSecret {
    prk: Prk,
    transcript: Vec<u8>,
}

impl SessionSecret {
    /// Derive a session secret from an ECDHE shared secret.
    ///
    /// `local` is this side's keypair; `remote_public` is the peer's 32-byte
    /// X25519 public key; `credential` is the shared secret the relay must not
    /// know (device password / access code; empty for ECDHE-only); `transcript`
    /// is the canonical concatenation of the handshake messages.
    pub fn derive(
        local: &KeyPair,
        remote_public: &[u8],
        credential: &[u8],
        transcript: &[u8],
    ) -> Result<Self> {
        let remote_arr: [u8; 32] = remote_public
            .try_into()
            .map_err(|_| LuminaError::Crypto("invalid remote public key length".into()))?;
        let local_arr: [u8; 32] = local
            .secret_key
            .as_slice()
            .try_into()
            .map_err(|_| LuminaError::Crypto("invalid local secret key length".into()))?;

        let local_secret = StaticSecret::from(local_arr);
        let remote_key = PublicKey::from(remote_arr);
        let shared = local_secret.diffie_hellman(&remote_key);

        // HKDF-Extract: salt = ECDHE shared secret, IKM = credential.
        // An attacker without the credential cannot reproduce the PRK even if
        // they observe the entire handshake (e.g. a relaying MITM).
        let salt = Salt::new(HKDF_SHA256, shared.as_bytes());
        let prk = salt.extract(credential);
        Ok(Self {
            prk,
            transcript: transcript.to_vec(),
        })
    }

    /// Derive a 32-byte key for a labeled stream/channel.
    pub fn key(&self, label: &[u8]) -> [u8; 32] {
        let mut key = [0u8; 32];
        let info = [label, self.transcript.as_slice()];
        let okm = self
            .prk
            .expand(&info, KeyMaterial(32))
            .map_err(|_| LuminaError::Crypto("HKDF expand failed".into()))
            .expect("HKDF expand of 32 bytes is always valid for a 32-byte output");
        okm.fill(&mut key)
            .map_err(|_| LuminaError::Crypto("HKDF fill failed".into()))
            .expect("fill into a 32-byte buffer cannot fail");
        key
    }

    /// The authentication key used to prove both endpoints derived the same
    /// secret (and thus both knew the credential).
    pub fn auth_key(&self) -> [u8; 32] {
        self.key(LABEL_AUTH)
    }

    /// Compute a transcript-bound authentication proof for the given role.
    pub fn auth_proof(&self, role: &[u8]) -> Vec<u8> {
        let key = ring::hmac::Key::new(ring::hmac::HMAC_SHA256, &self.auth_key());
        let mut data = self.transcript.clone();
        data.extend_from_slice(role);
        ring::hmac::sign(&key, &data).as_ref().to_vec()
    }

    /// Constant-time verification of a peer's auth proof.
    pub fn verify_auth_proof(&self, role: &[u8], proof: &[u8]) -> bool {
        let key = ring::hmac::Key::new(ring::hmac::HMAC_SHA256, &self.auth_key());
        let mut data = self.transcript.clone();
        data.extend_from_slice(role);
        ring::hmac::verify(&key, &data, proof).is_ok()
    }
}


/// Derive a video channel key directly from a shared credential (used by
/// relay/WebRTC paths that do not run the full ECDHE handshake over a data
/// channel). Relay-resistant: the credential (device password) is unknown to
/// the relay, which only ever sees its scrypt hash. NOTE: unlike the ECDHE
/// path this provides no forward secrecy.
pub fn password_video_key(credential: &[u8]) -> [u8; 32] {
    let salt = ring::hkdf::Salt::new(ring::hkdf::HKDF_SHA256, b"lumina-flex-pw-v1");
    let prk = salt.extract(credential);
    let mut key = [0u8; 32];
    let okm = prk
        .expand(&[LABEL_VIDEO_S2C], KeyMaterial(32))
        .expect("HKDF expand of 32 bytes is always valid");
    okm.fill(&mut key)
        .expect("fill into a 32-byte buffer cannot fail");
    key
}
#[cfg(test)]
mod tests {
    use super::*;

    fn transcript_of(a: &KeyPair, b: &KeyPair) -> Vec<u8> {
        let mut t = a.public_key.clone();
        t.extend_from_slice(&b.public_key);
        t
    }

    #[test]
    fn both_sides_derive_identical_keys() {
        let client = KeyPair::generate().unwrap();
        let host = KeyPair::generate().unwrap();
        let transcript = transcript_of(&client, &host);
        let password = b"correct horse battery staple";

        let client_secret =
            SessionSecret::derive(&client, &host.public_key, password, &transcript).unwrap();
        let host_secret =
            SessionSecret::derive(&host, &client.public_key, password, &transcript).unwrap();

        assert_eq!(
            client_secret.key(LABEL_CTRL_C2S),
            host_secret.key(LABEL_CTRL_C2S)
        );
        assert_eq!(
            client_secret.key(LABEL_VIDEO_S2C),
            host_secret.key(LABEL_VIDEO_S2C)
        );
    }

    #[test]
    fn wrong_credential_yields_different_keys() {
        let client = KeyPair::generate().unwrap();
        let host = KeyPair::generate().unwrap();
        let transcript = transcript_of(&client, &host);

        let with_password =
            SessionSecret::derive(&client, &host.public_key, b"secret", &transcript).unwrap();
        let without_password =
            SessionSecret::derive(&client, &host.public_key, b"", &transcript).unwrap();

        assert_ne!(
            with_password.key(LABEL_CTRL_C2S),
            without_password.key(LABEL_CTRL_C2S)
        );
    }

    #[test]
    fn stream_keys_are_distinct() {
        let client = KeyPair::generate().unwrap();
        let host = KeyPair::generate().unwrap();
        let transcript = transcript_of(&client, &host);
        let secret =
            SessionSecret::derive(&client, &host.public_key, b"k", &transcript).unwrap();

        let a = secret.key(LABEL_CTRL_C2S);
        let b = secret.key(LABEL_CTRL_S2C);
        let c = secret.key(LABEL_VIDEO_S2C);
        assert_ne!(a, b);
        assert_ne!(a, c);
        assert_ne!(b, c);
    }

    #[test]
    fn auth_proof_roundtrip_and_reject() {
        let client = KeyPair::generate().unwrap();
        let host = KeyPair::generate().unwrap();
        let transcript = transcript_of(&client, &host);
        let password = b"p4ssw0rd";

        let client_secret =
            SessionSecret::derive(&client, &host.public_key, password, &transcript).unwrap();
        let host_secret =
            SessionSecret::derive(&host, &client.public_key, password, &transcript).unwrap();

        let client_proof = client_secret.auth_proof(ROLE_CLIENT);
        assert!(host_secret.verify_auth_proof(ROLE_CLIENT, &client_proof));

        // Wrong credential -> proof does not verify.
        let attacker =
            SessionSecret::derive(&host, &client.public_key, b"wrong", &transcript).unwrap();
        assert!(!attacker.verify_auth_proof(ROLE_CLIENT, &client_proof));
    }
}
