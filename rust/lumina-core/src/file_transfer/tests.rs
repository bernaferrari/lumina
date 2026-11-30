use std::sync::atomic::{AtomicU64, Ordering};

#[cfg(all(unix, test))]
use super::incoming::create_exclusive_in;
use super::*;
use crate::control::FileStartPayload;
use crate::error::LuminaError;

// The global incoming dir + active-transfer table are process-wide state.
// Serialize the tests that touch them so parallel `cargo test` threads
// don't clobber each other's incoming directory.
static TEST_GUARD: std::sync::Mutex<()> = std::sync::Mutex::new(());
static SEQ: AtomicU64 = AtomicU64::new(0);

fn scratch_incoming_dir() -> PathBuf {
    let n = SEQ.fetch_add(1, Ordering::SeqCst);
    std::env::temp_dir().join(format!("lumina-core-ft-{}-{n}", std::process::id()))
}

fn start_payload(transfer_id: &str, file_name: &str, total_bytes: u64) -> FileStartPayload {
    FileStartPayload {
        transfer_id: transfer_id.into(),
        file_name: file_name.into(),
        total_bytes,
        direction: "download".into(),
        remote_path: None,
    }
}

#[test]
fn sanitizes_file_names() {
    assert_eq!(sanitize_file_name("../../etc/passwd"), "passwd");
    assert_eq!(sanitize_file_name("my doc (1).pdf"), "my doc (1).pdf");
    // Path-traversal payloads reduce to a harmless leaf, never None.
    assert_eq!(
        sanitize_file_name("../../.ssh/authorized_keys_x"),
        "authorized_keys_x"
    );
    assert_eq!(sanitize_file_name(".."), "received.bin");
}

#[test]
fn safe_unicode_names_preserve_bytes_without_expanding_the_wire_name() {
    for name in [
        "résumé.pdf",
        "报告 (副本).txt",
        "📷 photo.png",
        "e\u{301}.txt",
    ] {
        assert_eq!(sanitize_file_name(name), name);
    }
    assert_eq!(sanitize_file_name("trailing space "), "trailing space_");
    assert_eq!(sanitize_file_name("bad<name>?:*.txt"), "bad_name____.txt");
    assert_eq!(sanitize_file_name("control\0.txt"), "control_.txt");
    assert_eq!(sanitize_file_name(""), "received.bin");
}

#[test]
fn bidi_controls_and_invisible_format_characters_are_replaced() {
    // U+202E makes this display as "invoiceexe.pdf".
    assert_eq!(
        sanitize_file_name("invoice\u{202E}fdp.exe"),
        "invoice_fdp.exe"
    );
    for invisible in [
        '\u{200B}', '\u{200C}', '\u{200D}', '\u{200E}', '\u{200F}', '\u{202A}', '\u{202B}',
        '\u{202C}', '\u{202D}', '\u{202E}', '\u{2066}', '\u{2067}', '\u{2068}', '\u{2069}',
        '\u{061C}', '\u{FEFF}', '\u{2060}', '\u{00AD}',
    ] {
        let name = format!("a{invisible}b.txt");
        assert_eq!(
            sanitize_file_name(&name),
            "a_b.txt",
            "U+{:04X}",
            invisible as u32
        );
    }
    // Visible scripts written right to left are kept as they are.
    assert_eq!(sanitize_file_name("تقرير.pdf"), "تقرير.pdf");
    assert_eq!(sanitize_file_name("דוח.pdf"), "דוח.pdf");
}

#[cfg(unix)]
#[test]
fn private_incoming_directory_is_created_and_tightened_to_owner_only() {
    use std::os::unix::fs::PermissionsExt;
    let _guard = TEST_GUARD.lock().unwrap_or_else(|error| error.into_inner());
    let previous = INCOMING_DIR.lock().clone();
    let root = scratch_incoming_dir();
    let _cleanup = RemoveOnDrop(root.clone());
    let mode = |path: &Path| fs::metadata(path).unwrap().permissions().mode() & 0o777;

    // Fresh: every directory Lumina creates is 0700.
    let fresh = root.join("fresh/.lumina/incoming");
    set_private_incoming_directory(&fresh).unwrap();
    assert_eq!(mode(&fresh), 0o700);
    assert_eq!(mode(fresh.parent().unwrap()), 0o700);
    assert_eq!(mode(&root.join("fresh")), 0o700);

    // Existing and too open: tightened, together with its `.lumina` parent.
    let existing = root.join("old/.lumina/incoming");
    fs::create_dir_all(&existing).unwrap();
    fs::set_permissions(&existing, fs::Permissions::from_mode(0o755)).unwrap();
    fs::set_permissions(
        existing.parent().unwrap(),
        fs::Permissions::from_mode(0o775),
    )
    .unwrap();
    fs::set_permissions(root.join("old"), fs::Permissions::from_mode(0o755)).unwrap();
    set_private_incoming_directory(&existing).unwrap();
    assert_eq!(mode(&existing), 0o700);
    assert_eq!(mode(existing.parent().unwrap()), 0o700);
    assert_eq!(
        mode(&root.join("old")),
        0o755,
        "unrelated parents are left alone"
    );

    // A plain incoming directory (a viewer's chosen folder) keeps its mode.
    let chosen = root.join("Downloads");
    fs::create_dir_all(&chosen).unwrap();
    fs::set_permissions(&chosen, fs::Permissions::from_mode(0o755)).unwrap();
    set_incoming_directory(&chosen).unwrap();
    assert_eq!(mode(&chosen), 0o755);
    let _ = set_incoming_directory(&previous);
}

#[cfg(unix)]
#[test]
fn partial_removal_is_relative_to_the_held_directory_not_its_path() {
    let root = scratch_incoming_dir();
    fs::create_dir_all(root.join("inbox")).unwrap();
    fs::create_dir_all(root.join("elsewhere")).unwrap();
    let root = root.canonicalize().unwrap();
    let _cleanup = RemoveOnDrop(root.clone());
    let mut transfers = IncomingFileTransfers::default();
    let start = start_payload("held", "report.txt", 8);
    let created = transfers
        .register_to(&start, Some(&root.join("inbox")))
        .unwrap();
    transfers.write("held", 0, b"part").unwrap();

    // The destination folder is swapped for a symlink to a folder holding
    // a different file under the same name.
    fs::rename(root.join("inbox"), root.join("moved")).unwrap();
    std::os::unix::fs::symlink(root.join("elsewhere"), root.join("inbox")).unwrap();
    fs::write(root.join("elsewhere/report.txt"), b"foreign").unwrap();
    assert_eq!(created, root.join("inbox/report.txt"));

    transfers.cancel("held").unwrap();
    assert_eq!(
        fs::read(root.join("elsewhere/report.txt")).unwrap(),
        b"foreign",
        "cleanup must not follow the swapped path"
    );
    assert!(
        !root.join("moved/report.txt").exists(),
        "the owned partial file is removed where it really is"
    );
}

#[test]
fn transfer_id_ascii_reduction_is_unchanged_by_filename_preservation() {
    assert_eq!(sanitize_transfer_id("résumé name"), "r_sum__name");
    assert_eq!(sanitize_transfer_id("../../etc/passwd"), "passwd");
    assert_eq!(sanitize_transfer_id(".."), "received.bin");
    assert_eq!(sanitize_transfer_id("my doc (1).pdf"), "my_doc__1_.pdf");
}

#[test]
fn transfer_id_cannot_escape_incoming_dir() {
    let _guard = TEST_GUARD.lock().unwrap();
    let dir = scratch_incoming_dir();
    let previous = INCOMING_DIR.lock().clone();
    set_incoming_directory(&dir).expect("set incoming dir");

    // A malicious transfer_id that used to traverse out via PathBuf::join.
    let payload = start_payload("../../.ssh/authorized_keys_x", "passwd", 16);
    let path = register_incoming_transfer(&payload).expect("register transfer");

    let canonical_root = dir.canonicalize().expect("canonicalize dir");
    let canonical_file = path.canonicalize().expect("canonicalize file");

    // Always restore global state and clean up, even if assertions panic.
    let _ = finish_transfer(&payload.transfer_id);
    let _ = set_incoming_directory(&previous);
    let _ = std::fs::remove_dir_all(&dir);

    // Security property #1: the file is contained inside the incoming dir.
    assert!(
        canonical_file.starts_with(&canonical_root),
        "transfer path {canonical_file:?} escaped incoming dir {canonical_root:?}"
    );
    // Security property #2: it is a DIRECT child of the incoming dir — the
    // sanitizer stripped both the `..` traversal AND the `.ssh/` subdirectory
    // component, so no nested directory was created and the attacker cannot
    // target `~/.ssh/authorized_keys`.
    assert_eq!(
        canonical_file.parent(),
        Some(canonical_root.as_path()),
        "transfer file landed outside the incoming dir: {canonical_file:?}"
    );
    // The on-disk leaf must carry no path separator and no parent component.
    let leaf = canonical_file
        .file_name()
        .map(|s| s.to_string_lossy().into_owned())
        .unwrap_or_default();
    assert!(
        !leaf.contains('/') && !leaf.contains('\\') && !leaf.contains(".."),
        "leaf name still carries path/traversal characters: {leaf}"
    );
}

#[test]
fn rejects_chunk_beyond_declared_total() {
    let _guard = TEST_GUARD.lock().unwrap();
    let dir = scratch_incoming_dir();
    let previous = INCOMING_DIR.lock().clone();
    set_incoming_directory(&dir).expect("set incoming dir");

    let payload = start_payload("abc", "movie.mkv", 10);
    register_incoming_transfer(&payload).expect("register");

    // In-bounds write succeeds.
    assert_eq!(write_incoming_chunk("abc", 0, &[0u8; 10]).unwrap(), 10);
    // Offset exactly at total with empty data is allowed (end == total).
    assert_eq!(write_incoming_chunk("abc", 10, &[]).unwrap(), 10);
    // One byte past total is rejected (would extend the file).
    let err = write_incoming_chunk("abc", 10, &[1u8]).unwrap_err();
    assert!(matches!(err, LuminaError::Transport(_)), "{err:?}");
    // Out-of-bounds offset rejected (sparse-file disk-exhaustion guard).
    let err = write_incoming_chunk("abc", 1_000_000, &[0u8; 4]).unwrap_err();
    assert!(matches!(err, LuminaError::Transport(_)), "{err:?}");
    // Offset + length overflow is rejected rather than wrapping around.
    let err = write_incoming_chunk("abc", u64::MAX, &[0u8; 1]).unwrap_err();
    assert!(matches!(err, LuminaError::Transport(_)), "{err:?}");

    let _ = finish_transfer("abc");
    let _ = set_incoming_directory(&previous);
    let _ = std::fs::remove_dir_all(&dir);
}

#[cfg(unix)]
#[test]
fn destination_symlink_rejection_preserves_the_outside_file() {
    let _guard = TEST_GUARD.lock().unwrap_or_else(|error| error.into_inner());
    let root = scratch_incoming_dir();
    let dir = root.join("incoming");
    fs::create_dir_all(&dir).unwrap();
    let victim = root.join("original.txt");
    fs::write(&victim, b"keep original content").unwrap();
    std::os::unix::fs::symlink(&victim, dir.join("chosen.txt")).unwrap();
    let start = start_payload("symlink", "chosen.txt", 4);
    let result = register_incoming_transfer_to(&start, Some(&dir));
    let original = fs::read(&victim);
    let _ = finish_transfer(&start.transfer_id);
    let _ = fs::remove_dir_all(&root);
    assert!(result.is_err(), "a destination symlink must be refused");
    assert_eq!(original.unwrap(), b"keep original content");
}

#[cfg(unix)]
#[test]
fn upload_creation_refuses_an_ancestor_swapped_for_a_symlink() {
    let root = scratch_incoming_dir();
    fs::create_dir_all(root.join("home/Documents/inbox")).unwrap();
    fs::create_dir_all(root.join("elsewhere/inbox")).unwrap();
    let root = root.canonicalize().unwrap();
    let _cleanup = RemoveOnDrop(root.clone());
    // The destination as the upload policy resolved it.
    let resolved = root.join("home/Documents/inbox");
    drop(create_exclusive_in(&resolved, "before.txt").unwrap());
    assert!(resolved.join("before.txt").is_file());

    // A local process swaps a component after resolution, before creation.
    fs::rename(root.join("home/Documents"), root.join("home/moved")).unwrap();
    std::os::unix::fs::symlink(root.join("elsewhere"), root.join("home/Documents")).unwrap();
    let error = create_exclusive_in(&resolved, "after.txt").unwrap_err();
    assert_ne!(error.kind(), std::io::ErrorKind::AlreadyExists, "{error}");
    assert!(!root.join("elsewhere/inbox/after.txt").exists());
    assert!(!root.join("home/moved/inbox/after.txt").exists());

    // The final directory itself swapped for a symlink is refused as well.
    fs::remove_file(root.join("home/Documents")).unwrap();
    fs::rename(root.join("home/moved"), root.join("home/Documents")).unwrap();
    fs::rename(&resolved, root.join("home/Documents/old-inbox")).unwrap();
    std::os::unix::fs::symlink(root.join("elsewhere/inbox"), &resolved).unwrap();
    assert!(create_exclusive_in(&resolved, "after.txt").is_err());
    assert!(!root.join("elsewhere/inbox/after.txt").exists());
}

#[cfg(unix)]
struct RemoveOnDrop(PathBuf);

#[cfg(unix)]
impl Drop for RemoveOnDrop {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

#[test]
fn existing_destination_is_preserved_when_a_transfer_starts() {
    let _guard = TEST_GUARD.lock().unwrap_or_else(|error| error.into_inner());
    let dir = scratch_incoming_dir();
    fs::create_dir_all(&dir).unwrap();
    let destination = dir.join("chosen.txt");
    fs::write(&destination, b"original").unwrap();
    let start = start_payload("existing", "chosen.txt", 4);
    let result = register_incoming_transfer_to(&start, Some(&dir));
    let content = fs::read(&destination).unwrap();
    let _ = finish_transfer(&start.transfer_id);
    let _ = fs::remove_dir_all(&dir);
    assert!(
        result.is_err(),
        "a new upload must not silently replace an existing file"
    );
    assert_eq!(content, b"original");
}

#[test]
fn duplicate_transfer_id_cannot_replace_an_active_destination() {
    let _guard = TEST_GUARD.lock().unwrap_or_else(|error| error.into_inner());
    let dir = scratch_incoming_dir();
    let start = start_payload("duplicate", "first.txt", 4);
    let first = register_incoming_transfer_to(&start, Some(&dir)).unwrap();
    write_incoming_chunk(&start.transfer_id, 0, b"safe").unwrap();
    let other = start_payload("duplicate", "second.txt", 4);
    let result = register_incoming_transfer_to(&other, Some(&dir));
    let finished = finish_transfer(&start.transfer_id);
    let content = fs::read(&first).unwrap();
    let second_exists = dir.join("second.txt").exists();
    let _ = fs::remove_dir_all(&dir);
    assert!(result.is_err());
    assert_eq!(finished, Some(first));
    assert_eq!(content, b"safe");
    assert!(!second_exists);
}

#[test]
fn overlapping_chunks_cannot_fake_a_completed_transfer() {
    let _guard = TEST_GUARD.lock().unwrap_or_else(|error| error.into_inner());
    let dir = scratch_incoming_dir();
    let start = start_payload("overlap", "chosen.txt", 8);
    let path = register_incoming_transfer_to(&start, Some(&dir)).unwrap();
    write_incoming_chunk(&start.transfer_id, 0, b"first").unwrap();
    let repeated = write_incoming_chunk(&start.transfer_id, 0, b"bad");
    let finished = finish_transfer(&start.transfer_id);
    let remains = path.exists();
    let _ = fs::remove_dir_all(&dir);
    assert!(
        repeated.is_err(),
        "overlap must not count toward file completeness"
    );
    assert!(finished.is_none(), "the last three bytes never arrived");
    assert!(!remains, "an incomplete received file must be removed");
}

/// Drive one chunker to exhaustion, returning `(offset, len, eof)` per
/// emitted chunk. `advertised_total` models a size observed before the
/// stream is read; the reader may yield more (grow) or fewer (shrink)
/// bytes than that stale figure.
fn drain_chunker<R: Read>(reader: &mut R, chunk_size: usize) -> Vec<(u64, usize, bool)> {
    let mut chunker = FileChunker::new(chunk_size);
    let mut chunks = Vec::new();
    while let Some((offset, eof, bytes)) = chunker.next_chunk(reader).expect("read chunk") {
        chunks.push((offset, bytes.len(), eof));
    }
    chunks
}

#[test]
fn empty_file_emits_exactly_one_empty_eof_chunk() {
    let mut empty = std::io::Cursor::new(Vec::new());
    assert_eq!(
        drain_chunker(&mut empty, 8),
        vec![(0, 0, true)],
        "an empty file must close the transfer with one empty eof chunk"
    );
}

#[test]
fn grown_file_never_marks_eof_at_the_stale_total() {
    // The advertised total (10) goes stale: the stream actually yields 25
    // bytes (file grew after the size was observed). eof must follow the
    // read stream, not the stale total, or the receiver would accept a
    // truncated download as complete.
    let mut grown = std::io::Cursor::new(vec![7u8; 25]);
    let chunks = drain_chunker(&mut grown, 8);
    let eof_count = chunks.iter().filter(|(_, _, eof)| *eof).count();
    assert_eq!(eof_count, 1, "exactly one eof chunk: {chunks:?}");
    assert_eq!(
        chunks.last(),
        Some(&(24, 1, true)),
        "eof lands at the end of the actual byte stream, not the stale total"
    );
    // No chunk before the final one carries eof.
    assert!(chunks[..chunks.len() - 1].iter().all(|(_, _, eof)| !eof));
}

#[test]
fn shrunk_file_still_emits_exactly_one_eof_chunk() {
    // Advertised total 25 but the stream yields only 10 bytes (file
    // shrank after the size was observed). eof must still be emitted at
    // the real end instead of the sender silently stopping.
    let mut shrunk = std::io::Cursor::new(vec![7u8; 10]);
    let chunks = drain_chunker(&mut shrunk, 8);
    assert_eq!(
        chunks,
        vec![(0, 8, false), (8, 2, true)],
        "shrunken file must end with exactly one eof=true chunk"
    );
}

#[test]
fn exact_multiple_of_chunk_size_ends_with_full_eof_chunk() {
    let mut aligned = std::io::Cursor::new(vec![7u8; 16]);
    assert_eq!(
        drain_chunker(&mut aligned, 8),
        vec![(0, 8, false), (8, 8, true)]
    );
}
