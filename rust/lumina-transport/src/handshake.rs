//! Authenticated E2EE handshake driver over a control channel.
//!
//! [`client_handshake`] / [`server_handshake`] exchange ephemeral X25519 and ML-KEM-768 keys,
//! derive a [`SessionSecret`] bound to the shared credential + transcript, and
//! mutually authenticate. On success they call [`ControlStream::enable_crypto`]
//! for both QUIC and WebRTC control channels. The entire authentication
//! exchange is bounded, including sends blocked by an unresponsive peer.
//!
//! `server_handshake` returns [`LuminaError::Auth`] (and does NOT enable crypto
//! nor grant any control) if the viewer cannot prove it knows the credential.
//!
//! The same driver runs over QUIC [`ControlStream`] and WebRTC data-channel
//! control (`WebRtcConnection::{send,recv}_control`) via [`HandshakeIo`].

use std::future::Future;
use std::pin::Pin;

use lumina_core::control::{ControlMessage, MSG_HANDSHAKE, parse_bounded_json};
use lumina_core::error::{LuminaError, Result};
use lumina_crypto::{
    AuthProof, ClientHello, HANDSHAKE_VERSION, HandshakeBinding, KeyPair, LABEL_CTRL_C2S,
    LABEL_CTRL_S2C, PqKeyPair, ServerHello, SessionSecret, client_proof, client_session_secret_for,
    host_signature_message, server_hybrid_exchange, server_proof, verify_client, verify_server,
};

pub use crate::host_identity::{HostIdentity, HostPin};
use crate::quic::{ControlStream, QuicConnection};
#[cfg(feature = "webrtc")]
use crate::webrtc::WebRtcConnection;

const HANDSHAKE_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(10);

/// Async send/recv surface used by the handshake driver.
///
/// Implementations must exchange whole [`ControlMessage`] frames (LMNC + kind +
/// payload). QUIC wraps them in length-prefixed records; WebRTC data channels
/// carry one frame per message.
pub trait HandshakeIo: Send {
    fn send_msg<'a>(
        &'a mut self,
        message: &'a ControlMessage,
    ) -> Pin<Box<dyn Future<Output = Result<()>> + Send + 'a>>;

    fn recv_msg<'a>(
        &'a mut self,
    ) -> Pin<Box<dyn Future<Output = Result<ControlMessage>> + Send + 'a>>;

    /// Optional: switch the control channel to AEAD after mutual auth.
    /// Both QUIC and WebRTC install independent directional record keys.
    fn enable_control_crypto(&mut self, _send_key: &[u8; 32], _recv_key: &[u8; 32]) -> Result<()> {
        Ok(())
    }
}

/// Authentication result when a host accepts one of several independent
/// device credentials. The credential itself never leaves the handshake.
/// Every session uses post-quantum hybrid key exchange (`X25519` + `ML-KEM-768`).
pub struct AuthenticatedSession {
    pub secret: SessionSecret,
    pub credential_id: String,
    /// Whether the viewer ran a channel- and host-signed bound handshake.
    pub bound: bool,
}

/// What a host proves in a bound handshake: its identity, over the
/// binding of the channel the handshake runs on.
#[derive(Clone, Copy)]
pub struct HostProof<'a> {
    pub identity: &'a HostIdentity,
    pub channel_binding: [u8; 32],
}

/// What a viewer requires in a bound handshake.
#[derive(Clone, Copy)]
pub struct ViewerExpectation<'a> {
    pub host_pin: &'a HostPin,
    pub channel_binding: [u8; 32],
}

const OLDER_HOST: &str = "The computer ended the connection before proving its identity. If it \
     runs an older version of Lumina, update it, then connect again.";

impl HandshakeIo for ControlStream {
    fn send_msg<'a>(
        &'a mut self,
        message: &'a ControlMessage,
    ) -> Pin<Box<dyn Future<Output = Result<()>> + Send + 'a>> {
        Box::pin(async move { self.send_message(message).await })
    }

    fn recv_msg<'a>(
        &'a mut self,
    ) -> Pin<Box<dyn Future<Output = Result<ControlMessage>> + Send + 'a>> {
        Box::pin(async move { self.recv_message().await })
    }

    fn enable_control_crypto(&mut self, send_key: &[u8; 32], recv_key: &[u8; 32]) -> Result<()> {
        self.enable_crypto(send_key, recv_key);
        Ok(())
    }
}

/// Thin adapter so the handshake can run over a WebRTC control data channel.
#[cfg(feature = "webrtc")]
pub struct WebRtcHandshakeIo<'a> {
    pub connection: &'a WebRtcConnection,
}

#[cfg(feature = "webrtc")]
impl HandshakeIo for WebRtcHandshakeIo<'_> {
    fn send_msg<'a>(
        &'a mut self,
        message: &'a ControlMessage,
    ) -> Pin<Box<dyn Future<Output = Result<()>> + Send + 'a>> {
        Box::pin(async move {
            let bytes = message.encode();
            self.connection.send_control(&bytes).await
        })
    }

    fn recv_msg<'a>(
        &'a mut self,
    ) -> Pin<Box<dyn Future<Output = Result<ControlMessage>> + Send + 'a>> {
        Box::pin(async move {
            let bytes = self.connection.recv_control().await?;
            ControlMessage::decode(&bytes)
        })
    }

    fn enable_control_crypto(&mut self, send_key: &[u8; 32], recv_key: &[u8; 32]) -> Result<()> {
        self.connection.enable_control_crypto(send_key, recv_key)
    }
}

async fn send_handshake<T: serde::Serialize>(io: &mut dyn HandshakeIo, message: &T) -> Result<()> {
    let payload =
        serde_json::to_vec(message).map_err(|error| LuminaError::Transport(error.to_string()))?;
    io.send_msg(&ControlMessage {
        kind: MSG_HANDSHAKE,
        payload,
    })
    .await
}

async fn recv_handshake_payload(io: &mut dyn HandshakeIo) -> Result<Vec<u8>> {
    let message = io.recv_msg().await?;
    if message.kind != MSG_HANDSHAKE {
        return Err(LuminaError::Auth("expected handshake message".into()));
    }
    Ok(message.payload)
}

async fn recv_hello<T: serde::de::DeserializeOwned>(io: &mut dyn HandshakeIo) -> Result<T> {
    #[derive(serde::Deserialize)]
    struct HelloVersion {
        version: u8,
    }

    // Check the version before requiring fields specific to this protocol.
    // The bounded parse validates the entire payload, including ignored fields.
    let payload = recv_handshake_payload(io).await?;
    let header: HelloVersion =
        parse_bounded_json(&payload).map_err(|error| LuminaError::Auth(error.to_string()))?;
    if header.version != HANDSHAKE_VERSION {
        return Err(LuminaError::NegotiationFailed(
            "Update Lumina on both devices to establish this secure connection.".into(),
        ));
    }
    serde_json::from_slice(&payload).map_err(|error| LuminaError::Auth(error.to_string()))
}

async fn recv_proof(io: &mut dyn HandshakeIo) -> Result<AuthProof> {
    let payload = recv_handshake_payload(io).await?;
    parse_bounded_json(&payload).map_err(|error| LuminaError::Auth(error.to_string()))
}

/// Viewer side over any [`HandshakeIo`], unbound.
///
/// Only for peers that have no host identity to check: the browser screen
/// pairing (whose host is a web page) and tests. A viewer holding a pin uses
/// [`client_handshake_io_bound`].
pub async fn client_handshake_io(
    io: &mut dyn HandshakeIo,
    credential: &[u8],
) -> Result<SessionSecret> {
    tokio::time::timeout(
        HANDSHAKE_TIMEOUT,
        client_handshake_inner(io, credential, None),
    )
    .await
    .map_err(|_| LuminaError::Transport("computer authentication timed out".into()))?
}

/// Viewer side over any [`HandshakeIo`], bound: the host must present the
/// pinned certificate and sign the transcript, which includes the channel
/// binding. There is no fallback to an unbound handshake.
pub async fn client_handshake_io_bound(
    io: &mut dyn HandshakeIo,
    credential: &[u8],
    expectation: ViewerExpectation<'_>,
) -> Result<SessionSecret> {
    tokio::time::timeout(
        HANDSHAKE_TIMEOUT,
        client_handshake_inner(io, credential, Some(expectation)),
    )
    .await
    .map_err(|_| LuminaError::Transport("computer authentication timed out".into()))?
}

/// Viewer side over a pinned QUIC connection: bound to its TLS exporter.
pub async fn client_handshake_pinned(
    stream: &mut ControlStream,
    connection: &QuicConnection,
    credential: &[u8],
    host_pin: &HostPin,
) -> Result<SessionSecret> {
    let channel_binding = connection.handshake_channel_binding()?;
    client_handshake_io_bound(
        stream,
        credential,
        ViewerExpectation {
            host_pin,
            channel_binding,
        },
    )
    .await
}

async fn client_handshake_inner(
    io: &mut dyn HandshakeIo,
    credential: &[u8],
    expectation: Option<ViewerExpectation<'_>>,
) -> Result<SessionSecret> {
    let keypair = KeyPair::generate()?;
    let pq_keypair = PqKeyPair::generate()?;
    let hello = if expectation.is_some() {
        ClientHello::new_bound(&keypair, &pq_keypair)?
    } else {
        ClientHello::new(&keypair, &pq_keypair)?
    };
    send_handshake(io, &hello).await?;
    let server_hello: ServerHello = match recv_hello(io).await {
        Ok(reply) => reply,
        // An incompatible host drops the hello without answering. That is
        // indistinguishable from a network failure, so it stays a transport
        // error (retryable), with a message that names the likely cause.
        Err(LuminaError::Transport(_)) if expectation.is_some() => {
            return Err(LuminaError::Transport(OLDER_HOST.into()));
        }
        Err(error) => return Err(error),
    };
    if server_hello.bound != hello.bound {
        return Err(LuminaError::NegotiationFailed(
            "This computer did not match the expected handshake binding.".into(),
        ));
    }
    let binding = expectation.map(|expectation| HandshakeBinding {
        channel: expectation.channel_binding,
        host_certificate_sha256: expectation.host_pin.fingerprint(),
    });
    let secret = client_session_secret_for(
        &keypair,
        &pq_keypair,
        &hello,
        &server_hello,
        credential,
        binding.as_ref(),
    )?;
    send_handshake(io, &client_proof(&secret)).await?;
    let proof = recv_proof(io).await?;
    if !verify_server(&secret, &proof) {
        return Err(LuminaError::Auth(
            "server authentication proof did not verify".into(),
        ));
    }
    if let (Some(expectation), Some(binding)) = (expectation, binding.as_ref()) {
        verify_host_signature(
            expectation.host_pin,
            &proof,
            &lumina_crypto::handshake::transcript_for(&hello, &server_hello, Some(binding))?,
        )?;
    }
    // Client sends on c2s, receives on s2c.
    io.enable_control_crypto(&secret.key(LABEL_CTRL_C2S), &secret.key(LABEL_CTRL_S2C))?;
    Ok(secret)
}

/// The host's certificate must be the pinned one and must have signed the
/// bound transcript.
fn verify_host_signature(pin: &HostPin, proof: &AuthProof, transcript: &[u8]) -> Result<()> {
    let missing = || {
        LuminaError::Auth(
            "This computer did not prove its identity. Pair this device again.".into(),
        )
    };
    let (Some(certificate), Some(scheme), Some(signature)) = (
        proof.certificate.as_deref(),
        proof.signature_scheme,
        proof.signature.as_deref(),
    ) else {
        return Err(missing());
    };
    let certificate = lumina_crypto::handshake::b64_decode(certificate).map_err(|_| missing())?;
    let signature = lumina_crypto::handshake::b64_decode(signature).map_err(|_| missing())?;
    pin.verify(
        &certificate,
        scheme,
        &host_signature_message(transcript),
        &signature,
    )
}

/// Host side over any [`HandshakeIo`].
///
/// The host never infers a legacy/plaintext protocol from a timeout or an
/// unexpected first message. Authentication must complete before any control
/// or tunnel traffic is accepted.
pub async fn server_handshake_io(
    io: &mut dyn HandshakeIo,
    expected_credential: &[u8],
) -> Result<SessionSecret> {
    let authenticated = server_handshake_io_with_credentials(
        io,
        &[("legacy".to_owned(), expected_credential.to_vec())],
    )
    .await?;
    Ok(authenticated.secret)
}

/// Host side handshake against a bounded set of independently revocable
/// credentials. The viewer proof is checked against each candidate without
/// exposing which candidate failed on the wire.
pub async fn server_handshake_io_with_credentials(
    io: &mut dyn HandshakeIo,
    credentials: &[(String, Vec<u8>)],
) -> Result<AuthenticatedSession> {
    server_handshake_io_bound(io, credentials, None).await
}

/// Host side that answers both unbound and bound viewers, proving `host`'s
/// identity over its channel binding when `bound` is set. Without `host`, a
/// bound viewer is refused rather than answered unbound.
pub async fn server_handshake_io_bound(
    io: &mut dyn HandshakeIo,
    credentials: &[(String, Vec<u8>)],
    host: Option<HostProof<'_>>,
) -> Result<AuthenticatedSession> {
    tokio::time::timeout(
        HANDSHAKE_TIMEOUT,
        server_handshake_inner(io, credentials, host),
    )
    .await
    .map_err(|_| LuminaError::Transport("viewer authentication timed out".into()))?
}

/// Host side over a QUIC connection with the listener's identity.
pub async fn server_handshake_quic(
    stream: &mut dyn HandshakeIo,
    connection: &QuicConnection,
    credentials: &[(String, Vec<u8>)],
    identity: &HostIdentity,
) -> Result<AuthenticatedSession> {
    let channel_binding = connection.handshake_channel_binding()?;
    server_handshake_io_bound(
        stream,
        credentials,
        Some(HostProof {
            identity,
            channel_binding,
        }),
    )
    .await
}

async fn server_handshake_inner(
    io: &mut dyn HandshakeIo,
    credentials: &[(String, Vec<u8>)],
    host: Option<HostProof<'_>>,
) -> Result<AuthenticatedSession> {
    if credentials.is_empty() || credentials.len() > 256 {
        return Err(LuminaError::Auth("no trusted device credentials".into()));
    }
    let client_hello = tokio::time::timeout(
        std::time::Duration::from_secs(3),
        recv_hello::<ClientHello>(io),
    )
    .await
    .map_err(|_| LuminaError::Transport("viewer handshake timed out".into()))??;
    let bound = match (client_hello.bound, host) {
        (false, _) => None,
        (true, Some(host)) => Some((
            host,
            HandshakeBinding {
                channel: host.channel_binding,
                host_certificate_sha256: host.identity.fingerprint(),
            },
        )),
        (true, None) => {
            return Err(LuminaError::NegotiationFailed(
                "This connection cannot prove the computer's identity yet.".into(),
            ));
        }
    };
    let binding = bound.as_ref().map(|(_, binding)| binding);
    let keypair = KeyPair::generate()?;
    let (hello, hybrid_secret) = server_hybrid_exchange(&keypair, &client_hello)?;
    send_handshake(io, &hello).await?;
    let proof = recv_proof(io).await?;
    // One hybrid key agreement; only the credential mix is redone per credential.
    // Every credential is tried even after a match, so the time taken does
    // not reveal which slot matched.
    let transcript = lumina_crypto::handshake::transcript_for(&client_hello, &hello, binding)?;
    let mut matched = None;
    for (id, credential) in credentials {
        let secret = hybrid_secret.session_secret(credential, &transcript);
        if verify_client(&secret, &proof) && matched.is_none() {
            matched = Some((id.clone(), secret));
        }
    }
    let Some((credential_id, secret)) = matched else {
        tracing::warn!("viewer E2EE authentication failed; refusing control");
        return Err(LuminaError::Auth("viewer credential rejected".into()));
    };
    let mut reply = server_proof(&secret);
    if let Some((host, _)) = bound.as_ref() {
        // Signed only after the viewer proved the credential, so an
        // unauthenticated peer never obtains a host signature.
        let (scheme, signature) = host.identity.sign(&host_signature_message(&transcript))?;
        reply.certificate = Some(lumina_crypto::handshake::b64_encode(
            host.identity.certificate_der(),
        ));
        reply.signature_scheme = Some(scheme);
        reply.signature = Some(lumina_crypto::handshake::b64_encode(&signature));
    }
    send_handshake(io, &reply).await?;
    // Host sends on s2c, receives on c2s.
    io.enable_control_crypto(&secret.key(LABEL_CTRL_S2C), &secret.key(LABEL_CTRL_C2S))?;
    Ok(AuthenticatedSession {
        secret,
        credential_id,
        bound: bound.is_some(),
    })
}

/// Viewer side. `credential` is the device password or access code.
/// An empty credential still requires the hybrid key exchange.
pub async fn client_handshake(
    stream: &mut ControlStream,
    credential: &[u8],
) -> Result<SessionSecret> {
    client_handshake_io(stream, credential).await
}

/// Host side over a QUIC control stream (see [`server_handshake_io`]).
pub async fn server_handshake(
    stream: &mut ControlStream,
    expected_credential: &[u8],
) -> Result<SessionSecret> {
    server_handshake_io(stream, expected_credential).await
}

/// Host side over a WebRTC control data channel.
#[cfg(feature = "webrtc")]
pub async fn server_handshake_webrtc(
    connection: &WebRtcConnection,
    expected_credential: &[u8],
) -> Result<SessionSecret> {
    let mut io = WebRtcHandshakeIo { connection };
    server_handshake_io(&mut io, expected_credential).await
}

/// Host side over a WebRTC control data channel with per-device credentials.
#[cfg(feature = "webrtc")]
pub async fn server_handshake_webrtc_with_credentials(
    connection: &WebRtcConnection,
    credentials: &[(String, Vec<u8>)],
) -> Result<AuthenticatedSession> {
    let mut io = WebRtcHandshakeIo { connection };
    server_handshake_io_with_credentials(&mut io, credentials).await
}

/// Host side over a WebRTC control data channel, answering bound viewers
/// with `identity` over the DTLS fingerprint binding.
#[cfg(feature = "webrtc")]
pub async fn server_handshake_webrtc_bound(
    connection: &WebRtcConnection,
    credentials: &[(String, Vec<u8>)],
    identity: Option<&HostIdentity>,
) -> Result<AuthenticatedSession> {
    let host = identity.map(|identity| HostProof {
        identity,
        channel_binding: connection.handshake_channel_binding(),
    });
    let mut io = WebRtcHandshakeIo { connection };
    server_handshake_io_bound(&mut io, credentials, host).await
}

/// Viewer side over a relay WebRTC connection to a pinned host (bound to
/// both DTLS fingerprints as signalled).
#[cfg(feature = "webrtc")]
pub async fn client_handshake_webrtc_pinned(
    connection: &WebRtcConnection,
    credential: &[u8],
    host_pin: &HostPin,
) -> Result<SessionSecret> {
    let channel_binding = connection.handshake_channel_binding();
    let mut io = WebRtcHandshakeIo { connection };
    client_handshake_io_bound(
        &mut io,
        credential,
        ViewerExpectation {
            host_pin,
            channel_binding,
        },
    )
    .await
}

#[cfg(test)]
#[path = "handshake_bound_tests.rs"]
mod bound_tests;

#[cfg(test)]
mod tests {
    use super::*;
    use lumina_core::control::MSG_INPUT;

    struct StallingHandshakeIo {
        received: usize,
        sent: usize,
        stall_send: Option<usize>,
        first_hello: Option<ControlMessage>,
        crypto_enabled: bool,
    }

    impl HandshakeIo for StallingHandshakeIo {
        fn send_msg<'a>(
            &'a mut self,
            _message: &'a ControlMessage,
        ) -> Pin<Box<dyn Future<Output = Result<()>> + Send + 'a>> {
            Box::pin(async move {
                self.sent += 1;
                if self.stall_send == Some(self.sent) {
                    std::future::pending::<()>().await;
                }
                Ok(())
            })
        }
        fn recv_msg<'a>(
            &'a mut self,
        ) -> Pin<Box<dyn Future<Output = Result<ControlMessage>> + Send + 'a>> {
            Box::pin(async move {
                self.received += 1;
                if let Some(hello) = self.first_hello.take() {
                    return Ok(hello);
                }
                std::future::pending().await
            })
        }
        fn enable_control_crypto(&mut self, _send: &[u8; 32], _recv: &[u8; 32]) -> Result<()> {
            self.crypto_enabled = true;
            Ok(())
        }
    }

    #[tokio::test(start_paused = true)]
    async fn stalled_client_handshake_has_a_complete_authentication_deadline() {
        for (first_hello, stall_send) in [
            (false, Some(1)),
            (false, None),
            (true, Some(2)),
            (true, None),
        ] {
            let pair = KeyPair::generate().unwrap();
            let pq = PqKeyPair::generate().unwrap();
            let dummy_client = ClientHello::new(&pair, &pq).unwrap();
            let (dummy_server, _) = server_hybrid_exchange(&pair, &dummy_client).unwrap();
            let mut io = StallingHandshakeIo {
                received: 0,
                sent: 0,
                stall_send,
                first_hello: first_hello.then(|| ControlMessage {
                    kind: MSG_HANDSHAKE,
                    payload: serde_json::to_vec(&dummy_server).unwrap(),
                }),
                crypto_enabled: false,
            };
            let result = tokio::time::timeout(
                std::time::Duration::from_secs(11),
                client_handshake_io(&mut io, b"owner-created-fixture"),
            )
            .await;
            assert!(
                matches!(result, Ok(Err(LuminaError::Transport(_)))),
                "every client handshake send and receive must stop before the outer watchdog"
            );
            assert!(
                !io.crypto_enabled,
                "timed out authentication must never authorize controls"
            );
        }
    }

    #[tokio::test(start_paused = true)]
    async fn stalled_server_proof_has_a_complete_authentication_deadline() {
        for stall_send in [Some(1), None] {
            let pair = KeyPair::generate().unwrap();
            let pq = PqKeyPair::generate().unwrap();
            let mut io = StallingHandshakeIo {
                received: 0,
                sent: 0,
                stall_send,
                first_hello: Some(ControlMessage {
                    kind: MSG_HANDSHAKE,
                    payload: serde_json::to_vec(&ClientHello::new(&pair, &pq).unwrap()).unwrap(),
                }),
                crypto_enabled: false,
            };
            let result = tokio::time::timeout(
                std::time::Duration::from_secs(11),
                server_handshake_io(&mut io, b"owner-created-fixture"),
            )
            .await;
            assert!(
                matches!(result, Ok(Err(LuminaError::Transport(_)))),
                "receiving a valid hello must not permit an unlimited send or client-proof wait"
            );
            assert!(!io.crypto_enabled);
        }
    }

    struct FirstMessageIo {
        first: Option<ControlMessage>,
        sent: Vec<ControlMessage>,
        crypto_enabled: bool,
    }

    impl HandshakeIo for FirstMessageIo {
        fn send_msg<'a>(
            &'a mut self,
            message: &'a ControlMessage,
        ) -> Pin<Box<dyn Future<Output = Result<()>> + Send + 'a>> {
            Box::pin(async move {
                self.sent.push(message.clone());
                Ok(())
            })
        }

        fn recv_msg<'a>(
            &'a mut self,
        ) -> Pin<Box<dyn Future<Output = Result<ControlMessage>> + Send + 'a>> {
            Box::pin(async move {
                self.first
                    .take()
                    .ok_or_else(|| LuminaError::Transport("no message".into()))
            })
        }

        fn enable_control_crypto(
            &mut self,
            _send_key: &[u8; 32],
            _recv_key: &[u8; 32],
        ) -> Result<()> {
            self.crypto_enabled = true;
            Ok(())
        }
    }

    #[tokio::test]
    async fn host_rejects_non_handshake_first_message_without_enabling_control() {
        let mut io = FirstMessageIo {
            first: Some(ControlMessage {
                kind: MSG_INPUT,
                payload: Vec::new(),
            }),
            sent: Vec::new(),
            crypto_enabled: false,
        };

        let result = server_handshake_io(&mut io, b"credential").await;

        assert!(matches!(result, Err(LuminaError::Auth(_))));
        assert!(io.sent.is_empty());
        assert!(!io.crypto_enabled);
    }

    #[tokio::test]
    async fn host_rejects_malformed_handshake_without_enabling_control() {
        let mut io = FirstMessageIo {
            first: Some(ControlMessage {
                kind: MSG_HANDSHAKE,
                payload: b"not-json".to_vec(),
            }),
            sent: Vec::new(),
            crypto_enabled: false,
        };

        let result = server_handshake_io(&mut io, b"credential").await;

        assert!(matches!(result, Err(LuminaError::Auth(_))));
        assert!(io.sent.is_empty());
        assert!(!io.crypto_enabled);
    }
}
