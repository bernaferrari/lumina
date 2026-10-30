#![cfg(unix)]
//! These fixtures prepare real directories and obtain receipts from real EOF commits.
//! They do not claim authenticated network, UI, Android hardware, or folder upload coverage.
use std::fs;
use std::io::Read;
use std::os::unix::fs::{DirBuilderExt, PermissionsExt, symlink};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};

use lumina_core::control::{FileStartPayload, FileTransferState};
use lumina_core::file_transfer::{CommittedReceivedFile, FileTransferReceiver};
use lumina_core::folder_transfer::{
    Admission, FolderDownloadPlan, FolderEntry, FolderEntryKind, FolderManifest,
    MAX_FOLDER_ENTRIES, MAX_FOLDER_PAGE_BYTES, ReceivedFolderBuilder,
};

static SERIAL: Mutex<()> = Mutex::new(());
static NEXT: AtomicU64 = AtomicU64::new(0);
struct Scratch {
    path: PathBuf,
    _serial: MutexGuard<'static, ()>,
}
impl Scratch {
    fn new() -> Self {
        let serial = SERIAL.lock().unwrap_or_else(|poison| poison.into_inner());
        let name = format!(
            "lumina-folder-receipt-{}-{}",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        );
        let path = std::env::temp_dir().join(name);
        let mut create = fs::DirBuilder::new();
        create.mode(0o700);
        create.create(&path).unwrap();
        // Canonicalizing the fixture's trusted temp anchor is setup only (macOS /var).
        let path = path.canonicalize().unwrap();
        fs::create_dir(path.join("incoming")).unwrap();
        Self {
            path,
            _serial: serial,
        }
    }
    fn mkdir(&self, name: &str) {
        let mut create = fs::DirBuilder::new();
        create.mode(0o700);
        create.create(self.path.join(name)).unwrap();
    }
}
impl Drop for Scratch {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.path);
    }
}
fn allow() -> Admission {
    Arc::new(|| true)
}
fn plan(scratch: &Scratch, name: &str) -> FolderDownloadPlan {
    FolderDownloadPlan::prepare(&scratch.path, Path::new(name), allow()).unwrap()
}
fn receive(
    scratch: &Scratch,
    receiver: &mut FileTransferReceiver,
    id: u32,
    bytes: &[u8],
) -> Arc<CommittedReceivedFile> {
    let start = FileStartPayload {
        transfer_id: format!("actual-eof-{id}"),
        file_name: format!("wire-file-{id}.bin"),
        total_bytes: bytes.len() as u64,
        direction: "download".into(),
        remote_path: None,
    };
    assert_eq!(
        receiver
            .start(&start, Some(&scratch.path.join("incoming")))
            .state,
        FileTransferState::Accepted
    );
    let mut offset = 0;
    for chunk in bytes.chunks(32 * 1024) {
        assert_eq!(
            receiver
                .chunk(&start.transfer_id, offset, false, chunk)
                .state,
            FileTransferState::Progress
        );
        offset += chunk.len() as u64;
    }
    assert_eq!(
        receiver.chunk(&start.transfer_id, offset, true, b"").state,
        FileTransferState::Completed
    );
    receiver
        .take_committed_file(&start.transfer_id)
        .expect("Only actual receiver EOF mints this receipt")
}
fn file_id(manifest: &FolderManifest, components: &[&str]) -> u32 {
    manifest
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
fn real_manifest_preserves_unicode_hidden_and_empty_entries_and_held_root() {
    let scratch = Scratch::new();
    scratch.mkdir("旅行 📁");
    let source = scratch.path.join("旅行 📁");
    fs::create_dir(source.join("empty")).unwrap();
    fs::create_dir(source.join(".config")).unwrap();
    fs::write(source.join(".config/hello 🦀.txt"), b"unicode bytes").unwrap();
    fs::write(source.join("zero.txt"), b"").unwrap();
    let source_plan = plan(&scratch, "旅行 📁");
    let manifest = source_plan.manifest();
    assert_eq!(manifest.root_name, "旅行 📁");
    assert_eq!(manifest.entries.len(), 4);
    assert_eq!(manifest.total_bytes, 13);
    assert!(
        manifest
            .entries
            .iter()
            .any(|entry| entry.components == ["empty"] && entry.kind == FolderEntryKind::Directory)
    );
    fs::rename(&source, scratch.path.join("source-renamed")).unwrap();
    fs::create_dir(&source).unwrap();
    fs::write(source.join("zero.txt"), b"foreign").unwrap();
    let (mut file, name, size) = source_plan
        .open_file(file_id(manifest, &[".config", "hello 🦀.txt"]))
        .unwrap();
    let mut bytes = Vec::new();
    file.read_to_end(&mut bytes).unwrap();
    assert_eq!(name, "hello 🦀.txt");
    assert_eq!(size, 13);
    assert_eq!(bytes, b"unicode bytes");
    assert!(
        source_plan
            .open_file(file_id(manifest, &["empty"]))
            .is_err()
    );
}

#[test]
fn genuine_eof_children_mint_one_independent_group_and_never_trust_wire_names() {
    let scratch = Scratch::new();
    scratch.mkdir("source");
    let source = scratch.path.join("source");
    fs::create_dir(source.join(".empty")).unwrap();
    fs::create_dir(source.join("日本語")).unwrap();
    let payload = vec![7; 65_553];
    fs::write(source.join("日本語/ spaced 🦀.bin"), &payload).unwrap();
    fs::write(source.join("zero"), b"").unwrap();
    let source_plan = plan(&scratch, "source");
    let manifest = source_plan.manifest().clone();
    let data_id = file_id(&manifest, &["日本語", " spaced 🦀.bin"]);
    let zero_id = file_id(&manifest, &["zero"]);
    let mut builder =
        ReceivedFolderBuilder::create(&scratch.path, "saved 📁", manifest, allow()).unwrap();
    let mut receiver = FileTransferReceiver::default();
    let data = receive(&scratch, &mut receiver, data_id, &payload);
    builder.import(data_id, data.clone()).unwrap();
    assert!(!data.is_active());
    let zero = receive(&scratch, &mut receiver, zero_id, b"");
    builder.import(zero_id, zero.clone()).unwrap();
    assert!(!zero.is_active());
    let group = builder.finish().unwrap();
    drop(receiver);
    drop(source_plan);
    assert_eq!(group.read_at(data_id, 65_536, 1024).unwrap(), vec![7; 17]);
    assert!(group.read_at(zero_id, 0, 1).unwrap().is_empty());
    assert!(group.read_at(data_id, 0, 65_537).is_err());
    assert!(group
        .manifest()
        .entries
        .iter()
        .any(|entry| entry.components == [".empty"] && entry.kind == FolderEntryKind::Directory));
    assert!(
        scratch.path.join("saved 📁").is_file(),
        "The private spool is explicitly not a saved destination tree"
    );
    assert_eq!(fs::read(scratch.path.join("saved 📁")).unwrap(), payload);
    assert_eq!(
        fs::metadata(scratch.path.join("saved 📁"))
            .unwrap()
            .permissions()
            .mode()
            & 0o077,
        0
    );
    assert!(
        group
            .manifest()
            .entries
            .iter()
            .any(|entry| entry.components == ["zero"] && entry.size == 0)
    );
    let reader = group.clone();
    assert_eq!(reader.read_at(data_id, 0, 2).unwrap(), vec![7; 2]);
    group.revoke().unwrap();
    assert!(reader.read_at(data_id, 0, 2).is_err());
    assert!(
        !scratch.path.join("saved 📁").exists(),
        "Forgetting retires only the app-owned cache spool; no user destination tree exists yet"
    );
}

#[test]
fn seventy_genuine_sequential_eof_imports_do_not_fill_receiver_receipt_capacity() {
    let scratch = Scratch::new();
    scratch.mkdir("source");
    for index in 0..70 {
        fs::write(
            scratch.path.join(format!("source/file-{index:03}")),
            [index as u8],
        )
        .unwrap();
    }
    let source_plan = plan(&scratch, "source");
    let manifest = source_plan.manifest().clone();
    #[cfg(target_os = "linux")]
    let baseline_fds = fs::read_dir("/proc/self/fd").unwrap().count();
    let mut builder =
        ReceivedFolderBuilder::create(&scratch.path, "seventy", manifest.clone(), allow()).unwrap();
    let mut receiver = FileTransferReceiver::default();
    for entry in &manifest.entries {
        let (mut source, _, _) = source_plan.open_file(entry.id).unwrap();
        let mut bytes = Vec::new();
        source.read_to_end(&mut bytes).unwrap();
        let genuine = receive(&scratch, &mut receiver, entry.id, &bytes);
        builder.import(entry.id, genuine).unwrap();
        assert!(
            receiver
                .committed_file(&format!("actual-eof-{}", entry.id))
                .is_none()
        );
    }
    let group = builder.finish().unwrap();
    drop(receiver);
    #[cfg(target_os = "linux")]
    assert!(
        fs::read_dir("/proc/self/fd").unwrap().count() <= baseline_fds + 2,
        "Seventy children retain only parent + spool, not seventy descriptors"
    );
    for entry in &manifest.entries {
        let (mut source, _, _) = source_plan.open_file(entry.id).unwrap();
        let mut expected = Vec::new();
        source.read_to_end(&mut expected).unwrap();
        assert_eq!(group.read_at(entry.id, 0, 8).unwrap(), expected);
    }
}

#[test]
fn unfinished_true_receiver_has_no_receipt_and_group_finish_removes_only_its_spool() {
    let scratch = Scratch::new();
    scratch.mkdir("source");
    fs::write(scratch.path.join("source/file"), b"data").unwrap();
    let manifest = plan(&scratch, "source").manifest().clone();
    let builder =
        ReceivedFolderBuilder::create(&scratch.path, "incomplete", manifest, allow()).unwrap();
    let start = FileStartPayload {
        transfer_id: "not-eof".into(),
        file_name: "not-eof.bin".into(),
        total_bytes: 4,
        direction: "download".into(),
        remote_path: None,
    };
    let mut receiver = FileTransferReceiver::default();
    assert_eq!(
        receiver
            .start(&start, Some(&scratch.path.join("incoming")))
            .state,
        FileTransferState::Accepted
    );
    assert_eq!(
        receiver.chunk(&start.transfer_id, 0, false, b"data").state,
        FileTransferState::Progress
    );
    assert!(
        receiver.take_committed_file(&start.transfer_id).is_none(),
        "A matching byte count alone is not genuine EOF"
    );
    assert!(builder.finish().is_err());
    assert!(!scratch.path.join("incomplete").exists());
    assert_eq!(
        fs::read_dir(scratch.path.join("incoming")).unwrap().count(),
        1,
        "The genuine partial still exists before receiver cleanup"
    );
    drop(receiver);
    assert_eq!(
        fs::read_dir(scratch.path.join("incoming")).unwrap().count(),
        0,
        "Receiver cleanup removes its actual owned partial"
    );
}

#[test]
fn permission_retirement_cancels_source_and_unpublished_group_but_not_other_files() {
    let scratch = Scratch::new();
    scratch.mkdir("source");
    fs::write(scratch.path.join("source/a"), b"a").unwrap();
    fs::write(scratch.path.join("source/b"), b"b").unwrap();
    fs::write(scratch.path.join("unrelated"), b"keep").unwrap();
    let active = Arc::new(AtomicBool::new(true));
    let flag = active.clone();
    let guard: Admission = Arc::new(move || flag.load(Ordering::Acquire));
    let source =
        FolderDownloadPlan::prepare(&scratch.path, Path::new("source"), guard.clone()).unwrap();
    let manifest = source.manifest().clone();
    let mut builder =
        ReceivedFolderBuilder::create(&scratch.path, "cancelled", manifest.clone(), guard).unwrap();
    let mut receiver = FileTransferReceiver::default();
    builder
        .import(
            manifest.entries[0].id,
            receive(&scratch, &mut receiver, manifest.entries[0].id, b"a"),
        )
        .unwrap();
    active.store(false, Ordering::Release);
    assert!(source.open_file(manifest.entries[1].id).is_err());
    let genuine = receive(&scratch, &mut receiver, manifest.entries[1].id, b"b");
    assert!(
        builder
            .import(manifest.entries[1].id, genuine.clone())
            .is_err()
    );
    assert!(!genuine.is_active());
    builder.abort().unwrap();
    assert!(!scratch.path.join("cancelled").exists());
    assert_eq!(fs::read(scratch.path.join("unrelated")).unwrap(), b"keep");
}

#[test]
fn revoked_genuine_source_and_duplicate_entries_cannot_commit_a_group() {
    let scratch = Scratch::new();
    scratch.mkdir("source");
    fs::write(scratch.path.join("source/file"), b"data").unwrap();
    let manifest = plan(&scratch, "source").manifest().clone();
    let id = manifest.entries[0].id;
    let mut receiver = FileTransferReceiver::default();
    let source = receive(&scratch, &mut receiver, id, b"data");
    source.revoke();
    let mut builder =
        ReceivedFolderBuilder::create(&scratch.path, "revoked", manifest.clone(), allow()).unwrap();
    assert!(builder.import(id, source).is_err());
    assert!(builder.finish().is_err());
    assert!(!scratch.path.join("revoked").exists());
    let source = receive(&scratch, &mut receiver, id + 99, b"data");
    let mut builder =
        ReceivedFolderBuilder::create(&scratch.path, "duplicate", manifest, allow()).unwrap();
    builder.import(id, source.clone()).unwrap();
    assert!(builder.import(id, source).is_err());
    assert!(builder.finish().is_err());
    assert!(!scratch.path.join("duplicate").exists());
}

#[test]
fn an_empty_folder_is_a_real_directory_only_group() {
    let scratch = Scratch::new();
    scratch.mkdir("empty");
    let manifest = plan(&scratch, "empty").manifest().clone();
    assert!(manifest.entries.is_empty());
    let group = ReceivedFolderBuilder::create(&scratch.path, "empty received", manifest, allow())
        .unwrap()
        .finish()
        .unwrap();
    assert!(group.manifest().entries.is_empty());
    assert!(scratch.path.join("empty received").is_file());
    assert!(group.read_at(1, 0, 1).is_err());
}

#[test]
fn source_symlinks_anchor_symlinks_and_changed_descendants_are_rejected() {
    let scratch = Scratch::new();
    scratch.mkdir("source");
    fs::write(scratch.path.join("source/file"), b"one").unwrap();
    let original = plan(&scratch, "source");
    let id = original.manifest().entries[0].id;
    fs::write(scratch.path.join("source/file"), b"different bytes").unwrap();
    assert!(original.open_file(id).is_err());
    symlink(
        scratch.path.join("source/file"),
        scratch.path.join("source/link"),
    )
    .unwrap();
    assert!(FolderDownloadPlan::prepare(&scratch.path, Path::new("source"), allow()).is_err());
    symlink(&scratch.path, scratch.path.join("anchor-link")).unwrap();
    assert!(
        FolderDownloadPlan::prepare(
            &scratch.path.join("anchor-link"),
            Path::new("source"),
            allow()
        )
        .is_err()
    );
    assert!(FolderDownloadPlan::prepare(&scratch.path, Path::new("../source"), allow()).is_err());
    assert!(
        FolderDownloadPlan::prepare(&scratch.path, Path::new("source"), Arc::new(|| false))
            .is_err()
    );
}

#[test]
fn replaced_source_directory_and_received_spool_are_not_followed() {
    let scratch = Scratch::new();
    scratch.mkdir("source");
    fs::create_dir(scratch.path.join("source/nested")).unwrap();
    fs::write(scratch.path.join("source/nested/file"), b"data").unwrap();
    let source = plan(&scratch, "source");
    let id = file_id(source.manifest(), &["nested", "file"]);
    fs::rename(
        scratch.path.join("source/nested"),
        scratch.path.join("source/old"),
    )
    .unwrap();
    fs::create_dir(scratch.path.join("source/nested")).unwrap();
    fs::write(scratch.path.join("source/nested/file"), b"foreign").unwrap();
    assert!(source.open_file(id).is_err());
    let manifest = source.manifest().clone();
    let mut builder =
        ReceivedFolderBuilder::create(&scratch.path, "received", manifest, allow()).unwrap();
    let mut receiver = FileTransferReceiver::default();
    builder
        .import(id, receive(&scratch, &mut receiver, id, b"data"))
        .unwrap();
    let group = builder.finish().unwrap();
    fs::remove_file(scratch.path.join("received")).unwrap();
    fs::write(scratch.path.join("received"), b"foreign").unwrap();
    assert!(group.read_at(id, 0, 4).is_err());
    assert!(group.revoke().is_err());
    assert_eq!(fs::read(scratch.path.join("received")).unwrap(), b"foreign");
}

#[test]
fn held_spool_parent_rename_cannot_redirect_read_or_foreign_cleanup() {
    let scratch = Scratch::new();
    scratch.mkdir("source");
    scratch.mkdir("cache");
    fs::write(scratch.path.join("source/file"), b"data").unwrap();
    let manifest = plan(&scratch, "source").manifest().clone();
    let id = manifest.entries[0].id;
    let mut builder =
        ReceivedFolderBuilder::create(&scratch.path.join("cache"), "receipt", manifest, allow())
            .unwrap();
    let mut receiver = FileTransferReceiver::default();
    builder
        .import(id, receive(&scratch, &mut receiver, id, b"data"))
        .unwrap();
    let group = builder.finish().unwrap();
    fs::rename(scratch.path.join("cache"), scratch.path.join("cache-moved")).unwrap();
    scratch.mkdir("cache");
    fs::write(scratch.path.join("cache/receipt"), b"foreign").unwrap();
    assert_eq!(
        group.read_at(id, 0, 4).unwrap(),
        b"data",
        "Reads stay anchored to the original held parent"
    );
    group.revoke().unwrap();
    assert_eq!(
        fs::read(scratch.path.join("cache/receipt")).unwrap(),
        b"foreign"
    );
    assert!(!scratch.path.join("cache-moved/receipt").exists());
}

#[test]
fn no_overwrite_and_abort_preserve_foreign_replacements_and_unknown_entries() {
    let scratch = Scratch::new();
    scratch.mkdir("source");
    fs::create_dir(scratch.path.join("source/empty")).unwrap();
    fs::write(scratch.path.join("source/file"), b"data").unwrap();
    let manifest = plan(&scratch, "source").manifest().clone();
    let id = file_id(&manifest, &["file"]);
    scratch.mkdir("existing");
    fs::write(scratch.path.join("existing/keep"), b"keep").unwrap();
    assert!(
        ReceivedFolderBuilder::create(&scratch.path, "existing", manifest.clone(), allow())
            .is_err()
    );
    let mut builder =
        ReceivedFolderBuilder::create(&scratch.path, "partial", manifest, allow()).unwrap();
    let mut receiver = FileTransferReceiver::default();
    builder
        .import(id, receive(&scratch, &mut receiver, id, b"data"))
        .unwrap();
    fs::remove_file(scratch.path.join("partial")).unwrap();
    fs::write(scratch.path.join("partial"), b"foreign").unwrap();
    fs::write(scratch.path.join("unrelated-unknown"), b"unknown").unwrap();
    assert!(
        builder.abort().is_err(),
        "Cleanup must report unconfirmed ownership without recursively deleting"
    );
    assert_eq!(fs::read(scratch.path.join("partial")).unwrap(), b"foreign");
    assert_eq!(
        fs::read(scratch.path.join("unrelated-unknown")).unwrap(),
        b"unknown"
    );
    assert!(scratch.path.join("source/empty").is_dir());
    assert_eq!(
        fs::read(scratch.path.join("existing/keep")).unwrap(),
        b"keep"
    );
}

#[test]
fn partial_copy_permission_loss_retires_its_exact_owned_spool() {
    let scratch = Scratch::new();
    scratch.mkdir("source");
    let bytes = vec![4; 200_000];
    fs::write(scratch.path.join("source/file"), &bytes).unwrap();
    let manifest = plan(&scratch, "source").manifest().clone();
    let id = manifest.entries[0].id;
    let calls = Arc::new(AtomicU64::new(0));
    let seen = calls.clone();
    let gate: Admission = Arc::new(move || seen.fetch_add(1, Ordering::Relaxed) < 4);
    let mut builder =
        ReceivedFolderBuilder::create(&scratch.path, "partial-copy", manifest, gate).unwrap();
    let mut receiver = FileTransferReceiver::default();
    let authentic = receive(&scratch, &mut receiver, id, &bytes);
    assert!(builder.import(id, authentic.clone()).is_err());
    assert!(!authentic.is_active());
    assert!(
        fs::metadata(scratch.path.join("partial-copy"))
            .unwrap()
            .len()
            < bytes.len() as u64
    );
    builder.abort().unwrap();
    assert!(!scratch.path.join("partial-copy").exists());
}

#[test]
fn real_filesystem_entry_and_depth_limits_fail_without_a_truncated_plan() {
    let scratch = Scratch::new();
    scratch.mkdir("too-many");
    for index in 0..=MAX_FOLDER_ENTRIES {
        fs::write(scratch.path.join(format!("too-many/{index:04}")), b"").unwrap();
    }
    assert!(FolderDownloadPlan::prepare(&scratch.path, Path::new("too-many"), allow()).is_err());
    scratch.mkdir("too-deep");
    let mut cursor = scratch.path.join("too-deep");
    for _ in 0..65 {
        cursor.push("d");
        fs::create_dir(&cursor).unwrap();
    }
    assert!(FolderDownloadPlan::prepare(&scratch.path, Path::new("too-deep"), allow()).is_err());
}

#[test]
fn manifest_rejects_traversal_missing_parents_duplicates_and_size_overflow() {
    let empty = FolderManifest {
        version: 1,
        root_name: "folder".into(),
        entries: Vec::new(),
        total_bytes: 0,
    };
    for components in [
        vec![".."],
        vec!["a/b"],
        vec!["a\\b"],
        vec!["."],
        vec![""],
        vec!["line\nname"],
    ] {
        let mut bad = empty.clone();
        bad.entries.push(FolderEntry {
            id: 1,
            components: components.into_iter().map(str::to_owned).collect(),
            kind: FolderEntryKind::File,
            size: 0,
        });
        assert!(bad.validate().is_err());
    }
    let mut bad = empty.clone();
    bad.entries.push(FolderEntry {
        id: 1,
        components: vec!["missing".into(), "file".into()],
        kind: FolderEntryKind::File,
        size: 0,
    });
    assert!(bad.validate().is_err());
    let good = FolderEntry {
        id: 1,
        components: vec!["file".into()],
        kind: FolderEntryKind::File,
        size: 0,
    };
    bad = empty.clone();
    bad.entries = vec![good.clone(), good.clone()];
    assert!(bad.validate().is_err());
    bad = empty.clone();
    bad.entries = vec![
        FolderEntry {
            size: u64::MAX,
            ..good
        },
        FolderEntry {
            id: 2,
            components: vec!["second".into()],
            kind: FolderEntryKind::File,
            size: 1,
        },
    ];
    assert!(bad.validate().is_err());
}

#[test]
fn complete_manifest_metadata_and_each_actual_json_page_stay_bounded() {
    let scratch = Scratch::new();
    scratch.mkdir("pages");
    for index in 0..900 {
        fs::write(
            scratch
                .path
                .join(format!("pages/{}-{index:04}", "🦀".repeat(45))),
            b"",
        )
        .unwrap();
    }
    let source = plan(&scratch, "pages");
    let manifest = source.manifest();
    let mut cursor = 0;
    let mut count = 0;
    let mut pages = 0;
    loop {
        let page = manifest.page(cursor).unwrap();
        assert!(serde_json::to_vec(&page).unwrap().len() <= MAX_FOLDER_PAGE_BYTES - 1024);
        assert!(!page.entries.is_empty());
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
    assert_eq!(count, 900);
    assert!(pages > 1);
    assert!(manifest.page(901).is_err());
    let mut huge = FolderManifest {
        version: 1,
        root_name: "folder".into(),
        entries: Vec::new(),
        total_bytes: 0,
    };
    let mut parent = Vec::new();
    for id in 1..=31 {
        parent.push("x".repeat(220));
        huge.entries.push(FolderEntry {
            id,
            components: parent.clone(),
            kind: FolderEntryKind::Directory,
            size: 0,
        });
    }
    for id in 32..=400 {
        let mut path = parent.clone();
        path.push(format!("file-{id}"));
        huge.entries.push(FolderEntry {
            id,
            components: path,
            kind: FolderEntryKind::File,
            size: 0,
        });
    }
    assert!(
        huge.validate().is_err(),
        "Deep manifests cannot exceed the 2 MiB metadata budget"
    );
}

#[test]
fn tampered_unpublished_spool_cannot_mint_a_group_and_drop_cleans_it() {
    let scratch = Scratch::new();
    scratch.mkdir("source");
    fs::write(scratch.path.join("source/file"), b"data").unwrap();
    let manifest = plan(&scratch, "source").manifest().clone();
    let id = manifest.entries[0].id;
    let mut builder =
        ReceivedFolderBuilder::create(&scratch.path, "tampered", manifest, allow()).unwrap();
    let mut receiver = FileTransferReceiver::default();
    builder
        .import(id, receive(&scratch, &mut receiver, id, b"data"))
        .unwrap();
    fs::write(scratch.path.join("tampered"), b"changed").unwrap();
    assert!(builder.finish().is_err());
    assert!(!scratch.path.join("tampered").exists());
}

#[test]
fn a_group_spool_is_retired_when_its_last_local_receipt_is_dropped() {
    let scratch = Scratch::new();
    scratch.mkdir("source");
    let manifest = plan(&scratch, "source").manifest().clone();
    let group =
        ReceivedFolderBuilder::create(&scratch.path, "unpublished-cache", manifest, allow())
            .unwrap()
            .finish()
            .unwrap();
    let retained = group.clone();
    drop(group);
    assert!(scratch.path.join("unpublished-cache").is_file());
    drop(retained);
    assert!(!scratch.path.join("unpublished-cache").exists());
}

#[test]
fn a_planned_source_reader_rejects_changes_and_permission_loss_after_open() {
    let scratch = Scratch::new();
    scratch.mkdir("source");
    fs::write(scratch.path.join("source/file"), b"original bytes").unwrap();
    let active = Arc::new(AtomicBool::new(true));
    let current = active.clone();
    let guard: Admission = Arc::new(move || current.load(Ordering::Acquire));
    let source = FolderDownloadPlan::prepare(&scratch.path, Path::new("source"), guard).unwrap();
    let id = source.manifest().entries[0].id;
    let (mut reader, _, _) = source.open_file(id).unwrap();
    let mut buffer = [0; 3];
    assert_eq!(reader.read(&mut buffer).unwrap(), 3);
    assert_eq!(&buffer, b"ori");
    fs::write(scratch.path.join("source/file"), b"changed content longer").unwrap();
    assert!(
        reader.read(&mut buffer).is_err(),
        "A changed source cannot produce a success EOF after open"
    );
    active.store(false, Ordering::Release);
    assert!(reader.read(&mut buffer).is_err());
}

#[test]
fn existing_spool_symlink_and_nonprivate_storage_are_refused_without_touching_target() {
    let scratch = Scratch::new();
    scratch.mkdir("source");
    let manifest = plan(&scratch, "source").manifest().clone();
    fs::write(scratch.path.join("foreign"), b"keep").unwrap();
    symlink(
        scratch.path.join("foreign"),
        scratch.path.join("spool-link"),
    )
    .unwrap();
    assert!(
        ReceivedFolderBuilder::create(&scratch.path, "spool-link", manifest.clone(), allow())
            .is_err()
    );
    assert_eq!(fs::read(scratch.path.join("foreign")).unwrap(), b"keep");
    scratch.mkdir("public-cache");
    fs::set_permissions(
        scratch.path.join("public-cache"),
        fs::Permissions::from_mode(0o755),
    )
    .unwrap();
    assert!(
        ReceivedFolderBuilder::create(
            &scratch.path.join("public-cache"),
            "spool",
            manifest,
            allow()
        )
        .is_err()
    );
    assert!(!scratch.path.join("public-cache/spool").exists());
}

#[test]
fn actual_file_chunker_source_mutation_cannot_advance_to_receiver_success_eof() {
    let scratch = Scratch::new();
    scratch.mkdir("source");
    fs::write(scratch.path.join("source/file"), vec![3; 65_536]).unwrap();
    let source = plan(&scratch, "source");
    let id = source.manifest().entries[0].id;
    let (mut reader, _, total) = source.open_file(id).unwrap();
    let start = FileStartPayload {
        transfer_id: "source-changed".into(),
        file_name: "wire.bin".into(),
        total_bytes: total,
        direction: "download".into(),
        remote_path: None,
    };
    let mut receiver = FileTransferReceiver::default();
    assert_eq!(
        receiver
            .start(&start, Some(&scratch.path.join("incoming")))
            .state,
        FileTransferState::Accepted
    );
    let mut chunks = lumina_core::FileChunker::new(16_384);
    let (offset, eof, bytes) = chunks.next_chunk(&mut reader).unwrap().unwrap();
    assert!(!eof);
    assert_eq!(
        receiver.chunk(&start.transfer_id, offset, eof, bytes).state,
        FileTransferState::Progress
    );
    fs::write(scratch.path.join("source/file"), vec![9; 131_072]).unwrap();
    assert!(chunks.next_chunk(&mut reader).is_err());
    assert!(receiver.take_committed_file(&start.transfer_id).is_none());
    assert_eq!(
        fs::read_dir(scratch.path.join("incoming")).unwrap().count(),
        1,
        "The real source has an owned receive partial"
    );
    assert_eq!(
        receiver.cancel(&start.transfer_id).state,
        FileTransferState::Cancelled
    );
    assert_eq!(
        fs::read_dir(scratch.path.join("incoming")).unwrap().count(),
        0,
        "Cancellation removes the actual partial"
    );
}

fn group_from_source(
    scratch: &Scratch,
    source_name: &str,
    spool: &str,
) -> Arc<lumina_core::folder_transfer::CommittedReceivedFolder> {
    let source = plan(scratch, source_name);
    let mut builder =
        ReceivedFolderBuilder::create(&scratch.path, spool, source.manifest().clone(), allow())
            .unwrap();
    let mut receiver = FileTransferReceiver::default();
    for entry in source
        .manifest()
        .entries
        .iter()
        .filter(|entry| entry.kind == FolderEntryKind::File)
    {
        let (mut file, _, _) = source.open_file(entry.id).unwrap();
        let mut bytes = Vec::new();
        file.read_to_end(&mut bytes).unwrap();
        builder
            .import(entry.id, receive(scratch, &mut receiver, entry.id, &bytes))
            .unwrap();
    }
    builder.finish().unwrap()
}
fn export_staging(parent: &Path) -> PathBuf {
    fs::read_dir(parent)
        .unwrap()
        .map(|entry| entry.unwrap().path())
        .find(|entry| {
            entry
                .file_name()
                .unwrap()
                .to_string_lossy()
                .starts_with(".lumina-folder-")
        })
        .unwrap()
}

#[test]
fn genuine_group_export_preserves_unicode_spaces_empty_and_hidden_directories() {
    let scratch = Scratch::new();
    scratch.mkdir("旅 📁");
    scratch.mkdir("destination");
    fs::create_dir(scratch.path.join("旅 📁/.empty")).unwrap();
    fs::create_dir(scratch.path.join("旅 📁/日本語")).unwrap();
    fs::write(
        scratch.path.join("旅 📁/日本語/ hello 🦀.txt"),
        b"saved bytes",
    )
    .unwrap();
    fs::write(scratch.path.join("旅 📁/zero"), []).unwrap();
    let receipt = group_from_source(&scratch, "旅 📁", "spool");
    let parent = scratch.path.join("destination");
    let mut export = lumina_core::folder_transfer::FolderExport::create(&parent, "旅 📁").unwrap();
    export.write_group(receipt.clone(), &allow()).unwrap();
    assert!(
        !parent.join("旅 📁").exists(),
        "No visible incomplete folder"
    );
    assert_eq!(export.commit(&allow()).unwrap(), parent.join("旅 📁"));
    assert_eq!(
        fs::read(parent.join("旅 📁/日本語/ hello 🦀.txt")).unwrap(),
        b"saved bytes"
    );
    assert!(parent.join("旅 📁/.empty").is_dir());
    assert_eq!(fs::read(parent.join("旅 📁/zero")).unwrap(), b"");
    receipt.revoke().unwrap();
    assert_eq!(
        fs::read(parent.join("旅 📁/日本語/ hello 🦀.txt")).unwrap(),
        b"saved bytes",
        "Forget never deletes exported user data"
    );
    assert_eq!(fs::read_dir(parent).unwrap().count(), 1);
}

#[test]
fn folder_export_requires_actual_group_copy_even_for_empty_folder() {
    let scratch = Scratch::new();
    scratch.mkdir("empty");
    scratch.mkdir("destination");
    let parent = scratch.path.join("destination");
    let export = lumina_core::folder_transfer::FolderExport::create(&parent, "empty").unwrap();
    assert!(export.commit(&allow()).is_err());
    assert_eq!(fs::read_dir(&parent).unwrap().count(), 0);
    let group = group_from_source(&scratch, "empty", "empty-spool");
    let mut export = lumina_core::folder_transfer::FolderExport::create(&parent, "empty").unwrap();
    export.write_group(group, &allow()).unwrap();
    assert!(export.commit(&allow()).unwrap().is_dir());
}

#[test]
fn export_never_overwrites_existing_visible_folder_or_file() {
    let scratch = Scratch::new();
    scratch.mkdir("source");
    scratch.mkdir("destination");
    fs::write(scratch.path.join("source/file"), b"new").unwrap();
    let group = group_from_source(&scratch, "source", "spool");
    let parent = scratch.path.join("destination");
    fs::write(parent.join("source"), b"original").unwrap();
    let mut export = lumina_core::folder_transfer::FolderExport::create(&parent, "source").unwrap();
    export.write_group(group, &allow()).unwrap();
    assert!(export.commit(&allow()).is_err());
    assert_eq!(fs::read(parent.join("source")).unwrap(), b"original");
    assert_eq!(
        fs::read_dir(&parent).unwrap().count(),
        1,
        "Only owned staging was removed"
    );
}

#[test]
fn chosen_directory_replacement_rejects_export_and_cleans_only_original_staging() {
    let scratch = Scratch::new();
    scratch.mkdir("source");
    scratch.mkdir("destination");
    fs::write(scratch.path.join("source/file"), b"new").unwrap();
    let group = group_from_source(&scratch, "source", "spool");
    let parent = scratch.path.join("destination");
    let mut export = lumina_core::folder_transfer::FolderExport::create(&parent, "source").unwrap();
    export.write_group(group, &allow()).unwrap();
    fs::rename(&parent, scratch.path.join("original-destination")).unwrap();
    scratch.mkdir("destination");
    fs::write(parent.join("foreign"), b"keep").unwrap();
    assert!(export.commit(&allow()).is_err());
    assert_eq!(fs::read(parent.join("foreign")).unwrap(), b"keep");
    assert_eq!(
        fs::read_dir(scratch.path.join("original-destination"))
            .unwrap()
            .count(),
        0
    );
    assert!(!parent.join("source").exists());
}

#[test]
fn revoked_source_or_cancelled_export_cannot_publish_and_abort_is_owned() {
    let scratch = Scratch::new();
    scratch.mkdir("source");
    scratch.mkdir("destination");
    fs::write(scratch.path.join("source/file"), b"new").unwrap();
    let group = group_from_source(&scratch, "source", "spool");
    let parent = scratch.path.join("destination");
    let mut export = lumina_core::folder_transfer::FolderExport::create(&parent, "source").unwrap();
    export.write_group(group.clone(), &allow()).unwrap();
    group.revoke().unwrap();
    assert!(export.commit(&allow()).is_err());
    assert_eq!(fs::read_dir(&parent).unwrap().count(), 0);
    let export = lumina_core::folder_transfer::FolderExport::create(&parent, "cancelled").unwrap();
    export.abort().unwrap();
    assert_eq!(fs::read_dir(&parent).unwrap().count(), 0);
}

#[test]
fn ambiguous_private_tree_retains_and_reports_foreign_symlink_instead_of_deleting() {
    let scratch = Scratch::new();
    scratch.mkdir("destination");
    fs::write(scratch.path.join("unrelated"), b"keep").unwrap();
    let parent = scratch.path.join("destination");
    let export = lumina_core::folder_transfer::FolderExport::create(&parent, "empty").unwrap();
    let staging = export_staging(&parent);
    symlink(scratch.path.join("unrelated"), staging.join("foreign")).unwrap();
    assert!(export.abort().is_err());
    assert!(
        staging
            .join("foreign")
            .symlink_metadata()
            .unwrap()
            .file_type()
            .is_symlink()
    );
    assert_eq!(fs::read(scratch.path.join("unrelated")).unwrap(), b"keep");
}

#[test]
fn private_receiver_eof_import_removes_children_and_retires_exact_empty_namespace() {
    use lumina_core::file_transfer::PrivateReceiveDirectory;
    let scratch = Scratch::new();
    scratch.mkdir("source");
    for i in 0..70 {
        fs::write(scratch.path.join(format!("source/{i:02} 🦀")), [i as u8]).unwrap();
    }
    let source = plan(&scratch, "source");
    let namespace = Arc::new(PrivateReceiveDirectory::create_in(&scratch.path).unwrap());
    let private_path = namespace.path().to_owned();
    let mut builder = ReceivedFolderBuilder::create_private(
        namespace.clone(),
        "group",
        source.manifest().clone(),
        allow(),
    )
    .unwrap();
    let mut receiver = FileTransferReceiver::default();
    for entry in &source.manifest().entries {
        let (mut source, _, _) = source.open_file(entry.id).unwrap();
        let mut bytes = Vec::new();
        source.read_to_end(&mut bytes).unwrap();
        let start = FileStartPayload {
            transfer_id: format!("entry-{}", entry.id),
            file_name: "remote ../ wire name".into(),
            total_bytes: bytes.len() as u64,
            direction: "download".into(),
            remote_path: None,
        };
        assert_eq!(
            receiver.start_private(&start, namespace.clone()).state,
            FileTransferState::Accepted
        );
        assert_eq!(
            receiver.chunk(&start.transfer_id, 0, true, &bytes).state,
            FileTransferState::Completed
        );
        builder
            .import(
                entry.id,
                receiver.take_committed_file(&start.transfer_id).unwrap(),
            )
            .unwrap();
        assert_eq!(
            fs::read_dir(&private_path).unwrap().count(),
            1,
            "Only the one spool remains, not hidden children"
        );
    }
    let group = builder.finish().unwrap();
    drop(receiver);
    drop(namespace);
    let retained_reader = group.clone();
    group.revoke().unwrap();
    assert!(
        !private_path.exists(),
        "Retained retired reader Arcs do not retain private directory descriptors or roots"
    );
    assert!(retained_reader.validate().is_err());
    drop(group);
    drop(retained_reader);
}

#[test]
fn export_rejects_parent_writable_by_other_users_before_creating_private_tree() {
    let scratch = Scratch::new();
    scratch.mkdir("shared");
    let parent = scratch.path.join("shared");
    fs::set_permissions(&parent, fs::Permissions::from_mode(0o777)).unwrap();
    assert!(lumina_core::folder_transfer::FolderExport::create(&parent, "folder").is_err());
    assert_eq!(fs::read_dir(&parent).unwrap().count(), 0);
}

#[test]
fn private_cancel_reports_unconfirmed_namespace_cleanup_and_preserves_foreign_data() {
    use lumina_core::file_transfer::PrivateReceiveDirectory;
    let scratch = Scratch::new();
    let namespace = Arc::new(PrivateReceiveDirectory::create_in(&scratch.path).unwrap());
    let path = namespace.path().to_owned();
    let mut receiver = FileTransferReceiver::default();
    let start = FileStartPayload {
        transfer_id: "actual-private-partial".into(),
        file_name: "file".into(),
        total_bytes: 8,
        direction: "download".into(),
        remote_path: None,
    };
    assert_eq!(
        receiver.start_private(&start, namespace.clone()).state,
        FileTransferState::Accepted
    );
    assert_eq!(
        receiver.chunk(&start.transfer_id, 0, false, b"part").state,
        FileTransferState::Progress
    );
    fs::set_permissions(&path, fs::Permissions::from_mode(0o755)).unwrap();
    let cancelled = receiver.cancel(&start.transfer_id);
    assert_eq!(cancelled.state, FileTransferState::Failed);
    assert_eq!(
        cancelled.error,
        Some(lumina_core::control::FileTransferFailure::WriteFailed)
    );
    assert_eq!(
        fs::read_dir(&path).unwrap().count(),
        1,
        "No cleanup is falsely reported across a changed namespace"
    );
    fs::set_permissions(&path, fs::Permissions::from_mode(0o700)).unwrap();
    drop(receiver);
    drop(namespace);
    assert!(
        !path.exists(),
        "Final owned cleanup retries only the actual retained partial"
    );
}

/// RLIMIT changes occur only in an exact owned child test process. The normal
/// shared runner and its HOME/environment are never changed.
#[cfg(all(
    target_pointer_width = "64",
    any(target_os = "linux", target_vendor = "apple")
))]
#[test]
fn private_namespace_descriptor_exhaustion_removes_only_its_exclusive_empty_root() {
    const CHILD: &str = "LUMINA_FOLDER_NAMESPACE_FD_TEST_CHILD";
    if let Some(parent) = std::env::var_os(CHILD) {
        use std::fs::File;
        #[repr(C)]
        #[derive(Clone, Copy)]
        struct Limit {
            current: u64,
            maximum: u64,
        }
        unsafe extern "C" {
            fn getrlimit(resource: i32, limit: *mut Limit) -> i32;
            fn setrlimit(resource: i32, limit: *const Limit) -> i32;
        }
        #[cfg(target_vendor = "apple")]
        const NOFILE: i32 = 8;
        #[cfg(target_os = "linux")]
        const NOFILE: i32 = 7;
        let mut original = Limit {
            current: 0,
            maximum: 0,
        };
        assert_eq!(
            unsafe { getrlimit(NOFILE, &mut original) },
            0,
            "Child RLIMIT setup must succeed"
        );
        struct Restore(Limit);
        impl Drop for Restore {
            fn drop(&mut self) {
                unsafe {
                    setrlimit(NOFILE, &self.0);
                }
            }
        }
        let restore = Restore(original);
        let limit = Limit {
            current: original.current.min(64),
            maximum: original.maximum,
        };
        assert_eq!(
            unsafe { setrlimit(NOFILE, &limit) },
            0,
            "Only the owned child lowers its soft limit"
        );
        let mut held = Vec::new();
        let exhausted = loop {
            match File::open("/dev/null") {
                Ok(file) => {
                    held.push(file);
                    assert!(held.len() <= 64, "Fixture descriptor bound");
                }
                Err(error) => break error,
            }
        };
        assert_eq!(
            exhausted.raw_os_error(),
            Some(24),
            "The fixture must reach actual EMFILE"
        );
        assert!(
            held.len() >= 2,
            "The exact child needs two releasable descriptor slots"
        );
        drop(held.pop());
        drop(held.pop());
        let result =
            lumina_core::file_transfer::PrivateReceiveDirectory::create_in(Path::new(&parent));
        let error = match result {
            Ok(namespace) => {
                drop(namespace);
                None
            }
            Err(error) => Some(error),
        };
        drop(held);
        drop(restore);
        assert_eq!(
            error.and_then(|error| error.raw_os_error()),
            Some(24),
            "The actual constructor must fail at its real descriptor boundary"
        );
        return;
    }
    use std::process::{Command, Stdio};
    use std::time::{Duration, Instant};
    let scratch = Scratch::new();
    scratch.mkdir("namespace-parent");
    let parent = scratch.path.join("namespace-parent");
    let mut child = Command::new(std::env::current_exe().unwrap())
        .args([
            "--exact",
            "private_namespace_descriptor_exhaustion_removes_only_its_exclusive_empty_root",
            "--test-threads=1",
            "--nocapture",
        ])
        .env(CHILD, &parent)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .unwrap();
    let deadline = Instant::now() + Duration::from_secs(10);
    let mut timed_out = false;
    loop {
        if child.try_wait().unwrap().is_some() {
            break;
        }
        if Instant::now() >= deadline {
            timed_out = true;
            child.kill().unwrap();
            break;
        }
        std::thread::sleep(Duration::from_millis(10));
    }
    let output = child.wait_with_output().unwrap();
    let remaining: Vec<_> = fs::read_dir(&parent)
        .unwrap()
        .map(|entry| entry.unwrap().path())
        .collect();
    let leaked_empty_namespace = remaining.iter().any(|path| {
        path.is_dir()
            && path
                .file_name()
                .unwrap()
                .to_string_lossy()
                .starts_with("folder-")
            && fs::read_dir(path).unwrap().next().is_none()
    });
    // Exact child is joined and restored its soft limit before final assertions.
    assert!(
        !timed_out && output.status.success(),
        "Exact child descriptor setup/retirement must pass: {}{}",
        String::from_utf8_lossy(&output.stdout),
        String::from_utf8_lossy(&output.stderr)
    );
    assert!(
        !leaked_empty_namespace && remaining.is_empty(),
        "A failed real constructor must remove its own exclusive empty namespace"
    );
}

#[test]
fn remote_folder_plans_reject_protected_descendants_without_affecting_local_exports() {
    let scratch = Scratch::new();
    scratch.mkdir("Documents");
    scratch.mkdir("Documents/.ssh");
    fs::write(
        scratch.path.join("Documents/.ssh/id_ed25519"),
        b"must never leave the host",
    )
    .unwrap();
    assert!(
        FolderDownloadPlan::prepare_remote(&scratch.path, Path::new("Documents"), allow()).is_err()
    );
    assert!(FolderDownloadPlan::prepare(&scratch.path, Path::new("Documents"), allow()).is_ok());
}
