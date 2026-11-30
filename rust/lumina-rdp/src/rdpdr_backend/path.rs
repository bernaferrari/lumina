//! RDPDR path confinement, symlink escape checks, and directory wildcard filtering.

use std::fs;
use std::path::{Path, PathBuf};

use ironrdp::rdpdr::pdu::efs::NtStatus;

use super::{DirEntry, LuminaRdpdrBackend};

pub(super) fn resolve_path(root: &Path, rdp_path: &str) -> Result<PathBuf, NtStatus> {
    let root = root.canonicalize().unwrap_or_else(|_| root.to_path_buf());
    if rdp_path.contains('\0') || rdp_path.starts_with('/') {
        return Err(NtStatus::ACCESS_DENIED);
    }

    let mut current = root.clone();
    let mut missing_tail = Vec::new();
    for part in rdp_path.trim_start_matches(['\\', '/']).split(['\\', '/']) {
        if part.is_empty() || part == "." {
            continue;
        }
        if part == ".." || part.contains(':') {
            return Err(NtStatus::ACCESS_DENIED);
        }
        if !missing_tail.is_empty() {
            missing_tail.push(part);
            continue;
        }

        let next = current.join(part);
        match fs::symlink_metadata(&next) {
            Ok(_) => {
                let canonical = fs::canonicalize(&next).map_err(|_| NtStatus::ACCESS_DENIED)?;
                if !canonical.starts_with(&root) {
                    return Err(NtStatus::ACCESS_DENIED);
                }
                current = canonical;
            }
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
                missing_tail.push(part);
            }
            Err(_) => return Err(NtStatus::ACCESS_DENIED),
        }
    }

    for part in missing_tail {
        current.push(part);
    }
    Ok(current)
}

/// True when [path] resolves inside [root].
fn share_root_contains(path: &Path, root: &Path) -> bool {
    let root = root.canonicalize().unwrap_or_else(|_| root.to_path_buf());
    match path.canonicalize() {
        Ok(canonical) => canonical.starts_with(&root),
        Err(_) => path.starts_with(&root),
    }
}

pub(super) fn build_dir_entries(
    dir_path: &Path,
    pattern: &str,
    root: &Path,
) -> Result<Vec<DirEntry>, NtStatus> {
    let mut entries = Vec::new();

    entries.push(DirEntry {
        name: ".".to_owned(),
        path: dir_path.to_path_buf(),
    });

    // `..` only when it stays inside the share: at the root itself the parent
    // would point outside the share and advertise an out-of-root path.
    if let Some(parent) = dir_path.parent()
        && parent != dir_path
        && share_root_contains(parent, root)
    {
        entries.push(DirEntry {
            name: "..".to_owned(),
            path: parent.to_path_buf(),
        });
    }

    let read_dir = fs::read_dir(dir_path).map_err(LuminaRdpdrBackend::io_error_status)?;
    let mut names = Vec::new();
    for entry in read_dir {
        let entry = entry.map_err(LuminaRdpdrBackend::io_error_status)?;
        let file_name = entry.file_name().to_string_lossy().into_owned();
        if matches_pattern(&file_name, pattern) {
            names.push((file_name, entry.path()));
        }
    }
    names.sort_by_key(|(name, _)| name.to_lowercase());

    for (name, path) in names {
        entries.push(DirEntry { name, path });
    }

    Ok(entries)
}

pub(super) fn matches_pattern(name: &str, pattern: &str) -> bool {
    let pattern = pattern.trim_start_matches('\\');
    if pattern.is_empty() || pattern == "*" || pattern == "*.*" {
        return true;
    }
    if let Some(suffix) = pattern.strip_prefix("*.") {
        return name
            .rsplit('.')
            .next()
            .is_some_and(|ext| ext.eq_ignore_ascii_case(suffix));
    }
    if let Some(prefix) = pattern.strip_suffix('*') {
        return name.starts_with(prefix);
    }
    name.eq_ignore_ascii_case(pattern)
}
