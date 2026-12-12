//! Key exchange and session-secret derivation for Lumina E2EE.
//!
//! Security properties (this is the fix for the old "session key = SHA-256 of
//! the public host certificate" design, which was decryptable by the relay and
//! any TLS observer):
//!
//! * Keys come from an ephemeral X25519 ECDHE shared secret (forward secrecy).
//! * A **credential** unknown to third parties is mixed into HKDF-Extract, so
//!   only the two endpoints (who both know the credential) can derive the
//!   traffic keys. The credential is the private endpoint credential from a
//!   confirmed local pairing or an owner invitation; relay routing passwords,
//!   support codes and tokens are never used here, so a relay cannot derive
//!   the keys. See docs/SECURITY.md and docs/PROTOCOL.md for the boundary.
//! * The handshake transcript binds the exchanged public keys, preventing
//!   downgrade/reflection.
//! * Per-stream subkeys (see [`LABEL_*`]) give every AEAD channel its own key,
//!   so a monotonic per-channel nonce counter can safely restart at 0 with no
//!   cross-channel nonce collision.

use ring::hkdf::{HKDF_SHA256, KeyType, Prk, Salt};
use ring::rand::{SecureRandom, SystemRandom};
use x25519_dalek::{PublicKey, StaticSecret};
use zeroize::Zeroize;

use lumina_core::error::{LuminaError, Result};

/// Per-stream key labels. Each AEAD channel derives its own 32-byte key from
/// the session secret so independent monotonic nonce counters never collide.
/// Audio has no label of its own: audio frames are control records and use
/// the control keys and their single nonce sequence.
pub const LABEL_CTRL_C2S: &[u8] = b"lumina-v1/ctrl/c2s";
pub const LABEL_CTRL_S2C: &[u8] = b"lumina-v1/ctrl/s2c";
pub const LABEL_VIDEO_S2C: &[u8] = b"lumina-v1/video/s2c";
pub const LABEL_AUTH: &[u8] = b"lumina-v1/auth";

// Rename compatibility (LuminaFlex → Lumina). Pre-rename builds derived with
// the label prefix `lumina-flex-v1/` and the password salt `lumina-flex-pw-v1`.
// No fallback to those legacy strings is accepted, deliberately:
//
// * Every `LABEL_*` above keys a **live** channel: both peers are running the
//   same build and derive identical labels at handshake time. Nothing at rest
//   is ever keyed by a label, so accepting legacy labels on a live path would
//   only add downgrade ambiguity, never recover stored data.
// * Everything persisted at rest is rename-independent by construction: the
//   credential vault and config secrets are AEAD-sealed under a random
//   256-bit device key (Kotlin `SecretCipher` / FFI `secret_seal`, `lfc2:`
//   cipher-tagged prefix for new records, `lfc1:` still read — no KDF label), the relay's device store uses a random sidecar
//   key plus self-describing `scrypt$` password records, and PIN hashes are
//   salted PBKDF2 records. Old installs therefore recover via a filesystem
//   migration (desktop `~/.luminaflex` → `~/.lumina`, which moves the random
//   key file together with the vault DB), not via legacy label acceptance.

/// Domain separation prefix for the hybrid (`X25519` + `ML-KEM-768`)
/// HKDF-Extract salt combiner.
pub const HYBRID_COMBINER_CONTEXT: &[u8] = b"lumina-v1/hybrid-x25519-mlkem768\0";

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
/// fresh per handshake for forward secrecy. The secret half never prints and
/// is wiped when the pair is dropped.
#[derive(Clone)]
pub struct KeyPair {
    pub public_key: Vec<u8>,
    pub secret_key: Vec<u8>,
}

impl std::fmt::Debug for KeyPair {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("KeyPair")
            .field("public_key", &self.public_key)
            .field("secret_key", &"<redacted>")
            .finish()
    }
}

impl Drop for KeyPair {
    fn drop(&mut self) {
        self.secret_key.zeroize();
    }
}

impl KeyPair {
    /// Generate a fresh keypair using the system CSPRNG.
    pub fn generate() -> Result<Self> {
        let rng = SystemRandom::new();
        let mut secret_bytes = [0u8; 32];
        rng.fill(&mut secret_bytes)
            .map_err(|_| LuminaError::Crypto("failed to generate key material".into()))?;
        let secret = StaticSecret::from(secret_bytes);
        secret_bytes.zeroize();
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

/// The X25519 ECDHE half of a [`HybridSecret`]. Wiped on drop.
pub struct EcdhSecret(x25519_dalek::SharedSecret);

impl EcdhSecret {
    /// X25519 agreement between `local` and the peer's 32-byte public key.
    pub fn agree(local: &KeyPair, remote_public: &[u8]) -> Result<Self> {
        let remote_arr: [u8; 32] = remote_public
            .try_into()
            .map_err(|_| LuminaError::Crypto("invalid remote public key length".into()))?;
        let mut local_arr: [u8; 32] = local
            .secret_key
            .as_slice()
            .try_into()
            .map_err(|_| LuminaError::Crypto("invalid local secret key length".into()))?;

        let local_secret = StaticSecret::from(local_arr);
        local_arr.zeroize();
        let remote_key = PublicKey::from(remote_arr);
        let shared = local_secret.diffie_hellman(&remote_key);
        // A low-order (small-subgroup) peer key forces an all-zero shared
        // secret that any observer can compute, collapsing the ECDHE half of
        // the key schedule to the credential alone. Reject it outright.
        if !shared.was_contributory() {
            return Err(LuminaError::Crypto(
                "remote public key is a low-order point".into(),
            ));
        }
        Ok(Self(shared))
    }
}

/// Hybrid classical + post-quantum key agreement (`X25519` + `ML-KEM-768`).
///
/// Combines both shared secrets with [`HYBRID_COMBINER_CONTEXT`] in
/// HKDF-Extract alongside the private endpoint credential, so session
/// confidentiality holds as long as *either* X25519 or ML-KEM-768 remains
/// unbroken. Both underlying secrets are zeroized on drop.
pub struct HybridSecret {
    ecdh: EcdhSecret,
    pq: crate::pq::PqSharedSecret,
}

impl HybridSecret {
    /// Pair an X25519 agreement with an ML-KEM-768 shared secret.
    pub fn new(ecdh: EcdhSecret, pq: crate::pq::PqSharedSecret) -> Self {
        Self { ecdh, pq }
    }

    /// Mix `credential` and bind `transcript` into a [`SessionSecret`].
    ///
    /// Host-side callers compute [`HybridSecret`] once and call this for each
    /// candidate device credential without redoing X25519 or ML-KEM.
    pub fn session_secret(&self, credential: &[u8], transcript: &[u8]) -> SessionSecret {
        let mut combined_salt =
            Vec::with_capacity(HYBRID_COMBINER_CONTEXT.len() + 32 + crate::pq::ML_KEM_768_SS_LEN);
        combined_salt.extend_from_slice(HYBRID_COMBINER_CONTEXT);
        combined_salt.extend_from_slice(self.ecdh.0.as_bytes());
        combined_salt.extend_from_slice(self.pq.as_bytes());
        let salt = Salt::new(HKDF_SHA256, &combined_salt);
        let prk = salt.extract(credential);
        combined_salt.zeroize();
        SessionSecret {
            prk,
            transcript_hash: crate::session::sha256(transcript),
        }
    }
}

/// The symmetric secret material agreed by a handshake. Every AEAD channel
/// derives an independent key from this via [`SessionSecret::key`].
pub struct SessionSecret {
    prk: Prk,
    transcript_hash: [u8; 32],
}

impl SessionSecret {
    /// Derive a 32-byte key for a labeled stream/channel.
    pub fn key(&self, label: &[u8]) -> [u8; 32] {
        let mut key = [0u8; 32];
        let info = [label, self.transcript_hash.as_slice()];
        let okm = self
            .prk
            .expand(&info, KeyMaterial(32))
            .expect("HKDF expand of 32 bytes is always valid for a 32-byte output");
        okm.fill(&mut key)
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
        let mut data = Vec::with_capacity(self.transcript_hash.len() + role.len());
        data.extend_from_slice(&self.transcript_hash);
        data.extend_from_slice(role);
        ring::hmac::sign(&key, &data).as_ref().to_vec()
    }

    /// Constant-time verification of a peer's auth proof.
    pub fn verify_auth_proof(&self, role: &[u8], proof: &[u8]) -> bool {
        let key = ring::hmac::Key::new(ring::hmac::HMAC_SHA256, &self.auth_key());
        let mut data = Vec::with_capacity(self.transcript_hash.len() + role.len());
        data.extend_from_slice(&self.transcript_hash);
        data.extend_from_slice(role);
        ring::hmac::verify(&key, &data, proof).is_ok()
    }
}

/// Derive a video channel key directly from a shared credential. Used only by
/// the experimental MoQ path (`lumina-moq`, developer mode), which has no
/// ECDHE handshake over the media relay; relay/WebRTC sessions run the full
/// handshake instead. NOTE: unlike the ECDHE path this provides no forward
/// secrecy.
pub fn password_video_key(credential: &[u8]) -> [u8; 32] {
    let salt = ring::hkdf::Salt::new(ring::hkdf::HKDF_SHA256, b"lumina-pw-v1");
    let prk = salt.extract(credential);
    let mut key = [0u8; 32];
    let okm = prk
        .expand(&[LABEL_VIDEO_S2C], KeyMaterial(32))
        .expect("HKDF expand of 32 bytes is always valid");
    okm.fill(&mut key)
        .expect("fill into a 32-byte buffer cannot fail");
    key
}

/// HKDF context string binding the MoQ per-publish-session salt derivation.
pub const MOQ_SESSION_SALT_CONTEXT: &[u8] = b"lumina-moq-session-v1";

/// Wire marker prefixing every salted MoQ video payload: `LMS1` || salt(32).
pub const MOQ_SALT_MARKER: &[u8; 4] = b"LMS1";

/// Length of the salt prefix on a salted MoQ payload: marker (4) + salt (32).
pub const MOQ_SALT_PREFIX_LEN: usize = MOQ_SALT_MARKER.len() + 32;

/// Generate a fresh 32-byte per-publish-session salt (CSPRNG).
pub fn random_session_salt() -> Result<[u8; 32]> {
    let rng = SystemRandom::new();
    let mut salt = [0u8; 32];
    rng.fill(&mut salt)
        .map_err(|_| LuminaError::Crypto("failed to generate session salt".into()))?;
    Ok(salt)
}

/// Effective video key for one MoQ publish session: the password-derived key
/// re-keyed through HKDF with a per-session random salt.
///
/// Rationale: [`password_video_key`] is deterministic in the credential, and
/// the AEAD nonce is a monotonic counter that restarts at 0 with every
/// publisher process. Without a per-session key, a restart would replay
/// (key, nonce) pairs — catastrophic for ChaCha20-Poly1305 confidentiality.
/// Deriving the key through a fresh random salt makes every publish session
/// use a distinct key, so counter restarts can never repeat a (key, nonce)
/// pair. Like the unsalted path, this provides no forward secrecy.
pub fn salted_password_video_key(credential: &[u8], session_salt: &[u8; 32]) -> [u8; 32] {
    let mut hkdf_salt = Vec::with_capacity(MOQ_SESSION_SALT_CONTEXT.len() + session_salt.len());
    hkdf_salt.extend_from_slice(MOQ_SESSION_SALT_CONTEXT);
    hkdf_salt.extend_from_slice(session_salt);
    let prk =
        ring::hkdf::Salt::new(HKDF_SHA256, &hkdf_salt).extract(&password_video_key(credential));
    let mut key = [0u8; 32];
    let okm = prk
        .expand(&[LABEL_VIDEO_S2C], KeyMaterial(32))
        .expect("HKDF expand of 32 bytes is always valid");
    okm.fill(&mut key)
        .expect("fill into a 32-byte buffer cannot fail");
    key
}

/// Build the wire prefix announcing a publish session's salt.
pub fn moq_salt_prefix(session_salt: &[u8; 32]) -> [u8; MOQ_SALT_PREFIX_LEN] {
    let mut prefix = [0u8; MOQ_SALT_PREFIX_LEN];
    prefix[..MOQ_SALT_MARKER.len()].copy_from_slice(MOQ_SALT_MARKER);
    prefix[MOQ_SALT_MARKER.len()..].copy_from_slice(session_salt);
    prefix
}

/// Split a salted MoQ payload into `(salt, AEAD record)`.
///
/// `None` means the payload carries no salt marker (a legacy publisher). A
/// legacy record's leading nonce bytes match the marker with probability
/// ~2^-32 per packet; a spurious match merely fails AEAD authentication and
/// the packet is dropped.
pub fn split_moq_salt_prefix(payload: &[u8]) -> Option<(&[u8; 32], &[u8])> {
    if payload.len() <= MOQ_SALT_PREFIX_LEN || payload[..MOQ_SALT_MARKER.len()] != *MOQ_SALT_MARKER
    {
        return None;
    }
    let salt: &[u8; 32] = payload[MOQ_SALT_MARKER.len()..MOQ_SALT_PREFIX_LEN]
        .try_into()
        .expect("marker length checked above");
    Some((salt, &payload[MOQ_SALT_PREFIX_LEN..]))
}
#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn keypair_debug_never_prints_the_secret() {
        let pair = KeyPair {
            public_key: vec![1; 32],
            secret_key: vec![0xAB; 32],
        };
        let printed = format!("{pair:?}");
        assert!(printed.contains("<redacted>"));
        assert!(!printed.contains("171"), "secret bytes leaked: {printed}");
    }

    fn transcript_of(a: &KeyPair, b: &KeyPair) -> Vec<u8> {
        let mut t = a.public_key.clone();
        t.extend_from_slice(&b.public_key);
        t
    }

    fn hex32(hex: &str) -> [u8; 32] {
        let mut out = [0u8; 32];
        for (index, byte) in out.iter_mut().enumerate() {
            *byte = u8::from_str_radix(&hex[index * 2..index * 2 + 2], 16).unwrap();
        }
        out
    }

    /// Encodings of the Curve25519 points of order 1, 2, 4 and 8 and their
    /// non-canonical aliases (the libsodium X25519 blocklist).
    fn low_order_points() -> Vec<[u8; 32]> {
        let base = [
            "0000000000000000000000000000000000000000000000000000000000000000",
            "0100000000000000000000000000000000000000000000000000000000000000",
            "e0eb7a7c3b41b8ae1656e3faf19fc46ada098deb9c32b1fd866205165f49b800",
            "5f9c95bca3508c24b1d0b1559c83ef5b04445cc4581c8e86d8224eddd09f1157",
            "ecffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f",
            "edffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f",
            "eeffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f",
        ];
        let mut points: Vec<[u8; 32]> = base.iter().map(|hex| hex32(hex)).collect();
        // X25519 ignores bit 255, so the high-bit aliases are equally weak.
        let aliases: Vec<[u8; 32]> = points
            .iter()
            .map(|point| {
                let mut alias = *point;
                alias[31] |= 0x80;
                alias
            })
            .collect();
        points.extend(aliases);
        points
    }

    fn hybrid_pair(client: &KeyPair, host: &KeyPair) -> (HybridSecret, HybridSecret) {
        let pq = crate::pq::PqKeyPair::generate().unwrap();
        let (ct, host_pq) = crate::pq::pq_encapsulate(&pq.encapsulation_key_bytes()).unwrap();
        let client_pq = pq.decapsulate(&ct).unwrap();
        let client_ecdh = EcdhSecret::agree(client, &host.public_key).unwrap();
        let host_ecdh = EcdhSecret::agree(host, &client.public_key).unwrap();
        (
            HybridSecret::new(client_ecdh, client_pq),
            HybridSecret::new(host_ecdh, host_pq),
        )
    }

    #[test]
    fn low_order_remote_keys_are_rejected() {
        let local = KeyPair::generate().unwrap();
        for point in low_order_points() {
            let result = EcdhSecret::agree(&local, &point);
            assert!(
                matches!(result, Err(LuminaError::Crypto(ref message)) if message.contains("low-order")),
                "low-order point {point:02x?} must be rejected"
            );
        }
        // A genuine peer key still agrees.
        let peer = KeyPair::generate().unwrap();
        assert!(EcdhSecret::agree(&local, &peer.public_key).is_ok());
    }

    #[test]
    fn both_sides_derive_identical_keys() {
        let client = KeyPair::generate().unwrap();
        let host = KeyPair::generate().unwrap();
        let transcript = transcript_of(&client, &host);
        let password = b"correct horse battery staple";
        let (client_hybrid, host_hybrid) = hybrid_pair(&client, &host);

        let client_secret = client_hybrid.session_secret(password, &transcript);
        let host_secret = host_hybrid.session_secret(password, &transcript);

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
        let (client_hybrid, _) = hybrid_pair(&client, &host);

        let with_password = client_hybrid.session_secret(b"secret", &transcript);
        let without_password = client_hybrid.session_secret(b"", &transcript);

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
        let (client_hybrid, _) = hybrid_pair(&client, &host);
        let secret = client_hybrid.session_secret(b"k", &transcript);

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
        let (client_hybrid, host_hybrid) = hybrid_pair(&client, &host);

        let client_secret = client_hybrid.session_secret(password, &transcript);
        let host_secret = host_hybrid.session_secret(password, &transcript);

        let client_proof = client_secret.auth_proof(ROLE_CLIENT);
        assert!(host_secret.verify_auth_proof(ROLE_CLIENT, &client_proof));

        // Wrong credential -> proof does not verify.
        let attacker = host_hybrid.session_secret(b"wrong", &transcript);
        assert!(!attacker.verify_auth_proof(ROLE_CLIENT, &client_proof));
    }

    #[test]
    fn salted_sessions_never_share_keys() {
        let credential = b"device-password";
        let salt_a = random_session_salt().unwrap();
        let salt_b = random_session_salt().unwrap();
        assert_ne!(salt_a, salt_b, "CSPRNG salts must not collide");

        let key_a = salted_password_video_key(credential, &salt_a);
        let key_b = salted_password_video_key(credential, &salt_b);
        // Same credential, different session => different AEAD key: a
        // restarted publisher never repeats a (key, nonce) pair.
        assert_ne!(key_a, key_b);
        // Deterministic within one session (subscriber derives the same key).
        assert_eq!(key_a, salted_password_video_key(credential, &salt_a));
        // Distinct from the legacy unsalted key and across credentials.
        assert_ne!(key_a, password_video_key(credential));
        assert_ne!(key_a, salted_password_video_key(b"other", &salt_a));
    }

    #[test]
    fn salted_sessions_encrypt_identically_but_differ() {
        use crate::cipher::Encryptor;

        let credential = b"device-password";
        let plaintext = b"identical keyframe payload".to_vec();
        let mut session_a = Encryptor::new(&salted_password_video_key(
            credential,
            &random_session_salt().unwrap(),
        ));
        let mut session_b = Encryptor::new(&salted_password_video_key(
            credential,
            &random_session_salt().unwrap(),
        ));
        // Both sessions start their nonce counter at 0; only the per-session
        // key differs, so the ciphertexts must differ.
        assert_ne!(
            session_a.encrypt(&plaintext).unwrap(),
            session_b.encrypt(&plaintext).unwrap()
        );
    }

    #[test]
    fn moq_salt_prefix_round_trips() {
        let salt = random_session_salt().unwrap();
        let mut payload = moq_salt_prefix(&salt).to_vec();
        payload.extend_from_slice(&[0xAB; 64]);
        let (split_salt, record) = split_moq_salt_prefix(&payload).unwrap();
        assert_eq!(split_salt, &salt);
        assert_eq!(record, &payload[MOQ_SALT_PREFIX_LEN..]);
    }

    #[test]
    fn legacy_records_carry_no_salt_prefix() {
        // nonce(12) || ciphertext: must not parse as a salted payload.
        let mut legacy = vec![0x11; 12];
        legacy.extend_from_slice(&[0x22; 32]);
        assert!(split_moq_salt_prefix(&legacy).is_none());
        // Marker without a full salt + record is not a salted payload either.
        assert!(split_moq_salt_prefix(&moq_salt_prefix(&[7; 32])).is_none());
    }
}
