//! Complete local downloads before publishing their final filename.

use std::fs::{self, DirBuilder, OpenOptions};
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

use same_file::Handle;

use crate::error::Result;

static NEXT_STAGE: AtomicU64 = AtomicU64::new(0);

/// Saves only a new destination. Existing files and symlinks are never replaced.
/// A failed read, write or sync leaves the final path untouched; a successful
/// return means the fully synced file was published with an exclusive hard link.
pub fn save_received_file(remote: &mut impl Read, local_path: &Path) -> Result<u64> {
    save_received_file_with_commit(remote, local_path, |staged, destination| {
        fs::hard_link(staged, destination)
    })
}

/// Lets the transfer owner check its lease while publishing the synced file.
pub fn save_received_file_with_commit(
    remote: &mut impl Read,
    local_path: &Path,
    commit: impl FnOnce(&Path, &Path) -> io::Result<()>,
) -> Result<u64> {
    match fs::symlink_metadata(local_path) {
        Ok(_) => return Err(io::Error::from(io::ErrorKind::AlreadyExists).into()),
        Err(error) if error.kind() == io::ErrorKind::NotFound => {}
        Err(error) => return Err(error.into()),
    }
    let mut stage = DownloadStage::new(local_path)?;
    let mut total = 0u64;
    let mut buffer = [0u8; 64 * 1024];
    loop {
        let count = match remote.read(&mut buffer) {
            Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
            result => result?,
        };
        if count == 0 {
            break;
        }
        stage.file.as_file_mut().write_all(&buffer[..count])?;
        total += count as u64;
    }
    stage.file.as_file().sync_all()?;
    if !stage.owns_directory() || !path_is_owned(&stage.path, &stage.file) {
        return Err(io::Error::other("Temporary download ownership changed").into());
    }
    // Unlike rename or File::create, hard_link fails if the final name appears
    // during the transfer. The final name can only expose complete file bytes.
    commit(&stage.path, local_path)?;
    // Publication is the commit point. Temporary cleanup cannot turn a saved
    // file into a failed transfer; Drop retries without deleting foreign paths.
    if let Err(error) = stage.cleanup() {
        tracing::warn!(kind = ?error.kind(), "Received file saved; temporary cleanup is pending");
    }
    Ok(total)
}

struct DownloadStage {
    directory: PathBuf,
    directory_owner: Handle,
    path: PathBuf,
    file: Handle,
    cleaned: bool,
}

impl DownloadStage {
    fn new(local_path: &Path) -> io::Result<Self> {
        let parent = local_path
            .parent()
            .filter(|parent| !parent.as_os_str().is_empty())
            .unwrap_or_else(|| Path::new("."));
        fs::create_dir_all(parent)?;
        let directory = create_private_directory(parent)?;
        let directory_owner = Handle::from_path(&directory)?;
        let path = directory.join("download.part");
        let mut options = OpenOptions::new();
        options.create_new(true).read(true).write(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            options.mode(0o600);
        }
        let file = match options.open(&path) {
            Ok(file) => Handle::from_file(file)?,
            Err(error) => {
                if path_is_owned(&directory, &directory_owner) {
                    let _ = fs::remove_dir(&directory);
                }
                return Err(error);
            }
        };
        Ok(Self {
            directory,
            directory_owner,
            path,
            file,
            cleaned: false,
        })
    }

    fn owns_directory(&self) -> bool {
        path_is_owned(&self.directory, &self.directory_owner)
    }

    fn cleanup(&mut self) -> io::Result<()> {
        if self.cleaned {
            return Ok(());
        }
        if !self.owns_directory() {
            return Err(io::Error::other(
                "Temporary download directory ownership changed",
            ));
        }
        match fs::symlink_metadata(&self.path) {
            Ok(_) if path_is_owned(&self.path, &self.file) => fs::remove_file(&self.path)?,
            Ok(_) => {
                return Err(io::Error::other(
                    "Temporary download file ownership changed",
                ));
            }
            Err(error) if error.kind() == io::ErrorKind::NotFound => {}
            Err(error) => return Err(error),
        }
        // Never recurse: files added or replaced by another owner are retained.
        fs::remove_dir(&self.directory)?;
        self.cleaned = true;
        Ok(())
    }
}

impl Drop for DownloadStage {
    fn drop(&mut self) {
        if let Err(error) = self.cleanup() {
            tracing::warn!(kind = ?error.kind(), "Temporary download cleanup could not be confirmed");
        }
    }
}

fn path_is_owned(path: &Path, owner: &Handle) -> bool {
    fs::symlink_metadata(path).is_ok_and(|metadata| !metadata.file_type().is_symlink())
        && Handle::from_path(path).is_ok_and(|current| current == *owner)
}

fn create_private_directory(parent: &Path) -> io::Result<PathBuf> {
    let mut builder = DirBuilder::new();
    #[cfg(unix)]
    {
        use std::os::unix::fs::DirBuilderExt;
        builder.mode(0o700);
    }
    for _ in 0..32 {
        let sequence = NEXT_STAGE
            .try_update(Ordering::Relaxed, Ordering::Relaxed, |value| {
                value.checked_add(1)
            })
            .map_err(|_| io::Error::other("Temporary download identity exhausted"))?;
        let path = parent.join(format!(
            ".lumina-download-{}-{sequence}",
            std::process::id()
        ));
        match builder.create(&path) {
            Ok(()) => return Ok(path),
            Err(error) if error.kind() == io::ErrorKind::AlreadyExists => continue,
            Err(error) => return Err(error),
        }
    }
    Err(io::Error::other("Temporary download directory unavailable"))
}

#[cfg(test)]
mod ownership_tests {
    use std::io::{self, Read};

    use super::*;

    #[cfg(unix)]
    #[test]
    fn stage_is_private_until_its_complete_file_is_published() {
        use std::os::unix::fs::PermissionsExt;

        let scratch = scratch_directory();
        let destination = scratch.join("received.bin");
        let mut stage = DownloadStage::new(&destination).unwrap();
        assert_eq!(
            fs::metadata(&stage.directory).unwrap().permissions().mode() & 0o777,
            0o700
        );
        assert_eq!(
            stage
                .file
                .as_file()
                .metadata()
                .unwrap()
                .permissions()
                .mode()
                & 0o777,
            0o600
        );
        assert!(!destination.exists());
        stage.file.as_file_mut().write_all(b"partial").unwrap();
        stage.cleanup().unwrap();
        assert_eq!(fs::read_dir(&scratch).unwrap().count(), 0);
        fs::remove_dir(&scratch).unwrap();
    }

    #[test]
    fn failed_read_never_deletes_a_replaced_stage_file() {
        let scratch = scratch_directory();
        let destination = scratch.join("received.bin");
        let mut foreign_path = None;
        struct ReplaceAndFail<'a> {
            parent: &'a Path,
            foreign: &'a mut Option<PathBuf>,
        }
        impl Read for ReplaceAndFail<'_> {
            fn read(&mut self, _bytes: &mut [u8]) -> io::Result<usize> {
                let directory = fs::read_dir(self.parent)?.next().unwrap()?.path();
                let path = directory.join("download.part");
                fs::remove_file(&path)?;
                fs::write(&path, b"foreign replacement")?;
                *self.foreign = Some(path);
                Err(io::Error::new(
                    io::ErrorKind::ConnectionReset,
                    "test read failure",
                ))
            }
        }
        let result = save_received_file(
            &mut ReplaceAndFail {
                parent: &scratch,
                foreign: &mut foreign_path,
            },
            &destination,
        );
        assert!(result.is_err());
        assert!(!destination.exists());
        let foreign_path = foreign_path.expect("reader replaced the stage path");
        assert_eq!(fs::read(&foreign_path).unwrap(), b"foreign replacement");
        // Test fixture cleanup is explicit; production cleanup preserved it.
        fs::remove_file(&foreign_path).unwrap();
        fs::remove_dir(foreign_path.parent().unwrap()).unwrap();
        fs::remove_dir(&scratch).unwrap();
    }

    #[test]
    fn successful_read_cannot_publish_a_replaced_stage_file() {
        let scratch = scratch_directory();
        let destination = scratch.join("received.bin");
        let mut foreign_path = None;
        struct ReplaceAndFinish<'a> {
            parent: &'a Path,
            foreign: &'a mut Option<PathBuf>,
        }
        impl Read for ReplaceAndFinish<'_> {
            fn read(&mut self, _bytes: &mut [u8]) -> io::Result<usize> {
                let directory = fs::read_dir(self.parent)?.next().unwrap()?.path();
                let path = directory.join("download.part");
                fs::remove_file(&path)?;
                fs::write(&path, b"foreign replacement")?;
                *self.foreign = Some(path);
                Ok(0)
            }
        }
        let result = save_received_file(
            &mut ReplaceAndFinish {
                parent: &scratch,
                foreign: &mut foreign_path,
            },
            &destination,
        );
        assert!(result.is_err());
        assert!(
            !destination.exists(),
            "foreign bytes must never become a completed download"
        );
        let foreign_path = foreign_path.expect("reader replaced the stage path");
        assert_eq!(fs::read(&foreign_path).unwrap(), b"foreign replacement");
        fs::remove_file(&foreign_path).unwrap();
        fs::remove_dir(foreign_path.parent().unwrap()).unwrap();
        fs::remove_dir(&scratch).unwrap();
    }

    #[test]
    fn a_published_download_stays_successful_when_stage_cleanup_is_blocked() {
        use std::io::Cursor;

        let scratch = scratch_directory();
        let destination = scratch.join("received.bin");
        let data = b"complete received file";
        let mut foreign_marker = None;
        struct AddForeignEntry<'a> {
            parent: &'a Path,
            marker: &'a mut Option<PathBuf>,
            source: Cursor<&'a [u8]>,
        }
        impl Read for AddForeignEntry<'_> {
            fn read(&mut self, bytes: &mut [u8]) -> io::Result<usize> {
                if self.marker.is_none() {
                    let directory = fs::read_dir(self.parent)?.next().unwrap()?.path();
                    let marker = directory.join("foreign-marker.bin");
                    fs::write(&marker, b"other owner")?;
                    *self.marker = Some(marker);
                }
                self.source.read(bytes)
            }
        }
        let result = save_received_file(
            &mut AddForeignEntry {
                parent: &scratch,
                marker: &mut foreign_marker,
                source: Cursor::new(data.as_slice()),
            },
            &destination,
        );
        assert_eq!(
            result.unwrap(),
            data.len() as u64,
            "successful publication is the terminal outcome"
        );
        assert_eq!(fs::read(&destination).unwrap(), data);
        let marker = foreign_marker.expect("reader introduced a foreign staging entry");
        assert_eq!(fs::read(&marker).unwrap(), b"other owner");
        assert!(
            !marker.parent().unwrap().join("download.part").exists(),
            "the owned stage file is retired"
        );
        assert_eq!(fs::read_dir(marker.parent().unwrap()).unwrap().count(), 1);
        // Non-empty directory failure must preserve the unrelated entry. The
        // test explicitly retires its own injected fixture after assertions.
        fs::remove_file(&marker).unwrap();
        fs::remove_dir(marker.parent().unwrap()).unwrap();
        fs::remove_file(&destination).unwrap();
        fs::remove_dir(&scratch).unwrap();
    }

    fn scratch_directory() -> PathBuf {
        // Share the same unique admission mechanism as the production writer,
        // but create an owned directory in the OS temporary folder for this test.
        create_private_directory(&std::env::temp_dir()).unwrap()
    }
}
