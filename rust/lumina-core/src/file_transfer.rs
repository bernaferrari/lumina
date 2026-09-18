use std::collections::HashMap;
use std::fs::{self, File, OpenOptions};
use std::io::{Seek, SeekFrom, Write};
use std::path::{Component, Path, PathBuf};
use std::sync::LazyLock;

use parking_lot::Mutex;

use crate::control::FileStartPayload;
use crate::error::{LuminaError, Result};

#[derive(Debug)]
struct ActiveTransfer {
    file_name: String,
    total_bytes: u64,
    path: PathBuf,
    file: File,
    /// Bytes actually written to disk (write_all + flush succeeded). Unlike
    /// the file length this never counts holes in a sparse file, so a dropped
    /// middle chunk cannot masquerade as a complete transfer.
    written_bytes: u64,
}

static INCOMING_DIR: LazyLock<Mutex<PathBuf>> =
    LazyLock::new(|| Mutex::new(PathBuf::from(".luminaflex/incoming")));

static ACTIVE_TRANSFERS: LazyLock<Mutex<HashMap<String, ActiveTransfer>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

/// Configure where received files are written (viewer downloads and host uploads).
pub fn set_incoming_directory(path: impl AsRef<Path>) -> Result<()> {
    let path = path.as_ref().to_path_buf();
    fs::create_dir_all(&path)?;
    *INCOMING_DIR.lock() = path;
    Ok(())
}

pub fn incoming_directory() -> Result<PathBuf> {
    let dir = INCOMING_DIR.lock().clone();
    fs::create_dir_all(&dir)?;
    Ok(dir)
}

pub fn register_incoming_transfer(start: &FileStartPayload) -> Result<PathBuf> {
    register_incoming_transfer_to(start, None)
}

pub fn register_incoming_transfer_to(
    start: &FileStartPayload,
    destination_dir: Option<&Path>,
) -> Result<PathBuf> {
    start.validate()?;
    let custom_dir = destination_dir.is_some();
    let dir = match destination_dir {
        Some(path) => {
            fs::create_dir_all(path)?;
            path.to_path_buf()
        }
        None => incoming_directory()?,
    };

    // Wire-controlled fields are never trusted to build the on-disk path.
    // Both `file_name` and `transfer_id` are reduced to a leaf-only segment
    // (no '/', no '..', no separators) through the same sanitizer; `transfer_id`
    // only disambiguates concurrent transfers of the same file name. This
    // closes the path-traversal vector where `transfer_id = "../../.ssh/..."`
    // escaped the incoming dir because `PathBuf::join` does not neutralize "..".
    let safe_name = sanitize_file_name(&start.file_name);
    let unique_name = if custom_dir {
        safe_name
    } else {
        format!("{}_{}", sanitize_file_name(&start.transfer_id), safe_name)
    };

    // Defense in depth: a leaf name must never carry a root or parent component.
    if Path::new(&unique_name)
        .components()
        .any(|component| matches!(component, Component::RootDir | Component::ParentDir))
    {
        return Err(LuminaError::Transport(
            "unsafe incoming transfer file name".into(),
        ));
    }

    let path = dir.join(&unique_name);
    let file = OpenOptions::new()
        .create(true)
        .write(true)
        .truncate(true)
        .open(&path)?;

    // Containment check: the canonicalized file must live inside the
    // canonicalized destination dir. If a future change lets the leaf escape,
    // refuse it and remove the stray file instead of writing outside the dir.
    let canonical_dir = dir.canonicalize().map_err(LuminaError::Io)?;
    let canonical_path = path.canonicalize().map_err(LuminaError::Io)?;
    if !canonical_path.starts_with(&canonical_dir) {
        let _ = fs::remove_file(&canonical_path);
        return Err(LuminaError::Transport(
            "incoming transfer path escapes destination directory".into(),
        ));
    }

    ACTIVE_TRANSFERS.lock().insert(
        start.transfer_id.clone(),
        ActiveTransfer {
            file_name: unique_name,
            total_bytes: start.total_bytes,
            path: path.clone(),
            file,
            written_bytes: 0,
        },
    );
    Ok(path)
}

pub fn write_incoming_chunk(transfer_id: &str, offset: u64, data: &[u8]) -> Result<u64> {
    let mut transfers = ACTIVE_TRANSFERS.lock();
    let transfer = transfers
        .get_mut(transfer_id)
        .ok_or_else(|| LuminaError::Transport(format!("unknown transfer {transfer_id}")))?;

    // Reject writes that would extend the file past the declared total size.
    // Without this bound an attacker-controlled offset creates a sparse file
    // far larger than `total_bytes` and exhausts disk (disk-exhaustion DoS).
    let chunk_len = u64::try_from(data.len()).unwrap_or(u64::MAX);
    let end = offset
        .checked_add(chunk_len)
        .ok_or_else(|| LuminaError::Transport("chunk offset + length overflows u64".into()))?;
    if end > transfer.total_bytes {
        return Err(LuminaError::Transport(format!(
            "chunk end {end} exceeds declared total {} bytes",
            transfer.total_bytes
        )));
    }

    transfer
        .file
        .seek(SeekFrom::Start(offset))
        .map_err(LuminaError::Io)?;
    let write_result = transfer
        .file
        .write_all(data)
        .and_then(|()| transfer.file.flush());
    if let Err(error) = write_result {
        return Err(LuminaError::Io(error));
    }

    // Only a successful write_all+flush counts toward the durable total.
    transfer.written_bytes = transfer.written_bytes.saturating_add(chunk_len);
    Ok(end)
}

/// Durable (successfully written) byte count for an active transfer.
pub fn transfer_written_bytes(transfer_id: &str) -> Option<u64> {
    ACTIVE_TRANSFERS
        .lock()
        .get(transfer_id)
        .map(|transfer| transfer.written_bytes)
}

pub fn transfer_total_bytes(transfer_id: &str) -> Option<u64> {
    ACTIVE_TRANSFERS
        .lock()
        .get(transfer_id)
        .map(|transfer| transfer.total_bytes)
}

pub fn transfer_file_name(transfer_id: &str) -> Option<String> {
    ACTIVE_TRANSFERS
        .lock()
        .get(transfer_id)
        .map(|transfer| transfer.file_name.clone())
}

pub fn finish_transfer(transfer_id: &str) -> Option<PathBuf> {
    let mut transfers = ACTIVE_TRANSFERS.lock();
    let transfer = transfers.remove(transfer_id)?;
    if transfer.written_bytes != transfer.total_bytes {
        // Truncated/incomplete transfer: do not report success. Remove the
        // partial file so callers cannot mistake a hole-riddled download for
        // a completed one.
        tracing::warn!(
            "transfer {transfer_id} incomplete: {} of {} bytes written; removing partial file {}",
            transfer.written_bytes,
            transfer.total_bytes,
            transfer.path.display()
        );
        let _ = fs::remove_file(&transfer.path);
        return None;
    }
    Some(transfer.path)
}

fn sanitize_file_name(name: &str) -> String {
    Path::new(name)
        .file_name()
        .and_then(|leaf| leaf.to_str())
        .unwrap_or("received.bin")
        .chars()
        .map(|ch| {
            if ch.is_ascii_alphanumeric() || ch == '.' || ch == '-' || ch == '_' {
                ch
            } else {
                '_'
            }
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use std::sync::atomic::{AtomicU64, Ordering};

    use super::*;
    use crate::control::FileStartPayload;

    // The global incoming dir + active-transfer table are process-wide state.
    // Serialize the tests that touch them so parallel `cargo test` threads
    // don't clobber each other's incoming directory.
    static TEST_GUARD: std::sync::Mutex<()> = std::sync::Mutex::new(());
    static SEQ: AtomicU64 = AtomicU64::new(0);

    fn scratch_incoming_dir() -> PathBuf {
        let n = SEQ.fetch_add(1, Ordering::SeqCst);
        std::env::temp_dir().join(format!("lumina-core-ft-{n}"))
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
        assert_eq!(sanitize_file_name("my doc (1).pdf"), "my_doc__1_.pdf");
        // Path-traversal payloads reduce to a harmless leaf, never None.
        assert_eq!(
            sanitize_file_name("../../.ssh/authorized_keys_x"),
            "authorized_keys_x"
        );
        assert_eq!(sanitize_file_name(".."), "received.bin");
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
}
