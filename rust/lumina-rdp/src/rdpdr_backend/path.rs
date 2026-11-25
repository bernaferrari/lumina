//! RDPDR path confinement, symlink escape checks, and directory wildcard filtering.

use std::fs;
use std::path::{Path, PathBuf};

use ironrdp::rdpdr::pdu::efs::NtStatus;

use super::{DirEntry, LuminaRdpdrBackend};

pub(super) fn resolve_path(root: &Path, rdp_path: &str) -> Result<PathBuf, NtStatus> {
    let root = root.canonicalize().unwrap_or_else(|_| root.to_path_buf());
    let trimmed = rdp_path.trim_start_matches('\\');
    let mut local = root.clone();

    if !trimmed.is_empty() {
        for part in trimmed.split('\\') {
            if part.is_empty() || part == "." {
                continue;
            }
            if part == ".." {
                return Err(NtStatus::ACCESS_DENIED);
            }
            local.push(part);
        }
    }

    if local.exists() {
        let canonical = local.canonicalize().map_err(|_| NtStatus::UNSUCCESSFUL)?;
        if !canonical.starts_with(&root) {
            return Err(NtStatus::ACCESS_DENIED);
        }
        return Ok(canonical);
    }

    // The final component(s) may not exist yet (create path). Canonicalize the
    // deepest EXISTING ancestor so a symlinked parent cannot smuggle the new
    // path outside the share: `~/LuminaShare/link -> /etc` + create
    // `link/x` must resolve against /etc, fail the root check, and be denied.
    let mut ancestor = local.as_path();
    let mut suffix = PathBuf::new();
    while !ancestor.exists() {
        let parent = match ancestor.parent() {
            Some(parent) => parent,
            None => return Err(NtStatus::ACCESS_DENIED),
        };
        suffix = ancestor
            .file_name()
            .map(PathBuf::from)
            .unwrap_or_default()
            .join(&suffix);
        ancestor = parent;
        if ancestor == root {
            break;
        }
    }
    let canonical_ancestor = ancestor
        .canonicalize()
        .map_err(|_| NtStatus::UNSUCCESSFUL)?;
    if !canonical_ancestor.starts_with(&root) {
        return Err(NtStatus::ACCESS_DENIED);
    }

    Ok(local)
}

/// True when [path] resolves inside the current share root.
fn share_root_contains(path: &Path) -> bool {
    match path.canonicalize() {
        Ok(canonical) => {
            let root = crate::share::share_root();
            canonical.starts_with(root.canonicalize().unwrap_or(root))
        }
        // Not-yet-existing path: lexical check only; resolve_path re-checks on use.
        Err(_) => path.starts_with(crate::share::share_root()),
    }
}

pub(super) fn build_dir_entries(dir_path: &Path, pattern: &str) -> Result<Vec<DirEntry>, NtStatus> {
    let mut entries = Vec::new();

    entries.push(DirEntry {
        name: ".".to_owned(),
        path: dir_path.to_path_buf(),
    });

    // `..` only when it stays inside the share: at the root itself the parent
    // would point outside the share and advertise an out-of-root path.
    if let Some(parent) = dir_path.parent()
        && parent != dir_path
        && share_root_contains(parent)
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
