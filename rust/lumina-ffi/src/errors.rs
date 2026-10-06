#[derive(uniffi::Error, Debug)]
pub enum LuminaFfiError {
    NotInitialized,
    AlreadyConnected,
    ConnectionFailed,
    /// The host's active encoder could not be matched to a viewer decoder.
    NegotiationFailed(String),
    Transport,
    FileTransfer,
    PeerUpdateRequired,
    /// E2EE handshake failed: the peer could not be authenticated (wrong
    /// credential / unauthorized viewer) or the handshake was malformed.
    AuthFailed,
    /// At-rest credential AEAD failed: bad key length, malformed ciphertext,
    /// or authentication-tag mismatch (tampering / wrong key).
    Crypto,
    /// Caller-supplied input was invalid (e.g. malformed VPN config JSON, or a
    /// privileged operation failed because the process lacks permissions).
    InvalidInput(String),
    /// A bounded wait expired (e.g. a control send stalled behind a blocked
    /// transport for longer than the FFI timeout). The message explains what
    /// timed out.
    Timeout(String),
}

impl std::fmt::Display for LuminaFfiError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::NotInitialized => write!(f, "engine not initialized"),
            Self::AlreadyConnected => write!(f, "already connected"),
            Self::ConnectionFailed => write!(f, "connection failed"),
            Self::NegotiationFailed(msg) => write!(f, "video negotiation failed: {msg}"),
            Self::Transport => write!(f, "transport error"),
            Self::FileTransfer => write!(f, "file transfer failed"),
            Self::PeerUpdateRequired => {
                write!(f, "update the peer to confirm file transfer completion")
            }
            Self::AuthFailed => write!(f, "authentication failed"),
            Self::Crypto => write!(f, "cryptography error"),
            Self::InvalidInput(msg) => write!(f, "invalid input: {msg}"),
            Self::Timeout(msg) => write!(f, "timed out: {msg}"),
        }
    }
}

impl From<lumina_core::error::LuminaError> for LuminaFfiError {
    fn from(error: lumina_core::error::LuminaError) -> Self {
        match error {
            lumina_core::error::LuminaError::Auth(_) => LuminaFfiError::AuthFailed,
            lumina_core::error::LuminaError::NegotiationFailed(message) => {
                LuminaFfiError::NegotiationFailed(message)
            }
            lumina_core::error::LuminaError::SessionNotFound(_) => LuminaFfiError::NotInitialized,
            _ => LuminaFfiError::ConnectionFailed,
        }
    }
}
