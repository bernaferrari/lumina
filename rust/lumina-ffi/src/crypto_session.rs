//! Authenticated E2EE handshake driver over a plaintext [`ControlStream`].
//!
//! [`client_handshake`] / [`server_handshake`] exchange ephemeral X25519 keys,
//! derive a [`SessionSecret`] bound to the shared credential and the handshake
//! transcript, and mutually authenticate. On success they call
//! [`ControlStream::enable_crypto`] with the control-direction keys; the caller
//! then derives the video/audio channel keys from the returned secret.
//!
//! Security note: `server_handshake` returns [`LuminaFfiError::AuthFailed`] and
//! does NOT enable crypto (nor grant any control) if the viewer cannot prove it
//! knows the credential — this is the viewer-authentication gate.

use lumina_core::control::{ControlMessage, MSG_HANDSHAKE};
use lumina_crypto::{
    AuthProof, ClientHello, KeyPair, LABEL_CTRL_C2S, LABEL_CTRL_S2C, ServerHello, SessionSecret,
    client_proof, client_session_secret, server_proof, server_session_secret, verify_client,
    verify_server,
};
use lumina_transport::quic::ControlStream;

use crate::errors::LuminaFfiError;

async fn send_handshake<T: serde::Serialize>(
    stream: &mut ControlStream,
    message: &T,
) -> Result<(), LuminaFfiError> {
    let payload = serde_json::to_vec(message).map_err(|_| LuminaFfiError::ConnectionFailed)?;
    stream
        .send_message(&ControlMessage {
            kind: MSG_HANDSHAKE,
            payload,
        })
        .await
        .map_err(|_| LuminaFfiError::ConnectionFailed)
}

async fn recv_handshake<'de, T: serde::Deserialize<'de>>(
    stream: &mut ControlStream,
) -> Result<T, LuminaFfiError> {
    let message = stream
        .recv_message()
        .await
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    if message.kind != MSG_HANDSHAKE {
        return Err(LuminaFfiError::AuthFailed);
    }
    serde_json::from_slice(&message.payload).map_err(|_| LuminaFfiError::AuthFailed)
}

/// Viewer side. `credential` is the shared device password / access code
/// (empty for ECDHE-only / transport-authenticated direct sessions).
pub async fn client_handshake(
    stream: &mut ControlStream,
    credential: &[u8],
) -> Result<SessionSecret, LuminaFfiError> {
    let keypair = KeyPair::generate().map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let hello = ClientHello::new(&keypair).map_err(|_| LuminaFfiError::ConnectionFailed)?;
    send_handshake(stream, &hello).await?;
    let server_hello: ServerHello = recv_handshake(stream).await?;
    let secret = client_session_secret(&keypair, &hello, &server_hello, credential)
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    send_handshake(stream, &client_proof(&secret)).await?;
    let proof: AuthProof = recv_handshake(stream).await?;
    if !verify_server(&secret, &proof) {
        return Err(LuminaFfiError::AuthFailed);
    }
    stream.enable_crypto(&secret.key(LABEL_CTRL_C2S), &secret.key(LABEL_CTRL_S2C));
    Ok(secret)
}

/// Host side. Returns [`LuminaFfiError::AuthFailed`] (no crypto, no control) if
/// the viewer's proof does not verify against `expected_credential`.
pub async fn server_handshake(
    stream: &mut ControlStream,
    expected_credential: &[u8],
) -> Result<SessionSecret, LuminaFfiError> {
    let client_hello: ClientHello = recv_handshake(stream).await?;
    let keypair = KeyPair::generate().map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let hello = ServerHello::new(&keypair).map_err(|_| LuminaFfiError::ConnectionFailed)?;
    send_handshake(stream, &hello).await?;
    let secret = server_session_secret(&keypair, &client_hello, &hello, expected_credential)
        .map_err(|_| LuminaFfiError::ConnectionFailed)?;
    let proof: AuthProof = recv_handshake(stream).await?;
    if !verify_client(&secret, &proof) {
        tracing::warn!("viewer E2EE authentication failed; refusing control");
        return Err(LuminaFfiError::AuthFailed);
    }
    send_handshake(stream, &server_proof(&secret)).await?;
    stream.enable_crypto(&secret.key(LABEL_CTRL_S2C), &secret.key(LABEL_CTRL_C2S));
    Ok(secret)
}
