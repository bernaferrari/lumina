//! A trusted app-private receive namespace, never selected by a peer path.
use parking_lot::Mutex;
use rustix::fs::{self, AtFlags, FileType, Mode, OFlags};
use std::fs::{File, Metadata};
use std::io;
use std::os::unix::fs::MetadataExt;
use std::path::{Path, PathBuf};
use std::sync::Arc;

#[derive(Debug)]
pub struct PrivateReceiveDirectory {
    pub(super) file: File,
    pub(super) path: PathBuf,
    original: Metadata,
    owned_parent: Option<(File, String)>,
    failed_children: Mutex<Vec<(Arc<File>, String)>>,
}
impl PrivateReceiveDirectory {
    /// Caller supplies its pre-existing private cache, not a remote/user folder.
    /// Same-UID malicious processes are outside this private-vault boundary.
    pub fn open(path: &Path) -> io::Result<Self> {
        let file = crate::folder_transfer::open_anchor(path)?;
        let original = file.metadata()?;
        crate::folder_transfer::reject_private_directory_acl(&file)?;
        if !original.is_dir() || original.mode() & 0o077 != 0 {
            return Err(io::Error::new(
                io::ErrorKind::PermissionDenied,
                "Receive cache must be private",
            ));
        }
        Ok(Self {
            file,
            path: path.to_owned(),
            original,
            owned_parent: None,
            failed_children: Mutex::new(Vec::new()),
        })
    }
    /// App-owned private cache base. A missing/symlink/non-private existing leaf
    /// fails closed; a peer cannot choose this storage location.
    pub fn app_cache() -> io::Result<Self> {
        let anchor_path = dirs::cache_dir()
            .ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "App cache unavailable"))?;
        let anchor = crate::folder_transfer::open_anchor(&anchor_path)?;
        let name = "lumina-folder-receipts";
        let mut creation =
            match crate::folder_transfer::CreatedEmptyDirectory::create(&anchor, name) {
                Ok(guard) => Some(guard),
                Err(error) if error.kind() == io::ErrorKind::AlreadyExists => None,
                Err(error) => return Err(error),
            };
        if creation.is_some() {
            let fd = fs::openat(
                &anchor,
                name,
                OFlags::RDONLY | OFlags::DIRECTORY | OFlags::NOFOLLOW | OFlags::CLOEXEC,
                Mode::empty(),
            )?;
            crate::folder_transfer::clear_created_directory_acl(&File::from(fd))?;
        }
        let result = Self::open(&anchor_path.join(name))?;
        if let Some(guard) = &mut creation {
            guard.disarm();
        }
        Ok(result)
    }
    /// Creates one exclusive 0700 namespace beneath an already private app cache.
    /// It is never a peer-supplied path. Its Drop removes only this exact empty root.
    pub fn create_in(parent_path: &Path) -> io::Result<Self> {
        let parent = Self::open(parent_path)?;
        Self::create_under(&parent)
    }
    /// Creates a private child under this authentic held cache descriptor.
    /// No peer path or replacement pathname is used as creation authority.
    pub fn create_under(parent: &Self) -> io::Result<Self> {
        parent.validate()?;
        let mut random = [0u8; 32];
        getrandom::fill(&mut random).map_err(io::Error::other)?;
        let name = format!(
            "folder-{}",
            random
                .iter()
                .map(|byte| format!("{byte:02x}"))
                .collect::<String>()
        );
        let mut creation =
            crate::folder_transfer::CreatedEmptyDirectory::create(&parent.file, &name)?;
        let fd = fs::openat(
            &parent.file,
            name.as_str(),
            OFlags::RDONLY | OFlags::DIRECTORY | OFlags::NOFOLLOW | OFlags::CLOEXEC,
            Mode::empty(),
        )?;
        let file = File::from(fd);
        crate::folder_transfer::clear_created_directory_acl(&file)?;
        let original = file.metadata()?;
        let result = Self {
            file,
            path: parent.path.join(&name),
            original,
            owned_parent: Some((parent.file.try_clone()?, name)),
            failed_children: Mutex::new(Vec::new()),
        };
        result.validate()?;
        creation.disarm();
        Ok(result)
    }
    /// Internal receiver/builder location only; never a remote destination capability.
    pub fn path(&self) -> &Path {
        &self.path
    }
    pub(crate) fn retain_failed_child(&self, file: Arc<File>, name: String) {
        self.failed_children.lock().push((file, name));
    }
    fn retry_known_children(&self) -> io::Result<()> {
        let children = std::mem::take(&mut *self.failed_children.lock());
        let mut failed = Vec::new();
        let mut first = None;
        for (file, name) in children {
            if let Err(error) = file
                .metadata()
                .and_then(|metadata| self.remove(&name, &metadata))
            {
                if first.is_none() {
                    first = Some(error);
                }
                failed.push((file, name));
            }
        }
        self.failed_children.lock().extend(failed);
        first.map_or(Ok(()), Err)
    }
    /// Caller has joined all group workers and retired its spool. Removes only
    /// known children + the exact empty owned root; unknown objects fail closed.
    pub fn retire(&self) -> io::Result<()> {
        self.retry_known_children()?;
        let Some((parent, name)) = &self.owned_parent else {
            return Ok(());
        };
        self.validate()?;
        let stat = match fs::statat(parent, name.as_str(), AtFlags::SYMLINK_NOFOLLOW) {
            Err(error) if error == rustix::io::Errno::NOENT => return Ok(()),
            result => result?,
        };
        #[cfg(target_vendor = "apple")]
        let device = stat.st_dev as u64;
        #[cfg(not(target_vendor = "apple"))]
        let device = stat.st_dev;
        if FileType::from_raw_mode(stat.st_mode) != FileType::Directory
            || device != self.original.dev()
            || stat.st_ino != self.original.ino()
        {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "Foreign receive namespace preserved",
            ));
        }
        fs::unlinkat(parent, name.as_str(), AtFlags::REMOVEDIR).map_err(io::Error::from)
    }
    pub(crate) fn clone_directory(&self) -> io::Result<File> {
        self.validate()?;
        self.file.try_clone()
    }
    pub(super) fn validate(&self) -> io::Result<()> {
        let current = self.file.metadata()?;
        crate::folder_transfer::reject_private_directory_acl(&self.file)?;
        if current.dev() != self.original.dev()
            || current.ino() != self.original.ino()
            || !current.is_dir()
            || current.mode() & 0o077 != 0
        {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "Private receive namespace changed",
            ));
        }
        Ok(())
    }
    pub(super) fn create(self: &Arc<Self>) -> io::Result<PrivateChild> {
        self.validate()?;
        let mut random = [0u8; 32];
        getrandom::fill(&mut random).map_err(io::Error::other)?;
        let name = format!(
            "child-{}",
            random
                .iter()
                .map(|byte| format!("{byte:02x}"))
                .collect::<String>()
        );
        let fd = fs::openat(
            &self.file,
            name.as_str(),
            OFlags::RDWR | OFlags::CREATE | OFlags::EXCL | OFlags::NOFOLLOW | OFlags::CLOEXEC,
            Mode::from_bits_truncate(0o600),
        )?;
        // Establish ownership immediately after exclusive creation. Every later
        // validation failure has a live FD + leaf cleanup guard.
        let child = PrivateChild {
            file: Some(File::from(fd)),
            name,
            directory: self.clone(),
        };
        self.validate()?;
        Ok(child)
    }
    pub(super) fn metadata(&self, name: &str) -> io::Result<Metadata> {
        self.validate()?;
        let stat = fs::statat(&self.file, name, AtFlags::SYMLINK_NOFOLLOW)?;
        if FileType::from_raw_mode(stat.st_mode) != FileType::RegularFile {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "Private child is no longer a regular file",
            ));
        }
        let fd = fs::openat(
            &self.file,
            name,
            OFlags::RDONLY | OFlags::NOFOLLOW | OFlags::CLOEXEC | OFlags::NONBLOCK,
            Mode::empty(),
        )?;
        File::from(fd).metadata()
    }
    pub(super) fn remove(&self, name: &str, original: &Metadata) -> io::Result<()> {
        self.validate()?;
        let current = self.metadata(name)?;
        if current.dev() != original.dev() || current.ino() != original.ino() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "Foreign private child preserved",
            ));
        }
        fs::unlinkat(&self.file, name, AtFlags::empty()).map_err(io::Error::from)
    }
}

impl Drop for PrivateReceiveDirectory {
    fn drop(&mut self) {
        let result = self.retire();
        if let Err(error) = result {
            tracing::warn!(kind = ?error.kind(), "Private folder receive namespace cleanup could not be confirmed");
        }
    }
}

pub(super) struct PrivateChild {
    file: Option<File>,
    name: String,
    directory: Arc<PrivateReceiveDirectory>,
}
impl PrivateChild {
    pub(super) fn file(&self) -> &File {
        self.file.as_ref().expect("owned private child")
    }
    pub(super) fn name(&self) -> &str {
        &self.name
    }
    pub(super) fn into_parts(mut self) -> (File, String) {
        (
            self.file.take().expect("owned private child"),
            self.name.clone(),
        )
    }
}
impl Drop for PrivateChild {
    fn drop(&mut self) {
        let Some(file) = self.file.take() else {
            return;
        };
        let result = file
            .metadata()
            .and_then(|metadata| self.directory.remove(&self.name, &metadata));
        if let Err(error) = result {
            // Keep the genuine descriptor owned by this bounded serial namespace
            // until its final cleanup attempt. Never delete a foreign replacement.
            self.directory
                .retain_failed_child(Arc::new(file), self.name.clone());
            tracing::warn!(kind = ?error.kind(), "Private child creation cleanup could not be confirmed");
        }
    }
}
