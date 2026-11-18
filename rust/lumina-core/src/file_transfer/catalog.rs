//! Durable local completions. Paths, wire IDs and directory scans cannot mint file receipts.
//! Every disk operation belongs on app-owned IO workers, outside ENGINE/publication/UI gates.
pub(super) mod anchor;
mod record;
pub(super) mod witness;

use super::CommittedReceivedFile;
use anchor::{AnchoredDirectory, invalid};
use parking_lot::Mutex;
use record::{Record, RecordCipher, RecordIdentity, is_record_leaf, new_id, record_leaf};
use rustix::fs::{self, AtFlags, Mode, OFlags};
use std::fs::File;
use std::io::{self, Write};
use std::path::Path;
use std::sync::Arc;
use std::time::{SystemTime, UNIX_EPOCH};

const MAX_ENTRIES: usize = 64;
const MAX_DIRECTORY_ENTRIES: usize = 256;

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct ReceivedFileCatalogEntry {
    pub id: String,
    pub name: String,
    pub size: u64,
}
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum Status {
    Publishing,
    Ready,
    Removing { unlinked: bool },
}
struct Entry {
    record: Record,
    record_file: Arc<File>,
    receipt: Option<Arc<CommittedReceivedFile>>,
    status: Status,
}
impl Entry {
    fn summary(&self) -> ReceivedFileCatalogEntry {
        ReceivedFileCatalogEntry {
            id: self.record.id.clone(),
            name: self.record.name.clone(),
            size: self.record.file.fingerprint.size,
        }
    }
}
struct State {
    active: bool,
    entries: Vec<Entry>,
}

/// One app-local catalog, independent of network/session lifecycle.
/// Retains exact original record FDs. Shutdown closes readers, never durable Forget.
pub struct ReceivedFileCatalog {
    catalog: Arc<AnchoredDirectory>,
    incoming: Arc<AnchoredDirectory>,
    cipher: RecordCipher,
    state: Mutex<State>,
    #[cfg(test)]
    sync_probe: SyncProbe,
}
impl ReceivedFileCatalog {
    pub fn incoming_path(&self) -> io::Result<&Path> {
        self.incoming.validate()?;
        Ok(&self.incoming.path)
    }

    /// Create only the fixed platform-selected catalog leaf beneath a held trusted app
    /// parent. An existing child is validated, never chmod'ed, adopted or replaced.
    /// Incoming/caller roots remain the platform's trusted paths, not peer metadata.
    pub fn create_or_open(
        catalog_root: &Path,
        incoming_root: &Path,
        device_key: &[u8; 32],
    ) -> io::Result<Self> {
        let parent_path = catalog_root
            .parent()
            .ok_or_else(|| invalid("Invalid received catalog location"))?;
        let leaf = catalog_root
            .file_name()
            .and_then(|leaf| leaf.to_str())
            .ok_or_else(|| invalid("Invalid received catalog location"))?;
        anchor::safe_leaf(leaf)?;
        let parent = AnchoredDirectory::open(parent_path, false)?;
        match fs::mkdirat(&parent.file, leaf, Mode::from_bits_truncate(0o700)) {
            Ok(()) => {
                // A parent sync failure is truthful/ambiguous, never implicit rollback.
                // A following retry opens only this same named private directory after
                // anchored identity/mode/ACL validation. Foreign replacements are rejected.
                parent.validate()?;
                let created = AnchoredDirectory::open(catalog_root, true)?;
                created.validate()?;
                parent.file.sync_all()?;
                parent.validate()?;
            }
            Err(error) if error == rustix::io::Errno::EXIST => {}
            Err(error) => return Err(error.into()),
        }
        Self::open(catalog_root, incoming_root, device_key)
    }
    /// Roots are pre-existing trusted app directories, never supplied by peer data.
    /// Platform setup owns fresh 0700 catalog creation and OS alias resolution.
    pub fn open(
        catalog_root: &Path,
        incoming_root: &Path,
        device_key: &[u8; 32],
    ) -> io::Result<Self> {
        let catalog = Arc::new(AnchoredDirectory::open(catalog_root, true)?);
        let incoming = Arc::new(AnchoredDirectory::open(incoming_root, false)?);
        let cipher = RecordCipher::new(device_key)?;
        let mut entries = Vec::new();
        // Descriptor-based enumeration of only the private authenticated journal, never incoming files.
        for (index, item) in fs::Dir::read_from(&catalog.file)?.enumerate() {
            if index >= MAX_DIRECTORY_ENTRIES {
                return Err(invalid("Received catalog exceeds its budget"));
            }
            let item = item?;
            let leaf = item
                .file_name()
                .to_str()
                .map_err(|_| invalid("Received catalog is unavailable"))?;
            if !is_record_leaf(leaf) {
                continue;
            }
            if entries.len() >= MAX_ENTRIES {
                return Err(invalid("Received catalog exceeds its budget"));
            }
            let file = Arc::new(catalog.open_regular(leaf)?);
            let record = cipher.open(&file)?;
            record.validate(leaf, &file, &catalog, &incoming)?;
            entries.push(Entry {
                record,
                record_file: file,
                receipt: None,
                status: Status::Ready,
            });
        }
        catalog.validate()?;
        incoming.validate()?;
        entries.sort_by(|left, right| {
            left.record
                .completed_at_ms
                .cmp(&right.record.completed_at_ms)
                .then_with(|| left.record.id.cmp(&right.record.id))
        });
        Ok(Self {
            catalog,
            incoming,
            cipher,
            state: Mutex::new(State {
                active: true,
                entries,
            }),
            #[cfg(test)]
            sync_probe: SyncProbe::default(),
        })
    }
    /// Lists authenticated metadata without opening or hashing received data.
    /// Pending removal stays visible for an explicit persistence retry.
    pub fn entries(&self) -> Vec<ReceivedFileCatalogEntry> {
        let state = self.state.lock();
        if !state.active {
            return Vec::new();
        }
        state
            .entries
            .iter()
            .filter(|entry| entry.status != Status::Publishing)
            .map(Entry::summary)
            .collect()
    }
    /// Only a genuine committed EOF descriptor may enter durable app ownership.
    /// Caller must already have accepted app ownership under the short memory-only owner gates.
    /// Retrying the same receipt retries its exact pending publication; it cannot mint another record.
    pub fn commit(
        &self,
        name: String,
        receipt: Arc<CommittedReceivedFile>,
    ) -> io::Result<ReceivedFileCatalogEntry> {
        let mut state = self.state.lock();
        active(&state)?;
        self.catalog.validate()?;
        self.incoming.validate()?;
        if let Some(index) = state.entries.iter().position(|entry| {
            entry
                .receipt
                .as_ref()
                .is_some_and(|stored| Arc::ptr_eq(stored, &receipt))
        }) {
            let entry = &mut state.entries[index];
            if entry.record.name != name {
                return Err(invalid("Received completion metadata changed"));
            }
            if matches!(entry.status, Status::Removing { .. }) {
                return Err(persistence("Received removal is pending"));
            }
            self.validate_record(entry)?;
            receipt.validate()?;
            if entry.status == Status::Publishing {
                self.sync_parent()?;
                entry.status = Status::Ready;
            }
            return Ok(entry.summary());
        }
        if state.entries.len() >= MAX_ENTRIES {
            return Err(io::Error::new(
                io::ErrorKind::StorageFull,
                "Received history is full",
            ));
        }
        if name.is_empty() || name.len() > 1024 || name.chars().any(char::is_control) {
            return Err(invalid("Invalid received display name"));
        }
        let file_witness = receipt.durable_witness(&self.incoming)?;
        // Ordinary receiver already synced its file; durable linkage also needs this exact parent sync.
        self.incoming.file.sync_all()?;
        self.incoming.validate()?;
        receipt.validate()?;
        let id = new_id()?;
        let leaf = record_leaf(&id)?;
        let mut pending = PendingRecord::create(self.catalog.clone(), &id)?;
        let record = Record {
            version: 1,
            kind: "file".into(),
            id,
            name,
            completed_at_ms: u64::try_from(
                SystemTime::now()
                    .duration_since(UNIX_EPOCH)
                    .map_err(io::Error::other)?
                    .as_millis(),
            )
            .map_err(io::Error::other)?,
            catalog_root: self.catalog.identity,
            incoming_root: self.incoming.identity,
            record_identity: pending.identity.clone(),
            file: file_witness,
        };
        let sealed = self.cipher.seal(&record)?;
        pending.file.write_all(&sealed)?;
        pending.file.sync_all()?;
        record.validate(&leaf, &pending.file, &self.catalog, &self.incoming)?;
        // Acquire the owned retained FD before publication; clone failure cannot lose a published owner.
        let owned_record = Arc::new(pending.file.try_clone()?);
        self.catalog.validate()?;
        receipt.validate()?;
        #[cfg(any(target_os = "linux", target_os = "android", target_vendor = "apple"))]
        fs::renameat_with(
            &self.catalog.file,
            pending.leaf.as_str(),
            &self.catalog.file,
            leaf.as_str(),
            fs::RenameFlags::NOREPLACE,
        )?;
        #[cfg(not(any(target_os = "linux", target_os = "android", target_vendor = "apple")))]
        return Err(io::Error::new(
            io::ErrorKind::Unsupported,
            "Durable received files are unavailable",
        ));
        pending.armed = false;
        state.entries.push(Entry {
            record,
            record_file: owned_record,
            receipt: Some(receipt),
            status: Status::Publishing,
        });
        let index = state.entries.len() - 1;
        // Error retains Publishing + the exact FD/receipt/root owner for retry. No false durable success.
        self.sync_parent()?;
        state.entries[index].status = Status::Ready;
        Ok(state.entries[index].summary())
    }
    pub fn open_receipt(&self, id: &str) -> io::Result<Arc<CommittedReceivedFile>> {
        let mut state = self.state.lock();
        active(&state)?;
        let entry = state
            .entries
            .iter_mut()
            .find(|entry| entry.record.id == id)
            .ok_or_else(absent)?;
        if entry.status != Status::Ready {
            return Err(persistence("Received file persistence is pending"));
        }
        self.validate_record(entry)?;
        self.incoming.validate()?;
        if let Some(receipt) = &entry.receipt {
            receipt.validate()?;
            return Ok(receipt.clone());
        }
        let receipt = CommittedReceivedFile::restore_authenticated(
            &entry.record.file,
            self.incoming.clone(),
        )?;
        entry.receipt = Some(receipt.clone());
        Ok(receipt)
    }
    /// Revokes process readers, then removes only the original authenticated journal record.
    /// Unlink succeeded + parent sync failed remains Removing, never unknown/Absent.
    pub fn forget(&self, id: &str) -> io::Result<()> {
        let mut state = self.state.lock();
        active(&state)?;
        let index = state
            .entries
            .iter()
            .position(|entry| entry.record.id == id)
            .ok_or_else(absent)?;
        let entry = &mut state.entries[index];
        if let Some(receipt) = entry.receipt.take() {
            receipt.revoke();
        }
        let unlinked = matches!(entry.status, Status::Removing { unlinked: true });
        entry.status = Status::Removing { unlinked };
        self.catalog.validate()?;
        if !unlinked {
            self.validate_record(entry)?;
            let leaf = record_leaf(id)?;
            fs::unlinkat(&self.catalog.file, leaf.as_str(), AtFlags::empty())?;
            entry.status = Status::Removing { unlinked: true };
        }
        // Retrying unlinked state uses this same held parent, not absence sampled from its pathname.
        self.sync_parent()?;
        state.entries.remove(index);
        Ok(())
    }
    /// Non-durable process shutdown only. Callers join app-owned disk/Save jobs before this.
    pub fn close_readers(&self) {
        let mut state = self.state.lock();
        state.active = false;
        for entry in &mut state.entries {
            if let Some(receipt) = entry.receipt.take() {
                receipt.revoke();
            }
        }
        // Release retained record FDs as well; journal files remain authoritative on disk.
        state.entries.clear();
    }
    fn validate_record(&self, entry: &Entry) -> io::Result<()> {
        self.catalog.validate()?;
        let leaf = record_leaf(&entry.record.id)?;
        let named = self.catalog.open_regular(&leaf)?;
        entry.record.record_identity.validate(&named.metadata()?)?;
        entry
            .record
            .record_identity
            .validate(&entry.record_file.metadata()?)?;
        let actual = self.cipher.open(&entry.record_file)?;
        actual.validate(&leaf, &entry.record_file, &self.catalog, &self.incoming)?;
        if actual != entry.record {
            return Err(invalid("Received record changed"));
        }
        Ok(())
    }
    fn sync_parent(&self) -> io::Result<()> {
        self.catalog.validate()?;
        #[cfg(test)]
        self.sync_probe.before(&self.catalog.file)?;
        self.catalog.file.sync_all()
    }
}
impl Drop for ReceivedFileCatalog {
    fn drop(&mut self) {
        let state = self.state.get_mut();
        state.active = false;
        for entry in &mut state.entries {
            if let Some(receipt) = entry.receipt.take() {
                receipt.revoke();
            }
        }
        // Entries/record FDs drop; no journal removal, user copy deletion or incoming scan.
    }
}
fn active(state: &State) -> io::Result<()> {
    if state.active {
        Ok(())
    } else {
        Err(io::Error::new(
            io::ErrorKind::NotConnected,
            "Received catalog is closed",
        ))
    }
}
fn absent() -> io::Error {
    io::Error::new(io::ErrorKind::NotFound, "Received receipt is absent")
}
fn persistence(message: &'static str) -> io::Error {
    io::Error::new(io::ErrorKind::WouldBlock, message)
}

/// Exclusive unpublished record cleanup can unlink only its original held descriptor identity.
struct PendingRecord {
    catalog: Arc<AnchoredDirectory>,
    file: File,
    leaf: String,
    identity: RecordIdentity,
    armed: bool,
}
impl PendingRecord {
    fn create(catalog: Arc<AnchoredDirectory>, id: &str) -> io::Result<Self> {
        let leaf = format!("pending-{id}.tmp");
        let file = File::from(fs::openat(
            &catalog.file,
            leaf.as_str(),
            OFlags::RDWR | OFlags::CREATE | OFlags::EXCL | OFlags::NOFOLLOW | OFlags::CLOEXEC,
            Mode::from_raw_mode(0o600),
        )?);
        let identity = RecordIdentity::of(&file.metadata()?)?;
        Ok(Self {
            catalog,
            file,
            leaf,
            identity,
            armed: true,
        })
    }
}
impl Drop for PendingRecord {
    fn drop(&mut self) {
        if !self.armed {
            return;
        }
        let cleaned = (|| {
            self.catalog.validate()?;
            let named = self.catalog.open_regular(&self.leaf)?;
            self.identity.validate(&named.metadata()?)?;
            self.identity.validate(&self.file.metadata()?)?;
            fs::unlinkat(&self.catalog.file, self.leaf.as_str(), AtFlags::empty())
                .map_err(io::Error::from)
        })();
        if let Err(error) = cleaned {
            tracing::warn!(kind = ?error.kind(), "Unpublished receipt cleanup could not be confirmed");
        }
    }
}

// The only fault seam is the real parent-sync call; tests retain real roots, records and receiver EOF.
#[cfg(test)]
#[derive(Default)]
struct SyncProbe {
    failures: std::sync::atomic::AtomicUsize,
    parents: Mutex<Vec<anchor::RootIdentity>>,
}
#[cfg(test)]
impl SyncProbe {
    fn before(&self, parent: &File) -> io::Result<()> {
        self.parents
            .lock()
            .push(anchor::RootIdentity::of(&parent.metadata()?)?);
        if self
            .failures
            .try_update(
                std::sync::atomic::Ordering::AcqRel,
                std::sync::atomic::Ordering::Acquire,
                |remaining| remaining.checked_sub(1),
            )
            .is_ok()
        {
            return Err(io::Error::other("Injected parent sync failure"));
        }
        Ok(())
    }
}
#[cfg(test)]
mod tests;
