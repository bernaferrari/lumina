//! Authenticated E2EE handshake driver over a plaintext [`ControlStream`].
//!
//! [`client_handshake`] / [`server_handshake`] exchange ephemeral X25519 keys,
//! derive a [`SessionSecret`] bound to the shared credential + transcript, and
//! mutually authenticate. On success they call [`ControlStream::enable_crypto`]
//! with the control-direction keys; the caller derives the video/audio channel
//! keys from the returned secret.
//!
//! `server_handshake` returns [`LuminaError::Auth`] (and does NOT enable crypto
//! nor grant any control) if the viewer cannot prove it knows the credential.

use lumina_core::control::{ControlMessage, MSG_HANDSHAKE};
use lumina_core::error::{LuminaError, Result};
use lumina_crypto::{
    AuthProof, ClientHello, KeyPair, LABEL_CTRL_C2S, LABEL_CTRL_S2C, ServerHello, SessionSecret,
    client_proof, client_session_secret, server_proof, server_session_secret, verify_client,
    verify_server,
};

use crate::quic::ControlStream;

async fn send_handshake<T: serde::Serialize>(
    stream: &mut ControlStream,
    message: &T,
) -> Result<()> {
    let payload =
        serde_json::to_vec(message).map_err(|error| LuminaError::Transport(error.to_string()))?;
    stream
        .send_message(&ControlMessage {
            kind: MSG_HANDSHAKE,
            payload,
        })
        .await
}

async fn recv_handshake<T: serde::de::DeserializeOwned>(
    stream: &mut ControlStream,
) -> Result<T> {
    let message = stream.recv_message().await?;
    if message.kind != MSG_HANDSHAKE {
        return Err(LuminaError::Auth("expected handshake message".into()));
    }
    serde_json::from_slice(&message.payload).map_err(|error| LuminaError::Auth(error.to_string()))
}

/// Viewer side. `credential` is the device password / access code (empty for
/// ECDHE-only / transport-authenticated direct sessions).
pub async fn client_handshake(
    stream: &mut ControlStream,
    credential: &[u8],
) -> Result<SessionSecret> {
    let keypair = KeyPair::generate()?;
    let hello = ClientHello::new(&keypair)?;
    send_handshake(stream, &hello).await?;
    let server_hello: ServerHello = recv_handshake(stream).await?;
    let secret = client_session_secret(&keypair, &hello, &server_hello, credential)?;
    send_handshake(stream, &client_proof(&secret)).await?;
    let proof: AuthProof = recv_handshake(stream).await?;
    if !verify_server(&secret, &proof) {
        return Err(LuminaError::Auth("server authentication proof did not verify".into()));
    }
    stream.enable_crypto(&secret.key(LABEL_CTRL_C2S), &secret.key(LABEL_CTRL_S2C));
    Ok(secret)
}

/// Host side. Returns:
/// - `Ok(Some(secret))` for a native viewer that completes the ECDHE handshake
///   (control stream switched to AEAD, video key from the secret).
/// - `Ok(None)` for a browser-over-gateway session: the gateway translates the
///   control protocol so no handshake can pass through it; the caller falls
///   back to password-derived video E2EE with a plaintext control stream.
/// - `Err(Auth)` if a handshake was attempted but the viewer could not be
///   authenticated.
pub async fn server_handshake(
    stream: &mut ControlStream,
    expected_credential: &[u8],
) -> Result<Option<SessionSecret>> {
    // A native viewer sends its ClientHello within milliseconds. Anything else
    // (timeout, or a non-handshake first message from a browser via the gateway)
    // means a browser/legacy session → password-derived video, no control AEAD.
    let client_hello = match tokio::time::timeout(
        std::time::Duration::from_secs(3),
        recv_handshake::<ClientHello>(stream),
    )
    .await
    {
        Ok(Ok(client_hello)) => client_hello,
        _ => return Ok(None),
    };
    let keypair = KeyPair::generate()?;
    let hello = ServerHello::new(&keypair)?;
    send_handshake(stream, &hello).await?;
    let secret = server_session_secret(&keypair, &client_hello, &hello, expected_credential)?;
    let proof: AuthProof = recv_handshake(stream).await?;
    if !verify_client(&secret, &proof) {
        tracing::warn!("viewer E2EE authentication failed; refusing control");
        return Err(LuminaError::Auth("viewer credential rejected".into()));
    }
    send_handshake(stream, &server_proof(&secret)).await?;
    stream.enable_crypto(&secret.key(LABEL_CTRL_S2C), &secret.key(LABEL_CTRL_C2S));
    Ok(Some(secret))
}
