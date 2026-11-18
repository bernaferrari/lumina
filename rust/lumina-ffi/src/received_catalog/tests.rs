//! Genuine native EOF + disk/new-owner recovery. No network, credential vault or incoming scan.
use super::*;
use lumina_core::{
    control::{FileStartPayload, FileTransferState},
    file_transfer::FileTransferReceiver,
};
use std::fs::{self, OpenOptions};
use std::os::unix::fs::{FileExt, PermissionsExt, symlink};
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
fn native_downloads_with_duplicate_names_reopen_and_retired_pulls_leave_no_file() {
    let disk = Disk::new();
    let owner = disk.open();
    let request = || {
        let (reservation, incoming) = owner.reserve_local_download().unwrap();
        crate::received_download::LocalDownload::new("duplicate.txt".into(), reservation, incoming)
    };
    for mut bytes in [b"first".as_slice(), b"second".as_slice()] {
        let len = bytes.len();
        let mut complete = request().read(&mut bytes, len as u64, || true).unwrap();
        let record =
            crate::received_download::await_publication(complete.admit().unwrap()).unwrap();
        assert_eq!(record.bytes, len as u64);
        assert!(record.completion_token.is_some());
    }
    let count = || fs::read_dir(&disk.incoming).unwrap().count();
    assert_eq!(count(), 2);
    assert!(
        request()
            .read(&mut b"short".as_slice(), 20, || true)
            .is_err()
    );
    assert!(
        request()
            .read(&mut b"cancelled".as_slice(), 9, || false)
            .is_err()
    );
    let abandoned = request()
        .read(&mut b"abandoned".as_slice(), 9, || true)
        .unwrap();
    assert_eq!(count(), 3);
    drop(abandoned);
    assert_eq!(count(), 2);

    owner.shutdown().unwrap();
    drop(owner);
    let reopened = disk.open();
    let mut saved = reopened
        .files()
        .unwrap()
        .into_iter()
        .map(|entry| {
            assert_eq!(entry.name, "duplicate.txt");
            read(&reopened.open_file(entry.completion_token).unwrap())
        })
        .collect::<Vec<_>>();
    saved.sort();
    assert_eq!(saved, [b"first".to_vec(), b"second".to_vec()]);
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
    original.shutdown().unwrap();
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
    owner.shutdown().unwrap();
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
    original.shutdown().unwrap();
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
        original.shutdown().unwrap();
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
    owner.shutdown().unwrap();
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
    owner.shutdown().unwrap();
    drop(owner);
    assert!(disk.open().files().unwrap().is_empty());
    assert_eq!(
        fs::read(disk.incoming.join("untrusted.txt")).unwrap(),
        b"same-size file"
    );
}

fn live_transport() -> (
    crate::transport_registry::TransportRegistry,
    crate::transport_registry::TransportLease,
) {
    let mut registry = crate::transport_registry::TransportRegistry::default();
    let transport = registry
        .open(
            crate::engine::SessionLease::new(98231),
            crate::transport_registry::NativeTransportKind::Quic,
        )
        .unwrap();
    (registry, transport)
}
#[test]
fn eight_reservations_are_bounded_and_retirement_before_acceptance_cannot_publish() {
    let disk = Disk::new();
    let catalog = disk.open();
    let (mut registry, transport) = live_transport();
    let mut reservations = Vec::new();
    for _ in 0..8 {
        reservations.push(catalog.supervisor.reserve(transport.generation()).unwrap());
    }
    assert!(matches!(
        catalog.supervisor.reserve(transport.generation()),
        Err(LuminaFfiError::InvalidInput(_))
    ));
    assert!(catalog.files().unwrap().is_empty());
    let receipt = disk.eof(
        "retired-before-acceptance",
        "source.txt",
        b"real but not app accepted",
    );
    let owner = Mutex::new(true);
    let task = Mutex::new(true);
    registry.close(&transport);
    let (sent, finished) = std::sync::mpsc::channel();
    assert!(!reservations[0].accept(
        &transport,
        &owner,
        &task,
        "source.txt".into(),
        receipt.clone(),
        Arc::new(move |result| {
            let _ = sent.send(result);
        })
    ));
    assert!(finished.try_recv().is_err());
    assert!(catalog.files().unwrap().is_empty());
    assert_eq!(
        receipt.read_at(0, 65_536).unwrap(),
        b"real but not app accepted"
    );
    drop(reservations);
    catalog.shutdown().unwrap();
    assert!(disk.open().files().unwrap().is_empty());
}
#[test]
fn accepted_eof_has_free_memory_gates_and_real_close_waits_for_actual_io_worker() {
    let disk = Disk::new();
    let catalog = disk.open();
    let (mut registry, transport) = live_transport();
    let reservation = catalog.supervisor.reserve(transport.generation()).unwrap();
    let held = catalog.supervisor.hold_next_io();
    let receipt = disk.eof(
        "accepted-before-retirement",
        "source.txt",
        b"authentic accepted EOF",
    );
    let owner = Mutex::new(true);
    let task = Mutex::new(true);
    let (sent, finished) = std::sync::mpsc::channel();
    assert!(reservation.accept(
        &transport,
        &owner,
        &task,
        "source.txt".into(),
        receipt,
        Arc::new(move |result| {
            let _ = sent.send(result);
        })
    ));
    let entered = held.wait_entered();
    let owner_gate_free = owner.try_lock().is_some();
    let task_gate_free = task.try_lock().is_some();
    let transport_gate_free = transport.publish_if_active(|| true) == Some(true);
    *owner.lock() = false;
    *task.lock() = false;
    registry.close(&transport);
    let closing = catalog.clone();
    let (closed, close_observed) = std::sync::mpsc::channel();
    let closer = std::thread::spawn(move || {
        let _ = closed.send(closing.shutdown());
    });
    let early = close_observed.recv_timeout(std::time::Duration::from_millis(75));
    // Always release and join the actual worker/closer before checking regression assertions.
    held.release();
    closer.join().unwrap();
    assert!(entered);
    assert!(owner_gate_free && task_gate_free && transport_gate_free);
    assert!(
        early.is_err(),
        "Close must not report completion while its real worker is held"
    );
    close_observed
        .recv_timeout(std::time::Duration::from_secs(2))
        .unwrap()
        .unwrap();
    assert!(
        finished
            .recv_timeout(std::time::Duration::from_secs(2))
            .unwrap()
            .is_ok()
    );
    let recovered = disk.open();
    let rows = recovered.files().unwrap();
    assert_eq!(rows.len(), 1);
    assert_eq!(
        read(
            &recovered
                .open_file(rows[0].completion_token.clone())
                .unwrap()
        ),
        b"authentic accepted EOF"
    );
}
#[test]
fn actual_full_catalog_keeps_accepted_eof_retry_without_busy_loop_or_old_receipt_eviction() {
    let disk = Disk::new();
    let catalog = disk.open();
    struct AppStatus(std::sync::mpsc::Sender<LuminaReceivedCatalogSnapshot>);
    impl ReceivedCatalogCallback for AppStatus {
        fn on_received_files(&self, snapshot: LuminaReceivedCatalogSnapshot) {
            let _ = self.0.send(snapshot);
        }
    }
    let (app, app_status) = std::sync::mpsc::channel();
    catalog.set_callback(Box::new(AppStatus(app))).unwrap();
    assert_eq!(
        app_status
            .recv_timeout(std::time::Duration::from_secs(2))
            .unwrap()
            .pending_count,
        0
    );
    let mut rows = Vec::new();
    for index in 0..64 {
        let name = format!("saved-{index}.txt");
        let receipt = disk.eof(&format!("bounded-{index}"), &name, b"original");
        rows.push(catalog.commit_receipt(name, receipt).unwrap());
    }
    let (_registry, transport) = live_transport();
    let reservation = catalog.supervisor.reserve(transport.generation()).unwrap();
    let receipt = disk.eof("pending-extra", "extra.txt", b"genuine pending EOF");
    let owner = Mutex::new(true);
    let task = Mutex::new(true);
    let (sent, finished) = std::sync::mpsc::channel();
    assert!(reservation.accept(
        &transport,
        &owner,
        &task,
        "extra.txt".into(),
        receipt.clone(),
        Arc::new(move |result| {
            let _ = sent.send(result);
        })
    ));
    assert!(matches!(
        finished
            .recv_timeout(std::time::Duration::from_secs(2))
            .unwrap(),
        Err(LuminaFfiError::InvalidInput(_))
    ));
    assert_eq!(catalog.pending_count(), 1);
    assert_eq!(catalog.files().unwrap().len(), 64);
    let started = app_status
        .recv_timeout(std::time::Duration::from_secs(2))
        .unwrap();
    let failed = app_status
        .recv_timeout(std::time::Duration::from_secs(2))
        .unwrap();
    assert_eq!((started.pending_count, started.retryable_count), (1, 0));
    assert_eq!((failed.pending_count, failed.retryable_count), (1, 1));
    assert!(failed.revision > started.revision);
    assert_eq!(failed.files.len(), 64);
    assert!(
        finished
            .recv_timeout(std::time::Duration::from_millis(75))
            .is_err(),
        "No timer retry storm"
    );
    assert_eq!(receipt.read_at(0, 65_536).unwrap(), b"genuine pending EOF");
    assert_eq!(
        read(&catalog.open_file(rows[0].completion_token.clone()).unwrap()),
        b"original"
    );
    catalog
        .forget_file(rows[0].completion_token.clone())
        .unwrap();
    let token = finished
        .recv_timeout(std::time::Duration::from_secs(2))
        .unwrap()
        .unwrap();
    assert_eq!(
        read(&catalog.open_file(token).unwrap()),
        b"genuine pending EOF"
    );
    assert_eq!(catalog.pending_count(), 0);
    assert_eq!(catalog.files().unwrap().len(), 64);
    assert_eq!(
        fs::read(disk.incoming.join("saved-0.txt")).unwrap(),
        b"original"
    );
}

#[test]
fn protected_catalog_receipts_share_one_bound_and_cannot_be_evicted_by_legacy_insert() {
    let disk = Disk::new();
    let catalog = disk.open();
    let mut rows = Vec::new();
    for index in 0..64 {
        let name = format!("protected-{index}.txt");
        rows.push(
            catalog
                .commit_receipt(
                    name.clone(),
                    disk.eof(
                        &format!("protected-eof-{index}"),
                        &name,
                        b"original protected bytes",
                    ),
                )
                .unwrap(),
        );
    }
    let store = crate::received_file::LocalReceivedFiles::default();
    let tokens: Vec<_> = rows
        .iter()
        .map(|row| row.completion_token.clone())
        .collect();
    store.install_catalog(&catalog, &tokens).unwrap();
    let (_registry, transport) = live_transport();
    let owner = Mutex::new(true);
    let task = Mutex::new(true);
    let extra = disk.eof("legacy-extra", "extra.txt", b"unpublished extra bytes");
    assert!(
        crate::received_file::publish_into(
            &store,
            &transport,
            &owner,
            &task,
            "extra.txt".into(),
            extra.clone()
        )
        .is_none()
    );
    assert_eq!(store.retained_count(), 64);
    assert_eq!(catalog.files().unwrap(), rows);
    for token in tokens {
        assert_eq!(
            read(&store.open(&token).unwrap()),
            b"original protected bytes"
        );
    }
    assert!(!extra.is_active());
    assert_eq!(
        fs::read(disk.incoming.join("extra.txt")).unwrap(),
        b"unpublished extra bytes"
    );
    // Removing the temporary registry retires readers only; confirmed durable rows survive.
    drop(store);
    catalog.shutdown().unwrap();
    drop(catalog);
    assert_eq!(disk.open().files().unwrap().len(), 64);
}

#[test]
fn held_real_shutdown_rejects_same_or_new_activation_and_callback_reinstallation() {
    let _serial = crate::engine::lock_engine_tests();
    struct Callback;
    impl ReceivedCatalogCallback for Callback {
        fn on_received_files(&self, _snapshot: LuminaReceivedCatalogSnapshot) {}
    }
    for originally_active in [true, false] {
        let disk = Disk::new();
        let catalog = disk.open();
        if originally_active {
            activate_local_received_catalog(catalog.clone()).unwrap();
        }
        catalog.set_callback(Box::new(Callback)).unwrap();
        let (_registry, transport) = live_transport();
        let reservation = catalog.supervisor.reserve(transport.generation()).unwrap();
        let held = catalog.supervisor.hold_next_io();
        let receipt = disk.eof("closing-eof", "source.txt", b"actual shutdown EOF");
        let owner = Mutex::new(true);
        let task = Mutex::new(true);
        assert!(reservation.accept(
            &transport,
            &owner,
            &task,
            "source.txt".into(),
            receipt,
            Arc::new(|_| {})
        ));
        let entered = held.wait_entered();
        let closing = catalog.clone();
        let closer = std::thread::spawn(move || closing.shutdown());
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(2);
        while !catalog.supervisor.is_closing() && std::time::Instant::now() < deadline {
            std::thread::sleep(std::time::Duration::from_millis(2));
        }
        let observed_closing = catalog.supervisor.is_closing();
        let activation = activate_local_received_catalog(catalog.clone());
        let callback_install = catalog.set_callback(Box::new(Callback));
        // Always release and join actual accepted IO before semantic assertions.
        held.release();
        let closed = closer.join().unwrap();
        assert!(entered && observed_closing);
        assert!(closed.is_ok());
        assert!(matches!(activation, Err(LuminaFfiError::InvalidInput(_))));
        assert!(matches!(
            callback_install,
            Err(LuminaFfiError::InvalidInput(_))
        ));
        assert!(catalog.state.lock().callback.is_none());
        assert_eq!(disk.open().files().unwrap().len(), 1);
    }
}
