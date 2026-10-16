//! Host-configured private paths that remote file operations must refuse.
use std::path::{Path, PathBuf};

/// Every private path this host process was configured with. The defaults
/// are relative (`config/host-identity`), so a host started from `$HOME`
/// keeps its key and trust store in a *visible* folder that the generic
/// hidden-path rule would not cover.
pub(crate) fn configured(args: &crate::cli::Args) -> Vec<PathBuf> {
    let trust = &args.trust_store;
    let mut paths = vec![
        args.identity_dir.clone(),
        args.cert_out.clone(),
        trust.clone(),
        // Sidecars written next to the store (legacy key, lock, recovery
        // copy, last-seen activity).
        trust.with_extension("key"),
        with_suffix(trust, ".lock"),
        with_suffix(trust, ".tmp"),
        crate::device_activity::activity_path(trust),
        // File-held trust wrapping keys (may be relocated by LUMINA_TRUST_KEY_DIR).
        crate::trust_key::KeyStores::for_store(trust).file_dir,
    ];
    paths.extend(
        [
            &args.sharing_state,
            &args.relay_device_token_file,
            &args.relay_routing_password_file,
            &args.export_pairing,
            &args.check_pairing,
            &args.rotation_credential_file,
            &args.device_password_file,
            &args.audit_log,
        ]
        .into_iter()
        .flatten()
        .cloned(),
    );
    paths
}

fn with_suffix(path: &Path, suffix: &str) -> PathBuf {
    let mut name = path.as_os_str().to_os_string();
    name.push(suffix);
    PathBuf::from(name)
}

/// Deny remote file operations on this host's own identity, trust and
/// credential files wherever they were configured.
pub(crate) fn protect(args: &crate::cli::Args) {
    for path in configured(args) {
        lumina_core::file_browser::protect_host_path(path);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use clap::Parser;

    #[test]
    fn host_identity_trust_and_credential_paths_are_registered() {
        let args = crate::cli::Args::parse_from([
            "lumina-host-agent",
            "--audit-log",
            "/srv/lumina/audit.db",
            "--relay-device-token-file",
            "/srv/lumina/relay.token",
        ]);
        let paths = configured(&args);
        for expected in [
            "config/host-identity",
            "config/host-identity/device-trust.json",
            "config/host-identity/device-trust.key",
            "config/host-identity/device-trust.json.lock",
            "config/host-identity/device-activity.json",
            "/srv/lumina/audit.db",
            "/srv/lumina/relay.token",
        ] {
            assert!(
                paths.contains(&PathBuf::from(expected)),
                "{expected} must be protected"
            );
        }
    }

    #[test]
    fn a_visible_identity_dir_under_home_is_refused_once_registered() {
        let home =
            std::env::temp_dir().join(format!("lumina-private-paths-{}", std::process::id()));
        let identity = home.join("config/host-identity");
        std::fs::create_dir_all(&identity).unwrap();
        std::fs::write(identity.join("host-key.der"), b"key").unwrap();
        std::fs::create_dir_all(home.join("Documents")).unwrap();
        let home = home.canonicalize().unwrap();
        let key = home.join("config/host-identity/host-key.der");
        let resolve = |path: &Path| {
            lumina_core::file_browser::resolve_safe_path(path.to_str().unwrap(), &home)
        };
        assert!(
            resolve(&key).is_ok(),
            "precondition: visible and unprotected"
        );
        lumina_core::file_browser::protect_host_path(home.join("config/host-identity"));
        assert!(resolve(&key).is_err());
        assert!(resolve(&home.join("Documents")).is_ok());
        let _ = std::fs::remove_dir_all(&home);
    }
}
