//! Completed downloads are local app data, independent of the network session.
//! Tokens authorize authentic retained descriptors; paths and wire transfer IDs never do.
use crate::{errors::LuminaFfiError, transport_registry::TransportLease};
use lumina_core::file_transfer::CommittedReceivedFile;
use parking_lot::Mutex;
use std::collections::VecDeque;
use std::sync::{Arc, LazyLock};

const RETAINED_LOCAL_FILES: usize = 64;
const TOKEN_PREFIX: &str = "received-";
const TOKEN_LENGTH: usize = TOKEN_PREFIX.len() + 64;

pub(crate) struct LocalReceivedFile {
    // The user-visible wire name is deliberately independent of the storage filename.
    name: String,
    receipt: Arc<CommittedReceivedFile>,
}

#[cfg(unix)]
pub(crate) struct DurableReceivedFile {
    pub(crate) owner: std::sync::Weak<crate::received_catalog::LocalReceivedCatalog>,
    // The exact live genuine Arc is retained; recovered rows stay lazy until authentic reopen.
    pub(crate) live: Option<Arc<LocalReceivedFile>>,
}

/// Files and folders consume the same bounded local-data ownership capacity.
#[derive(Clone)]
pub(crate) enum LocalReceivedEntry {
    #[cfg(any(test, not(unix)))]
    File(Arc<LocalReceivedFile>),
    #[cfg(unix)]
    Durable(Arc<DurableReceivedFile>),
    #[cfg(unix)]
    Finishing(std::sync::Weak<crate::received_catalog::LocalReceivedCatalog>),
    #[cfg(unix)]
    Folder(Arc<crate::received_folder::LocalReceivedFolder>),
}
impl LocalReceivedEntry {
    fn validate(&self) -> Result<(), LuminaFfiError> {
        match self {
            #[cfg(any(test, not(unix)))]
            Self::File(file) => file.receipt.validate(),
            #[cfg(unix)]
            Self::Durable(file) => match &file.live {
                Some(file) => file.receipt.validate(),
                None => {
                    return Err(LuminaFfiError::InvalidInput(
                        "Received file must be reopened through its catalog.".into(),
                    ));
                }
            },
            #[cfg(unix)]
            Self::Finishing(_) => {
                return Err(LuminaFfiError::InvalidInput(
                    "This download is still finishing.".into(),
                ));
            }
            #[cfg(unix)]
            Self::Folder(folder) => folder.receipt.validate(),
        }
        .map_err(|_| LuminaFfiError::FileTransfer)
    }
    fn revoke(&self) -> Result<(), LuminaFfiError> {
        match self {
            #[cfg(any(test, not(unix)))]
            Self::File(file) => {
                file.receipt.revoke();
                Ok(())
            }
            #[cfg(unix)]
            Self::Durable(file) => {
                if let Some(live) = &file.live {
                    live.receipt.revoke();
                }
                Ok(())
            }
            #[cfg(unix)]
            Self::Finishing(_) => Ok(()),
            #[cfg(unix)]
            Self::Folder(folder) => folder.receipt.revoke().map_err(|_| {
                LuminaFfiError::InvalidInput(
                    "Folder access was retired, but temporary data cleanup could not be confirmed"
                        .into(),
                )
            }),
        }
    }
    fn kind(&self) -> LocalReceivedKind {
        match self {
            #[cfg(any(test, not(unix)))]
            Self::File(_) => LocalReceivedKind::File,
            #[cfg(unix)]
            Self::Durable(_) | Self::Finishing(_) => LocalReceivedKind::File,
            #[cfg(unix)]
            Self::Folder(_) => LocalReceivedKind::Folder,
        }
    }
}
#[derive(Clone, Copy, PartialEq, Eq)]
enum LocalReceivedKind {
    File,
    #[cfg(unix)]
    Folder,
}
#[derive(Default)]
pub(crate) struct LocalReceivedFiles {
    files: Mutex<VecDeque<(String, LocalReceivedEntry)>>,
}
impl LocalReceivedFiles {
    /// Memory-only publication. Validation, randomness and FD retirement happen outside this lock.
    fn insert(
        &self,
        token: String,
        entry: LocalReceivedEntry,
    ) -> Option<Option<LocalReceivedEntry>> {
        let mut files = self.files.lock();
        if files.iter().any(|(existing, _)| existing == &token) {
            return None;
        }
        let evicted = if files.len() >= RETAINED_LOCAL_FILES {
            let index = files.iter().position(|(_, entry)| {
                #[cfg(unix)]
                {
                    !matches!(
                        entry,
                        LocalReceivedEntry::Durable(_) | LocalReceivedEntry::Finishing(_)
                    )
                }
                #[cfg(not(unix))]
                {
                    let _ = entry;
                    true
                }
            })?;
            files.remove(index).map(|(_, entry)| entry)
        } else {
            None
        };
        files.push_back((token, entry));
        Some(evicted)
    }
    fn lookup(&self, token: &str) -> Result<LocalReceivedEntry, LuminaFfiError> {
        if !valid_token(token) {
            return Err(LuminaFfiError::FileTransfer);
        }
        self.files
            .lock()
            .iter()
            .find(|(existing, _)| existing == token)
            .map(|(_, entry)| entry.clone())
            .ok_or(LuminaFfiError::FileTransfer)
    }
    pub(crate) fn open(&self, token: &str) -> Result<Arc<ReceivedFile>, LuminaFfiError> {
        match self.lookup(token)? {
            #[cfg(any(test, not(unix)))]
            LocalReceivedEntry::File(file) => {
                // Preserve the exact live owner; no registry lock is held during validation.
                file.receipt.validate().map_err(|_| {
                    LuminaFfiError::InvalidInput(
                        "Received file is currently unavailable. Try again.".into(),
                    )
                })?;
                Ok(Arc::new(ReceivedFile {
                    file,
                    cursor: Mutex::new(Some(0)),
                }))
            }
            #[cfg(unix)]
            LocalReceivedEntry::Durable(file) => {
                let owner = file.owner.upgrade().ok_or_else(|| {
                    LuminaFfiError::InvalidInput("Received files are closed.".into())
                })?;
                owner.open_file(token.into())
            }
            #[cfg(unix)]
            LocalReceivedEntry::Finishing(_) => Err(LuminaFfiError::InvalidInput(
                "This download is still finishing.".into(),
            )),
            #[cfg(unix)]
            LocalReceivedEntry::Folder(_) => Err(LuminaFfiError::FileTransfer),
        }
    }

    #[cfg(unix)]
    pub(crate) fn open_folder(
        &self,
        token: &str,
    ) -> Result<Arc<crate::received_folder::LocalReceivedFolder>, LuminaFfiError> {
        let LocalReceivedEntry::Folder(folder) = self.lookup(token)? else {
            return Err(LuminaFfiError::FileTransfer);
        };
        // An authenticated retained receipt is not absent when its storage
        // fails validation. Preserve its token for a later authentic retry.
        folder.receipt.validate().map_err(|_| {
            LuminaFfiError::InvalidInput(
                "Received folder is currently unavailable. Try again.".into(),
            )
        })?;
        Ok(folder)
    }
    fn forget_kind(&self, token: &str, kind: LocalReceivedKind) -> Result<(), LuminaFfiError> {
        if !valid_token(token) {
            return Err(LuminaFfiError::FileTransfer);
        }
        #[cfg(unix)]
        if kind == LocalReceivedKind::File {
            match self.lookup(token)? {
                LocalReceivedEntry::Durable(file) => {
                    return file
                        .owner
                        .upgrade()
                        .ok_or_else(|| {
                            LuminaFfiError::InvalidInput("Received files are closed.".into())
                        })?
                        .forget_file(token.into());
                }
                LocalReceivedEntry::Finishing(_) => {
                    return Err(LuminaFfiError::InvalidInput(
                        "This download is still finishing.".into(),
                    ));
                }
                _ => {}
            }
        }
        let retired = {
            let mut files = self.files.lock();
            let index = files
                .iter()
                .position(|(existing, entry)| existing == token && entry.kind() == kind)
                .ok_or(LuminaFfiError::FileTransfer)?;
            files
                .remove(index)
                .map(|(_, entry)| entry)
                .ok_or(LuminaFfiError::FileTransfer)?
        };
        // Removal/revocation still takes effect when private spool cleanup cannot be confirmed.
        retired.revoke()
    }
    pub(crate) fn forget(&self, token: &str) -> Result<(), LuminaFfiError> {
        self.forget_kind(token, LocalReceivedKind::File)
    }
    #[cfg(unix)]
    pub(crate) fn forget_folder(&self, token: &str) -> Result<(), LuminaFfiError> {
        self.forget_kind(token, LocalReceivedKind::Folder)
    }
    #[cfg(unix)]
    pub(crate) fn install_catalog(
        &self,
        owner: &Arc<crate::received_catalog::LocalReceivedCatalog>,
        tokens: &[String],
    ) -> Result<(), LuminaFfiError> {
        let prepared: Vec<_> = tokens
            .iter()
            .map(|token| {
                (
                    token.clone(),
                    LocalReceivedEntry::Durable(Arc::new(DurableReceivedFile {
                        owner: Arc::downgrade(owner),
                        live: None,
                    })),
                )
            })
            .collect();
        let mut files = self.files.lock();
        if files.len() + prepared.len() > RETAINED_LOCAL_FILES
            || prepared
                .iter()
                .any(|(token, _)| files.iter().any(|(existing, _)| token == existing))
        {
            return Err(history_full());
        }
        files.extend(prepared);
        Ok(())
    }
    #[cfg(unix)]
    pub(crate) fn reserve_finishing(
        &self,
        owner: &Arc<crate::received_catalog::LocalReceivedCatalog>,
        token: &str,
    ) -> Result<(), LuminaFfiError> {
        let mut files = self.files.lock();
        if let Some((_, entry)) = files.iter().find(|(existing, _)| existing == token) {
            return if matches!(entry, LocalReceivedEntry::Finishing(existing) if existing.ptr_eq(&Arc::downgrade(owner)))
            {
                Ok(())
            } else {
                Err(history_full())
            };
        }
        if files.len() >= RETAINED_LOCAL_FILES {
            return Err(history_full());
        }
        files.push_back((
            token.into(),
            LocalReceivedEntry::Finishing(Arc::downgrade(owner)),
        ));
        Ok(())
    }
    #[cfg(unix)]
    pub(crate) fn publish_finished(
        &self,
        owner: &Arc<crate::received_catalog::LocalReceivedCatalog>,
        token: &str,
        name: String,
        receipt: Arc<CommittedReceivedFile>,
    ) -> Result<(), LuminaFfiError> {
        let prepared = LocalReceivedEntry::Durable(Arc::new(DurableReceivedFile {
            owner: Arc::downgrade(owner),
            live: Some(Arc::new(LocalReceivedFile { name, receipt })),
        }));
        let mut files = self.files.lock();
        let entry = files
            .iter_mut()
            .find(|(existing, _)| existing == token)
            .ok_or_else(history_full)?;
        if !matches!(&entry.1, LocalReceivedEntry::Finishing(existing) if existing.ptr_eq(&Arc::downgrade(owner)))
        {
            return Err(history_full());
        }
        entry.1 = prepared;
        Ok(())
    }
    #[cfg(unix)]
    pub(crate) fn retire_catalog_token(&self, token: &str) {
        let retired = {
            let mut files = self.files.lock();
            files
                .iter()
                .position(|(existing, entry)| {
                    existing == token
                        && matches!(
                            entry,
                            LocalReceivedEntry::Durable(_) | LocalReceivedEntry::Finishing(_)
                        )
                })
                .and_then(|index| files.remove(index))
                .map(|(_, entry)| entry)
        };
        if let Some(retired) = retired {
            let _ = retired.revoke();
        }
    }
    #[cfg(unix)]
    pub(crate) fn retire_catalog(&self, owner: &crate::received_catalog::LocalReceivedCatalog) {
        let retired = {
            let mut files = self.files.lock();
            let mut retired = Vec::new();
            let mut index = 0;
            while index < files.len() {
                let owns = match &files[index].1 {
                    LocalReceivedEntry::Durable(file) => std::ptr::eq(file.owner.as_ptr(), owner),
                    LocalReceivedEntry::Finishing(existing) => {
                        std::ptr::eq(existing.as_ptr(), owner)
                    }
                    _ => false,
                };
                if owns {
                    if let Some((_, entry)) = files.remove(index) {
                        retired.push(entry);
                    }
                } else {
                    index += 1;
                }
            }
            retired
        };
        for entry in retired {
            let _ = entry.revoke();
        }
    }
    #[cfg(test)]
    pub(crate) fn retained_count(&self) -> usize {
        self.files.lock().len()
    }
}
impl Drop for LocalReceivedFiles {
    fn drop(&mut self) {
        for (_, entry) in self.files.get_mut().drain(..) {
            if entry.revoke().is_err() {
                tracing::warn!("Local received-data cleanup could not be confirmed");
            }
        }
    }
}
pub(crate) static LOCAL_RECEIVED_FILES: LazyLock<LocalReceivedFiles> =
    LazyLock::new(LocalReceivedFiles::default);

#[cfg(unix)]
fn history_full() -> LuminaFfiError {
    LuminaFfiError::InvalidInput(
        "Received history is full. Save files and remove them from history, then retry finishing."
            .into(),
    )
}

fn valid_token(token: &str) -> bool {
    token.len() == TOKEN_LENGTH
        && token.starts_with(TOKEN_PREFIX)
        && token[TOKEN_PREFIX.len()..]
            .bytes()
            .all(|byte| byte.is_ascii_hexdigit())
}
pub(crate) fn completion_token() -> Result<String, LuminaFfiError> {
    let random = lumina_crypto::random_session_salt().map_err(|_| LuminaFfiError::FileTransfer)?;
    let mut token = String::with_capacity(TOKEN_LENGTH);
    token.push_str(TOKEN_PREFIX);
    const HEX: &[u8; 16] = b"0123456789abcdef";
    for byte in random {
        token.push(HEX[usize::from(byte >> 4)] as char);
        token.push(HEX[usize::from(byte & 0x0f)] as char);
    }
    Ok(token)
}

/// Moves one real committed receipt into app ownership only while its receiving owner is live.
/// Retirement takes the same memory gates, so it either precedes publication or follows it.
/// A successfully published completion survives later session close; unpublished receipts do not.
#[cfg(any(test, not(unix)))]
pub(crate) fn publish_local_received_file(
    transport: &TransportLease,
    owner_active: &Mutex<bool>,
    task_active: &Mutex<bool>,
    name: String,
    receipt: Arc<CommittedReceivedFile>,
) -> Option<String> {
    publish_into(
        &LOCAL_RECEIVED_FILES,
        transport,
        owner_active,
        task_active,
        name,
        receipt,
    )
}
#[cfg(any(test, not(unix)))]
pub(crate) fn publish_into(
    store: &LocalReceivedFiles,
    transport: &TransportLease,
    owner_active: &Mutex<bool>,
    task_active: &Mutex<bool>,
    name: String,
    receipt: Arc<CommittedReceivedFile>,
) -> Option<String> {
    publish_entry_into(
        store,
        transport,
        transport.generation(),
        owner_active,
        task_active,
        LocalReceivedEntry::File(Arc::new(LocalReceivedFile { name, receipt })),
    )
}

/// The exact captured lease generation and retirement gates authorize memory publication.
/// Validation and receipt retirement perform filesystem work only outside all gates.
#[cfg(any(test, not(unix)))]
pub(crate) fn publish_entry_into(
    store: &LocalReceivedFiles,
    transport: &TransportLease,
    expected_generation: u64,
    owner_active: &Mutex<bool>,
    task_active: &Mutex<bool>,
    entry: LocalReceivedEntry,
) -> Option<String> {
    let prepared = (|| {
        if transport.generation() != expected_generation {
            return None;
        }
        entry.validate().ok()?;
        completion_token().ok()
    })();
    let Some(token) = prepared else {
        if entry.revoke().is_err() {
            tracing::warn!("Unpublished local received-data cleanup could not be confirmed");
        }
        return None;
    };
    let published = {
        let owner = owner_active.lock();
        let task = task_active.lock();
        if !*owner || !*task {
            None
        } else {
            transport
                .publish_if_active(|| store.insert(token.clone(), entry.clone()))
                .flatten()
        }
    };
    match published {
        Some(evicted) => {
            if let Some(evicted) = evicted
                && evicted.revoke().is_err()
            {
                tracing::warn!("Evicted local received-data cleanup could not be confirmed");
            }
            Some(token)
        }
        None => {
            if entry.revoke().is_err() {
                tracing::warn!("Unpublished local received-data cleanup could not be confirmed");
            }
            None
        }
    }
}

/// Prepared outside task/owner/registry locks. Only authentic local receipts
/// can construct this private type; display paths and wire IDs never can.
pub(crate) struct PreparedReceivedEntry {
    token: String,
    entry: LocalReceivedEntry,
}
pub(crate) struct ReceivedEntryPublication {
    pub(crate) token: Option<String>,
    retired: Vec<LocalReceivedEntry>,
}
impl PreparedReceivedEntry {
    pub(crate) fn prepare(entry: LocalReceivedEntry) -> Result<Self, LuminaFfiError> {
        entry.validate()?;
        Ok(Self {
            token: completion_token()?,
            entry,
        })
    }
    pub(crate) fn discard(self) -> Result<(), LuminaFfiError> {
        self.entry.revoke()
    }
    /// Only memory gates are taken here. The returned retirement must run after
    /// the caller releases its task record; no descriptor operation occurs here.
    pub(crate) fn publish(
        self,
        transport: &TransportLease,
        owner: &Mutex<bool>,
        task: &Mutex<bool>,
    ) -> ReceivedEntryPublication {
        let published = {
            let owner = owner.lock();
            let task = task.lock();
            if !*owner || !*task {
                None
            } else {
                transport
                    .publish_if_active(|| {
                        LOCAL_RECEIVED_FILES.insert(self.token.clone(), self.entry.clone())
                    })
                    .flatten()
            }
        };
        match published {
            Some(retired) => ReceivedEntryPublication {
                token: Some(self.token),
                retired: retired.into_iter().collect(),
            },
            None => ReceivedEntryPublication {
                token: None,
                retired: vec![self.entry],
            },
        }
    }
}
impl ReceivedEntryPublication {
    pub(crate) fn retire(self) -> Result<(), LuminaFfiError> {
        let mut result = Ok(());
        for entry in self.retired {
            let retired = entry.revoke();
            if result.is_ok() {
                result = retired;
            }
        }
        result
    }
}

#[derive(uniffi::Object)]
pub struct ReceivedFile {
    file: Arc<LocalReceivedFile>,
    cursor: Mutex<Option<u64>>,
}
impl ReceivedFile {
    /// Construct only from a genuine native completion or authenticated catalog reopen.
    /// This performs descriptor validation outside every registry/publication gate.
    pub(crate) fn from_authentic_receipt(
        name: String,
        receipt: Arc<CommittedReceivedFile>,
    ) -> Result<Arc<Self>, LuminaFfiError> {
        receipt.validate().map_err(|_| {
            LuminaFfiError::InvalidInput(
                "Received file is currently unavailable. Try again.".into(),
            )
        })?;
        Ok(Arc::new(Self {
            file: Arc::new(LocalReceivedFile { name, receipt }),
            cursor: Mutex::new(Some(0)),
        }))
    }
}

#[uniffi::export]
impl ReceivedFile {
    pub fn name(&self) -> String {
        self.file.name.clone()
    }
    pub fn size(&self) -> u64 {
        self.file.receipt.size()
    }
    /// Sequential bounded reads; each reader has its own offset, not a shared FD cursor.
    pub fn read_chunk(&self, max_bytes: u32) -> Result<Vec<u8>, LuminaFfiError> {
        let mut cursor = self.cursor.lock();
        let offset = cursor.as_mut().ok_or(LuminaFfiError::NotInitialized)?;
        let bytes = self
            .file
            .receipt
            .read_at(*offset, max_bytes)
            .map_err(|_| LuminaFfiError::FileTransfer)?;
        *offset += bytes.len() as u64;
        Ok(bytes)
    }
    /// Consumers validate again after copying and before handing off the completed snapshot.
    pub fn validate(&self) -> Result<(), LuminaFfiError> {
        if self.cursor.lock().is_none() {
            return Err(LuminaFfiError::NotInitialized);
        }
        self.file
            .receipt
            .validate()
            .map_err(|_| LuminaFfiError::FileTransfer)
    }
    pub fn release_reader(&self) {
        self.cursor.lock().take();
    }
}

/// Opens app-owned local data even when its original remote computer is disconnected.
#[uniffi::export]
pub fn open_local_received_file(
    completion_token: String,
) -> Result<Arc<ReceivedFile>, LuminaFfiError> {
    #[cfg(unix)]
    if let Some(owner) = crate::received_catalog::active_catalog_for_token(&completion_token) {
        return owner.open_file(completion_token);
    }
    LOCAL_RECEIVED_FILES.open(&completion_token)
}
/// Dismisses this local capability and invalidates acquired readers, without deleting the file.
#[uniffi::export]
pub fn forget_local_received_file(completion_token: String) -> Result<(), LuminaFfiError> {
    #[cfg(unix)]
    if let Some(owner) = crate::received_catalog::active_catalog_for_token(&completion_token) {
        return owner.forget_file(completion_token);
    }
    LOCAL_RECEIVED_FILES.forget(&completion_token)
}

#[cfg(all(test, unix))]
mod tests {
    use super::*;
    use crate::{
        engine::{ENGINE, SessionLease},
        session_api::NativeViewerSession,
        transport_registry::{NativeTransportKind, TransportRegistry},
        types::{LuminaFileTransfer, LuminaFileTransferDirection, LuminaFileTransferState},
    };
    use lumina_core::{control::FileStartPayload, file_transfer::FileTransferReceiver};
    use std::path::{Path, PathBuf};
    use std::sync::atomic::{AtomicU64, Ordering};
    static NEXT: AtomicU64 = AtomicU64::new(1);
    struct Directory(PathBuf);
    impl Directory {
        fn new() -> Self {
            let path = std::env::temp_dir().join(format!(
                "lumina-local-received-{}-{}",
                std::process::id(),
                NEXT.fetch_add(1, Ordering::Relaxed)
            ));
            std::fs::create_dir_all(&path).unwrap();
            Self(path)
        }
    }
    impl Drop for Directory {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }
    fn authentic_file(
        root: &Path,
        id: &str,
        name: &str,
        bytes: &[u8],
    ) -> Arc<CommittedReceivedFile> {
        let mut receiver = FileTransferReceiver::default();
        let start = FileStartPayload {
            transfer_id: id.into(),
            file_name: name.into(),
            total_bytes: bytes.len() as u64,
            direction: "download".into(),
            remote_path: None,
        };
        assert_eq!(
            receiver.start(&start, Some(root)).state,
            lumina_core::control::FileTransferState::Accepted
        );
        assert_eq!(
            receiver.chunk(id, 0, true, bytes).state,
            lumina_core::control::FileTransferState::Completed
        );
        receiver.take_committed_file(id).unwrap()
    }
    fn transport() -> (TransportRegistry, TransportLease) {
        let mut registry = TransportRegistry::default();
        let lease = registry
            .open(SessionLease::new(501), NativeTransportKind::Quic)
            .unwrap();
        (registry, lease)
    }
    struct NativeDownloads {
        original: PathBuf,
        tokens: Vec<String>,
        incoming: PathBuf,
        journal: PathBuf,
        catalog: Arc<crate::received_catalog::LocalReceivedCatalog>,
    }
    struct ActualCompletion {
        id: String,
        completed: std::sync::mpsc::Sender<String>,
    }
    impl crate::types::FileTransferCallback for ActualCompletion {
        fn on_transfers_changed(&self, transfers: Vec<LuminaFileTransfer>) {
            if let Some(token) = transfers
                .iter()
                .find(|transfer| {
                    transfer.transfer_id == self.id
                        && transfer.state == LuminaFileTransferState::Completed
                })
                .and_then(|transfer| transfer.received_file_token.clone())
            {
                let _ = self.completed.send(token);
            }
        }
    }
    impl NativeDownloads {
        fn new(incoming: &Path) -> Self {
            use std::os::unix::fs::PermissionsExt;
            std::fs::create_dir_all(incoming).unwrap();
            std::fs::set_permissions(incoming, std::fs::Permissions::from_mode(0o700)).unwrap();
            let incoming = incoming.canonicalize().unwrap();
            let journal = incoming.parent().unwrap().join(format!(
                "lumina-native-receipts-{}-{}",
                std::process::id(),
                NEXT.fetch_add(1, Ordering::Relaxed)
            ));
            std::fs::create_dir(&journal).unwrap();
            std::fs::set_permissions(&journal, std::fs::Permissions::from_mode(0o700)).unwrap();
            let catalog = crate::received_catalog::open_local_received_catalog(
                journal.to_str().unwrap().into(),
                incoming.to_str().unwrap().into(),
                vec![0x3d; 32],
            )
            .unwrap();
            crate::received_catalog::activate_local_received_catalog(catalog.clone()).unwrap();
            Self {
                original: lumina_core::file_transfer::incoming_directory().unwrap(),
                tokens: Vec::new(),
                incoming,
                journal,
                catalog,
            }
        }
        fn commit(
            &mut self,
            viewer: &NativeViewerSession,
            root: &Path,
            id: &str,
            name: &str,
            bytes: &[u8],
        ) -> String {
            assert_eq!(
                root.canonicalize().unwrap(),
                self.incoming,
                "An active catalog has one fixed app incoming root"
            );
            lumina_core::file_transfer::set_incoming_directory(&self.incoming).unwrap();
            let (tasks, transport) = {
                let mut registry = ENGINE.lock();
                let lease = registry.session_by_generation(viewer.generation()).unwrap();
                registry
                    .with_session_mut(&lease, |state| {
                        let transport = state
                            .transport_lease(NativeTransportKind::Quic)
                            .unwrap_or_else(|| {
                                state
                                    .install_transport(&lease, NativeTransportKind::Quic)
                                    .unwrap()
                            });
                        (state.file_tasks.clone(), transport)
                    })
                    .unwrap()
            };
            let (completed, actual_completion) = std::sync::mpsc::channel();
            tasks.set_callback(Arc::new(ActualCompletion {
                id: id.into(),
                completed,
            }));
            tasks
                .admit(
                    LuminaFileTransfer {
                        item_kind: crate::types::LuminaTransferItemKind::File,
                        folder_confirmation: None,
                        received_folder_token: None,
                        transfer_id: id.into(),
                        bytes_transferred: 0,
                        total_bytes: 0,
                        state: LuminaFileTransferState::Pending,
                        error: None,
                        file_name: name.into(),
                        direction: LuminaFileTransferDirection::Download,
                        can_cancel: true,
                        received_file_token: None,
                    },
                    transport.clone(),
                    false,
                )
                .unwrap();
            let start = FileStartPayload {
                transfer_id: id.into(),
                file_name: name.into(),
                total_bytes: bytes.len() as u64,
                direction: "download".into(),
                remote_path: None,
            };
            assert_eq!(
                tasks.receive_start(&transport, &start).state,
                lumina_core::control::FileTransferState::Accepted
            );
            assert_eq!(
                tasks.receive_chunk(&transport, id, 0, true, bytes).state,
                lumina_core::control::FileTransferState::Completed
            );
            let token = actual_completion
                .recv_timeout(std::time::Duration::from_secs(1))
                .expect("Genuine async native finishing must report actual Completed + token");
            let record = viewer
                .file_transfers()
                .unwrap()
                .into_iter()
                .find(|record| record.transfer_id == id)
                .unwrap();
            assert_eq!(record.state, LuminaFileTransferState::Completed);
            assert_eq!(record.received_file_token.as_deref(), Some(token.as_str()));
            assert!(!record.can_cancel);
            self.tokens.push(token.clone());
            token
        }
    }
    impl Drop for NativeDownloads {
        fn drop(&mut self) {
            for token in &self.tokens {
                let _ = forget_local_received_file(token.clone());
            }
            // Always join the actual app-owned IO worker before restoring global config or deleting scratch.
            let closed = self.catalog.shutdown();
            lumina_core::file_transfer::set_incoming_directory(&self.original).unwrap();
            if closed.is_ok() {
                let _ = std::fs::remove_dir_all(&self.journal);
            } else {
                eprintln!(
                    "Retaining uncertain native receipt journal at {}",
                    self.journal.display()
                );
            }
            assert!(
                closed.is_ok(),
                "The genuine native catalog worker must actually join"
            );
        }
    }
    #[test]
    fn same_wire_id_produces_distinct_app_tokens_and_friendly_names_with_offline_readers() {
        let _serial = crate::engine::lock_engine_tests();
        let root = Directory::new();
        let mut downloads = NativeDownloads::new(&root.0.join("incoming"));
        let first =
            NativeViewerSession::open("local-received-first".into(), None, "{}".into()).unwrap();
        let second =
            NativeViewerSession::open("local-received-second".into(), None, "{}".into()).unwrap();
        let a = downloads.commit(
            &first,
            &root.0.join("incoming"),
            "same-wire-id",
            "Résumé 🌿 notes.txt",
            b"data",
        );
        let b = downloads.commit(
            &second,
            &root.0.join("incoming"),
            "same-wire-id",
            "Other notes.txt",
            b"other",
        );
        let empty = downloads.commit(
            &first,
            &root.0.join("incoming"),
            "empty-file",
            "Empty notes.txt",
            b"",
        );
        assert_eq!(a.len(), TOKEN_LENGTH);
        assert!(valid_token(&a));
        assert_ne!(a, b);
        let before_disconnect = open_local_received_file(a.clone()).unwrap();
        assert_eq!(before_disconnect.name(), "Résumé 🌿 notes.txt");
        assert_eq!(before_disconnect.size(), 4);
        assert_eq!(before_disconnect.read_chunk(2).unwrap(), b"da");
        first.disconnect().unwrap();
        second.disconnect().unwrap();
        assert_eq!(before_disconnect.read_chunk(2).unwrap(), b"ta");
        before_disconnect.validate().unwrap();
        let empty_reader = open_local_received_file(empty).unwrap();
        assert_eq!(empty_reader.name(), "Empty notes.txt");
        assert_eq!(empty_reader.size(), 0);
        assert!(empty_reader.read_chunk(65_536).unwrap().is_empty());
        empty_reader.validate().unwrap();
        let offline = open_local_received_file(a.clone()).unwrap();
        let independent = open_local_received_file(a.clone()).unwrap();
        assert_eq!(offline.read_chunk(1).unwrap(), b"d");
        assert_eq!(independent.read_chunk(4).unwrap(), b"data");
        assert_eq!(offline.read_chunk(3).unwrap(), b"ata");
        assert_eq!(
            open_local_received_file(b.clone()).unwrap().name(),
            "Other notes.txt"
        );
        assert_eq!(
            open_local_received_file(b.clone())
                .unwrap()
                .read_chunk(5)
                .unwrap(),
            b"other"
        );
        independent.release_reader();
        assert!(independent.validate().is_err());
        assert!(offline.read_chunk(65_537).is_err());
        forget_local_received_file(a.clone()).unwrap();
        assert!(before_disconnect.validate().is_err());
        assert!(offline.read_chunk(1).is_err());
        assert!(open_local_received_file(a).is_err());
        assert_eq!(
            open_local_received_file(b).unwrap().read_chunk(5).unwrap(),
            b"other"
        );
    }

    /// The fixture owns this exact directory FD. A failed retirement keeps its
    /// scratch; no incoming-directory scan, forged token or replacement receipt.
    struct OrdinaryReopenDirectory {
        path: PathBuf,
        parent: std::fs::File,
        original: std::fs::Permissions,
        identity: (u64, u64, u32),
        delete_on_drop: bool,
    }
    impl OrdinaryReopenDirectory {
        fn new() -> Self {
            use std::os::unix::fs::{MetadataExt, PermissionsExt};
            let path = std::env::temp_dir().join(format!(
                "lumina-ordinary-reopen-{}-{}",
                std::process::id(),
                NEXT.fetch_add(1, Ordering::Relaxed),
            ));
            std::fs::create_dir(&path).unwrap();
            let path = path.canonicalize().unwrap();
            let parent = std::fs::File::open(&path).unwrap();
            parent
                .set_permissions(std::fs::Permissions::from_mode(0o700))
                .unwrap();
            let metadata = parent.metadata().unwrap();
            let path_metadata = std::fs::symlink_metadata(&path).unwrap();
            assert!(metadata.is_dir() && !path_metadata.file_type().is_symlink());
            assert_eq!(
                (metadata.dev(), metadata.ino()),
                (path_metadata.dev(), path_metadata.ino())
            );
            Self {
                path,
                parent,
                original: metadata.permissions(),
                identity: (metadata.dev(), metadata.ino(), metadata.uid()),
                delete_on_drop: false,
            }
        }
        fn set_mode(&self, mode: u32) -> std::io::Result<()> {
            use std::os::unix::fs::PermissionsExt;
            self.parent
                .set_permissions(std::fs::Permissions::from_mode(mode))
        }
        fn restore(&self) -> std::io::Result<()> {
            use std::os::unix::fs::{MetadataExt, PermissionsExt};
            self.parent.set_permissions(self.original.clone())?;
            let metadata = self.parent.metadata()?;
            let named = std::fs::symlink_metadata(&self.path)?;
            if (metadata.dev(), metadata.ino(), metadata.uid()) != self.identity
                || (named.dev(), named.ino(), named.uid()) != self.identity
                || !metadata.is_dir()
                || named.file_type().is_symlink()
                || metadata.permissions().mode() & 0o777 != 0o700
            {
                return Err(std::io::Error::new(
                    std::io::ErrorKind::InvalidData,
                    "Owned parent identity changed",
                ));
            }
            Ok(())
        }
    }
    impl Drop for OrdinaryReopenDirectory {
        fn drop(&mut self) {
            if self.restore().is_err() || !self.delete_on_drop {
                eprintln!(
                    "Retaining uncertain ordinary receipt fixture at {}",
                    self.path.display()
                );
                return;
            }
            if std::fs::remove_dir_all(&self.path).is_err() {
                eprintln!(
                    "Could not retire owned ordinary receipt fixture at {}",
                    self.path.display()
                );
            }
        }
    }
    fn ordinary_file_fingerprint(
        metadata: &std::fs::Metadata,
    ) -> (u64, u64, u32, u32, u64, i64, i64, i64, i64) {
        use std::os::unix::fs::MetadataExt;
        (
            metadata.dev(),
            metadata.ino(),
            metadata.uid(),
            metadata.mode(),
            metadata.len(),
            metadata.mtime(),
            metadata.mtime_nsec(),
            metadata.ctime(),
            metadata.ctime_nsec(),
        )
    }

    #[test]
    fn genuine_eof_ordinary_reopen_denial_keeps_same_receipt_for_offline_save_retry_and_forget() {
        use std::io::Write;
        use std::os::unix::fs::PermissionsExt;
        use std::panic::{AssertUnwindSafe, catch_unwind};
        let _serial = crate::engine::lock_engine_tests();
        let mut scratch = OrdinaryReopenDirectory::new();
        let mut downloads = NativeDownloads::new(&scratch.path);
        let original_incoming = downloads.original.clone();
        let retained_before = LOCAL_RECEIVED_FILES.retained_count();
        let viewer =
            NativeViewerSession::open("ordinary-reopen-real-eof".into(), None, "{}".into())
                .unwrap();
        let mut disconnected = false;
        let mut readers: Vec<Arc<ReceivedFile>> = Vec::new();
        let mut authentic: Option<Arc<CommittedReceivedFile>> = None;
        let bytes = b"Genuine EOF bytes survive denial, offline retry and Forget.";
        // Exact known default-receiver leaf from the accepted ASCII ID/name;
        // this pathname is only a fingerprint/control witness, never authority.
        let committed_path = scratch.path.join("ordinary-reopen_retry.bin");
        let saved_path = scratch.path.join("saved-copy.bin");
        let scenario = catch_unwind(AssertUnwindSafe(|| {
            let token = downloads.commit(
                &viewer,
                &scratch.path,
                "ordinary-reopen",
                "retry.bin",
                bytes,
            );
            let LocalReceivedEntry::Durable(durable) = LOCAL_RECEIVED_FILES.lookup(&token).unwrap()
            else {
                panic!("Genuine ordinary EOF produced another receipt kind");
            };
            let entry = durable
                .live
                .as_ref()
                .expect("A live completion retains its exact genuine EOF owner");
            authentic = Some(entry.receipt.clone());
            let initial = open_local_received_file(token.clone()).unwrap();
            let same_initial_owner = Arc::ptr_eq(&initial.file.receipt, &entry.receipt);
            readers.push(initial.clone());
            let before =
                ordinary_file_fingerprint(&std::fs::symlink_metadata(&committed_path).unwrap());
            let retained_published = LOCAL_RECEIVED_FILES.retained_count();
            let wrong_kind =
                crate::received_folder::open_local_received_folder(token.clone()).err();
            // No connection/runtime/control workers are fabricated. One real app-owned
            // IO finishing worker consumes the native EOF and is joined by fixture cleanup.
            let no_async_network_owners = {
                let registry = ENGINE.lock();
                let lease = registry.session_by_generation(viewer.generation()).unwrap();
                registry
                    .with_session(&lease, |state| {
                        state.runtime.is_none()
                            && state.quic_connection.is_none()
                            && state.control_stream.is_none()
                    })
                    .unwrap()
            };
            viewer.disconnect().unwrap();
            disconnected = true;
            // Ordinary roots compare dev/inode/type, not private-folder mode.
            // Prove that adding group-read does not invent a new production rule.
            scratch.set_mode(0o750).unwrap();
            let nonprivate_mode_still_valid = entry.receipt.validate().is_ok();
            scratch.restore().unwrap();
            // Deny actual pathname traversal while keeping the committed FD and
            // committed file mtime/ctime unchanged. Require real PermissionDenied.
            scratch.set_mode(0o000).unwrap();
            let denied_parent_mode =
                scratch.parent.metadata().unwrap().permissions().mode() & 0o777;
            let actual_denial = entry.receipt.validate().err().map(|error| error.kind());
            let unavailable = match open_local_received_file(token.clone()) {
                Ok(reader) => {
                    readers.push(reader);
                    None
                }
                Err(error) => Some(error),
            };
            let retained_during_denial = LOCAL_RECEIVED_FILES.retained_count();
            let LocalReceivedEntry::Durable(during) = LOCAL_RECEIVED_FILES.lookup(&token).unwrap()
            else {
                panic!("Retained token changed kind during validation failure");
            };
            let during = during
                .live
                .as_ref()
                .expect("Validation failure must keep the actual live EOF owner");
            let same_denied_owner = Arc::ptr_eq(&entry.receipt, &during.receipt);
            scratch.restore().unwrap();
            let after =
                ordinary_file_fingerprint(&std::fs::symlink_metadata(&committed_path).unwrap());
            let retry = open_local_received_file(token.clone()).unwrap();
            let same_retry_owner = Arc::ptr_eq(&retry.file.receipt, &entry.receipt);
            readers.push(retry.clone());
            let mut saved = std::fs::OpenOptions::new()
                .create_new(true)
                .write(true)
                .open(&saved_path)
                .unwrap();
            loop {
                let chunk = retry.read_chunk(7).unwrap();
                if chunk.is_empty() {
                    break;
                }
                saved.write_all(&chunk).unwrap();
            }
            retry.validate().unwrap();
            saved.sync_all().unwrap();
            drop(saved);
            let saved_bytes = std::fs::read(&saved_path).unwrap();
            // The reader acquired before denial still owns the same authentic FD
            // and its independent cursor; retry never replaces or mints a receipt.
            let held_bytes = initial.read_chunk(65_536).unwrap();
            let held_eof = initial.read_chunk(65_536).unwrap().is_empty();
            initial.validate().unwrap();
            forget_local_received_file(token.clone()).unwrap();
            let absent_open = open_local_received_file(token.clone()).err();
            let absent_forget = forget_local_received_file(token).err();
            let revoked_held_reader = initial.validate().is_err() && retry.validate().is_err();
            let original_bytes = std::fs::read(&committed_path).unwrap();
            (
                same_initial_owner,
                before,
                after,
                retained_published,
                retained_during_denial,
                wrong_kind,
                no_async_network_owners,
                nonprivate_mode_still_valid,
                denied_parent_mode,
                actual_denial,
                unavailable,
                same_denied_owner,
                same_retry_owner,
                saved_bytes,
                held_bytes,
                held_eof,
                absent_open,
                absent_forget,
                revoked_held_reader,
                original_bytes,
            )
        }));
        // Complete exact ownership retirement before causal assertions. Even a
        // setup/control failure restores through the held FD and retains scratch
        // whenever viewer, token, FD or incoming-directory retirement is uncertain.
        let parent_restored = scratch.restore().is_ok();
        let exact_viewer_closed = if disconnected {
            true
        } else {
            viewer.disconnect().is_ok()
        };
        let known_tokens = downloads.tokens.clone();
        for reader in &readers {
            reader.release_reader();
        }
        readers.clear();
        let downloads_retired = catch_unwind(AssertUnwindSafe(|| drop(downloads))).is_ok();
        let exact_tokens_absent = known_tokens.iter().all(|token| {
            matches!(
                LOCAL_RECEIVED_FILES.lookup(token),
                Err(LuminaFfiError::FileTransfer)
            )
        });
        let exact_receipt_revoked = authentic
            .as_ref()
            .is_none_or(|receipt| !receipt.is_active());
        let exact_registry_owner_gone = ENGINE
            .lock()
            .session_by_generation(viewer.generation())
            .is_none();
        let incoming_restored = lumina_core::file_transfer::incoming_directory()
            .is_ok_and(|path| path == original_incoming);
        let app_count_restored = LOCAL_RECEIVED_FILES.retained_count() == retained_before;
        let retired = parent_restored
            && exact_viewer_closed
            && downloads_retired
            && exact_tokens_absent
            && exact_receipt_revoked
            && exact_registry_owner_gone
            && incoming_restored
            && app_count_restored;
        scratch.delete_on_drop = retired;
        let scratch_path = scratch.path.clone();
        drop(scratch);
        let scratch_removed = std::fs::symlink_metadata(&scratch_path)
            .is_err_and(|error| error.kind() == std::io::ErrorKind::NotFound);
        assert!(
            retired,
            "Exact ordinary receipt fixture retirement is uncertain; retained {}",
            scratch_path.display()
        );
        assert!(
            scratch_removed,
            "Owned retired scratch was not actually removed"
        );
        let (
            same_initial_owner,
            before,
            after,
            retained_published,
            retained_during_denial,
            wrong_kind,
            no_async_network_owners,
            nonprivate_mode_still_valid,
            denied_parent_mode,
            actual_denial,
            unavailable,
            same_denied_owner,
            same_retry_owner,
            saved_bytes,
            held_bytes,
            held_eof,
            absent_open,
            absent_forget,
            revoked_held_reader,
            original_bytes,
        ) = scenario.unwrap();
        assert!(same_initial_owner && same_denied_owner && same_retry_owner);
        assert_eq!(
            before, after,
            "The actual committed file fingerprint must survive reversible parent denial"
        );
        assert_eq!(retained_published, retained_before + 1);
        assert_eq!(retained_during_denial, retained_published);
        assert!(matches!(wrong_kind, Some(LuminaFfiError::FileTransfer)));
        assert!(no_async_network_owners && nonprivate_mode_still_valid);
        assert_eq!(denied_parent_mode, 0);
        assert_eq!(
            actual_denial,
            Some(std::io::ErrorKind::PermissionDenied),
            "This causal control must genuinely deny traversal; no skip or artificial failure"
        );
        assert!(
            matches!(unavailable, Some(LuminaFfiError::InvalidInput(message)) if !message.is_empty()),
            "An authentic retained receipt is unavailable, not absent"
        );
        assert_eq!(saved_bytes, bytes);
        assert_eq!(held_bytes, bytes);
        assert!(held_eof && revoked_held_reader);
        assert!(matches!(absent_open, Some(LuminaFfiError::FileTransfer)));
        assert!(matches!(absent_forget, Some(LuminaFfiError::FileTransfer)));
        assert_eq!(
            original_bytes, bytes,
            "Forget revokes authority without deleting the completed download"
        );
    }

    #[test]
    fn app_store_bound_and_dismissal_revoke_readers_without_deleting_completed_files() {
        let directory = Directory::new();
        let store = LocalReceivedFiles::default();
        let (_registry, transport) = transport();
        let owner = Mutex::new(true);
        let task = Mutex::new(true);
        let mut first_token = None;
        let mut first_reader = None;
        let mut latest_token = None;
        for index in 0..=RETAINED_LOCAL_FILES {
            let name = format!("file {index}.txt");
            let receipt = authentic_file(&directory.0, &format!("wire-{index}"), &name, b"data");
            let token = publish_into(&store, &transport, &owner, &task, name, receipt).unwrap();
            if index == 0 {
                first_reader = Some(store.open(&token).unwrap());
                first_token = Some(token.clone());
            }
            latest_token = Some(token);
        }
        assert_eq!(store.files.lock().len(), RETAINED_LOCAL_FILES);
        assert!(first_reader.unwrap().read_chunk(4).is_err());
        assert!(store.open(&first_token.unwrap()).is_err());
        let latest = latest_token.unwrap();
        let acquired = store.open(&latest).unwrap();
        store.forget(&latest).unwrap();
        assert!(acquired.validate().is_err());
        assert!(store.open(&latest).is_err());
        assert!(store.open("../../foreign").is_err());
        assert!(
            store
                .open(&format!("{TOKEN_PREFIX}{}", "0".repeat(64)))
                .is_err()
        );
        assert_eq!(
            std::fs::read(directory.0.join("file 0.txt")).unwrap(),
            b"data"
        );
        assert_eq!(
            std::fs::read(directory.0.join(format!("file {RETAINED_LOCAL_FILES}.txt"))).unwrap(),
            b"data"
        );
    }
    #[test]
    fn replaced_and_symlinked_committed_paths_never_redirect_offline_access() {
        let directory = Directory::new();
        let store = LocalReceivedFiles::default();
        let (_registry, transport) = transport();
        let owner = Mutex::new(true);
        let task = Mutex::new(true);
        let receipt = authentic_file(&directory.0, "wire-owned", "owned.txt", b"data");
        let token = publish_into(
            &store,
            &transport,
            &owner,
            &task,
            "owned.txt".into(),
            receipt,
        )
        .unwrap();
        let reader = store.open(&token).unwrap();
        let destination = directory.0.join("owned.txt");
        let original = directory.0.join("kept.txt");
        std::fs::rename(&destination, &original).unwrap();
        std::fs::write(&destination, b"evil").unwrap();
        assert!(store.open(&token).is_err());
        assert!(reader.read_chunk(4).is_err());
        std::fs::remove_file(&destination).unwrap();
        let foreign = directory.0.join("foreign.txt");
        std::fs::write(&foreign, b"foreign").unwrap();
        std::os::unix::fs::symlink(&foreign, &destination).unwrap();
        assert!(reader.validate().is_err());
        store.forget(&token).unwrap();
        assert_eq!(std::fs::read(&original).unwrap(), b"data");
        assert_eq!(std::fs::read(&foreign).unwrap(), b"foreign");
    }
    #[test]
    fn receipt_changed_before_publication_and_closed_transport_never_mint_app_tokens() {
        let directory = Directory::new();
        let store = LocalReceivedFiles::default();
        let (mut registry, transport) = transport();
        let owner = Mutex::new(true);
        let task = Mutex::new(true);
        let replaced = authentic_file(&directory.0, "wire-replaced", "replaced.txt", b"data");
        std::fs::rename(
            directory.0.join("replaced.txt"),
            directory.0.join("kept.txt"),
        )
        .unwrap();
        std::fs::write(directory.0.join("replaced.txt"), b"evil").unwrap();
        assert!(
            publish_into(
                &store,
                &transport,
                &owner,
                &task,
                "replaced.txt".into(),
                replaced.clone()
            )
            .is_none()
        );
        assert!(!replaced.is_active());
        let late = authentic_file(&directory.0, "wire-late", "late.txt", b"data");
        assert!(registry.close(&transport));
        assert!(
            publish_into(
                &store,
                &transport,
                &owner,
                &task,
                "late.txt".into(),
                late.clone()
            )
            .is_none()
        );
        assert!(!late.is_active());
        assert!(store.files.lock().is_empty());
        assert_eq!(
            std::fs::read(directory.0.join("kept.txt")).unwrap(),
            b"data"
        );
        assert_eq!(
            std::fs::read(directory.0.join("replaced.txt")).unwrap(),
            b"evil"
        );
        assert_eq!(
            std::fs::read(directory.0.join("late.txt")).unwrap(),
            b"data"
        );
    }
}
