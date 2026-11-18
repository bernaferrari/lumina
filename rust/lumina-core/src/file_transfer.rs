#[cfg(unix)]
mod catalog;
mod committed;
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
use std::sync::Arc;

use std::collections::HashMap;
use std::fs::{self, File};
use std::io::{Read, Seek, SeekFrom, Write};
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

impl IncomingFileTransfers {
    pub fn with_limits(limits: UploadLimits) -> Self {
        Self {
            transfers: HashMap::new(),
            cleanup_paths: Vec::new(),
            limits,
            accepted_bytes: 0,
        }
    }
    pub fn limits(&self) -> &UploadLimits {
        &self.limits
    }
    /// Bytes this connection already accepted plus what its active transfers
    /// may still write.
    fn committed_to_session(&self) -> u64 {
        self.accepted_bytes
            .saturating_add(self.in_flight_remaining())
    }
    fn in_flight_remaining(&self) -> u64 {
        self.transfers
            .values()
            .fold(0, |sum, transfer| sum.saturating_add(transfer.remaining()))
    }
    /// Check a declared size against the budgets before anything is created.
    pub fn admit_declared(&self, declared: u64) -> Result<()> {
        self.limits
            .admit_declared(declared, self.committed_to_session())
            .map_err(LuminaError::Io)
    }
    /// Check that `bytes` more fit this connection's session budget.
    pub fn admit_session_bytes(&self, bytes: u64) -> Result<()> {
        if self.committed_to_session().saturating_add(bytes) > self.limits.max_session_bytes {
            return Err(LuminaError::Io(limits::session_exceeded(
                self.limits.max_session_bytes,
            )));
        }
        Ok(())
    }
    /// Probe free space for a newly created destination; remove it if refused.
    fn admit_space(
        &self,
        file: &File,
        destination: &AuthenticDestination,
        total: u64,
    ) -> Result<()> {
        let needed = total.saturating_add(self.in_flight_remaining());
        if let Err(error) = self.limits.ensure_space(file, needed) {
            tracing::warn!("upload refused: {error}");
            let _ = destination.remove_owned();
            return Err(LuminaError::Io(error));
        }
        Ok(())
    }
    pub fn register(&mut self, start: &FileStartPayload) -> Result<PathBuf> {
        self.register_to(start, None)
    }
    pub fn register_to(
        &mut self,
        start: &FileStartPayload,
        destination_dir: Option<&Path>,
    ) -> Result<PathBuf> {
        self.register_in(start, destination_dir, destination_dir.is_some())
    }

    /// A catalog-bound app download with an exclusive name for this transfer.
    pub fn register_incoming_at(
        &mut self,
        start: &FileStartPayload,
        incoming: &Path,
    ) -> Result<PathBuf> {
        self.register_in(start, Some(incoming), false)
    }

    fn register_in(
        &mut self,
        start: &FileStartPayload,
        destination_dir: Option<&Path>,
        custom_dir: bool,
    ) -> Result<PathBuf> {
        start.validate()?;
        self.cleanup_paths
            .retain(|transfer| match transfer.destination.remove_owned() {
                Ok(()) => false,
                Err(error) => error.kind() != std::io::ErrorKind::NotFound,
            });
        if let Err(error) = self.admit_declared(start.total_bytes) {
            tracing::warn!("upload refused: {error}");
            return Err(error);
        }
        let dir = match destination_dir {
            Some(path) => {
                if custom_dir {
                    fs::create_dir_all(path)?;
                }
                path.to_path_buf()
            }
            None => incoming_directory()?,
        };

        let unique_name = incoming_leaf_name(start, custom_dir);

        // Defense in depth: a leaf name must never carry a root or parent component.
        if Path::new(&unique_name)
            .components()
            .any(|component| matches!(component, Component::RootDir | Component::ParentDir))
        {
            return Err(LuminaError::Transport(
                "unsafe incoming transfer file name".into(),
            ));
        }

        // Admit the ID before opening anything: a second start must not replace
        // the open file belonging to a transfer already in progress.
        if self.transfers.contains_key(&start.transfer_id) {
            return Err(LuminaError::Transport(
                "transfer already in progress".into(),
            ));
        }
        let canonical_dir = dir.canonicalize().map_err(LuminaError::Io)?;
        let path = canonical_dir.join(&unique_name);
        // Exclusive creation refuses existing files and symlinks atomically. Never
        // truncate a chosen destination or follow its symlink before validating it.
        // The folder was resolved before this point, so an ancestor swapped for a
        // symlink in between must not redirect the create: on Unix the directory
        // is opened component by component with O_NOFOLLOW and the file is created
        // (and later removed) relative to that held descriptor.
        #[cfg(unix)]
        let (file, destination) = {
            let _ = custom_dir;
            let directory = Arc::new(crate::folder_transfer::open_anchor(&canonical_dir)?);
            let file = create_exclusive_at(&directory, &unique_name)?;
            match AuthenticDestination::capture_held(
                directory.clone(),
                canonical_dir.clone(),
                unique_name.clone(),
                &file,
            ) {
                Ok(destination) => (file, destination),
                Err(error) => {
                    let _ = rustix::fs::unlinkat(
                        directory.as_ref(),
                        unique_name.as_str(),
                        rustix::fs::AtFlags::empty(),
                    );
                    return Err(LuminaError::Io(error));
                }
            }
        };
        #[cfg(not(unix))]
        let (file, destination) = {
            let _ = custom_dir;
            let file = create_exclusive(&path)?;
            let destination = AuthenticDestination::capture(path.clone(), &file)?;
            (file, destination)
        };
        self.admit_space(&file, &destination, start.total_bytes)?;

        self.transfers.insert(
            start.transfer_id.clone(),
            ActiveTransfer::new(
                unique_name,
                start.total_bytes,
                path.clone(),
                file,
                destination,
            ),
        );
        Ok(path)
    }

    #[cfg(unix)]
    pub fn register_private(
        &mut self,
        start: &FileStartPayload,
        directory: Arc<PrivateReceiveDirectory>,
    ) -> Result<PathBuf> {
        start.validate()?;
        if self.transfers.contains_key(&start.transfer_id) {
            return Err(LuminaError::Transport(
                "transfer already in progress".into(),
            ));
        }
        if let Err(error) = self.admit_declared(start.total_bytes) {
            tracing::warn!("folder upload entry refused: {error}");
            return Err(error);
        }
        let child = directory.create()?;
        let path = directory.path.join(child.name());
        let destination = AuthenticDestination::capture_private(
            directory,
            child.name().to_owned(),
            child.file(),
        )?;
        let (file, _) = child.into_parts();
        self.admit_space(&file, &destination, start.total_bytes)?;
        self.transfers.insert(
            start.transfer_id.clone(),
            ActiveTransfer::new(
                sanitize_file_name(&start.file_name),
                start.total_bytes,
                path.clone(),
                file,
                destination,
            ),
        );
        Ok(path)
    }

    pub fn write(&mut self, transfer_id: &str, offset: u64, data: &[u8]) -> Result<u64> {
        let transfer = self
            .transfers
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

        // File chunks travel on an ordered control stream. Require the next
        // contiguous offset; holes and duplicate/overlapping writes are failures.
        if offset != transfer.written_bytes {
            return Err(LuminaError::Transport(format!(
                "chunk offset {offset} does not match received bytes {}",
                transfer.written_bytes
            )));
        }

        // Budgets count the bytes actually accepted, not the declared size.
        if end > self.limits.max_file_bytes {
            return Err(LuminaError::Io(std::io::Error::new(
                std::io::ErrorKind::FileTooLarge,
                format!(
                    "file exceeds the {} byte upload limit",
                    self.limits.max_file_bytes
                ),
            )));
        }
        if self.accepted_bytes.saturating_add(chunk_len) > self.limits.max_session_bytes {
            return Err(LuminaError::Io(limits::session_exceeded(
                self.limits.max_session_bytes,
            )));
        }
        // Another writer may fill the disk while this file streams: probe again
        // before the reserve could be used up.
        if transfer.unchecked_bytes.saturating_add(chunk_len) >= self.limits.recheck_bytes {
            if let Err(error) = self
                .limits
                .ensure_space(&transfer.file, transfer.remaining())
            {
                tracing::warn!("upload aborted: {error}");
                return Err(LuminaError::Io(error));
            }
            transfer.unchecked_bytes = 0;
        }

        transfer.file.seek(SeekFrom::Start(offset))?;
        let write_result = transfer
            .file
            .write_all(data)
            .and_then(|()| transfer.file.flush());
        if let Err(error) = write_result {
            return Err(LuminaError::Io(error));
        }

        // Only a successful write_all+flush counts toward the durable total.
        transfer.accepted_digest.update(data);
        transfer.written_bytes = end;
        transfer.unchecked_bytes = transfer.unchecked_bytes.saturating_add(chunk_len);
        self.accepted_bytes = self.accepted_bytes.saturating_add(chunk_len);
        Ok(end)
    }

    pub fn written_bytes(&self, id: &str) -> Option<u64> {
        self.transfers
            .get(id)
            .map(|transfer| transfer.written_bytes)
    }
    pub fn total_bytes(&self, id: &str) -> Option<u64> {
        self.transfers.get(id).map(|transfer| transfer.total_bytes)
    }
    pub fn file_name(&self, id: &str) -> Option<String> {
        self.transfers
            .get(id)
            .map(|transfer| transfer.file_name.clone())
    }
    pub fn len(&self) -> usize {
        self.transfers.len() + self.cleanup_paths.len()
    }
    pub fn is_empty(&self) -> bool {
        self.transfers.is_empty() && self.cleanup_paths.is_empty()
    }
    pub fn retire(&mut self) -> Result<()> {
        let active = std::mem::take(&mut self.transfers);
        self.cleanup_paths.extend(active.into_values());
        let mut retained = Vec::new();
        let mut first = None;
        for transfer in self.cleanup_paths.drain(..) {
            match transfer.destination.remove_owned() {
                Ok(()) => {}
                Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
                Err(error) => {
                    if first.is_none() {
                        first = Some(error);
                    }
                    retained.push(transfer);
                }
            }
        }
        self.cleanup_paths = retained;
        first.map_or(Ok(()), |error| Err(LuminaError::Io(error)))
    }
    pub fn cancel(&mut self, id: &str) -> Result<Option<(u64, u64)>> {
        let Some(transfer) = self.transfers.remove(id) else {
            return Ok(None);
        };
        let counts = (transfer.written_bytes, transfer.total_bytes);
        if let Err(error) = transfer.destination.remove_owned()
            && error.kind() != std::io::ErrorKind::NotFound
        {
            self.cleanup_paths.push(transfer);
            return Err(LuminaError::Io(error));
        }
        Ok(Some(counts))
    }
    pub fn finish(&mut self, transfer_id: &str) -> Option<PathBuf> {
        self.finish_committed(transfer_id)
            .map(|receipt| receipt.path())
    }

    pub fn finish_committed(&mut self, transfer_id: &str) -> Option<Arc<CommittedReceivedFile>> {
        let transfers = &mut self.transfers;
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
            if transfer.destination.remove_owned().is_err() {
                self.cleanup_paths.push(transfer);
            }
            return None;
        }
        if transfer.file.sync_all().is_err() {
            if transfer.destination.remove_owned().is_err() {
                self.cleanup_paths.push(transfer);
            }
            return None;
        }
        // Identity comes from the authentic descriptor, not a pathname sampled after close.
        if transfer.destination.validate().is_err() {
            // A replacement belongs to somebody else. Preserve it, close only our descriptor.
            return None;
        }
        CommittedReceivedFile::from_committed(
            transfer.destination,
            transfer.file,
            transfer.total_bytes,
            transfer.accepted_digest.finish(),
        )
        .ok()
    }
}

/// Exclusive creation refuses an existing file or symlink at the leaf.
#[cfg(not(unix))]
fn create_exclusive(path: &Path) -> std::io::Result<File> {
    fs::OpenOptions::new()
        .create_new(true)
        .write(true)
        .read(true)
        .open(path)
}

/// Create `name` exclusively inside the already-resolved `directory` without
/// following a symlink anywhere on the way. Every component is opened with
/// `O_NOFOLLOW | O_DIRECTORY` from `/` (as downloads do), and the leaf is
/// created relative to the final directory descriptor, so swapping any
/// ancestor for a symlink after resolution fails instead of redirecting.
#[cfg(all(unix, test))]
fn create_exclusive_in(directory: &Path, name: &str) -> std::io::Result<File> {
    let parent = crate::folder_transfer::open_anchor(directory)?;
    create_exclusive_at(&parent, name)
}

/// `openat(O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600)` relative to a held
/// directory descriptor.
#[cfg(unix)]
fn create_exclusive_at(directory: &File, name: &str) -> std::io::Result<File> {
    use rustix::fs::{Mode, OFlags, openat};
    let file = openat(
        directory,
        name,
        OFlags::CREATE | OFlags::EXCL | OFlags::RDWR | OFlags::NOFOLLOW | OFlags::CLOEXEC,
        Mode::from_raw_mode(0o600),
    )?;
    Ok(File::from(file))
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
}
