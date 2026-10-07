//! One connection's file receiver and bounded terminal outcomes.
use std::collections::{HashMap, VecDeque};
use std::path::Path;

use super::IncomingFileTransfers;
use crate::control::{
    FileStartPayload, FileTransferFailure as Failure, FileTransferResponse as Response,
    FileTransferState as State,
};
use crate::error::LuminaError;

pub const MAX_ACTIVE_FILE_TRANSFERS: usize = 8;
const RETAINED_OUTCOMES: usize = 64;

#[derive(Default)]
pub struct FileTransferReceiver {
    incoming: IncomingFileTransfers,
    outcomes: HashMap<String, Response>,
    order: VecDeque<String>,
}

impl FileTransferReceiver {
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
        let committed = self.incoming.finish(id).is_some();
        if !committed {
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
        }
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
                }
            }
            self.order.push_back(response.transfer_id.clone());
        }
        self.outcomes
            .insert(response.transfer_id.clone(), response.clone());
        response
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
