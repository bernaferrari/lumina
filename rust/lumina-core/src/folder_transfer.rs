//! Bounded folder download capabilities. No transport or display-name path authority.
//!
//! Callers must capture their immutable authenticated session/file permission in
//! `Admission`. The module neither grants permission nor reconnects a retired job.
//! This Unix backend retains directory descriptors and never follows symlinks.
//! Windows must not advertise this optional capability until it has an equivalent
//! held-directory implementation.

use std::collections::{HashMap, HashSet};
use std::fs::{File, Metadata};
use std::io::{self, Read, Write};
use std::os::unix::fs::{FileExt, MetadataExt};
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::Arc;

use rustix::fs::{self, AtFlags, Dir, FileType, Mode, OFlags};
use serde::{Deserialize, Serialize};

use crate::file_transfer::CommittedReceivedFile;

mod export;
pub use export::{FolderExport, FolderExportPublication};

pub const MAX_FOLDER_ENTRIES: usize = 4096;
pub const MAX_FOLDER_DEPTH: usize = 64;
pub const MAX_FOLDER_MANIFEST_BYTES: usize = 2 * 1024 * 1024;
pub const MAX_FOLDER_PAGE_BYTES: usize = 48 * 1024;
const PAGE_PAYLOAD_BYTES: usize = MAX_FOLDER_PAGE_BYTES - 1024;
const READ_BYTES: u32 = 64 * 1024;
static ENUMERATORS: AtomicUsize = AtomicUsize::new(0);

/// Captured owner/transport-generation/file-permission predicate, not an active-session facade.
pub type Admission = Arc<dyn Fn() -> bool + Send + Sync>;

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum FolderEntryKind {
    Directory,
    File,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
pub struct FolderEntry {
    pub id: u32,
    pub components: Vec<String>,
    pub kind: FolderEntryKind,
    pub size: u64,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
pub struct FolderManifest {
    pub version: u32,
    pub root_name: String,
    pub entries: Vec<FolderEntry>,
    pub total_bytes: u64,
}

#[derive(Debug, Serialize)]
pub struct FolderManifestPage<'a> {
    pub version: u32,
    pub root_name: &'a str,
    pub total_entries: usize,
    pub total_bytes: u64,
    pub entries: &'a [FolderEntry],
    pub next_cursor: Option<usize>,
}

impl FolderManifest {
    /// The complete manifest must be validated before allocating destinations.
    pub fn validate(&self) -> io::Result<()> {
        if self.version != 1 || self.entries.len() > MAX_FOLDER_ENTRIES {
            return Err(invalid("Folder manifest exceeds supported limits"));
        }
        valid_component(&self.root_name)?;
        let mut ids = HashSet::new();
        let mut paths = HashMap::new();
        let mut bytes = 0u64;
        for entry in &self.entries {
            valid_components(&entry.components)?;
            if entry.id == 0 || !ids.insert(entry.id) {
                return Err(invalid("Duplicate folder entry identity"));
            }
            if paths
                .insert(entry.components.clone(), entry.kind.clone())
                .is_some()
            {
                return Err(invalid("Duplicate folder path"));
            }
            match entry.kind {
                FolderEntryKind::Directory if entry.size != 0 => {
                    return Err(invalid("A directory cannot declare file bytes"));
                }
                FolderEntryKind::File => {
                    bytes = bytes
                        .checked_add(entry.size)
                        .ok_or_else(|| invalid("Folder size overflow"))?;
                }
                FolderEntryKind::Directory => {}
            }
        }
        for entry in &self.entries {
            for depth in 1..entry.components.len() {
                if paths.get(&entry.components[..depth]) != Some(&FolderEntryKind::Directory) {
                    return Err(invalid("Missing or non-directory folder parent"));
                }
            }
        }
        if bytes != self.total_bytes
            || bytes > i64::MAX as u64
            || encoded_size(self)? > MAX_FOLDER_MANIFEST_BYTES
        {
            return Err(invalid("Folder manifest size is invalid"));
        }
        Ok(())
    }

    /// Reserves 1 KiB for the future authenticated control envelope/plan identity.
    /// The actual envelope must also enforce the final 48 KiB bound at integration.
    pub fn page(&self, cursor: usize) -> io::Result<FolderManifestPage<'_>> {
        if cursor > self.entries.len() {
            return Err(invalid("Folder page cursor is invalid"));
        }
        let header = FolderManifestPage {
            version: self.version,
            root_name: &self.root_name,
            total_entries: self.entries.len(),
            total_bytes: self.total_bytes,
            entries: &[],
            next_cursor: Some(MAX_FOLDER_ENTRIES),
        };
        let mut size = encoded_size(&header)?;
        let mut end = cursor;
        while end < self.entries.len() {
            let row = encoded_size(&self.entries[end])? + usize::from(end != cursor);
            let candidate = size
                .checked_add(row)
                .ok_or_else(|| invalid("Folder page size overflow"))?;
            if candidate > PAGE_PAYLOAD_BYTES {
                break;
            }
            size = candidate;
            end += 1;
        }
        if end == cursor && cursor != self.entries.len() {
            return Err(invalid("Folder entry exceeds the page limit"));
        }
        let page = FolderManifestPage {
            version: self.version,
            root_name: &self.root_name,
            total_entries: self.entries.len(),
            total_bytes: self.total_bytes,
            entries: &self.entries[cursor..end],
            next_cursor: (end < self.entries.len()).then_some(end),
        };
        if encoded_size(&page)? > PAGE_PAYLOAD_BYTES {
            return Err(invalid("Folder page exceeds its payload budget"));
        }
        Ok(page)
    }
}

/// A selected source stays attached to its original held root if its pathname is renamed.
/// Descendant replacement/change is rejected. This is not an atomic content snapshot.
pub struct FolderDownloadPlan {
    root: File,
    manifest: FolderManifest,
    identities: HashMap<Vec<String>, Fingerprint>,
    admission: Admission,
    entry_metadata_bytes: usize,
    remote_policy: Option<(PathBuf, PathBuf)>,
}

impl FolderDownloadPlan {
    /// `anchor` is a trusted absolute home/app root. `selected` is relative to it.
    /// Every anchor/selection component is opened with NOFOLLOW, including the root.
    pub fn prepare(anchor: &Path, selected: &Path, admission: Admission) -> io::Result<Self> {
        Self::prepare_with_policy(anchor, selected, admission, false)
    }

    /// Remote plans reject protected descendants as well as protected selections.
    pub fn prepare_remote(
        anchor: &Path,
        selected: &Path,
        admission: Admission,
    ) -> io::Result<Self> {
        Self::prepare_with_policy(anchor, selected, admission, true)
    }

    fn prepare_with_policy(
        anchor: &Path,
        selected: &Path,
        admission: Admission,
        remote: bool,
    ) -> io::Result<Self> {
        admitted(&admission)?;
        if remote {
            crate::file_browser::validate_remote_file_path(&anchor.join(selected), anchor)
                .map_err(|error| {
                    io::Error::new(io::ErrorKind::PermissionDenied, error.to_string())
                })?;
        }
        let _slot = EnumerationSlot::take()?;
        let components = relative_components(selected)?;
        let root_name = components
            .last()
            .cloned()
            .ok_or_else(|| invalid("Select a folder"))?;
        let mut root = open_anchor(anchor)?;
        for component in &components {
            root = open_directory(&root, component)?;
        }
        let mut result = Self {
            root,
            manifest: FolderManifest {
                version: 1,
                root_name,
                entries: Vec::new(),
                total_bytes: 0,
            },
            identities: HashMap::new(),
            admission,
            entry_metadata_bytes: 0,
            remote_policy: remote.then(|| (anchor.to_owned(), anchor.join(selected))),
        };
        let root_clone = result.root.try_clone()?;
        result.enumerate(&root_clone, &[])?;
        result.manifest.validate()?;
        admitted(&result.admission)?;
        Ok(result)
    }

    pub fn manifest(&self) -> &FolderManifest {
        &self.manifest
    }

    /// The existing controlled file worker can accept this bounded Read source.
    /// Captured permission and original source metadata are checked on each read.
    pub fn open_file(&self, id: u32) -> io::Result<(FolderSourceFile, String, u64)> {
        admitted(&self.admission)?;
        let entry = self
            .manifest
            .entries
            .iter()
            .find(|entry| entry.id == id)
            .filter(|entry| entry.kind == FolderEntryKind::File)
            .ok_or_else(|| invalid("Unknown folder file"))?;
        let parent = walk_directories(
            &self.root,
            &entry.components[..entry.components.len() - 1],
            &self.identities,
        )?;
        let name = entry
            .components
            .last()
            .ok_or_else(|| invalid("Missing filename"))?;
        let file = open_regular(&parent, name)?;
        let expected = self
            .identities
            .get(&entry.components)
            .ok_or_else(|| invalid("Missing source identity"))?;
        expected.validate_unchanged(&file.metadata()?)?;
        admitted(&self.admission)?;
        Ok((
            FolderSourceFile {
                file,
                expected: expected.clone(),
                admission: self.admission.clone(),
            },
            name.clone(),
            entry.size,
        ))
    }

    fn enumerate(&mut self, directory: &File, path: &[String]) -> io::Result<()> {
        admitted(&self.admission)?;
        let mut names = Vec::new();
        for entry in Dir::read_from(directory)? {
            admitted(&self.admission)?;
            let entry = entry?;
            let name = entry
                .file_name()
                .to_str()
                .map_err(|_| invalid("Folder contains a non-UTF8 name"))?;
            if name == "." || name == ".." {
                continue;
            }
            valid_component(name)?;
            // Do not allocate an unbounded list for a large directory.
            if names.len() >= MAX_FOLDER_ENTRIES - self.manifest.entries.len() {
                return Err(invalid("Folder has more than 4096 entries"));
            }
            names.push(name.to_owned());
        }
        names.sort();
        for name in names {
            admitted(&self.admission)?;
            if self.manifest.entries.len() >= MAX_FOLDER_ENTRIES || path.len() >= MAX_FOLDER_DEPTH {
                return Err(invalid("Folder exceeds its entry or depth limit"));
            }
            let mut components = path.to_vec();
            components.push(name.clone());
            if let Some((anchor, root)) = &self.remote_policy {
                let target = components
                    .iter()
                    .fold(root.clone(), |path, component| path.join(component));
                crate::file_browser::validate_remote_file_path(&target, anchor).map_err(
                    |error| io::Error::new(io::ErrorKind::PermissionDenied, error.to_string()),
                )?;
            }
            let kind = file_type_at(directory, &name)?;
            let opened = match kind {
                FileType::Directory => open_directory(directory, &name)?,
                FileType::RegularFile => open_regular(directory, &name)?,
                _ => return Err(invalid("Folder contains a link or special file")),
            };
            let metadata = opened.metadata()?;
            let directory_entry = metadata.is_dir();
            let entry_kind = if directory_entry {
                FolderEntryKind::Directory
            } else {
                FolderEntryKind::File
            };
            let size = if directory_entry { 0 } else { metadata.len() };
            self.manifest.total_bytes = self
                .manifest
                .total_bytes
                .checked_add(size)
                .ok_or_else(|| invalid("Folder size overflow"))?;
            let id = u32::try_from(self.manifest.entries.len() + 1)
                .map_err(|_| invalid("Folder identity overflow"))?;
            self.identities
                .insert(components.clone(), Fingerprint::of(&metadata));
            let entry = FolderEntry {
                id,
                components: components.clone(),
                kind: entry_kind,
                size,
            };
            self.entry_metadata_bytes = self
                .entry_metadata_bytes
                .checked_add(encoded_size(&entry)? + 1)
                .ok_or_else(|| invalid("Manifest size overflow"))?;
            self.manifest.entries.push(entry);
            if self.entry_metadata_bytes > MAX_FOLDER_MANIFEST_BYTES {
                return Err(invalid("Folder manifest exceeds 2 MiB"));
            }
            if directory_entry {
                self.enumerate(&opened, &components)?;
            }
        }
        Ok(())
    }
}

/// A single immutable planned file capability. It cannot be reconstructed from a
/// display path and rechecks source identity/content metadata before and after IO.
pub struct FolderSourceFile {
    file: File,
    expected: Fingerprint,
    admission: Admission,
}
impl Read for FolderSourceFile {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        admitted(&self.admission)?;
        self.expected.validate_unchanged(&self.file.metadata()?)?;
        let limit = buffer.len().min(READ_BYTES as usize);
        let count = loop {
            admitted(&self.admission)?;
            match self.file.read(&mut buffer[..limit]) {
                Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
                result => break result?,
            }
        };
        self.expected.validate_unchanged(&self.file.metadata()?)?;
        admitted(&self.admission)?;
        Ok(count)
    }
}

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
                        ))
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

#[derive(Clone)]
struct Fingerprint {
    dev: u64,
    ino: u64,
    directory: bool,
    size: u64,
    modified: (i64, i64),
    changed: (i64, i64),
}
impl Fingerprint {
    fn of(meta: &Metadata) -> Self {
        Self {
            dev: meta.dev(),
            ino: meta.ino(),
            directory: meta.is_dir(),
            size: meta.len(),
            modified: (meta.mtime(), meta.mtime_nsec()),
            changed: (meta.ctime(), meta.ctime_nsec()),
        }
    }
    fn validate_identity(&self, meta: &Metadata) -> io::Result<()> {
        if self.dev != meta.dev()
            || self.ino != meta.ino()
            || self.directory != meta.is_dir()
            || (!meta.is_file() && !meta.is_dir())
        {
            return Err(invalid("Folder entry identity changed"));
        }
        Ok(())
    }
    fn validate_unchanged(&self, meta: &Metadata) -> io::Result<()> {
        self.validate_identity(meta)?;
        if self.size != meta.len()
            || self.modified != (meta.mtime(), meta.mtime_nsec())
            || self.changed != (meta.ctime(), meta.ctime_nsec())
        {
            return Err(invalid("Folder file changed"));
        }
        Ok(())
    }
}

fn identity_at(parent: &File, leaf: &str, expected: &Fingerprint) -> io::Result<bool> {
    match fs::statat(parent, leaf, AtFlags::SYMLINK_NOFOLLOW) {
        Ok(stat) => {
            let kind = FileType::from_raw_mode(stat.st_mode);
            #[cfg(target_vendor = "apple")]
            let device = stat.st_dev as u64;
            #[cfg(not(target_vendor = "apple"))]
            let device = stat.st_dev;
            Ok(device == expected.dev
                && stat.st_ino == expected.ino
                && kind
                    == if expected.directory {
                        FileType::Directory
                    } else {
                        FileType::RegularFile
                    })
        }
        Err(error) if error == rustix::io::Errno::NOENT => Ok(false),
        Err(error) => Err(error.into()),
    }
}
fn file_type_at(parent: &File, name: &str) -> io::Result<FileType> {
    Ok(FileType::from_raw_mode(
        fs::statat(parent, name, AtFlags::SYMLINK_NOFOLLOW)?.st_mode,
    ))
}
/// Linux's O_PATH walks a directory without the read permission a full open needs.
fn traversal_flags() -> OFlags {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    return OFlags::PATH | OFlags::DIRECTORY | OFlags::NOFOLLOW | OFlags::CLOEXEC;
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    return OFlags::RDONLY | OFlags::DIRECTORY | OFlags::NOFOLLOW | OFlags::CLOEXEC;
}
fn open_traversal(parent: &File, name: &str) -> io::Result<File> {
    let file = File::from(fs::openat(parent, name, traversal_flags(), Mode::empty())?);
    if !file.metadata()?.is_dir() {
        return Err(invalid("Folder path is not a directory"));
    }
    Ok(file)
}
fn open_directory(parent: &File, name: &str) -> io::Result<File> {
    let fd = fs::openat(
        parent,
        name,
        OFlags::RDONLY | OFlags::DIRECTORY | OFlags::NOFOLLOW | OFlags::CLOEXEC | OFlags::NONBLOCK,
        Mode::empty(),
    )?;
    let file = File::from(fd);
    if !file.metadata()?.is_dir() {
        return Err(invalid("Folder path is not a directory"));
    }
    Ok(file)
}
fn open_regular(parent: &File, name: &str) -> io::Result<File> {
    if file_type_at(parent, name)? != FileType::RegularFile {
        return Err(invalid("Folder entry is not a regular file"));
    }
    let fd = fs::openat(
        parent,
        name,
        OFlags::RDONLY | OFlags::NOFOLLOW | OFlags::CLOEXEC | OFlags::NONBLOCK,
        Mode::empty(),
    )?;
    let file = File::from(fd);
    if !file.metadata()?.is_file() {
        return Err(invalid("Folder entry is not a regular file"));
    }
    Ok(file)
}
pub(crate) fn open_anchor(path: &Path) -> io::Result<File> {
    if !path.is_absolute() {
        return Err(invalid("Folder anchor must be absolute"));
    }
    let names = path
        .components()
        .filter_map(|component| match component {
            Component::RootDir => None,
            Component::Normal(name) => Some(
                name.to_str()
                    .ok_or_else(|| invalid("Folder anchor is not UTF8"))
                    .and_then(|name| valid_component(name).map(|()| name)),
            ),
            _ => Some(Err(invalid("Invalid folder anchor"))),
        })
        .collect::<io::Result<Vec<_>>>()?;
    let mut file = File::from(fs::open("/", traversal_flags(), Mode::empty())?);
    for (index, name) in names.iter().enumerate() {
        file = if index + 1 < names.len() {
            // Ancestors are only walked through, never read: Android apps may search
            // /data and /data/user but not list them.
            open_traversal(&file, name)?
        } else {
            open_directory(&file, name)?
        };
    }
    if names.is_empty() {
        return Ok(File::from(fs::open(
            "/",
            OFlags::RDONLY | OFlags::DIRECTORY | OFlags::CLOEXEC,
            Mode::empty(),
        )?));
    }
    Ok(file)
}
fn relative_components(path: &Path) -> io::Result<Vec<String>> {
    let mut result = Vec::new();
    for component in path.components() {
        let Component::Normal(name) = component else {
            return Err(invalid("Folder selection must be relative"));
        };
        let name = name
            .to_str()
            .ok_or_else(|| invalid("Folder name is not UTF8"))?;
        valid_component(name)?;
        result.push(name.to_owned());
    }
    valid_components(&result)?;
    Ok(result)
}
fn valid_component(name: &str) -> io::Result<()> {
    if name.is_empty()
        || name == "."
        || name == ".."
        || name.len() > 255
        || name.contains(['/', '\\'])
        || name.chars().any(char::is_control)
    {
        return Err(invalid("Invalid folder name"));
    }
    Ok(())
}
fn valid_components(path: &[String]) -> io::Result<()> {
    if path.is_empty() || path.len() > MAX_FOLDER_DEPTH {
        return Err(invalid("Folder depth exceeds 64"));
    }
    for component in path {
        valid_component(component)?;
    }
    Ok(())
}
fn walk_directories(
    root: &File,
    path: &[String],
    identities: &HashMap<Vec<String>, Fingerprint>,
) -> io::Result<File> {
    let mut file = root.try_clone()?;
    for depth in 1..=path.len() {
        file = open_directory(&file, &path[depth - 1])?;
        identities
            .get(&path[..depth])
            .ok_or_else(|| invalid("Missing folder parent identity"))?
            .validate_unchanged(&file.metadata()?)?;
    }
    Ok(file)
}
fn admitted(admission: &Admission) -> io::Result<()> {
    if !admission() {
        return Err(io::Error::new(
            io::ErrorKind::PermissionDenied,
            "Folder session retired or permission denied",
        ));
    }
    Ok(())
}
fn invalid(message: &'static str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message)
}
struct EnumerationSlot;
impl EnumerationSlot {
    fn take() -> io::Result<Self> {
        ENUMERATORS
            .try_update(Ordering::AcqRel, Ordering::Acquire, |count| {
                (count < 2).then_some(count + 1)
            })
            .map_err(|_| {
                io::Error::new(
                    io::ErrorKind::WouldBlock,
                    "Two folder enumerations are already active",
                )
            })?;
        Ok(Self)
    }
}
impl Drop for EnumerationSlot {
    fn drop(&mut self) {
        ENUMERATORS.fetch_sub(1, Ordering::AcqRel);
    }
}
struct CountBytes(usize);
impl Write for CountBytes {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        self.0 = self
            .0
            .checked_add(bytes.len())
            .ok_or_else(|| invalid("Manifest size overflow"))?;
        // Stop serialization immediately after the largest accepted metadata budget.
        if self.0 > MAX_FOLDER_MANIFEST_BYTES {
            return Err(invalid("Folder manifest exceeds 2 MiB"));
        }
        Ok(bytes.len())
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}
fn encoded_size(value: &impl Serialize) -> io::Result<usize> {
    let mut count = CountBytes(0);
    serde_json::to_writer(&mut count, value).map_err(io::Error::other)?;
    Ok(count.0)
}

/// Owns only a newly exclusive empty directory until its full constructor succeeds.
/// Reserve the held parent FD before mkdir; later open/ACL/clone failures cannot
/// abandon an identified empty leaf. No recursive removal or user tree deletion.
pub(crate) struct CreatedEmptyDirectory {
    parent: File,
    name: String,
    identity: Option<(u64, u64)>,
    armed: bool,
}
impl CreatedEmptyDirectory {
    pub(crate) fn create(parent: &File, name: &str) -> io::Result<Self> {
        let parent = parent.try_clone()?;
        fs::mkdirat(&parent, name, Mode::from_bits_truncate(0o700))?;
        let mut guard = Self {
            parent,
            name: name.to_owned(),
            identity: None,
            armed: true,
        };
        // The rollback owner exists before this first fallible identity lookup.
        guard.identity = guard.current_identity()?;
        if guard.identity.is_none() {
            return Err(invalid("Created folder namespace disappeared"));
        }
        Ok(guard)
    }
    fn current_identity(&self) -> io::Result<Option<(u64, u64)>> {
        let metadata = match fs::statat(&self.parent, self.name.as_str(), AtFlags::SYMLINK_NOFOLLOW)
        {
            Err(error) if error == rustix::io::Errno::NOENT => return Ok(None),
            result => result?,
        };
        if FileType::from_raw_mode(metadata.st_mode) != FileType::Directory {
            return Err(invalid("Foreign created namespace preserved"));
        }
        #[cfg(target_vendor = "apple")]
        let device = metadata.st_dev as u64;
        #[cfg(not(target_vendor = "apple"))]
        let device = metadata.st_dev;
        Ok(Some((device, metadata.st_ino)))
    }
    pub(crate) fn disarm(&mut self) {
        self.armed = false;
    }
    pub(crate) fn cleanup_owned(&mut self) -> io::Result<()> {
        let result = self.cleanup();
        if result.is_ok() {
            self.armed = false;
        }
        result
    }
    fn cleanup(&self) -> io::Result<()> {
        let expected = self.identity.ok_or_else(|| {
            invalid("Created namespace identity unavailable; cleanup unconfirmed")
        })?;
        match self.current_identity()? {
            None => return Ok(()),
            Some(current) if current == expected => {}
            Some(_) => return Err(invalid("Foreign created namespace replacement preserved")),
        }
        // Nonempty roots (including unknown/foreign children) are retained.
        fs::unlinkat(&self.parent, self.name.as_str(), AtFlags::REMOVEDIR).map_err(io::Error::from)
    }
}
impl Drop for CreatedEmptyDirectory {
    fn drop(&mut self) {
        if self.armed {
            if let Err(error) = self.cleanup() {
                tracing::warn!(kind = ?error.kind(), "New empty folder namespace cleanup could not be confirmed");
            }
        }
    }
}

/// An opaque connection plan identity; never a filesystem path or permission.
pub fn new_folder_id() -> io::Result<String> {
    let mut random = [0u8; 32];
    getrandom::fill(&mut random).map_err(io::Error::other)?;
    Ok(format!(
        "folder-{}",
        random
            .iter()
            .map(|byte| format!("{byte:02x}"))
            .collect::<String>()
    ))
}

pub(crate) fn clear_created_directory_acl(directory: &File) -> io::Result<()> {
    export::clear_created_directory_acl(directory)
}
pub(crate) fn reject_private_directory_acl(directory: &File) -> io::Result<()> {
    export::reject_private_directory_acl(directory)
}
