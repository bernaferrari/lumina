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
pub struct DirListPayload {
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
    Ok(canonical)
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
    let file = fs::File::open(&path).map_err(LuminaError::Io)?;
    let metadata = file.metadata().map_err(LuminaError::Io)?;
    if metadata.is_dir() {
        return Err(LuminaError::Transport("cannot download a folder".into()));
    }
    let file_name = path
        .file_name()
        .and_then(|name| name.to_str())
        .unwrap_or("download.bin")
        .to_string();
    Ok((file, file_name, metadata.len()))
}

pub fn resolve_upload_directory(requested_path: Option<&str>) -> Result<PathBuf> {
    let home = home_directory().ok_or_else(|| LuminaError::Transport("home unavailable".into()))?;
    let dest = match requested_path {
        Some(path) if !path.trim().is_empty() => resolve_safe_path(path, &home)?,
        _ => home.join("Downloads"),
    };
    if !dest.is_dir() {
        return Err(LuminaError::Transport(
            "upload destination is not a directory".into(),
        ));
    }
    Ok(dest)
}
