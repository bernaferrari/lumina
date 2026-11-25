use std::collections::HashMap;
use std::fs::File;
use std::io::{self, Read};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicUsize, Ordering};

use rustix::fs::{Dir, FileType};

use super::fs_ops::{
    Fingerprint, READ_BYTES, admitted, file_type_at, invalid, open_anchor, open_directory,
    open_regular, relative_components, valid_component, walk_directories,
};
use super::manifest::{
    FolderEntry, FolderEntryKind, FolderManifest, MAX_FOLDER_DEPTH, MAX_FOLDER_ENTRIES,
    MAX_FOLDER_MANIFEST_BYTES, encoded_size,
};

static ENUMERATORS: AtomicUsize = AtomicUsize::new(0);

/// Captured owner/transport-generation/file-permission predicate, not an active-session facade.
pub type Admission = Arc<dyn Fn() -> bool + Send + Sync>;

/// A selected source stays attached to its original held root if its pathname is renamed.
/// Descendant replacement/change is rejected. This is not an atomic content snapshot.
pub struct FolderDownloadPlan {
    root: File,
    manifest: FolderManifest,
    identities: HashMap<Vec<String>, Fingerprint>,
    admission: Admission,
    entry_metadata_bytes: usize,
    remote_policy: Option<(PathBuf, PathBuf)>,
}

impl FolderDownloadPlan {
    /// `anchor` is a trusted absolute home/app root. `selected` is relative to it.
    /// Every anchor/selection component is opened with NOFOLLOW, including the root.
    pub fn prepare(anchor: &Path, selected: &Path, admission: Admission) -> io::Result<Self> {
        Self::prepare_with_policy(anchor, selected, admission, false)
    }

    /// Remote plans reject protected descendants as well as protected selections.
    pub fn prepare_remote(
        anchor: &Path,
        selected: &Path,
        admission: Admission,
    ) -> io::Result<Self> {
        Self::prepare_with_policy(anchor, selected, admission, true)
    }

    fn prepare_with_policy(
        anchor: &Path,
        selected: &Path,
        admission: Admission,
        remote: bool,
    ) -> io::Result<Self> {
        admitted(&admission)?;
        if remote {
            crate::file_browser::validate_remote_file_path(&anchor.join(selected), anchor)
                .map_err(|error| {
                    io::Error::new(io::ErrorKind::PermissionDenied, error.to_string())
                })?;
        }
        let _slot = EnumerationSlot::take()?;
        let components = relative_components(selected)?;
        let root_name = components
            .last()
            .cloned()
            .ok_or_else(|| invalid("Select a folder"))?;
        let mut root = open_anchor(anchor)?;
        for component in &components {
            root = open_directory(&root, component)?;
        }
        let mut result = Self {
            root,
            manifest: FolderManifest {
                version: 1,
                root_name,
                entries: Vec::new(),
                total_bytes: 0,
            },
            identities: HashMap::new(),
            admission,
            entry_metadata_bytes: 0,
            remote_policy: remote.then(|| (anchor.to_owned(), anchor.join(selected))),
        };
        let root_clone = result.root.try_clone()?;
        result.enumerate(&root_clone, &[])?;
        result.manifest.validate()?;
        admitted(&result.admission)?;
        Ok(result)
    }

    pub fn manifest(&self) -> &FolderManifest {
        &self.manifest
    }

    /// The existing controlled file worker can accept this bounded Read source.
    /// Captured permission and original source metadata are checked on each read.
    pub fn open_file(&self, id: u32) -> io::Result<(FolderSourceFile, String, u64)> {
        admitted(&self.admission)?;
        let entry = self
            .manifest
            .entries
            .iter()
            .find(|entry| entry.id == id)
            .filter(|entry| entry.kind == FolderEntryKind::File)
            .ok_or_else(|| invalid("Unknown folder file"))?;
        let parent = walk_directories(
            &self.root,
            &entry.components[..entry.components.len() - 1],
            &self.identities,
        )?;
        let name = entry
            .components
            .last()
            .ok_or_else(|| invalid("Missing filename"))?;
        let file = open_regular(&parent, name)?;
        let expected = self
            .identities
            .get(&entry.components)
            .ok_or_else(|| invalid("Missing source identity"))?;
        expected.validate_unchanged(&file.metadata()?)?;
        admitted(&self.admission)?;
        Ok((
            FolderSourceFile {
                file,
                expected: expected.clone(),
                admission: self.admission.clone(),
            },
            name.clone(),
            entry.size,
        ))
    }

    fn enumerate(&mut self, directory: &File, path: &[String]) -> io::Result<()> {
        admitted(&self.admission)?;
        let mut names = Vec::new();
        for entry in Dir::read_from(directory)? {
            admitted(&self.admission)?;
            let entry = entry?;
            let name = entry
                .file_name()
                .to_str()
                .map_err(|_| invalid("Folder contains a non-UTF8 name"))?;
            if name == "." || name == ".." {
                continue;
            }
            valid_component(name)?;
            // Do not allocate an unbounded list for a large directory.
            if names.len() >= MAX_FOLDER_ENTRIES - self.manifest.entries.len() {
                return Err(invalid("Folder has more than 4096 entries"));
            }
            names.push(name.to_owned());
        }
        names.sort();
        for name in names {
            admitted(&self.admission)?;
            if self.manifest.entries.len() >= MAX_FOLDER_ENTRIES || path.len() >= MAX_FOLDER_DEPTH {
                return Err(invalid("Folder exceeds its entry or depth limit"));
            }
            let mut components = path.to_vec();
            components.push(name.clone());
            if let Some((anchor, root)) = &self.remote_policy {
                let target = components
                    .iter()
                    .fold(root.clone(), |path, component| path.join(component));
                crate::file_browser::validate_remote_file_path(&target, anchor).map_err(
                    |error| io::Error::new(io::ErrorKind::PermissionDenied, error.to_string()),
                )?;
            }
            let kind = file_type_at(directory, &name)?;
            let opened = match kind {
                FileType::Directory => open_directory(directory, &name)?,
                FileType::RegularFile => open_regular(directory, &name)?,
                _ => return Err(invalid("Folder contains a link or special file")),
            };
            let metadata = opened.metadata()?;
            let directory_entry = metadata.is_dir();
            let entry_kind = if directory_entry {
                FolderEntryKind::Directory
            } else {
                FolderEntryKind::File
            };
            let size = if directory_entry { 0 } else { metadata.len() };
            self.manifest.total_bytes = self
                .manifest
                .total_bytes
                .checked_add(size)
                .ok_or_else(|| invalid("Folder size overflow"))?;
            let id = u32::try_from(self.manifest.entries.len() + 1)
                .map_err(|_| invalid("Folder identity overflow"))?;
            self.identities
                .insert(components.clone(), Fingerprint::of(&metadata));
            let entry = FolderEntry {
                id,
                components: components.clone(),
                kind: entry_kind,
                size,
            };
            self.entry_metadata_bytes = self
                .entry_metadata_bytes
                .checked_add(encoded_size(&entry)? + 1)
                .ok_or_else(|| invalid("Manifest size overflow"))?;
            self.manifest.entries.push(entry);
            if self.entry_metadata_bytes > MAX_FOLDER_MANIFEST_BYTES {
                return Err(invalid("Folder manifest exceeds 2 MiB"));
            }
            if directory_entry {
                self.enumerate(&opened, &components)?;
            }
        }
        Ok(())
    }
}

/// A single immutable planned file capability. It cannot be reconstructed from a
/// display path and rechecks source identity/content metadata before and after IO.
pub struct FolderSourceFile {
    file: File,
    expected: Fingerprint,
    admission: Admission,
}

impl Read for FolderSourceFile {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        admitted(&self.admission)?;
        self.expected.validate_unchanged(&self.file.metadata()?)?;
        let limit = buffer.len().min(READ_BYTES as usize);
        let count = loop {
            admitted(&self.admission)?;
            match self.file.read(&mut buffer[..limit]) {
                Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
                result => break result?,
            }
        };
        self.expected.validate_unchanged(&self.file.metadata()?)?;
        admitted(&self.admission)?;
        Ok(count)
    }
}

struct EnumerationSlot;
impl EnumerationSlot {
    fn take() -> io::Result<Self> {
        ENUMERATORS
            .try_update(Ordering::AcqRel, Ordering::Acquire, |count| {
                (count < 2).then_some(count + 1)
            })
            .map_err(|_| {
                io::Error::new(
                    io::ErrorKind::WouldBlock,
                    "Two folder enumerations are already active",
                )
            })?;
        Ok(Self)
    }
}

impl Drop for EnumerationSlot {
    fn drop(&mut self) {
        ENUMERATORS.fetch_sub(1, Ordering::AcqRel);
    }
}
