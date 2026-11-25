use std::fs;
use std::path::{Path, PathBuf};

use super::policy::{RemoteAccess, RemoteFilePolicy};
use super::types::{
    DirEntry, DirListPayload, DirShortcut, LISTING_NOT_A_FOLDER, LISTING_NOT_AVAILABLE,
    MAX_DIR_ENTRIES, MAX_DIR_LIST_BYTES, MAX_DIR_SCAN,
};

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
                request_id: None,
                folder_transfer: None,
                current_path: String::new(),
                parent_path: None,
                entries: Vec::new(),
                shortcuts,
                error: Some("Home directory unavailable".into()),
                truncated: false,
            };
        }
    };
    list_directory_in(requested_path, &home, shortcuts, ListingCaps::DEFAULT)
}

#[derive(Clone, Copy)]
pub(super) struct ListingCaps {
    pub(super) entries: usize,
    pub(super) scan: usize,
    pub(super) bytes: usize,
}

impl ListingCaps {
    pub(super) const DEFAULT: Self = Self {
        entries: MAX_DIR_ENTRIES,
        scan: MAX_DIR_SCAN,
        bytes: MAX_DIR_LIST_BYTES,
    };
}

pub(super) fn list_directory_in(
    requested_path: &str,
    home: &Path,
    shortcuts: Vec<DirShortcut>,
    caps: ListingCaps,
) -> DirListPayload {
    let policy = RemoteFilePolicy::new(home);
    let target = if requested_path.trim().is_empty() {
        home.to_path_buf()
    } else {
        match policy.resolve(requested_path, RemoteAccess::Read) {
            Ok(path) => path,
            Err(error) => {
                tracing::debug!("listing refused: {error}");
                return DirListPayload {
                    request_id: None,
                    folder_transfer: None,
                    current_path: requested_path.to_string(),
                    parent_path: None,
                    entries: Vec::new(),
                    shortcuts,
                    error: Some(LISTING_NOT_AVAILABLE.into()),
                    truncated: false,
                };
            }
        }
    };

    let current_path = target.display().to_string();
    let parent_path = target.parent().and_then(|parent| {
        if parent.starts_with(home) {
            Some(parent.display().to_string())
        } else {
            None
        }
    });

    let read_dir = match fs::read_dir(&target) {
        Ok(read_dir) => read_dir,
        Err(error) => {
            tracing::debug!("listing failed: {error}");
            let message = if target.is_file() {
                LISTING_NOT_A_FOLDER
            } else {
                LISTING_NOT_AVAILABLE
            };
            return DirListPayload {
                request_id: None,
                folder_transfer: None,
                current_path,
                parent_path,
                entries: Vec::new(),
                shortcuts,
                error: Some(message.into()),
                truncated: false,
            };
        }
    };
    let mut entries = Vec::new();
    let mut entry_bytes = 0usize;
    let mut truncated = false;
    for (scanned, entry) in read_dir.enumerate() {
        if scanned >= caps.scan {
            truncated = true;
            break;
        }
        let Ok(entry) = entry else {
            continue;
        };
        let path = entry.path();
        let name = entry.file_name().to_string_lossy().to_string();
        // Hidden entries are never listed, and neither is anything the policy
        // would refuse to open (including visible symlinks that lead into a
        // protected or out-of-home location).
        if name.starts_with('.') {
            continue;
        }
        let Some(path_text) = path.to_str() else {
            continue;
        };
        if policy.resolve(path_text, RemoteAccess::Read).is_err() {
            continue;
        }
        let Ok(metadata) = entry.metadata() else {
            continue;
        };
        let is_dir = metadata.is_dir();
        let listed = DirEntry {
            name,
            path: path.display().to_string(),
            is_dir,
            size_bytes: if is_dir { 0 } else { metadata.len() },
        };
        let size = serde_json::to_vec(&listed).map_or(usize::MAX, |bytes| bytes.len() + 1);
        if entries.len() >= caps.entries || entry_bytes.saturating_add(size) > caps.bytes {
            truncated = true;
            break;
        }
        entry_bytes += size;
        entries.push(listed);
    }

    entries.sort_by(|left, right| match (left.is_dir, right.is_dir) {
        (true, false) => std::cmp::Ordering::Less,
        (false, true) => std::cmp::Ordering::Greater,
        _ => left.name.to_lowercase().cmp(&right.name.to_lowercase()),
    });

    DirListPayload {
        request_id: None,
        folder_transfer: None,
        current_path,
        parent_path,
        entries,
        shortcuts,
        error: None,
        truncated,
    }
}
