use std::collections::HashMap;
use std::fs::{File, Metadata};
use std::io;
use std::os::unix::fs::MetadataExt;
use std::path::{Component, Path};

use rustix::fs::{self, AtFlags, FileType, Mode, OFlags};

use super::manifest::MAX_FOLDER_DEPTH;
use super::plan::Admission;

pub(super) const READ_BYTES: u32 = 64 * 1024;

#[derive(Clone)]
pub(super) struct Fingerprint {
    dev: u64,
    ino: u64,
    pub(super) directory: bool,
    pub(super) size: u64,
    modified: (i64, i64),
    changed: (i64, i64),
}

impl Fingerprint {
    pub(super) fn of(meta: &Metadata) -> Self {
        Self {
            dev: meta.dev(),
            ino: meta.ino(),
            directory: meta.is_dir(),
            size: meta.len(),
            modified: (meta.mtime(), meta.mtime_nsec()),
            changed: (meta.ctime(), meta.ctime_nsec()),
        }
    }

    pub(super) fn validate_identity(&self, meta: &Metadata) -> io::Result<()> {
        if self.dev != meta.dev()
            || self.ino != meta.ino()
            || self.directory != meta.is_dir()
            || (!meta.is_file() && !meta.is_dir())
        {
            return Err(invalid("Folder entry identity changed"));
        }
        Ok(())
    }

    pub(super) fn validate_unchanged(&self, meta: &Metadata) -> io::Result<()> {
        self.validate_identity(meta)?;
        if self.size != meta.len()
            || self.modified != (meta.mtime(), meta.mtime_nsec())
            || self.changed != (meta.ctime(), meta.ctime_nsec())
        {
            return Err(invalid("Folder file changed"));
        }
        Ok(())
    }
}

pub(super) fn identity_at(parent: &File, leaf: &str, expected: &Fingerprint) -> io::Result<bool> {
    match fs::statat(parent, leaf, AtFlags::SYMLINK_NOFOLLOW) {
        Ok(stat) => {
            let kind = FileType::from_raw_mode(stat.st_mode);
            #[cfg(target_vendor = "apple")]
            let device = stat.st_dev as u64;
            #[cfg(not(target_vendor = "apple"))]
            let device = stat.st_dev;
            Ok(device == expected.dev
                && stat.st_ino == expected.ino
                && kind
                    == if expected.directory {
                        FileType::Directory
                    } else {
                        FileType::RegularFile
                    })
        }
        Err(error) if error == rustix::io::Errno::NOENT => Ok(false),
        Err(error) => Err(error.into()),
    }
}

pub(super) fn file_type_at(parent: &File, name: &str) -> io::Result<FileType> {
    Ok(FileType::from_raw_mode(
        fs::statat(parent, name, AtFlags::SYMLINK_NOFOLLOW)?.st_mode,
    ))
}

/// Linux's O_PATH walks a directory without the read permission a full open needs.
fn traversal_flags() -> OFlags {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    return OFlags::PATH | OFlags::DIRECTORY | OFlags::NOFOLLOW | OFlags::CLOEXEC;
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    return OFlags::RDONLY | OFlags::DIRECTORY | OFlags::NOFOLLOW | OFlags::CLOEXEC;
}

fn open_traversal(parent: &File, name: &str) -> io::Result<File> {
    let file = File::from(fs::openat(parent, name, traversal_flags(), Mode::empty())?);
    if !file.metadata()?.is_dir() {
        return Err(invalid("Folder path is not a directory"));
    }
    Ok(file)
}

pub(super) fn open_directory(parent: &File, name: &str) -> io::Result<File> {
    let fd = fs::openat(
        parent,
        name,
        OFlags::RDONLY | OFlags::DIRECTORY | OFlags::NOFOLLOW | OFlags::CLOEXEC | OFlags::NONBLOCK,
        Mode::empty(),
    )?;
    let file = File::from(fd);
    if !file.metadata()?.is_dir() {
        return Err(invalid("Folder path is not a directory"));
    }
    Ok(file)
}

pub(super) fn open_regular(parent: &File, name: &str) -> io::Result<File> {
    if file_type_at(parent, name)? != FileType::RegularFile {
        return Err(invalid("Folder entry is not a regular file"));
    }
    let fd = fs::openat(
        parent,
        name,
        OFlags::RDONLY | OFlags::NOFOLLOW | OFlags::CLOEXEC | OFlags::NONBLOCK,
        Mode::empty(),
    )?;
    let file = File::from(fd);
    if !file.metadata()?.is_file() {
        return Err(invalid("Folder entry is not a regular file"));
    }
    Ok(file)
}

pub(crate) fn open_anchor(path: &Path) -> io::Result<File> {
    if !path.is_absolute() {
        return Err(invalid("Folder anchor must be absolute"));
    }
    let names = path
        .components()
        .filter_map(|component| match component {
            Component::RootDir => None,
            Component::Normal(name) => Some(
                name.to_str()
                    .ok_or_else(|| invalid("Folder anchor is not UTF8"))
                    .and_then(|name| valid_component(name).map(|()| name)),
            ),
            _ => Some(Err(invalid("Invalid folder anchor"))),
        })
        .collect::<io::Result<Vec<_>>>()?;
    let mut file = File::from(fs::open("/", traversal_flags(), Mode::empty())?);
    for (index, name) in names.iter().enumerate() {
        file = if index + 1 < names.len() {
            // Ancestors are only walked through, never read: Android apps may search
            // /data and /data/user but not list them.
            open_traversal(&file, name)?
        } else {
            open_directory(&file, name)?
        };
    }
    if names.is_empty() {
        return Ok(File::from(fs::open(
            "/",
            OFlags::RDONLY | OFlags::DIRECTORY | OFlags::CLOEXEC,
            Mode::empty(),
        )?));
    }
    Ok(file)
}

pub(super) fn relative_components(path: &Path) -> io::Result<Vec<String>> {
    let mut result = Vec::new();
    for component in path.components() {
        let Component::Normal(name) = component else {
            return Err(invalid("Folder selection must be relative"));
        };
        let name = name
            .to_str()
            .ok_or_else(|| invalid("Folder name is not UTF8"))?;
        valid_component(name)?;
        result.push(name.to_owned());
    }
    valid_components(&result)?;
    Ok(result)
}

pub(super) fn valid_component(name: &str) -> io::Result<()> {
    if name.is_empty()
        || name == "."
        || name == ".."
        || name.len() > 255
        || name.contains(['/', '\\'])
        || name.chars().any(char::is_control)
    {
        return Err(invalid("Invalid folder name"));
    }
    Ok(())
}

pub(super) fn valid_components(path: &[String]) -> io::Result<()> {
    if path.is_empty() || path.len() > MAX_FOLDER_DEPTH {
        return Err(invalid("Folder depth exceeds 64"));
    }
    for component in path {
        valid_component(component)?;
    }
    Ok(())
}

pub(super) fn walk_directories(
    root: &File,
    path: &[String],
    identities: &HashMap<Vec<String>, Fingerprint>,
) -> io::Result<File> {
    let mut file = root.try_clone()?;
    for depth in 1..=path.len() {
        file = open_directory(&file, &path[depth - 1])?;
        identities
            .get(&path[..depth])
            .ok_or_else(|| invalid("Missing folder parent identity"))?
            .validate_unchanged(&file.metadata()?)?;
    }
    Ok(file)
}

pub(super) fn admitted(admission: &Admission) -> io::Result<()> {
    if !admission() {
        return Err(io::Error::new(
            io::ErrorKind::PermissionDenied,
            "Folder session retired or permission denied",
        ));
    }
    Ok(())
}

pub(super) fn invalid(message: &'static str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message)
}

/// Owns only a newly exclusive empty directory until its full constructor succeeds.
/// Reserve the held parent FD before mkdir; later open/ACL/clone failures cannot
/// abandon an identified empty leaf. No recursive removal or user tree deletion.
pub(crate) struct CreatedEmptyDirectory {
    parent: File,
    name: String,
    identity: Option<(u64, u64)>,
    armed: bool,
}

impl CreatedEmptyDirectory {
    pub(crate) fn create(parent: &File, name: &str) -> io::Result<Self> {
        let parent = parent.try_clone()?;
        fs::mkdirat(&parent, name, Mode::from_bits_truncate(0o700))?;
        let mut guard = Self {
            parent,
            name: name.to_owned(),
            identity: None,
            armed: true,
        };
        // The rollback owner exists before this first fallible identity lookup.
        guard.identity = guard.current_identity()?;
        if guard.identity.is_none() {
            return Err(invalid("Created folder namespace disappeared"));
        }
        Ok(guard)
    }

    fn current_identity(&self) -> io::Result<Option<(u64, u64)>> {
        let metadata = match fs::statat(&self.parent, self.name.as_str(), AtFlags::SYMLINK_NOFOLLOW)
        {
            Err(error) if error == rustix::io::Errno::NOENT => return Ok(None),
            result => result?,
        };
        if FileType::from_raw_mode(metadata.st_mode) != FileType::Directory {
            return Err(invalid("Foreign created namespace preserved"));
        }
        #[cfg(target_vendor = "apple")]
        let device = metadata.st_dev as u64;
        #[cfg(not(target_vendor = "apple"))]
        let device = metadata.st_dev;
        Ok(Some((device, metadata.st_ino)))
    }

    pub(crate) fn disarm(&mut self) {
        self.armed = false;
    }

    pub(crate) fn cleanup_owned(&mut self) -> io::Result<()> {
        let result = self.cleanup();
        if result.is_ok() {
            self.armed = false;
        }
        result
    }

    fn cleanup(&self) -> io::Result<()> {
        let expected = self.identity.ok_or_else(|| {
            invalid("Created namespace identity unavailable; cleanup unconfirmed")
        })?;
        match self.current_identity()? {
            None => return Ok(()),
            Some(current) if current == expected => {}
            Some(_) => return Err(invalid("Foreign created namespace replacement preserved")),
        }
        // Nonempty roots (including unknown/foreign children) are retained.
        fs::unlinkat(&self.parent, self.name.as_str(), AtFlags::REMOVEDIR).map_err(io::Error::from)
    }
}

impl Drop for CreatedEmptyDirectory {
    fn drop(&mut self) {
        if self.armed
            && let Err(error) = self.cleanup()
        {
            tracing::warn!(kind = ?error.kind(), "New empty folder namespace cleanup could not be confirmed");
        }
    }
}

/// An opaque connection plan identity; never a filesystem path or permission.
pub fn new_folder_id() -> io::Result<String> {
    let mut random = [0u8; 32];
    getrandom::fill(&mut random).map_err(io::Error::other)?;
    Ok(format!(
        "folder-{}",
        random
            .iter()
            .map(|byte| format!("{byte:02x}"))
            .collect::<String>()
    ))
}
