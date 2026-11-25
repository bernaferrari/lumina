use std::collections::HashMap;
use std::fs::File;
use std::io;
use std::os::unix::fs::{FileExt, MetadataExt};
use std::path::Path;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};

use rustix::fs::{self, AtFlags, Mode, OFlags};

use crate::file_transfer::CommittedReceivedFile;

use super::fs_ops::{
    Fingerprint, READ_BYTES, admitted, identity_at, invalid, open_anchor, valid_component,
};
use super::manifest::{FolderEntryKind, FolderManifest};
use super::plan::Admission;
use super::reject_private_directory_acl;

/// One app-owned spool stores unpublished/completed file bytes. The immutable
/// manifest keeps the folder structure; this internal spool is not a user archive
/// and is not itself a saved/exported destination tree.
///
/// `storage_name` is a fresh local cache identity, not a remote/display path.
/// At most two persistent descriptors (spool + its held app-owned directory), one
/// in-flight authentic child receipt and one bounded 64 KiB copy are retained.
pub struct ReceivedFolderBuilder {
    spool: Option<Arc<OwnedSpool>>,
    manifest: FolderManifest,
    admission: Admission,
    ranges: HashMap<u32, FolderRange>,
    next_offset: u64,
    last_identity: Fingerprint,
    failed: bool,
}

impl ReceivedFolderBuilder {
    pub fn create(
        anchor: &Path,
        storage_name: &str,
        manifest: FolderManifest,
        admission: Admission,
    ) -> io::Result<Self> {
        let parent = open_anchor(anchor)?;
        Self::from_parent(parent, storage_name, manifest, admission, None)
    }

    /// Retains the exact owned namespace for the lifetime of the authentic group.
    /// The source is its held FD; its display path is not reopened as authority.
    pub fn create_private(
        namespace: Arc<crate::file_transfer::PrivateReceiveDirectory>,
        storage_name: &str,
        manifest: FolderManifest,
        admission: Admission,
    ) -> io::Result<Self> {
        let parent = namespace.clone_directory()?;
        Self::from_parent(parent, storage_name, manifest, admission, Some(namespace))
    }

    fn from_parent(
        parent: File,
        storage_name: &str,
        manifest: FolderManifest,
        admission: Admission,
        namespace: Option<Arc<crate::file_transfer::PrivateReceiveDirectory>>,
    ) -> io::Result<Self> {
        admitted(&admission)?;
        manifest.validate()?;
        valid_component(storage_name)?;
        let metadata = parent.metadata()?;
        reject_private_directory_acl(&parent)?;
        if metadata.mode() & 0o077 != 0 {
            return Err(invalid("Folder receipt storage must be private"));
        }
        let fd = fs::openat(
            &parent,
            storage_name,
            OFlags::RDWR | OFlags::CREATE | OFlags::EXCL | OFlags::NOFOLLOW | OFlags::CLOEXEC,
            Mode::from_bits_truncate(0o600),
        )?;
        let spool = Arc::new(OwnedSpool {
            parent,
            file: File::from(fd),
            name: storage_name.to_owned(),
            parent_identity: Fingerprint::of(&metadata),
            _namespace: namespace,
        });
        spool.validate_identity()?;
        admitted(&admission)?;
        let last_identity = Fingerprint::of(&spool.file.metadata()?);
        Ok(Self {
            spool: Some(spool),
            manifest,
            admission,
            ranges: HashMap::new(),
            next_offset: 0,
            last_identity,
            failed: false,
        })
    }

    /// Consumes only an authentic receiver EOF capability, never a filename,
    /// generic reader or remote Completed response. Both success and failure revoke
    /// the supplied child after bounded copy/validation. Imports run outside the
    /// control pump and FFI record/publication locks.
    pub fn import(&mut self, id: u32, receipt: Arc<CommittedReceivedFile>) -> io::Result<()> {
        let mut receipt = ConsumedReceipt(receipt, false);
        let result = self.import_inner(id, &receipt.0);
        // A partial staging cleanup failure is a truthful group failure, rather
        // than a successful receipt accompanied only by a diagnostic warning.
        let cleanup = receipt.consume();
        let result = result.and(cleanup);
        if result.is_err() {
            self.failed = true;
        }
        result
    }

    fn import_inner(&mut self, id: u32, receipt: &CommittedReceivedFile) -> io::Result<()> {
        if self.failed || self.ranges.contains_key(&id) {
            return Err(invalid("Folder import is retired or duplicated"));
        }
        admitted(&self.admission)?;
        let entry = self
            .manifest
            .entries
            .iter()
            .find(|entry| entry.id == id)
            .filter(|entry| entry.kind == FolderEntryKind::File)
            .ok_or_else(|| invalid("Unknown folder file"))?;
        if entry.size != receipt.size() {
            return Err(invalid("Received file does not match the manifest size"));
        }
        let end = self
            .next_offset
            .checked_add(entry.size)
            .filter(|end| *end <= self.manifest.total_bytes)
            .ok_or_else(|| invalid("Folder spool range overflow"))?;
        let spool = self
            .spool
            .as_ref()
            .ok_or_else(|| invalid("Folder receipt retired"))?;
        spool.validate_identity()?;
        self.last_identity
            .validate_unchanged(&spool.file.metadata()?)?;
        if spool.file.metadata()?.len() != self.next_offset {
            return Err(invalid("Unpublished folder spool was changed"));
        }
        receipt.validate()?;
        let mut offset = 0u64;
        while offset < entry.size {
            admitted(&self.admission)?;
            spool.validate_identity()?;
            let count = (entry.size - offset).min(u64::from(READ_BYTES)) as u32;
            let bytes = receipt.read_at(offset, count)?;
            if bytes.is_empty() {
                return Err(invalid("Received file ended before the manifest size"));
            }
            // Independent absolute offsets; no mutable shared cursor or full-file allocation.
            let mut written = 0;
            while written < bytes.len() {
                match spool.file.write_at(
                    &bytes[written..],
                    self.next_offset + offset + written as u64,
                ) {
                    Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
                    Err(error) => return Err(error),
                    Ok(0) => {
                        return Err(io::Error::new(
                            io::ErrorKind::WriteZero,
                            "Folder spool write stopped",
                        ));
                    }
                    Ok(count) => written += count,
                }
            }
            offset = offset
                .checked_add(bytes.len() as u64)
                .ok_or_else(|| invalid("Folder size overflow"))?;
        }
        // Even an empty file must validate genuine local EOF.
        if !receipt.read_at(entry.size, 1)?.is_empty() {
            return Err(invalid("Received file exceeds manifest size"));
        }
        receipt.validate()?;
        spool.validate_identity()?;
        if spool.file.metadata()?.len() != end {
            return Err(invalid("Folder spool size changed"));
        }
        admitted(&self.admission)?;
        self.last_identity = Fingerprint::of(&spool.file.metadata()?);
        self.ranges.insert(
            id,
            FolderRange {
                offset: self.next_offset,
                size: entry.size,
            },
        );
        self.next_offset = end;
        Ok(())
    }

    /// Reports unconfirmed cleanup while preserving foreign replacements.
    pub fn abort(mut self) -> io::Result<()> {
        self.failed = true;
        self.spool
            .take()
            .map_or(Ok(()), |spool| spool.cleanup_owned())
    }

    /// Mint one authentic group only after every real child EOF was copied and
    /// verified. FFI must still publish under its current owner/lease/task gate;
    /// a predicate check cannot make that later publication atomic.
    pub fn finish(mut self) -> io::Result<Arc<CommittedReceivedFolder>> {
        admitted(&self.admission)?;
        if self.failed
            || self.next_offset != self.manifest.total_bytes
            || self.manifest.entries.iter().any(|entry| {
                entry.kind == FolderEntryKind::File && !self.ranges.contains_key(&entry.id)
            })
        {
            return Err(invalid("Folder download is incomplete"));
        }
        let spool = self
            .spool
            .as_ref()
            .ok_or_else(|| invalid("Folder receipt retired"))?;
        spool.validate_identity()?;
        self.last_identity
            .validate_unchanged(&spool.file.metadata()?)?;
        if spool.file.metadata()?.len() != self.manifest.total_bytes {
            return Err(invalid("Folder spool size changed"));
        }
        spool.file.sync_all()?;
        spool.parent.sync_all()?;
        let committed_identity = Fingerprint::of(&spool.file.metadata()?);
        spool.validate_identity()?;
        admitted(&self.admission)?;
        let spool = self
            .spool
            .take()
            .ok_or_else(|| invalid("Folder receipt retired"))?;
        Ok(Arc::new(CommittedReceivedFolder {
            spool: parking_lot::Mutex::new(Some(spool)),
            manifest: self.manifest,
            ranges: self.ranges,
            committed_identity,
            active: AtomicBool::new(true),
        }))
    }
}

#[derive(Clone)]
struct FolderRange {
    offset: u64,
    size: u64,
}

/// One authentic local group capability. This contains internal cache data,
/// not a user-saved folder. Explicit export must materialize its immutable paths
/// under a separately held user destination with its own no-overwrite contract.
pub struct CommittedReceivedFolder {
    spool: parking_lot::Mutex<Option<Arc<OwnedSpool>>>,
    manifest: FolderManifest,
    ranges: HashMap<u32, FolderRange>,
    committed_identity: Fingerprint,
    active: AtomicBool,
}

impl CommittedReceivedFolder {
    pub fn manifest(&self) -> &FolderManifest {
        &self.manifest
    }

    /// Validates genuine committed data even for an empty/all-directory group.
    pub fn validate(&self) -> io::Result<()> {
        if !self.active.load(Ordering::Acquire) {
            return Err(invalid("Folder receipt is unavailable"));
        }
        let spool = self
            .spool
            .lock()
            .clone()
            .ok_or_else(|| invalid("Folder receipt is unavailable"))?;
        spool.validate_identity()?;
        self.committed_identity
            .validate_unchanged(&spool.file.metadata()?)?;
        if spool.file.metadata()?.len() != self.manifest.total_bytes
            || !self.active.load(Ordering::Acquire)
        {
            return Err(invalid("Folder receipt changed or was retired"));
        }
        Ok(())
    }

    /// Forgetting this private receipt retires only its own cache spool. Future
    /// successfully exported user originals must have separate ownership.
    pub fn revoke(&self) -> io::Result<()> {
        self.active.store(false, Ordering::Release);
        let spool = self.spool.lock().take();
        spool.map_or(Ok(()), |spool| spool.cleanup_owned())
    }

    pub fn read_at(&self, id: u32, offset: u64, max_bytes: u32) -> io::Result<Vec<u8>> {
        if !(1..=READ_BYTES).contains(&max_bytes) || !self.active.load(Ordering::Acquire) {
            return Err(invalid("Folder receipt is unavailable"));
        }
        let range = self
            .ranges
            .get(&id)
            .ok_or_else(|| invalid("Unknown folder file"))?;
        if offset > range.size {
            return Err(invalid("Folder read offset is invalid"));
        }
        let spool = self
            .spool
            .lock()
            .clone()
            .ok_or_else(|| invalid("Folder receipt is unavailable"))?;
        // The gate copies only an Arc. Disk IO and cleanup never run under it.
        spool.validate_identity()?;
        self.committed_identity
            .validate_unchanged(&spool.file.metadata()?)?;
        let count = (range.size - offset).min(u64::from(max_bytes)) as usize;
        let start = range
            .offset
            .checked_add(offset)
            .ok_or_else(|| invalid("Folder read range overflow"))?;
        let mut bytes = vec![0; count];
        let mut read = 0;
        while read < count {
            match spool.file.read_at(&mut bytes[read..], start + read as u64) {
                Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
                Err(error) => return Err(error),
                Ok(0) => return Err(invalid("Folder spool was truncated")),
                Ok(count) => read += count,
            }
        }
        self.committed_identity
            .validate_unchanged(&spool.file.metadata()?)?;
        spool.validate_identity()?;
        if !self.active.load(Ordering::Acquire) {
            return Err(invalid("Folder receipt was revoked"));
        }
        Ok(bytes)
    }
}

struct ConsumedReceipt(Arc<CommittedReceivedFile>, bool);
impl ConsumedReceipt {
    fn consume(&mut self) -> io::Result<()> {
        self.1 = true;
        if self.0.is_private_staging() {
            self.0.consume_private_staging()
        } else {
            self.0.revoke();
            Ok(())
        }
    }
}

impl Drop for ConsumedReceipt {
    fn drop(&mut self) {
        if self.1 {
            return;
        }
        if self.0.is_private_staging() {
            if let Err(error) = self.0.consume_private_staging() {
                tracing::warn!(kind = ?error.kind(), "Owned folder child staging cleanup could not be confirmed");
            }
        } else {
            self.0.revoke();
        }
    }
}

/// Both authentic descriptors remain live through path ownership checks and cleanup;
/// sequential inode reuse cannot match a replaced spool or replaced held parent.
struct OwnedSpool {
    parent: File,
    file: File,
    name: String,
    parent_identity: Fingerprint,
    // Tied to the revocable/in-flight spool capability, never a retained reader object.
    _namespace: Option<Arc<crate::file_transfer::PrivateReceiveDirectory>>,
}

impl OwnedSpool {
    fn validate_identity(&self) -> io::Result<()> {
        let parent = self.parent.metadata()?;
        self.parent_identity.validate_identity(&parent)?;
        let file = self.file.metadata()?;
        if parent.mode() & 0o077 != 0
            || !file.is_file()
            || file.mode() & 0o077 != 0
            || !identity_at(&self.parent, &self.name, &Fingerprint::of(&file))?
        {
            return Err(invalid("Folder receipt storage ownership changed"));
        }
        Ok(())
    }

    fn cleanup_owned(&self) -> io::Result<()> {
        // The original parent/file FDs are still held here. The private app root
        // assumes no hostile same-UID concurrent name mutator; POSIX has no
        // conditional inode unlink. Static foreign replacements are never deleted.
        let identity = Fingerprint::of(&self.file.metadata()?);
        if !identity_at(&self.parent, &self.name, &identity)? {
            return match fs::statat(&self.parent, self.name.as_str(), AtFlags::SYMLINK_NOFOLLOW) {
                Err(error) if error == rustix::io::Errno::NOENT => Ok(()),
                Err(error) => Err(error.into()),
                Ok(_) => Err(invalid("Foreign folder spool replacement preserved")),
            };
        }
        fs::unlinkat(&self.parent, self.name.as_str(), AtFlags::empty()).map_err(io::Error::from)
    }
}

impl Drop for OwnedSpool {
    fn drop(&mut self) {
        if let Err(error) = self.cleanup_owned() {
            tracing::warn!(kind = ?error.kind(), "Private folder receipt cleanup could not be confirmed");
        }
    }
}
