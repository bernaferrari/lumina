//! Authenticated post-quantum hybrid key-exchange handshake for Lumina sessions.
//!
//! Wire flow over the control stream, before any normal control traffic. Each
//! message is JSON carried in one plaintext `MSG_HANDSHAKE` (kind 18) control
//! message (`lumina_transport::handshake`); [`encode_frame`]/[`decode_frame`]
//! are a standalone length-prefixed encoding kept for tests and fuzzing:
//!
//! ```text
//!   viewer                                                 host
//!   ClientHello{v1, x25519_pub, rand, kem_pub, bound} ->
//!                                                     <-   ServerHello{v1, x25519_pub, rand, kem_ct, bound}
//!   AuthProof{ client -> proof }                      ->   (host verifies; aborts on mismatch)
//!                                                     <-   AuthProof{ server -> proof [, cert, sig] }
//! ```
//!
//! Every session performs a hybrid post-quantum key exchange (`X25519` ECDHE +
//! FIPS 203 `ML-KEM-768`), combining both shared secrets in HKDF-Extract with
//! the private endpoint credential and binding the full transcript (including
//! both ephemeral keys, randoms, KEM public key, KEM ciphertext, and `bound`
//! flag). When `bound` is true (pinned QUIC / MoQ / native WebRTC), the
//! transcript also ends with [`HandshakeBinding`] (outer TLS/DTLS channel
//! binding + SHA-256 of the pinned host certificate) and the host's final
//! message carries its certificate and signature over [`host_signature_message`].

use base64::Engine;
use serde::{Deserialize, Serialize};

use lumina_core::error::{LuminaError, Result};
use ring::rand::SecureRandom;

use crate::keys::{EcdhSecret, HybridSecret, KeyPair, ROLE_CLIENT, ROLE_SERVER, SessionSecret};
use crate::pq::{ML_KEM_768_CT_LEN, ML_KEM_768_EK_LEN, PqKeyPair, pq_encapsulate};

/// The single Lumina handshake protocol version (`X25519` + `ML-KEM-768`).
pub const HANDSHAKE_VERSION: u8 = 1;
pub const HANDSHAKE_RANDOM_LEN: usize = 32;
/// Domain separation for the bound host signature.
pub const HOST_SIGNATURE_CONTEXT: &[u8] = b"Lumina handshake v1 host signature\0";

/// What a bound transcript includes besides the two hellos. Each side computes
/// it from its own view; under an active attack the views differ and every
/// proof fails.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct HandshakeBinding {
    /// TLS exporter (QUIC) or hash of both DTLS fingerprints (WebRTC).
    pub channel: [u8; 32],
    /// SHA-256 of the host certificate DER: the host's own, or the viewer's pin.
    pub host_certificate_sha256: [u8; 32],
}

/// A peer that failed authentication (host-side abort reason).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum AuthFailure {
    /// The credential did not match (wrong password / unauthorized viewer).
    Unauthorized,
    /// Protocol/message error during the handshake.
    Malformed,
}

/// One frame on the handshake stream: 4-byte LE length + JSON body.
pub fn encode_frame<T: Serialize>(message: &T) -> Result<Vec<u8>> {
    let body = serde_json::to_vec(message).map_err(|e| LuminaError::Crypto(e.to_string()))?;
    let len =
        u32::try_from(body.len()).map_err(|_| LuminaError::Crypto("frame too large".into()))?;
    let mut out = Vec::with_capacity(4 + body.len());
    out.extend_from_slice(&len.to_le_bytes());
    out.extend_from_slice(&body);
    Ok(out)
}

/// Decode one length-prefixed JSON frame from a buffered body. Returns the
/// parsed message and the number of bytes consumed.
pub fn decode_frame<T: for<'de> Deserialize<'de>>(buf: &[u8]) -> Result<(T, usize)> {
    if buf.len() < 4 {
        return Err(LuminaError::Crypto("handshake frame truncated".into()));
    }
    let len = usize::try_from(u32::from_le_bytes(buf[..4].try_into().unwrap_or([0; 4])))
        .map_err(|_| LuminaError::Crypto("handshake frame length overflow".into()))?;
    let end = 4_usize
        .checked_add(len)
        .ok_or_else(|| LuminaError::Crypto("handshake frame length overflow".into()))?;
    if buf.len() < end {
        return Err(LuminaError::Crypto("handshake frame body truncated".into()));
    }
    let body = &buf[4..end];
    let message: T =
        serde_json::from_slice(body).map_err(|e| LuminaError::Crypto(e.to_string()))?;
    Ok((message, end))
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ClientHello {
    pub version: u8,
    pub pubkey: String,
    pub random: String,
    /// `b64(ML-KEM-768 encapsulation key, 1184 bytes)`.
    pub kem_pubkey: String,
    /// True when binding the outer TLS/DTLS channel and pinned host certificate.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub bound: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ServerHello {
    pub version: u8,
    pub pubkey: String,
    pub random: String,
    /// `b64(ML-KEM-768 ciphertext, 1088 bytes)`.
    pub kem_ciphertext: String,
    /// Must match `ClientHello.bound`.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub bound: bool,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct AuthProof {
    pub proof: String,
    /// Bound server proof only: `b64(host certificate DER)`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub certificate: Option<String>,
    /// Bound server proof only: TLS 1.3 `SignatureScheme` code point.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub signature_scheme: Option<u16>,
    /// Bound server proof only: `b64(signature over host_signature_message)`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub signature: Option<String>,
}

impl ClientHello {
    /// An unbound post-quantum hybrid hello (used by unpinned browser WebRTC viewers).
    pub fn new(keypair: &KeyPair, pq_keypair: &PqKeyPair) -> Result<Self> {
        Ok(Self {
            version: HANDSHAKE_VERSION,
            pubkey: keypair.public_key_base64(),
            random: random_b64()?,
            kem_pubkey: pq_keypair.encapsulation_key_base64(),
            bound: false,
        })
    }

    /// A channel- and host-bound post-quantum hybrid hello (pinned QUIC / MoQ / native WebRTC).
    pub fn new_bound(keypair: &KeyPair, pq_keypair: &PqKeyPair) -> Result<Self> {
        Ok(Self {
            bound: true,
            ..Self::new(keypair, pq_keypair)?
        })
    }
}

impl ServerHello {
    /// Answer `client` with the ML-KEM-768 ciphertext encapsulated to
    /// `client.kem_pubkey` and matching `client.bound`.
    pub fn answering(keypair: &KeyPair, client: &ClientHello, ciphertext: &[u8]) -> Result<Self> {
        if ciphertext.len() != ML_KEM_768_CT_LEN {
            return Err(LuminaError::Crypto(
                "invalid ML-KEM-768 ciphertext length".into(),
            ));
        }
        Ok(Self {
            version: HANDSHAKE_VERSION,
            pubkey: keypair.public_key_base64(),
            random: random_b64()?,
            kem_ciphertext: b64_encode(ciphertext),
            bound: client.bound,
        })
    }
}

/// Canonical unbound transcript (2,404 bytes).
pub fn transcript(client: &ClientHello, server: &ServerHello) -> Result<Vec<u8>> {
    transcript_for(client, server, None)
}

/// Canonical transcript binding both hellos and (when `bound`) the outer
/// channel + pinned host certificate hash.
///
/// Layout:
/// `client.version(1) || client.bound(1) || cp(32) || cr(32) || kem_pk(1184) ||`
/// `server.version(1) || server.bound(1) || sp(32) || sr(32) || kem_ct(1088)`
/// `[|| channel(32) || host_cert_sha256(32)]`
pub fn transcript_for(
    client: &ClientHello,
    server: &ServerHello,
    binding: Option<&HandshakeBinding>,
) -> Result<Vec<u8>> {
    if client.version != HANDSHAKE_VERSION || server.version != HANDSHAKE_VERSION {
        return Err(LuminaError::NegotiationFailed(
            "Update Lumina on both devices to establish this secure connection".into(),
        ));
    }
    if client.bound != server.bound || client.bound != binding.is_some() {
        return Err(LuminaError::Auth(
            "handshake channel-binding mismatch".into(),
        ));
    }
    let cp = b64_decode(&client.pubkey)?;
    let cr = b64_decode(&client.random)?;
    let ek = b64_decode(&client.kem_pubkey)?;
    let sp = b64_decode(&server.pubkey)?;
    let sr = b64_decode(&server.random)?;
    let ct = b64_decode(&server.kem_ciphertext)?;
    if cp.len() != 32
        || sp.len() != 32
        || cr.len() != HANDSHAKE_RANDOM_LEN
        || sr.len() != HANDSHAKE_RANDOM_LEN
        || ek.len() != ML_KEM_768_EK_LEN
        || ct.len() != ML_KEM_768_CT_LEN
    {
        return Err(LuminaError::Auth("invalid handshake hello".into()));
    }

    let extra = binding.map_or(0, |_| 64);
    let mut t = Vec::with_capacity(
        4 + cp.len() + cr.len() + ek.len() + sp.len() + sr.len() + ct.len() + extra,
    );
    t.push(client.version);
    t.push(u8::from(client.bound));
    t.extend_from_slice(&cp);
    t.extend_from_slice(&cr);
    t.extend_from_slice(&ek);
    t.push(server.version);
    t.push(u8::from(server.bound));
    t.extend_from_slice(&sp);
    t.extend_from_slice(&sr);
    t.extend_from_slice(&ct);
    if let Some(binding) = binding {
        t.extend_from_slice(&binding.channel);
        t.extend_from_slice(&binding.host_certificate_sha256);
    }
    Ok(t)
}

/// The exact bytes a bound host signs: [`HOST_SIGNATURE_CONTEXT`] followed by
/// the bound transcript, which already ends with the certificate hash.
pub fn host_signature_message(transcript: &[u8]) -> Vec<u8> {
    let mut message = Vec::with_capacity(HOST_SIGNATURE_CONTEXT.len() + transcript.len());
    message.extend_from_slice(HOST_SIGNATURE_CONTEXT);
    message.extend_from_slice(transcript);
    message
}

/// Viewer-side unbound hybrid secret derivation (`X25519` + `ML-KEM-768`).
pub fn client_session_secret(
    client_keypair: &KeyPair,
    client_pq_keypair: &PqKeyPair,
    client_hello: &ClientHello,
    server_hello: &ServerHello,
    credential: &[u8],
) -> Result<SessionSecret> {
    client_session_secret_for(
        client_keypair,
        client_pq_keypair,
        client_hello,
        server_hello,
        credential,
        None,
    )
}

/// Viewer-side hybrid secret derivation (`X25519` + `ML-KEM-768`), unbound or bound.
pub fn client_session_secret_for(
    client_keypair: &KeyPair,
    client_pq_keypair: &PqKeyPair,
    client_hello: &ClientHello,
    server_hello: &ServerHello,
    credential: &[u8],
    binding: Option<&HandshakeBinding>,
) -> Result<SessionSecret> {
    let transcript = transcript_for(client_hello, server_hello, binding)?;
    let ecdh = EcdhSecret::agree(client_keypair, &b64_decode(&server_hello.pubkey)?)?;
    let pq = client_pq_keypair.decapsulate(&b64_decode(&server_hello.kem_ciphertext)?)?;
    Ok(HybridSecret::new(ecdh, pq).session_secret(credential, &transcript))
}

/// Host-side post-quantum hybrid exchange (`X25519` + `ML-KEM-768`).
///
/// Validates the viewer's encapsulation key, encapsulates a fresh ML-KEM-768
/// shared secret, computes X25519 ECDHE, and returns both the [`ServerHello`]
/// carrying the ciphertext and the reusable [`HybridSecret`] (so multiple
/// candidate credentials can be checked against one key exchange).
pub fn server_hybrid_exchange(
    server_keypair: &KeyPair,
    client_hello: &ClientHello,
) -> Result<(ServerHello, HybridSecret)> {
    if client_hello.version != HANDSHAKE_VERSION {
        return Err(LuminaError::NegotiationFailed(
            "Update Lumina on both devices to establish this secure connection".into(),
        ));
    }
    let ek = b64_decode(&client_hello.kem_pubkey)?;
    let (ciphertext, pq_secret) = pq_encapsulate(&ek)?;
    let ecdh = EcdhSecret::agree(server_keypair, &b64_decode(&client_hello.pubkey)?)?;
    let server_hello = ServerHello::answering(server_keypair, client_hello, &ciphertext)?;
    Ok((server_hello, HybridSecret::new(ecdh, pq_secret)))
}

/// Build the client's auth proof (proves it knows the credential + hybrid secret).
pub fn client_proof(secret: &SessionSecret) -> AuthProof {
    AuthProof {
        proof: b64_encode(&secret.auth_proof(ROLE_CLIENT)),
        ..AuthProof::default()
    }
}

/// Build the server's auth proof (mutual authentication).
pub fn server_proof(secret: &SessionSecret) -> AuthProof {
    AuthProof {
        proof: b64_encode(&secret.auth_proof(ROLE_SERVER)),
        ..AuthProof::default()
    }
}

/// Verify a client proof against the host's derived secret.
pub fn verify_client(secret: &SessionSecret, proof: &AuthProof) -> bool {
    let raw = b64_decode(&proof.proof).unwrap_or_default();
    secret.verify_auth_proof(ROLE_CLIENT, &raw)
}

/// Verify a server proof against the viewer's derived secret.
pub fn verify_server(secret: &SessionSecret, proof: &AuthProof) -> bool {
    let raw = b64_decode(&proof.proof).unwrap_or_default();
    secret.verify_auth_proof(ROLE_SERVER, &raw)
}

fn random_b64() -> Result<String> {
    let rng = ring::rand::SystemRandom::new();
    let mut bytes = [0u8; HANDSHAKE_RANDOM_LEN];
    rng.fill(&mut bytes)
        .map_err(|_| LuminaError::Crypto("failed to generate random".into()))?;
    Ok(b64_encode(&bytes))
}

/// Standard base64 with padding, as used by every handshake field.
pub fn b64_encode(bytes: &[u8]) -> String {
    base64::engine::general_purpose::STANDARD.encode(bytes)
}

/// Inverse of [`b64_encode`].
pub fn b64_decode(s: &str) -> Result<Vec<u8>> {
    base64::engine::general_purpose::STANDARD
        .decode(s)
        .map_err(|e| LuminaError::Crypto(format!("invalid base64: {e}")))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::keys::{LABEL_CTRL_C2S, LABEL_VIDEO_S2C};

    #[test]
    fn full_handshake_agrees_and_verifies() {
        let client_kp = KeyPair::generate().unwrap();
        let client_pq = PqKeyPair::generate().unwrap();
        let host_kp = KeyPair::generate().unwrap();
        let password = b"shared-secret-pw";

        let client_hello = ClientHello::new(&client_kp, &client_pq).unwrap();
        assert_eq!(client_hello.version, HANDSHAKE_VERSION);
        assert!(!client_hello.bound);
        let (server_hello, host_hybrid) = server_hybrid_exchange(&host_kp, &client_hello).unwrap();
        assert_eq!(server_hello.version, HANDSHAKE_VERSION);
        assert!(!server_hello.bound);

        let transcript = transcript(&client_hello, &server_hello).unwrap();
        assert_eq!(transcript.len(), 2404);
        let client_secret = client_session_secret(
            &client_kp,
            &client_pq,
            &client_hello,
            &server_hello,
            password,
        )
        .unwrap();
        let host_secret = host_hybrid.session_secret(password, &transcript);

        let c_proof = client_proof(&client_secret);
        assert!(verify_client(&host_secret, &c_proof));

        let s_proof = server_proof(&host_secret);
        assert!(verify_server(&client_secret, &s_proof));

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
    fn wrong_password_fails_client_proof() {
        let client_kp = KeyPair::generate().unwrap();
        let client_pq = PqKeyPair::generate().unwrap();
        let host_kp = KeyPair::generate().unwrap();

        let client_hello = ClientHello::new(&client_kp, &client_pq).unwrap();
        let (server_hello, host_hybrid) = server_hybrid_exchange(&host_kp, &client_hello).unwrap();
        let transcript = transcript(&client_hello, &server_hello).unwrap();

        let client_secret = client_session_secret(
            &client_kp,
            &client_pq,
            &client_hello,
            &server_hello,
            b"right",
        )
        .unwrap();
        let host_secret = host_hybrid.session_secret(b"WRONG", &transcript);

        assert!(!verify_client(&host_secret, &client_proof(&client_secret)));
    }

    #[test]
    fn bound_handshake_binds_channel_certificate_and_pq() {
        let client_kp = KeyPair::generate().unwrap();
        let client_pq = PqKeyPair::generate().unwrap();
        let host_kp = KeyPair::generate().unwrap();
        let binding = HandshakeBinding {
            channel: [0x11; 32],
            host_certificate_sha256: [0x22; 32],
        };

        let client_hello = ClientHello::new_bound(&client_kp, &client_pq).unwrap();
        assert!(client_hello.bound);
        let (server_hello, host_hybrid) = server_hybrid_exchange(&host_kp, &client_hello).unwrap();
        assert!(server_hello.bound);

        let t = transcript_for(&client_hello, &server_hello, Some(&binding)).unwrap();
        assert_eq!(t.len(), 2468);

        let viewer = client_session_secret_for(
            &client_kp,
            &client_pq,
            &client_hello,
            &server_hello,
            b"cred",
            Some(&binding),
        )
        .unwrap();
        let host = host_hybrid.session_secret(b"cred", &t);
        assert!(verify_client(&host, &client_proof(&viewer)));
        assert!(verify_server(&viewer, &server_proof(&host)));

        // Different channel or certificate hash yields a different transcript and fails proofs.
        for wrong in [
            HandshakeBinding {
                channel: [0x99; 32],
                ..binding
            },
            HandshakeBinding {
                host_certificate_sha256: [0x99; 32],
                ..binding
            },
        ] {
            let wrong_t = transcript_for(&client_hello, &server_hello, Some(&wrong)).unwrap();
            let wrong_host = host_hybrid.session_secret(b"cred", &wrong_t);
            assert!(!verify_client(&wrong_host, &client_proof(&viewer)));
        }
    }

    #[test]
    fn tampered_kem_ciphertext_diverges_keys_and_fails_proofs() {
        let client_kp = KeyPair::generate().unwrap();
        let client_pq = PqKeyPair::generate().unwrap();
        let host_kp = KeyPair::generate().unwrap();
        let binding = HandshakeBinding {
            channel: [0x33; 32],
            host_certificate_sha256: [0x44; 32],
        };

        let client_hello = ClientHello::new_bound(&client_kp, &client_pq).unwrap();
        let (mut server_hello, host_hybrid) =
            server_hybrid_exchange(&host_kp, &client_hello).unwrap();
        let host_t = transcript_for(&client_hello, &server_hello, Some(&binding)).unwrap();
        let host_secret = host_hybrid.session_secret(b"cred", &host_t);

        let mut ct = b64_decode(&server_hello.kem_ciphertext).unwrap();
        ct[0] ^= 0x01;
        server_hello.kem_ciphertext = b64_encode(&ct);

        let viewer_secret = client_session_secret_for(
            &client_kp,
            &client_pq,
            &client_hello,
            &server_hello,
            b"cred",
            Some(&binding),
        )
        .unwrap();
        assert!(!verify_client(&host_secret, &client_proof(&viewer_secret)));
        assert!(!verify_server(&viewer_secret, &server_proof(&host_secret)));
    }

    #[test]
    fn mismatched_bound_or_version_is_rejected() {
        let client_kp = KeyPair::generate().unwrap();
        let client_pq = PqKeyPair::generate().unwrap();
        let host_kp = KeyPair::generate().unwrap();
        let binding = HandshakeBinding {
            channel: [0x55; 32],
            host_certificate_sha256: [0x66; 32],
        };

        let bound_hello = ClientHello::new_bound(&client_kp, &client_pq).unwrap();
        let (mut server_hello, _) = server_hybrid_exchange(&host_kp, &bound_hello).unwrap();

        // Bound hello without binding argument is rejected.
        assert!(transcript_for(&bound_hello, &server_hello, None).is_err());

        // Flipping server.bound is rejected.
        server_hello.bound = false;
        assert!(transcript_for(&bound_hello, &server_hello, Some(&binding)).is_err());

        // Non-v1 version is rejected.
        server_hello.bound = true;
        server_hello.version = 2;
        assert!(transcript_for(&bound_hello, &server_hello, Some(&binding)).is_err());
    }

    #[test]
    fn frame_roundtrip() {
        let kp = KeyPair::generate().unwrap();
        let pq = PqKeyPair::generate().unwrap();
        let hello = ClientHello::new(&kp, &pq).unwrap();
        let frame = encode_frame(&hello).unwrap();
        let (decoded, consumed): (ClientHello, usize) = decode_frame(&frame).unwrap();
        assert_eq!(consumed, frame.len());
        assert_eq!(decoded.pubkey, hello.pubkey);
        assert_eq!(decoded.kem_pubkey, hello.kem_pubkey);
        assert_eq!(decoded.random, hello.random);
    }
}
