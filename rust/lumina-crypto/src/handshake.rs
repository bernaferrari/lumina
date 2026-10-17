//! Authenticated key-exchange handshake for Lumina sessions.
//!
//! Wire flow over the control stream, before any normal control traffic. Each
//! message is JSON carried in one plaintext `MSG_HANDSHAKE` (kind 18) control
//! message (`lumina_transport::handshake`); [`encode_frame`]/[`decode_frame`]
//! are a standalone length-prefixed encoding kept for tests and fuzzing:
//!
//! ```text
//!   viewer                                    host
//!   ClientHello{eph_pub, random}      ->
//!                                     <-      ServerHello{eph_pub, random}
//!   AuthProof{ client -> proof }      ->      (host verifies; aborts on mismatch)
//!                                     <-      AuthProof{ server -> proof }   (viewer verifies)
//! ```
//!
//! Both sides then derive a [`SessionSecret`] from the X25519 ECDHE shared
//! secret, the private endpoint credential, and the transcript of both hellos.
//! Because the credential is mixed into HKDF-Extract, a relaying MITM that does
//! not know it cannot derive the keys nor forge an auth proof. After the
//! handshake, every control/video/audio record is AEAD-sealed with per-stream
//! subkeys derived from the [`SessionSecret`].

use base64::Engine;
use serde::{Deserialize, Serialize};

use lumina_core::error::{LuminaError, Result};
use ring::rand::SecureRandom;

use crate::keys::{KeyPair, SessionSecret, ROLE_CLIENT, ROLE_SERVER};

pub const HANDSHAKE_VERSION: u8 = 2;
pub const HANDSHAKE_RANDOM_LEN: usize = 32;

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
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ServerHello {
    pub version: u8,
    pub pubkey: String,
    pub random: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AuthProof {
    pub proof: String,
}

impl ClientHello {
    pub fn new(keypair: &KeyPair) -> Result<Self> {
        Ok(Self {
            version: HANDSHAKE_VERSION,
            pubkey: keypair.public_key_base64(),
            random: random_b64()?,
        })
    }
}

impl ServerHello {
    pub fn new(keypair: &KeyPair) -> Result<Self> {
        Ok(Self {
            version: HANDSHAKE_VERSION,
            pubkey: keypair.public_key_base64(),
            random: random_b64()?,
        })
    }
}

/// Canonical transcript binding both hellos (version || pubkey || random).
pub fn transcript(client: &ClientHello, server: &ServerHello) -> Result<Vec<u8>> {
    let cp = b64_decode(&client.pubkey)?;
    let cr = b64_decode(&client.random)?;
    let sp = b64_decode(&server.pubkey)?;
    let sr = b64_decode(&server.random)?;
    if client.version != HANDSHAKE_VERSION || server.version != HANDSHAKE_VERSION {
        return Err(LuminaError::NegotiationFailed(
            "Update Lumina on both devices to establish this secure connection".into(),
        ));
    }
    if cp.len() != 32
        || sp.len() != 32
        || cr.len() != HANDSHAKE_RANDOM_LEN
        || sr.len() != HANDSHAKE_RANDOM_LEN
    {
        return Err(LuminaError::Auth("invalid handshake hello".into()));
    }
    let mut t = Vec::with_capacity(2 + cp.len() + cr.len() + sp.len() + sr.len());
    t.push(client.version);
    t.extend_from_slice(&cp);
    t.extend_from_slice(&cr);
    t.push(server.version);
    t.extend_from_slice(&sp);
    t.extend_from_slice(&sr);
    Ok(t)
}

/// Viewer-side: derive the session secret from its keypair and the host hello.
pub fn client_session_secret(
    client_keypair: &KeyPair,
    client_hello: &ClientHello,
    server_hello: &ServerHello,
    credential: &[u8],
) -> Result<SessionSecret> {
    let transcript = transcript(client_hello, server_hello)?;
    let server_pub = b64_decode(&server_hello.pubkey)?;
    SessionSecret::derive(client_keypair, &server_pub, credential, &transcript)
}

/// Host-side: derive the session secret from its keypair and the viewer hello.
pub fn server_session_secret(
    server_keypair: &KeyPair,
    client_hello: &ClientHello,
    server_hello: &ServerHello,
    credential: &[u8],
) -> Result<SessionSecret> {
    let transcript = transcript(client_hello, server_hello)?;
    let client_pub = b64_decode(&client_hello.pubkey)?;
    SessionSecret::derive(server_keypair, &client_pub, credential, &transcript)
}

/// Build the client's auth proof (proves it knows the credential + ECDHE).
pub fn client_proof(secret: &SessionSecret) -> AuthProof {
    AuthProof {
        proof: b64_encode(&secret.auth_proof(ROLE_CLIENT)),
    }
}

/// Build the server's auth proof (mutual authentication).
pub fn server_proof(secret: &SessionSecret) -> AuthProof {
    AuthProof {
        proof: b64_encode(&secret.auth_proof(ROLE_SERVER)),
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

fn b64_encode(bytes: &[u8]) -> String {
    base64::engine::general_purpose::STANDARD.encode(bytes)
}

fn b64_decode(s: &str) -> Result<Vec<u8>> {
    base64::engine::general_purpose::STANDARD
        .decode(s)
        .map_err(|e| LuminaError::Crypto(e.to_string()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn full_handshake_agrees_and_mutually_authenticates() {
        let client_kp = KeyPair::generate().unwrap();
        let host_kp = KeyPair::generate().unwrap();
        let client_hello = ClientHello::new(&client_kp).unwrap();
        let server_hello = ServerHello::new(&host_kp).unwrap();
        let password = b"s3cr3t-device-password";

        let client_secret =
            client_session_secret(&client_kp, &client_hello, &server_hello, password).unwrap();
        let host_secret =
            server_session_secret(&host_kp, &client_hello, &server_hello, password).unwrap();

        // Both derive identical traffic keys.
        assert_eq!(
            client_secret.key(crate::keys::LABEL_VIDEO_S2C),
            host_secret.key(crate::keys::LABEL_VIDEO_S2C)
        );

        // Mutual auth proofs verify.
        let c_proof = client_proof(&client_secret);
        assert!(verify_client(&host_secret, &c_proof));
        let s_proof = server_proof(&host_secret);
        assert!(verify_server(&client_secret, &s_proof));
    }

    #[test]
    fn wrong_credential_rejects_client_proof() {
        let client_kp = KeyPair::generate().unwrap();
        let host_kp = KeyPair::generate().unwrap();
        let client_hello = ClientHello::new(&client_kp).unwrap();
        let server_hello = ServerHello::new(&host_kp).unwrap();

        let client_secret =
            client_session_secret(&client_kp, &client_hello, &server_hello, b"right").unwrap();
        let host_secret =
            server_session_secret(&host_kp, &client_hello, &server_hello, b"WRONG").unwrap();

        let c_proof = client_proof(&client_secret);
        assert!(!verify_client(&host_secret, &c_proof));
    }

    #[test]
    fn frames_roundtrip() {
        let hello = ClientHello::new(&KeyPair::generate().unwrap()).unwrap();
        let frame = encode_frame(&hello).unwrap();
        let (decoded, consumed): (ClientHello, usize) = decode_frame(&frame).unwrap();
        assert_eq!(consumed, frame.len());
        assert_eq!(decoded.pubkey, hello.pubkey);
    }
}
