use std::collections::HashMap;
use std::fs::{self, File};
use std::io::{Seek, SeekFrom, Write};
use std::path::{Component, Path, PathBuf};
use std::sync::Arc;

use super::committed::{AuthenticDestination, CommittedReceivedFile};
use super::limits::{self, UploadLimits};
#[cfg(unix)]
use super::private::PrivateReceiveDirectory;
use super::{
    ActiveTransfer, IncomingFileTransfers, incoming_directory, incoming_leaf_name,
    sanitize_file_name,
};
use crate::control::FileStartPayload;
use crate::error::{LuminaError, Result};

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
pub(super) fn create_exclusive_in(directory: &Path, name: &str) -> std::io::Result<File> {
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
