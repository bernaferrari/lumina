//! Held directory/file identity helpers private to received-file ownership.
use rustix::fs::{self, AtFlags, FileType, Mode, OFlags};
use serde::{Deserialize, Serialize};
use std::fs::{File, Metadata};
use std::io;
use std::os::unix::fs::MetadataExt;
use std::path::{Path, PathBuf};

#[derive(Clone, Copy, Debug, Deserialize, Eq, PartialEq, Serialize)]
#[serde(deny_unknown_fields)]
pub(in crate::file_transfer) struct RootIdentity {
    pub dev: u64,
    pub ino: u64,
    pub uid: u32,
}
impl RootIdentity {
    pub fn of(metadata: &Metadata) -> io::Result<Self> {
        if !metadata.is_dir() {
            return Err(invalid("Received directory changed"));
        }
        Ok(Self {
            dev: metadata.dev(),
            ino: metadata.ino(),
            uid: metadata.uid(),
        })
    }
    pub fn matches(&self, metadata: &Metadata) -> bool {
        metadata.is_dir()
            && self.dev == metadata.dev()
            && self.ino == metadata.ino()
            && self.uid == metadata.uid()
    }
}
#[derive(Debug)]
pub(in crate::file_transfer) struct AnchoredDirectory {
    pub file: File,
    pub path: PathBuf,
    pub identity: RootIdentity,
    private: bool,
}
impl AnchoredDirectory {
    pub fn open(path: &Path, private: bool) -> io::Result<Self> {
        let file = crate::folder_transfer::open_anchor(path)?;
        let identity = RootIdentity::of(&file.metadata()?)?;
        let result = Self {
            file,
            path: path.to_owned(),
            identity,
            private,
        };
        result.validate()?;
        Ok(result)
    }
    pub fn validate(&self) -> io::Result<()> {
        let held = self.file.metadata()?;
        let named = crate::folder_transfer::open_anchor(&self.path)?.metadata()?;
        if !self.identity.matches(&held) || !self.identity.matches(&named) {
            return Err(invalid("Received directory changed"));
        }
        let mode = held.mode() & 0o777;
        // Android creates app data directories 0771 with the app's own per-app group,
        // so group write there grants nothing beyond this app. Anywhere else, and for
        // any other group, group write is still refused.
        let own_group_write = cfg!(target_os = "android")
            && !self.private
            && held.gid() == rustix::process::getegid().as_raw();
        let foreign_write = mode & 0o002 != 0 || (mode & 0o020 != 0 && !own_group_write);
        if held.uid() != rustix::process::geteuid().as_raw()
            || foreign_write
            || mode & 0o500 != 0o500
            || (self.private && mode != 0o700)
        {
            return Err(io::Error::new(
                io::ErrorKind::PermissionDenied,
                "Received directory is unavailable",
            ));
        }
        // Both app-data roots reject explicit ACL grants outside the private-vault premise.
        crate::folder_transfer::reject_private_directory_acl(&self.file)?;
        Ok(())
    }
    pub fn open_regular(&self, leaf: &str) -> io::Result<File> {
        safe_leaf(leaf)?;
        let stat = fs::statat(&self.file, leaf, AtFlags::SYMLINK_NOFOLLOW)?;
        if FileType::from_raw_mode(stat.st_mode) != FileType::RegularFile {
            return Err(invalid("Received file changed"));
        }
        let file = File::from(fs::openat(
            &self.file,
            leaf,
            OFlags::RDONLY | OFlags::NOFOLLOW | OFlags::CLOEXEC | OFlags::NONBLOCK,
            Mode::empty(),
        )?);
        if !file.metadata()?.is_file() {
            return Err(invalid("Received file changed"));
        }
        Ok(file)
    }
}
pub(in crate::file_transfer) fn safe_leaf(leaf: &str) -> io::Result<()> {
    if leaf.is_empty()
        || leaf == "."
        || leaf == ".."
        || leaf.len() > 255
        || leaf.contains(['/', '\\'])
        || leaf.chars().any(char::is_control)
    {
        return Err(invalid("Invalid received file record"));
    }
    Ok(())
}
pub(in crate::file_transfer) fn invalid(message: &'static str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message)
}
