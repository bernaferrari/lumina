//! Authenticated app-local receipt recovery, independent of remote viewer initialization.
//! The platform supplies trusted app roots and its existing DeviceKey custody.
use crate::{errors::LuminaFfiError, received_file::ReceivedFile};
#[cfg(unix)]
use lumina_core::file_transfer::CommittedReceivedFile;
#[cfg(unix)]
use lumina_core::file_transfer::{ReceivedFileCatalog, ReceivedFileCatalogEntry};
#[cfg(unix)]
use parking_lot::Mutex;
#[cfg(unix)]
use std::path::Path;
use std::sync::Arc;
#[cfg(unix)]
use std::sync::LazyLock;
#[cfg(unix)]
mod publication;
#[cfg(unix)]
pub(crate) use publication::PublicationReservation;

#[uniffi::export(callback_interface)]
pub trait ReceivedCatalogCallback: Send + Sync {
    fn on_received_files(&self, snapshot: LuminaReceivedCatalogSnapshot);
}

/// Display metadata and a fresh process capability; catalog_id alone cannot open data.
#[derive(uniffi::Record, Clone, Debug, PartialEq, Eq)]
pub struct LuminaReceivedCatalogFile {
    pub completion_token: String,
    pub catalog_id: String,
    pub name: String,
    pub size: u64,
}
/// App-owned finishing status; no network/session owner or storage locator is exposed.
#[derive(uniffi::Record, Clone, Debug, PartialEq, Eq)]
pub struct LuminaReceivedCatalogSnapshot {
    pub revision: u64,
    pub files: Vec<LuminaReceivedCatalogFile>,
    pub pending_count: u32,
    pub retryable_count: u32,
}
#[cfg(unix)]
struct CatalogState {
    catalog: Option<Arc<ReceivedFileCatalog>>,
    records: Vec<LuminaReceivedCatalogFile>,
    callback: Option<Arc<dyn ReceivedCatalogCallback>>,
    revision: u64,
    app_owner: Option<std::sync::Weak<LocalReceivedCatalog>>,
}

/// One app-owned local-data lifetime, never one network/session lifetime.
/// Opening an object creates fresh random capabilities only for authenticated records.
#[derive(uniffi::Object)]
pub struct LocalReceivedCatalog {
    #[cfg(unix)]
    state: Arc<Mutex<CatalogState>>,
    #[cfg(unix)]
    supervisor: publication::PublicationSupervisor,
}
#[cfg(unix)]
impl LocalReceivedCatalog {
    fn from_catalog(catalog: Arc<ReceivedFileCatalog>) -> Result<Self, LuminaFfiError> {
        let records = catalog
            .entries()
            .into_iter()
            .map(Self::metadata)
            .collect::<Result<Vec<_>, _>>()?;
        let state = Arc::new(Mutex::new(CatalogState {
            catalog: Some(catalog),
            records,
            callback: None,
            revision: 0,
            app_owner: None,
        }));
        let supervisor = publication::PublicationSupervisor::start(state.clone())?;
        Ok(Self { state, supervisor })
    }
    fn metadata(
        entry: ReceivedFileCatalogEntry,
    ) -> Result<LuminaReceivedCatalogFile, LuminaFfiError> {
        Ok(LuminaReceivedCatalogFile {
            completion_token: crate::received_file::completion_token()?,
            catalog_id: entry.id,
            name: entry.name,
            size: entry.size,
        })
    }
    /// Only a real completed native receipt can enter this seam. The eventual ordinary
    /// completion supervisor must already own it before invoking catalog IO.
    #[cfg(test)]
    pub(crate) fn commit_receipt(
        &self,
        name: String,
        receipt: Arc<CommittedReceivedFile>,
    ) -> Result<LuminaReceivedCatalogFile, LuminaFfiError> {
        let catalog = self.catalog()?;
        // Never hold the short state gate across digest reads or catalog publication/fsync.
        let entry = catalog.commit(name, receipt).map_err(catalog_failure)?;
        let prepared = Self::metadata(entry)?;
        let mut state = self.state.lock();
        if !state
            .catalog
            .as_ref()
            .is_some_and(|owned| Arc::ptr_eq(owned, &catalog))
        {
            return Err(closed());
        }
        if let Some(existing) = state
            .records
            .iter()
            .find(|existing| existing.catalog_id == prepared.catalog_id)
        {
            return Ok(existing.clone());
        }
        state.records.push(prepared.clone());
        Ok(prepared)
    }
    #[cfg(test)]
    fn catalog(&self) -> Result<Arc<ReceivedFileCatalog>, LuminaFfiError> {
        self.state.lock().catalog.clone().ok_or_else(closed)
    }
    pub(crate) fn reserve_local_download(
        &self,
    ) -> Result<(PublicationReservation, std::path::PathBuf), LuminaFfiError> {
        let catalog = self.state.lock().catalog.clone().ok_or_else(closed)?;
        let incoming = catalog
            .incoming_path()
            .map_err(catalog_failure)?
            .to_path_buf();
        let reservation = self.supervisor.reserve(0)?;
        Ok((reservation, incoming))
    }

    fn resolve(
        &self,
        token: &str,
    ) -> Result<(Arc<ReceivedFileCatalog>, LuminaReceivedCatalogFile), LuminaFfiError> {
        let state = self.state.lock();
        let catalog = state.catalog.clone().ok_or_else(closed)?;
        let record = state
            .records
            .iter()
            .find(|entry| entry.completion_token == token)
            .cloned()
            .ok_or(LuminaFfiError::FileTransfer)?;
        Ok((catalog, record))
    }
}
#[uniffi::export]
impl LocalReceivedCatalog {
    pub fn set_callback(
        &self,
        callback: Box<dyn ReceivedCatalogCallback>,
    ) -> Result<(), LuminaFfiError> {
        #[cfg(unix)]
        {
            let callback: Arc<dyn ReceivedCatalogCallback> = Arc::from(callback);
            let retired_callback = self.supervisor.with_open(|| {
                let mut state = self.state.lock();
                if state.catalog.is_none() {
                    return Err(closed());
                }
                Ok(state.callback.replace(callback))
            })?;
            drop(retired_callback);
            // Delivery is outside work/state gates. A concurrent shutdown retires consumer
            // acceptance; this arbitrary caller is not part of the owned worker join.
            self.supervisor.notify();
            Ok(())
        }
        #[cfg(not(unix))]
        {
            let _ = callback;
            Err(unavailable())
        }
    }
    pub fn snapshot(&self) -> Result<LuminaReceivedCatalogSnapshot, LuminaFfiError> {
        #[cfg(unix)]
        {
            self.supervisor.snapshot().map(|(_, snapshot)| snapshot)
        }
        #[cfg(not(unix))]
        {
            Err(unavailable())
        }
    }
    pub fn pending_count(&self) -> u32 {
        #[cfg(unix)]
        {
            self.supervisor.pending() as u32
        }
        #[cfg(not(unix))]
        {
            0
        }
    }
    pub fn retry_pending(&self) -> Result<(), LuminaFfiError> {
        #[cfg(unix)]
        {
            self.supervisor.retry()
        }
        #[cfg(not(unix))]
        {
            Err(unavailable())
        }
    }
    /// Bounded authenticated metadata only. Data hashing is deferred until Save opens a receipt.
    pub fn files(&self) -> Result<Vec<LuminaReceivedCatalogFile>, LuminaFfiError> {
        #[cfg(unix)]
        {
            let state = self.state.lock();
            if state.catalog.is_none() {
                return Err(closed());
            }
            Ok(state.records.clone())
        }
        #[cfg(not(unix))]
        {
            Err(unavailable())
        }
    }
    /// Only the fresh capability resolves a verified local source. IDs and paths never do.
    pub fn open_file(&self, completion_token: String) -> Result<Arc<ReceivedFile>, LuminaFfiError> {
        #[cfg(unix)]
        {
            let (catalog, metadata) = self.resolve(&completion_token)?;
            let receipt = catalog
                .open_receipt(&metadata.catalog_id)
                .map_err(catalog_failure)?;
            let reader = ReceivedFile::from_authentic_receipt(metadata.name, receipt)?;
            // A racing process close must not expose an apparently live reader.
            let accepted = self
                .state
                .lock()
                .catalog
                .as_ref()
                .is_some_and(|owned| Arc::ptr_eq(owned, &catalog));
            if !accepted {
                reader.release_reader();
                return Err(closed());
            }
            Ok(reader)
        }
        #[cfg(not(unix))]
        {
            let _ = completion_token;
            Err(unavailable())
        }
    }
    /// Explicit user Forget. Original incoming bytes and chosen saved copies stay intact.
    /// Persistence failure keeps the exact token/row and owner available for a durable retry.
    pub fn forget_file(&self, completion_token: String) -> Result<(), LuminaFfiError> {
        #[cfg(unix)]
        {
            let (catalog, metadata) = self.resolve(&completion_token)?;
            catalog
                .forget(&metadata.catalog_id)
                .map_err(catalog_failure)?;
            self.state
                .lock()
                .records
                .retain(|entry| entry.completion_token != completion_token);
            crate::received_file::LOCAL_RECEIVED_FILES.retire_catalog_token(&completion_token);
            let _ = self.supervisor.retry();
            self.supervisor.notify();
            Ok(())
        }
        #[cfg(not(unix))]
        {
            let _ = completion_token;
            Err(unavailable())
        }
    }
    /// Reader-only process shutdown. No journal unlink and no durable Forget.
    /// The production supervisor must first join actual owned publication workers.
    pub fn shutdown(&self) -> Result<(), LuminaFfiError> {
        #[cfg(unix)]
        {
            self.supervisor.begin_close();
            // App callbacks retire before waiting; accepted jobs finish in the genuine IO lane.
            let retired_callback = self.state.lock().callback.take();
            drop(retired_callback);
            let joined = self.supervisor.join();
            let (catalog, retired_callback) = {
                let mut state = self.state.lock();
                state.records.clear();
                (state.catalog.take(), state.callback.take())
            };
            drop(retired_callback);
            if let Some(catalog) = catalog {
                catalog.close_readers();
            }
            crate::received_file::LOCAL_RECEIVED_FILES.retire_catalog(self);
            let retired_owner = {
                let mut active = ACTIVE_CATALOG.lock();
                if active
                    .as_ref()
                    .is_some_and(|owner| std::ptr::eq(Arc::as_ptr(owner), self))
                {
                    active.take()
                } else {
                    None
                }
            };
            drop(retired_owner);
            joined
        }
        #[cfg(not(unix))]
        {
            Ok(())
        }
    }
}
impl Drop for LocalReceivedCatalog {
    fn drop(&mut self) {
        if self.shutdown().is_err() {
            tracing::warn!("Received-file worker stopped without a clean finishing result");
        }
    }
}
#[cfg(unix)]
static ACTIVE_CATALOG: LazyLock<Mutex<Option<Arc<LocalReceivedCatalog>>>> =
    LazyLock::new(|| Mutex::new(None));

/// Exactly one app-owned catalog is attached to ordinary local download admission.
/// This installs only a memory owner; opening/authenticating its disk state happened earlier.
#[uniffi::export]
pub fn activate_local_received_catalog(
    owner: Arc<LocalReceivedCatalog>,
) -> Result<(), LuminaFfiError> {
    #[cfg(unix)]
    {
        let mut active = ACTIVE_CATALOG.lock();
        if active
            .as_ref()
            .is_some_and(|existing| !Arc::ptr_eq(existing, &owner))
        {
            return Err(LuminaFfiError::AlreadyConnected);
        }
        // Work -> state short memory order serializes readiness with begin_close,
        // including the formerly early-returning same-owner activation path.
        owner.supervisor.with_open(|| {
            let mut state = owner.state.lock();
            if state.catalog.is_none() {
                return Err(closed());
            }
            if active.is_some() {
                return Ok(());
            }
            let tokens: Vec<_> = state
                .records
                .iter()
                .map(|entry| entry.completion_token.clone())
                .collect();
            crate::received_file::LOCAL_RECEIVED_FILES.install_catalog(&owner, &tokens)?;
            state.app_owner = Some(Arc::downgrade(&owner));
            *active = Some(owner.clone());
            Ok(())
        })
    }
    #[cfg(not(unix))]
    {
        let _ = owner;
        Err(unavailable())
    }
}
#[cfg(unix)]
pub(crate) fn reserve_download_completion(
    generation: u64,
) -> Result<PublicationReservation, LuminaFfiError> {
    let owner = ACTIVE_CATALOG.lock().clone().ok_or_else(|| LuminaFfiError::InvalidInput("Received files are unavailable. Open Received files and retry recovery before downloading.".into()))?;
    owner.supervisor.reserve(generation)
}
#[cfg(unix)]
pub(crate) fn reserve_local_download()
-> Result<(PublicationReservation, std::path::PathBuf), LuminaFfiError> {
    let owner = ACTIVE_CATALOG.lock().clone().ok_or_else(|| LuminaFfiError::InvalidInput(
        "Received files are unavailable. Open Received files and retry recovery before downloading.".into(),
    ))?;
    owner.reserve_local_download()
}

#[cfg(unix)]
pub(crate) fn active_catalog_for_token(token: &str) -> Option<Arc<LocalReceivedCatalog>> {
    let owner = ACTIVE_CATALOG.lock().clone()?;
    let known = owner
        .state
        .lock()
        .records
        .iter()
        .any(|entry| entry.completion_token == token);
    known.then_some(owner)
}

/// Must be called after RuntimeIdentityGate, independently of any remote initialize/connect.
/// Roots are the platform's existing anchored app directories; never peer/display paths.
#[uniffi::export]
pub fn open_local_received_catalog(
    catalog_root: String,
    incoming_root: String,
    mut device_key: Vec<u8>,
) -> Result<Arc<LocalReceivedCatalog>, LuminaFfiError> {
    #[cfg(unix)]
    {
        let mut key: [u8; 32] = match device_key.as_slice().try_into() {
            Ok(key) => key,
            Err(_) => {
                device_key.fill(0);
                return Err(LuminaFfiError::Crypto);
            }
        };
        device_key.fill(0);
        let result = ReceivedFileCatalog::create_or_open(
            Path::new(&catalog_root),
            Path::new(&incoming_root),
            &key,
        );
        key.fill(0);
        let catalog = Arc::new(result.map_err(catalog_failure)?);
        Ok(Arc::new(LocalReceivedCatalog::from_catalog(catalog)?))
    }
    #[cfg(not(unix))]
    {
        let _ = (catalog_root, incoming_root);
        device_key.fill(0);
        Err(unavailable())
    }
}
#[cfg(unix)]
fn closed() -> LuminaFfiError {
    LuminaFfiError::InvalidInput("Received files are closed. Reopen the app and try again.".into())
}
#[cfg(unix)]
fn catalog_failure(failure: std::io::Error) -> LuminaFfiError {
    // A known authenticated token with changed storage or unconfirmed persistence is
    // retryable, not absent. FileTransfer is reserved for exact unknown capabilities.
    tracing::warn!(kind = ?failure.kind(), "Local received-file catalog operation failed");
    let message = if failure.kind() == std::io::ErrorKind::StorageFull {
        "Received history is full. Save files and remove them from history, then try again."
    } else {
        "Couldn't access received files. Your original files have been kept. Try again."
    };
    LuminaFfiError::InvalidInput(message.into())
}
#[cfg(not(unix))]
fn unavailable() -> LuminaFfiError {
    LuminaFfiError::InvalidInput("Received-file recovery is unavailable on this device.".into())
}
#[cfg(all(test, unix))]
mod tests;

#[cfg(all(test, unix))]
pub(crate) struct TemporaryCatalog {
    owner: Arc<LocalReceivedCatalog>,
    root: std::path::PathBuf,
}
#[cfg(all(test, unix))]
impl TemporaryCatalog {
    /// Synthetic temporary custody for native ownership tests; never the user's vault.
    pub(crate) fn new() -> Self {
        Self::build(None)
    }
    /// The caller owns this temporary incoming namespace and serializes global native fixtures.
    pub(crate) fn at_incoming(incoming: &Path) -> Self {
        Self::build(Some(incoming))
    }
    fn build(external_incoming: Option<&Path>) -> Self {
        use std::os::unix::fs::PermissionsExt;
        static NEXT: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);
        let root = std::env::temp_dir().canonicalize().unwrap().join(format!(
            "lumina-native-catalog-scope-{}-{}",
            std::process::id(),
            NEXT.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
        ));
        std::fs::create_dir(&root).unwrap();
        std::fs::set_permissions(&root, std::fs::Permissions::from_mode(0o700)).unwrap();
        let incoming = match external_incoming {
            Some(path) => {
                std::fs::create_dir_all(path).unwrap();
                path.canonicalize().unwrap()
            }
            None => {
                let path = root.join("incoming");
                std::fs::create_dir(&path).unwrap();
                std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o700)).unwrap();
                path
            }
        };
        let catalog = root.join("receipts");
        std::fs::create_dir(&catalog).unwrap();
        std::fs::set_permissions(&catalog, std::fs::Permissions::from_mode(0o700)).unwrap();
        let owner = open_local_received_catalog(
            catalog.to_str().unwrap().into(),
            incoming.to_str().unwrap().into(),
            vec![0x3d; 32],
        )
        .unwrap();
        activate_local_received_catalog(owner.clone()).unwrap();
        Self { owner, root }
    }
    pub(crate) fn incoming(&self) -> std::path::PathBuf {
        self.root.join("incoming")
    }
    pub(crate) fn hold_next_io(&self) -> publication::HeldIo {
        self.owner.supervisor.hold_next_io()
    }
}
#[cfg(all(test, unix))]
impl Drop for TemporaryCatalog {
    fn drop(&mut self) {
        let result = self.owner.shutdown();
        if result.is_ok() && !self.root.as_os_str().is_empty() {
            let _ = std::fs::remove_dir_all(&self.root);
        } else {
            eprintln!(
                "Retaining uncertain fixture catalog at {}",
                self.root.display()
            );
        }
        assert!(
            result.is_ok(),
            "Temporary native publication worker must actually join"
        );
    }
}
