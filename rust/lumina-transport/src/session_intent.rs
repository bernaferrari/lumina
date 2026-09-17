//! Explicit media intent after authentication; no timeout-based protocol fallback.
use crate::quic::ControlStream;
use lumina_core::control::{
    ControlMessage, SessionOpenPayload, MSG_SESSION_OPEN, MSG_SESSION_OPEN_ACK,
};
use lumina_core::error::{LuminaError, Result};

fn intent(message: &ControlMessage, expected: u8) -> Result<SessionOpenPayload> {
    if message.kind != expected {
        return Err(LuminaError::Transport(
            "peer does not support session media negotiation; update host and viewer together"
                .into(),
        ));
    }
    serde_json::from_slice(&message.payload).map_err(|e| LuminaError::Transport(e.to_string()))
}

pub async fn client(stream: &mut ControlStream, video: bool) -> Result<()> {
    if !stream.crypto_enabled() {
        return Err(LuminaError::Auth(
            "session intent requires authentication".into(),
        ));
    }
    stream
        .send_message(&ControlMessage {
            kind: MSG_SESSION_OPEN,
            payload: serde_json::to_vec(&SessionOpenPayload { video }).unwrap(),
        })
        .await?;
    let ack = tokio::time::timeout(std::time::Duration::from_secs(3), stream.recv_message())
        .await
        .map_err(|_| {
            LuminaError::Transport(
                "session negotiation timed out; update host and viewer together".into(),
            )
        })??;
    if intent(&ack, MSG_SESSION_OPEN_ACK)?.video != video {
        return Err(LuminaError::Transport(
            "host acknowledged a different media mode".into(),
        ));
    }
    Ok(())
}

pub async fn server(stream: &mut ControlStream) -> Result<bool> {
    server_with_media_policy(stream, true).await
}

pub async fn server_with_media_policy(
    stream: &mut ControlStream,
    video_available: bool,
) -> Result<bool> {
    if !stream.crypto_enabled() {
        return Err(LuminaError::Auth(
            "session intent requires authentication".into(),
        ));
    }
    // On timeout the caller tears down the session, never resumes a partially read record.
    let request = tokio::time::timeout(std::time::Duration::from_secs(3), stream.recv_message())
        .await
        .map_err(|_| {
            LuminaError::Transport(
                "session negotiation timed out; update host and viewer together".into(),
            )
        })??;
    let requested = intent(&request, MSG_SESSION_OPEN)?;
    if requested.video && !video_available {
        return Err(LuminaError::Transport(
            "this companion host delegates screen sharing to Sunshine".into(),
        ));
    }
    stream
        .send_message(&ControlMessage {
            kind: MSG_SESSION_OPEN_ACK,
            payload: request.payload,
        })
        .await?;
    Ok(requested.video)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn explicit_media_intent_rejects_ambiguous_or_other_messages() {
        for payload in [
            b"{}".as_slice(),
            b"{\"video\":null}",
            b"{\"video\":false,\"shell\":true}",
        ] {
            assert!(intent(
                &ControlMessage {
                    kind: MSG_SESSION_OPEN,
                    payload: payload.to_vec()
                },
                MSG_SESSION_OPEN
            )
            .is_err());
        }
        assert!(intent(
            &ControlMessage {
                kind: 13,
                payload: b"{\"video\":true}".to_vec()
            },
            MSG_SESSION_OPEN
        )
        .is_err());
    }
}
