use std::fs;
use std::path::Path;

use crate::error::{LuminaError, Result};

use super::listing::home_directory;
use super::policy::resolve_safe_path;

/// Resolve a download target and open it in one step.
///
/// The returned size is taken from the open handle's metadata — the same
/// descriptor the caller reads chunks from — so the advertised total and the
/// byte stream cannot diverge due to a TOCTOU gap between a path stat and the
/// later open. A file that changes size after this point is handled by the
/// sender's read-driven eof (see [`crate::file_transfer::FileChunker`]); the
/// advertised total is only used for progress reporting.
pub fn open_download_file(requested_path: &str) -> Result<(fs::File, String, u64)> {
    let home = home_directory().ok_or_else(|| LuminaError::Transport("home unavailable".into()))?;
    let path = resolve_safe_path(requested_path, &home)?;
    let file = open_regular_download(&path)?;
    let metadata = file.metadata().map_err(LuminaError::Io)?;
    let file_name = path
        .file_name()
        .and_then(|name| name.to_str())
        .unwrap_or("download.bin")
        .to_string();
    Ok((file, file_name, metadata.len()))
}

/// Open the already policy-checked canonical target without following a
/// replacement symlink. NONBLOCK makes a racing FIFO harmless; the descriptor
/// must still be a regular file before it can enter the transfer worker.
pub(super) fn open_regular_download(path: &Path) -> Result<fs::File> {
    #[cfg(unix)]
    let file = {
        use rustix::fs::{Mode, OFlags, openat};
        let parent = path
            .parent()
            .ok_or_else(|| LuminaError::Transport("download target has no parent".into()))?;
        let parent = crate::folder_transfer::open_anchor(parent)?;
        let name = path
            .file_name()
            .ok_or_else(|| LuminaError::Transport("download target has no filename".into()))?;
        fs::File::from(
            openat(
                &parent,
                name,
                OFlags::RDONLY | OFlags::NOFOLLOW | OFlags::NONBLOCK | OFlags::CLOEXEC,
                Mode::empty(),
            )
            .map_err(std::io::Error::from)?,
        )
    };
    #[cfg(windows)]
    let file = open_windows_download(path)?;
    #[cfg(not(any(unix, windows)))]
    let file = fs::File::open(path)?;
    if !file.metadata()?.is_file() {
        return Err(LuminaError::Transport(
            "only regular files can be downloaded".into(),
        ));
    }
    Ok(file)
}

/// Open the leaf itself rather than whatever a symlink, junction or other
/// reparse point names (`FILE_FLAG_OPEN_REPARSE_POINT`), then refuse the handle
/// if it is one: Windows' equivalent of `O_NOFOLLOW` on the final component.
#[cfg(windows)]
fn open_windows_download(path: &Path) -> Result<fs::File> {
    use std::os::windows::fs::{MetadataExt, OpenOptionsExt};
    const FILE_FLAG_OPEN_REPARSE_POINT: u32 = 0x0020_0000;
    const FILE_ATTRIBUTE_REPARSE_POINT: u32 = 0x0000_0400;
    let file = fs::OpenOptions::new()
        .read(true)
        .custom_flags(FILE_FLAG_OPEN_REPARSE_POINT)
        .open(path)?;
    let metadata = file.metadata()?;
    if metadata.file_type().is_symlink()
        || metadata.file_attributes() & FILE_ATTRIBUTE_REPARSE_POINT != 0
    {
        return Err(LuminaError::Transport(
            "only regular files can be downloaded".into(),
        ));
    }
    Ok(file)
}
