//! Paths the embedded host must never serve to, or accept from, a viewer.
//!
//! The dedicated host registers its configured identity and trust files
//! (`lumina-host-agent/src/private_paths.rs`). The embedded host has no such
//! configuration: it writes the certificate the app names, and the app keeps
//! its credential key in fixed places next to it. These are registered with the
//! same `protect_host_path` mechanism before the listener accepts anyone.
use std::path::{Path, PathBuf};

/// The app's sealed credential key on Android (`filesDir/credential-key.enc`)
/// and the plain key file name used on desktop (`~/.lumina/credential.key`).
const CREDENTIAL_KEY_FILES: &[&str] = &["credential-key.enc", "credential.key"];

pub(crate) fn embedded_private_paths(cert_path: Option<&Path>) -> Vec<PathBuf> {
    let mut paths = Vec::new();
    if let Some(cert) = cert_path {
        paths.push(absolute(cert));
        // The certificate lives in the app's own data folder (Android
        // `filesDir`, iOS `Documents`), next to the app's key material.
        if let Some(directory) = absolute(cert).parent() {
            paths.extend(CREDENTIAL_KEY_FILES.iter().map(|name| directory.join(name)));
        }
    }
    if let Some(home) = lumina_core::file_browser::home_directory() {
        // Desktop credential key, upload staging and received files.
        let lumina = home.join(".lumina");
        paths.extend(CREDENTIAL_KEY_FILES.iter().map(|name| lumina.join(name)));
        paths.push(lumina);
    }
    paths
}

fn absolute(path: &Path) -> PathBuf {
    if path.is_absolute() {
        return path.to_path_buf();
    }
    std::env::current_dir()
        .map(|directory| directory.join(path))
        .unwrap_or_else(|_| path.to_path_buf())
}

pub(crate) fn protect(cert_path: Option<&Path>) {
    for path in embedded_private_paths(cert_path) {
        lumina_core::file_browser::protect_host_path(path);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use lumina_core::file_browser::{RemoteAccess, resolve_safe_path_for, validate_remote_access};

    #[test]
    fn the_embedded_host_certificate_and_credential_keys_are_refused_for_read_and_write() {
        let home =
            std::env::temp_dir().join(format!("lumina-ffi-private-paths-{}", std::process::id()));
        let app_data = home.join("Documents");
        std::fs::create_dir_all(&app_data).unwrap();
        let home = home.canonicalize().unwrap();
        let app_data = home.join("Documents");
        let cert = app_data.join("host-cert.der");
        let key = app_data.join("credential-key.enc");
        let neighbour = app_data.join("holiday.jpg");
        for file in [&cert, &key, &neighbour] {
            std::fs::write(file, b"bytes").unwrap();
        }
        let readable = |path: &Path| {
            resolve_safe_path_for(path.to_str().unwrap(), &home, RemoteAccess::Read).is_ok()
        };
        assert!(readable(&cert) && readable(&key), "precondition: visible");

        protect(Some(&cert));

        for path in [&cert, &key] {
            assert!(!readable(path), "{path:?} must not be readable");
            assert!(
                resolve_safe_path_for(path.to_str().unwrap(), &home, RemoteAccess::Write).is_err(),
                "{path:?} must not be writable"
            );
            assert!(validate_remote_access(path, &home, RemoteAccess::Write).is_err());
        }
        assert!(readable(&neighbour), "ordinary files beside it stay shared");
        let paths = embedded_private_paths(Some(&cert));
        assert!(paths.contains(&cert));
        if let Some(real_home) = lumina_core::file_browser::home_directory() {
            assert!(paths.contains(&real_home.join(".lumina/credential.key")));
        }
        let _ = std::fs::remove_dir_all(&home);
    }
}
