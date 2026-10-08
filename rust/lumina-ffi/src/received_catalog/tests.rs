//! Genuine native EOF + disk/new-owner recovery. No network, credential vault or incoming scan.
use super::*;
use lumina_core::{
    control::{FileStartPayload, FileTransferState},
    file_transfer::FileTransferReceiver,
};
use std::fs::{self, OpenOptions};
use std::os::unix::fs::{symlink, FileExt, PermissionsExt};
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
static NEXT: AtomicU64 = AtomicU64::new(1);
const KEY: [u8; 32] = [37; 32];
struct Disk {
    root: PathBuf,
    incoming: PathBuf,
    journal: PathBuf,
}
impl Disk {
    fn new() -> Self {
        let root = std::env::temp_dir().canonicalize().unwrap().join(format!(
            "lumina-catalog-ffi-{}-{}",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        ));
        fs::create_dir(&root).unwrap();
        let incoming = root.join("incoming");
        let journal = root.join("receipts");
        fs::create_dir(&incoming).unwrap();
        fs::create_dir(&journal).unwrap();
        for path in [&root, &incoming, &journal] {
            fs::set_permissions(path, fs::Permissions::from_mode(0o700)).unwrap();
        }
        Self {
            root,
            incoming,
            journal,
        }
    }
    fn open(&self) -> Arc<LocalReceivedCatalog> {
        open_local_received_catalog(
            self.journal.to_str().unwrap().into(),
            self.incoming.to_str().unwrap().into(),
            KEY.to_vec(),
        )
        .unwrap()
    }
    fn eof(&self, id: &str, name: &str, bytes: &[u8]) -> Arc<CommittedReceivedFile> {
        let mut receiver = FileTransferReceiver::default();
        let start = FileStartPayload {
            transfer_id: id.into(),
            file_name: name.into(),
            total_bytes: bytes.len() as u64,
            direction: "download".into(),
            remote_path: None,
        };
        assert_eq!(
            receiver.start(&start, Some(&self.incoming)).state,
            FileTransferState::Accepted
        );
        let split = bytes.len() / 2;
        assert_eq!(
            receiver.chunk(id, 0, false, &bytes[..split]).state,
            FileTransferState::Progress
        );
        assert_eq!(
            receiver
                .chunk(id, split as u64, true, &bytes[split..])
                .state,
            FileTransferState::Completed
        );
        receiver.take_committed_file(id).unwrap()
    }
}
impl Drop for Disk {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.root);
    }
}
fn read(reader: &ReceivedFile) -> Vec<u8> {
    let mut result = Vec::new();
    loop {
        let next = reader.read_chunk(7).unwrap();
        if next.is_empty() {
            break;
        }
        result.extend(next);
    }
    reader.validate().unwrap();
    result
}
#[test]
fn genuine_eof_close_then_new_native_owner_restores_offline_with_fresh_token() {
    let disk = Disk::new();
    let bytes = "actual EOF, offline ä🐧".as_bytes();
    let receipt = disk.eof("authentic-1", "report-ä.txt", bytes);
    let original = disk.open();
    let completed = original
        .commit_receipt("report-ä.txt".into(), receipt.clone())
        .unwrap();
    let old_reader = original
        .open_file(completed.completion_token.clone())
        .unwrap();
    assert_eq!(read(&old_reader), bytes);
    original.shutdown();
    assert!(old_reader.read_chunk(7).is_err());
    assert!(matches!(
        original.files(),
        Err(LuminaFfiError::InvalidInput(_))
    ));
    drop(old_reader);
    drop(original);
    let recovered = disk.open();
    let rows = recovered.files().unwrap();
    assert_eq!(rows.len(), 1);
    assert_eq!(rows[0].catalog_id, completed.catalog_id);
    assert_ne!(rows[0].completion_token, completed.completion_token);
    assert_eq!(rows[0].name, "report-ä.txt");
    assert_eq!(rows[0].size, bytes.len() as u64);
    assert!(matches!(
        recovered.open_file(completed.completion_token),
        Err(LuminaFfiError::FileTransfer)
    ));
    assert!(matches!(
        recovered.open_file(rows[0].catalog_id.clone()),
        Err(LuminaFfiError::FileTransfer)
    ));
    assert!(matches!(
        recovered.open_file(disk.incoming.join("report-ä.txt").to_str().unwrap().into()),
        Err(LuminaFfiError::FileTransfer)
    ));
    assert_eq!(
        read(
            &recovered
                .open_file(rows[0].completion_token.clone())
                .unwrap()
        ),
        bytes
    );
    assert_eq!(fs::read(disk.incoming.join("report-ä.txt")).unwrap(), bytes);
}
#[test]
fn exact_forget_revokes_readers_survives_new_owner_and_keeps_original_and_saved_copy() {
    let disk = Disk::new();
    let bytes = b"chosen save must stay";
    let owner = disk.open();
    let receipt = disk.eof("authentic-2", "source.txt", bytes);
    let entry = owner.commit_receipt("source.txt".into(), receipt).unwrap();
    let held = owner.open_file(entry.completion_token.clone()).unwrap();
    let chosen = disk.root.join("user-save.txt");
    fs::write(&chosen, read(&held)).unwrap();
    owner.forget_file(entry.completion_token.clone()).unwrap();
    assert!(held.read_chunk(7).is_err());
    assert!(owner.files().unwrap().is_empty());
    assert!(matches!(
        owner.forget_file(entry.completion_token),
        Err(LuminaFfiError::FileTransfer)
    ));
    owner.shutdown();
    drop(owner);
    drop(held);
    assert!(disk.open().files().unwrap().is_empty());
    assert_eq!(fs::read(disk.incoming.join("source.txt")).unwrap(), bytes);
    assert_eq!(fs::read(chosen).unwrap(), bytes);
}
#[test]
fn recovered_source_replacement_is_retryable_not_absent_and_foreign_bytes_survive_forget() {
    let disk = Disk::new();
    let bytes = b"original authentic bytes";
    let original = disk.open();
    let receipt = disk.eof("authentic-3", "source.txt", bytes);
    original
        .commit_receipt("source.txt".into(), receipt)
        .unwrap();
    original.shutdown();
    drop(original);
    let owner = disk.open();
    let row = owner.files().unwrap().remove(0);
    let source = disk.incoming.join("source.txt");
    let held_original = disk.root.join("original-held.txt");
    fs::rename(&source, &held_original).unwrap();
    fs::write(&source, bytes).unwrap();
    fs::set_permissions(&source, fs::Permissions::from_mode(0o600)).unwrap();
    assert!(matches!(
        owner.open_file(row.completion_token.clone()),
        Err(LuminaFfiError::InvalidInput(_))
    ));
    assert_eq!(owner.files().unwrap(), vec![row.clone()]);
    owner.forget_file(row.completion_token).unwrap();
    assert_eq!(fs::read(source).unwrap(), bytes);
    assert_eq!(fs::read(held_original).unwrap(), bytes);
}
#[test]
fn same_size_content_edit_or_symlink_never_opens_as_a_recovered_source() {
    for symlink_replacement in [false, true] {
        let disk = Disk::new();
        let bytes = b"genuine same-size data";
        let original = disk.open();
        let receipt = disk.eof("authentic-4", "source.txt", bytes);
        original
            .commit_receipt("source.txt".into(), receipt)
            .unwrap();
        original.shutdown();
        drop(original);
        let owner = disk.open();
        let row = owner.files().unwrap().remove(0);
        let source = disk.incoming.join("source.txt");
        if symlink_replacement {
            fs::remove_file(&source).unwrap();
            let outside = disk.root.join("outside.txt");
            fs::write(&outside, bytes).unwrap();
            symlink(&outside, &source).unwrap();
        } else {
            let file = OpenOptions::new().write(true).open(&source).unwrap();
            file.write_all_at(b"M", 0).unwrap();
            file.sync_all().unwrap();
        }
        assert!(matches!(
            owner.open_file(row.completion_token.clone()),
            Err(LuminaFfiError::InvalidInput(_))
        ));
        assert_eq!(owner.files().unwrap(), vec![row]);
    }
}
#[test]
fn wrong_key_or_corrupt_private_record_fails_non_destructively_instead_of_empty_history() {
    let disk = Disk::new();
    let owner = disk.open();
    let receipt = disk.eof("authentic-5", "source.txt", b"kept original");
    owner.commit_receipt("source.txt".into(), receipt).unwrap();
    owner.shutdown();
    drop(owner);
    let record = fs::read_dir(&disk.journal)
        .unwrap()
        .map(|entry| entry.unwrap().path())
        .find(|entry| {
            entry
                .extension()
                .is_some_and(|extension| extension == "lrc")
        })
        .unwrap();
    let ciphertext = fs::read(&record).unwrap();
    assert!(matches!(
        open_local_received_catalog(
            disk.journal.to_str().unwrap().into(),
            disk.incoming.to_str().unwrap().into(),
            vec![73; 32]
        ),
        Err(LuminaFfiError::InvalidInput(_))
    ));
    assert_eq!(fs::read(&record).unwrap(), ciphertext);
    OpenOptions::new()
        .write(true)
        .open(&record)
        .unwrap()
        .write_all_at(b"X", 0)
        .unwrap();
    let corrupt = fs::read(&record).unwrap();
    assert!(matches!(
        open_local_received_catalog(
            disk.journal.to_str().unwrap().into(),
            disk.incoming.to_str().unwrap().into(),
            KEY.to_vec()
        ),
        Err(LuminaFfiError::InvalidInput(_))
    ));
    assert_eq!(fs::read(&record).unwrap(), corrupt);
    assert_eq!(
        fs::read(disk.incoming.join("source.txt")).unwrap(),
        b"kept original"
    );
}
#[test]
fn full_capacity_preserves_all_receipts_and_extra_genuine_completion_for_explicit_retry() {
    let disk = Disk::new();
    let owner = disk.open();
    let mut rows = Vec::new();
    for index in 0..64 {
        let name = format!("source-{index}.txt");
        let receipt = disk.eof(&format!("eof-{index}"), &name, b"authentic");
        rows.push(owner.commit_receipt(name, receipt).unwrap());
    }
    let extra = disk.eof("eof-extra", "extra.txt", b"pending actual EOF");
    assert!(matches!(
        owner.commit_receipt("extra.txt".into(), extra.clone()),
        Err(LuminaFfiError::InvalidInput(_))
    ));
    assert_eq!(owner.files().unwrap().len(), 64);
    assert_eq!(
        read(&owner.open_file(rows[0].completion_token.clone()).unwrap()),
        b"authentic"
    );
    assert_eq!(extra.read_at(0, 65_536).unwrap(), b"pending actual EOF");
    owner.forget_file(rows[0].completion_token.clone()).unwrap();
    let completed = owner.commit_receipt("extra.txt".into(), extra).unwrap();
    assert_eq!(owner.files().unwrap().len(), 64);
    assert_eq!(
        read(&owner.open_file(completed.completion_token).unwrap()),
        b"pending actual EOF"
    );
}
#[test]
fn untrusted_full_size_incoming_file_and_partial_byte_count_never_create_recovery_rows() {
    let disk = Disk::new();
    fs::write(disk.incoming.join("untrusted.txt"), b"same-size file").unwrap();
    let mut receiver = FileTransferReceiver::default();
    let start = FileStartPayload {
        transfer_id: "partial-1".into(),
        file_name: "partial.txt".into(),
        total_bytes: 4,
        direction: "download".into(),
        remote_path: None,
    };
    assert_eq!(
        receiver.start(&start, Some(&disk.incoming)).state,
        FileTransferState::Accepted
    );
    assert_eq!(
        receiver.chunk("partial-1", 0, false, b"full").state,
        FileTransferState::Progress
    );
    assert!(receiver.take_committed_file("partial-1").is_none());
    let owner = disk.open();
    assert!(owner.files().unwrap().is_empty());
    owner.shutdown();
    drop(owner);
    assert!(disk.open().files().unwrap().is_empty());
    assert_eq!(
        fs::read(disk.incoming.join("untrusted.txt")).unwrap(),
        b"same-size file"
    );
}
