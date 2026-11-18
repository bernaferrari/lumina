//! Local receive capabilities retain the original, exclusively created descriptor.
//! A remote name, a full byte count, or a file found by scanning cannot mint one.
#[cfg(unix)]
use super::catalog::{
    anchor::AnchoredDirectory,
    witness::{FileFingerprint, FileWitness},
};
use parking_lot::Mutex;
use std::fs::{self, File, Metadata};
use std::io;
use std::path::PathBuf;
use std::sync::{
    Arc,
    atomic::{AtomicBool, Ordering},
};

#[derive(Clone, Debug)]
pub(super) struct AuthenticDestination {
    path: PathBuf,
    #[cfg(unix)]
    private: Option<(Arc<super::PrivateReceiveDirectory>, String)>,
    #[cfg(unix)]
    anchored: Option<(Arc<AnchoredDirectory>, String)>,
    /// An ordinary destination directory held open since creation. Identity
    /// checks and cleanup are relative to this descriptor, never the pathname.
    #[cfg(unix)]
    held: Option<(Arc<File>, String)>,
    root: PathBuf,
    #[cfg(unix)]
    original_file: Metadata,
    #[cfg(unix)]
    original_root: Metadata,
    #[cfg(not(unix))]
    original_file: Arc<Mutex<Option<same_file::Handle>>>,
    #[cfg(not(unix))]
    original_root: Arc<Mutex<Option<same_file::Handle>>>,
}
impl AuthenticDestination {
    /// Pathname-based identity; Unix receivers use [`Self::capture_held`].
    #[cfg_attr(unix, allow(dead_code))]
    pub(super) fn capture(path: PathBuf, file: &File) -> io::Result<Self> {
        let root = path.parent().ok_or_else(invalid)?.to_path_buf();
        #[cfg(unix)]
        let original_file = file.metadata()?;
        #[cfg(unix)]
        let original_root = fs::symlink_metadata(&root)?;
        // Keep authentic handles alive on Windows so recycled file indices cannot authorize replacement cleanup.
        #[cfg(not(unix))]
        let original_file = Arc::new(Mutex::new(Some(same_file::Handle::from_file(
            file.try_clone()?,
        )?)));
        #[cfg(not(unix))]
        let original_root = Arc::new(Mutex::new(Some(same_file::Handle::from_path(&root)?)));
        let result = Self {
            path,
            #[cfg(unix)]
            private: None,
            #[cfg(unix)]
            anchored: None,
            #[cfg(unix)]
            held: None,
            root,
            original_file,
            original_root,
        };
        result.validate()?;
        Ok(result)
    }
    /// `file` was created as `leaf` relative to the held `directory` descriptor
    /// that was opened from `root` without following symlinks.
    #[cfg(unix)]
    pub(super) fn capture_held(
        directory: Arc<File>,
        root: PathBuf,
        leaf: String,
        file: &File,
    ) -> io::Result<Self> {
        let result = Self {
            path: root.join(&leaf),
            private: None,
            anchored: None,
            original_file: file.metadata()?,
            original_root: directory.metadata()?,
            held: Some((directory, leaf)),
            root,
        };
        result.validate()?;
        Ok(result)
    }
    #[cfg(unix)]
    pub(super) fn capture_private(
        directory: Arc<super::PrivateReceiveDirectory>,
        leaf: String,
        file: &File,
    ) -> io::Result<Self> {
        let result = Self {
            path: directory.path.join(&leaf),
            root: directory.path.clone(),
            original_file: file.metadata()?,
            original_root: directory.file.metadata()?,
            private: Some((directory, leaf)),
            anchored: None,
            held: None,
        };
        result.validate()?;
        Ok(result)
    }
    fn current_metadata(&self) -> io::Result<Metadata> {
        #[cfg(unix)]
        if let Some((directory, leaf)) = &self.private {
            return directory.metadata(leaf);
        }
        #[cfg(unix)]
        if let Some((directory, leaf)) = &self.anchored {
            return directory.open_regular(leaf)?.metadata();
        }
        #[cfg(unix)]
        if let Some((directory, leaf)) = &self.held {
            return open_held_leaf(directory, leaf)?.metadata();
        }
        fs::symlink_metadata(&self.path)
    }
    pub(super) fn validate(&self) -> io::Result<()> {
        #[cfg(unix)]
        if let Some((directory, _)) = &self.private {
            directory.validate()?;
            let path = self.current_metadata()?;
            return if path.is_file() && same_file(&path, &self.original_file) {
                Ok(())
            } else {
                Err(invalid())
            };
        }
        #[cfg(unix)]
        if let Some((directory, _)) = &self.anchored {
            directory.validate()?;
            let path = self.current_metadata()?;
            return if path.is_file() && same_file(&path, &self.original_file) {
                Ok(())
            } else {
                Err(invalid())
            };
        }
        #[cfg(unix)]
        if let Some((directory, _)) = &self.held {
            let held = directory.metadata()?;
            let path = self.current_metadata()?;
            return if held.is_dir()
                && same_file(&held, &self.original_root)
                && path.is_file()
                && same_file(&path, &self.original_file)
            {
                Ok(())
            } else {
                Err(invalid())
            };
        }
        let root = fs::symlink_metadata(&self.root)?;
        let path = fs::symlink_metadata(&self.path)?;
        #[cfg(unix)]
        let identity_matches =
            same_file(&root, &self.original_root) && same_file(&path, &self.original_file);
        #[cfg(not(unix))]
        let identity_matches = {
            let current_root = same_file::Handle::from_path(&self.root)?;
            let current_file = same_file::Handle::from_path(&self.path)?;
            // Path handles are opened before these identity-only locks are taken.
            let root_matches = self
                .original_root
                .lock()
                .as_ref()
                .is_some_and(|original| original == &current_root);
            let file_matches = self
                .original_file
                .lock()
                .as_ref()
                .is_some_and(|original| original == &current_file);
            root_matches && file_matches
        };
        if !root.is_dir()
            || root.file_type().is_symlink()
            || !path.is_file()
            || path.file_type().is_symlink()
            || !identity_matches
        {
            return Err(invalid());
        }
        Ok(())
    }
    #[cfg(not(unix))]
    fn retire_identities(&self) {
        let file = self.original_file.lock().take();
        let root = self.original_root.lock().take();
        drop((file, root));
    }
    /// Replaced files are foreign. Failed cleanup must never unlink them.
    pub(super) fn remove_owned(&self) -> io::Result<()> {
        #[cfg(unix)]
        if let Some((directory, leaf)) = &self.private {
            return match directory.remove(leaf, &self.original_file) {
                Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(()),
                result => result,
            };
        }
        match self.validate() {
            Ok(()) => {
                #[cfg(unix)]
                if let Some((directory, leaf)) = &self.private {
                    return directory.remove(leaf, &self.original_file);
                }
                #[cfg(unix)]
                if let Some((directory, leaf)) = &self.held {
                    return rustix::fs::unlinkat(
                        directory.as_ref(),
                        leaf.as_str(),
                        rustix::fs::AtFlags::empty(),
                    )
                    .map_err(io::Error::from);
                }
                fs::remove_file(&self.path)
            }
            Err(error)
                if error.kind() == io::ErrorKind::NotFound
                    || error.kind() == io::ErrorKind::InvalidData =>
            {
                Ok(())
            }
            Err(error) => Err(error),
        }
    }
}

/// Open `leaf` inside the held directory without following a symlink or
/// blocking on a FIFO that replaced it.
#[cfg(unix)]
fn open_held_leaf(directory: &File, leaf: &str) -> io::Result<File> {
    use rustix::fs::{Mode, OFlags};
    Ok(File::from(rustix::fs::openat(
        directory,
        leaf,
        OFlags::RDONLY | OFlags::NOFOLLOW | OFlags::NONBLOCK | OFlags::CLOEXEC,
        Mode::empty(),
    )?))
}

#[cfg(unix)]
fn same_file(left: &Metadata, right: &Metadata) -> bool {
    use std::os::unix::fs::MetadataExt;
    left.dev() == right.dev() && left.ino() == right.ino()
}
fn invalid() -> io::Error {
    io::Error::new(
        io::ErrorKind::InvalidData,
        "Received file is no longer available",
    )
}

/// Revocation rejects further reads and retires the original descriptor.
/// An in-flight bounded read is validated again before its bytes can be returned.
/// One original FD per retained receipt, with independent read_at offsets.
#[derive(Debug)]
pub struct CommittedReceivedFile {
    destination: AuthenticDestination,
    committed_metadata: Metadata,
    #[cfg(unix)]
    accepted_sha256: [u8; 32],
    file: Mutex<Option<Arc<File>>>,
    active: AtomicBool,
}
impl CommittedReceivedFile {
    pub(super) fn from_committed(
        destination: AuthenticDestination,
        file: File,
        expected_size: u64,
        accepted_sha256: [u8; 32],
    ) -> io::Result<Arc<Self>> {
        #[cfg(not(unix))]
        let _ = accepted_sha256;
        let verified = (|| {
            destination.validate()?;
            let committed = file.metadata()?;
            let path = destination.current_metadata()?;
            #[cfg(unix)]
            let identity_matches =
                same_file(&committed, &destination.original_file) && same_file(&path, &committed);
            #[cfg(not(unix))]
            let identity_matches = {
                let descriptor = same_file::Handle::from_file(file.try_clone()?)?;
                let current_path = same_file::Handle::from_path(&destination.path)?;
                destination
                    .original_file
                    .lock()
                    .as_ref()
                    .is_some_and(|original| original == &descriptor && original == &current_path)
            };
            if !committed.is_file()
                || !identity_matches
                || committed.len() != expected_size
                || path.len() != expected_size
            {
                return Err(invalid());
            }
            Ok(committed)
        })();
        let committed_metadata = match verified {
            Ok(value) => value,
            Err(error) => {
                // The original descriptor remains alive while cleanup checks ownership.
                let _ = destination.remove_owned();
                return Err(error);
            }
        };
        Ok(Arc::new(Self {
            destination,
            committed_metadata,
            #[cfg(unix)]
            accepted_sha256,
            file: Mutex::new(Some(Arc::new(file))),
            active: AtomicBool::new(true),
        }))
    }
    /// Only the catalog module can serialize a genuine committed descriptor witness.
    #[cfg(unix)]
    pub(super) fn durable_witness(&self, incoming: &AnchoredDirectory) -> io::Result<FileWitness> {
        incoming.validate()?;
        self.validate()?;
        if self.is_private_staging() || self.destination.root != incoming.path {
            return Err(io::Error::new(
                io::ErrorKind::PermissionDenied,
                "Receipt is not an ordinary app download",
            ));
        }
        if !incoming.identity.matches(&self.destination.original_root) {
            return Err(invalid());
        }
        let leaf = self
            .destination
            .path
            .file_name()
            .and_then(|leaf| leaf.to_str())
            .ok_or_else(invalid)?
            .to_owned();
        super::catalog::anchor::safe_leaf(&leaf)?;
        self.verify_accepted_content()?;
        Ok(FileWitness {
            leaf,
            fingerprint: FileFingerprint::of(&self.committed_metadata)?,
            sha256: self.accepted_sha256,
        })
    }
    #[cfg(unix)]
    fn verify_accepted_content(&self) -> io::Result<()> {
        self.validate()?;
        let mut context = ring::digest::Context::new(&ring::digest::SHA256);
        let mut offset = 0;
        while offset < self.size() {
            let bytes = self.read_at(offset, 65_536)?;
            if bytes.is_empty() {
                return Err(invalid());
            }
            context.update(&bytes);
            offset += bytes.len() as u64;
        }
        self.validate()?;
        if context.finish().as_ref() != self.accepted_sha256.as_slice() {
            return Err(invalid());
        }
        Ok(())
    }
    /// Called only after the private catalog authenticates the persisted witness.
    #[cfg(unix)]
    pub(super) fn restore_authenticated(
        witness: &FileWitness,
        incoming: Arc<AnchoredDirectory>,
    ) -> io::Result<Arc<Self>> {
        incoming.validate()?;
        super::catalog::anchor::safe_leaf(&witness.leaf)?;
        let file = incoming.open_regular(&witness.leaf)?;
        let committed_metadata = file.metadata()?;
        witness.fingerprint.validate(&committed_metadata)?;
        let destination = AuthenticDestination {
            path: incoming.path.join(&witness.leaf),
            private: None,
            anchored: Some((incoming.clone(), witness.leaf.clone())),
            held: None,
            root: incoming.path.clone(),
            original_file: committed_metadata.clone(),
            original_root: incoming.file.metadata()?,
        };
        let restored = Arc::new(Self {
            destination,
            committed_metadata,
            accepted_sha256: witness.sha256,
            file: Mutex::new(Some(Arc::new(file))),
            active: AtomicBool::new(true),
        });
        restored.verify_accepted_content()?;
        Ok(restored)
    }
    pub fn size(&self) -> u64 {
        self.committed_metadata.len()
    }
    pub(super) fn path(&self) -> PathBuf {
        self.destination.path.clone()
    }
    pub fn is_active(&self) -> bool {
        self.active.load(Ordering::Acquire)
    }
    #[cfg(unix)]
    pub fn belongs_to_private_namespace(
        &self,
        namespace: &Arc<super::PrivateReceiveDirectory>,
    ) -> bool {
        self.destination
            .private
            .as_ref()
            .is_some_and(|(directory, _)| Arc::ptr_eq(directory, namespace))
    }
    pub fn is_private_staging(&self) -> bool {
        #[cfg(unix)]
        {
            self.destination.private.is_some()
        }
        #[cfg(not(unix))]
        {
            false
        }
    }
    /// Consume only a private cache child, with its authentic FD still alive.
    /// Ordinary completed/user files cannot enter this deletion operation.
    pub fn consume_private_staging(&self) -> io::Result<()> {
        #[cfg(unix)]
        {
            let Some((directory, leaf)) = &self.destination.private else {
                return Err(io::Error::new(
                    io::ErrorKind::PermissionDenied,
                    "Received file is not private staging",
                ));
            };
            let file = self.file.lock().clone();
            let result = (|| {
                let file = file.as_ref().ok_or_else(invalid)?;
                self.validate_descriptor(file)?;
                directory.remove(leaf, &file.metadata()?)
            })();
            // Success and refusal both retire the original capability. Keep
            // the authentic FD clone alive until the ownership check ends.
            if result.is_err()
                && let Some(file) = &file
            {
                directory.retain_failed_child(file.clone(), leaf.clone());
            }
            self.revoke();
            result
        }
        #[cfg(not(unix))]
        {
            Err(io::Error::new(
                io::ErrorKind::Unsupported,
                "Private staging is unavailable",
            ))
        }
    }
    /// Abandons a completed stream before it has been admitted to any catalog.
    /// The original destination identity is checked before removing it.
    #[cfg(unix)]
    pub fn discard_unpublished(&self) -> io::Result<()> {
        let result = self.destination.remove_owned();
        self.revoke();
        result
    }

    pub fn revoke(&self) {
        self.active.store(false, Ordering::Release);
        let retired = self.file.lock().take();
        #[cfg(not(unix))]
        self.destination.retire_identities();
        drop(retired);
    }
    pub fn validate(&self) -> io::Result<()> {
        let file = self.file.lock().clone().ok_or_else(invalid)?;
        self.validate_descriptor(&file)
    }
    fn validate_descriptor(&self, file: &File) -> io::Result<()> {
        if !self.active.load(Ordering::Acquire) {
            return Err(invalid());
        }
        if cfg!(not(unix)) {
            return Err(io::Error::new(
                io::ErrorKind::Unsupported,
                "Received file export is unavailable",
            ));
        }
        self.destination.validate()?;
        let descriptor = file.metadata()?;
        let path = self.destination.current_metadata()?;
        if !unchanged(&descriptor, &self.committed_metadata)
            || !unchanged(&path, &self.committed_metadata)
            || !self.active.load(Ordering::Acquire)
        {
            return Err(invalid());
        }
        Ok(())
    }
    /// Reads from the original descriptor, never by reopening a source path.
    pub fn read_at(&self, offset: u64, max_bytes: u32) -> io::Result<Vec<u8>> {
        if !(1..=65_536).contains(&max_bytes) || offset > self.size() {
            return Err(invalid());
        }
        let file = self.file.lock().clone().ok_or_else(invalid)?;
        self.validate_descriptor(&file)?;
        let length = u64::from(max_bytes).min(self.size() - offset) as usize;
        let mut bytes = vec![0; length];
        #[cfg(unix)]
        let count = {
            use std::os::unix::fs::FileExt;
            file.read_at(&mut bytes, offset)?
        };
        #[cfg(not(unix))]
        let count: usize = 0;
        bytes.truncate(count);
        self.validate_descriptor(&file)?;
        Ok(bytes)
    }
}
#[cfg(unix)]
fn unchanged(actual: &Metadata, committed: &Metadata) -> bool {
    use std::os::unix::fs::MetadataExt;
    same_file(actual, committed)
        && actual.len() == committed.len()
        && actual.mtime() == committed.mtime()
        && actual.mtime_nsec() == committed.mtime_nsec()
        && actual.ctime() == committed.ctime()
        && actual.ctime_nsec() == committed.ctime_nsec()
}
#[cfg(not(unix))]
fn unchanged(_actual: &Metadata, _committed: &Metadata) -> bool {
    false
}
