//! Authentic folder receipts share the ordinary local-file ownership capacity.
//! Display paths and wire IDs cannot open a receipt or authorize an export.
use crate::errors::LuminaFfiError;
use parking_lot::Mutex;
use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc,
};

#[cfg(unix)]
use crate::received_file::{LocalReceivedEntry, LOCAL_RECEIVED_FILES};
#[cfg(all(test, unix))]
use crate::{
    received_file::{publish_entry_into, LocalReceivedFiles},
    transport_registry::TransportLease,
};
#[cfg(unix)]
use lumina_core::folder_transfer::{
    Admission, CommittedReceivedFolder, FolderEntryKind, FolderExport,
};

#[cfg(unix)]
pub(crate) struct LocalReceivedFolder {
    pub(crate) name: String,
    pub(crate) receipt: Arc<CommittedReceivedFolder>,
}

#[derive(uniffi::Enum, Clone, Copy, Debug, PartialEq, Eq, serde::Serialize)]
#[serde(rename_all = "snake_case")]
pub enum LuminaReceivedFolderEntryKind {
    Directory,
    File,
}

#[derive(uniffi::Record, Clone, Debug, serde::Serialize)]
pub struct LuminaReceivedFolderManifestEntry {
    pub entry_id: u32,
    pub components: Vec<String>,
    pub kind: LuminaReceivedFolderEntryKind,
    pub size: u64,
}

/// Atomic publication is independent of the final directory durability check.
#[derive(uniffi::Record, Clone, Debug)]
pub struct LuminaReceivedFolderSave {
    pub saved_path: String,
    pub confirmation: crate::types::LuminaFolderConfirmation,
}

/// Entries use the same bounded manifest paging as the authenticated core plan.
#[derive(uniffi::Record, Clone, Debug, serde::Serialize)]
pub struct LuminaReceivedFolderPage {
    pub version: u32,
    pub root_name: String,
    pub total_entries: u32,
    pub total_bytes: u64,
    pub entries: Vec<LuminaReceivedFolderManifestEntry>,
    pub next_cursor: Option<u32>,
}

#[cfg(all(test, unix))]
fn publish_folder_into(
    store: &LocalReceivedFiles,
    transport: &TransportLease,
    expected_generation: u64,
    owner_active: &Mutex<bool>,
    task_active: &Mutex<bool>,
    name: String,
    receipt: Arc<CommittedReceivedFolder>,
) -> Option<String> {
    publish_entry_into(
        store,
        transport,
        expected_generation,
        owner_active,
        task_active,
        LocalReceivedEntry::Folder(Arc::new(LocalReceivedFolder { name, receipt })),
    )
}

#[cfg(unix)]
pub(crate) fn prepare_local_received_folder(
    name: String,
    receipt: Arc<CommittedReceivedFolder>,
) -> Result<crate::received_file::PreparedReceivedEntry, LuminaFfiError> {
    crate::received_file::PreparedReceivedEntry::prepare(LocalReceivedEntry::Folder(Arc::new(
        LocalReceivedFolder { name, receipt },
    )))
}

#[derive(uniffi::Object)]
pub struct ReceivedFolder {
    name: String,
    total_bytes: u64,
    active: Arc<AtomicBool>,
    #[cfg(unix)]
    folder: Arc<LocalReceivedFolder>,
}

impl ReceivedFolder {
    #[cfg(unix)]
    fn from_local(folder: Arc<LocalReceivedFolder>) -> Arc<Self> {
        Arc::new(Self {
            name: folder.name.clone(),
            total_bytes: folder.receipt.manifest().total_bytes,
            active: Arc::new(AtomicBool::new(true)),
            folder,
        })
    }
    fn require_open(&self) -> Result<(), LuminaFfiError> {
        if self.active.load(Ordering::Acquire) {
            Ok(())
        } else {
            Err(LuminaFfiError::NotInitialized)
        }
    }
}

#[uniffi::export]
impl ReceivedFolder {
    pub fn name(&self) -> String {
        self.name.clone()
    }
    pub fn total_bytes(&self) -> u64 {
        self.total_bytes
    }

    /// Returns owned path components; callers never receive a private spool path.
    pub fn manifest_page(&self, cursor: u32) -> Result<LuminaReceivedFolderPage, LuminaFfiError> {
        self.validate()?;
        #[cfg(unix)]
        {
            let page = self
                .folder
                .receipt
                .manifest()
                .page(cursor as usize)
                .map_err(|_| LuminaFfiError::FileTransfer)?;
            let mut result = LuminaReceivedFolderPage {
                version: page.version,
                root_name: page.root_name.to_owned(),
                total_entries: u32::try_from(page.total_entries)
                    .map_err(|_| LuminaFfiError::FileTransfer)?,
                total_bytes: page.total_bytes,
                entries: page
                    .entries
                    .iter()
                    .map(|entry| LuminaReceivedFolderManifestEntry {
                        entry_id: entry.id,
                        components: entry.components.clone(),
                        kind: match entry.kind {
                            FolderEntryKind::Directory => LuminaReceivedFolderEntryKind::Directory,
                            FolderEntryKind::File => LuminaReceivedFolderEntryKind::File,
                        },
                        size: entry.size,
                    })
                    .collect(),
                next_cursor: page
                    .next_cursor
                    .map(u32::try_from)
                    .transpose()
                    .map_err(|_| LuminaFfiError::FileTransfer)?,
            };
            // The public record spells `entry_id` differently from the core page.
            // Bound its actual metadata shape, including the continuation cursor.
            let limit = lumina_core::folder_transfer::MAX_FOLDER_PAGE_BYTES - 1024;
            while serde_json::to_vec(&result)
                .map_err(|_| LuminaFfiError::FileTransfer)?
                .len()
                > limit
            {
                if result.entries.len() <= 1 {
                    return Err(LuminaFfiError::FileTransfer);
                }
                result.entries.pop();
                result.next_cursor = Some(
                    cursor
                        .checked_add(
                            u32::try_from(result.entries.len())
                                .map_err(|_| LuminaFfiError::FileTransfer)?,
                        )
                        .ok_or(LuminaFfiError::FileTransfer)?,
                );
            }
            self.validate()?;
            Ok(result)
        }
        #[cfg(not(unix))]
        {
            let _ = cursor;
            Err(unsupported())
        }
    }

    /// Each entry reader owns its offset; closing a folder view leaves acquired readers independent.
    pub fn open_entry(&self, entry_id: u32) -> Result<Arc<ReceivedFolderEntry>, LuminaFfiError> {
        self.validate()?;
        #[cfg(unix)]
        {
            let entry = self
                .folder
                .receipt
                .manifest()
                .entries
                .iter()
                .find(|entry| entry.id == entry_id && entry.kind == FolderEntryKind::File)
                .ok_or(LuminaFfiError::FileTransfer)?;
            let reader = Arc::new(ReceivedFolderEntry {
                entry_id,
                components: entry.components.clone(),
                size: entry.size,
                cursor: Mutex::new(Some(0)),
                folder: self.folder.clone(),
            });
            self.validate()?;
            Ok(reader)
        }
        #[cfg(not(unix))]
        {
            let _ = entry_id;
            Err(unsupported())
        }
    }

    pub fn validate(&self) -> Result<(), LuminaFfiError> {
        self.require_open()?;
        #[cfg(unix)]
        {
            self.folder
                .receipt
                .validate()
                .map_err(|_| LuminaFfiError::FileTransfer)?;
            self.require_open()
        }
        #[cfg(not(unix))]
        {
            Err(unsupported())
        }
    }

    /// Requests cancellation at the pending save's next admission check and releases this view.
    pub fn release_reader(&self) {
        self.active.store(false, Ordering::Release);
    }

    /// Saves under the user's chosen existing parent with an atomic no-overwrite commit.
    /// Network ownership is no longer required for app-owned completed local data.
    pub fn save_to(
        &self,
        parent_path: String,
        folder_name: String,
    ) -> Result<LuminaReceivedFolderSave, LuminaFfiError> {
        self.validate()?;
        #[cfg(unix)]
        {
            save_folder_into(self, parent_path, folder_name, |export| export)
        }
        #[cfg(not(unix))]
        {
            let _ = (parent_path, folder_name);
            Err(unsupported())
        }
    }
}

/// The production save and real fault fixtures cross this same held-export path.
#[cfg(unix)]
fn save_folder_into(
    folder: &ReceivedFolder,
    parent_path: String,
    folder_name: String,
    configure: impl FnOnce(FolderExport) -> FolderExport,
) -> Result<LuminaReceivedFolderSave, LuminaFfiError> {
    folder.validate()?;
    let active = folder.active.clone();
    let admission: Admission = Arc::new(move || active.load(Ordering::Acquire));
    let export = FolderExport::create(std::path::Path::new(&parent_path), &folder_name)
        .map_err(export_error)?;
    let mut export = configure(export);
    export
        .write_group(folder.folder.receipt.clone(), &admission)
        .map_err(export_error)?;
    let publication = export.publication();
    let expected = std::path::Path::new(&parent_path).join(&folder_name);
    let (saved, confirmation) = match export.commit(&admission) {
        Ok(path) => (path, crate::types::LuminaFolderConfirmation::Confirmed),
        Err(_) if publication.was_published() => (
            expected,
            crate::types::LuminaFolderConfirmation::PublishedUnconfirmed,
        ),
        Err(error) => return Err(export_error(error)),
    };
    // A later cancellation cannot undo the actual atomic publication.
    Ok(LuminaReceivedFolderSave {
        saved_path: saved
            .into_os_string()
            .into_string()
            .map_err(|_| LuminaFfiError::FileTransfer)?,
        confirmation,
    })
}

#[derive(uniffi::Object)]
pub struct ReceivedFolderEntry {
    #[cfg_attr(not(unix), allow(dead_code))]
    entry_id: u32,
    components: Vec<String>,
    size: u64,
    cursor: Mutex<Option<u64>>,
    #[cfg(unix)]
    folder: Arc<LocalReceivedFolder>,
}

#[uniffi::export]
impl ReceivedFolderEntry {
    pub fn components(&self) -> Vec<String> {
        self.components.clone()
    }
    pub fn size(&self) -> u64 {
        self.size
    }
    pub fn read_chunk(&self, max_bytes: u32) -> Result<Vec<u8>, LuminaFfiError> {
        let mut cursor = self.cursor.lock();
        let offset = cursor.as_mut().ok_or(LuminaFfiError::NotInitialized)?;
        #[cfg(unix)]
        {
            let bytes = self
                .folder
                .receipt
                .read_at(self.entry_id, *offset, max_bytes)
                .map_err(|_| LuminaFfiError::FileTransfer)?;
            *offset = offset
                .checked_add(bytes.len() as u64)
                .ok_or(LuminaFfiError::FileTransfer)?;
            Ok(bytes)
        }
        #[cfg(not(unix))]
        {
            let _ = (offset, max_bytes);
            Err(unsupported())
        }
    }
    pub fn validate(&self) -> Result<(), LuminaFfiError> {
        if self.cursor.lock().is_none() {
            return Err(LuminaFfiError::NotInitialized);
        }
        #[cfg(unix)]
        {
            self.folder
                .receipt
                .validate()
                .map_err(|_| LuminaFfiError::FileTransfer)
        }
        #[cfg(not(unix))]
        {
            Err(unsupported())
        }
    }
    pub fn release_reader(&self) {
        self.cursor.lock().take();
    }
}

#[uniffi::export]
pub fn open_local_received_folder(
    completion_token: String,
) -> Result<Arc<ReceivedFolder>, LuminaFfiError> {
    #[cfg(unix)]
    {
        Ok(ReceivedFolder::from_local(
            LOCAL_RECEIVED_FILES.open_folder(&completion_token)?,
        ))
    }
    #[cfg(not(unix))]
    {
        let _ = completion_token;
        Err(unsupported())
    }
}

/// Revokes readers and retires only the group's own app-private spool, preserving saved exports.
#[uniffi::export]
pub fn forget_local_received_folder(completion_token: String) -> Result<(), LuminaFfiError> {
    #[cfg(unix)]
    {
        LOCAL_RECEIVED_FILES.forget_folder(&completion_token)
    }
    #[cfg(not(unix))]
    {
        let _ = completion_token;
        Err(unsupported())
    }
}

#[cfg(not(unix))]
fn unsupported() -> LuminaFfiError {
    LuminaFfiError::InvalidInput("Folder downloads are unavailable on this platform.".into())
}

#[cfg(unix)]
fn export_error(error: std::io::Error) -> LuminaFfiError {
    match error.kind() {
        std::io::ErrorKind::AlreadyExists => LuminaFfiError::InvalidInput(
            "A folder with this name already exists. Choose another name or folder.".into(),
        ),
        std::io::ErrorKind::Unsupported => {
            LuminaFfiError::InvalidInput("Saving folders is unavailable on this platform.".into())
        }
        _ => LuminaFfiError::FileTransfer,
    }
}

#[cfg(all(test, unix))]
mod tests;
