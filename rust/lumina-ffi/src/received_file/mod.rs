//! Completed downloads are local app data, independent of the network session.
//! Tokens authorize authentic retained descriptors; paths and wire transfer IDs never do.

mod publish;
mod store;

#[cfg(all(test, unix))]
mod tests;

use std::sync::Arc;

use lumina_core::file_transfer::CommittedReceivedFile;
use parking_lot::Mutex;

use crate::errors::LuminaFfiError;

pub(crate) use publish::{PreparedReceivedEntry, completion_token};
#[cfg(any(test, not(unix)))]
pub(crate) use publish::{publish_entry_into, publish_into, publish_local_received_file};
#[cfg(test)]
pub(crate) use store::LocalReceivedFiles;
pub(crate) use store::{LOCAL_RECEIVED_FILES, LocalReceivedEntry, LocalReceivedFile};

#[derive(uniffi::Object)]
pub struct ReceivedFile {
    file: Arc<LocalReceivedFile>,
    cursor: Mutex<Option<u64>>,
}

impl ReceivedFile {
    #[cfg(any(test, not(unix)))]
    fn from_local_file(file: Arc<LocalReceivedFile>) -> Arc<Self> {
        Arc::new(Self {
            file,
            cursor: Mutex::new(Some(0)),
        })
    }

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
