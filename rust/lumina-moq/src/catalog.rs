//! MoQT namespace / track names (see cloudflare/moq-rs `moq-clock-ietf`).

pub const DEFAULT_NAMESPACE: &str = "lumina";
pub const TRACK_VIDEO: &str = "video";
pub const TRACK_CONTROL: &str = "control";

/// Suggested UDP port when running `moq-relay-ietf` beside Lumina QUIC (4433).
pub const DEFAULT_RELAY_PORT: u16 = 4443;

#[cfg(test)]
mod tests {
    use super::*;
    use moq_transport::coding::TrackNamespace;

    #[test]
    fn catalog_constants_and_default_namespace_accessors_match() {
        assert_eq!(DEFAULT_NAMESPACE, "lumina");
        assert_eq!(TRACK_VIDEO, "video");
        assert_eq!(TRACK_CONTROL, "control");
        assert_eq!(DEFAULT_RELAY_PORT, 4443);
        assert_ne!(TRACK_VIDEO, TRACK_CONTROL);
        assert_eq!(crate::publisher_default_namespace(), DEFAULT_NAMESPACE);
        assert_eq!(crate::subscriber_default_namespace(), DEFAULT_NAMESPACE);
    }

    #[test]
    fn track_namespace_parses_default_and_hierarchical_paths() {
        let default_ns = TrackNamespace::from_utf8_path(DEFAULT_NAMESPACE);
        assert_eq!(default_ns.fields.len(), 1);
        assert_eq!(default_ns.fields[0].value.as_slice(), b"lumina");
        assert_eq!(default_ns.to_utf8_path(), "/lumina");

        let nested = TrackNamespace::from_utf8_path("lumina/host-42/display-0");
        assert_eq!(nested.fields.len(), 3);
        assert_eq!(nested.fields[0].value.as_slice(), b"lumina");
        assert_eq!(nested.fields[1].value.as_slice(), b"host-42");
        assert_eq!(nested.fields[2].value.as_slice(), b"display-0");
        assert_eq!(nested.to_utf8_path(), "/lumina/host-42/display-0");

        let empty = TrackNamespace::from_utf8_path("");
        assert_eq!(empty.fields.len(), 1);
        assert!(empty.fields[0].value.is_empty());
    }
}
