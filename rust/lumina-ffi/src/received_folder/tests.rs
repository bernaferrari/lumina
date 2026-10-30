//! Local ownership fixtures use real receiver EOF commits and private filesystem storage.
//! These tests do not claim authenticated network or platform chooser coverage.
use super::*;
use crate::{
    engine::SessionLease,
    received_file::{LocalReceivedFiles, publish_into},
    transport_registry::{NativeTransportKind, TransportRegistry},
};
use lumina_core::{
    control::{FileStartPayload, FileTransferState},
    file_transfer::{CommittedReceivedFile, FileTransferReceiver},
    folder_transfer::{FolderDownloadPlan, ReceivedFolderBuilder},
};
use std::fs;
use std::os::unix::fs::{DirBuilderExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::sync::atomic::AtomicU64;

static NEXT: AtomicU64 = AtomicU64::new(0);
struct Scratch(PathBuf);
impl Scratch {
    fn new() -> Self {
        let name = format!(
            "lumina-ffi-folder-{}-{}",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        );
        let path = std::env::temp_dir().join(name);
        let mut builder = fs::DirBuilder::new();
        builder.mode(0o700).create(&path).unwrap();
        let path = path.canonicalize().unwrap();
        fs::create_dir(path.join("incoming")).unwrap();
        let mut cache = fs::DirBuilder::new();
        cache.mode(0o700).create(path.join("cache")).unwrap();
        fs::create_dir(path.join("exports")).unwrap();
        Self(path)
    }
    fn spool(&self, label: &str) -> PathBuf {
        self.0.join("cache").join(format!("spool-{label}"))
    }
}
impl Drop for Scratch {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

fn allow() -> Admission {
    Arc::new(|| true)
}
fn transport() -> (TransportRegistry, TransportLease) {
    let mut registry = TransportRegistry::default();
    let lease = registry
        .open(SessionLease::new(901), NativeTransportKind::Quic)
        .unwrap();
    (registry, lease)
}

fn authentic_file(scratch: &Scratch, label: &str, bytes: &[u8]) -> Arc<CommittedReceivedFile> {
    let mut receiver = FileTransferReceiver::default();
    let id = format!("actual-eof-{label}");
    let start = FileStartPayload {
        transfer_id: id.clone(),
        file_name: format!("wire-{label}.bin"),
        total_bytes: bytes.len() as u64,
        direction: "download".into(),
        remote_path: None,
    };
    let started = receiver.start(&start, Some(&scratch.0.join("incoming")));
    assert_eq!(
        started.state,
        FileTransferState::Accepted,
        "genuine EOF start for {label}: {started:?}"
    );
    let mut offset = 0;
    for chunk in bytes.chunks(32 * 1024) {
        assert_eq!(
            receiver.chunk(&id, offset, false, chunk).state,
            FileTransferState::Progress
        );
        offset += chunk.len() as u64;
    }
    assert_eq!(
        receiver.chunk(&id, offset, true, b"").state,
        FileTransferState::Completed
    );
    receiver
        .take_committed_file(&id)
        .expect("Only genuine local EOF commits a receipt")
}

fn authentic_group(
    scratch: &Scratch,
    label: &str,
    files: &[(&str, &[u8])],
) -> Arc<CommittedReceivedFolder> {
    let source_name = format!("source-{label}");
    let source = scratch.0.join(&source_name);
    fs::create_dir(&source).unwrap();
    fs::create_dir(source.join(".empty")).unwrap();
    for (name, bytes) in files {
        let path = source.join(name);
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        fs::write(path, bytes).unwrap();
    }
    let plan = FolderDownloadPlan::prepare(&scratch.0, Path::new(&source_name), allow()).unwrap();
    let manifest = plan.manifest().clone();
    let mut builder = ReceivedFolderBuilder::create(
        &scratch.0.join("cache"),
        &format!("spool-{label}"),
        manifest.clone(),
        allow(),
    )
    .unwrap();
    for entry in &manifest.entries {
        if entry.kind != FolderEntryKind::File {
            continue;
        }
        let path = entry
            .components
            .iter()
            .fold(source.clone(), |path, component| path.join(component));
        let bytes = fs::read(path).unwrap();
        let receipt = authentic_file(
            scratch,
            &format!("folder-child-{label}-{}", entry.id),
            &bytes,
        );
        builder.import(entry.id, receipt.clone()).unwrap();
        assert!(
            receipt.validate().is_err(),
            "Import promptly retires the authentic child receipt"
        );
    }
    builder.finish().unwrap()
}

fn data_id(receipt: &CommittedReceivedFolder, components: &[&str]) -> u32 {
    receipt
        .manifest()
        .entries
        .iter()
        .find(|entry| {
            entry.components
                == components
                    .iter()
                    .map(|component| (*component).to_owned())
                    .collect::<Vec<_>>()
        })
        .unwrap()
        .id
}

#[test]
fn published_genuine_group_has_offline_independent_readers_and_typed_tokens() {
    let scratch = Scratch::new();
    let store = LocalReceivedFiles::default();
    let (mut registry, transport) = transport();
    let owner = Mutex::new(true);
    let task = Mutex::new(true);
    let receipt = authentic_group(
        &scratch,
        "offline",
        &[("日本語/ Résumé 🦀.txt", b"authentic data"), ("zero", b"")],
    );
    let id = data_id(&receipt, &["日本語", " Résumé 🦀.txt"]);
    let zero = data_id(&receipt, &["zero"]);
    let token = publish_folder_into(
        &store,
        &transport,
        transport.generation(),
        &owner,
        &task,
        "Received 📁".into(),
        receipt,
    )
    .unwrap();
    assert_eq!(store.retained_count(), 1);
    assert!(
        store.open(&token).is_err(),
        "Folder tokens never open as ordinary files"
    );
    assert!(
        store.forget(&token).is_err(),
        "The wrong typed forget never retires a folder"
    );
    let folder = ReceivedFolder::from_local(store.open_folder(&token).unwrap());
    assert_eq!(folder.name(), "Received 📁");
    assert_eq!(folder.total_bytes(), 14);
    let first = folder.open_entry(id).unwrap();
    let second = folder.open_entry(id).unwrap();
    assert_eq!(first.components(), ["日本語", " Résumé 🦀.txt"]);
    assert_eq!(first.read_chunk(3).unwrap(), b"aut");
    assert_eq!(second.read_chunk(14).unwrap(), b"authentic data");
    assert!(second.read_chunk(1).unwrap().is_empty());
    assert!(
        folder
            .open_entry(zero)
            .unwrap()
            .read_chunk(1)
            .unwrap()
            .is_empty()
    );
    assert!(
        folder
            .open_entry(data_id(&folder.folder.receipt, &[".empty"]))
            .is_err()
    );
    assert!(registry.close(&transport));
    *owner.lock() = false;
    *task.lock() = false;
    assert_eq!(first.read_chunk(11).unwrap(), b"hentic data");
    folder.validate().unwrap();
    folder.release_reader();
    assert!(folder.validate().is_err());
    assert!(folder.open_entry(id).is_err());
    assert!(
        second.read_chunk(1).unwrap().is_empty(),
        "Acquired entry readers are independent of the closed folder view"
    );
    second.release_reader();
    assert!(second.validate().is_err());
    let reopened = ReceivedFolder::from_local(store.open_folder(&token).unwrap());
    assert!(reopened.open_entry(id).unwrap().read_chunk(65_537).is_err());
    store.forget_folder(&token).unwrap();
    assert!(first.validate().is_err());
    assert!(reopened.validate().is_err());
    assert!(store.open_folder(&token).is_err());
    assert!(!scratch.spool("offline").exists());
}

#[test]
fn files_and_folders_share_one_sixty_four_receipt_capacity() {
    let scratch = Scratch::new();
    let store = LocalReceivedFiles::default();
    let (_registry, transport) = transport();
    let owner = Mutex::new(true);
    let task = Mutex::new(true);
    let first_token = publish_into(
        &store,
        &transport,
        &owner,
        &task,
        "first.bin".into(),
        authentic_file(&scratch, "capacity-first", b"first"),
    )
    .unwrap();
    let first_reader = store.open(&first_token).unwrap();
    assert!(store.open_folder(&first_token).is_err());
    assert!(store.forget_folder(&first_token).is_err());
    for index in 0..63 {
        publish_into(
            &store,
            &transport,
            &owner,
            &task,
            format!("file {index}"),
            authentic_file(&scratch, &format!("capacity-{index}"), b"file"),
        )
        .unwrap();
    }
    let receipt = authentic_group(&scratch, "capacity", &[("nested/file", b"folder")]);
    let id = data_id(&receipt, &["nested", "file"]);
    let token = publish_folder_into(
        &store,
        &transport,
        transport.generation(),
        &owner,
        &task,
        "Folder".into(),
        receipt,
    )
    .unwrap();
    assert_eq!(store.retained_count(), 64);
    assert!(
        first_reader.validate().is_err(),
        "A folder publication evicts the oldest ordinary file"
    );
    assert!(store.open(&first_token).is_err());
    assert_eq!(
        fs::read(scratch.0.join("incoming/wire-capacity-first.bin")).unwrap(),
        b"first",
        "File eviction preserves the ordinary received original"
    );
    let folder = ReceivedFolder::from_local(store.open_folder(&token).unwrap());
    let child = folder.open_entry(id).unwrap();
    let saved = folder
        .save_to(
            scratch.0.join("exports").to_str().unwrap().into(),
            "saved".into(),
        )
        .unwrap();
    for index in 0..64 {
        publish_into(
            &store,
            &transport,
            &owner,
            &task,
            format!("new file {index}"),
            authentic_file(&scratch, &format!("new-capacity-{index}"), b"new"),
        )
        .unwrap();
    }
    assert_eq!(store.retained_count(), 64);
    assert!(
        child.read_chunk(1).is_err(),
        "Ordinary file publications evict the older folder and its readers"
    );
    assert!(store.open_folder(&token).is_err());
    assert!(!scratch.spool("capacity").exists());
    assert_eq!(
        fs::read(Path::new(&saved.saved_path).join("nested/file")).unwrap(),
        b"folder",
        "Evicting private cache never deletes a successful saved original"
    );
}

#[test]
fn retired_owner_task_wrong_generation_and_closed_transport_reject_genuine_groups() {
    let scratch = Scratch::new();
    let store = LocalReceivedFiles::default();
    let (mut registry, transport) = transport();
    let owner = Mutex::new(true);
    let task = Mutex::new(true);
    for (label, owner_live, task_live, expected) in [
        ("owner", false, true, transport.generation()),
        ("task", true, false, transport.generation()),
        ("generation", true, true, transport.generation() + 1),
    ] {
        *owner.lock() = owner_live;
        *task.lock() = task_live;
        let receipt = authentic_group(&scratch, label, &[("file", b"real")]);
        assert!(
            publish_folder_into(
                &store,
                &transport,
                expected,
                &owner,
                &task,
                label.into(),
                receipt.clone()
            )
            .is_none()
        );
        assert!(receipt.validate().is_err());
        assert!(!scratch.spool(label).exists());
        assert_eq!(store.retained_count(), 0);
    }
    *owner.lock() = true;
    *task.lock() = true;
    assert!(registry.close(&transport));
    let late = authentic_group(&scratch, "closed", &[("file", b"real")]);
    assert!(
        publish_folder_into(
            &store,
            &transport,
            transport.generation(),
            &owner,
            &task,
            "closed".into(),
            late.clone()
        )
        .is_none()
    );
    assert!(late.validate().is_err());
    assert!(!scratch.spool("closed").exists());
    assert_eq!(store.retained_count(), 0);
}

#[test]
fn save_materializes_real_structure_without_overwrite_and_forget_preserves_saved_original() {
    let scratch = Scratch::new();
    let store = LocalReceivedFiles::default();
    let (_registry, transport) = transport();
    let owner = Mutex::new(true);
    let task = Mutex::new(true);
    let receipt = authentic_group(
        &scratch,
        "save",
        &[
            (".hidden/报告 (副本).txt", b"private export"),
            ("zero", b""),
        ],
    );
    let token = publish_folder_into(
        &store,
        &transport,
        transport.generation(),
        &owner,
        &task,
        "Save 📁".into(),
        receipt,
    )
    .unwrap();
    let folder = ReceivedFolder::from_local(store.open_folder(&token).unwrap());
    let parent = scratch.0.join("exports");
    let parent_name = parent.to_str().unwrap().to_owned();
    let saved = folder
        .save_to(parent_name.clone(), "旅行 📁".into())
        .unwrap();
    assert_eq!(
        fs::read(Path::new(&saved.saved_path).join(".hidden/报告 (副本).txt")).unwrap(),
        b"private export"
    );
    assert_eq!(
        fs::metadata(Path::new(&saved.saved_path).join("zero"))
            .unwrap()
            .len(),
        0
    );
    assert!(Path::new(&saved.saved_path).join(".empty").is_dir());
    assert_eq!(
        fs::metadata(&saved.saved_path)
            .unwrap()
            .permissions()
            .mode()
            & 0o077,
        0
    );
    assert!(matches!(
        folder.save_to(parent_name.clone(), "旅行 📁".into()),
        Err(LuminaFfiError::InvalidInput(_))
    ));
    assert_eq!(
        fs::read_dir(&parent).unwrap().count(),
        1,
        "Failed collision cleans only its own staging namespace"
    );
    assert!(
        folder
            .save_to(parent_name.clone(), "../escape".into())
            .is_err()
    );
    assert!(!scratch.0.join("escape").exists());
    folder.release_reader();
    assert!(folder.save_to(parent_name, "closed".into()).is_err());
    assert!(!parent.join("closed").exists());
    store.forget_folder(&token).unwrap();
    assert!(!scratch.spool("save").exists());
    assert_eq!(
        fs::read(Path::new(&saved.saved_path).join(".hidden/报告 (副本).txt")).unwrap(),
        b"private export"
    );
}

#[test]
fn actual_spool_replacement_never_redirects_readers_or_forget_cleanup() {
    let scratch = Scratch::new();
    let store = LocalReceivedFiles::default();
    let (_registry, transport) = transport();
    let owner = Mutex::new(true);
    let task = Mutex::new(true);
    let receipt = authentic_group(&scratch, "replacement", &[("file", b"owned")]);
    let id = data_id(&receipt, &["file"]);
    let token = publish_folder_into(
        &store,
        &transport,
        transport.generation(),
        &owner,
        &task,
        "Folder".into(),
        receipt,
    )
    .unwrap();
    let folder = ReceivedFolder::from_local(store.open_folder(&token).unwrap());
    let child = folder.open_entry(id).unwrap();
    let original = scratch.0.join("cache/kept-original");
    fs::rename(scratch.spool("replacement"), &original).unwrap();
    fs::write(scratch.spool("replacement"), b"foreign replacement").unwrap();
    assert!(store.open_folder(&token).is_err());
    assert!(child.read_chunk(5).is_err());
    assert!(
        matches!(
            store.forget_folder(&token),
            Err(LuminaFfiError::InvalidInput(_))
        ),
        "Cleanup uncertainty is distinct from an unknown token after retiring access"
    );
    assert!(
        matches!(
            store.forget_folder(&token),
            Err(LuminaFfiError::FileTransfer)
        ),
        "An already retired token is absent on a later call"
    );
    assert!(child.validate().is_err());
    assert!(store.open_folder(&token).is_err());
    assert_eq!(
        fs::read(scratch.spool("replacement")).unwrap(),
        b"foreign replacement"
    );
    assert_eq!(fs::read(original).unwrap(), b"owned");
}

#[test]
fn genuine_empty_file_manifest_pages_remain_bounded_and_dismissal_revokes_views() {
    let scratch = Scratch::new();
    let names: Vec<_> = (0..300)
        .map(|index| format!("{}-{index:04}", "🦀".repeat(45)))
        .collect();
    let files: Vec<_> = names
        .iter()
        .map(|name| (name.as_str(), b"".as_slice()))
        .collect();
    let receipt = authentic_group(&scratch, "pages", &files);
    let store = LocalReceivedFiles::default();
    let (_registry, transport) = transport();
    let owner = Mutex::new(true);
    let task = Mutex::new(true);
    let token = publish_folder_into(
        &store,
        &transport,
        transport.generation(),
        &owner,
        &task,
        "Paged".into(),
        receipt,
    )
    .unwrap();
    let folder = ReceivedFolder::from_local(store.open_folder(&token).unwrap());
    let mut cursor = 0;
    let mut count = 0;
    let mut pages = 0;
    loop {
        let page = folder.manifest_page(cursor).unwrap();
        // The public record cannot return an unbounded directory or whole manifest.
        assert!(!page.entries.is_empty());
        assert!(
            serde_json::to_vec(&page).unwrap().len()
                <= lumina_core::folder_transfer::MAX_FOLDER_PAGE_BYTES - 1024
        );
        count += page.entries.len();
        pages += 1;
        match page.next_cursor {
            Some(next) => {
                assert!(next > cursor);
                cursor = next;
            }
            None => break,
        }
    }
    assert_eq!(count, 301);
    assert!(pages > 1);
    assert!(folder.manifest_page(302).is_err());
    store.forget_folder(&token).unwrap();
    assert!(folder.manifest_page(0).is_err());
}

#[test]
fn real_parent_sync_failure_after_rename_preserves_published_folder_and_typed_warning() {
    let scratch = Scratch::new();
    let receipt = authentic_group(
        &scratch,
        "postrename-eio",
        &[("目录/真实 🦀.txt", b"real committed child")],
    );
    let folder = ReceivedFolder::from_local(Arc::new(LocalReceivedFolder {
        name: "Saved".into(),
        receipt,
    }));
    let parent = scratch.0.join("exports");
    let observed = Arc::new(AtomicBool::new(false));
    let witness = observed.clone();
    let result = save_folder_into(
        &folder,
        parent.to_string_lossy().into_owned(),
        "saved".into(),
        |export| {
            export.with_parent_sync_observer(Arc::new(move |held| {
                assert!(held.metadata()?.is_dir());
                witness.store(true, Ordering::Release);
                Err(std::io::Error::from_raw_os_error(5))
            }))
        },
    )
    .unwrap();
    assert!(observed.load(Ordering::Acquire));
    assert_eq!(
        result.confirmation,
        crate::types::LuminaFolderConfirmation::PublishedUnconfirmed
    );
    assert_eq!(
        fs::read(Path::new(&result.saved_path).join("目录/真实 🦀.txt")).unwrap(),
        b"real committed child"
    );
    assert!(parent.join("saved/.empty").is_dir());
    assert_eq!(fs::read_dir(&parent).unwrap().count(), 1);
    folder.release_reader();
    assert!(
        parent.join("saved").is_dir(),
        "Closing a receive view cannot retract an actual saved directory"
    );
}

#[test]
fn cancellation_at_real_parent_sync_after_rename_cannot_report_unsaved() {
    let scratch = Scratch::new();
    let receipt = authentic_group(
        &scratch,
        "postrename-cancel",
        &[("actual", b"real committed child")],
    );
    let folder = ReceivedFolder::from_local(Arc::new(LocalReceivedFolder {
        name: "Saved".into(),
        receipt,
    }));
    let parent = scratch.0.join("exports");
    let cancelling = folder.clone();
    let result = save_folder_into(
        &folder,
        parent.to_string_lossy().into_owned(),
        "saved".into(),
        |export| {
            export.with_parent_sync_observer(Arc::new(move |held| {
                assert!(held.metadata()?.is_dir());
                cancelling.release_reader();
                Ok(())
            }))
        },
    )
    .unwrap();
    assert!(folder.validate().is_err());
    assert_eq!(
        result.confirmation,
        crate::types::LuminaFolderConfirmation::Confirmed
    );
    assert_eq!(
        fs::read(Path::new(&result.saved_path).join("actual")).unwrap(),
        b"real committed child"
    );
    assert_eq!(fs::read_dir(&parent).unwrap().count(), 1);
}

#[test]
fn genuine_file_token_folder_lookup_is_absent_without_retiring_the_file_receipt() {
    let scratch = Scratch::new();
    let store = LocalReceivedFiles::default();
    let (mut registry, transport) = transport();
    let owner = Mutex::new(true);
    let task = Mutex::new(true);
    // This token comes only from a real receiver EOF commit and the same typed
    // receipt publisher. A fabricated token or registry insert is not a control.
    let token = publish_into(
        &store,
        &transport,
        &owner,
        &task,
        "ordinary.bin".into(),
        authentic_file(&scratch, "folder-kind-control", b"authentic ordinary bytes"),
    )
    .unwrap();
    let wrong_kind = store.open_folder(&token).map(|_| ());
    let file = store.open(&token).unwrap();
    let bytes = file.read_chunk(65_536);
    file.release_reader();
    drop(file);
    let still_retained = store.retained_count();
    let forgotten = store.forget(&token);
    let absent = store.open_folder(&token).map(|_| ());
    let closed = registry.close(&transport);
    drop(store);
    drop(transport);
    drop(registry);
    drop(scratch);
    // There are no network/async owners in this local real-EOF control.
    assert!(closed && forgotten.is_ok());
    assert!(
        matches!(wrong_kind, Err(LuminaFfiError::FileTransfer)),
        "a genuine file token is absent from the folder kind"
    );
    assert_eq!(bytes.unwrap(), b"authentic ordinary bytes");
    assert_eq!(
        still_retained, 1,
        "wrong-kind lookup must not revoke the authentic file"
    );
    assert!(matches!(absent, Err(LuminaFfiError::FileTransfer)));
}
