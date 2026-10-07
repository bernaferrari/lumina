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

/// Files and folders consume the same bounded local-data ownership capacity.
#[derive(Clone)]
pub(crate) enum LocalReceivedEntry {
    File(Arc<LocalReceivedFile>),
    #[cfg(unix)]
    Folder(Arc<crate::received_folder::LocalReceivedFolder>),
}
impl LocalReceivedEntry {
    fn validate(&self) -> Result<(), LuminaFfiError> {
        match self {
            Self::File(file) => file.receipt.validate(),
            #[cfg(unix)]
            Self::Folder(folder) => folder.receipt.validate(),
        }
        .map_err(|_| LuminaFfiError::FileTransfer)
    }
    fn revoke(&self) -> Result<(), LuminaFfiError> {
        match self {
            Self::File(file) => {
                file.receipt.revoke();
                Ok(())
            }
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
            Self::File(_) => LocalReceivedKind::File,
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
        let evicted = (files.len() >= RETAINED_LOCAL_FILES)
            .then(|| files.pop_front().map(|(_, entry)| entry))
            .flatten();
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
        let file = match self.lookup(token)? {
            LocalReceivedEntry::File(file) => file,
            #[cfg(unix)]
            LocalReceivedEntry::Folder(_) => return Err(LuminaFfiError::FileTransfer),
        };
        // Neither the app-data table nor ENGINE is held across filesystem validation.
        file.receipt
            .validate()
            .map_err(|_| LuminaFfiError::FileTransfer)?;
        Ok(Arc::new(ReceivedFile {
            file,
            cursor: Mutex::new(Some(0)),
        }))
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

fn valid_token(token: &str) -> bool {
    token.len() == TOKEN_LENGTH
        && token.starts_with(TOKEN_PREFIX)
        && token[TOKEN_PREFIX.len()..]
            .bytes()
            .all(|byte| byte.is_ascii_hexdigit())
}
fn completion_token() -> Result<String, LuminaFfiError> {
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
            if let Some(evicted) = evicted {
                if evicted.revoke().is_err() {
                    tracing::warn!("Evicted local received-data cleanup could not be confirmed");
                }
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
    LOCAL_RECEIVED_FILES.open(&completion_token)
}
/// Dismisses this local capability and invalidates acquired readers, without deleting the file.
#[uniffi::export]
pub fn forget_local_received_file(completion_token: String) -> Result<(), LuminaFfiError> {
    LOCAL_RECEIVED_FILES.forget(&completion_token)
}

#[cfg(all(test, unix))]
mod tests {
    use super::*;
    use crate::{
        engine::{SessionLease, ENGINE},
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
    }
    impl NativeDownloads {
        fn new() -> Self {
            Self {
                original: lumina_core::file_transfer::incoming_directory().unwrap(),
                tokens: Vec::new(),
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
            lumina_core::file_transfer::set_incoming_directory(root).unwrap();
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
            let token = viewer
                .file_transfers()
                .unwrap()
                .iter()
                .find(|record| record.transfer_id == id)
                .unwrap()
                .received_file_token
                .clone()
                .unwrap();
            self.tokens.push(token.clone());
            token
        }
    }
    impl Drop for NativeDownloads {
        fn drop(&mut self) {
            for token in &self.tokens {
                let _ = forget_local_received_file(token.clone());
            }
            lumina_core::file_transfer::set_incoming_directory(&self.original).unwrap();
        }
    }
    #[test]
    fn same_wire_id_produces_distinct_app_tokens_and_friendly_names_with_offline_readers() {
        let _serial = crate::engine::lock_engine_tests();
        let root = Directory::new();
        let mut downloads = NativeDownloads::new();
        let first =
            NativeViewerSession::open("local-received-first".into(), None, "{}".into()).unwrap();
        let second =
            NativeViewerSession::open("local-received-second".into(), None, "{}".into()).unwrap();
        let a = downloads.commit(
            &first,
            &root.0.join("first"),
            "same-wire-id",
            "Résumé 🌿 notes.txt",
            b"data",
        );
        let b = downloads.commit(
            &second,
            &root.0.join("second"),
            "same-wire-id",
            "Other notes.txt",
            b"other",
        );
        let empty = downloads.commit(
            &first,
            &root.0.join("empty"),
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
        assert!(store
            .open(&format!("{TOKEN_PREFIX}{}", "0".repeat(64)))
            .is_err());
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
        assert!(publish_into(
            &store,
            &transport,
            &owner,
            &task,
            "replaced.txt".into(),
            replaced.clone()
        )
        .is_none());
        assert!(!replaced.is_active());
        let late = authentic_file(&directory.0, "wire-late", "late.txt", b"data");
        assert!(registry.close(&transport));
        assert!(publish_into(
            &store,
            &transport,
            &owner,
            &task,
            "late.txt".into(),
            late.clone()
        )
        .is_none());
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
