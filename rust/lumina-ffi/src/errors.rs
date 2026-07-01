#[derive(uniffi::Error, Debug)]
pub enum LuminaFfiError {
    NotInitialized,
    AlreadyConnected,
    ConnectionFailed,
    Transport,
    FileTransfer,
    /// E2EE handshake failed: the peer could not be authenticated (wrong
    /// credential / unauthorized viewer) or the handshake was malformed.
    AuthFailed,
    /// At-rest credential AEAD failed: bad key length, malformed ciphertext,
    /// or authentication-tag mismatch (tampering / wrong key).
    Crypto,
    /// Caller-supplied input was invalid (e.g. malformed VPN config JSON, or a
    /// privileged operation failed because the process lacks permissions).
    InvalidInput(String),
}

impl std::fmt::Display for LuminaFfiError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::NotInitialized => write!(f, "engine not initialized"),
            Self::AlreadyConnected => write!(f, "already connected"),
            Self::ConnectionFailed => write!(f, "connection failed"),
            Self::Transport => write!(f, "transport error"),
            Self::FileTransfer => write!(f, "file transfer failed"),
            Self::AuthFailed => write!(f, "end-to-end authentication failed"),
            Self::Crypto => write!(f, "credential cryptography failed"),
            Self::InvalidInput(msg) => write!(f, "invalid input: {msg}"),
        }
    }
}

impl From<lumina_core::error::LuminaError> for LuminaFfiError {
    fn from(error: lumina_core::error::LuminaError) -> Self {
        match error {
            lumina_core::error::LuminaError::Auth(_) => LuminaFfiError::AuthFailed,
            lumina_core::error::LuminaError::SessionNotFound(_) => LuminaFfiError::NotInitialized,
            _ => LuminaFfiError::ConnectionFailed,
        }
    }
}
