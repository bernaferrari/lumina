//! Local filesystem access for the RDPDR-backed Lumina share root.
//!
//! The share is a dedicated `~/LuminaShare` directory (created on demand),
//! NOT the whole home directory: an RDP peer gets read/write access to
//! exactly this folder, so `~/.ssh`, `~/.aws`, and friends stay out of
//! reach. Override for tests/automation with `LUMINA_RDP_SHARE_ROOT`.

use std::fs::{self, File};
use std::io::{self, Cursor, Read};
use std::path::{Component, Path, PathBuf};
use std::sync::{Arc, Mutex, MutexGuard};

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

const MAX_SHARE_COPY: u64 = 100 * 1024 * 1024;

/// The local share and publication lease captured with one connected session.
#[derive(Clone)]
pub struct RdpLocalShare {
    root: PathBuf,
    active: Arc<Mutex<bool>>,
}

impl RdpLocalShare {
    pub(crate) fn new(root: PathBuf) -> Self {
        let root = root.canonicalize().unwrap_or(root);
        Self {
            root,
            active: Arc::new(Mutex::new(true)),
        }
    }

    pub fn retire(&self) {
        *self
            .active
            .lock()
            .unwrap_or_else(|error| error.into_inner()) = false;
    }

    fn check_active(&self) -> io::Result<MutexGuard<'_, bool>> {
        let active = self
            .active
            .lock()
            .map_err(|_| io::Error::other("RDP share lease is unavailable"))?;
        if !*active {
            return Err(io::Error::other("RDP share session ended"));
        }
        Ok(active)
    }

    pub fn list_directory(&self, requested_path: &str) -> Result<ShareListing> {
        let listing = list_directory_at(requested_path, &self.root)?;
        drop(self.check_active()?);
        Ok(listing)
    }

    pub fn read_file_bytes(&self, requested_path: &str, max_bytes: u64) -> Result<Vec<u8>> {
        let max_bytes = max_bytes.min(MAX_SHARE_COPY);
        let file = open_copy_source(&resolve_share_path(requested_path, &self.root)?, max_bytes)?;
        let mut source = ShareCopySource {
            share: self,
            remaining: max_bytes,
            input: file,
        };
        let mut bytes = Vec::new();
        source.read_to_end(&mut bytes)?;
        Ok(bytes)
    }

    pub fn write_file_bytes(&self, requested_path: &str, data: &[u8]) -> Result<u64> {
        self.copy_to(
            &resolve_share_path(requested_path, &self.root)?,
            Cursor::new(data),
        )
    }

    pub fn upload_local_file(&self, local_path: &Path, remote_path: &str) -> Result<u64> {
        self.copy_to(
            &resolve_share_path(remote_path, &self.root)?,
            open_copy_source(local_path, MAX_SHARE_COPY)?,
        )
    }

    pub fn download_to_local(&self, remote_path: &str, local_path: &Path) -> Result<u64> {
        let remote = resolve_share_path(remote_path, &self.root)?;
        self.copy_to(local_path, open_copy_source(&remote, MAX_SHARE_COPY)?)
    }

    pub fn read_download<T>(
        &self,
        remote_path: &str,
        receive: impl FnOnce(&mut dyn Read, u64) -> Result<T>,
    ) -> Result<T> {
        drop(self.check_active()?);
        let path = resolve_share_path(remote_path, &self.root)?;
        let input = open_copy_source(&path, MAX_SHARE_COPY)?;
        let size = input.metadata()?.len();
        receive(
            &mut ShareCopySource {
                share: self,
                remaining: MAX_SHARE_COPY,
                input,
            },
            size,
        )
    }

    pub fn publish_if_active<T>(&self, publish: impl FnOnce() -> T) -> Result<T> {
        let _active = self.check_active()?;
        Ok(publish())
    }

    fn copy_to(&self, destination: &Path, input: impl Read) -> Result<u64> {
        let mut source = ShareCopySource {
            share: self,
            remaining: MAX_SHARE_COPY,
            input,
        };
        lumina_core::received_download::save_received_file_with_commit(
            &mut source,
            destination,
            |staged, destination| {
                let _active = self.check_active()?;
                fs::hard_link(staged, destination)
            },
        )
    }
}

struct ShareCopySource<'a, R> {
    share: &'a RdpLocalShare,
    remaining: u64,
    input: R,
}

impl<R: Read> Read for ShareCopySource<'_, R> {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        drop(self.share.check_active()?);
        if self.remaining == 0 && !buffer.is_empty() {
            return match self.input.read(&mut buffer[..1])? {
                0 => Ok(0),
                _ => Err(io::Error::other("RDP share file exceeds size limit")),
            };
        }
        let count = buffer
            .len()
            .min(self.remaining.try_into().unwrap_or(usize::MAX));
        let read = self.input.read(&mut buffer[..count])?;
        self.remaining -= read as u64;
        Ok(read)
    }
}

fn open_copy_source(path: &Path, max_bytes: u64) -> Result<File> {
    if !fs::metadata(path)?.is_file() {
        return Err(LuminaError::Other("RDP share needs a regular file".into()));
    }
    let file = File::open(path)?;
    let metadata = file.metadata()?;
    if !metadata.is_file() || metadata.len() > max_bytes {
        return Err(LuminaError::Other(
            "RDP share needs a regular file within the size limit".into(),
        ));
    }
    Ok(file)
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

fn list_directory_at(requested_path: &str, root: &Path) -> Result<ShareListing> {
    let target = resolve_share_path(requested_path, root)?;
    let current_path = share_relative_path(&target, root).unwrap_or_default();
    let parent_path = target
        .parent()
        .and_then(|parent| share_relative_path(parent, root));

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
                path: share_relative_path(&path, root)?,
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

fn resolve_share_path(requested_path: &str, root: &Path) -> Result<PathBuf> {
    let root = root.canonicalize().unwrap_or_else(|_| root.to_path_buf());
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

    if !canonical.starts_with(&root) {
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

    #[test]
    fn copy_rejects_source_growth_and_leaves_no_published_file() {
        let scratch = Scratch::new();
        let share = RdpLocalShare::new(share_root());
        fs::write(&scratch.source, b"123").unwrap();
        let file = open_copy_source(&scratch.source, 3).unwrap();
        let mut source = ShareCopySource {
            share: &share,
            remaining: 3,
            input: file,
        };
        use std::io::Write as _;
        fs::OpenOptions::new()
            .append(true)
            .open(&scratch.source)
            .unwrap()
            .write_all(b"4")
            .unwrap();
        assert!(
            lumina_core::received_download::save_received_file(&mut source, &scratch.destination)
                .is_err()
        );
        assert!(!scratch.destination.exists());
    }

    #[test]
    fn retired_share_cannot_publish_after_reading_the_last_byte() {
        struct RetireAtEof<'a>(&'a RdpLocalShare);
        impl Read for RetireAtEof<'_> {
            fn read(&mut self, _buffer: &mut [u8]) -> io::Result<usize> {
                self.0.retire();
                Ok(0)
            }
        }
        let scratch = Scratch::new();
        let share = RdpLocalShare::new(share_root());
        assert!(
            share
                .copy_to(&scratch.destination, RetireAtEof(&share))
                .is_err()
        );
        assert!(!scratch.destination.exists());
    }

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
            RdpLocalShare::new(share_root())
                .download_to_local(self.source.to_str().unwrap(), &self.destination)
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
        let share = RdpLocalShare::new(share_root());
        assert_eq!(
            share
                .upload_local_file(&scratch.source, destination)
                .unwrap(),
            14
        );
        fs::write(&scratch.source, b"would overwrite").unwrap();
        assert!(
            share
                .upload_local_file(&scratch.source, destination)
                .is_err()
        );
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

    #[test]
    fn resolve_share_path_blocks_traversal_external_paths_and_escaping_symlinks() {
        let scratch = Scratch::new();
        let root = scratch.directory.canonicalize().unwrap();
        let share = RdpLocalShare::new(root.clone());

        assert!(resolve_share_path("../outside", &root).is_err());
        assert!(resolve_share_path("sub/../../outside", &root).is_err());
        assert!(resolve_share_path("/etc/passwd", &root).is_err());

        // Valid relative paths (existing root and not-yet-existing child) succeed.
        assert_eq!(resolve_share_path("", &root).unwrap(), root);
        assert_eq!(
            resolve_share_path("nested/new.txt", &root).unwrap(),
            root.join("nested/new.txt")
        );

        #[cfg(unix)]
        {
            let outside_link = root.join("escape");
            std::os::unix::fs::symlink(std::env::temp_dir(), &outside_link).unwrap();
            assert!(resolve_share_path("escape", &root).is_err());
            assert!(resolve_share_path("escape/child.txt", &root).is_err());

            let dangling = root.join("dangling");
            std::os::unix::fs::symlink(root.join("does-not-exist"), &dangling).unwrap();
            assert!(resolve_share_path("dangling", &root).is_err());
        }

        // Retired share blocks listing, reading, writing, and publishing.
        share.retire();
        assert!(share.list_directory("").is_err());
        assert!(share.write_file_bytes("a.txt", b"hi").is_err());
        assert!(share.publish_if_active(|| 42).is_err());
    }

    #[cfg(unix)]
    #[test]
    fn share_created_through_symlinked_root_uses_the_canonical_root() {
        let scratch = Scratch::new();
        let actual = scratch.directory.join("actual-root");
        let link = scratch.directory.join("linked-root");
        fs::create_dir(&actual).unwrap();
        std::os::unix::fs::symlink(&actual, &link).unwrap();

        let share = RdpLocalShare::new(link);
        share.write_file_bytes("hello.txt", b"hello").unwrap();
        assert_eq!(fs::read(actual.join("hello.txt")).unwrap(), b"hello");
        assert_eq!(share.read_file_bytes("hello.txt", 16).unwrap(), b"hello");
        assert!(
            share
                .list_directory("")
                .unwrap()
                .entries
                .iter()
                .any(|entry| entry.name == "hello.txt")
        );
    }

    #[test]
    fn list_directory_hides_dotfiles_sorts_dirs_first_and_enforces_read_limits() {
        let scratch = Scratch::new();
        let root = scratch.directory.canonicalize().unwrap();
        fs::create_dir(root.join("z_dir")).unwrap();
        fs::create_dir(root.join("A_dir")).unwrap();
        fs::write(root.join(".hidden"), b"secret").unwrap();
        fs::write(root.join("b.txt"), b"12345").unwrap();
        fs::write(root.join("a.txt"), b"12").unwrap();

        let share = RdpLocalShare::new(root.clone());
        let listing = share.list_directory("").unwrap();
        assert_eq!(listing.current_path, "");
        assert_eq!(listing.parent_path, None);
        let names: Vec<&str> = listing.entries.iter().map(|e| e.name.as_str()).collect();
        assert_eq!(names, vec!["A_dir", "z_dir", "a.txt", "b.txt"]);

        let sub = share.list_directory("A_dir").unwrap();
        assert_eq!(sub.current_path, "A_dir");
        assert_eq!(sub.parent_path.as_deref(), Some(""));

        assert_eq!(share.read_file_bytes("b.txt", 5).unwrap(), b"12345");
        assert!(share.read_file_bytes("b.txt", 4).is_err());
        assert!(share.read_file_bytes("A_dir", 1024).is_err());
        assert_eq!(share.publish_if_active(|| "ok").unwrap(), "ok");
    }
}
