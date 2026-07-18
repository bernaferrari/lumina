//! Authenticated E2EE handshake driver over a control channel.
//!
//! [`client_handshake`] / [`server_handshake`] exchange ephemeral X25519 keys,
//! derive a [`SessionSecret`] bound to the shared credential + transcript, and
//! mutually authenticate. On success they call [`ControlStream::enable_crypto`]
//! when the channel is a QUIC control stream; WebRTC callers enable AEAD
//! themselves (or leave control plaintext and only switch the video key).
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
    verify_server, AuthProof, ClientHello, KeyPair, LABEL_CTRL_C2S, LABEL_CTRL_S2C, ServerHello,
    SessionSecret,
};

use crate::quic::ControlStream;
use crate::webrtc::WebRtcConnection;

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
    /// QUIC enables per-direction keys; WebRTC leaves control plaintext for now.
    fn enable_control_crypto(&mut self, _send_key: &[u8; 32], _recv_key: &[u8; 32]) {}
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

    fn enable_control_crypto(&mut self, send_key: &[u8; 32], recv_key: &[u8; 32]) {
        self.enable_crypto(send_key, recv_key);
    }
}

/// Thin adapter so the handshake can run over a WebRTC control data channel.
pub struct WebRtcHandshakeIo<'a> {
    pub connection: &'a WebRtcConnection,
}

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
}

async fn send_handshake<T: serde::Serialize>(
    io: &mut dyn HandshakeIo,
    message: &T,
) -> Result<()> {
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
    io.enable_control_crypto(&secret.key(LABEL_CTRL_C2S), &secret.key(LABEL_CTRL_S2C));
    Ok(secret)
}

/// Host side over any [`HandshakeIo`].
///
/// Returns:
/// - `Ok(Some(secret))` when the viewer completes the ECDHE handshake.
/// - `Ok(None)` on 3s timeout / non-handshake first message (password fallback).
/// - `Err(Auth)` if a handshake was attempted but the viewer could not auth.
pub async fn server_handshake_io(
    io: &mut dyn HandshakeIo,
    expected_credential: &[u8],
) -> Result<Option<SessionSecret>> {
    let client_hello = match tokio::time::timeout(
        std::time::Duration::from_secs(3),
        recv_handshake::<ClientHello>(io),
    )
    .await
    {
        Ok(Ok(client_hello)) => client_hello,
        _ => return Ok(None),
    };
    let keypair = KeyPair::generate()?;
    let hello = ServerHello::new(&keypair)?;
    send_handshake(io, &hello).await?;
    let secret = server_session_secret(&keypair, &client_hello, &hello, expected_credential)?;
    let proof: AuthProof = recv_handshake(io).await?;
    if !verify_client(&secret, &proof) {
        tracing::warn!("viewer E2EE authentication failed; refusing control");
        return Err(LuminaError::Auth("viewer credential rejected".into()));
    }
    send_handshake(io, &server_proof(&secret)).await?;
    // Host sends on s2c, receives on c2s.
    io.enable_control_crypto(&secret.key(LABEL_CTRL_S2C), &secret.key(LABEL_CTRL_C2S));
    Ok(Some(secret))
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
) -> Result<Option<SessionSecret>> {
    server_handshake_io(stream, expected_credential).await
}

/// Host side over a WebRTC control data channel.
pub async fn server_handshake_webrtc(
    connection: &WebRtcConnection,
    expected_credential: &[u8],
) -> Result<Option<SessionSecret>> {
    let mut io = WebRtcHandshakeIo { connection };
    server_handshake_io(&mut io, expected_credential).await
}
