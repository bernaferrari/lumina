//! Genuine receiver EOF and new-instance filesystem recovery tests.
//! Fixtures never mint a capability from a scan, path or declared byte count.
use super::ReceivedFileCatalog;
use crate::control::{FileStartPayload, FileTransferState};
use crate::file_transfer::{CommittedReceivedFile, FileTransferReceiver};
use std::fs::{self, File, FileTimes, OpenOptions};
use std::io::Write;
use std::os::unix::fs::{FileExt, MetadataExt, PermissionsExt, symlink};
use std::path::PathBuf;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};

const TEST_KEY: [u8; 32] = [0x3d; 32]; // deterministic synthetic fixture key; no real credential.
static NEXT: AtomicU64 = AtomicU64::new(1);

struct Fixture {
    root: PathBuf,
    incoming: PathBuf,
    catalog: PathBuf,
}
impl Fixture {
    fn new() -> Self {
        let root = std::env::temp_dir().join(format!(
            "lumina-durable-receipt-contract-{}-{}",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        ));
        fs::create_dir(&root).unwrap();
        fs::set_permissions(&root, fs::Permissions::from_mode(0o700)).unwrap();
        // macOS /var can be a trusted OS alias; fixtures use its resolved real root.
        let root = root.canonicalize().unwrap();
        let incoming = root.join("incoming");
        let catalog = root.join("received-catalog");
        for directory in [&incoming, &catalog] {
            fs::create_dir(directory).unwrap();
            fs::set_permissions(directory, fs::Permissions::from_mode(0o700)).unwrap();
        }
        Self {
            root,
            incoming,
            catalog,
        }
    }
    fn open(&self) -> ReceivedFileCatalog {
        ReceivedFileCatalog::open(&self.catalog, &self.incoming, &TEST_KEY).unwrap()
    }
    fn complete(&self, id: &str, name: &str, bytes: &[u8]) -> Arc<CommittedReceivedFile> {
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
        if bytes.is_empty() {
            assert_eq!(
                receiver.chunk(id, 0, true, bytes).state,
                FileTransferState::Completed
            );
        } else {
            let mut offset = 0;
            for chunk in bytes.chunks(8192) {
                let eof = offset + chunk.len() == bytes.len();
                let response = receiver.chunk(id, offset as u64, eof, chunk);
                assert_eq!(
                    response.state,
                    if eof {
                        FileTransferState::Completed
                    } else {
                        FileTransferState::Progress
                    }
                );
                offset += chunk.len();
            }
        }
        receiver
            .take_committed_file(id)
            .expect("Only genuine committed EOF mints this receipt")
    }
    fn record(&self) -> PathBuf {
        let records: Vec<_> = fs::read_dir(&self.catalog)
            .unwrap()
            .map(|entry| entry.unwrap().path())
            .filter(|path| path.extension().is_some_and(|extension| extension == "lrc"))
            .collect();
        assert_eq!(
            records.len(),
            1,
            "Fixture expects one genuinely published record"
        );
        records.into_iter().next().unwrap()
    }
}
impl Drop for Fixture {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.root);
    }
}
fn bytes_from(receipt: &CommittedReceivedFile) -> Vec<u8> {
    let mut bytes = Vec::new();
    loop {
        let chunk = receipt.read_at(bytes.len() as u64, 65536).unwrap();
        if chunk.is_empty() {
            break;
        }
        bytes.extend_from_slice(&chunk);
    }
    receipt.validate().unwrap();
    assert_eq!(bytes.len() as u64, receipt.size());
    bytes
}
fn assert_not_recovered(fixture: &Fixture) {
    if let Ok(catalog) = ReceivedFileCatalog::open(&fixture.catalog, &fixture.incoming, &TEST_KEY) {
        assert!(
            catalog.entries().is_empty(),
            "Invalid catalog data cannot mint a recovered local receipt"
        );
    }
}

#[test]
fn genuine_eof_reopens_in_new_catalog_instance_and_old_process_reader_is_closed() {
    let fixture = Fixture::new();
    let bytes: Vec<_> = (0..131_077).map(|index| (index % 251) as u8).collect();
    let first = fixture.open();
    let original = fixture.complete("real-completion", "report.txt", &bytes);
    let entry = first.commit("report.txt".into(), original.clone()).unwrap();
    assert_eq!(bytes_from(&first.open_receipt(&entry.id).unwrap()), bytes);
    let old_reader = first.open_receipt(&entry.id).unwrap();
    first.close_readers();
    assert!(
        old_reader.read_at(0, 16).is_err(),
        "Shutdown must close/revoke process readers"
    );
    drop(first);
    let second = fixture.open();
    let recovered = second.entries();
    assert_eq!(recovered.len(), 1);
    assert_eq!(recovered[0].id, entry.id);
    assert_eq!(recovered[0].name, "report.txt");
    assert_eq!(recovered[0].size, bytes.len() as u64);
    assert_eq!(bytes_from(&second.open_receipt(&entry.id).unwrap()), bytes);
    assert_eq!(
        fs::read(fixture.incoming.join("report.txt")).unwrap(),
        bytes
    );
}

#[test]
fn zero_bytes_and_unicode_name_recover_from_authentic_completions() {
    let fixture = Fixture::new();
    let first = fixture.open();
    let zero = first
        .commit(
            "empty.txt".into(),
            fixture.complete("zero", "empty.txt", b""),
        )
        .unwrap();
    let unicode = first
        .commit(
            "résumé-🐧.txt".into(),
            fixture.complete("unicode", "résumé-🐧.txt", b"actual unicode filename"),
        )
        .unwrap();
    drop(first);
    let second = fixture.open();
    assert_eq!(second.entries().len(), 2);
    assert!(bytes_from(&second.open_receipt(&zero.id).unwrap()).is_empty());
    assert_eq!(
        bytes_from(&second.open_receipt(&unicode.id).unwrap()),
        b"actual unicode filename"
    );
    assert!(
        second
            .entries()
            .iter()
            .any(|entry| entry.name == "résumé-🐧.txt")
    );
}

#[test]
fn scanning_full_size_files_or_temporary_metadata_cannot_authorize_recovery() {
    let fixture = Fixture::new();
    let full_size = fixture.incoming.join("looks-complete.txt");
    fs::write(&full_size, b"not a committed receiver capability").unwrap();
    let arbitrary = fixture.catalog.join("receipt-not-a-record.lrc");
    fs::write(
        &arbitrary,
        b"{\"kind\":\"file\",\"size\":34,\"leaf\":\"looks-complete.txt\"}",
    )
    .unwrap();
    let temporary = fixture.catalog.join("receipt-stale.lrc.tmp");
    fs::write(&temporary, b"partial journal bytes").unwrap();
    assert_not_recovered(&fixture);
    assert_eq!(
        fs::read(full_size).unwrap(),
        b"not a committed receiver capability"
    );
    assert!(
        arbitrary.exists() && temporary.exists(),
        "Foreign/partial files are not our cleanup authority"
    );
}

#[test]
fn full_byte_count_without_eof_is_not_a_recovered_completion() {
    let fixture = Fixture::new();
    let mut receiver = FileTransferReceiver::default();
    let start = FileStartPayload {
        transfer_id: "no-eof".into(),
        file_name: "partial.txt".into(),
        total_bytes: 4,
        direction: "download".into(),
        remote_path: None,
    };
    assert_eq!(
        receiver.start(&start, Some(&fixture.incoming)).state,
        FileTransferState::Accepted
    );
    assert_eq!(
        receiver.chunk("no-eof", 0, false, b"full").state,
        FileTransferState::Progress
    );
    assert!(receiver.take_committed_file("no-eof").is_none());
    let catalog = fixture.open();
    assert!(catalog.entries().is_empty());
    assert_eq!(
        fs::read(fixture.incoming.join("partial.txt")).unwrap(),
        b"full"
    );
    drop(receiver);
    assert!(
        !fixture.incoming.join("partial.txt").exists(),
        "Actual receiver owns partial cleanup"
    );
}

#[test]
fn same_name_same_size_same_bytes_foreign_file_does_not_replace_original_authority() {
    let fixture = Fixture::new();
    let first = fixture.open();
    let entry = first
        .commit(
            "original.txt".into(),
            fixture.complete("replace", "original.txt", b"original bytes"),
        )
        .unwrap();
    drop(first);
    let original = fixture.incoming.join("original.txt");
    let moved = fixture.root.join("saved-original.txt");
    fs::rename(&original, &moved).unwrap();
    fs::write(&original, b"original bytes").unwrap();
    let second = fixture.open();
    assert!(second.open_receipt(&entry.id).is_err());
    assert_eq!(fs::read(original).unwrap(), b"original bytes");
    assert_eq!(fs::read(moved).unwrap(), b"original bytes");
    assert!(
        second.entries().iter().any(|known| known.id == entry.id),
        "Changed file is not absent/forgotten"
    );
}

#[test]
fn received_leaf_symlink_is_rejected_and_target_preserved() {
    let fixture = Fixture::new();
    let first = fixture.open();
    let entry = first
        .commit(
            "original.txt".into(),
            fixture.complete("symlink", "original.txt", b"original bytes"),
        )
        .unwrap();
    drop(first);
    let original = fixture.incoming.join("original.txt");
    let held = fixture.root.join("held-original.txt");
    fs::rename(&original, &held).unwrap();
    let foreign = fixture.root.join("foreign.txt");
    fs::write(&foreign, b"foreign bytes!").unwrap();
    symlink(&foreign, &original).unwrap();
    let second = fixture.open();
    assert!(second.open_receipt(&entry.id).is_err());
    assert_eq!(fs::read(foreign).unwrap(), b"foreign bytes!");
    assert_eq!(fs::read(held).unwrap(), b"original bytes");
}

#[test]
fn configured_incoming_root_replacement_or_symlink_cannot_restore_authority() {
    let fixture = Fixture::new();
    let first = fixture.open();
    first
        .commit(
            "original.txt".into(),
            fixture.complete("root", "original.txt", b"original bytes"),
        )
        .unwrap();
    drop(first);
    let held_root = fixture.root.join("held-incoming");
    fs::rename(&fixture.incoming, &held_root).unwrap();
    fs::create_dir(&fixture.incoming).unwrap();
    fs::set_permissions(&fixture.incoming, fs::Permissions::from_mode(0o700)).unwrap();
    fs::write(fixture.incoming.join("original.txt"), b"original bytes").unwrap();
    assert!(ReceivedFileCatalog::open(&fixture.catalog, &fixture.incoming, &TEST_KEY).is_err());
    assert_eq!(
        fs::read(held_root.join("original.txt")).unwrap(),
        b"original bytes"
    );
    fs::remove_file(fixture.incoming.join("original.txt")).unwrap();
    fs::remove_dir(&fixture.incoming).unwrap();
    symlink(&held_root, &fixture.incoming).unwrap();
    assert!(ReceivedFileCatalog::open(&fixture.catalog, &fixture.incoming, &TEST_KEY).is_err());
    assert_eq!(
        fs::read(held_root.join("original.txt")).unwrap(),
        b"original bytes"
    );
}

#[test]
fn copied_authentic_ciphertext_on_foreign_record_inode_is_not_a_recovery_capability() {
    let fixture = Fixture::new();
    let first = fixture.open();
    first
        .commit(
            "original.txt".into(),
            fixture.complete("copied-record", "original.txt", b"original bytes"),
        )
        .unwrap();
    let record = fixture.record();
    let ciphertext = fs::read(&record).unwrap();
    drop(first);
    let moved_record = fixture.root.join("authentic-record.lrc");
    fs::rename(&record, &moved_record).unwrap();
    let mut foreign = OpenOptions::new()
        .create_new(true)
        .write(true)
        .open(&record)
        .unwrap();
    foreign.write_all(&ciphertext).unwrap();
    foreign.sync_all().unwrap();
    fs::set_permissions(&record, fs::Permissions::from_mode(0o600)).unwrap();
    assert_not_recovered(&fixture);
    assert_eq!(fs::read(&record).unwrap(), ciphertext);
    assert_eq!(fs::read(moved_record).unwrap(), ciphertext);
    assert_eq!(
        fs::read(fixture.incoming.join("original.txt")).unwrap(),
        b"original bytes"
    );
}

#[test]
fn unchanged_size_edit_with_restored_mtime_does_not_recover_original_content() {
    let fixture = Fixture::new();
    let first = fixture.open();
    let entry = first
        .commit(
            "original.txt".into(),
            fixture.complete("edit", "original.txt", b"original bytes"),
        )
        .unwrap();
    let path = fixture.incoming.join("original.txt");
    let modified = fs::metadata(&path).unwrap().modified().unwrap();
    drop(first);
    let mut file = OpenOptions::new().write(true).open(&path).unwrap();
    file.write_all(b"different data").unwrap();
    file.set_times(FileTimes::new().set_modified(modified))
        .unwrap();
    file.sync_all().unwrap();
    assert_eq!(fs::metadata(&path).unwrap().len(), entry.size);
    assert_eq!(fs::metadata(&path).unwrap().modified().unwrap(), modified);
    let second = fixture.open();
    assert!(second.open_receipt(&entry.id).is_err());
    assert_eq!(fs::read(path).unwrap(), b"different data");
    assert!(
        second.entries().iter().any(|known| known.id == entry.id),
        "Validation failure must preserve explicit retry/Forget"
    );
}

#[test]
fn corrupt_record_and_wrong_device_key_do_not_overwrite_state_or_originals() {
    let fixture = Fixture::new();
    let first = fixture.open();
    first
        .commit(
            "original.txt".into(),
            fixture.complete("corrupt", "original.txt", b"original bytes"),
        )
        .unwrap();
    let record = fixture.record();
    let saved = fs::read(&record).unwrap();
    drop(first);
    assert!(ReceivedFileCatalog::open(&fixture.catalog, &fixture.incoming, &[0xa1; 32]).is_err());
    assert_eq!(fs::read(&record).unwrap(), saved);
    let mut corrupted = saved.clone();
    let index = corrupted.len() / 2;
    corrupted[index] ^= 0x80;
    fs::write(&record, &corrupted).unwrap();
    assert_not_recovered(&fixture);
    assert_eq!(fs::read(&record).unwrap(), corrupted);
    assert_eq!(
        fs::read(fixture.incoming.join("original.txt")).unwrap(),
        b"original bytes"
    );
    fs::write(&record, &saved[..saved.len() / 2]).unwrap();
    assert_not_recovered(&fixture);
    assert_eq!(fs::read(&record).unwrap(), saved[..saved.len() / 2]);
}

#[test]
fn confirmed_forget_is_absent_in_new_instance_but_original_and_saved_user_copy_survive() {
    let fixture = Fixture::new();
    let first = fixture.open();
    let entry = first
        .commit(
            "original.txt".into(),
            fixture.complete("forget", "original.txt", b"original bytes"),
        )
        .unwrap();
    let acquired = first.open_receipt(&entry.id).unwrap();
    let saved_user_copy = fixture.root.join("user-chosen-copy.txt");
    fs::write(&saved_user_copy, bytes_from(&acquired)).unwrap();
    File::open(&saved_user_copy).unwrap().sync_all().unwrap();
    first.forget(&entry.id).unwrap();
    assert!(acquired.read_at(0, 16).is_err());
    drop(first);
    let second = fixture.open();
    assert!(second.entries().is_empty());
    assert!(second.open_receipt(&entry.id).is_err());
    assert_eq!(
        fs::read(fixture.incoming.join("original.txt")).unwrap(),
        b"original bytes"
    );
    assert_eq!(fs::read(saved_user_copy).unwrap(), b"original bytes");
}

#[test]
fn forget_rejects_replaced_record_and_never_unlinks_foreign_bytes() {
    let fixture = Fixture::new();
    let catalog = fixture.open();
    let entry = catalog
        .commit(
            "original.txt".into(),
            fixture.complete("foreign-forget", "original.txt", b"original bytes"),
        )
        .unwrap();
    let record = fixture.record();
    let authentic = fixture.root.join("held-authentic-record.lrc");
    fs::rename(&record, &authentic).unwrap();
    fs::write(&record, b"foreign record bytes").unwrap();
    assert!(
        catalog.forget(&entry.id).is_err(),
        "Foreign record cannot be acknowledged as durably removed"
    );
    assert_eq!(fs::read(record).unwrap(), b"foreign record bytes");
    assert!(authentic.exists());
    assert_eq!(
        fs::read(fixture.incoming.join("original.txt")).unwrap(),
        b"original bytes"
    );
}

#[test]
fn authenticated_wrong_digest_rejects_with_all_source_fingerprint_fields_unchanged() {
    let fixture = Fixture::new();
    let first = fixture.open();
    let entry = first
        .commit(
            "original.txt".into(),
            fixture.complete("digest-control", "original.txt", b"original bytes"),
        )
        .unwrap();
    let source_path = fixture.incoming.join("original.txt");
    let fingerprint = |metadata: &fs::Metadata| {
        (
            metadata.dev(),
            metadata.ino(),
            metadata.uid(),
            metadata.len(),
            metadata.mtime(),
            metadata.mtime_nsec(),
            metadata.ctime(),
            metadata.ctime_nsec(),
        )
    };
    let before = fingerprint(&fs::metadata(&source_path).unwrap());
    let (mut record, descriptor) = {
        let state = first.state.lock();
        let owned = state
            .entries
            .iter()
            .find(|owned| owned.record.id == entry.id)
            .unwrap();
        (owned.record.clone(), owned.record_file.clone())
    };
    // Trusted private test mutation, resealed with the fixture key. No production witness import/mutation function.
    // This retains the authentic record inode and every source stat field; only digest verification can reject.
    record.file.sha256[0] ^= 0x80;
    let sealed = first.cipher.seal(&record).unwrap();
    descriptor.set_len(sealed.len() as u64).unwrap();
    let mut offset = 0;
    while offset < sealed.len() {
        let count = descriptor
            .write_at(&sealed[offset..], offset as u64)
            .unwrap();
        assert_ne!(count, 0);
        offset += count;
    }
    descriptor.sync_all().unwrap();
    drop(descriptor);
    drop(first);
    let second = fixture.open();
    assert_eq!(
        second.entries().len(),
        1,
        "Authenticity/identity guards passed before the independent content check"
    );
    assert!(second.open_receipt(&entry.id).is_err());
    assert_eq!(fingerprint(&fs::metadata(&source_path).unwrap()), before);
    assert_eq!(fs::read(source_path).unwrap(), b"original bytes");
}

#[test]
fn publication_parent_sync_failure_withholds_success_and_retries_same_owned_record() {
    let fixture = Fixture::new();
    let catalog = fixture.open();
    let original = fixture.complete("publication-sync", "original.txt", b"original bytes");
    catalog.sync_probe.failures.store(1, Ordering::Release);
    assert!(
        catalog
            .commit("original.txt".into(), original.clone())
            .is_err()
    );
    assert!(
        catalog.entries().is_empty(),
        "Unconfirmed durability cannot publish a recovered UI row"
    );
    let record_path = fixture.record();
    let recorded_identity = (
        fs::metadata(&record_path).unwrap().dev(),
        fs::metadata(&record_path).unwrap().ino(),
    );
    let entry = catalog.commit("original.txt".into(), original).unwrap();
    assert_eq!(
        fixture.record(),
        record_path,
        "Retry cannot create a second record"
    );
    assert_eq!(
        (
            fs::metadata(&record_path).unwrap().dev(),
            fs::metadata(&record_path).unwrap().ino()
        ),
        recorded_identity
    );
    let parents = catalog.sync_probe.parents.lock().clone();
    assert_eq!(parents.len(), 2);
    assert_eq!(
        parents[0], parents[1],
        "Exact held parent owns both fsync attempts"
    );
    drop(catalog);
    let recovered = fixture.open();
    assert_eq!(
        bytes_from(&recovered.open_receipt(&entry.id).unwrap()),
        b"original bytes"
    );
}

#[test]
fn unlinked_forget_parent_sync_failure_is_not_absence_and_retries_exact_parent() {
    let fixture = Fixture::new();
    let catalog = fixture.open();
    let entry = catalog
        .commit(
            "original.txt".into(),
            fixture.complete("forget-sync", "original.txt", b"original bytes"),
        )
        .unwrap();
    let acquired = catalog.open_receipt(&entry.id).unwrap();
    let record_path = fixture.record();
    catalog.sync_probe.parents.lock().clear();
    catalog.sync_probe.failures.store(1, Ordering::Release);
    let failure = catalog.forget(&entry.id).unwrap_err();
    assert_ne!(
        failure.kind(),
        std::io::ErrorKind::NotFound,
        "Unconfirmed removal must not be mapped to already absent"
    );
    assert!(
        !record_path.exists(),
        "Actual anchored unlink succeeded before injected parent sync failure"
    );
    assert_eq!(
        catalog.entries().len(),
        1,
        "Retry ownership remains visible until confirmed parent sync"
    );
    assert!(
        acquired.read_at(0, 16).is_err(),
        "Existing readers are immediately revoked"
    );
    assert_eq!(
        catalog.open_receipt(&entry.id).unwrap_err().kind(),
        std::io::ErrorKind::WouldBlock
    );
    catalog.forget(&entry.id).unwrap();
    let parents = catalog.sync_probe.parents.lock().clone();
    assert_eq!(parents.len(), 2);
    assert_eq!(parents[0], parents[1]);
    drop(catalog);
    assert!(fixture.open().entries().is_empty());
    assert_eq!(
        fs::read(fixture.incoming.join("original.txt")).unwrap(),
        b"original bytes"
    );
}

#[test]
fn reversible_incoming_directory_permission_failure_preserves_authenticated_entry_for_retry() {
    let fixture = Fixture::new();
    let first = fixture.open();
    let entry = first
        .commit(
            "original.txt".into(),
            fixture.complete("permissions", "original.txt", b"original bytes"),
        )
        .unwrap();
    drop(first);
    let second = fixture.open();
    let source = fixture.incoming.join("original.txt");
    let fingerprint = |metadata: &fs::Metadata| {
        (
            metadata.dev(),
            metadata.ino(),
            metadata.len(),
            metadata.mtime(),
            metadata.mtime_nsec(),
            metadata.ctime(),
            metadata.ctime_nsec(),
        )
    };
    let before = fingerprint(&fs::metadata(&source).unwrap());
    fs::set_permissions(&fixture.incoming, fs::Permissions::from_mode(0o000)).unwrap();
    let failed = second.open_receipt(&entry.id).is_err();
    fs::set_permissions(&fixture.incoming, fs::Permissions::from_mode(0o700)).unwrap();
    assert!(failed);
    assert_eq!(second.entries().len(), 1);
    assert_eq!(fingerprint(&fs::metadata(&source).unwrap()), before);
    assert_eq!(
        bytes_from(&second.open_receipt(&entry.id).unwrap()),
        b"original bytes"
    );
}

#[test]
fn private_cache_completion_cannot_be_published_as_an_ordinary_durable_download() {
    let fixture = Fixture::new();
    let namespace =
        Arc::new(crate::file_transfer::PrivateReceiveDirectory::create_in(&fixture.root).unwrap());
    let mut receiver = FileTransferReceiver::default();
    let start = FileStartPayload {
        transfer_id: "private-cache".into(),
        file_name: "private.txt".into(),
        total_bytes: 4,
        direction: "download".into(),
        remote_path: None,
    };
    assert_eq!(
        receiver.start_private(&start, namespace.clone()).state,
        FileTransferState::Accepted
    );
    assert_eq!(
        receiver.chunk("private-cache", 0, true, b"data").state,
        FileTransferState::Completed
    );
    let private_receipt = receiver.take_committed_file("private-cache").unwrap();
    let catalog = fixture.open();
    assert_eq!(
        catalog
            .commit("private.txt".into(), private_receipt.clone())
            .unwrap_err()
            .kind(),
        std::io::ErrorKind::PermissionDenied
    );
    assert!(catalog.entries().is_empty());
    assert_eq!(
        bytes_from(&private_receipt),
        b"data",
        "Failed durability promotion cannot consume private source data"
    );
    private_receipt.consume_private_staging().unwrap();
    namespace.retire().unwrap();
}

#[test]
fn fresh_catalog_creation_is_anchored_private_and_existing_directory_is_not_repaired() {
    let disk = Fixture::new();
    let fresh = disk.root.join("fresh-receipts");
    let catalog = ReceivedFileCatalog::create_or_open(&fresh, &disk.incoming, &TEST_KEY).unwrap();
    assert!(catalog.entries().is_empty());
    assert_eq!(
        std::fs::symlink_metadata(&fresh).unwrap().mode() & 0o777,
        0o700
    );
    drop(catalog);
    std::fs::set_permissions(&fresh, std::fs::Permissions::from_mode(0o750)).unwrap();
    assert!(ReceivedFileCatalog::create_or_open(&fresh, &disk.incoming, &TEST_KEY).is_err());
    assert_eq!(
        std::fs::symlink_metadata(&fresh).unwrap().mode() & 0o777,
        0o750
    );
}
#[test]
fn preexisting_catalog_symlink_or_file_is_never_adopted_or_overwritten() {
    let disk = Fixture::new();
    let fresh = disk.root.join("fresh-receipts");
    let foreign = disk.root.join("foreign-catalog");
    std::fs::create_dir(&foreign).unwrap();
    std::os::unix::fs::symlink(&foreign, &fresh).unwrap();
    assert!(ReceivedFileCatalog::create_or_open(&fresh, &disk.incoming, &TEST_KEY).is_err());
    assert!(
        std::fs::symlink_metadata(&fresh)
            .unwrap()
            .file_type()
            .is_symlink()
    );
    std::fs::remove_file(&fresh).unwrap();
    std::fs::write(&fresh, b"foreign bytes").unwrap();
    assert!(ReceivedFileCatalog::create_or_open(&fresh, &disk.incoming, &TEST_KEY).is_err());
    assert_eq!(std::fs::read(fresh).unwrap(), b"foreign bytes");
}
