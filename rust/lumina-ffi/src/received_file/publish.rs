#[cfg(any(test, not(unix)))]
use std::sync::Arc;

#[cfg(any(test, not(unix)))]
use lumina_core::file_transfer::CommittedReceivedFile;
use parking_lot::Mutex;

use crate::{errors::LuminaFfiError, transport_registry::TransportLease};

use super::store::{LOCAL_RECEIVED_FILES, LocalReceivedEntry, TOKEN_LENGTH, TOKEN_PREFIX};
#[cfg(any(test, not(unix)))]
use super::store::{LocalReceivedFile, LocalReceivedFiles};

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
