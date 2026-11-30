#[cfg(unix)]
mod catalog;
mod committed;
mod incoming;
#[cfg(test)]
mod limit_tests;
mod limits;
#[cfg(unix)]
pub use catalog::{ReceivedFileCatalog, ReceivedFileCatalogEntry};
pub use limits::{
    DEFAULT_MAX_UPLOAD_FILE_BYTES, DEFAULT_MAX_UPLOAD_SESSION_BYTES, DiskSpace,
    FREE_SPACE_RECHECK_BYTES, FREE_SPACE_RESERVE_PERCENT, FreeSpaceProbe,
    MAX_FREE_SPACE_RESERVE_BYTES, MIN_FREE_SPACE_RESERVE_BYTES, UploadLimits, host_upload_limits,
    is_capacity_error, set_host_upload_limits,
};
#[cfg(unix)]
mod private;
mod receiver;
use committed::AuthenticDestination;
pub use committed::CommittedReceivedFile;
#[cfg(unix)]
pub use private::PrivateReceiveDirectory;
pub use receiver::FileTransferReceiver;
use std::collections::HashMap;
use std::fs::{self, File};
use std::io::Read;
use std::path::{Path, PathBuf};
use std::sync::LazyLock;

use parking_lot::Mutex;

use crate::control::FileStartPayload;
use crate::error::Result;

#[derive(Debug)]
struct ActiveTransfer {
    file_name: String,
    total_bytes: u64,
    path: PathBuf,
    file: File,
    destination: AuthenticDestination,
    /// Contiguous bytes accepted by write_all + flush. Repeated or skipped
    /// offsets cannot inflate this count or create holes in a received file.
    written_bytes: u64,
    /// Bytes accepted since free space was last probed.
    unchecked_bytes: u64,
    accepted_digest: AcceptedFileDigest,
}

impl ActiveTransfer {
    fn new(
        file_name: String,
        total_bytes: u64,
        path: PathBuf,
        file: File,
        destination: AuthenticDestination,
    ) -> Self {
        Self {
            file_name,
            total_bytes,
            path,
            file,
            destination,
            written_bytes: 0,
            unchecked_bytes: 0,
            accepted_digest: AcceptedFileDigest::new(),
        }
    }
    fn remaining(&self) -> u64 {
        self.total_bytes.saturating_sub(self.written_bytes)
    }
}

/// Digest only successfully accepted contiguous bytes, never declared sizes or paths.
#[derive(Clone)]
struct AcceptedFileDigest(ring::digest::Context);
impl std::fmt::Debug for AcceptedFileDigest {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter.write_str("AcceptedFileDigest")
    }
}
impl AcceptedFileDigest {
    fn new() -> Self {
        Self(ring::digest::Context::new(&ring::digest::SHA256))
    }
    fn update(&mut self, bytes: &[u8]) {
        self.0.update(bytes);
    }
    fn finish(self) -> [u8; 32] {
        let mut digest = [0; 32];
        digest.copy_from_slice(self.0.finish().as_ref());
        digest
    }
}

static INCOMING_DIR: LazyLock<Mutex<PathBuf>> =
    LazyLock::new(|| Mutex::new(PathBuf::from(".lumina/incoming")));

static ACTIVE_TRANSFERS: LazyLock<Mutex<IncomingFileTransfers>> =
    LazyLock::new(|| Mutex::new(IncomingFileTransfers::default()));

/// Files belonging to one authenticated connection. Retiring the connection
/// deletes only its unfinished destinations; committed files have left this table.
#[derive(Default, Debug)]
pub struct IncomingFileTransfers {
    transfers: HashMap<String, ActiveTransfer>,
    cleanup_paths: Vec<ActiveTransfer>,
    limits: UploadLimits,
    /// Every byte accepted on this connection, including partial files that
    /// were removed later.
    accepted_bytes: u64,
}

impl Drop for IncomingFileTransfers {
    fn drop(&mut self) {
        for (_, transfer) in self.transfers.drain() {
            let _ = transfer.destination.remove_owned();
            drop(transfer.file);
        }
        for transfer in self.cleanup_paths.drain(..) {
            let _ = transfer.destination.remove_owned();
        }
    }
}

/// Configure where received files are written (viewer downloads and host uploads).
/// Directories this creates are `0700` on Unix; existing ones keep their mode.
pub fn set_incoming_directory(path: impl AsRef<Path>) -> Result<()> {
    let path = path.as_ref().to_path_buf();
    create_private_dir_all(&path)?;
    *INCOMING_DIR.lock() = path;
    Ok(())
}

/// For a directory Lumina owns outright (the host's `~/.lumina/incoming`):
/// like [`set_incoming_directory`], and on Unix an existing directory owned by
/// this user is tightened to `0700`, together with its `.lumina` parent.
pub fn set_private_incoming_directory(path: impl AsRef<Path>) -> Result<()> {
    let path = path.as_ref();
    set_incoming_directory(path)?;
    #[cfg(unix)]
    {
        tighten_owned_directory(path)?;
        if let Some(parent) = path
            .parent()
            .filter(|parent| parent.file_name().is_some_and(|name| name == ".lumina"))
        {
            tighten_owned_directory(parent)?;
        }
    }
    Ok(())
}

pub fn incoming_directory() -> Result<PathBuf> {
    let dir = INCOMING_DIR.lock().clone();
    create_private_dir_all(&dir)?;
    Ok(dir)
}

/// `create_dir_all`, but every directory it creates is `0700` on Unix.
fn create_private_dir_all(path: &Path) -> std::io::Result<()> {
    let mut builder = fs::DirBuilder::new();
    builder.recursive(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::DirBuilderExt;
        builder.mode(0o700);
    }
    builder.create(path)
}

/// Remove group and other permissions from a real directory owned by this
/// user. The directory is opened without following symlinks and changed
/// through that descriptor; somebody else's directory is left alone.
#[cfg(unix)]
fn tighten_owned_directory(path: &Path) -> std::io::Result<()> {
    use std::os::unix::fs::MetadataExt;
    // Resolve the ancestors (macOS temp and home paths may pass through
    // symlinks such as /var), but never follow the directory itself.
    let (Some(parent), Some(name)) = (path.parent(), path.file_name()) else {
        return Ok(());
    };
    let parent = if parent.as_os_str().is_empty() {
        std::env::current_dir()?
    } else {
        parent.canonicalize()?
    };
    let directory = crate::folder_transfer::open_anchor(&parent.join(name))?;
    let metadata = directory.metadata()?;
    if metadata.uid() != rustix::process::geteuid().as_raw() || metadata.mode() & 0o077 == 0 {
        return Ok(());
    }
    rustix::fs::fchmod(
        &directory,
        rustix::fs::Mode::from_raw_mode((metadata.mode() & 0o700) as rustix::fs::RawMode),
    )?;
    Ok(())
}

pub fn register_incoming_transfer(start: &FileStartPayload) -> Result<PathBuf> {
    register_incoming_transfer_to(start, None)
}

pub fn register_incoming_transfer_to(
    start: &FileStartPayload,
    destination_dir: Option<&Path>,
) -> Result<PathBuf> {
    ACTIVE_TRANSFERS.lock().register_to(start, destination_dir)
}
pub fn write_incoming_chunk(transfer_id: &str, offset: u64, data: &[u8]) -> Result<u64> {
    ACTIVE_TRANSFERS.lock().write(transfer_id, offset, data)
}
pub fn transfer_written_bytes(transfer_id: &str) -> Option<u64> {
    ACTIVE_TRANSFERS.lock().written_bytes(transfer_id)
}
pub fn transfer_total_bytes(transfer_id: &str) -> Option<u64> {
    ACTIVE_TRANSFERS.lock().total_bytes(transfer_id)
}
pub fn transfer_file_name(transfer_id: &str) -> Option<String> {
    ACTIVE_TRANSFERS.lock().file_name(transfer_id)
}
pub fn finish_transfer(transfer_id: &str) -> Option<PathBuf> {
    ACTIVE_TRANSFERS.lock().finish(transfer_id)
}

/// Read-driven chunk plan for one outbound file transfer.
///
/// `eof` is decided by the *next* read returning no bytes (one chunk of
/// lookahead), never by comparing the sent offset against a size observed
/// before the transfer started. A file that grows after open therefore never
/// reports a truncated stream as complete, and a file that shrinks still
/// produces an eof chunk instead of leaving the receiver waiting forever.
/// The advertised total from the open handle stays unchanged for progress
/// reporting; completeness on the receiving side is enforced by
/// [`finish_transfer`].
pub struct FileChunker {
    /// Chunk waiting to be sent (valid bytes: `..pending_len`).
    pending: Vec<u8>,
    pending_len: usize,
    /// Scratch buffer for the lookahead read; swaps with `pending` so the two
    /// allocations live for the whole transfer.
    lookahead: Vec<u8>,
    offset: u64,
    primed: bool,
    finished: bool,
}

impl FileChunker {
    pub fn new(chunk_size: usize) -> Self {
        Self {
            pending: vec![0u8; chunk_size],
            pending_len: 0,
            lookahead: vec![0u8; chunk_size],
            offset: 0,
            primed: false,
            finished: false,
        }
    }

    /// Advance to the next chunk, reading from `file`.
    ///
    /// Returns `Some((offset, eof, bytes))` where `bytes` borrows the internal
    /// buffer and stays valid until the next call. Every transfer ends with
    /// exactly one `eof == true` item — empty when the file had no bytes —
    /// after which `None` is returned.
    pub fn next_chunk<'a, R: Read>(
        &'a mut self,
        file: &mut R,
    ) -> std::io::Result<Option<(u64, bool, &'a [u8])>> {
        if self.finished {
            return Ok(None);
        }
        if !self.primed {
            self.pending_len = file.read(&mut self.pending)?;
            self.primed = true;
        }
        let offset = self.offset;
        let len = self.pending_len;
        if len == 0 {
            // Empty file (or every byte already sent): close the transfer
            // with a single empty eof chunk so the receiver can finish.
            self.finished = true;
            return Ok(Some((offset, true, &self.pending[..0])));
        }
        let lookahead_len = file.read(&mut self.lookahead)?;
        let eof = lookahead_len == 0;
        self.offset = offset.saturating_add(u64::try_from(len).unwrap_or(u64::MAX));
        // Rotate the buffers: the lookahead becomes the next pending chunk and
        // the just-consumed buffer (now holding the bytes to send) is handed
        // back through the returned borrow.
        std::mem::swap(&mut self.pending, &mut self.lookahead);
        self.pending_len = lookahead_len;
        if eof {
            self.finished = true;
        }
        Ok(Some((offset, eof, &self.lookahead[..len])))
    }
}

/// The on-disk leaf name an incoming transfer is created under.
///
/// Wire-controlled fields are never trusted to build the on-disk path.
/// The filename keeps its valid UTF-8 basename. Transfer IDs keep their
/// ASCII-only leaf reduction and only disambiguate default destinations.
/// Neither wire-controlled field can supply a path separator or parent
/// component; PathBuf::join alone would not neutralize traversal.
/// Public (hidden) so rust/fuzz can check that invariant directly.
#[doc(hidden)]
pub fn incoming_leaf_name(start: &FileStartPayload, custom_dir: bool) -> String {
    let safe_name = sanitize_file_name(&start.file_name);
    if custom_dir {
        safe_name
    } else {
        format!("{}_{}", sanitize_transfer_id(&start.transfer_id), safe_name)
    }
}

pub(crate) fn sanitize_file_name(name: &str) -> String {
    let leaf = Path::new(name)
        .file_name()
        .and_then(|leaf| leaf.to_str())
        .unwrap_or("received.bin");
    // Keep ordinary Unicode and punctuation. Actual separators, controls, and
    // reserved ASCII remain reduced, without normalizing or truncating the name.
    // Trailing ASCII spaces retain the existing reduction rather than introduce
    // an implicitly trimmed Windows destination.
    let trailing_spaces = leaf.trim_end_matches(' ').len();
    leaf.char_indices()
        .map(|(index, ch)| {
            if ch.is_control()
                || is_invisible_format_char(ch)
                || matches!(ch, '<' | '>' | ':' | '"' | '/' | '\\' | '|' | '?' | '*')
                || (ch == ' ' && index >= trailing_spaces)
            {
                '_'
            } else {
                ch
            }
        })
        .collect()
}

/// Bidirectional overrides, embeddings and isolates can make
/// `invoice\u{202E}fdp.exe` display as `invoiceexe.pdf`; zero-width and other
/// invisible format characters make two different names look identical.
fn is_invisible_format_char(ch: char) -> bool {
    matches!(
        ch,
        '\u{00AD}'                      // soft hyphen
            | '\u{061C}'                // Arabic letter mark
            | '\u{180E}'                // Mongolian vowel separator
            | '\u{200B}'..='\u{200F}'   // zero-width space/non-joiner/joiner, LRM, RLM
            | '\u{202A}'..='\u{202E}'   // bidi embeddings and overrides
            | '\u{2060}'..='\u{2064}'   // word joiner, invisible operators
            | '\u{2066}'..='\u{2069}'   // bidi isolates
            | '\u{206A}'..='\u{206F}'   // deprecated format controls
            | '\u{FEFF}'                // zero-width no-break space / BOM
            | '\u{FFF9}'..='\u{FFFB}' // interlinear annotation
    )
}

fn sanitize_transfer_id(name: &str) -> String {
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
mod tests;
