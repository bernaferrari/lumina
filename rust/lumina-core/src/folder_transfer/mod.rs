//! Bounded folder download capabilities. No transport or display-name path authority.
//!
//! Callers must capture their immutable authenticated session/file permission in
//! `Admission`. The module neither grants permission nor reconnects a retired job.
//! This Unix backend retains directory descriptors and never follows symlinks.
//! Windows must not advertise this optional capability until it has an equivalent
//! held-directory implementation.

mod export;
mod fs_ops;
mod manifest;
mod plan;
mod receipt;

pub use export::{FolderExport, FolderExportPublication};
pub use fs_ops::new_folder_id;
pub use manifest::{
    FolderEntry, FolderEntryKind, FolderManifest, FolderManifestPage, MAX_FOLDER_DEPTH,
    MAX_FOLDER_ENTRIES, MAX_FOLDER_MANIFEST_BYTES, MAX_FOLDER_PAGE_BYTES,
};
pub use plan::{Admission, FolderDownloadPlan, FolderSourceFile};
pub use receipt::{CommittedReceivedFolder, ReceivedFolderBuilder};

pub(crate) use fs_ops::{CreatedEmptyDirectory, open_anchor};

// Re-imported for `folder_transfer/export.rs`, which pulls these via `use super::*`.
use std::collections::{HashMap, HashSet};
use std::fs::File;
#[cfg(test)]
use std::io::Read;
use std::io::{self, Write};
use std::os::unix::fs::MetadataExt;
use std::path::Path;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};

use rustix::fs::{self, AtFlags, Dir, FileType, Mode, OFlags};

use fs_ops::{
    Fingerprint, READ_BYTES, admitted, file_type_at, identity_at, invalid, open_directory,
    open_regular, valid_component,
};

pub(crate) fn clear_created_directory_acl(directory: &File) -> io::Result<()> {
    export::clear_created_directory_acl(directory)
}

pub(crate) fn reject_private_directory_acl(directory: &File) -> io::Result<()> {
    export::reject_private_directory_acl(directory)
}
