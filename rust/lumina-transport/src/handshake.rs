//! Authenticated E2EE handshake driver over a control channel.
//!
//! [`client_handshake`] / [`server_handshake`] exchange ephemeral X25519 keys,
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

use lumina_core::control::{ControlMessage, MSG_HANDSHAKE};
use lumina_core::error::{LuminaError, Result};
use lumina_crypto::{
    client_proof, client_session_secret, server_proof, server_session_secret, verify_client,
    verify_server, AuthProof, ClientHello, KeyPair, ServerHello, SessionSecret, LABEL_CTRL_C2S,
    LABEL_CTRL_S2C,
};

use crate::quic::ControlStream;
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
pub struct AuthenticatedSession {
    pub secret: SessionSecret,
    pub credential_id: String,
}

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

async fn recv_handshake<T: serde::de::DeserializeOwned>(io: &mut dyn HandshakeIo) -> Result<T> {
    let message = io.recv_msg().await?;
    if message.kind != MSG_HANDSHAKE {
        return Err(LuminaError::Auth("expected handshake message".into()));
    }
    serde_json::from_slice(&message.payload).map_err(|error| LuminaError::Auth(error.to_string()))
}

/// Viewer side over any [`HandshakeIo`].
pub async fn client_handshake_io(
    io: &mut dyn HandshakeIo,
    credential: &[u8],
) -> Result<SessionSecret> {
    tokio::time::timeout(HANDSHAKE_TIMEOUT, client_handshake_inner(io, credential))
        .await
        .map_err(|_| LuminaError::Transport("computer authentication timed out".into()))?
}

async fn client_handshake_inner(
    io: &mut dyn HandshakeIo,
    credential: &[u8],
) -> Result<SessionSecret> {
    let keypair = KeyPair::generate()?;
    let hello = ClientHello::new(&keypair)?;
    send_handshake(io, &hello).await?;
    let server_hello: ServerHello = recv_handshake(io).await?;
    let secret = client_session_secret(&keypair, &hello, &server_hello, credential)?;
    send_handshake(io, &client_proof(&secret)).await?;
    let proof: AuthProof = recv_handshake(io).await?;
    if !verify_server(&secret, &proof) {
        return Err(LuminaError::Auth(
            "server authentication proof did not verify".into(),
        ));
    }
    // Client sends on c2s, receives on s2c.
    io.enable_control_crypto(&secret.key(LABEL_CTRL_C2S), &secret.key(LABEL_CTRL_S2C))?;
    Ok(secret)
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
    tokio::time::timeout(HANDSHAKE_TIMEOUT, server_handshake_inner(io, credentials))
        .await
        .map_err(|_| LuminaError::Transport("viewer authentication timed out".into()))?
}

async fn server_handshake_inner(
    io: &mut dyn HandshakeIo,
    credentials: &[(String, Vec<u8>)],
) -> Result<AuthenticatedSession> {
    if credentials.is_empty() || credentials.len() > 256 {
        return Err(LuminaError::Auth("no trusted device credentials".into()));
    }
    let client_hello = tokio::time::timeout(
        std::time::Duration::from_secs(3),
        recv_handshake::<ClientHello>(io),
    )
    .await
    .map_err(|_| LuminaError::Transport("viewer handshake timed out".into()))??;
    if client_hello.version != lumina_crypto::HANDSHAKE_VERSION {
        return Err(LuminaError::NegotiationFailed(
            "Update Lumina on both devices to establish a secure connection.".into(),
        ));
    }
    let keypair = KeyPair::generate()?;
    let hello = ServerHello::new(&keypair)?;
    send_handshake(io, &hello).await?;
    let proof: AuthProof = recv_handshake(io).await?;
    let Some((credential_id, secret)) = credentials.iter().find_map(|(id, credential)| {
        let secret = server_session_secret(&keypair, &client_hello, &hello, credential).ok()?;
        verify_client(&secret, &proof).then(|| (id.clone(), secret))
    }) else {
        tracing::warn!("viewer E2EE authentication failed; refusing control");
        return Err(LuminaError::Auth("viewer credential rejected".into()));
    };
    send_handshake(io, &server_proof(&secret)).await?;
    // Host sends on s2c, receives on c2s.
    io.enable_control_crypto(&secret.key(LABEL_CTRL_S2C), &secret.key(LABEL_CTRL_C2S))?;
    Ok(AuthenticatedSession {
        secret,
        credential_id,
    })
}

/// Viewer side. `credential` is the device password / access code (empty for
/// ECDHE-only / transport-authenticated direct sessions).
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
            let mut io = StallingHandshakeIo {
                received: 0,
                sent: 0,
                stall_send,
                first_hello: first_hello.then(|| ControlMessage {
                    kind: MSG_HANDSHAKE,
                    payload: serde_json::to_vec(&ServerHello::new(&pair).unwrap()).unwrap(),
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
            let mut io = StallingHandshakeIo {
                received: 0,
                sent: 0,
                stall_send,
                first_hello: Some(ControlMessage {
                    kind: MSG_HANDSHAKE,
                    payload: serde_json::to_vec(&ClientHello::new(&pair).unwrap()).unwrap(),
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
