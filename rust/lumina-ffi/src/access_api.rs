//! "Ask to connect" for the apps: ask a computer that isn't paired, wait for the person there.
use std::net::SocketAddr;
use std::time::Duration;

use crate::errors::LuminaFfiError;

/// The answer from the person at the computer. When granted, these fields make a pairing
/// exactly like a pairing link's (`lumina://pair?n=&a=&f=&c=&d=&p=`).
#[derive(uniffi::Record, Clone)]
pub struct LuminaAccessResult {
    pub granted: bool,
    /// Why not, in words for people.
    pub message: Option<String>,
    pub host_name: String,
    /// host:port that answered.
    pub address: String,
    /// SHA-256 of the computer's certificate, hex: the retained pairing pin.
    /// Approval compares the pending request's security code instead.
    pub fingerprint_hex: String,
    pub credential: Option<String>,
    pub device_id: Option<String>,
    pub scopes: Vec<String>,
}

const ANSWER_WAIT: Duration = Duration::from_secs(70);

/// A question on a computer's screen. Ask with [`ComputerAccessRequest::ask`], show
/// [`ComputerAccessRequest::security_code`] next to the computer's, then [`wait`](Self::wait).
#[derive(uniffi::Object)]
pub struct ComputerAccessRequest {
    runtime: tokio::runtime::Runtime,
    pending: parking_lot::Mutex<Option<lumina_transport::access::PendingAccess>>,
    fingerprint_hex: String,
    security_code: String,
    address: String,
    connection: lumina_transport::quic::QuicConnection,
}

#[uniffi::export]
impl ComputerAccessRequest {
    /// Connects and puts the question on the computer's screen. Call off the main thread.
    #[uniffi::constructor]
    pub fn ask(
        address: String,
        device_name: String,
    ) -> Result<std::sync::Arc<Self>, LuminaFfiError> {
        let runtime =
            tokio::runtime::Runtime::new().map_err(|_| LuminaFfiError::ConnectionFailed)?;
        let (pending, remote) = runtime.block_on(async {
            let remote: SocketAddr = match address.parse() {
                Ok(remote) => remote,
                Err(_) => tokio::net::lookup_host(&address)
                    .await
                    .ok()
                    .and_then(|mut found| found.next())
                    .ok_or_else(|| {
                        LuminaFfiError::InvalidInput("That address couldn't be found.".into())
                    })?,
            };
            let pending = tokio::time::timeout(
                Duration::from_secs(15),
                lumina_transport::access::begin_access(remote, &device_name, ANSWER_WAIT),
            )
            .await
            .map_err(|_| {
                LuminaFfiError::Timeout(
                    "That computer didn't answer. Check that it's on and sharing.".into(),
                )
            })?
            .map_err(|error| match error {
                // Words for people from the exchange, such as "Update Lumina on it".
                lumina_core::error::LuminaError::Other(message) => LuminaFfiError::Timeout(message),
                _ => LuminaFfiError::Timeout(
                    "That computer didn't answer. Check that it's on and sharing.".into(),
                ),
            })?;
            Ok::<_, LuminaFfiError>((pending, remote))
        })?;
        Ok(std::sync::Arc::new(Self {
            fingerprint_hex: lumina_crypto::cert_fingerprint_hex(&pending.certificate),
            security_code: pending
                .security_code
                .as_deref()
                .map(lumina_crypto::access_sas::format_security_code)
                .unwrap_or_default(),
            connection: pending.connection(),
            pending: parking_lot::Mutex::new(Some(pending)),
            runtime,
            address: remote.to_string(),
        }))
    }

    /// Six digits ("123 456") to show while the person at the computer compares them with
    /// the code on their screen. Empty when the computer refused before asking anyone;
    /// [`wait`](Self::wait) then returns that refusal at once.
    pub fn security_code(&self) -> String {
        self.security_code.clone()
    }

    /// Blocks until the person answers (about a minute at most). Call off the main thread.
    pub fn wait(&self) -> Result<LuminaAccessResult, LuminaFfiError> {
        let pending = self
            .pending
            .lock()
            .take()
            .ok_or_else(|| LuminaFfiError::InvalidInput("Already answered.".into()))?;
        let outcome = self
            .runtime
            .block_on(pending.answer(ANSWER_WAIT))
            .map_err(|error| LuminaFfiError::Timeout(error.to_string()))?;
        let decision = outcome.decision;
        Ok(LuminaAccessResult {
            granted: decision.granted
                && decision.credential.is_some()
                && decision.device_id.is_some(),
            message: decision.message,
            host_name: decision.host_name,
            address: self.address.clone(),
            fingerprint_hex: self.fingerprint_hex.clone(),
            credential: decision.credential,
            device_id: decision.device_id,
            scopes: decision.scopes,
        })
    }

    /// Withdraws the question (the person changed their mind on this device).
    pub fn cancel(&self) {
        self.connection.close(0, b"access withdrawn");
    }
}
