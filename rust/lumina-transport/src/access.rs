//! Asking a computer that isn't paired to let this device in.
//!
//! The device connects without a pin, keeps the certificate it was shown, and sends one
//! access request. The person at the computer allows or declines; on allow the answer
//! carries a device credential, and the kept certificate becomes the pin, exactly as if a
//! pairing link had been scanned. The person compares the live TLS channel-binding code on
//! both screens, so nobody in between can pose as the computer.
use std::net::SocketAddr;
use std::time::Duration;

use lumina_core::control::{
    AccessDecisionPayload, AccessRequestPayload, ControlMessage, MSG_ACCESS_DECISION,
    MSG_ACCESS_REQUEST,
};
use lumina_core::error::{LuminaError, Result};

use crate::quic::{QuicClient, QuicConfig};

pub struct AccessOutcome {
    /// The certificate the computer presented; pin it if access was granted.
    pub certificate: Vec<u8>,
    pub decision: AccessDecisionPayload,
}

/// A question on the computer's screen, waiting for the person's answer.
pub struct PendingAccess {
    connection: crate::quic::QuicConnection,
    control: crate::quic::ControlStream,
    /// Shown right away, so the person can compare it with the code in the prompt.
    pub certificate: Vec<u8>,
}

/// Connects without a pin and asks; returns as soon as the question is on its way.
pub async fn begin_access(
    remote: SocketAddr,
    device_name: &str,
    wait: Duration,
) -> Result<PendingAccess> {
    let mut config = QuicConfig::client_for(remote);
    // The answer can take as long as the person needs; keep the connection alive meanwhile.
    config.max_idle_timeout_ms = config
        .max_idle_timeout_ms
        .max(wait.as_millis() as u64 + 10_000);
    let (client, seen) = QuicClient::first_contact(config)?;
    let connection = client.connect(remote).await?;
    let mut control = connection.open_control_stream().await?;
    let payload = serde_json::to_vec(&AccessRequestPayload {
        device_name: device_name.chars().take(64).collect(),
    })
    .map_err(|error| LuminaError::Transport(error.to_string()))?;
    control
        .send_message(&ControlMessage {
            kind: MSG_ACCESS_REQUEST,
            payload,
        })
        .await?;
    let certificate = seen
        .lock()
        .ok()
        .and_then(|slot| slot.clone())
        .ok_or_else(|| LuminaError::Transport("The computer didn't identify itself.".into()))?;
    Ok(PendingAccess {
        connection,
        control,
        certificate,
    })
}

impl PendingAccess {
    /// Waits up to `wait` for the person's answer.
    pub async fn answer(mut self, wait: Duration) -> Result<AccessOutcome> {
        let reply = tokio::time::timeout(wait, self.control.recv_message())
            .await
            .map_err(|_| {
                LuminaError::Transport("Nobody answered on that computer in time.".into())
            })??;
        self.connection.close(0, b"access answered");
        if reply.kind != MSG_ACCESS_DECISION {
            return Err(LuminaError::Transport(
                "That computer can't be asked yet. Update Lumina on it.".into(),
            ));
        }
        let decision: AccessDecisionPayload = serde_json::from_slice(&reply.payload)
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        Ok(AccessOutcome {
            certificate: self.certificate,
            decision,
        })
    }

    /// Closing this withdraws the question, even while [`answer`](Self::answer) waits.
    pub fn connection(&self) -> crate::quic::QuicConnection {
        self.connection.clone()
    }
}

/// Asks and waits in one go.
pub async fn request_access(
    remote: SocketAddr,
    device_name: &str,
    wait: Duration,
) -> Result<AccessOutcome> {
    begin_access(remote, device_name, wait)
        .await?
        .answer(wait)
        .await
}
