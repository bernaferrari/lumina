#[derive(uniffi::Error, Debug)]
pub enum LuminaFfiError {
    NotInitialized,
    AlreadyConnected,
    ConnectionFailed,
    Transport,
    FileTransfer,
}

impl std::fmt::Display for LuminaFfiError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::NotInitialized => write!(f, "engine not initialized"),
            Self::AlreadyConnected => write!(f, "already connected"),
            Self::ConnectionFailed => write!(f, "connection failed"),
            Self::Transport => write!(f, "transport error"),
            Self::FileTransfer => write!(f, "file transfer failed"),
        }
    }
}
