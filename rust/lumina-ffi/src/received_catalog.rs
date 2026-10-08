//! Authenticated app-local receipt recovery, independent of remote viewer initialization.
//! The platform supplies trusted app roots and its existing DeviceKey custody.
use crate::{errors::LuminaFfiError, received_file::ReceivedFile};
#[cfg(all(test, unix))]
use lumina_core::file_transfer::CommittedReceivedFile;
#[cfg(unix)]
use lumina_core::file_transfer::{ReceivedFileCatalog, ReceivedFileCatalogEntry};
#[cfg(unix)]
use parking_lot::Mutex;
#[cfg(unix)]
use std::path::Path;
use std::sync::Arc;

/// Display metadata and a fresh process capability; catalog_id alone cannot open data.
#[derive(uniffi::Record, Clone, Debug, PartialEq, Eq)]
pub struct LuminaReceivedCatalogFile {
    pub completion_token: String,
    pub catalog_id: String,
    pub name: String,
    pub size: u64,
}
#[cfg(unix)]
struct CatalogState {
    catalog: Option<Arc<ReceivedFileCatalog>>,
    records: Vec<LuminaReceivedCatalogFile>,
}

/// One app-owned local-data lifetime, never one network/session lifetime.
/// Opening an object creates fresh random capabilities only for authenticated records.
#[derive(uniffi::Object)]
pub struct LocalReceivedCatalog {
    #[cfg(unix)]
    state: Mutex<CatalogState>,
}
#[cfg(unix)]
impl LocalReceivedCatalog {
    fn from_catalog(catalog: Arc<ReceivedFileCatalog>) -> Result<Self, LuminaFfiError> {
        let records = catalog
            .entries()
            .into_iter()
            .map(Self::metadata)
            .collect::<Result<Vec<_>, _>>()?;
        Ok(Self {
            state: Mutex::new(CatalogState {
                catalog: Some(catalog),
                records,
            }),
        })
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
            let mut state = self.state.lock();
            state
                .records
                .retain(|entry| entry.completion_token != completion_token);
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
    pub fn shutdown(&self) {
        #[cfg(unix)]
        {
            let catalog = {
                let mut state = self.state.lock();
                state.records.clear();
                state.catalog.take()
            };
            if let Some(catalog) = catalog {
                catalog.close_readers();
            }
        }
    }
}
impl Drop for LocalReceivedCatalog {
    fn drop(&mut self) {
        #[cfg(unix)]
        if let Some(catalog) = self.state.get_mut().catalog.take() {
            catalog.close_readers();
        }
    }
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
        let result =
            ReceivedFileCatalog::open(Path::new(&catalog_root), Path::new(&incoming_root), &key);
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
