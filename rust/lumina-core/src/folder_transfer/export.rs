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
impl FolderExportPublication { pub fn was_published(&self) -> bool { self.0.load(Ordering::Acquire) } }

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
    #[cfg(test)]
    directory_sync_observer: Option<Arc<DirectorySyncObserver>>,
}
#[cfg(test)]
type DirectorySyncObserver = dyn Fn(&File, &[String]) -> io::Result<()> + Send + Sync;

impl FolderExport {
    pub fn create(parent_path: &Path, final_name: &str) -> io::Result<Self> {
        valid_component(final_name)?;
        let parent = open_anchor(parent_path)?;
        validate_private_parent(&parent)?;
        let parent_identity = Fingerprint::of(&parent.metadata()?);
        let mut random = [0u8; 32];
        getrandom::fill(&mut random).map_err(io::Error::other)?;
        let staging_name = format!(".lumina-folder-{}", random.iter().map(|byte| format!("{byte:02x}")).collect::<String>());
        fs::mkdirat(&parent, staging_name.as_str(), Mode::from_bits_truncate(0o700))?;
        // If opening fails, no descriptor authorizes cleanup. Fail truthfully
        // and preserve the private empty directory instead of unlinking a name.
        let root = open_directory(&parent, &staging_name)?;
        clear_created_directory_acl(&root)?;
        let root_identity = Fingerprint::of(&root.metadata()?);
        let result = Self { parent, parent_path: parent_path.to_owned(), parent_identity,
            root, staging_name, final_name: final_name.to_owned(), root_identity,
            entries: HashMap::new(), published: false, publication: FolderExportPublication(Arc::new(AtomicBool::new(false))), cleaned: false, source: None,
            #[cfg(test)] directory_sync_observer: None };
        result.validate_root()?;
        Ok(result)
    }
    fn sync_directory(&self, directory: &File, components: &[String]) -> io::Result<()> {
        #[cfg(test)]
        if let Some(observer) = &self.directory_sync_observer { observer(directory, components)?; }
        #[cfg(not(test))]
        let _ = components;
        directory.sync_all()
    }
    pub fn publication(&self) -> FolderExportPublication { self.publication.clone() }
    fn validate_parent(&self) -> io::Result<()> {
        self.parent_identity.validate_identity(&self.parent.metadata()?)?;
        validate_private_parent(&self.parent)?;
        let current = open_anchor(&self.parent_path)?;
        self.parent_identity.validate_identity(&current.metadata()?)
    }
    fn validate_root(&self) -> io::Result<()> {
        self.root_identity.validate_identity(&self.root.metadata()?)?;
        reject_private_directory_acl(&self.root)?;
        if self.root.metadata()?.mode() & 0o077 != 0
            || !identity_at(&self.parent, &self.staging_name, &self.root_identity)? {
            return Err(invalid("Private folder staging root changed"));
        }
        Ok(())
    }
    fn parent_of(&self, components: &[String]) -> io::Result<File> {
        self.validate_root()?;
        let mut parent = self.root.try_clone()?;
        for depth in 1..components.len() {
            let key = &components[..depth];
            let expected = self.entries.get(key).ok_or_else(|| invalid("Folder parent is missing"))?;
            parent = open_directory(&parent, &components[depth - 1])?;
            expected.validate_unchanged(&parent.metadata()?)?;
        }
        Ok(parent)
    }
    fn refresh_parent(&mut self, components: &[String], parent: &File) -> io::Result<()> {
        if components.len() > 1 {
            self.entries.insert(components[..components.len() - 1].to_vec(), Fingerprint::of(&parent.metadata()?));
        }
        Ok(())
    }
    pub fn write_group(&mut self, receipt: Arc<CommittedReceivedFolder>, admission: &Admission) -> io::Result<()> {
        if self.source.is_some() || !self.entries.is_empty() {
            return Err(invalid("Folder export was already started"));
        }
        admitted(admission)?;
        receipt.validate()?;
        let manifest = receipt.manifest();
        manifest.validate()?;
        let mut directories: Vec<_> = manifest.entries.iter().filter(|entry| entry.kind == FolderEntryKind::Directory).collect();
        directories.sort_by_key(|entry| entry.components.len());
        for entry in directories {
            admitted(admission)?;
            let parent = self.parent_of(&entry.components)?;
            let name = entry.components.last().ok_or_else(|| invalid("Folder directory is unnamed"))?;
            fs::mkdirat(&parent, name.as_str(), Mode::from_bits_truncate(0o700))?;
            self.refresh_parent(&entry.components, &parent)?;
            let child = open_directory(&parent, name)?;
            self.entries.insert(entry.components.clone(), Fingerprint::of(&child.metadata()?));
        }
        for entry in manifest.entries.iter().filter(|entry| entry.kind == FolderEntryKind::File) {
            admitted(admission)?;
            let parent = self.parent_of(&entry.components)?;
            let name = entry.components.last().ok_or_else(|| invalid("Folder file is unnamed"))?;
            let fd = fs::openat(&parent, name.as_str(), OFlags::RDWR | OFlags::CREATE | OFlags::EXCL
                | OFlags::NOFOLLOW | OFlags::CLOEXEC, Mode::from_bits_truncate(0o600))?;
            let mut child = File::from(fd);
            self.refresh_parent(&entry.components, &parent)?;
            let copied = (|| {
                let mut offset = 0u64;
                while offset < entry.size {
                    admitted(admission)?;
                    let data = receipt.read_at(entry.id, offset, (entry.size - offset).min(u64::from(READ_BYTES)) as u32)?;
                    if data.is_empty() { return Err(invalid("Folder export source ended early")); }
                    child.write_all(&data)?;
                    offset = offset.checked_add(data.len() as u64).ok_or_else(|| invalid("Folder export size overflow"))?;
                }
                if !receipt.read_at(entry.id, entry.size, 1)?.is_empty() { return Err(invalid("Folder export exceeds source size")); }
                child.sync_all()?;
                Ok(())
            })();
            // The FD remains held when recording any actual partial write,
            // so ordinary cancellation/error cleanup refers to its live object.
            self.entries.insert(entry.components.clone(), Fingerprint::of(&child.metadata()?));
            copied?;
        }
        receipt.validate()?;
        admitted(admission)?;
        self.sync_directory(&self.root, &[])?;
        // Mint readiness only after every authentic child has been copied.
        // Retain the exact receipt, so commit cannot substitute another group.
        self.source = Some(receipt);
        Ok(())
    }
    pub fn commit(mut self, admission: &Admission) -> io::Result<PathBuf> {
        admitted(admission)?;
        let receipt = self.source.as_ref().ok_or_else(|| invalid("Folder export is incomplete"))?;
        receipt.validate()?;
        self.validate_tree()?;
        self.validate_root()?;
        self.validate_parent()?;
        // Final cancellation/receipt check adjacent to the atomic commit point.
        // After rename succeeds, subsequent cleanup never deletes the saved tree.
        admitted(admission)?;
        receipt.validate()?;
        #[cfg(any(target_os = "linux", target_os = "android", target_vendor = "apple"))]
        fs::renameat_with(&self.parent, self.staging_name.as_str(), &self.parent,
            self.final_name.as_str(), fs::RenameFlags::NOREPLACE)?;
        #[cfg(not(any(target_os = "linux", target_os = "android", target_vendor = "apple")))]
        return Err(io::Error::new(io::ErrorKind::Unsupported, "Atomic folder export is unavailable"));
        self.published = true;
        self.publication.0.store(true, Ordering::Release);
        self.parent.sync_all()?;
        Ok(self.parent_path.join(&self.final_name))
    }
    fn validate_tree(&self) -> io::Result<()> {
        self.validate_root()?;
        let mut visited = HashSet::new();
        self.inspect(&self.root, &[], &mut visited)?;
        if visited.len() != self.entries.len() { return Err(invalid("Private folder staging entries changed")); }
        Ok(())
    }
    fn inspect(&self, directory: &File, path: &[String], visited: &mut HashSet<Vec<String>>) -> io::Result<()> {
        let mut reader = Dir::read_from(directory)?;
        while let Some(entry) = reader.read() {
            let entry = entry?;
            let name = entry.file_name().to_str().map_err(|_| invalid("Unknown private folder name"))?;
            if name == "." || name == ".." { continue; }
            valid_component(name)?;
            let mut key = path.to_vec(); key.push(name.to_owned());
            let expected = self.entries.get(&key).ok_or_else(|| invalid("Unknown private folder object preserved"))?;
            let kind = file_type_at(directory, name)?;
            let file = match kind {
                FileType::Directory => open_directory(directory, name)?,
                FileType::RegularFile => open_regular(directory, name)?,
                _ => return Err(invalid("Foreign private folder object preserved")),
            };
            expected.validate_unchanged(&file.metadata()?)?;
            if !visited.insert(key.clone()) { return Err(invalid("Repeated private folder object")); }
            if expected.directory { self.inspect(&file, &key, visited)?; }
        }
        Ok(())
    }
    fn cleanup(&self) -> io::Result<()> {
        if self.published || self.cleaned { return Ok(()); }
        self.validate_tree()?;
        let mut entries: Vec<_> = self.entries.iter().collect();
        entries.sort_by_key(|(path, _)| std::cmp::Reverse(path.len()));
        for (components, expected) in entries {
            // All descendants were validated inside this exact app-private
            // namespace. Never traverse/delete an arbitrary selected tree.
            let mut parent = self.root.try_clone()?;
            for component in &components[..components.len() - 1] { parent = open_directory(&parent, component)?; }
            let name = components.last().ok_or_else(|| invalid("Private folder object unnamed"))?;
            if !identity_at(&parent, name, expected)? { return Err(invalid("Foreign staging replacement preserved")); }
            fs::unlinkat(&parent, name.as_str(), if expected.directory { AtFlags::REMOVEDIR } else { AtFlags::empty() })?;
        }
        self.validate_root()?;
        fs::unlinkat(&self.parent, self.staging_name.as_str(), AtFlags::REMOVEDIR).map_err(io::Error::from)
    }
    /// Confirms owned cleanup or truthfully retains an ambiguous private tree.
    pub fn abort(mut self) -> io::Result<()> {
        let result = self.cleanup();
        if result.is_ok() { self.cleaned = true; }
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
        return Err(io::Error::new(io::ErrorKind::PermissionDenied, "Choose a folder not writable by other users"));
    }
    #[cfg(target_vendor = "apple")]
    apple_acl::reject_acl_grants(parent, (1 << 2) | (1 << 5) | (1 << 6) | (1 << 12) | (1 << 13))?;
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
    impl Drop for OwnedAcl { fn drop(&mut self) { unsafe { acl_free(self.0); } } }
    pub(super) fn clear_created_directory_acl(directory: &File) -> io::Result<()> {
        let raw = unsafe { acl_init(0) };
        if raw.is_null() { return Err(io::Error::last_os_error()); }
        let acl = OwnedAcl(raw);
        if unsafe { acl_set_fd_np(directory.as_raw_fd(), acl.0, 0x100) } != 0 { return Err(io::Error::last_os_error()); }
        Ok(())
    }
    pub(super) fn reject_acl_grants(parent: &File, forbidden: u64) -> io::Result<()> {
        // Fresh private ACL object; no pointer escapes or concurrent mutation.
        let raw = unsafe { acl_get_fd_np(parent.as_raw_fd(), 0x100) };
        if raw.is_null() { return Err(io::Error::last_os_error()); }
        let acl = OwnedAcl(raw);
        if unsafe { acl_valid(acl.0) } != 0 { return Err(io::Error::last_os_error()); }
        let mut index = 0;
        for _ in 0..=128 { // SDK ACL_MAX_ENTRIES; oversized/unknown ACL fails closed.
            let mut entry = std::ptr::null_mut();
            if unsafe { acl_get_entry(acl.0, index, &mut entry) } != 0 {
                let error = io::Error::last_os_error();
                return if error.raw_os_error() == Some(22) { Ok(()) } else { Err(error) };
            }
            if entry.is_null() { return Err(invalid("Directory ACL could not be validated")); }
            let mut tag = 0; let mut mask = 0;
            if unsafe { acl_get_tag_type(entry, &mut tag) } != 0
                || unsafe { acl_get_permset_mask_np(entry, &mut mask) } != 0 { return Err(io::Error::last_os_error()); }
            // Conservatively reject namespace/permission grants, even to the
            // caller's own UID; deny/read-only entries remain harmless.
            if tag == 1 && mask & forbidden != 0 {
                return Err(io::Error::new(io::ErrorKind::PermissionDenied, "Choose a folder without shared write permissions"));
            }
            if tag != 1 && tag != 2 { return Err(invalid("Unknown directory ACL entry")); }
            index = -1;
        }
        Err(invalid("Directory ACL exceeds supported limits"))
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


#[cfg(test)]
mod durability_tests {
    use super::*;
    use crate::control::{FileStartPayload, FileTransferState};
    use crate::file_transfer::FileTransferReceiver;
    use std::os::unix::fs::DirBuilderExt;

    struct Scratch(PathBuf);
    impl Scratch {
        fn new() -> Self {
            let mut random = [0u8; 16];
            getrandom::fill(&mut random).unwrap();
            let name = format!("lumina-folder-sync-{}-{}", std::process::id(),
                random.iter().map(|byte| format!("{byte:02x}")).collect::<String>());
            let path = std::env::temp_dir().join(name);
            std::fs::DirBuilder::new().mode(0o700).create(&path).unwrap();
            Self(path.canonicalize().unwrap())
        }
    }
    impl Drop for Scratch {
        fn drop(&mut self) { let _ = std::fs::remove_dir_all(&self.0); }
    }
    fn genuine_nested_group(scratch: &Scratch) -> Arc<CommittedReceivedFolder> {
        std::fs::create_dir_all(scratch.0.join("source/outer/inner")).unwrap();
        std::fs::write(scratch.0.join("source/outer/inner/payload.txt"), b"actual nested EOF bytes").unwrap();
        std::fs::create_dir(scratch.0.join("source/empty")).unwrap();
        std::fs::create_dir(scratch.0.join("incoming")).unwrap();
        let admission: Admission = Arc::new(|| true);
        let plan = FolderDownloadPlan::prepare(&scratch.0, Path::new("source"), admission.clone()).unwrap();
        let mut builder = ReceivedFolderBuilder::create(&scratch.0, "spool", plan.manifest().clone(), admission).unwrap();
        let mut receiver = FileTransferReceiver::default();
        for entry in plan.manifest().entries.iter().filter(|entry| entry.kind == FolderEntryKind::File) {
            let (mut file, _, _) = plan.open_file(entry.id).unwrap();
            let mut bytes = Vec::new(); file.read_to_end(&mut bytes).unwrap();
            let start = FileStartPayload { transfer_id: format!("sync-child-{}", entry.id), file_name: "wire.bin".into(),
                total_bytes: bytes.len() as u64, direction: "download".into(), remote_path: None };
            assert_eq!(receiver.start(&start, Some(&scratch.0.join("incoming"))).state, FileTransferState::Accepted);
            assert_eq!(receiver.chunk(&start.transfer_id, 0, true, &bytes).state, FileTransferState::Completed);
            let receipt = receiver.take_committed_file(&start.transfer_id).expect("Actual EOF must mint the child capability");
            builder.import(entry.id, receipt).unwrap();
        }
        builder.finish().unwrap()
    }

    #[test]
    fn nested_directory_sync_error_prevents_ready_and_atomic_publication() {
        let scratch = Scratch::new();
        let receipt = genuine_nested_group(&scratch);
        std::fs::create_dir(scratch.0.join("destination")).unwrap();
        let destination = scratch.0.join("destination");
        let admission: Admission = Arc::new(|| true);
        let mut export = FolderExport::create(&destination, "saved").unwrap();
        let publication = export.publication();
        let sync_seen = Arc::new(AtomicBool::new(false));
        let witness = sync_seen.clone();
        export.directory_sync_observer = Some(Arc::new(move |directory, components| {
            if components == ["outer".to_owned(), "inner".to_owned()] {
                assert!(directory.metadata()?.is_dir(), "The boundary must hold the actual nested directory");
                let child = open_regular(directory, "payload.txt")?;
                let mut bytes = Vec::new(); std::io::Read::read_to_end(&mut &child, &mut bytes)?;
                assert_eq!(bytes, b"actual nested EOF bytes");
                witness.store(true, Ordering::Release);
                // Inject a directory-fsync EIO at the actual held-directory boundary.
                // This does not claim a physical device failure or power-loss test.
                return Err(io::Error::from_raw_os_error(5));
            }
            Ok(())
        }));
        let written = export.write_group(receipt.clone(), &admission);
        let rejected = written.as_ref().err().is_some_and(|error| error.raw_os_error() == Some(5));
        let ready = export.source.is_some();
        let finished = if written.is_ok() { export.commit(&admission).map(|_| ()) } else { export.abort() };
        let observed = sync_seen.load(Ordering::Acquire);
        let published = publication.was_published();
        let final_exists = destination.join("saved").exists();
        let no_staging = std::fs::read_dir(&destination).unwrap().all(|entry|
            !entry.unwrap().file_name().to_string_lossy().starts_with(".lumina-folder-"));
        let revoked = receipt.revoke();
        // All acquired resources are retired before the causal assertions.
        assert!(finished.is_ok(), "Exact owned export cleanup or baseline commit must finish");
        assert!(revoked.is_ok());
        assert!(observed, "Every nested directory needs a sync boundary before export readiness");
        assert!(rejected, "An actual nested sync-boundary EIO must reject readiness");
        assert!(!ready && !published && !final_exists && no_staging,
            "A failed precommit directory sync must not publish a saved folder");
    }

    #[test]
    fn nested_directories_sync_bottom_up_before_root_and_real_saved_content() {
        let scratch = Scratch::new();
        let receipt = genuine_nested_group(&scratch);
        std::fs::create_dir(scratch.0.join("destination")).unwrap();
        let admission: Admission = Arc::new(|| true);
        let order = Arc::new(parking_lot::Mutex::new(Vec::<Vec<String>>::new()));
        let observed = order.clone();
        let mut export = FolderExport::create(&scratch.0.join("destination"), "saved").unwrap();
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
        let child = calls.iter().position(|path| path == &["outer".to_owned(), "inner".to_owned()]);
        let parent = calls.iter().position(|path| path == &["outer".to_owned()]);
        let empty = calls.iter().position(|path| path == &["empty".to_owned()]);
        let root = calls.iter().position(Vec::is_empty);
        assert!(matches!((child, parent, empty, root), (Some(child), Some(parent), Some(empty), Some(root))
            if child < parent && parent < root && empty < root),
            "Real known directory entries must sync bottom-up before the staging root");
    }
}
