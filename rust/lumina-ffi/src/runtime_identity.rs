//! Native build identity exposed before callers use the rest of the FFI surface.

include!(concat!(env!("OUT_DIR"), "/native_identity_stamp.rs"));

const IDENTITY_SCHEMA_VERSION: u32 = 1;
const MAX_SOURCE_REVISION_LENGTH: usize = 128;
const MAX_BUILD_ID_LENGTH: usize = 128;
const MAX_ABI_ID_LENGTH: usize = 64;

const DEFAULT_SOURCE_REVISION: &str = "source-unknown";
const DEFAULT_BUILD_ID: &str = "source-build";
const DEFAULT_ABI_ID: &str = "uniffi-0.32";

fn bounded_token<'a>(value: &'a str, max_length: usize, fallback: &'static str) -> &'a str {
    if value.is_empty()
        || value.len() > max_length
        || !value
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'.' | b'_' | b'-'))
    {
        fallback
    } else {
        // The metadata strings are compile-time values, so returning a borrowed
        // value is safe and avoids allocating or accepting unbounded input.
        value
    }
}

/// Return the bounded identity of the native library currently loaded by the app.
///
/// Release builds may inject `LUMINA_SOURCE_REVISION`, `LUMINA_BUILD_ID`, and
/// `LUMINA_ABI_ID` at compile time. The package version and stable UniFFI token
/// keep local/source builds usable when release metadata is not injected.
#[uniffi::export]
pub fn runtime_identity() -> String {
    let source_revision = bounded_token(
        option_env!("LUMINA_SOURCE_REVISION").unwrap_or(DEFAULT_SOURCE_REVISION),
        MAX_SOURCE_REVISION_LENGTH,
        DEFAULT_SOURCE_REVISION,
    );
    let build_id = bounded_token(
        option_env!("LUMINA_BUILD_ID").unwrap_or(env!("CARGO_PKG_VERSION")),
        MAX_BUILD_ID_LENGTH,
        DEFAULT_BUILD_ID,
    );
    let abi_id = bounded_token(
        option_env!("LUMINA_ABI_ID").unwrap_or(DEFAULT_ABI_ID),
        MAX_ABI_ID_LENGTH,
        DEFAULT_ABI_ID,
    );

    serde_json::json!({
        "schema_version": IDENTITY_SCHEMA_VERSION,
        "source_revision": source_revision,
        "build_id": build_id,
        "abi_id": abi_id,
    })
    .to_string()
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::Value;

    #[test]
    fn exported_identity_is_bounded_and_uses_wire_fields() {
        let value: Value = serde_json::from_str(&runtime_identity()).expect("valid identity JSON");
        assert_eq!(value["schema_version"], IDENTITY_SCHEMA_VERSION);

        for (field, max_length) in [
            ("source_revision", MAX_SOURCE_REVISION_LENGTH),
            ("build_id", MAX_BUILD_ID_LENGTH),
            ("abi_id", MAX_ABI_ID_LENGTH),
        ] {
            let token = value[field].as_str().expect("identity token");
            assert!(!token.is_empty());
            assert!(token.len() <= max_length);
            assert!(token.bytes().all(|byte| {
                byte.is_ascii_alphanumeric() || matches!(byte, b'.' | b'_' | b'-')
            }));
        }
        assert!(runtime_identity().len() <= 512);
    }

    #[test]
    fn invalid_compile_time_metadata_falls_back_without_truncation() {
        assert_eq!(bounded_token("bad value", 128, "fallback"), "fallback");
        assert_eq!(bounded_token(&"x".repeat(129), 128, "fallback"), "fallback");
        assert_eq!(bounded_token("valid-token", 128, "fallback"), "valid-token");
    }
}
