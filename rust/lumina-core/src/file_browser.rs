use std::fs;
use std::path::{Component, Path, PathBuf};

use serde::{Deserialize, Serialize};

use crate::error::{LuminaError, Result};

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct DirShortcut {
    pub id: String,
    pub label: String,
    pub path: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct DirEntry {
    pub name: String,
    pub path: String,
    pub is_dir: bool,
    pub size_bytes: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct FolderTransferCapability {
    pub version: u32,
    pub download: bool,
    pub upload: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct DirListPayload {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub folder_transfer: Option<FolderTransferCapability>,
    pub current_path: String,
    pub parent_path: Option<String>,
    pub entries: Vec<DirEntry>,
    pub shortcuts: Vec<DirShortcut>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ListDirPayload {
    pub path: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct FileDownloadRequestPayload {
    pub path: String,
    pub transfer_id: String,
}

pub fn home_directory() -> Option<PathBuf> {
    dirs::home_dir()
}

pub fn resolve_shortcuts() -> Vec<DirShortcut> {
    let mut shortcuts = Vec::new();
    if let Some(home) = home_directory() {
        let home_str = home.display().to_string();
        shortcuts.push(DirShortcut {
            id: "home".into(),
            label: "Home".into(),
            path: home_str,
        });

        #[cfg(target_os = "macos")]
        {
            let desktop = home.join("Desktop");
            if desktop.is_dir() {
                shortcuts.push(DirShortcut {
                    id: "desktop".into(),
                    label: "Desktop".into(),
                    path: desktop.display().to_string(),
                });
            }
            let documents = home.join("Documents");
            if documents.is_dir() {
                shortcuts.push(DirShortcut {
                    id: "documents".into(),
                    label: "Documents".into(),
                    path: documents.display().to_string(),
                });
            }
            let downloads = home.join("Downloads");
            if downloads.is_dir() {
                shortcuts.push(DirShortcut {
                    id: "downloads".into(),
                    label: "Downloads".into(),
                    path: downloads.display().to_string(),
                });
            }
        }

        #[cfg(target_os = "windows")]
        {
            if let Some(user_dirs) = dirs::document_dir().and_then(|documents| {
                let desktop = documents.parent().map(|parent| parent.join("Desktop"));
                let downloads = documents.parent().map(|parent| parent.join("Downloads"));
                Some((documents, desktop, downloads))
            }) {
                let (documents, desktop, downloads) = user_dirs;
                if let Some(desktop) = desktop.filter(|path| path.is_dir()) {
                    shortcuts.push(DirShortcut {
                        id: "desktop".into(),
                        label: "Desktop".into(),
                        path: desktop.display().to_string(),
                    });
                }
                if documents.is_dir() {
                    shortcuts.push(DirShortcut {
                        id: "documents".into(),
                        label: "Documents".into(),
                        path: documents.display().to_string(),
                    });
                }
                if let Some(downloads) = downloads.filter(|path| path.is_dir()) {
                    shortcuts.push(DirShortcut {
                        id: "downloads".into(),
                        label: "Downloads".into(),
                        path: downloads.display().to_string(),
                    });
                }
            }
        }

        #[cfg(target_os = "linux")]
        {
            for (id, label, segment) in [
                ("desktop", "Desktop", "Desktop"),
                ("documents", "Documents", "Documents"),
                ("downloads", "Downloads", "Downloads"),
            ] {
                let path = home.join(segment);
                if path.is_dir() {
                    shortcuts.push(DirShortcut {
                        id: id.into(),
                        label: label.into(),
                        path: path.display().to_string(),
                    });
                }
            }
        }
    }
    shortcuts
}

pub fn list_directory(requested_path: &str) -> DirListPayload {
    let shortcuts = resolve_shortcuts();
    let home = match home_directory() {
        Some(path) => path,
        None => {
            return DirListPayload {
                folder_transfer: None,
                current_path: String::new(),
                parent_path: None,
                entries: Vec::new(),
                shortcuts,
                error: Some("Home directory unavailable".into()),
            };
        }
    };

    let target = if requested_path.trim().is_empty() {
        home.clone()
    } else {
        match resolve_safe_path(requested_path, &home) {
            Ok(path) => path,
            Err(error) => {
                return DirListPayload {
                    folder_transfer: None,
                    current_path: requested_path.to_string(),
                    parent_path: None,
                    entries: Vec::new(),
                    shortcuts,
                    error: Some(error.to_string()),
                };
            }
        }
    };

    let current_path = target.display().to_string();
    let parent_path = target.parent().and_then(|parent| {
        if parent.starts_with(&home) {
            Some(parent.display().to_string())
        } else {
            None
        }
    });

    let mut entries = match fs::read_dir(&target) {
        Ok(read_dir) => read_dir
            .filter_map(|entry| entry.ok())
            .filter_map(|entry| {
                let path = entry.path();
                let name = entry.file_name().to_string_lossy().to_string();
                if name.starts_with('.') {
                    return None;
                }
                resolve_safe_path(path.to_str()?, &home).ok()?;
                let metadata = entry.metadata().ok()?;
                let is_dir = metadata.is_dir();
                let size_bytes = if is_dir { 0 } else { metadata.len() };
                Some(DirEntry {
                    name,
                    path: path.display().to_string(),
                    is_dir,
                    size_bytes,
                })
            })
            .collect::<Vec<_>>(),
        Err(error) => {
            return DirListPayload {
                folder_transfer: None,
                current_path,
                parent_path,
                entries: Vec::new(),
                shortcuts,
                error: Some(error.to_string()),
            };
        }
    };

    entries.sort_by(|left, right| match (left.is_dir, right.is_dir) {
        (true, false) => std::cmp::Ordering::Less,
        (false, true) => std::cmp::Ordering::Greater,
        _ => left.name.to_lowercase().cmp(&right.name.to_lowercase()),
    });

    DirListPayload {
        folder_transfer: None,
        current_path,
        parent_path,
        entries,
        shortcuts,
        error: None,
    }
}

pub fn resolve_safe_path(requested_path: &str, home: &Path) -> Result<PathBuf> {
    let requested = PathBuf::from(requested_path);
    if requested
        .components()
        .any(|component| matches!(component, Component::ParentDir))
    {
        return Err(LuminaError::Transport("path traversal denied".into()));
    }

    let canonical = if requested.is_absolute() {
        requested.canonicalize().map_err(LuminaError::Io)?
    } else {
        home.join(&requested)
            .canonicalize()
            .map_err(LuminaError::Io)?
    };

    if !canonical.starts_with(home) {
        return Err(LuminaError::Transport("path outside home directory".into()));
    }
    validate_remote_file_path(&canonical, home)?;
    Ok(canonical)
}

/// Remote transfer is for user documents, not credentials or system/app configuration.
pub fn validate_remote_file_path(path: &Path, home: &Path) -> Result<()> {
    let relative = path
        .strip_prefix(home)
        .map_err(|_| LuminaError::Transport("path outside home directory".into()))?;
    if relative.components().any(|component| match component {
        Component::Normal(name) => {
            let name = name.to_string_lossy();
            name.starts_with('.')
                || matches!(
                    name.to_ascii_lowercase().as_str(),
                    "library" | "appdata" | "applications" | "startup"
                )
        }
        _ => false,
    }) {
        return Err(LuminaError::Transport(
            "Private files and application configuration cannot be transferred".into(),
        ));
    }
    // A custom sharing directory can be located outside the usual hidden ~/.lumina root.
    if let Some(sharing) = std::env::var_os("LUMINA_SHARING_DIR")
        .and_then(|path| PathBuf::from(path).canonicalize().ok())
    {
        if path.starts_with(sharing) {
            return Err(LuminaError::Transport(
                "Lumina's private sharing files cannot be transferred".into(),
            ));
        }
    }
    Ok(())
}

/// Resolve a download target and open it in one step.
///
/// The returned size is taken from the open handle's metadata — the same
/// descriptor the caller reads chunks from — so the advertised total and the
/// byte stream cannot diverge due to a TOCTOU gap between a path stat and the
/// later open. A file that changes size after this point is handled by the
/// sender's read-driven eof (see [`crate::file_transfer::FileChunker`]); the
/// advertised total is only used for progress reporting.
pub fn open_download_file(requested_path: &str) -> Result<(fs::File, String, u64)> {
    let home = home_directory().ok_or_else(|| LuminaError::Transport("home unavailable".into()))?;
    let path = resolve_safe_path(requested_path, &home)?;
    let file = open_regular_download(&path)?;
    let metadata = file.metadata().map_err(LuminaError::Io)?;
    let file_name = path
        .file_name()
        .and_then(|name| name.to_str())
        .unwrap_or("download.bin")
        .to_string();
    Ok((file, file_name, metadata.len()))
}

/// Open the already policy-checked canonical target without following a
/// replacement symlink. NONBLOCK makes a racing FIFO harmless; the descriptor
/// must still be a regular file before it can enter the transfer worker.
fn open_regular_download(path: &Path) -> Result<fs::File> {
    #[cfg(unix)]
    let file = {
        use rustix::fs::{openat, Mode, OFlags};
        let parent = path
            .parent()
            .ok_or_else(|| LuminaError::Transport("download target has no parent".into()))?;
        let parent = crate::folder_transfer::open_anchor(parent)?;
        let name = path
            .file_name()
            .ok_or_else(|| LuminaError::Transport("download target has no filename".into()))?;
        fs::File::from(
            openat(
                &parent,
                name,
                OFlags::RDONLY | OFlags::NOFOLLOW | OFlags::NONBLOCK | OFlags::CLOEXEC,
                Mode::empty(),
            )
            .map_err(std::io::Error::from)?,
        )
    };
    #[cfg(not(unix))]
    let file = fs::File::open(path)?;
    if !file.metadata()?.is_file() {
        return Err(LuminaError::Transport(
            "only regular files can be downloaded".into(),
        ));
    }
    Ok(file)
}

/// Apply the remote document policy to the exact basename the receiver will
/// create. The private folder receiver uses its separate capability namespace.
pub fn validate_upload_destination(directory: &Path, file_name: &str) -> Result<()> {
    let home = home_directory().ok_or_else(|| LuminaError::Transport("home unavailable".into()))?;
    let destination = directory.join(crate::file_transfer::sanitize_file_name(file_name));
    validate_remote_file_path(&destination, &home)
}

pub fn resolve_upload_directory(requested_path: Option<&str>) -> Result<PathBuf> {
    let home = home_directory().ok_or_else(|| LuminaError::Transport("home unavailable".into()))?;
    let dest = match requested_path {
        Some(path) if !path.trim().is_empty() => resolve_safe_path(path, &home)?,
        _ => home.join("Downloads"),
    };
    let dest = resolve_safe_path(
        dest.to_str()
            .ok_or_else(|| LuminaError::Transport("Invalid upload directory".into()))?,
        &home,
    )?;
    if !dest.is_dir() {
        return Err(LuminaError::Transport(
            "upload destination is not a directory".into(),
        ));
    }
    Ok(dest)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Read as _;
    use std::sync::atomic::{AtomicU32, Ordering};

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
            assert!(!dir
                .join(crate::file_transfer::sanitize_file_name(name))
                .exists());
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
        assert!(std::process::Command::new("mkfifo")
            .arg(&fifo)
            .status()
            .unwrap()
            .success());
        // There is deliberately no writer: a blocking open would hang this test.
        assert!(open_download_file(fifo.to_str().unwrap()).is_err());
        let canonical_leaf = dir.join("formerly-regular.txt");
        fs::write(&canonical_leaf, "old").unwrap();
        let checked =
            resolve_safe_path(canonical_leaf.to_str().unwrap(), &home_directory().unwrap())
                .unwrap();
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
}
