//! Local filesystem access for the RDPDR-backed Lumina share root.
//!
//! The share is a dedicated `~/LuminaShare` directory (created on demand),
//! NOT the whole home directory: an RDP peer gets read/write access to
//! exactly this folder, so `~/.ssh`, `~/.aws`, and friends stay out of
//! reach. Override for tests/automation with `LUMINA_RDP_SHARE_ROOT`.

use std::fs::{self, File};
use std::io::{Cursor, Read};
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
        return root.canonicalize().unwrap_or(root);
    }
    let home = std::env::var_os("HOME")
        .map(PathBuf::from)
        .or_else(|| std::env::var_os("USERPROFILE").map(PathBuf::from))
        .unwrap_or_else(std::env::temp_dir);
    let share = home.join("LuminaShare");
    // Best-effort: a read-only home just means the peer sees an empty share.
    let _ = fs::create_dir_all(&share);
    share.canonicalize().unwrap_or(share)
}

pub fn list_directory(requested_path: &str) -> Result<ShareListing> {
    let root = share_root();
    let target = resolve_share_path(requested_path, &root)?;
    let current_path = share_relative_path(&target, &root).unwrap_or_default();
    let parent_path = target
        .parent()
        .and_then(|parent| share_relative_path(parent, &root));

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
                path: share_relative_path(&path, &root)?,
                is_dir,
                size_bytes,
            })
        })
        // One extra row lets the viewer mark the result as partial.
        .take(4097)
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
    publish_share_file(requested_path, &mut Cursor::new(data))
}

pub fn upload_local_file(local_path: &Path, remote_path: &str) -> Result<u64> {
    publish_share_file(remote_path, &mut File::open(local_path)?)
}

fn publish_share_file(requested_path: &str, source: &mut impl Read) -> Result<u64> {
    let target = resolve_share_path(requested_path, &share_root())?;
    lumina_core::received_download::save_received_file(source, &target)
}

pub fn download_to_local(remote_path: &str, local_path: &Path) -> Result<u64> {
    let bytes = read_file_bytes(remote_path, 100 * 1024 * 1024)?;
    lumina_core::received_download::save_received_file(&mut Cursor::new(bytes), local_path)
}

fn resolve_share_path(requested_path: &str, root: &Path) -> Result<PathBuf> {
    let requested = if requested_path.is_empty() {
        root.to_path_buf()
    } else {
        PathBuf::from(requested_path)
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

    let mut ancestor = local.as_path();
    let mut missing = Vec::new();
    let mut canonical = loop {
        match ancestor.canonicalize() {
            Ok(path) => break path,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
                // A missing tail can be created, while links and other entries
                // that fail to resolve are errors at the filesystem boundary.
                if ancestor.symlink_metadata().is_ok() {
                    return Err(LuminaError::Transport(error.to_string()));
                }
                missing.push(
                    ancestor
                        .file_name()
                        .ok_or_else(|| LuminaError::Transport("invalid path".into()))?,
                );
                ancestor = ancestor
                    .parent()
                    .filter(|path| !path.as_os_str().is_empty())
                    .ok_or_else(|| LuminaError::Transport("share parent is unavailable".into()))?;
            }
            Err(error) => return Err(LuminaError::Transport(error.to_string())),
        }
    };
    for component in missing.into_iter().rev() {
        canonical.push(component);
    }

    if !canonical.starts_with(root) {
        return Err(LuminaError::Transport("path outside share root".into()));
    }
    Ok(canonical)
}

fn share_relative_path(path: &Path, root: &Path) -> Option<String> {
    path.strip_prefix(root).ok().map(|relative| {
        relative
            .components()
            .map(|part| part.as_os_str().to_string_lossy())
            .collect::<Vec<_>>()
            .join("/")
    })
}

#[cfg(test)]
mod download_tests {
    use std::sync::atomic::{AtomicU64, Ordering};

    use super::*;

    static NEXT_DIRECTORY: AtomicU64 = AtomicU64::new(0);

    struct Scratch {
        directory: PathBuf,
        source: PathBuf,
        destination: PathBuf,
    }

    impl Scratch {
        fn new() -> Self {
            // Own just one exclusive child of the actual share root. Do not
            // change process-wide environment or another test's share root.
            let sequence = NEXT_DIRECTORY.fetch_add(1, Ordering::Relaxed);
            let directory = share_root().join(format!(
                "lumina-share-download-test-{}-{sequence}",
                std::process::id()
            ));
            fs::create_dir(&directory).expect("exclusive owned share fixture");
            Self {
                source: directory.join("source.bin"),
                destination: directory.join("received.bin"),
                directory,
            }
        }

        fn download(&self) -> Result<u64> {
            download_to_local(self.source.to_str().unwrap(), &self.destination)
        }
    }

    impl Drop for Scratch {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.directory);
        }
    }

    #[test]
    fn actual_share_download_publishes_exact_and_empty_bytes() {
        let scratch = Scratch::new();
        fs::write(&scratch.source, b"complete share file").unwrap();
        assert_eq!(scratch.download().unwrap(), 19);
        assert_eq!(
            fs::read(&scratch.destination).unwrap(),
            b"complete share file"
        );
        fs::remove_file(&scratch.destination).unwrap();
        fs::write(&scratch.source, b"").unwrap();
        assert_eq!(scratch.download().unwrap(), 0);
        assert_eq!(fs::read(&scratch.destination).unwrap(), b"");
        assert_eq!(fs::read_dir(&scratch.directory).unwrap().count(), 2);
    }

    #[test]
    fn actual_share_download_preserves_an_existing_received_file() {
        let scratch = Scratch::new();
        fs::write(&scratch.source, b"new download").unwrap();
        fs::write(&scratch.destination, b"previous complete file").unwrap();
        let result = scratch.download();
        assert!(
            result.is_err(),
            "actual share download must refuse a repeated filename"
        );
        assert_eq!(
            fs::read(&scratch.destination).unwrap(),
            b"previous complete file"
        );
        assert_eq!(fs::read_dir(&scratch.directory).unwrap().count(), 2);
    }

    #[cfg(unix)]
    #[test]
    fn actual_share_download_preserves_an_existing_symlink_target() {
        let scratch = Scratch::new();
        let unrelated = scratch.directory.join("unrelated.bin");
        fs::write(&scratch.source, b"new download").unwrap();
        fs::write(&unrelated, b"unrelated file").unwrap();
        std::os::unix::fs::symlink(&unrelated, &scratch.destination).unwrap();
        let result = scratch.download();
        assert!(
            result.is_err(),
            "actual share download must not follow its destination symlink"
        );
        assert!(
            fs::symlink_metadata(&scratch.destination)
                .unwrap()
                .file_type()
                .is_symlink()
        );
        assert_eq!(fs::read(&unrelated).unwrap(), b"unrelated file");
    }

    #[test]
    fn share_upload_preserves_the_existing_destination() {
        let scratch = Scratch::new();
        let destination = scratch.destination.to_str().unwrap();
        fs::write(&scratch.source, b"the new upload").unwrap();
        assert_eq!(upload_local_file(&scratch.source, destination).unwrap(), 14);
        fs::write(&scratch.source, b"would overwrite").unwrap();
        assert!(upload_local_file(&scratch.source, destination).is_err());
        assert_eq!(fs::read(&scratch.destination).unwrap(), b"the new upload");
        assert_eq!(fs::read_dir(&scratch.directory).unwrap().count(), 2);
    }

    #[test]
    fn missing_share_source_does_not_create_a_local_partial() {
        let scratch = Scratch::new();
        assert!(scratch.download().is_err());
        assert!(!scratch.destination.exists());
        assert_eq!(fs::read_dir(&scratch.directory).unwrap().count(), 0);
    }
}
