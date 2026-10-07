//! Atomic no-overwrite tree export inside a private staging namespace.
//! Same-UID malicious actors are outside this private-vault threat model.
//! No API exposes child writes. Cleanup walks only this owned held0700 root;
//! unknown/replaced/symlink/special objects make it retain and report ambiguity.
use super::*;
use std::path::PathBuf;

/// Read-only proof of the actual atomic rename point, separate from durability
/// and delivery of a remote completion response. Callers cannot set this state.
#[derive(Clone)]
pub struct FolderExportPublication(Arc<AtomicBool>);
impl FolderExportPublication {
    pub fn was_published(&self) -> bool {
        self.0.load(Ordering::Acquire)
    }
}

pub struct FolderExport {
    parent: File,
    parent_path: PathBuf,
    parent_identity: Fingerprint,
    root: File,
    staging_name: String,
    final_name: String,
    root_identity: Fingerprint,
    entries: HashMap<Vec<String>, Fingerprint>,
    published: bool,
    publication: FolderExportPublication,
    cleaned: bool,
    source: Option<Arc<CommittedReceivedFolder>>,
    #[cfg(any(test, feature = "folder-test-hooks"))]
    parent_sync_observer: Option<Arc<ParentSyncObserver>>,
    #[cfg(test)]
    directory_sync_observer: Option<Arc<DirectorySyncObserver>>,
    #[cfg(test)]
    creation_boundary_observer: Option<Arc<CreationBoundaryObserver>>,
}
#[cfg(any(test, feature = "folder-test-hooks"))]
type ParentSyncObserver = dyn Fn(&File) -> io::Result<()> + Send + Sync;

#[cfg(test)]
type DirectorySyncObserver = dyn Fn(&File, &[String]) -> io::Result<()> + Send + Sync;

#[cfg(test)]
#[derive(Clone, Copy, PartialEq, Eq)]
enum CreationBoundary {
    DirectoryCreatedBeforeOpen,
    FileOpenedBeforeRefresh,
}
#[cfg(test)]
type CreationBoundaryObserver =
    dyn Fn(&File, &[String], CreationBoundary) -> io::Result<()> + Send + Sync;

impl FolderExport {
    pub fn create(parent_path: &Path, final_name: &str) -> io::Result<Self> {
        valid_component(final_name)?;
        let parent = open_anchor(parent_path)?;
        validate_private_parent(&parent)?;
        let parent_identity = Fingerprint::of(&parent.metadata()?);
        let mut random = [0u8; 32];
        getrandom::fill(&mut random).map_err(io::Error::other)?;
        let staging_name = format!(
            ".lumina-folder-{}",
            random
                .iter()
                .map(|byte| format!("{byte:02x}"))
                .collect::<String>()
        );
        let mut creation = CreatedEmptyDirectory::create(&parent, &staging_name)?;
        // The held-parent/leaf/identity guard owns rollback before root open,
        // ACL clearing or remaining constructor metadata can fail.
        let root = open_directory(&parent, &staging_name)?;
        clear_created_directory_acl(&root)?;
        let root_identity = Fingerprint::of(&root.metadata()?);
        let result = Self {
            parent,
            parent_path: parent_path.to_owned(),
            parent_identity,
            root,
            staging_name,
            final_name: final_name.to_owned(),
            root_identity,
            entries: HashMap::new(),
            published: false,
            publication: FolderExportPublication(Arc::new(AtomicBool::new(false))),
            cleaned: false,
            source: None,
            #[cfg(any(test, feature = "folder-test-hooks"))]
            parent_sync_observer: None,
            #[cfg(test)]
            directory_sync_observer: None,
            #[cfg(test)]
            creation_boundary_observer: None,
        };
        result.validate_root()?;
        creation.disarm();
        Ok(result)
    }
    #[cfg(test)]
    fn observe_creation(
        &self,
        actual: &File,
        components: &[String],
        boundary: CreationBoundary,
    ) -> io::Result<()> {
        if let Some(observer) = &self.creation_boundary_observer {
            observer(actual, components, boundary)?;
        }
        Ok(())
    }
    fn sync_directory(&self, directory: &File, components: &[String]) -> io::Result<()> {
        #[cfg(test)]
        if let Some(observer) = &self.directory_sync_observer {
            observer(directory, components)?;
        }
        #[cfg(not(test))]
        let _ = components;
        directory.sync_all()
    }
    /// Test-only observation/fault boundary on this export's authentic held parent.
    #[cfg(any(test, feature = "folder-test-hooks"))]
    #[doc(hidden)]
    pub fn with_parent_sync_observer(mut self, observer: Arc<ParentSyncObserver>) -> Self {
        self.parent_sync_observer = Some(observer);
        self
    }
    fn sync_parent(&self) -> io::Result<()> {
        #[cfg(any(test, feature = "folder-test-hooks"))]
        if let Some(observer) = &self.parent_sync_observer {
            observer(&self.parent)?;
        }
        self.parent.sync_all()
    }
    pub fn publication(&self) -> FolderExportPublication {
        self.publication.clone()
    }
    fn validate_parent(&self) -> io::Result<()> {
        self.parent_identity
            .validate_identity(&self.parent.metadata()?)?;
        validate_private_parent(&self.parent)?;
        let current = open_anchor(&self.parent_path)?;
        self.parent_identity.validate_identity(&current.metadata()?)
    }
    fn validate_root(&self) -> io::Result<()> {
        self.root_identity
            .validate_identity(&self.root.metadata()?)?;
        reject_private_directory_acl(&self.root)?;
        if self.root.metadata()?.mode() & 0o077 != 0
            || !identity_at(&self.parent, &self.staging_name, &self.root_identity)?
        {
            return Err(invalid("Private folder staging root changed"));
        }
        Ok(())
    }
    fn parent_of(&self, components: &[String]) -> io::Result<File> {
        self.validate_root()?;
        let mut parent = self.root.try_clone()?;
        for depth in 1..components.len() {
            let key = &components[..depth];
            let expected = self
                .entries
                .get(key)
                .ok_or_else(|| invalid("Folder parent is missing"))?;
            parent = open_directory(&parent, &components[depth - 1])?;
            expected.validate_unchanged(&parent.metadata()?)?;
        }
        Ok(parent)
    }
    fn refresh_parent(&mut self, components: &[String], parent: &File) -> io::Result<()> {
        if components.len() > 1 {
            self.entries.insert(
                components[..components.len() - 1].to_vec(),
                Fingerprint::of(&parent.metadata()?),
            );
        }
        Ok(())
    }
    /// Reconcile only a successfully removed entry created by this operation.
    /// Failed/ambiguous identity or persistent parent metadata failure stays visible.
    fn rollback_created_entry(
        &mut self,
        components: &[String],
        parent: &File,
        removed: io::Result<()>,
    ) {
        match removed {
            Ok(()) => {
                self.entries.remove(components);
                if let Err(error) = self.refresh_parent(components, parent) {
                    tracing::warn!(kind = ?error.kind(), "Owned folder parent refresh after rollback could not be confirmed");
                }
            }
            Err(error) => {
                tracing::warn!(kind = ?error.kind(), "Owned folder entry rollback could not be confirmed")
            }
        }
    }
    pub fn write_group(
        &mut self,
        receipt: Arc<CommittedReceivedFolder>,
        admission: &Admission,
    ) -> io::Result<()> {
        if self.source.is_some() || !self.entries.is_empty() {
            return Err(invalid("Folder export was already started"));
        }
        admitted(admission)?;
        receipt.validate()?;
        let manifest = receipt.manifest();
        manifest.validate()?;
        let mut directories: Vec<_> = manifest
            .entries
            .iter()
            .filter(|entry| entry.kind == FolderEntryKind::Directory)
            .collect();
        directories.sort_by_key(|entry| entry.components.len());
        for entry in directories {
            admitted(admission)?;
            let parent = self.parent_of(&entry.components)?;
            let name = entry
                .components
                .last()
                .ok_or_else(|| invalid("Folder directory is unnamed"))?;
            let mut creation = CreatedEmptyDirectory::create(&parent, name)?;
            let registered = (|| {
                #[cfg(test)]
                self.observe_creation(
                    &parent,
                    &entry.components,
                    CreationBoundary::DirectoryCreatedBeforeOpen,
                )?;
                let child = open_directory(&parent, name)?;
                self.entries.insert(
                    entry.components.clone(),
                    Fingerprint::of(&child.metadata()?),
                );
                self.refresh_parent(&entry.components, &parent)
            })();
            if let Err(error) = registered {
                self.rollback_created_entry(&entry.components, &parent, creation.cleanup_owned());
                return Err(error);
            }
            creation.disarm();
        }
        for entry in manifest
            .entries
            .iter()
            .filter(|entry| entry.kind == FolderEntryKind::File)
        {
            admitted(admission)?;
            let parent = self.parent_of(&entry.components)?;
            let name = entry
                .components
                .last()
                .ok_or_else(|| invalid("Folder file is unnamed"))?;
            let (mut creation, mut child) = CreatedEmptyFile::create(&parent, name)?;
            let registered = (|| {
                self.entries.insert(
                    entry.components.clone(),
                    Fingerprint::of(&child.metadata()?),
                );
                #[cfg(test)]
                self.observe_creation(
                    &child,
                    &entry.components,
                    CreationBoundary::FileOpenedBeforeRefresh,
                )?;
                self.refresh_parent(&entry.components, &parent)
            })();
            if let Err(error) = registered {
                self.rollback_created_entry(&entry.components, &parent, creation.cleanup_owned());
                return Err(error);
            }
            creation.disarm();
            let copied = (|| {
                let mut offset = 0u64;
                while offset < entry.size {
                    admitted(admission)?;
                    let data = receipt.read_at(
                        entry.id,
                        offset,
                        (entry.size - offset).min(u64::from(READ_BYTES)) as u32,
                    )?;
                    if data.is_empty() {
                        return Err(invalid("Folder export source ended early"));
                    }
                    child.write_all(&data)?;
                    offset = offset
                        .checked_add(data.len() as u64)
                        .ok_or_else(|| invalid("Folder export size overflow"))?;
                }
                if !receipt.read_at(entry.id, entry.size, 1)?.is_empty() {
                    return Err(invalid("Folder export exceeds source size"));
                }
                child.sync_all()?;
                Ok(())
            })();
            // The FD remains held when recording any actual partial write,
            // so ordinary cancellation/error cleanup refers to its live object.
            self.entries.insert(
                entry.components.clone(),
                Fingerprint::of(&child.metadata()?),
            );
            copied?;
        }
        receipt.validate()?;
        admitted(admission)?;
        // Each child's directory entry becomes durable before publication. Walk
        // only known directories bottom-up, retaining one temporary FD at a time.
        let mut directories: Vec<_> = self
            .entries
            .iter()
            .filter(|(_, identity)| identity.directory)
            .collect();
        directories.sort_by_key(|(components, _)| std::cmp::Reverse(components.len()));
        for (components, expected) in directories {
            admitted(admission)?;
            let parent = self.parent_of(components)?;
            let name = components
                .last()
                .ok_or_else(|| invalid("Folder directory is unnamed"))?;
            let directory = open_directory(&parent, name)?;
            expected.validate_unchanged(&directory.metadata()?)?;
            self.sync_directory(&directory, components)?;
        }
        self.sync_directory(&self.root, &[])?;
        // Mint readiness only after every authentic child has been copied.
        // Retain the exact receipt, so commit cannot substitute another group.
        self.source = Some(receipt);
        Ok(())
    }
    pub fn commit(mut self, admission: &Admission) -> io::Result<PathBuf> {
        admitted(admission)?;
        let receipt = self
            .source
            .as_ref()
            .ok_or_else(|| invalid("Folder export is incomplete"))?;
        receipt.validate()?;
        self.validate_tree()?;
        self.validate_root()?;
        self.validate_parent()?;
        // Final cancellation/receipt check adjacent to the atomic commit point.
        // After rename succeeds, subsequent cleanup never deletes the saved tree.
        admitted(admission)?;
        receipt.validate()?;
        #[cfg(any(target_os = "linux", target_os = "android", target_vendor = "apple"))]
        fs::renameat_with(
            &self.parent,
            self.staging_name.as_str(),
            &self.parent,
            self.final_name.as_str(),
            fs::RenameFlags::NOREPLACE,
        )?;
        #[cfg(not(any(target_os = "linux", target_os = "android", target_vendor = "apple")))]
        return Err(io::Error::new(
            io::ErrorKind::Unsupported,
            "Atomic folder export is unavailable",
        ));
        self.published = true;
        self.publication.0.store(true, Ordering::Release);
        self.sync_parent()?;
        Ok(self.parent_path.join(&self.final_name))
    }
    fn validate_tree(&self) -> io::Result<()> {
        self.validate_root()?;
        let mut visited = HashSet::new();
        self.inspect(&self.root, &[], &mut visited)?;
        if visited.len() != self.entries.len() {
            return Err(invalid("Private folder staging entries changed"));
        }
        Ok(())
    }
    fn inspect(
        &self,
        directory: &File,
        path: &[String],
        visited: &mut HashSet<Vec<String>>,
    ) -> io::Result<()> {
        let mut reader = Dir::read_from(directory)?;
        while let Some(entry) = reader.read() {
            let entry = entry?;
            let name = entry
                .file_name()
                .to_str()
                .map_err(|_| invalid("Unknown private folder name"))?;
            if name == "." || name == ".." {
                continue;
            }
            valid_component(name)?;
            let mut key = path.to_vec();
            key.push(name.to_owned());
            let expected = self
                .entries
                .get(&key)
                .ok_or_else(|| invalid("Unknown private folder object preserved"))?;
            let kind = file_type_at(directory, name)?;
            let file = match kind {
                FileType::Directory => open_directory(directory, name)?,
                FileType::RegularFile => open_regular(directory, name)?,
                _ => return Err(invalid("Foreign private folder object preserved")),
            };
            expected.validate_unchanged(&file.metadata()?)?;
            if !visited.insert(key.clone()) {
                return Err(invalid("Repeated private folder object"));
            }
            if expected.directory {
                self.inspect(&file, &key, visited)?;
            }
        }
        Ok(())
    }
    fn cleanup(&self) -> io::Result<()> {
        if self.published || self.cleaned {
            return Ok(());
        }
        self.validate_tree()?;
        let mut entries: Vec<_> = self.entries.iter().collect();
        entries.sort_by_key(|(path, _)| std::cmp::Reverse(path.len()));
        for (components, expected) in entries {
            // All descendants were validated inside this exact app-private
            // namespace. Never traverse/delete an arbitrary selected tree.
            let mut parent = self.root.try_clone()?;
            for component in &components[..components.len() - 1] {
                parent = open_directory(&parent, component)?;
            }
            let name = components
                .last()
                .ok_or_else(|| invalid("Private folder object unnamed"))?;
            if !identity_at(&parent, name, expected)? {
                return Err(invalid("Foreign staging replacement preserved"));
            }
            fs::unlinkat(
                &parent,
                name.as_str(),
                if expected.directory {
                    AtFlags::REMOVEDIR
                } else {
                    AtFlags::empty()
                },
            )?;
        }
        self.validate_root()?;
        fs::unlinkat(&self.parent, self.staging_name.as_str(), AtFlags::REMOVEDIR)
            .map_err(io::Error::from)
    }
    /// Confirms owned cleanup or truthfully retains an ambiguous private tree.
    pub fn abort(mut self) -> io::Result<()> {
        let result = self.cleanup();
        if result.is_ok() {
            self.cleaned = true;
        }
        result
    }
}
impl Drop for FolderExport {
    fn drop(&mut self) {
        if let Err(error) = self.cleanup() {
            tracing::warn!(kind = ?error.kind(), "Private folder export cleanup could not be confirmed");
        }
    }
}

fn validate_private_parent(parent: &File) -> io::Result<()> {
    if parent.metadata()?.mode() & 0o022 != 0 {
        return Err(io::Error::new(
            io::ErrorKind::PermissionDenied,
            "Choose a folder not writable by other users",
        ));
    }
    #[cfg(target_vendor = "apple")]
    apple_acl::reject_acl_grants(
        parent,
        (1 << 2) | (1 << 5) | (1 << 6) | (1 << 12) | (1 << 13),
    )?;
    Ok(())
}

#[cfg(target_vendor = "apple")]
mod apple_acl {
    // Declarations/constants match the SDK sys/acl.h. Darwin acl_get_entry
    // returns 0 on an entry and -1/EINVAL at end, unlike the POSIX 1/0 convention.
    // Primary implementation: apple-oss-distributions/Libc/posix1e/acl_entry.c.
    use super::*;
    use std::ffi::{c_int, c_void};
    use std::os::fd::AsRawFd;
    type Acl = *mut c_void;
    unsafe extern "C" {
        fn acl_get_fd_np(fd: c_int, kind: c_int) -> Acl;
        fn acl_init(count: c_int) -> Acl;
        fn acl_set_fd_np(fd: c_int, acl: Acl, kind: c_int) -> c_int;
        fn acl_valid(acl: Acl) -> c_int;
        fn acl_get_entry(acl: Acl, entry_id: c_int, entry: *mut Acl) -> c_int;
        fn acl_get_tag_type(entry: Acl, tag: *mut c_int) -> c_int;
        fn acl_get_permset_mask_np(entry: Acl, mask: *mut u64) -> c_int;
        fn acl_free(acl: Acl) -> c_int;
    }
    struct OwnedAcl(Acl);
    impl Drop for OwnedAcl {
        fn drop(&mut self) {
            unsafe {
                acl_free(self.0);
            }
        }
    }
    pub(super) fn clear_created_directory_acl(directory: &File) -> io::Result<()> {
        let raw = unsafe { acl_init(0) };
        if raw.is_null() {
            return Err(io::Error::last_os_error());
        }
        let acl = OwnedAcl(raw);
        if unsafe { acl_set_fd_np(directory.as_raw_fd(), acl.0, 0x100) } != 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(())
    }
    pub(super) fn reject_acl_grants(parent: &File, forbidden: u64) -> io::Result<()> {
        // Fresh private ACL object; no pointer escapes or concurrent mutation.
        let raw = unsafe { acl_get_fd_np(parent.as_raw_fd(), 0x100) };
        if raw.is_null() {
            let error = io::Error::last_os_error();
            // Apple acl_get_fd_np uses fstatx_np on this held FD, then
            // filesec_get_property(FILESEC_ACL). Absent FILESEC_ACL is ENOENT.
            // Path-based ENOENT and all other failures are not ACL absence.
            if error.raw_os_error() == Some(2) {
                if !parent.metadata()?.is_dir() {
                    return Err(invalid("ACL absence requires a valid held directory"));
                }
                return Ok(());
            }
            return Err(error);
        }
        let acl = OwnedAcl(raw);
        if unsafe { acl_valid(acl.0) } != 0 {
            return Err(io::Error::last_os_error());
        }
        let mut index = 0;
        for _ in 0..=128 {
            // SDK ACL_MAX_ENTRIES; oversized/unknown ACL fails closed.
            let mut entry = std::ptr::null_mut();
            if unsafe { acl_get_entry(acl.0, index, &mut entry) } != 0 {
                let error = io::Error::last_os_error();
                return if error.raw_os_error() == Some(22) {
                    Ok(())
                } else {
                    Err(error)
                };
            }
            if entry.is_null() {
                return Err(invalid("Directory ACL could not be validated"));
            }
            let mut tag = 0;
            let mut mask = 0;
            if unsafe { acl_get_tag_type(entry, &mut tag) } != 0
                || unsafe { acl_get_permset_mask_np(entry, &mut mask) } != 0
            {
                return Err(io::Error::last_os_error());
            }
            // Conservatively reject namespace/permission grants, even to the
            // caller's own UID; deny/read-only entries remain harmless.
            if tag == 1 && mask & forbidden != 0 {
                return Err(io::Error::new(
                    io::ErrorKind::PermissionDenied,
                    "Choose a folder without shared write permissions",
                ));
            }
            if tag != 1 && tag != 2 {
                return Err(invalid("Unknown directory ACL entry"));
            }
            index = -1;
        }
        Err(invalid("Directory ACL exceeds supported limits"))
    }

    #[cfg(all(test, target_os = "macos"))]
    mod actual_acl_tests {
        use super::*;
        use std::os::unix::fs::DirBuilderExt;
        const EXTENDED: c_int = 0x100;
        const ALLOW: c_int = 1;
        const DENY: c_int = 2;
        const READ: u64 = (1 << 1) | (1 << 7) | (1 << 11);
        const WRITE: u64 = (1 << 2) | (1 << 5);
        unsafe extern "C" {
            fn acl_create_entry(acl: *mut Acl, entry: *mut Acl) -> c_int;
            fn acl_set_tag_type(entry: Acl, tag: c_int) -> c_int;
            fn acl_set_qualifier(entry: Acl, qualifier: *const c_void) -> c_int;
            fn acl_set_permset_mask_np(entry: Acl, mask: u64) -> c_int;
            fn getuid() -> u32;
            fn mbr_uid_to_uuid(uid: u32, uuid: *mut u8) -> c_int;
        }
        struct Scratch(PathBuf);
        impl Scratch {
            fn new() -> Self {
                let mut random = [0u8; 16];
                getrandom::fill(&mut random).unwrap();
                let name = format!(
                    "lumina-folder-acl-{}-{}",
                    std::process::id(),
                    random
                        .iter()
                        .map(|byte| format!("{byte:02x}"))
                        .collect::<String>()
                );
                let path = std::env::temp_dir().join(name);
                std::fs::DirBuilder::new()
                    .mode(0o700)
                    .create(&path)
                    .unwrap();
                Self(path.canonicalize().unwrap())
            }
            fn held(&self) -> File {
                open_anchor(&self.0).unwrap()
            }
        }
        impl Drop for Scratch {
            fn drop(&mut self) {
                let _ = std::fs::remove_dir_all(&self.0);
            }
        }
        fn install_actual_entry(directory: &File, tag: c_int, permissions: u64) {
            let raw = unsafe { acl_init(1) };
            assert!(
                !raw.is_null(),
                "Actual temporary ACL allocation must succeed"
            );
            let mut acl = OwnedAcl(raw);
            let mut entry = std::ptr::null_mut();
            assert_eq!(unsafe { acl_create_entry(&mut acl.0, &mut entry) }, 0);
            assert!(!entry.is_null());
            let mut uuid = [0u8; 16];
            assert_eq!(
                unsafe { mbr_uid_to_uuid(getuid(), uuid.as_mut_ptr()) },
                0,
                "Own temporary fixture UID must map through the actual macOS API"
            );
            assert_eq!(unsafe { acl_set_tag_type(entry, tag) }, 0);
            assert_eq!(unsafe { acl_set_qualifier(entry, uuid.as_ptr().cast()) }, 0);
            assert_eq!(unsafe { acl_set_permset_mask_np(entry, permissions) }, 0);
            assert_eq!(unsafe { acl_valid(acl.0) }, 0);
            assert_eq!(
                unsafe { acl_set_fd_np(directory.as_raw_fd(), acl.0, EXTENDED) },
                0
            );
            let installed = unsafe { acl_get_fd_np(directory.as_raw_fd(), EXTENDED) };
            assert!(
                !installed.is_null(),
                "A real installed ACL must be readable from the same held FD"
            );
            let installed = OwnedAcl(installed);
            assert_eq!(unsafe { acl_valid(installed.0) }, 0);
            let mut actual = std::ptr::null_mut();
            assert_eq!(unsafe { acl_get_entry(installed.0, 0, &mut actual) }, 0);
            let mut actual_tag = 0;
            let mut actual_permissions = 0;
            assert_eq!(unsafe { acl_get_tag_type(actual, &mut actual_tag) }, 0);
            assert_eq!(
                unsafe { acl_get_permset_mask_np(actual, &mut actual_permissions) },
                0
            );
            assert_eq!(actual_tag, tag);
            assert_eq!(actual_permissions, permissions);
        }
        #[test]
        fn absent_extended_acl_on_actual_held_700_directory_is_not_an_access_error() {
            let scratch = Scratch::new();
            let directory = scratch.held();
            assert!(directory.metadata().unwrap().is_dir());
            assert_eq!(directory.metadata().unwrap().mode() & 0o777, 0o700);
            let raw = unsafe { acl_get_fd_np(directory.as_raw_fd(), EXTENDED) };
            let error = io::Error::last_os_error();
            if !raw.is_null() {
                drop(OwnedAcl(raw));
            }
            assert!(
                raw.is_null() && error.raw_os_error() == Some(2),
                "This fixture must demonstrate actual held-FD absence of ACL, not synthesize it"
            );
            let destination = validate_private_parent(&directory);
            let private = reject_private_directory_acl(&directory);
            assert!(
                destination.is_ok() && private.is_ok(),
                "A real valid private directory without an extended ACL must be accepted"
            );
            FolderExport::create(&scratch.0, "unused-export")
                .unwrap()
                .abort()
                .unwrap();
            assert_eq!(std::fs::read_dir(&scratch.0).unwrap().count(), 0);
        }
        #[test]
        fn actual_read_allow_is_export_safe_but_not_a_private_receive_namespace() {
            let scratch = Scratch::new();
            let directory = scratch.held();
            install_actual_entry(&directory, ALLOW, READ);
            assert!(
                validate_private_parent(&directory).is_ok(),
                "A read grant is not a destination write grant"
            );
            assert_eq!(
                reject_private_directory_acl(&directory).unwrap_err().kind(),
                io::ErrorKind::PermissionDenied
            );
            assert!(crate::file_transfer::PrivateReceiveDirectory::open(&scratch.0).is_err());
            assert_eq!(std::fs::read_dir(&scratch.0).unwrap().count(), 0);
        }
        #[test]
        fn actual_write_allow_fails_closed_for_destination_and_private_namespace() {
            let scratch = Scratch::new();
            let directory = scratch.held();
            install_actual_entry(&directory, ALLOW, WRITE);
            assert_eq!(
                validate_private_parent(&directory).unwrap_err().kind(),
                io::ErrorKind::PermissionDenied
            );
            assert_eq!(
                reject_private_directory_acl(&directory).unwrap_err().kind(),
                io::ErrorKind::PermissionDenied
            );
            assert!(FolderExport::create(&scratch.0, "denied").is_err());
            assert_eq!(std::fs::read_dir(&scratch.0).unwrap().count(), 0);
        }
        #[test]
        fn actual_write_deny_is_not_misclassified_as_a_permission_grant() {
            let scratch = Scratch::new();
            let directory = scratch.held();
            install_actual_entry(&directory, DENY, WRITE);
            assert!(validate_private_parent(&directory).is_ok());
            assert!(reject_private_directory_acl(&directory).is_ok());
            assert_eq!(std::fs::read_dir(&scratch.0).unwrap().count(), 0);
        }
    }
}

/// Only called for a newly exclusive app-owned staging directory; never changes
/// ACLs on a chosen/user-existing destination. Prevents inherited ACL exposure.
pub(super) fn clear_created_directory_acl(directory: &File) -> io::Result<()> {
    #[cfg(target_vendor = "apple")]
    apple_acl::clear_created_directory_acl(directory)?;
    #[cfg(not(target_vendor = "apple"))]
    let _ = directory;
    Ok(())
}
pub(super) fn reject_private_directory_acl(directory: &File) -> io::Result<()> {
    #[cfg(target_vendor = "apple")]
    apple_acl::reject_acl_grants(directory, u64::MAX)?;
    #[cfg(not(target_vendor = "apple"))]
    let _ = directory;
    Ok(())
}

/// One newly exclusive, still-unwritten file. Ownership is reserved before open;
/// unknown identity or any static replacement/modification retains the object.
struct CreatedEmptyFile {
    parent: File,
    name: String,
    identity: Option<Fingerprint>,
    armed: bool,
}
impl CreatedEmptyFile {
    fn create(parent: &File, name: &str) -> io::Result<(Self, File)> {
        let parent = parent.try_clone()?;
        let fd = fs::openat(
            &parent,
            name,
            OFlags::RDWR | OFlags::CREATE | OFlags::EXCL | OFlags::NOFOLLOW | OFlags::CLOEXEC,
            Mode::from_bits_truncate(0o600),
        )?;
        let file = File::from(fd);
        let mut guard = Self {
            parent,
            name: name.to_owned(),
            identity: None,
            armed: true,
        };
        guard.identity = Some(Fingerprint::of(&file.metadata()?));
        Ok((guard, file))
    }
    fn disarm(&mut self) {
        self.armed = false;
    }
    fn cleanup_owned(&mut self) -> io::Result<()> {
        let expected = self
            .identity
            .as_ref()
            .ok_or_else(|| invalid("Created file identity unavailable; cleanup unconfirmed"))?;
        match fs::statat(&self.parent, self.name.as_str(), AtFlags::SYMLINK_NOFOLLOW) {
            Err(error) if error == rustix::io::Errno::NOENT => {
                self.armed = false;
                return Ok(());
            }
            result => {
                result?;
            }
        }
        if !identity_at(&self.parent, &self.name, expected)? {
            return Err(invalid("Foreign created file replacement preserved"));
        }
        let current = open_regular(&self.parent, &self.name)?;
        expected.validate_unchanged(&current.metadata()?)?;
        if expected.directory || expected.size != 0 {
            return Err(invalid("Nonempty created file preserved"));
        }
        fs::unlinkat(&self.parent, self.name.as_str(), AtFlags::empty())?;
        self.armed = false;
        Ok(())
    }
}
impl Drop for CreatedEmptyFile {
    fn drop(&mut self) {
        if self.armed {
            if let Err(error) = self.cleanup_owned() {
                tracing::warn!(kind = ?error.kind(), "New empty folder file cleanup could not be confirmed");
            }
        }
    }
}

#[cfg(test)]
mod durability_tests {
    use super::*;
    use crate::control::{FileStartPayload, FileTransferState};
    use crate::file_transfer::FileTransferReceiver;
    use std::os::unix::fs::DirBuilderExt;

    // These IO-boundary fixtures share the production two-enumerator limit.
    // Serialize fixture setup so an unrelated test cannot consume its admission.
    static SERIAL: std::sync::Mutex<()> = std::sync::Mutex::new(());
    pub(super) struct Scratch {
        pub(super) path: PathBuf,
        _serial: std::sync::MutexGuard<'static, ()>,
    }
    impl Scratch {
        pub(super) fn new() -> Self {
            let serial = SERIAL.lock().unwrap_or_else(|poison| poison.into_inner());
            let mut random = [0u8; 16];
            getrandom::fill(&mut random).unwrap();
            let name = format!(
                "lumina-folder-sync-{}-{}",
                std::process::id(),
                random
                    .iter()
                    .map(|byte| format!("{byte:02x}"))
                    .collect::<String>()
            );
            let path = std::env::temp_dir().join(name);
            std::fs::DirBuilder::new()
                .mode(0o700)
                .create(&path)
                .unwrap();
            Self {
                path: path.canonicalize().unwrap(),
                _serial: serial,
            }
        }
    }
    impl Drop for Scratch {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.path);
        }
    }
    pub(super) fn genuine_nested_group(scratch: &Scratch) -> Arc<CommittedReceivedFolder> {
        std::fs::create_dir_all(scratch.path.join("source/outer/inner")).unwrap();
        std::fs::write(
            scratch.path.join("source/outer/inner/payload.txt"),
            b"actual nested EOF bytes",
        )
        .unwrap();
        std::fs::create_dir(scratch.path.join("source/empty")).unwrap();
        std::fs::create_dir(scratch.path.join("incoming")).unwrap();
        let admission: Admission = Arc::new(|| true);
        let plan =
            FolderDownloadPlan::prepare(&scratch.path, Path::new("source"), admission.clone())
                .unwrap();
        let mut builder = ReceivedFolderBuilder::create(
            &scratch.path,
            "spool",
            plan.manifest().clone(),
            admission,
        )
        .unwrap();
        let mut receiver = FileTransferReceiver::default();
        for entry in plan
            .manifest()
            .entries
            .iter()
            .filter(|entry| entry.kind == FolderEntryKind::File)
        {
            let (mut file, _, _) = plan.open_file(entry.id).unwrap();
            let mut bytes = Vec::new();
            file.read_to_end(&mut bytes).unwrap();
            let start = FileStartPayload {
                transfer_id: format!("sync-child-{}", entry.id),
                file_name: "wire.bin".into(),
                total_bytes: bytes.len() as u64,
                direction: "download".into(),
                remote_path: None,
            };
            assert_eq!(
                receiver
                    .start(&start, Some(&scratch.path.join("incoming")))
                    .state,
                FileTransferState::Accepted
            );
            assert_eq!(
                receiver.chunk(&start.transfer_id, 0, true, &bytes).state,
                FileTransferState::Completed
            );
            let receipt = receiver
                .take_committed_file(&start.transfer_id)
                .expect("Actual EOF must mint the child capability");
            builder.import(entry.id, receipt).unwrap();
        }
        builder.finish().unwrap()
    }

    #[test]
    fn nested_directory_sync_error_prevents_ready_and_atomic_publication() {
        let scratch = Scratch::new();
        let receipt = genuine_nested_group(&scratch);
        std::fs::create_dir(scratch.path.join("destination")).unwrap();
        let destination = scratch.path.join("destination");
        let admission: Admission = Arc::new(|| true);
        let mut export = FolderExport::create(&destination, "saved").unwrap();
        let publication = export.publication();
        let sync_seen = Arc::new(AtomicBool::new(false));
        let witness = sync_seen.clone();
        export.directory_sync_observer = Some(Arc::new(move |directory, components| {
            if components == ["outer".to_owned(), "inner".to_owned()] {
                assert!(
                    directory.metadata()?.is_dir(),
                    "The boundary must hold the actual nested directory"
                );
                let child = open_regular(directory, "payload.txt")?;
                let mut bytes = Vec::new();
                std::io::Read::read_to_end(&mut &child, &mut bytes)?;
                assert_eq!(bytes, b"actual nested EOF bytes");
                witness.store(true, Ordering::Release);
                // Inject a directory-fsync EIO at the actual held-directory boundary.
                // This does not claim a physical device failure or power-loss test.
                return Err(io::Error::from_raw_os_error(5));
            }
            Ok(())
        }));
        let written = export.write_group(receipt.clone(), &admission);
        let rejected = written
            .as_ref()
            .err()
            .is_some_and(|error| error.raw_os_error() == Some(5));
        let ready = export.source.is_some();
        let finished = if written.is_ok() {
            export.commit(&admission).map(|_| ())
        } else {
            export.abort()
        };
        let observed = sync_seen.load(Ordering::Acquire);
        let published = publication.was_published();
        let final_exists = destination.join("saved").exists();
        let no_staging = std::fs::read_dir(&destination).unwrap().all(|entry| {
            !entry
                .unwrap()
                .file_name()
                .to_string_lossy()
                .starts_with(".lumina-folder-")
        });
        let revoked = receipt.revoke();
        // All acquired resources are retired before the causal assertions.
        assert!(
            finished.is_ok(),
            "Exact owned export cleanup or baseline commit must finish"
        );
        assert!(revoked.is_ok());
        assert!(
            observed,
            "Every nested directory needs a sync boundary before export readiness"
        );
        assert!(
            rejected,
            "An actual nested sync-boundary EIO must reject readiness"
        );
        assert!(
            !ready && !published && !final_exists && no_staging,
            "A failed precommit directory sync must not publish a saved folder"
        );
    }

    #[test]
    fn nested_directories_sync_bottom_up_before_root_and_real_saved_content() {
        let scratch = Scratch::new();
        let receipt = genuine_nested_group(&scratch);
        std::fs::create_dir(scratch.path.join("destination")).unwrap();
        let admission: Admission = Arc::new(|| true);
        let order = Arc::new(parking_lot::Mutex::new(Vec::<Vec<String>>::new()));
        let observed = order.clone();
        let mut export = FolderExport::create(&scratch.path.join("destination"), "saved").unwrap();
        export.directory_sync_observer = Some(Arc::new(move |directory, components| {
            assert!(directory.metadata()?.is_dir());
            observed.lock().push(components.to_vec());
            Ok(()) // The shared helper then calls the actual directory File::sync_all.
        }));
        export.write_group(receipt.clone(), &admission).unwrap();
        let saved = export.commit(&admission).unwrap();
        let bytes = std::fs::read(saved.join("outer/inner/payload.txt")).unwrap();
        let empty = saved.join("empty").is_dir();
        let calls = order.lock().clone();
        receipt.revoke().unwrap();
        assert_eq!(bytes, b"actual nested EOF bytes");
        assert!(empty);
        let child = calls
            .iter()
            .position(|path| path == &["outer".to_owned(), "inner".to_owned()]);
        let parent = calls.iter().position(|path| path == &["outer".to_owned()]);
        let empty = calls.iter().position(|path| path == &["empty".to_owned()]);
        let root = calls.iter().position(Vec::is_empty);
        assert!(
            matches!((child, parent, empty, root), (Some(child), Some(parent), Some(empty), Some(root))
            if child < parent && parent < root && empty < root),
            "Real known directory entries must sync bottom-up before the staging root"
        );
    }
}

#[cfg(test)]
mod creation_boundary_tests {
    use super::durability_tests::{genuine_nested_group, Scratch};
    use super::*;

    fn fails_at_real_created_entry(boundary: CreationBoundary) {
        let scratch = Scratch::new();
        let receipt = genuine_nested_group(&scratch);
        std::fs::create_dir(scratch.path.join("destination")).unwrap();
        std::fs::write(
            scratch.path.join("destination/unrelated.txt"),
            b"keep unrelated original",
        )
        .unwrap();
        let destination = scratch.path.join("destination");
        let admission: Admission = Arc::new(|| true);
        let mut export = FolderExport::create(&destination, "saved").unwrap();
        let publication = export.publication();
        let entered = Arc::new(AtomicBool::new(false));
        let witness = entered.clone();
        export.creation_boundary_observer =
            Some(Arc::new(move |actual, components, point| {
                if point != boundary {
                    return Ok(());
                }
                let target = match point {
                    CreationBoundary::DirectoryCreatedBeforeOpen => {
                        vec!["outer".to_owned(), "inner".to_owned()]
                    }
                    CreationBoundary::FileOpenedBeforeRefresh => vec![
                        "outer".to_owned(),
                        "inner".to_owned(),
                        "payload.txt".to_owned(),
                    ],
                };
                if components != target {
                    return Ok(());
                }
                match point {
                    CreationBoundary::DirectoryCreatedBeforeOpen => {
                        let held = open_directory(actual, components.last().unwrap())?;
                        assert!(held.metadata()?.is_dir());
                        assert!(Dir::read_from(&held)?.all(|entry| {
                        let entry = entry.unwrap(); let name = entry.file_name().to_bytes();
                        name == b"." || name == b".."
                    }), "The actual exclusive nested directory is empty before open/refresh fails");
                    }
                    CreationBoundary::FileOpenedBeforeRefresh => {
                        assert!(actual.metadata()?.is_file());
                        assert_eq!(
                            actual.metadata()?.len(),
                            0,
                            "The real exclusive file exists before parent refresh"
                        );
                    }
                }
                witness.store(true, Ordering::Release);
                Err(io::Error::from_raw_os_error(5)) // Test-only IO boundary injection, not physical FS failure.
            }));
        let result = export.write_group(receipt.clone(), &admission);
        let rejected = result
            .as_ref()
            .err()
            .is_some_and(|error| error.raw_os_error() == Some(5));
        let ready = export.source.is_some();
        let cleanup = export.abort();
        let no_staging = std::fs::read_dir(&destination).unwrap().all(|entry| {
            !entry
                .unwrap()
                .file_name()
                .to_string_lossy()
                .starts_with(".lumina-folder-")
        });
        let final_absent = !destination.join("saved").exists();
        let unrelated = std::fs::read(destination.join("unrelated.txt")).unwrap();
        let retired = receipt.revoke();
        assert!(
            entered.load(Ordering::Acquire) && rejected,
            "Real held creation boundary must be reached"
        );
        assert!(retired.is_ok());
        assert_eq!(unrelated, b"keep unrelated original");
        assert!(cleanup.is_ok() && no_staging,
            "A real exclusive object must be owned before fallible open/refresh so safe staged cleanup succeeds");
        assert!(!ready && !publication.was_published() && final_absent);
    }

    #[test]
    fn real_nested_directory_open_boundary_failure_removes_only_owned_staging() {
        fails_at_real_created_entry(CreationBoundary::DirectoryCreatedBeforeOpen);
    }
    #[test]
    fn real_exclusive_file_refresh_boundary_failure_removes_only_owned_staging() {
        fails_at_real_created_entry(CreationBoundary::FileOpenedBeforeRefresh);
    }
    #[test]
    fn foreign_replacement_at_created_entry_boundary_is_retained_and_never_published() {
        for boundary in [
            CreationBoundary::DirectoryCreatedBeforeOpen,
            CreationBoundary::FileOpenedBeforeRefresh,
        ] {
            let scratch = Scratch::new();
            let receipt = genuine_nested_group(&scratch);
            std::fs::create_dir(scratch.path.join("destination")).unwrap();
            let destination = scratch.path.join("destination");
            let admission: Admission = Arc::new(|| true);
            let mut export = FolderExport::create(&destination, "saved").unwrap();
            let staging = destination.join(&export.staging_name);
            let publication = export.publication();
            let entered = Arc::new(AtomicBool::new(false));
            let witness = entered.clone();
            let target = match boundary {
                CreationBoundary::DirectoryCreatedBeforeOpen => {
                    vec!["outer".to_owned(), "inner".to_owned()]
                }
                CreationBoundary::FileOpenedBeforeRefresh => vec![
                    "outer".to_owned(),
                    "inner".to_owned(),
                    "payload.txt".to_owned(),
                ],
            };
            let foreign = target
                .iter()
                .fold(staging, |path, component| path.join(component));
            let replacement = foreign.clone();
            export.creation_boundary_observer = Some(Arc::new(move |_, components, point| {
                if point != boundary || components != target {
                    return Ok(());
                }
                // Keep the original inode alive under another fixture-owned name;
                // a newly exclusive replacement cannot accidentally reuse it.
                let held_original = replacement.with_file_name("retained-created-original");
                std::fs::rename(&replacement, &held_original)?;
                match boundary {
                    CreationBoundary::DirectoryCreatedBeforeOpen => {
                        std::fs::create_dir(&replacement)?;
                        std::fs::write(
                            replacement.join("foreign.txt"),
                            b"preserve foreign object",
                        )?;
                    }
                    CreationBoundary::FileOpenedBeforeRefresh => {
                        std::fs::write(&replacement, b"preserve foreign object")?;
                    }
                }
                witness.store(true, Ordering::Release);
                Err(io::Error::from_raw_os_error(5))
            }));
            let write = export.write_group(receipt.clone(), &admission);
            let cleanup = export.abort();
            let bytes = match boundary {
                CreationBoundary::DirectoryCreatedBeforeOpen => {
                    std::fs::read(foreign.join("foreign.txt")).unwrap()
                }
                CreationBoundary::FileOpenedBeforeRefresh => std::fs::read(&foreign).unwrap(),
            };
            let retired = receipt.revoke();
            assert!(write.is_err() && cleanup.is_err() && retired.is_ok());
            assert!(entered.load(Ordering::Acquire));
            assert_eq!(bytes, b"preserve foreign object");
            assert!(!publication.was_published() && !destination.join("saved").exists());
        }
    }
}
