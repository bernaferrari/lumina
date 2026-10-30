//! One connection's file receiver and bounded terminal outcomes.
use std::collections::{HashMap, VecDeque};
use std::path::Path;

use super::{CommittedReceivedFile, IncomingFileTransfers, UploadLimits, is_capacity_error};
use crate::control::{
    FileStartPayload, FileTransferFailure as Failure, FileTransferResponse as Response,
    FileTransferState as State,
};
use crate::error::LuminaError;
use std::sync::Arc;

pub const MAX_ACTIVE_FILE_TRANSFERS: usize = 8;
const RETAINED_OUTCOMES: usize = 64;

#[derive(Default)]
pub struct FileTransferReceiver {
    incoming: IncomingFileTransfers,
    outcomes: HashMap<String, Response>,
    order: VecDeque<String>,
    committed: HashMap<String, Arc<CommittedReceivedFile>>,
}

impl FileTransferReceiver {
    /// A receiver enforcing `limits` on everything it accepts.
    pub fn with_limits(limits: UploadLimits) -> Self {
        Self {
            incoming: IncomingFileTransfers::with_limits(limits),
            outcomes: HashMap::new(),
            order: VecDeque::new(),
            committed: HashMap::new(),
        }
    }
    /// Refuse a folder upload up front when its declared total, or one of its
    /// files, cannot fit the budgets. Each child file is still enforced as it streams.
    pub fn admit_declared_upload(&self, total_bytes: u64, largest_file: u64) -> bool {
        largest_file <= self.incoming.limits().max_file_bytes
            && self.incoming.admit_session_bytes(total_bytes).is_ok()
    }
    pub fn start(&mut self, start: &FileStartPayload, destination: Option<&Path>) -> Response {
        if let Some(previous) = self.outcomes.get(&start.transfer_id) {
            return previous.clone();
        }
        if self.incoming.total_bytes(&start.transfer_id).is_some() {
            let _ = self.incoming.cancel(&start.transfer_id);
            return self.failed(
                &start.transfer_id,
                0,
                start.total_bytes,
                Failure::InvalidTransfer,
            );
        }
        if self.incoming.len() >= MAX_ACTIVE_FILE_TRANSFERS {
            return self.failed(
                &start.transfer_id,
                0,
                start.total_bytes,
                Failure::TooManyTransfers,
            );
        }
        match self.incoming.register_to(start, destination) {
            Ok(_) => Response {
                transfer_id: start.transfer_id.clone(),
                bytes_received: 0,
                total_bytes: start.total_bytes,
                state: State::Accepted,
                error: None,
            },
            Err(error) => {
                let failure = match error {
                    // Size limits and free space reach the viewer as "couldn't save,
                    // check free space"; the wire enum stays unchanged for old peers.
                    LuminaError::Io(ref io) if is_capacity_error(io) => Failure::WriteFailed,
                    LuminaError::Io(ref io) if io.kind() == std::io::ErrorKind::AlreadyExists => {
                        Failure::DestinationExists
                    }
                    LuminaError::Io(ref io)
                        if io.kind() == std::io::ErrorKind::PermissionDenied =>
                    {
                        Failure::PermissionDenied
                    }
                    _ => Failure::DestinationUnavailable,
                };
                self.failed(&start.transfer_id, 0, start.total_bytes, failure)
            }
        }
    }

    #[cfg(unix)]
    pub fn start_private(
        &mut self,
        start: &FileStartPayload,
        directory: Arc<super::PrivateReceiveDirectory>,
    ) -> Response {
        if let Some(previous) = self.outcomes.get(&start.transfer_id) {
            return previous.clone();
        }
        if self.incoming.total_bytes(&start.transfer_id).is_some() {
            let _ = self.incoming.cancel(&start.transfer_id);
            return self.failed(
                &start.transfer_id,
                0,
                start.total_bytes,
                Failure::InvalidTransfer,
            );
        }
        if self.incoming.len() >= MAX_ACTIVE_FILE_TRANSFERS {
            return self.failed(
                &start.transfer_id,
                0,
                start.total_bytes,
                Failure::TooManyTransfers,
            );
        }
        match self.incoming.register_private(start, directory) {
            Ok(_) => Response {
                transfer_id: start.transfer_id.clone(),
                bytes_received: 0,
                total_bytes: start.total_bytes,
                state: State::Accepted,
                error: None,
            },
            Err(LuminaError::Io(ref io)) if is_capacity_error(io) => self.failed(
                &start.transfer_id,
                0,
                start.total_bytes,
                Failure::WriteFailed,
            ),
            Err(_) => self.failed(
                &start.transfer_id,
                0,
                start.total_bytes,
                Failure::DestinationUnavailable,
            ),
        }
    }

    /// Retires only this receiver's unfinished objects; completed paths remain.
    pub fn retire(&mut self) -> crate::error::Result<()> {
        self.incoming.retire()?;
        self.revoke_committed_files();
        self.committed.clear();
        Ok(())
    }
    pub fn reject(&mut self, id: &str, total: u64, failure: Failure) -> Response {
        if let Some(previous) = self.outcomes.get(id) {
            return previous.clone();
        }
        let total = self.incoming.total_bytes(id).unwrap_or(total);
        let received = self.incoming.written_bytes(id).unwrap_or(0);
        let failure = if self.incoming.cancel(id).is_err() {
            Failure::WriteFailed
        } else {
            failure
        };
        self.failed(id, received, total, failure)
    }

    pub fn chunk(&mut self, id: &str, offset: u64, eof: bool, data: &[u8]) -> Response {
        if let Some(previous) = self.outcomes.get(id) {
            return previous.clone();
        }
        let Some(total) = self.incoming.total_bytes(id) else {
            return self.failed(id, 0, 0, Failure::UnknownTransfer);
        };
        let received = match self.incoming.write(id, offset, data) {
            Ok(received) => received,
            Err(_) => {
                let received = self.incoming.written_bytes(id).unwrap_or(0);
                let _ = self.incoming.cancel(id);
                return self.failed(id, received, total, Failure::WriteFailed);
            }
        };
        if !eof {
            return Response {
                transfer_id: id.into(),
                bytes_received: received,
                total_bytes: total,
                state: State::Progress,
                error: None,
            };
        }
        // The receiver commits (or removes an incomplete file) BEFORE sending a terminal ACK.
        let Some(committed) = self.incoming.finish_committed(id) else {
            return self.failed(
                id,
                received,
                total,
                if received == total {
                    Failure::WriteFailed
                } else {
                    Failure::Incomplete
                },
            );
        };
        self.committed.insert(id.into(), committed);
        self.retain(Response {
            transfer_id: id.into(),
            bytes_received: received,
            total_bytes: total,
            state: State::Completed,
            error: None,
        })
    }

    /// A sending peer can abort a download; it cannot certify the local file committed.
    pub fn remote_terminal(&mut self, mut response: Response) -> Response {
        if matches!(response.state, State::Failed | State::Cancelled)
            && self.incoming.total_bytes(&response.transfer_id).is_some()
        {
            let counts = (
                self.incoming
                    .written_bytes(&response.transfer_id)
                    .unwrap_or(0),
                self.incoming
                    .total_bytes(&response.transfer_id)
                    .unwrap_or(0),
            );
            response.bytes_received = counts.0;
            response.total_bytes = counts.1;
            if self.incoming.cancel(&response.transfer_id).is_err() {
                response.state = State::Failed;
                response.error = Some(Failure::WriteFailed);
            }
            return self.retain(response);
        }
        response
    }

    pub fn revoke_committed_files(&self) {
        for receipt in self.committed.values() {
            receipt.revoke();
        }
    }

    pub fn committed_file(&self, id: &str) -> Option<Arc<CommittedReceivedFile>> {
        self.committed.get(id).cloned()
    }

    /// Moves an authentic completion into an independent local-data owner.
    /// Receiver retirement and wire-history eviction no longer revoke the moved receipt.
    pub fn take_committed_file(&mut self, id: &str) -> Option<Arc<CommittedReceivedFile>> {
        self.committed.remove(id)
    }

    /// Includes real active and retained outcomes, so a folder binding cannot
    /// claim an old authentic ordinary receipt with the same wire identity.
    pub fn contains_transfer(&self, id: &str) -> bool {
        self.incoming.written_bytes(id).is_some()
            || self.outcomes.contains_key(id)
            || self.committed.contains_key(id)
    }
    pub fn cancel(&mut self, id: &str) -> Response {
        if let Some(previous) = self.outcomes.get(id) {
            return previous.clone();
        }
        let counts = (
            self.incoming.written_bytes(id).unwrap_or(0),
            self.incoming.total_bytes(id).unwrap_or(0),
        );
        match self.incoming.cancel(id) {
            Ok(Some((received, total))) => self.retain(Response {
                transfer_id: id.into(),
                bytes_received: received,
                total_bytes: total,
                state: State::Cancelled,
                error: None,
            }),
            Ok(None) => self.failed(id, 0, 0, Failure::UnknownTransfer),
            Err(_) => self.failed(id, counts.0, counts.1, Failure::WriteFailed),
        }
    }

    fn failed(&mut self, id: &str, received: u64, total: u64, failure: Failure) -> Response {
        self.retain(Response {
            transfer_id: id.into(),
            bytes_received: received,
            total_bytes: total,
            state: State::Failed,
            error: Some(failure),
        })
    }
    fn retain(&mut self, response: Response) -> Response {
        if !self.outcomes.contains_key(&response.transfer_id) {
            while self.order.len() >= RETAINED_OUTCOMES {
                if let Some(old) = self.order.pop_front() {
                    self.outcomes.remove(&old);
                    if let Some(receipt) = self.committed.remove(&old) {
                        receipt.revoke();
                    }
                }
            }
            self.order.push_back(response.transfer_id.clone());
        }
        self.outcomes
            .insert(response.transfer_id.clone(), response.clone());
        response
    }
}

impl Drop for FileTransferReceiver {
    fn drop(&mut self) {
        for receipt in self.committed.values() {
            receipt.revoke();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU64, Ordering};
    static NEXT: AtomicU64 = AtomicU64::new(0);
    struct Directory(std::path::PathBuf);
    impl Directory {
        fn new() -> Self {
            let path = std::env::temp_dir().join(format!(
                "lumina-receiver-{}-{}",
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
    fn start() -> FileStartPayload {
        FileStartPayload {
            transfer_id: "same-wire-id".into(),
            file_name: "original.txt".into(),
            total_bytes: 4,
            direction: "upload".into(),
            remote_path: None,
        }
    }

    #[cfg(unix)]
    #[test]
    fn valid_unicode_and_spaced_basenames_commit_without_renaming() {
        for name in [
            "résumé 2026.pdf",
            "my doc (1).pdf",
            "报告 (副本).txt",
            "📷 holiday 2026.png",
            "family's notes + budget.csv",
            "plain-file_1.txt",
        ] {
            let dir = Directory::new();
            let mut receiver = FileTransferReceiver::default();
            let mut payload = start();
            payload.file_name = name.into();
            assert_eq!(
                receiver.start(&payload, Some(&dir.0)).state,
                State::Accepted,
                "a valid basename must be accepted: {name}"
            );
            assert_eq!(
                receiver.chunk(&payload.transfer_id, 0, true, b"data").state,
                State::Completed
            );
            assert_eq!(
                std::fs::read(dir.0.join(name)).expect("the original basename is preserved"),
                b"data"
            );
            assert_eq!(std::fs::read_dir(&dir.0).unwrap().count(), 1);
            let receipt = receiver.committed_file(&payload.transfer_id).unwrap();
            assert_eq!(receipt.read_at(0, 4).unwrap(), b"data");
        }
    }

    #[cfg(unix)]
    #[test]
    fn distinct_unicode_basenames_do_not_collapse_to_the_same_destination() {
        let dir = Directory::new();
        let mut receiver = FileTransferReceiver::default();
        let mut first = start();
        first.file_name = "résumé.pdf".into();
        assert_eq!(receiver.start(&first, Some(&dir.0)).state, State::Accepted);
        assert_eq!(
            receiver.chunk(&first.transfer_id, 0, true, b"one!").state,
            State::Completed
        );
        let mut second = start();
        second.transfer_id = "independent-file".into();
        second.file_name = "résumè.pdf".into();
        assert_eq!(
            receiver.start(&second, Some(&dir.0)).state,
            State::Accepted,
            "distinct valid basenames cannot alias through ASCII replacement"
        );
        assert_eq!(
            receiver.chunk(&second.transfer_id, 0, true, b"two!").state,
            State::Completed
        );
        assert_eq!(
            std::fs::read(dir.0.join(&first.file_name)).unwrap(),
            b"one!"
        );
        assert_eq!(
            std::fs::read(dir.0.join(&second.file_name)).unwrap(),
            b"two!"
        );
        assert_eq!(std::fs::read_dir(&dir.0).unwrap().count(), 2);
    }

    #[test]
    fn existing_unicode_destination_is_refused_without_renaming_or_a_receipt() {
        let dir = Directory::new();
        let mut receiver = FileTransferReceiver::default();
        let mut payload = start();
        payload.file_name = "📄 budget 2026.txt".into();
        let destination = dir.0.join(&payload.file_name);
        std::fs::write(&destination, b"keep original").unwrap();
        let refused = receiver.start(&payload, Some(&dir.0));
        assert_eq!(refused.state, State::Failed);
        assert_eq!(refused.error, Some(Failure::DestinationExists));
        assert_eq!(refused.bytes_received, 0);
        assert!(receiver.committed_file(&payload.transfer_id).is_none());
        assert_eq!(
            receiver.chunk(&payload.transfer_id, 0, true, b"data"),
            refused
        );
        assert_eq!(std::fs::read(&destination).unwrap(), b"keep original");
        assert_eq!(std::fs::read_dir(&dir.0).unwrap().count(), 1);
    }

    #[cfg(unix)]
    #[test]
    fn unicode_destination_symlink_is_refused_without_following_or_renaming() {
        let dir = Directory::new();
        let mut receiver = FileTransferReceiver::default();
        let mut payload = start();
        payload.file_name = "文档 résumé.txt".into();
        let foreign = dir.0.join("foreign.txt");
        std::fs::write(&foreign, b"foreign bytes").unwrap();
        let destination = dir.0.join(&payload.file_name);
        std::os::unix::fs::symlink(&foreign, &destination).unwrap();
        let refused = receiver.start(&payload, Some(&dir.0));
        assert_eq!(refused.state, State::Failed);
        assert_eq!(refused.error, Some(Failure::DestinationExists));
        assert!(receiver.committed_file(&payload.transfer_id).is_none());
        assert_eq!(std::fs::read(&foreign).unwrap(), b"foreign bytes");
        assert!(
            std::fs::symlink_metadata(&destination)
                .unwrap()
                .file_type()
                .is_symlink()
        );
        assert_eq!(std::fs::read_dir(&dir.0).unwrap().count(), 2);
    }

    #[test]
    fn unicode_partial_cancellation_removes_only_its_owned_destination() {
        let dir = Directory::new();
        let mut receiver = FileTransferReceiver::default();
        let mut payload = start();
        payload.file_name = "📷 unfinished report.txt".into();
        let foreign = dir.0.join("keep.txt");
        std::fs::write(&foreign, b"keep").unwrap();
        assert_eq!(
            receiver.start(&payload, Some(&dir.0)).state,
            State::Accepted
        );
        assert_eq!(
            receiver.chunk(&payload.transfer_id, 0, false, b"ab").state,
            State::Progress
        );
        let destination = dir.0.join(&payload.file_name);
        assert_eq!(std::fs::read(&destination).unwrap(), b"ab");
        let cancelled = receiver.cancel(&payload.transfer_id);
        assert_eq!(cancelled.state, State::Cancelled);
        assert_eq!((cancelled.bytes_received, cancelled.total_bytes), (2, 4));
        assert!(!destination.exists());
        assert!(receiver.committed_file(&payload.transfer_id).is_none());
        assert_eq!(
            receiver.chunk(&payload.transfer_id, 2, true, b"cd"),
            cancelled
        );
        assert_eq!(std::fs::read(&foreign).unwrap(), b"keep");
        assert_eq!(std::fs::read_dir(&dir.0).unwrap().count(), 1);
    }

    #[test]
    fn invalid_or_oversized_wire_names_fail_before_creating_a_destination() {
        for name in [
            String::new(),
            "bad\0name.txt".to_owned(),
            "line\nfeed.txt".to_owned(),
            "control\u{0085}.txt".to_owned(),
            "é".repeat(crate::control::MAX_FILE_NAME_BYTES / 2 + 1),
        ] {
            let dir = Directory::new();
            let mut receiver = FileTransferReceiver::default();
            let mut payload = start();
            payload.file_name = name;
            let refused = receiver.start(&payload, Some(&dir.0));
            assert_eq!(refused.state, State::Failed);
            assert_eq!(refused.error, Some(Failure::DestinationUnavailable));
            assert_eq!(refused.bytes_received, 0);
            assert!(receiver.committed_file(&payload.transfer_id).is_none());
            assert_eq!(
                receiver.chunk(&payload.transfer_id, 0, true, b"data"),
                refused
            );
            assert_eq!(std::fs::read_dir(&dir.0).unwrap().count(), 0);
        }
    }

    #[cfg(unix)]
    #[test]
    fn separators_and_reserved_ascii_remain_contained_in_one_leaf() {
        for (wire_name, leaf) in [
            ("../../outside.txt", "outside.txt"),
            ("..\\outside.txt", ".._outside.txt"),
            ("bad<name>?:*.txt", "bad_name____.txt"),
        ] {
            let dir = Directory::new();
            let mut receiver = FileTransferReceiver::default();
            let mut payload = start();
            payload.file_name = wire_name.into();
            assert_eq!(
                receiver.start(&payload, Some(&dir.0)).state,
                State::Accepted
            );
            assert_eq!(
                receiver.chunk(&payload.transfer_id, 0, true, b"data").state,
                State::Completed
            );
            let destination = dir.0.canonicalize().unwrap().join(leaf);
            assert_eq!(std::fs::read(&destination).unwrap(), b"data");
            assert_eq!(
                destination.parent(),
                Some(dir.0.canonicalize().unwrap().as_path())
            );
            assert_eq!(std::fs::read_dir(&dir.0).unwrap().count(), 1);
        }
    }

    #[test]
    fn externally_truncated_bytes_cannot_be_reported_as_a_committed_download() {
        let dir = Directory::new();
        let mut receiver = FileTransferReceiver::default();
        let payload = start();
        receiver.start(&payload, Some(&dir.0));
        assert_eq!(
            receiver
                .chunk(&payload.transfer_id, 0, false, b"data")
                .state,
            State::Progress
        );
        std::fs::OpenOptions::new()
            .write(true)
            .open(dir.0.join("original.txt"))
            .unwrap()
            .set_len(2)
            .unwrap();
        assert_eq!(
            receiver.chunk(&payload.transfer_id, 4, true, b"").state,
            State::Failed
        );
    }

    #[cfg(unix)]
    #[test]
    fn symlink_replacement_cannot_be_reported_as_a_committed_download() {
        let dir = Directory::new();
        let foreign = dir.0.join("foreign.txt");
        std::fs::write(&foreign, b"foreign").unwrap();
        let mut receiver = FileTransferReceiver::default();
        let payload = start();
        assert_eq!(
            receiver.start(&payload, Some(&dir.0)).state,
            State::Accepted
        );
        let destination = dir.0.join("original.txt");
        std::fs::remove_file(&destination).unwrap();
        std::os::unix::fs::symlink(&foreign, &destination).unwrap();
        assert_eq!(
            receiver.chunk(&payload.transfer_id, 0, true, b"data").state,
            State::Failed
        );
        assert_eq!(std::fs::read(&foreign).unwrap(), b"foreign");
        assert!(
            std::fs::symlink_metadata(&destination)
                .unwrap()
                .file_type()
                .is_symlink()
        );
    }

    #[test]
    fn regular_file_replacement_cannot_be_reported_as_a_committed_download() {
        let dir = Directory::new();
        let mut receiver = FileTransferReceiver::default();
        let payload = start();
        receiver.start(&payload, Some(&dir.0));
        let destination = dir.0.join("original.txt");
        std::fs::remove_file(&destination).unwrap();
        std::fs::write(&destination, b"foreign").unwrap();
        assert_eq!(
            receiver.chunk(&payload.transfer_id, 0, true, b"data").state,
            State::Failed
        );
        assert_eq!(std::fs::read(destination).unwrap(), b"foreign");
    }

    #[test]
    fn cancelling_an_owned_transfer_does_not_remove_a_replacement_file() {
        let dir = Directory::new();
        let mut receiver = FileTransferReceiver::default();
        let payload = start();
        receiver.start(&payload, Some(&dir.0));
        let destination = dir.0.join("original.txt");
        std::fs::remove_file(&destination).unwrap();
        std::fs::write(&destination, b"foreign").unwrap();
        assert_eq!(
            receiver.cancel(&payload.transfer_id).state,
            State::Cancelled
        );
        assert_eq!(std::fs::read(destination).unwrap(), b"foreign");
    }

    #[cfg(unix)]
    #[test]
    fn authentic_file_and_empty_eof_mint_unique_bounded_read_capabilities() {
        let dir = Directory::new();
        let mut receiver = FileTransferReceiver::default();
        let first = start();
        receiver.start(&first, Some(&dir.0));
        assert_eq!(
            receiver.chunk(&first.transfer_id, 0, true, b"data").state,
            State::Completed
        );
        let receipt = receiver.committed_file(&first.transfer_id).unwrap();
        use std::os::unix::fs::PermissionsExt;
        assert_eq!(
            std::fs::metadata(dir.0.join("original.txt"))
                .unwrap()
                .permissions()
                .mode()
                & 0o077,
            0,
            "Only a newly created incoming file is made private"
        );
        assert_eq!(receipt.size(), 4);
        assert_eq!(receipt.read_at(0, 2).unwrap(), b"da");
        assert_eq!(receipt.read_at(2, 2).unwrap(), b"ta");
        assert!(receipt.read_at(0, 65_537).is_err());
        let mut empty = start();
        empty.transfer_id = "empty-owned".into();
        empty.file_name = "empty.txt".into();
        empty.total_bytes = 0;
        receiver.start(&empty, Some(&dir.0));
        assert_eq!(
            receiver.chunk(&empty.transfer_id, 0, true, b"").state,
            State::Completed
        );
        let zero = receiver.committed_file(&empty.transfer_id).unwrap();
        assert_eq!(zero.size(), 0);
        assert!(zero.read_at(0, 65_536).unwrap().is_empty());
        drop(receiver);
        assert!(receipt.read_at(0, 1).is_err());
        assert!(zero.validate().is_err());
        assert_eq!(std::fs::read(dir.0.join("original.txt")).unwrap(), b"data");
    }

    #[cfg(unix)]
    #[test]
    fn moved_completed_receipt_remains_readable_after_receiver_drop() {
        let dir = Directory::new();
        let mut receiver = FileTransferReceiver::default();
        let payload = start();
        receiver.start(&payload, Some(&dir.0));
        assert_eq!(
            receiver.chunk(&payload.transfer_id, 0, true, b"data").state,
            State::Completed
        );
        let moved = receiver.take_committed_file(&payload.transfer_id).unwrap();
        assert!(receiver.take_committed_file(&payload.transfer_id).is_none());
        drop(receiver);
        assert_eq!(moved.read_at(0, 4).unwrap(), b"data");
        moved.validate().unwrap();
        moved.revoke();
        assert!(moved.read_at(0, 4).is_err());
        assert_eq!(std::fs::read(dir.0.join("original.txt")).unwrap(), b"data");
    }

    #[cfg(unix)]
    #[test]
    fn replaced_committed_path_never_redirects_a_reader_to_a_foreign_file() {
        let dir = Directory::new();
        let mut receiver = FileTransferReceiver::default();
        let payload = start();
        receiver.start(&payload, Some(&dir.0));
        receiver.chunk(&payload.transfer_id, 0, true, b"data");
        let receipt = receiver.committed_file(&payload.transfer_id).unwrap();
        let destination = dir.0.join("original.txt");
        let authentic = dir.0.join("kept-authentic.txt");
        std::fs::rename(&destination, &authentic).unwrap();
        std::fs::write(&destination, b"evil").unwrap();
        assert!(receipt.validate().is_err());
        assert!(receipt.read_at(0, 4).is_err());
        assert_eq!(std::fs::read(&authentic).unwrap(), b"data");
        std::fs::remove_file(&destination).unwrap();
        let foreign = dir.0.join("foreign.txt");
        std::fs::write(&foreign, b"foreign").unwrap();
        std::os::unix::fs::symlink(&foreign, &destination).unwrap();
        assert!(receipt.read_at(0, 4).is_err());
        drop(receiver);
        assert_eq!(std::fs::read(&foreign).unwrap(), b"foreign");
        assert_eq!(std::fs::read(&authentic).unwrap(), b"data");
    }

    #[cfg(unix)]
    #[test]
    fn incomplete_cancelled_unknown_and_remote_completion_do_not_mint_receipts() {
        let dir = Directory::new();
        let mut receiver = FileTransferReceiver::default();
        let payload = start();
        receiver.start(&payload, Some(&dir.0));
        assert_eq!(
            receiver.chunk(&payload.transfer_id, 0, true, b"ab").state,
            State::Failed
        );
        assert!(receiver.committed_file(&payload.transfer_id).is_none());
        let mut cancelled = start();
        cancelled.transfer_id = "cancelled-owned".into();
        receiver.start(&cancelled, Some(&dir.0));
        receiver.cancel(&cancelled.transfer_id);
        assert!(receiver.committed_file(&cancelled.transfer_id).is_none());
        assert!(receiver.committed_file("unknown").is_none());
        receiver.remote_terminal(Response {
            transfer_id: "peer-fake-success".into(),
            bytes_received: 4,
            total_bytes: 4,
            state: State::Completed,
            error: None,
        });
        assert!(receiver.committed_file("peer-fake-success").is_none());
    }

    #[cfg(unix)]
    #[test]
    fn actual_sync_failure_removes_partial_and_never_mints_a_receipt() {
        let dir = Directory::new();
        let mut receiver = FileTransferReceiver::default();
        let payload = start();
        receiver.start(&payload, Some(&dir.0));
        receiver.chunk(&payload.transfer_id, 0, false, b"data");
        // The ordinary /dev/null descriptor genuinely rejects fsync. No successful commit is fabricated.
        let null = std::fs::OpenOptions::new()
            .read(true)
            .write(true)
            .open("/dev/null")
            .unwrap();
        assert!(null.sync_all().is_err());
        receiver
            .incoming
            .transfers
            .get_mut(&payload.transfer_id)
            .unwrap()
            .file = null;
        assert_eq!(
            receiver.chunk(&payload.transfer_id, 4, true, b"").state,
            State::Failed
        );
        assert!(receiver.committed_file(&payload.transfer_id).is_none());
        assert!(!dir.0.join("original.txt").exists());
    }

    #[cfg(unix)]
    #[test]
    fn bounded_terminal_eviction_revokes_retained_readers_without_deleting_completed_files() {
        let dir = Directory::new();
        let mut receiver = FileTransferReceiver::default();
        let mut oldest = None;
        for index in 0..=RETAINED_OUTCOMES {
            let mut payload = start();
            payload.transfer_id = format!("owned-{index}");
            payload.file_name = format!("file-{index}.txt");
            receiver.start(&payload, Some(&dir.0));
            assert_eq!(
                receiver.chunk(&payload.transfer_id, 0, true, b"data").state,
                State::Completed
            );
            if index == 0 {
                oldest = receiver.committed_file(&payload.transfer_id);
            }
        }
        let oldest = oldest.unwrap();
        assert!(oldest.read_at(0, 4).is_err());
        assert_eq!(receiver.committed.len(), RETAINED_OUTCOMES);
        assert!(receiver.committed_file("owned-0").is_none());
        assert_eq!(std::fs::read(dir.0.join("file-0.txt")).unwrap(), b"data");
    }

    #[test]
    fn cancellation_and_connection_drop_remove_only_owned_partial_files() {
        let first_dir = Directory::new();
        let second_dir = Directory::new();
        let mut first = FileTransferReceiver::default();
        let mut second = FileTransferReceiver::default();
        assert_eq!(
            first.start(&start(), Some(&first_dir.0)).state,
            State::Accepted
        );
        assert_eq!(
            second.start(&start(), Some(&second_dir.0)).state,
            State::Accepted
        );
        first.chunk("same-wire-id", 0, false, b"ab");
        second.chunk("same-wire-id", 0, false, b"xy");
        assert_eq!(first.cancel("same-wire-id").state, State::Cancelled);
        assert!(!first_dir.0.join("original.txt").exists());
        assert_eq!(
            std::fs::read(second_dir.0.join("original.txt")).unwrap(),
            b"xy"
        );
        drop(second);
        assert!(!second_dir.0.join("original.txt").exists());
    }
    #[test]
    fn terminal_success_follows_commit_and_is_not_revived_by_cancel_or_chunks() {
        let dir = Directory::new();
        let mut receiver = FileTransferReceiver::default();
        receiver.start(&start(), Some(&dir.0));
        assert_eq!(
            receiver.chunk("same-wire-id", 0, false, b"safe").state,
            State::Progress
        );
        let complete = receiver.chunk("same-wire-id", 4, true, b"");
        assert_eq!(complete.state, State::Completed);
        assert_eq!(std::fs::read(dir.0.join("original.txt")).unwrap(), b"safe");
        assert_eq!(receiver.cancel("same-wire-id"), complete);
        assert_eq!(receiver.chunk("same-wire-id", 0, true, b"bad"), complete);
        drop(receiver);
        assert!(dir.0.join("original.txt").exists());
    }
    #[test]
    fn incomplete_and_existing_destination_fail_without_false_completion() {
        let dir = Directory::new();
        let mut receiver = FileTransferReceiver::default();
        receiver.start(&start(), Some(&dir.0));
        let result = receiver.chunk("same-wire-id", 0, true, b"ab");
        assert_eq!(result.error, Some(Failure::Incomplete));
        assert!(!dir.0.join("original.txt").exists());
        std::fs::write(dir.0.join("original.txt"), b"keep").unwrap();
        let mut fresh = FileTransferReceiver::default();
        assert_eq!(
            fresh.start(&start(), Some(&dir.0)).error,
            Some(Failure::DestinationExists)
        );
        assert_eq!(std::fs::read(dir.0.join("original.txt")).unwrap(), b"keep");
    }
    #[test]
    fn terminal_permission_rejection_removes_only_its_owned_started_partial() {
        let first_dir = Directory::new();
        let second_dir = Directory::new();
        let mut first = FileTransferReceiver::default();
        let mut second = FileTransferReceiver::default();
        first.start(&start(), Some(&first_dir.0));
        second.start(&start(), Some(&second_dir.0));
        first.chunk("same-wire-id", 0, false, b"ab");
        second.chunk("same-wire-id", 0, false, b"xy");
        let rejected = first.reject("same-wire-id", 0, Failure::PermissionDenied);
        assert_eq!(rejected.error, Some(Failure::PermissionDenied));
        assert_eq!((rejected.bytes_received, rejected.total_bytes), (2, 4));
        assert!(!first_dir.0.join("original.txt").exists());
        assert_eq!(
            std::fs::read(second_dir.0.join("original.txt")).unwrap(),
            b"xy"
        );
        assert_eq!(first.cancel("same-wire-id"), rejected);
    }
}
