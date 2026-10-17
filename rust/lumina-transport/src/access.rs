//! Asking a computer that isn't paired to let this device in.
//!
//! The device connects without a pin, keeps the certificate it was shown, and runs one
//! commit-then-reveal exchange (see `lumina_crypto::access_sas`) that yields a six-digit
//! security code on both screens. The person at the computer compares the codes, then
//! allows or declines; on allow the answer carries a device credential, and the kept
//! certificate becomes the pin, exactly as if a pairing link had been scanned. The code
//! binds both TLS sessions as each side sees them plus fresh nonces from both sides, so
//! someone in between gets one 1-in-a-million guess per attempt and cannot grind offline.
use std::net::SocketAddr;
use std::time::Duration;

use lumina_core::control::{
    AccessAskPayload, AccessDecisionPayload, AccessNoncePayload, AccessRequestPayload,
    AccessRevealPayload, ControlMessage, ACCESS_EXCHANGE_MAX_BYTES, MSG_ACCESS_ASK,
    MSG_ACCESS_DECISION, MSG_ACCESS_HOST_NONCE, MSG_ACCESS_REQUEST, MSG_ACCESS_REVEAL,
};
use lumina_core::error::{LuminaError, Result};
use lumina_crypto::access_sas::{
    from_hex32, to_hex, AccessCommitment, HostSas, SasError, SasTranscript, ViewerSas,
    ACCESS_SAS_VERSION,
};

use crate::quic::{ControlStream, QuicClient, QuicConfig};

/// How long either side waits for the other's half of the exchange.
pub const EXCHANGE_WAIT: Duration = Duration::from_secs(10);
/// The longest device name a viewer sends; hosts shorten further for display.
pub const MAX_DEVICE_NAME_CHARS: usize = 64;

const UPDATE_HOST: &str = "That computer can't be asked yet. Update Lumina on it, then ask again.";

pub struct AccessOutcome {
    /// The certificate the computer presented; pin it if access was granted.
    pub certificate: Vec<u8>,
    pub decision: AccessDecisionPayload,
}

/// A question on the computer's screen, waiting for the person's answer.
pub struct PendingAccess {
    connection: crate::quic::QuicConnection,
    control: crate::quic::ControlStream,
    /// The certificate the computer presented.
    pub certificate: Vec<u8>,
    /// Six digits to show right away, so the person can compare them with the computer's.
    /// `None` when the computer turned the request down before asking anyone.
    pub security_code: Option<String>,
    early: Option<AccessDecisionPayload>,
}

/// Connects without a pin, commits, and returns once the security code is known (or the
/// computer refused before asking anyone).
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
    let certificate = seen
        .lock()
        .ok()
        .and_then(|slot| slot.clone())
        .ok_or_else(|| LuminaError::Transport("The computer didn't identify itself.".into()))?;
    let binding = connection.access_channel_binding()?;
    let device_name: String = device_name.chars().take(MAX_DEVICE_NAME_CHARS).collect();
    let (security_code, early) = ask_on(&mut control, &binding, &certificate, &device_name).await?;
    Ok(PendingAccess {
        connection,
        control,
        certificate,
        security_code,
        early,
    })
}

/// The viewer's half of the exchange on an open control stream.
async fn ask_on(
    control: &mut ControlStream,
    binding: &[u8; 32],
    certificate: &[u8],
    device_name: &str,
) -> Result<(Option<String>, Option<AccessDecisionPayload>)> {
    let sas = ViewerSas::generate().map_err(sas_error)?;
    send_json(
        control,
        MSG_ACCESS_ASK,
        &AccessAskPayload {
            version: ACCESS_SAS_VERSION,
            device_name: device_name.to_owned(),
            commitment: to_hex(&sas.commitment()),
        },
    )
    .await?;
    // An older host doesn't know this message and drops the connection without asking
    // anyone; never fall back to the legacy request, whose code could be ground.
    let reply = tokio::time::timeout(EXCHANGE_WAIT, control.recv_message())
        .await
        .map_err(|_| LuminaError::Other(UPDATE_HOST.into()))?
        .map_err(|_| LuminaError::Other(UPDATE_HOST.into()))?;
    match reply.kind {
        MSG_ACCESS_DECISION => Ok((None, Some(decision(&reply)?))),
        MSG_ACCESS_HOST_NONCE => {
            let nonce: AccessNoncePayload = bounded_json(&reply)?;
            if nonce.version != ACCESS_SAS_VERSION {
                return Err(LuminaError::Other(
                    "This device and that computer run different Lumina versions. Update both."
                        .into(),
                ));
            }
            let host_nonce = from_hex32(&nonce.nonce)
                .ok_or_else(|| LuminaError::Other("That computer’s reply was garbled.".into()))?;
            let transcript = SasTranscript {
                channel_binding: binding,
                host_certificate: certificate,
                device_name,
            };
            let (reveal, code) = sas.reveal(&host_nonce, &transcript).map_err(sas_error)?;
            send_json(
                control,
                MSG_ACCESS_REVEAL,
                &AccessRevealPayload {
                    nonce: to_hex(&reveal),
                },
            )
            .await?;
            Ok((Some(code), None))
        }
        _ => Err(LuminaError::Other(UPDATE_HOST.into())),
    }
}

impl PendingAccess {
    /// Waits up to `wait` for the person's answer.
    pub async fn answer(mut self, wait: Duration) -> Result<AccessOutcome> {
        if let Some(decision) = self.early.take() {
            self.connection.close(0, b"access answered");
            return Ok(AccessOutcome {
                certificate: self.certificate,
                decision,
            });
        }
        let reply = tokio::time::timeout(wait, self.control.recv_message())
            .await
            .map_err(|_| {
                LuminaError::Transport("Nobody answered on that computer in time.".into())
            })??;
        self.connection.close(0, b"access answered");
        if reply.kind != MSG_ACCESS_DECISION {
            return Err(LuminaError::Other(UPDATE_HOST.into()));
        }
        Ok(AccessOutcome {
            certificate: self.certificate,
            decision: decision(&reply)?,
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

/// Host side: a request read from the first control message, not yet verified.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParsedAsk {
    /// Exactly as the device sent it; the code covers these bytes. Self-reported.
    pub device_name: String,
    pub commitment: AccessCommitment,
}

/// Why a host stopped an exchange.
#[derive(Debug)]
pub enum ExchangeFailure {
    /// The reveal didn't open the commitment: someone tampered, or a broken client.
    Mismatch,
    /// Wrong message, wrong size, or unreadable.
    Malformed,
    /// The device left or went quiet.
    Gone,
}

impl ExchangeFailure {
    /// What to tell the device, if it is still listening.
    pub fn message(&self) -> Option<&'static str> {
        match self {
            Self::Mismatch => Some("That request didn't check out. Ask again."),
            Self::Malformed => {
                Some("That request couldn't be read. Update Lumina, then ask again.")
            }
            Self::Gone => None,
        }
    }
}

/// Host side: reads the first message of an access request. `Err` carries the refusal
/// to send back: legacy requests and other versions are told to update, never asked.
pub fn parse_ask(message: &ControlMessage) -> std::result::Result<ParsedAsk, &'static str> {
    if message.kind == MSG_ACCESS_REQUEST {
        // Pre-commitment clients would show a code an attacker can grind. Don't ask.
        let _ = serde_json::from_slice::<AccessRequestPayload>(&message.payload);
        return Err(
            "Update Lumina on this device to ask this computer. Older versions can't show the security code it needs.",
        );
    }
    if message.kind != MSG_ACCESS_ASK || message.payload.len() > ACCESS_EXCHANGE_MAX_BYTES {
        return Err("That request couldn't be read. Update Lumina, then ask again.");
    }
    let ask: AccessAskPayload = serde_json::from_slice(&message.payload)
        .map_err(|_| "That request couldn't be read. Update Lumina, then ask again.")?;
    if ask.version > ACCESS_SAS_VERSION {
        return Err("This computer runs an older Lumina. Update it, then ask again.");
    }
    if ask.version < ACCESS_SAS_VERSION {
        return Err("Update Lumina on this device, then ask again.");
    }
    if ask.device_name.chars().count() > MAX_DEVICE_NAME_CHARS {
        return Err("That device's name is too long.");
    }
    let commitment = from_hex32(&ask.commitment)
        .filter(|commitment| commitment != &[0u8; 32])
        .ok_or("That request couldn't be read. Update Lumina, then ask again.")?;
    Ok(ParsedAsk {
        device_name: ask.device_name,
        commitment,
    })
}

impl ParsedAsk {
    /// Host side: sends this computer's nonce, checks the device's reveal against its
    /// commitment, and returns the six-digit code to show the owner.
    pub async fn verify(
        self,
        control: &mut ControlStream,
        host_certificate: &[u8],
        channel_binding: &[u8; 32],
    ) -> std::result::Result<String, ExchangeFailure> {
        let host = HostSas::generate(self.commitment).map_err(|_| ExchangeFailure::Gone)?;
        send_json(
            control,
            MSG_ACCESS_HOST_NONCE,
            &AccessNoncePayload {
                version: ACCESS_SAS_VERSION,
                nonce: to_hex(&host.nonce()),
            },
        )
        .await
        .map_err(|_| ExchangeFailure::Gone)?;
        let reveal = tokio::time::timeout(EXCHANGE_WAIT, control.recv_message())
            .await
            .map_err(|_| ExchangeFailure::Gone)?
            .map_err(|_| ExchangeFailure::Gone)?;
        if reveal.kind != MSG_ACCESS_REVEAL || reveal.payload.len() > ACCESS_EXCHANGE_MAX_BYTES {
            return Err(ExchangeFailure::Malformed);
        }
        let reveal: AccessRevealPayload =
            serde_json::from_slice(&reveal.payload).map_err(|_| ExchangeFailure::Malformed)?;
        let nonce = from_hex32(&reveal.nonce).ok_or(ExchangeFailure::Malformed)?;
        let transcript = SasTranscript {
            channel_binding,
            host_certificate,
            device_name: &self.device_name,
        };
        host.verify(&nonce, &transcript)
            .map_err(|error| match error {
                SasError::CommitmentMismatch | SasError::Reflected => ExchangeFailure::Mismatch,
                SasError::Empty | SasError::Random => ExchangeFailure::Malformed,
            })
    }
}

async fn send_json<T: serde::Serialize>(
    control: &mut ControlStream,
    kind: u8,
    payload: &T,
) -> Result<()> {
    let payload =
        serde_json::to_vec(payload).map_err(|error| LuminaError::Transport(error.to_string()))?;
    control
        .send_message(&ControlMessage { kind, payload })
        .await
}

fn bounded_json<T: serde::de::DeserializeOwned>(message: &ControlMessage) -> Result<T> {
    if message.payload.len() > ACCESS_EXCHANGE_MAX_BYTES {
        return Err(LuminaError::Other(
            "That computer’s reply was too large.".into(),
        ));
    }
    serde_json::from_slice(&message.payload)
        .map_err(|_| LuminaError::Other("That computer’s reply was garbled.".into()))
}

fn decision(message: &ControlMessage) -> Result<AccessDecisionPayload> {
    // A decision carries a credential and a short message; anything bigger is hostile.
    if message.payload.len() > 16 * 1024 {
        return Err(LuminaError::Other(
            "That computer’s reply was too large.".into(),
        ));
    }
    serde_json::from_slice(&message.payload)
        .map_err(|_| LuminaError::Other("That computer’s reply was garbled.".into()))
}

fn sas_error(error: SasError) -> LuminaError {
    LuminaError::Other(match error {
        SasError::Random => "This device couldn't make a security code.".into(),
        _ => "That computer's reply didn't check out. Ask again.".into(),
    })
}

#[cfg(test)]
#[path = "access_tests.rs"]
mod tests;
