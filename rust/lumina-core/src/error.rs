use thiserror::Error;

#[derive(Debug, Error)]
pub enum LuminaError {
    #[error("session not found: {0}")]
    SessionNotFound(String),

    #[error("connection failed: {0}")]
    ConnectionFailed(String),

    #[error("capability negotiation failed: {0}")]
    NegotiationFailed(String),

    #[error("codec error: {0}")]
    Codec(String),

    #[error("transport error: {0}")]
    Transport(String),

    #[error("crypto error: {0}")]
    Crypto(String),

    #[error("authentication failed: {0}")]
    Auth(String),

    #[error("capture error: {0}")]
    Capture(String),

    #[error("io error: {0}")]
    Io(#[from] std::io::Error),

    #[error("{0}")]
    Other(String),
}

pub type Result<T> = std::result::Result<T, LuminaError>;