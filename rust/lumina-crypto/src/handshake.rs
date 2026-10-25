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
//!
//! Version 3 ([`HANDSHAKE_VERSION_BOUND`]) also binds the outer channel and the
//! host identity: the transcript ends with a [`HandshakeBinding`] (a TLS or DTLS
//! channel binding and the SHA-256 of the host certificate the viewer pinned),
//! and the host's final message carries its certificate and a signature over
//! [`host_signature_message`] made with the certificate's private key. Version 2
//! ([`HANDSHAKE_VERSION`]) is the unbound form, still spoken by the browser
//! implementation and by viewers that hold no host pin.

use base64::Engine;
use serde::{Deserialize, Serialize};

use lumina_core::error::{LuminaError, Result};
use ring::rand::SecureRandom;

use crate::keys::{EcdhSecret, KeyPair, SessionSecret, ROLE_CLIENT, ROLE_SERVER};

/// The unbound handshake: credential proofs only, no channel or host binding.
pub const HANDSHAKE_VERSION: u8 = 2;
/// The bound handshake: channel binding and host certificate in the transcript,
/// plus a host signature in the final message.
pub const HANDSHAKE_VERSION_BOUND: u8 = 3;
pub const HANDSHAKE_RANDOM_LEN: usize = 32;
/// Domain separation for the version 3 host signature.
pub const HOST_SIGNATURE_CONTEXT: &[u8] = b"Lumina handshake v3 host signature\0";

/// What a version 3 transcript binds besides the two hellos. Each side
/// computes it from its own view; under an active attack the views differ and
/// every proof fails.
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
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ServerHello {
    pub version: u8,
    pub pubkey: String,
    pub random: String,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct AuthProof {
    pub proof: String,
    /// Version 3 server proof only: `b64(host certificate DER)`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub certificate: Option<String>,
    /// Version 3 server proof only: TLS 1.3 `SignatureScheme` code point.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub signature_scheme: Option<u16>,
    /// Version 3 server proof only: `b64(signature over host_signature_message)`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub signature: Option<String>,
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

impl ClientHello {
    /// A version 3 hello: the viewer will require a bound, host-signed handshake.
    pub fn new_bound(keypair: &KeyPair) -> Result<Self> {
        Ok(Self {
            version: HANDSHAKE_VERSION_BOUND,
            ..Self::new(keypair)?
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

    /// A hello answering `client` in its own version.
    pub fn answering(keypair: &KeyPair, client: &ClientHello) -> Result<Self> {
        Ok(Self {
            version: client.version,
            ..Self::new(keypair)?
        })
    }
}

/// Canonical version 2 transcript binding both hellos (version || pubkey || random).
pub fn transcript(client: &ClientHello, server: &ServerHello) -> Result<Vec<u8>> {
    transcript_for(client, server, None)
}

/// Canonical transcript for either version.
///
/// Version 2 must have no binding; version 3 must have one, which is appended
/// as `channel(32) || host_certificate_sha256(32)` (194 bytes in total). Both
/// hellos must carry the same version.
pub fn transcript_for(
    client: &ClientHello,
    server: &ServerHello,
    binding: Option<&HandshakeBinding>,
) -> Result<Vec<u8>> {
    let cp = b64_decode(&client.pubkey)?;
    let cr = b64_decode(&client.random)?;
    let sp = b64_decode(&server.pubkey)?;
    let sr = b64_decode(&server.random)?;
    let expected = if binding.is_some() {
        HANDSHAKE_VERSION_BOUND
    } else {
        HANDSHAKE_VERSION
    };
    if client.version != expected || server.version != expected {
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
    if let Some(binding) = binding {
        t.extend_from_slice(&binding.channel);
        t.extend_from_slice(&binding.host_certificate_sha256);
    }
    Ok(t)
}

/// The exact bytes a version 3 host signs: [`HOST_SIGNATURE_CONTEXT`] followed
/// by the bound transcript, which already ends with the certificate hash.
pub fn host_signature_message(transcript: &[u8]) -> Vec<u8> {
    let mut message = Vec::with_capacity(HOST_SIGNATURE_CONTEXT.len() + transcript.len());
    message.extend_from_slice(HOST_SIGNATURE_CONTEXT);
    message.extend_from_slice(transcript);
    message
}

/// Viewer-side: derive the session secret from its keypair and the host hello.
pub fn client_session_secret(
    client_keypair: &KeyPair,
    client_hello: &ClientHello,
    server_hello: &ServerHello,
    credential: &[u8],
) -> Result<SessionSecret> {
    client_session_secret_for(client_keypair, client_hello, server_hello, credential, None)
}

/// Viewer-side, either version (see [`transcript_for`]).
pub fn client_session_secret_for(
    client_keypair: &KeyPair,
    client_hello: &ClientHello,
    server_hello: &ServerHello,
    credential: &[u8],
    binding: Option<&HandshakeBinding>,
) -> Result<SessionSecret> {
    let transcript = transcript_for(client_hello, server_hello, binding)?;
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
    server_session_secret_for(server_keypair, client_hello, server_hello, credential, None)
}

/// Host-side, either version (see [`transcript_for`]).
pub fn server_session_secret_for(
    server_keypair: &KeyPair,
    client_hello: &ClientHello,
    server_hello: &ServerHello,
    credential: &[u8],
    binding: Option<&HandshakeBinding>,
) -> Result<SessionSecret> {
    let transcript = transcript_for(client_hello, server_hello, binding)?;
    Ok(server_ecdh(server_keypair, client_hello)?.session_secret(credential, &transcript))
}

/// Host-side ECDHE half alone, so several credentials can be tried against one
/// key agreement (see [`EcdhSecret::session_secret`]).
pub fn server_ecdh(server_keypair: &KeyPair, client_hello: &ClientHello) -> Result<EcdhSecret> {
    EcdhSecret::agree(server_keypair, &b64_decode(&client_hello.pubkey)?)
}

/// Build the client's auth proof (proves it knows the credential + ECDHE).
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

    fn binding(channel: u8, host: u8) -> HandshakeBinding {
        HandshakeBinding {
            channel: [channel; 32],
            host_certificate_sha256: [host; 32],
        }
    }

    #[test]
    fn bound_handshake_agrees_only_when_both_views_of_the_binding_match() {
        let client_kp = KeyPair::generate().unwrap();
        let host_kp = KeyPair::generate().unwrap();
        let client_hello = ClientHello::new_bound(&client_kp).unwrap();
        let server_hello = ServerHello::answering(&host_kp, &client_hello).unwrap();
        assert_eq!(server_hello.version, HANDSHAKE_VERSION_BOUND);
        let credential = b"bound-fixture";
        let viewer = client_session_secret_for(
            &client_kp,
            &client_hello,
            &server_hello,
            credential,
            Some(&binding(1, 2)),
        )
        .unwrap();
        let host = server_session_secret_for(
            &host_kp,
            &client_hello,
            &server_hello,
            credential,
            Some(&binding(1, 2)),
        )
        .unwrap();
        assert!(verify_client(&host, &client_proof(&viewer)));
        assert!(verify_server(&viewer, &server_proof(&host)));

        // A relay that splices two channels, or a host other than the pinned
        // one, gives the sides different transcripts and no proof verifies.
        for other in [binding(9, 2), binding(1, 9)] {
            let host = server_session_secret_for(
                &host_kp,
                &client_hello,
                &server_hello,
                credential,
                Some(&other),
            )
            .unwrap();
            assert!(!verify_client(&host, &client_proof(&viewer)));
        }
    }

    #[test]
    fn transcript_versions_and_bindings_cannot_be_mixed() {
        let client_kp = KeyPair::generate().unwrap();
        let host_kp = KeyPair::generate().unwrap();
        let unbound = ClientHello::new(&client_kp).unwrap();
        let bound = ClientHello::new_bound(&client_kp).unwrap();
        let unbound_reply = ServerHello::answering(&host_kp, &unbound).unwrap();
        let bound_reply = ServerHello::answering(&host_kp, &bound).unwrap();
        assert_eq!(transcript(&unbound, &unbound_reply).unwrap().len(), 130);
        assert_eq!(
            transcript_for(&bound, &bound_reply, Some(&binding(1, 2)))
                .unwrap()
                .len(),
            194
        );
        // A bound hello needs a binding, an unbound one must not have one, and
        // a downgraded reply is refused.
        assert!(transcript_for(&bound, &bound_reply, None).is_err());
        assert!(transcript_for(&unbound, &unbound_reply, Some(&binding(1, 2))).is_err());
        assert!(transcript_for(&bound, &unbound_reply, Some(&binding(1, 2))).is_err());
        let message = host_signature_message(&[7; 194]);
        assert!(message.starts_with(HOST_SIGNATURE_CONTEXT));
        assert_eq!(message.len(), HOST_SIGNATURE_CONTEXT.len() + 194);
    }

    #[test]
    fn unbound_proofs_serialize_without_version_3_fields() {
        let client_kp = KeyPair::generate().unwrap();
        let host_kp = KeyPair::generate().unwrap();
        let hello = ClientHello::new(&client_kp).unwrap();
        let reply = ServerHello::new(&host_kp).unwrap();
        let secret = client_session_secret(&client_kp, &hello, &reply, b"x").unwrap();
        let json = serde_json::to_string(&server_proof(&secret)).unwrap();
        assert!(json.starts_with("{\"proof\":") && !json.contains("signature"));
        let parsed: AuthProof = serde_json::from_str(r#"{"proof":"AA=="}"#).unwrap();
        assert!(parsed.certificate.is_none() && parsed.signature.is_none());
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
