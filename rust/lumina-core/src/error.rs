use thiserror::Error;

/// Unified error type for every LuminaFlex crate.
///
/// Domain-specific variants keep the failure category legible in logs, and the
/// `#[from]` impls let `?` paper over [`std::io::Error`] and
/// [`serde_json::Error`] without per-call-site `map_err` boilerplate.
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

    #[error("configuration error: {0}")]
    Config(String),

    #[error("parse error: {0}")]
    Parse(#[from] serde_json::Error),

    #[error("not found: {0}")]
    NotFound(String),

    #[error("invalid input: {0}")]
    InvalidInput(String),

    #[error("io error: {0}")]
    Io(#[from] std::io::Error),

    #[error("{0}")]
    Other(String),
}

/// Workspace result alias. The error type defaults to [`LuminaError`] so common
/// call sites stay short, while still leaving an escape hatch for callers that
/// need to return a more precise error: `Result<T, MyError>`.
pub type Result<T, E = LuminaError> = std::result::Result<T, E>;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn from_io_error_maps_to_io_variant() {
        let io_err = std::io::Error::new(std::io::ErrorKind::NotFound, "missing");
        let lumina: LuminaError = io_err.into();
        assert!(matches!(lumina, LuminaError::Io(_)));
        assert!(lumina.to_string().contains("missing"));
    }

    #[test]
    fn from_serde_error_maps_to_parse_variant() {
        let err: LuminaError = serde_json::from_str::<u32>("not a number")
            .unwrap_err()
            .into();
        assert!(matches!(err, LuminaError::Parse(_)));
        assert!(err.to_string().contains("parse error"));
    }

    #[test]
    fn new_variants_carry_their_messages() {
        assert_eq!(
            LuminaError::Config("bad port".into()).to_string(),
            "configuration error: bad port"
        );
        assert_eq!(
            LuminaError::NotFound("device".into()).to_string(),
            "not found: device"
        );
        assert_eq!(
            LuminaError::InvalidInput("negative".into()).to_string(),
            "invalid input: negative"
        );
    }

    /// The default error parameter keeps `Result<T>` ergonomic while still
    /// allowing a precise error type to be substituted.
    #[test]
    fn result_alias_defaults_to_lumina_error_and_allows_override() {
        // Default path — `Result<T>` resolves to `Result<T, LuminaError>`.
        let _: Result<()> = Err::<(), _>(LuminaError::Other("default".into()));

        // Override path — a different error type is admitted without pain.
        fn precise_error() -> Result<(), &'static str> {
            Err("precise")
        }
        assert_eq!(precise_error(), Err("precise"));
    }
}
