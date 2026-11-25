use std::fs;
use std::io::Read as _;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU32, Ordering};

use crate::error::{LuminaError, Result};

use super::download::open_regular_download;
use super::listing::{ListingCaps, list_directory_in};
use super::*;

static TEMP_COUNTER: AtomicU32 = AtomicU32::new(0);

/// Unique scratch directory under the system temp dir (the crate keeps a
/// zero-dev-dependency policy, so there is no tempfile helper).
fn scratch_dir(label: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!(
        "lumina-file-browser-{label}-{}-{}",
        std::process::id(),
        TEMP_COUNTER.fetch_add(1, Ordering::Relaxed)
    ));
    fs::create_dir_all(&dir).expect("create scratch dir");
    dir
}

/// Best-effort recursive cleanup, even when an assertion fails.
struct RemoveOnDrop(PathBuf);

impl Drop for RemoveOnDrop {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

fn assert_transport_error<T: std::fmt::Debug>(result: Result<T>, needle: &str) {
    match result {
        Err(LuminaError::Transport(message)) => assert!(
            message.contains(needle),
            "expected {needle:?} in transport error, got {message:?}"
        ),
        other => panic!("expected transport error {needle:?}, got {other:?}"),
    }
}

#[test]
fn remote_files_cannot_read_secrets_or_write_startup_locations() {
    let root = scratch_dir("protected");
    let _guard = RemoveOnDrop(root.clone());
    let home = root.canonicalize().unwrap();
    for relative in [
        ".lumina/identity/host-key.der",
        ".ssh/id_ed25519",
        ".config/autostart/start.desktop",
        "Library/LaunchAgents/start.plist",
        "AppData/Roaming/startup/run.exe",
    ] {
        let path = home.join(relative);
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        fs::write(&path, b"private").unwrap();
        assert!(
            resolve_safe_path(path.to_str().unwrap(), &home).is_err(),
            "{relative} must be protected"
        );
    }
    fs::create_dir_all(home.join("Downloads")).unwrap();
    fs::write(home.join("Downloads/photo.txt"), b"share").unwrap();
    assert!(resolve_safe_path("Downloads/photo.txt", &home).is_ok());
}

fn touch(home: &Path, relative: &str) -> PathBuf {
    let path = home.join(relative);
    fs::create_dir_all(path.parent().unwrap()).unwrap();
    fs::write(&path, b"private").unwrap();
    path
}

#[test]
fn lumina_state_and_secret_stores_are_denied_for_every_access() {
    let root = scratch_dir("deny-classes");
    let _guard = RemoveOnDrop(root.clone());
    let home = root.canonicalize().unwrap();
    for relative in [
        // Lumina's own identity, trust store, credential key, state.
        ".config/lumina/sharing/identity/host-key.der",
        ".config/lumina/sharing/identity/device-trust.json",
        ".lumina/credential.key",
        ".local/share/lumina/trust-keys/store.key",
        ".local/state/lumina/state.json",
        // Well-known secret stores.
        ".ssh/authorized_keys",
        ".gnupg/private-keys-v1.d/key",
        ".local/share/keyrings/login.keyring",
        ".password-store/bank.gpg",
        ".aws/credentials",
        ".kube/config",
        ".docker/config.json",
        ".netrc",
        // Browser profiles, including the visible snap sandbox.
        ".mozilla/firefox/profile/logins.json",
        ".config/google-chrome/Default/Cookies",
        "snap/chromium/common/chromium/Default/Login Data",
        "Library/Keychains/login.keychain-db",
    ] {
        let path = touch(&home, relative);
        for access in [RemoteAccess::Read, RemoteAccess::Write] {
            assert!(
                resolve_safe_path_for(path.to_str().unwrap(), &home, access).is_err(),
                "{relative} must be denied for {access:?}"
            );
            assert!(
                validate_remote_access(&path, &home, access).is_err(),
                "{relative} must be denied for {access:?} without resolution"
            );
        }
    }
}

#[test]
fn writes_are_denied_in_code_execution_locations() {
    let root = scratch_dir("deny-exec");
    let _guard = RemoveOnDrop(root.clone());
    let home = root.canonicalize().unwrap();
    for relative in [
        "bin/ls",
        ".local/bin/tool",
        ".config/autostart/run.desktop",
        ".config/systemd/user/evil.service",
        ".config/hypr/hyprland.conf",
        ".bashrc",
        ".zshrc",
        ".profile",
    ] {
        let path = touch(&home, relative);
        assert!(
            validate_remote_access(&path, &home, RemoteAccess::Write).is_err(),
            "{relative} must not be writable"
        );
        let directory = path.parent().unwrap();
        assert!(
            resolve_safe_path_for(directory.to_str().unwrap(), &home, RemoteAccess::Write).is_err()
                || directory == home,
            "{relative}'s directory must not accept uploads"
        );
    }
    // ~/bin is visible: it may be browsed and read, never written.
    let tool = home.join("bin/ls");
    assert!(resolve_safe_path_for(tool.to_str().unwrap(), &home, RemoteAccess::Read).is_ok());
    assert!(resolve_safe_path_for("bin", &home, RemoteAccess::Write).is_err());
}

#[test]
fn visible_documents_and_downloads_remain_readable_and_writable() {
    let root = scratch_dir("allow");
    let _guard = RemoveOnDrop(root.clone());
    let home = root.canonicalize().unwrap();
    for relative in ["Documents/report.pdf", "Downloads/photo.jpg", "notes.txt"] {
        let path = touch(&home, relative);
        for access in [RemoteAccess::Read, RemoteAccess::Write] {
            assert_eq!(
                resolve_safe_path_for(relative, &home, access).unwrap(),
                path,
                "{relative} {access:?}"
            );
        }
    }
    assert!(resolve_safe_path_for("Documents", &home, RemoteAccess::Write).is_ok());
    assert!(
        validate_remote_access(&home.join("Downloads/new.txt"), &home, RemoteAccess::Write).is_ok()
    );
}

#[test]
fn host_configured_private_paths_are_denied_even_when_visible() {
    let root = scratch_dir("registered");
    let _guard = RemoveOnDrop(root.clone());
    let home = root.canonicalize().unwrap();
    let key = touch(&home, "lumina-identity/host-key.der");
    touch(&home, "lumina-identity-public/readme.txt");
    assert!(resolve_safe_path(key.to_str().unwrap(), &home).is_ok());
    protect_host_path(home.join("lumina-identity"));
    assert!(resolve_safe_path(key.to_str().unwrap(), &home).is_err());
    assert!(resolve_safe_path("lumina-identity", &home).is_err());
    // Prefix matching is per component, not per character.
    assert!(resolve_safe_path("lumina-identity-public/readme.txt", &home).is_ok());
}

#[cfg(unix)]
#[test]
fn visible_symlinks_into_protected_locations_are_refused() {
    use std::os::unix::fs::symlink;

    let root = scratch_dir("symlink-protected");
    let _guard = RemoveOnDrop(root.clone());
    let home = root.canonicalize().unwrap();
    let secret = touch(&home, ".ssh/id_ed25519");
    let state = touch(&home, ".config/lumina/sharing/identity/device-trust.json");
    fs::create_dir_all(home.join("Documents")).unwrap();
    symlink(&secret, home.join("Documents/key.txt")).unwrap();
    symlink(home.join(".config/lumina"), home.join("Documents/lumina")).unwrap();
    symlink(
        home.join(".config/autostart"),
        home.join("Documents/autostart"),
    )
    .unwrap();
    fs::create_dir_all(home.join(".config/autostart")).unwrap();
    for (link, access) in [
        ("Documents/key.txt", RemoteAccess::Read),
        ("Documents/lumina", RemoteAccess::Read),
        ("Documents/autostart", RemoteAccess::Write),
    ] {
        assert!(
            resolve_safe_path_for(link, &home, access).is_err(),
            "{link} must be refused for {access:?}"
        );
    }
    assert!(
        resolve_safe_path_for(
            home.join("Documents/lumina/sharing/identity/device-trust.json")
                .to_str()
                .unwrap(),
            &home,
            RemoteAccess::Read
        )
        .is_err(),
        "{state:?} must not be reachable through a visible link"
    );
}

#[cfg(unix)]
#[test]
fn listings_omit_hidden_and_protected_entries() {
    use std::os::unix::fs::symlink;

    let Some((dir, _guard)) = home_scratch("listing") else {
        return;
    };
    fs::write(dir.join("visible.txt"), b"ok").unwrap();
    fs::write(dir.join(".hidden"), b"no").unwrap();
    fs::create_dir_all(dir.join(".config")).unwrap();
    fs::create_dir_all(dir.join("Pictures")).unwrap();
    let home = home_directory().unwrap();
    // A visible name that leads into a hidden secret store.
    fs::create_dir_all(dir.join(".ssh")).unwrap();
    symlink(dir.join(".ssh"), dir.join("keys")).unwrap();
    let listing = list_directory(dir.to_str().unwrap());
    assert!(listing.error.is_none(), "{:?}", listing.error);
    let names: Vec<_> = listing
        .entries
        .iter()
        .map(|entry| entry.name.as_str())
        .collect();
    assert_eq!(names, ["Pictures", "visible.txt"], "home={home:?}");
    // The home listing never contains dot entries either.
    let home_listing = list_directory("");
    assert!(
        home_listing
            .entries
            .iter()
            .all(|entry| !entry.name.starts_with('.'))
    );
}

#[test]
fn listing_errors_never_reveal_whether_a_path_exists() {
    let root = scratch_dir("listing-errors");
    let _guard = RemoveOnDrop(root.clone());
    let outside = scratch_dir("listing-outside");
    let _outside_guard = RemoveOnDrop(outside.clone());
    let home = root.canonicalize().unwrap();
    touch(&home, ".ssh/id_ed25519");
    touch(&home, "Documents/report.pdf");
    let list = |path: &str| list_directory_in(path, &home, Vec::new(), ListingCaps::DEFAULT);
    let existing_outside = outside.canonicalize().unwrap();
    let missing_outside = existing_outside.join("missing");
    for path in [
        existing_outside.to_str().unwrap(),
        missing_outside.to_str().unwrap(),
        "/",
        "missing-inside-home",
        ".ssh",
        "Documents/../.ssh",
    ] {
        let listing = list(path);
        assert_eq!(
            listing.error.as_deref(),
            Some(LISTING_NOT_AVAILABLE),
            "{path}"
        );
        assert!(listing.entries.is_empty());
        assert_eq!(
            listing.current_path, path,
            "only the request is echoed back"
        );
    }
    assert_eq!(
        list("Documents/report.pdf").error.as_deref(),
        Some(LISTING_NOT_A_FOLDER)
    );
    let documents = list("Documents");
    assert_eq!(documents.error, None);
    assert!(!documents.truncated);
}

#[test]
fn listings_are_capped_and_flag_truncation() {
    let root = scratch_dir("listing-cap");
    let _guard = RemoveOnDrop(root.clone());
    let home = root.canonicalize().unwrap();
    for index in 0..12 {
        touch(&home, &format!("big/file-{index:02}.txt"));
    }
    let caps = |entries, scan, bytes| ListingCaps {
        entries,
        scan,
        bytes,
    };
    let by_entries = list_directory_in("big", &home, Vec::new(), caps(5, 100, usize::MAX));
    assert_eq!(by_entries.entries.len(), 5);
    assert!(by_entries.truncated);
    let by_scan = list_directory_in("big", &home, Vec::new(), caps(100, 3, usize::MAX));
    assert_eq!(by_scan.entries.len(), 3);
    assert!(by_scan.truncated);
    let by_bytes = list_directory_in("big", &home, Vec::new(), caps(100, 100, 1));
    assert!(by_bytes.entries.is_empty());
    assert!(by_bytes.truncated);
    let complete = list_directory_in("big", &home, Vec::new(), caps(12, 12, usize::MAX));
    assert_eq!(complete.entries.len(), 12);
    assert!(!complete.truncated);
    // The flag is optional on the wire: absent when false, readable by old parsers.
    let wire = serde_json::to_value(&complete).unwrap();
    assert!(wire.get("truncated").is_none());
    let wire = serde_json::to_value(&by_entries).unwrap();
    assert_eq!(wire["truncated"], true);
    let mut old = wire.clone();
    old.as_object_mut().unwrap().remove("truncated");
    let parsed: DirListPayload = serde_json::from_value(old).unwrap();
    assert!(!parsed.truncated);
    assert_eq!(MAX_DIR_ENTRIES, 10_000);
}

#[test]
fn directory_control_accepts_the_full_listing_limit() {
    let entry = DirEntry {
        name: "sample".into(),
        path: "/Users/example/sample".into(),
        is_dir: false,
        size_bytes: 42,
    };
    let mut listing = DirListPayload {
        request_id: None,
        folder_transfer: None,
        current_path: "/Users/example".into(),
        parent_path: None,
        entries: vec![entry.clone(); MAX_DIR_ENTRIES],
        shortcuts: Vec::new(),
        error: None,
        truncated: false,
    };
    let encode = crate::control::ControlMessage::dir_list;
    let message = encode(&listing);
    assert_eq!(message.parse_dir_list().unwrap(), listing);
    let mut parts = directory_parts(&message.payload);
    let first = parts.next().unwrap();
    let second = parts.next().unwrap();
    let mut receiver = DirectoryParts::default();
    assert!(receiver.receive(&second.payload).is_err());
    assert!(receiver.receive(&first.payload).unwrap().is_none());
    assert!(receiver.receive(&second.payload).unwrap().is_none());
    let mut assembled = None;
    for part in parts {
        assembled = receiver.receive(&part.payload).unwrap();
    }
    assert_eq!(assembled.unwrap(), message.payload);
    listing.entries.push(entry);
    assert!(encode(&listing).parse_dir_list().is_err());
}

#[test]
fn writes_are_denied_for_powershell_profiles_and_desktop_launchers() {
    let root = scratch_dir("deny-launchers");
    let _guard = RemoveOnDrop(root.clone());
    let home = root.canonicalize().unwrap();
    for relative in [
        "Documents/WindowsPowerShell/Microsoft.PowerShell_profile.ps1",
        "Documents/PowerShell/profile.ps1",
        "Documents/PowerShell/Modules/Evil/Evil.psm1",
        "OneDrive/Documents/WindowsPowerShell/profile.ps1",
        "OneDrive - Contoso/Documents/PowerShell/profile.ps1",
        "Desktop/launcher.desktop",
        "Desktop/LAUNCHER.DESKTOP",
        ".local/share/applications/evil.desktop",
        ".config/autostart/evil.desktop",
    ] {
        let path = touch(&home, relative);
        assert!(
            validate_remote_access(&path, &home, RemoteAccess::Write).is_err(),
            "{relative} must not be writable"
        );
    }
    assert!(
        resolve_safe_path_for("Documents/PowerShell", &home, RemoteAccess::Write).is_err(),
        "the profile folder must not accept uploads"
    );
    // Reading them stays allowed, and ordinary neighbours stay writable.
    assert!(
        resolve_safe_path_for(
            "Documents/PowerShell/profile.ps1",
            &home,
            RemoteAccess::Read
        )
        .is_ok()
    );
    for relative in [
        "Documents/report.ps1",
        "Documents/PowerShell notes.txt",
        "Desktop/notes.txt",
        "Desktop/project/app.desktop",
        "Downloads/app.desktop",
    ] {
        let path = touch(&home, relative);
        assert!(
            validate_remote_access(&path, &home, RemoteAccess::Write).is_ok(),
            "{relative} must stay writable"
        );
    }
}

#[cfg(windows)]
#[test]
fn windows_downloads_refuse_a_symlinked_leaf() {
    let root = scratch_dir("windows-reparse");
    let _guard = RemoveOnDrop(root.clone());
    let target = root.join("target.txt");
    fs::write(&target, b"secret").unwrap();
    assert!(open_regular_download(&target).is_ok());
    let link = root.join("link.txt");
    if std::os::windows::fs::symlink_file(&target, &link).is_err() {
        eprintln!("symlink creation needs Developer Mode or elevation; skipping");
        return;
    }
    assert!(open_regular_download(&link).is_err());
}

#[test]
fn resolve_safe_path_accepts_relative_and_absolute_paths_inside_home() {
    let scratch = scratch_dir("resolve");
    let _guard = RemoveOnDrop(scratch.clone());
    let home = scratch.canonicalize().expect("canonical home");
    fs::create_dir_all(home.join("sub")).unwrap();
    fs::write(home.join("sub/file.txt"), b"data").unwrap();

    // Relative paths resolve against home.
    assert_eq!(
        resolve_safe_path("sub/file.txt", &home).unwrap(),
        home.join("sub/file.txt")
    );
    assert_eq!(resolve_safe_path("sub", &home).unwrap(), home.join("sub"));
    // The empty path is home itself (list_directory's default target).
    assert_eq!(resolve_safe_path("", &home).unwrap(), home);
    // Dot components are harmless.
    assert_eq!(
        resolve_safe_path("sub/./file.txt", &home).unwrap(),
        home.join("sub/file.txt")
    );
    // Absolute paths inside home are canonicalized and accepted.
    assert_eq!(
        resolve_safe_path(home.join("sub/file.txt").to_str().unwrap(), &home).unwrap(),
        home.join("sub/file.txt")
    );
}

#[test]
fn resolve_safe_path_rejects_parent_components_even_when_they_stay_inside_home() {
    let scratch = scratch_dir("traversal");
    let _guard = RemoveOnDrop(scratch.clone());
    let home = scratch.canonicalize().unwrap();
    fs::create_dir_all(home.join("a/b")).unwrap();

    // "a/../b" would land inside home, but any `..` is denied outright.
    assert_transport_error(resolve_safe_path("a/../b", &home), "path traversal denied");
    assert_transport_error(
        resolve_safe_path("../../etc", &home),
        "path traversal denied",
    );
}

#[test]
fn resolve_safe_path_rejects_absolute_paths_outside_home() {
    let home_scratch = scratch_dir("inside");
    let _home_guard = RemoveOnDrop(home_scratch.clone());
    let outside_scratch = scratch_dir("outside");
    let _outside_guard = RemoveOnDrop(outside_scratch.clone());
    let home = home_scratch.canonicalize().unwrap();
    fs::write(outside_scratch.join("secret.txt"), b"x").unwrap();
    let outside = outside_scratch.join("secret.txt").canonicalize().unwrap();

    assert_transport_error(
        resolve_safe_path(outside.to_str().unwrap(), &home),
        "path outside home directory",
    );
}

#[test]
fn resolve_safe_path_errors_on_missing_targets() {
    let scratch = scratch_dir("missing");
    let _guard = RemoveOnDrop(scratch.clone());
    let home = scratch.canonicalize().unwrap();

    // canonicalize() fails on nonexistent paths (relative or absolute).
    assert!(matches!(
        resolve_safe_path("missing/file.txt", &home),
        Err(LuminaError::Io(_))
    ));
    assert!(matches!(
        resolve_safe_path(home.join("missing.txt").to_str().unwrap(), &home),
        Err(LuminaError::Io(_))
    ));
}

#[cfg(unix)]
#[test]
fn resolve_safe_path_judges_symlinks_by_canonical_target() {
    use std::os::unix::fs::symlink;

    let home_scratch = scratch_dir("symlink-home");
    let _home_guard = RemoveOnDrop(home_scratch.clone());
    let outside_scratch = scratch_dir("symlink-outside");
    let _outside_guard = RemoveOnDrop(outside_scratch.clone());
    let home = home_scratch.canonicalize().unwrap();
    let outside = outside_scratch.canonicalize().unwrap();

    fs::write(home.join("target.txt"), b"inside").unwrap();
    fs::write(outside.join("secret.txt"), b"outside").unwrap();
    symlink("target.txt", home.join("link.txt")).unwrap();
    symlink(outside.join("secret.txt"), home.join("escape.txt")).unwrap();

    // A symlink whose target lives under home resolves to that target.
    assert_eq!(
        resolve_safe_path("link.txt", &home).unwrap(),
        home.join("target.txt")
    );
    // A symlink escaping home is rejected after canonicalization.
    assert_transport_error(
        resolve_safe_path("escape.txt", &home),
        "path outside home directory",
    );
}

/// `open_download_file` resolves against the *real* user home, so scratch
/// files live in a hidden directory there and are removed on drop.
fn home_scratch(label: &str) -> Option<(PathBuf, RemoveOnDrop)> {
    home_directory().map(|home| {
        let dir = home.join(format!(
            "Lumina-file-browser-test-{label}-{}",
            std::process::id()
        ));
        fs::create_dir_all(&dir).expect("create home scratch dir");
        let guard = RemoveOnDrop(dir.clone());
        (dir, guard)
    })
}

#[test]
fn open_download_file_returns_readable_handle_name_and_size() {
    let Some((dir, _guard)) = home_scratch("open") else {
        eprintln!("no home directory; skipping");
        return;
    };
    fs::write(dir.join("notes.txt"), b"hello download").unwrap();

    // Absolute path under the real home.
    let (mut file, name, size) =
        open_download_file(dir.join("notes.txt").to_str().unwrap()).expect("open download");
    assert_eq!(name, "notes.txt");
    assert_eq!(size, b"hello download".len() as u64);
    let mut contents = String::new();
    file.read_to_string(&mut contents).unwrap();
    assert_eq!(contents, "hello download");

    // Relative paths resolve against the real home too.
    let relative = dir
        .strip_prefix(home_directory().unwrap())
        .unwrap()
        .join("notes.txt");
    let (_, name, _) = open_download_file(relative.to_str().unwrap()).expect("relative open");
    assert_eq!(name, "notes.txt");
}

#[test]
fn open_download_file_rejects_directories() {
    let Some((dir, _guard)) = home_scratch("dir") else {
        eprintln!("no home directory; skipping");
        return;
    };
    assert_transport_error(
        open_download_file(dir.to_str().unwrap()),
        "only regular files",
    );
}

#[test]
fn open_download_file_rejects_traversal_and_missing_paths() {
    let Some((_dir, _guard)) = home_scratch("reject") else {
        eprintln!("no home directory; skipping");
        return;
    };
    assert_transport_error(
        open_download_file("../../../etc/passwd"),
        "path traversal denied",
    );
    assert!(matches!(
        open_download_file("no/such/file.txt"),
        Err(LuminaError::Io(_))
    ));
}

#[cfg(unix)]
#[test]
fn open_download_file_follows_home_symlinks_and_rejects_escapes() {
    use std::os::unix::fs::symlink;

    let Some((dir, _guard)) = home_scratch("symlink") else {
        eprintln!("no home directory; skipping");
        return;
    };
    let outside_dir = scratch_dir("symlink-open-outside");
    let _outside_guard = RemoveOnDrop(outside_dir.clone());
    fs::write(dir.join("target.txt"), b"via link").unwrap();
    fs::write(outside_dir.join("secret.txt"), b"outside").unwrap();
    symlink("target.txt", dir.join("link.txt")).unwrap();
    symlink(outside_dir.join("secret.txt"), dir.join("escape.txt")).unwrap();

    // Downloading through an in-home symlink yields the target's name,
    // size, and readable contents.
    let (mut file, name, size) = open_download_file(dir.join("link.txt").to_str().unwrap())
        .expect("symlink under home downloads");
    assert_eq!(name, "target.txt");
    assert_eq!(size, b"via link".len() as u64);
    let mut contents = String::new();
    file.read_to_string(&mut contents).unwrap();
    assert_eq!(contents, "via link");

    // A symlink pointing out of home is refused.
    assert_transport_error(
        open_download_file(dir.join("escape.txt").to_str().unwrap()),
        "path outside home directory",
    );
}

#[test]
fn upload_policy_checks_the_final_sanitized_leaf() {
    let Some((dir, _guard)) = home_scratch("upload-policy") else {
        return;
    };
    for name in [".bashrc", ".profile", "../.ssh", "Startup", "Library"] {
        assert!(validate_upload_destination(&dir, name).is_err(), "{name}");
        assert!(
            !dir.join(crate::file_transfer::sanitize_file_name(name))
                .exists()
        );
    }
    assert!(validate_upload_destination(&dir, "ação 😀.txt").is_ok());
}

#[cfg(unix)]
#[test]
fn download_special_files_do_not_block_or_follow_replaced_links() {
    use std::os::unix::fs::symlink;
    let Some((dir, _guard)) = home_scratch("special") else {
        return;
    };
    let fifo = dir.join("pipe");
    assert!(
        std::process::Command::new("mkfifo")
            .arg(&fifo)
            .status()
            .unwrap()
            .success()
    );
    // There is deliberately no writer: a blocking open would hang this test.
    assert!(open_download_file(fifo.to_str().unwrap()).is_err());
    let canonical_leaf = dir.join("formerly-regular.txt");
    fs::write(&canonical_leaf, "old").unwrap();
    let checked =
        resolve_safe_path(canonical_leaf.to_str().unwrap(), &home_directory().unwrap()).unwrap();
    fs::remove_file(&canonical_leaf).unwrap();
    symlink("pipe", &canonical_leaf).unwrap();
    assert!(open_regular_download(&checked).is_err());
    // A replaced ancestor cannot redirect the descriptor walk either.
    let original = dir.join("original");
    fs::create_dir(&original).unwrap();
    fs::write(original.join("data.txt"), "data").unwrap();
    let checked = original.join("data.txt");
    fs::rename(&original, dir.join("moved")).unwrap();
    symlink("moved", &original).unwrap();
    assert!(open_regular_download(&checked).is_err());
}
