use std::collections::VecDeque;
use std::sync::{Arc, LazyLock};

use lumina_core::file_transfer::CommittedReceivedFile;
use parking_lot::Mutex;

use crate::errors::LuminaFfiError;

use super::ReceivedFile;

pub(super) const RETAINED_LOCAL_FILES: usize = 64;
pub(super) const TOKEN_PREFIX: &str = "received-";
pub(super) const TOKEN_LENGTH: usize = TOKEN_PREFIX.len() + 64;

pub(crate) struct LocalReceivedFile {
    // The user-visible wire name is deliberately independent of the storage filename.
    pub(super) name: String,
    pub(super) receipt: Arc<CommittedReceivedFile>,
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
    pub(super) fn validate(&self) -> Result<(), LuminaFfiError> {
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

    pub(super) fn revoke(&self) -> Result<(), LuminaFfiError> {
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
    pub(super) files: Mutex<VecDeque<(String, LocalReceivedEntry)>>,
}

impl LocalReceivedFiles {
    /// Memory-only publication. Validation, randomness and FD retirement happen outside this lock.
    pub(super) fn insert(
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

    pub(super) fn lookup(&self, token: &str) -> Result<LocalReceivedEntry, LuminaFfiError> {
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
                Ok(ReceivedFile::from_local_file(file))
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

pub(super) fn valid_token(token: &str) -> bool {
    token.len() == TOKEN_LENGTH
        && token.starts_with(TOKEN_PREFIX)
        && token[TOKEN_PREFIX.len()..]
            .bytes()
            .all(|byte| byte.is_ascii_hexdigit())
}
