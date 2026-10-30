//! Upload budgets and the free-space reserve, through the connection receiver.
use super::{DiskSpace, FileTransferReceiver, UploadLimits};
use crate::control::{
    FileStartPayload, FileTransferFailure as Failure, FileTransferState as State,
};
use std::path::PathBuf;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};

static NEXT: AtomicU64 = AtomicU64::new(0);

struct Directory(PathBuf);
impl Directory {
    fn new() -> Self {
        let path = std::env::temp_dir().join(format!(
            "lumina-upload-limits-{}-{}",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        ));
        std::fs::create_dir_all(&path).unwrap();
        Self(path)
    }
    fn entries(&self) -> usize {
        std::fs::read_dir(&self.0).unwrap().count()
    }
}
impl Drop for Directory {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

fn upload(id: &str, name: &str, total_bytes: u64) -> FileStartPayload {
    FileStartPayload {
        transfer_id: id.into(),
        file_name: name.into(),
        total_bytes,
        direction: "upload".into(),
        remote_path: None,
    }
}

fn budget(max_file_bytes: u64, max_session_bytes: u64) -> UploadLimits {
    UploadLimits {
        max_file_bytes,
        max_session_bytes,
        ..UploadLimits::unlimited()
    }
}

/// A fake filesystem whose free space the test controls.
fn fake_disk(available: Arc<AtomicU64>, total: u64) -> super::FreeSpaceProbe {
    Arc::new(move |_| {
        Ok(Some(DiskSpace {
            available: available.load(Ordering::SeqCst),
            total,
        }))
    })
}

#[test]
fn a_declared_size_over_the_file_limit_is_refused_before_creating_anything() {
    let dir = Directory::new();
    let mut receiver = FileTransferReceiver::with_limits(budget(8, 100));
    let refused = receiver.start(&upload("big", "big.iso", 9), Some(&dir.0));
    assert_eq!(refused.state, State::Failed);
    assert_eq!(refused.error, Some(Failure::WriteFailed));
    assert_eq!(
        dir.entries(),
        0,
        "nothing may be created for a refused upload"
    );
    assert_eq!(
        receiver
            .start(&upload("fits", "fits.bin", 8), Some(&dir.0))
            .state,
        State::Accepted
    );
}

#[test]
fn bytes_past_a_lying_declared_size_abort_and_remove_the_partial_file() {
    let dir = Directory::new();
    let mut receiver = FileTransferReceiver::with_limits(budget(8, 100));
    // Declared 4 to slip under the limit, then streams 12.
    assert_eq!(
        receiver
            .start(&upload("liar", "liar.bin", 4), Some(&dir.0))
            .state,
        State::Accepted
    );
    assert_eq!(
        receiver.chunk("liar", 0, false, b"abcd").state,
        State::Progress
    );
    let aborted = receiver.chunk("liar", 4, false, b"efghijkl");
    assert_eq!(aborted.state, State::Failed);
    assert_eq!(aborted.error, Some(Failure::WriteFailed));
    assert_eq!(aborted.bytes_received, 4);
    assert_eq!(dir.entries(), 0, "the partial file must be removed");
}

#[test]
fn the_session_budget_counts_actual_bytes_including_removed_partials() {
    let dir = Directory::new();
    let mut receiver = FileTransferReceiver::with_limits(budget(100, 10));
    // 6 accepted bytes, then cancelled: they still count.
    receiver.start(&upload("first", "first.bin", 8), Some(&dir.0));
    receiver.chunk("first", 0, false, b"123456");
    assert_eq!(receiver.cancel("first").state, State::Cancelled);
    assert_eq!(dir.entries(), 0);
    let refused = receiver.start(&upload("second", "second.bin", 5), Some(&dir.0));
    assert_eq!(refused.error, Some(Failure::WriteFailed));
    assert_eq!(dir.entries(), 0);
    // Exactly the remaining 4 bytes still fit.
    receiver.start(&upload("third", "third.bin", 4), Some(&dir.0));
    assert_eq!(
        receiver.chunk("third", 0, true, b"abcd").state,
        State::Completed
    );
    assert!(!receiver.admit_declared_upload(1, 1));
}

#[test]
fn concurrent_declared_sizes_share_one_session_budget() {
    let dir = Directory::new();
    let mut receiver = FileTransferReceiver::with_limits(budget(100, 10));
    assert_eq!(
        receiver.start(&upload("a", "a.bin", 6), Some(&dir.0)).state,
        State::Accepted
    );
    // The first transfer has written nothing yet, but its 6 bytes are reserved.
    let refused = receiver.start(&upload("b", "b.bin", 5), Some(&dir.0));
    assert_eq!(refused.error, Some(Failure::WriteFailed));
    assert!(receiver.admit_declared_upload(4, 4));
    assert!(!receiver.admit_declared_upload(5, 5));
    assert!(!budget_receiver(3).admit_declared_upload(3, 4));
}

fn budget_receiver(max_file_bytes: u64) -> FileTransferReceiver {
    FileTransferReceiver::with_limits(budget(max_file_bytes, 100))
}

#[test]
fn an_upload_that_would_eat_into_the_free_space_reserve_is_refused() {
    let dir = Directory::new();
    let available = Arc::new(AtomicU64::new(100));
    let limits = UploadLimits {
        free_space_reserve: Some(10),
        ..UploadLimits::unlimited()
    }
    .with_free_space_probe(fake_disk(available.clone(), 1_000));
    let mut receiver = FileTransferReceiver::with_limits(limits);
    let refused = receiver.start(&upload("full", "full.bin", 91), Some(&dir.0));
    assert_eq!(refused.error, Some(Failure::WriteFailed));
    assert_eq!(dir.entries(), 0, "the probed destination must be removed");
    assert_eq!(
        receiver
            .start(&upload("ok", "ok.bin", 90), Some(&dir.0))
            .state,
        State::Accepted
    );
}

#[test]
fn a_disk_filling_during_streaming_aborts_at_the_next_free_space_check() {
    let dir = Directory::new();
    let available = Arc::new(AtomicU64::new(1_000));
    let limits = UploadLimits {
        free_space_reserve: Some(10),
        recheck_bytes: 4,
        ..UploadLimits::unlimited()
    }
    .with_free_space_probe(fake_disk(available.clone(), 10_000));
    let mut receiver = FileTransferReceiver::with_limits(limits);
    assert_eq!(
        receiver
            .start(&upload("slow", "slow.bin", 12), Some(&dir.0))
            .state,
        State::Accepted
    );
    assert_eq!(
        receiver.chunk("slow", 0, false, b"abcd").state,
        State::Progress
    );
    // Something else fills the disk: 8 bytes remain to write, only 15 are free.
    available.store(15, Ordering::SeqCst);
    let aborted = receiver.chunk("slow", 4, false, b"efgh");
    assert_eq!(aborted.state, State::Failed);
    assert_eq!(aborted.error, Some(Failure::WriteFailed));
    assert_eq!(aborted.bytes_received, 4);
    assert_eq!(dir.entries(), 0, "the partial file must be removed");
}

#[test]
fn host_defaults_check_free_space_and_allow_ordinary_uploads() {
    let dir = Directory::new();
    let mut receiver = FileTransferReceiver::with_limits(UploadLimits::host_default());
    assert_eq!(
        receiver
            .start(&upload("normal", "normal.txt", 4), Some(&dir.0))
            .state,
        State::Accepted
    );
    assert_eq!(
        receiver.chunk("normal", 0, true, b"data").state,
        State::Completed
    );
}
