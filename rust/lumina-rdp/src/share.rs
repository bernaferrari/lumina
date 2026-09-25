//! Local filesystem access for the RDPDR-backed Lumina share root.
//!
//! The share is a dedicated `~/LuminaShare` directory (created on demand),
//! NOT the whole home directory: an RDP peer gets read/write access to
//! exactly this folder, so `~/.ssh`, `~/.aws`, and friends stay out of
//! reach. Override for tests/automation with `LUMINA_RDP_SHARE_ROOT`.

use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
use std::path::{Component, Path, PathBuf};

use lumina_core::error::{LuminaError, Result};

#[derive(Debug, Clone)]
pub struct ShareEntry {
    pub name: String,
    pub path: String,
    pub is_dir: bool,
    pub size_bytes: u64,
}

#[derive(Debug, Clone)]
pub struct ShareListing {
    pub current_path: String,
    pub parent_path: Option<String>,
    pub entries: Vec<ShareEntry>,
}

/// Same root as [`crate::channels::build_rdpdr`] / [`crate::rdpdr_backend::LuminaRdpdrBackend`].
pub fn share_root() -> PathBuf {
    if let Some(root) = std::env::var_os("LUMINA_RDP_SHARE_ROOT") {
        let root = PathBuf::from(root);
        let _ = fs::create_dir_all(&root);
        return root;
    }
    let home = std::env::var_os("HOME")
        .map(PathBuf::from)
        .or_else(|| std::env::var_os("USERPROFILE").map(PathBuf::from))
        .unwrap_or_else(std::env::temp_dir);
    let share = home.join("LuminaShare");
    // Best-effort: a read-only home just means the peer sees an empty share.
    let _ = fs::create_dir_all(&share);
    share
}

pub fn list_directory(requested_path: &str) -> Result<ShareListing> {
    let root = share_root();
    let target = resolve_share_path(requested_path, &root)?;
    let current_path = target.display().to_string();
    let parent_path = parent_within_root(&target, &root);

    let mut entries = fs::read_dir(&target)
        .map_err(|error| LuminaError::Transport(error.to_string()))?
        .filter_map(|entry| entry.ok())
        .filter_map(|entry| {
            let name = entry.file_name().to_string_lossy().into_owned();
            if name.starts_with('.') {
                return None;
            }
            let path = entry.path();
            let metadata = entry.metadata().ok()?;
            let is_dir = metadata.is_dir();
            let size_bytes = if is_dir { 0 } else { metadata.len() };
            Some(ShareEntry {
                name,
                path: path.display().to_string(),
                is_dir,
                size_bytes,
            })
        })
        .collect::<Vec<_>>();

    entries.sort_by(|left, right| match (left.is_dir, right.is_dir) {
        (true, false) => std::cmp::Ordering::Less,
        (false, true) => std::cmp::Ordering::Greater,
        _ => left.name.to_lowercase().cmp(&right.name.to_lowercase()),
    });

    Ok(ShareListing {
        current_path,
        parent_path,
        entries,
    })
}

pub fn read_file_bytes(requested_path: &str, max_bytes: u64) -> Result<Vec<u8>> {
    let root = share_root();
    let target = resolve_share_path(requested_path, &root)?;
    let metadata =
        fs::metadata(&target).map_err(|error| LuminaError::Transport(error.to_string()))?;
    if metadata.is_dir() {
        return Err(LuminaError::Transport("cannot read a directory".into()));
    }
    if metadata.len() > max_bytes.max(1) {
        return Err(LuminaError::Other("file exceeds size limit".into()));
    }

    let mut file =
        File::open(&target).map_err(|error| LuminaError::Transport(error.to_string()))?;
    let mut out = Vec::with_capacity(metadata.len() as usize);
    file.read_to_end(&mut out)
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    Ok(out)
}

pub fn write_file_bytes(requested_path: &str, data: &[u8]) -> Result<u64> {
    let root = share_root();
    let target = resolve_share_path(requested_path, &root)?;
    if target.is_dir() {
        return Err(LuminaError::Transport(
            "cannot write into a directory path".into(),
        ));
    }
    if let Some(parent) = target.parent() {
        fs::create_dir_all(parent).map_err(|error| LuminaError::Transport(error.to_string()))?;
    }

    let mut file = OpenOptions::new()
        .create(true)
        .truncate(true)
        .write(true)
        .open(&target)
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    file.write_all(data)
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    Ok(data.len() as u64)
}

pub fn upload_local_file(local_path: &Path, remote_path: &str) -> Result<u64> {
    let bytes = fs::read(local_path).map_err(|error| LuminaError::Transport(error.to_string()))?;
    write_file_bytes(remote_path, &bytes)
}

pub fn download_to_local(remote_path: &str, local_path: &Path) -> Result<u64> {
    let bytes = read_file_bytes(remote_path, 100 * 1024 * 1024)?;
    if let Some(parent) = local_path.parent() {
        fs::create_dir_all(parent).map_err(|error| LuminaError::Transport(error.to_string()))?;
    }
    fs::write(local_path, &bytes).map_err(|error| LuminaError::Transport(error.to_string()))?;
    Ok(bytes.len() as u64)
}

fn resolve_share_path(requested_path: &str, root: &Path) -> Result<PathBuf> {
    let trimmed = requested_path.trim();
    let requested = if trimmed.is_empty() {
        root.to_path_buf()
    } else {
        PathBuf::from(trimmed)
    };

    if requested
        .components()
        .any(|component| matches!(component, Component::ParentDir))
    {
        return Err(LuminaError::Transport("path traversal denied".into()));
    }

    let local = if requested.is_absolute() {
        requested
    } else {
        root.join(requested)
    };

    let canonical = if local.exists() {
        local
            .canonicalize()
            .map_err(|error| LuminaError::Transport(error.to_string()))?
    } else if local.is_absolute() {
        local
    } else {
        let parent = local
            .parent()
            .map(Path::to_path_buf)
            .unwrap_or_else(|| root.to_path_buf());
        let file_name = local
            .file_name()
            .ok_or_else(|| LuminaError::Transport("invalid path".into()))?;
        parent.join(file_name)
    };

    if !canonical.starts_with(root) {
        return Err(LuminaError::Transport("path outside share root".into()));
    }
    Ok(canonical)
}

fn parent_within_root(path: &Path, root: &Path) -> Option<String> {
    let parent = path.parent()?;
    if parent == root || parent.starts_with(root) {
        Some(parent.display().to_string())
    } else {
        None
    }
}
