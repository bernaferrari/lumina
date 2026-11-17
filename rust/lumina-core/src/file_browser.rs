use std::fs;
use std::path::{Component, Path, PathBuf};

use serde::{Deserialize, Serialize};

use crate::error::{LuminaError, Result};

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct DirShortcut {
    pub id: String,
    pub label: String,
    pub path: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct DirEntry {
    pub name: String,
    pub path: String,
    pub is_dir: bool,
    pub size_bytes: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct FolderTransferCapability {
    pub version: u32,
    pub download: bool,
    pub upload: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct DirListPayload {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub request_id: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub folder_transfer: Option<FolderTransferCapability>,
    pub current_path: String,
    pub parent_path: Option<String>,
    pub entries: Vec<DirEntry>,
    pub shortcuts: Vec<DirShortcut>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    /// More entries exist than one listing carries ([`MAX_DIR_ENTRIES`]).
    /// Omitted when false, so older viewers see the same shape.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub truncated: bool,
}

/// Entries one listing returns at most.
pub const MAX_DIR_ENTRIES: usize = 10_000;
/// Directory entries one listing examines at most, hidden ones included.
pub const MAX_DIR_SCAN: usize = 100_000;
/// Serialized entry bytes one listing carries at most, well under the 4 MiB
/// control payload limit.
pub const MAX_DIR_LIST_BYTES: usize = 3 * 1024 * 1024;

/// A single bounded directory response can span multiple ordered SCTP messages.
pub const DIR_LIST_PART_BYTES: usize = 48 * 1024;
const DIR_LIST_PART_HEADER_BYTES: usize = 8;

pub fn directory_parts(payload: &[u8]) -> impl Iterator<Item = crate::control::ControlMessage> {
    payload
        .chunks(DIR_LIST_PART_BYTES)
        .enumerate()
        .map(move |(index, bytes)| {
            let mut part = Vec::with_capacity(DIR_LIST_PART_HEADER_BYTES + bytes.len());
            part.extend_from_slice(&(payload.len() as u32).to_le_bytes());
            part.extend_from_slice(&((index * DIR_LIST_PART_BYTES) as u32).to_le_bytes());
            part.extend_from_slice(bytes);
            crate::control::ControlMessage {
                kind: crate::control::MSG_DIR_LIST_PART,
                payload: part,
            }
        })
}

#[derive(Default)]
pub struct DirectoryParts {
    expected: usize,
    received: Vec<u8>,
}

impl DirectoryParts {
    /// Parts are authenticated and delivered in order. Reject gaps, a changed
    /// total, and payloads outside the regular directory message budget.
    pub fn receive(&mut self, part: &[u8]) -> crate::error::Result<Option<Vec<u8>>> {
        use crate::error::LuminaError;
        let invalid = || LuminaError::Transport("invalid directory listing part".into());
        let Some((header, bytes)) = part.split_at_checked(DIR_LIST_PART_HEADER_BYTES) else {
            return Err(invalid());
        };
        let total = u32::from_le_bytes(header[..4].try_into().unwrap()) as usize;
        let offset = u32::from_le_bytes(header[4..].try_into().unwrap()) as usize;
        if offset == 0 {
            self.received.clear();
            self.expected = total;
        }
        if total != self.expected
            || total > crate::control::MAX_CONTROL_PAYLOAD_BYTES
            || offset != self.received.len()
            || offset >= total
            || bytes.len() != DIR_LIST_PART_BYTES.min(total - offset)
        {
            return Err(invalid());
        }
        self.received.extend_from_slice(bytes);
        Ok((self.received.len() == total).then(|| std::mem::take(&mut self.received)))
    }
}

/// The one answer for a path that is missing, denied, protected or outside
/// home, so a listing never reveals whether some other path exists.
pub const LISTING_NOT_AVAILABLE: &str = "Not found or not available";
/// An allowed path that is a file, not a folder.
pub const LISTING_NOT_A_FOLDER: &str = "Not a folder";

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ListDirPayload {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub request_id: Option<u64>,
    pub path: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct FileDownloadRequestPayload {
    pub path: String,
    pub transfer_id: String,
}

pub fn home_directory() -> Option<PathBuf> {
    dirs::home_dir()
}

pub fn resolve_shortcuts() -> Vec<DirShortcut> {
    let mut shortcuts = Vec::new();
    if let Some(home) = home_directory() {
        let home_str = home.display().to_string();
        shortcuts.push(DirShortcut {
            id: "home".into(),
            label: "Home".into(),
            path: home_str,
        });

        #[cfg(target_os = "macos")]
        {
            let desktop = home.join("Desktop");
            if desktop.is_dir() {
                shortcuts.push(DirShortcut {
                    id: "desktop".into(),
                    label: "Desktop".into(),
                    path: desktop.display().to_string(),
                });
            }
            let documents = home.join("Documents");
            if documents.is_dir() {
                shortcuts.push(DirShortcut {
                    id: "documents".into(),
                    label: "Documents".into(),
                    path: documents.display().to_string(),
                });
            }
            let downloads = home.join("Downloads");
            if downloads.is_dir() {
                shortcuts.push(DirShortcut {
                    id: "downloads".into(),
                    label: "Downloads".into(),
                    path: downloads.display().to_string(),
                });
            }
        }

        #[cfg(target_os = "windows")]
        {
            if let Some(user_dirs) = dirs::document_dir().and_then(|documents| {
                let desktop = documents.parent().map(|parent| parent.join("Desktop"));
                let downloads = documents.parent().map(|parent| parent.join("Downloads"));
                Some((documents, desktop, downloads))
            }) {
                let (documents, desktop, downloads) = user_dirs;
                if let Some(desktop) = desktop.filter(|path| path.is_dir()) {
                    shortcuts.push(DirShortcut {
                        id: "desktop".into(),
                        label: "Desktop".into(),
                        path: desktop.display().to_string(),
                    });
                }
                if documents.is_dir() {
                    shortcuts.push(DirShortcut {
                        id: "documents".into(),
                        label: "Documents".into(),
                        path: documents.display().to_string(),
                    });
                }
                if let Some(downloads) = downloads.filter(|path| path.is_dir()) {
                    shortcuts.push(DirShortcut {
                        id: "downloads".into(),
                        label: "Downloads".into(),
                        path: downloads.display().to_string(),
                    });
                }
            }
        }

        #[cfg(target_os = "linux")]
        {
            for (id, label, segment) in [
                ("desktop", "Desktop", "Desktop"),
                ("documents", "Documents", "Documents"),
                ("downloads", "Downloads", "Downloads"),
            ] {
                let path = home.join(segment);
                if path.is_dir() {
                    shortcuts.push(DirShortcut {
                        id: id.into(),
                        label: label.into(),
                        path: path.display().to_string(),
                    });
                }
            }
        }
    }
    shortcuts
}

pub fn list_directory(requested_path: &str) -> DirListPayload {
    let shortcuts = resolve_shortcuts();
    let home = match home_directory() {
        Some(path) => path,
        None => {
            return DirListPayload {
                request_id: None,
                folder_transfer: None,
                current_path: String::new(),
                parent_path: None,
                entries: Vec::new(),
                shortcuts,
                error: Some("Home directory unavailable".into()),
                truncated: false,
            };
        }
    };
    list_directory_in(requested_path, &home, shortcuts, ListingCaps::DEFAULT)
}

#[derive(Clone, Copy)]
struct ListingCaps {
    entries: usize,
    scan: usize,
    bytes: usize,
}
impl DirListPayload {
    pub fn unreadable_response() -> Self {
        Self {
            request_id: None,
            folder_transfer: None,
            current_path: String::new(),
            parent_path: None,
            entries: Vec::new(),
            shortcuts: Vec::new(),
            error: Some("The host returned an unreadable directory listing".into()),
            truncated: false,
        }
    }
}

impl ListingCaps {
    const DEFAULT: Self = Self {
        entries: MAX_DIR_ENTRIES,
        scan: MAX_DIR_SCAN,
        bytes: MAX_DIR_LIST_BYTES,
    };
}

fn list_directory_in(
    requested_path: &str,
    home: &Path,
    shortcuts: Vec<DirShortcut>,
    caps: ListingCaps,
) -> DirListPayload {
    let policy = RemoteFilePolicy::new(home);
    let target = if requested_path.trim().is_empty() {
        home.to_path_buf()
    } else {
        match policy.resolve(requested_path, RemoteAccess::Read) {
            Ok(path) => path,
            Err(error) => {
                tracing::debug!("listing refused: {error}");
                return DirListPayload {
                    request_id: None,
                    folder_transfer: None,
                    current_path: requested_path.to_string(),
                    parent_path: None,
                    entries: Vec::new(),
                    shortcuts,
                    error: Some(LISTING_NOT_AVAILABLE.into()),
                    truncated: false,
                };
            }
        }
    };

    let current_path = target.display().to_string();
    let parent_path = target.parent().and_then(|parent| {
        if parent.starts_with(home) {
            Some(parent.display().to_string())
        } else {
            None
        }
    });

    let read_dir = match fs::read_dir(&target) {
        Ok(read_dir) => read_dir,
        Err(error) => {
            tracing::debug!("listing failed: {error}");
            let message = if target.is_file() {
                LISTING_NOT_A_FOLDER
            } else {
                LISTING_NOT_AVAILABLE
            };
            return DirListPayload {
                request_id: None,
                folder_transfer: None,
                current_path,
                parent_path,
                entries: Vec::new(),
                shortcuts,
                error: Some(message.into()),
                truncated: false,
            };
        }
    };
    let mut entries = Vec::new();
    let mut entry_bytes = 0usize;
    let mut truncated = false;
    for (scanned, entry) in read_dir.enumerate() {
        if scanned >= caps.scan {
            truncated = true;
            break;
        }
        let Ok(entry) = entry else {
            continue;
        };
        let path = entry.path();
        let name = entry.file_name().to_string_lossy().to_string();
        // Hidden entries are never listed, and neither is anything the policy
        // would refuse to open (including visible symlinks that lead into a
        // protected or out-of-home location).
        if name.starts_with('.') {
            continue;
        }
        let Some(path_text) = path.to_str() else {
            continue;
        };
        if policy.resolve(path_text, RemoteAccess::Read).is_err() {
            continue;
        }
        let Ok(metadata) = entry.metadata() else {
            continue;
        };
        let is_dir = metadata.is_dir();
        let listed = DirEntry {
            name,
            path: path.display().to_string(),
            is_dir,
            size_bytes: if is_dir { 0 } else { metadata.len() },
        };
        let size = serde_json::to_vec(&listed).map_or(usize::MAX, |bytes| bytes.len() + 1);
        if entries.len() >= caps.entries || entry_bytes.saturating_add(size) > caps.bytes {
            truncated = true;
            break;
        }
        entry_bytes += size;
        entries.push(listed);
    }

    entries.sort_by(|left, right| match (left.is_dir, right.is_dir) {
        (true, false) => std::cmp::Ordering::Less,
        (false, true) => std::cmp::Ordering::Greater,
        _ => left.name.to_lowercase().cmp(&right.name.to_lowercase()),
    });

    DirListPayload {
        request_id: None,
        folder_transfer: None,
        current_path,
        parent_path,
        entries,
        shortcuts,
        error: None,
        truncated,
    }
}

/// What a remote (viewer-initiated) file operation does with a host path.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RemoteAccess {
    /// List or download.
    Read,
    /// Upload, create a folder, or otherwise place bytes on the host.
    Write,
}

/// Credential and secret stores, relative to home. Never readable or
/// writable remotely, even if a future rule stopped denying hidden paths.
const SECRET_STORES: &[&str] = &[
    ".ssh",
    ".gnupg",
    ".pki",
    ".local/share/keyrings",
    ".password-store",
    ".aws",
    ".azure",
    ".kube",
    ".docker",
    ".netrc",
    ".git-credentials",
    ".config/gh",
    ".config/gcloud",
    // Browser profiles (cookies, saved passwords, session tokens).
    ".mozilla",
    ".config/google-chrome",
    ".config/chromium",
    ".config/BraveSoftware",
    ".config/microsoft-edge",
    ".config/vivaldi",
    // Flatpak and Snap app sandboxes hold per-app profiles; `snap` is visible.
    ".var/app",
    "snap",
    "Library",
];

/// Lumina's own identity, trust, credential, and state directories under home.
const LUMINA_STATE: &[&str] = &[
    ".lumina",
    ".luminaflex",
    ".config/lumina",
    ".local/share/lumina",
    ".local/state/lumina",
    ".cache/lumina",
    "Library/Application Support/lumina",
    "Library/Application Support/Lumina",
];

/// Locations that run code on login, shell start, or PATH lookup. Uploads
/// may never create or replace anything here.
const EXECUTION_LOCATIONS: &[&str] = &[
    "bin",
    ".local/bin",
    ".config/autostart",
    ".config/systemd",
    ".config/environment.d",
    ".config/hypr",
    ".config/uwsm",
    ".config/fish",
    ".bashrc",
    ".bash_profile",
    ".bash_login",
    ".profile",
    ".zshrc",
    ".zprofile",
    ".zshenv",
    ".zlogin",
    ".xinitrc",
    ".xprofile",
    "Library/LaunchAgents",
];

/// Component names denied at any depth (case-insensitive): platform
/// application-data and startup folders that are not dot-prefixed.
const DENIED_COMPONENTS: &[&str] = &["library", "appdata", "applications", "startup"];

static PROTECTED_HOST_PATHS: parking_lot::Mutex<Vec<PathBuf>> = parking_lot::Mutex::new(Vec::new());

/// Register a host-configured private path (identity dir, trust store,
/// audit log, credential files) so remote file operations refuse it even
/// when an operator moved it somewhere visible such as `~/lumina-identity`.
pub fn protect_host_path(path: impl AsRef<Path>) {
    let path = path.as_ref();
    let absolute = if path.is_absolute() {
        path.to_path_buf()
    } else {
        std::env::current_dir()
            .map(|cwd| cwd.join(path))
            .unwrap_or_else(|_| path.to_path_buf())
    };
    let mut protected = PROTECTED_HOST_PATHS.lock();
    for candidate in [absolute.canonicalize().ok(), Some(absolute)]
        .into_iter()
        .flatten()
    {
        if !protected.contains(&candidate) {
            protected.push(candidate);
        }
    }
}

/// Lumina state roots resolved for this platform and environment.
fn lumina_state_roots() -> Vec<PathBuf> {
    let mut roots: Vec<PathBuf> = [
        dirs::config_dir(),
        dirs::data_dir(),
        dirs::data_local_dir(),
        dirs::state_dir(),
        dirs::cache_dir(),
    ]
    .into_iter()
    .flatten()
    .map(|base| base.join("lumina"))
    .collect();
    // Private folder-upload staging (`PrivateReceiveDirectory::app_cache`).
    roots.extend(dirs::cache_dir().map(|cache| cache.join("lumina-folder-receipts")));
    // A custom sharing directory can be outside the usual hidden roots.
    if let Some(sharing) = std::env::var_os("LUMINA_SHARING_DIR") {
        roots.push(PathBuf::from(sharing));
    }
    roots.extend(PROTECTED_HOST_PATHS.lock().iter().cloned());
    // An empty or relative root would match nothing meaningful (or, if empty,
    // everything); only absolute roots participate.
    roots.retain(|root| root.is_absolute());
    let canonical: Vec<PathBuf> = roots
        .iter()
        .filter_map(|root| root.canonicalize().ok())
        .collect();
    roots.extend(canonical);
    roots
}

/// Case-insensitive on macOS/Windows (their default filesystems are), exact
/// elsewhere.
fn component_eq(left: &std::ffi::OsStr, right: &std::ffi::OsStr) -> bool {
    if cfg!(any(target_os = "macos", target_os = "windows")) {
        left.to_string_lossy().to_lowercase() == right.to_string_lossy().to_lowercase()
    } else {
        left == right
    }
}

fn path_has_prefix(path: &Path, prefix: &Path) -> bool {
    let mut path = path.components();
    for expected in prefix.components() {
        match path.next() {
            Some(actual) if component_eq(actual.as_os_str(), expected.as_os_str()) => {}
            _ => return false,
        }
    }
    true
}

/// The remote file policy for one operation. Roots are resolved once, so a
/// directory listing does not re-resolve them for every entry.
struct RemoteFilePolicy {
    home: PathBuf,
    canonical_home: PathBuf,
    lumina_roots: Vec<PathBuf>,
    /// `~/Desktop` and the platform desktop folder (XDG_DESKTOP_DIR may be localized).
    desktop_dirs: Vec<PathBuf>,
    /// `~/Documents` and the platform documents folder (may be redirected, e.g. to OneDrive).
    document_dirs: Vec<PathBuf>,
}

/// PowerShell loads `profile.ps1` from these folders under Documents at every start.
const POWERSHELL_PROFILE_DIRS: &[&str] = &["powershell", "windowspowershell"];

/// The given folders plus their canonical forms, absolute ones only.
fn with_canonical(paths: impl IntoIterator<Item = Option<PathBuf>>) -> Vec<PathBuf> {
    let mut paths: Vec<PathBuf> = paths
        .into_iter()
        .flatten()
        .filter(|path| path.is_absolute())
        .collect();
    let canonical: Vec<PathBuf> = paths
        .iter()
        .filter_map(|path| path.canonicalize().ok())
        .collect();
    paths.extend(canonical);
    paths
}

fn path_eq(left: &Path, right: &Path) -> bool {
    left.components().count() == right.components().count() && path_has_prefix(left, right)
}

impl RemoteFilePolicy {
    fn new(home: &Path) -> Self {
        Self {
            home: home.to_path_buf(),
            canonical_home: home.canonicalize().unwrap_or_else(|_| home.to_path_buf()),
            lumina_roots: lumina_state_roots(),
            desktop_dirs: with_canonical([Some(home.join("Desktop")), dirs::desktop_dir()]),
            document_dirs: with_canonical([Some(home.join("Documents")), dirs::document_dir()]),
        }
    }

    /// `Documents/PowerShell` or `Documents/WindowsPowerShell` at any depth (which
    /// covers `OneDrive/Documents` and `OneDrive - Org/Documents`), and below the
    /// platform documents folder wherever it was redirected.
    fn is_powershell_profile(&self, path: &Path, relative: &Path) -> bool {
        let names: Vec<String> = relative
            .components()
            .filter_map(|component| match component {
                Component::Normal(name) => Some(name.to_string_lossy().to_lowercase()),
                _ => None,
            })
            .collect();
        let nested = names.windows(2).any(|pair| {
            pair[0] == "documents" && POWERSHELL_PROFILE_DIRS.contains(&pair[1].as_str())
        });
        nested
            || self.document_dirs.iter().any(|documents| {
                path_has_prefix(path, documents)
                    && path
                        .components()
                        .nth(documents.components().count())
                        .is_some_and(|first| {
                            let first = first.as_os_str().to_string_lossy().to_lowercase();
                            POWERSHELL_PROFILE_DIRS.contains(&first.as_str())
                        })
            })
    }

    /// A `.desktop` launcher placed directly on the desktop shows up as a
    /// clickable icon that runs its `Exec=` line.
    fn is_desktop_launcher(&self, path: &Path) -> bool {
        let launcher = path
            .file_name()
            .is_some_and(|name| name.to_string_lossy().to_lowercase().ends_with(".desktop"));
        launcher
            && path.parent().is_some_and(|parent| {
                self.desktop_dirs
                    .iter()
                    .any(|desktop| path_eq(parent, desktop))
            })
    }

    fn relative<'a>(&self, path: &'a Path) -> Result<&'a Path> {
        path.strip_prefix(&self.home)
            .or_else(|_| path.strip_prefix(&self.canonical_home))
            .map_err(|_| LuminaError::Transport("path outside home directory".into()))
    }

    fn resolve(&self, requested_path: &str, access: RemoteAccess) -> Result<PathBuf> {
        let requested = PathBuf::from(requested_path);
        if requested
            .components()
            .any(|component| matches!(component, Component::ParentDir))
        {
            return Err(LuminaError::Transport("path traversal denied".into()));
        }
        let canonical = if requested.is_absolute() {
            requested.canonicalize().map_err(LuminaError::Io)?
        } else {
            self.canonical_home
                .join(&requested)
                .canonicalize()
                .map_err(LuminaError::Io)?
        };
        if !canonical.starts_with(&self.canonical_home) {
            return Err(LuminaError::Transport("path outside home directory".into()));
        }
        self.check(&canonical, access)?;
        Ok(canonical)
    }

    fn check(&self, path: &Path, access: RemoteAccess) -> Result<()> {
        let relative = self.relative(path)?;
        let denied_component = relative.components().any(|component| match component {
            Component::Normal(name) => {
                let name = name.to_string_lossy();
                name.starts_with('.') || DENIED_COMPONENTS.contains(&name.to_lowercase().as_str())
            }
            Component::CurDir => false,
            _ => true,
        });
        if denied_component {
            return Err(LuminaError::Transport(
                "Private files and application configuration cannot be transferred".into(),
            ));
        }
        let secret = SECRET_STORES
            .iter()
            .chain(LUMINA_STATE)
            .any(|store| path_has_prefix(relative, Path::new(store)));
        let lumina_private = self
            .lumina_roots
            .iter()
            .any(|root| path_has_prefix(path, root));
        if secret || lumina_private {
            return Err(LuminaError::Transport(
                "Lumina's private state and credential stores cannot be transferred".into(),
            ));
        }
        if access == RemoteAccess::Write
            && (EXECUTION_LOCATIONS
                .iter()
                .any(|location| path_has_prefix(relative, Path::new(location)))
                || self.is_powershell_profile(path, relative)
                || self.is_desktop_launcher(path))
        {
            return Err(LuminaError::Transport(
                "Uploads cannot target program or startup locations".into(),
            ));
        }
        Ok(())
    }
}

/// Resolve a viewer-supplied path for reading (listing and downloads).
pub fn resolve_safe_path(requested_path: &str, home: &Path) -> Result<PathBuf> {
    resolve_safe_path_for(requested_path, home, RemoteAccess::Read)
}

/// Resolve a viewer-supplied path and apply the remote file policy to its
/// canonical form. `..` is refused before resolution; symlinks are judged by
/// where they actually lead, so a visible link into `~/.ssh` or out of home
/// is refused exactly like the target itself.
pub fn resolve_safe_path_for(
    requested_path: &str,
    home: &Path,
    access: RemoteAccess,
) -> Result<PathBuf> {
    RemoteFilePolicy::new(home).resolve(requested_path, access)
}

/// The strict (write) policy. Folder transfers and upload targets use it.
pub fn validate_remote_file_path(path: &Path, home: &Path) -> Result<()> {
    validate_remote_access(path, home, RemoteAccess::Write)
}

/// Remote transfer is for user documents, not credentials or system/app
/// configuration. Denied for every access:
/// * anything outside home, and any `..` component;
/// * any hidden (dot-prefixed) component — dotfiles, `~/.config`, `~/.local`,
///   and the hidden secret stores;
/// * Lumina's own state (identity, trust store, credential keys, sharing
///   state) wherever it is configured, well-known secret stores, and browser
///   profiles — listed explicitly so they stay denied independently of the
///   hidden-path rule;
/// * platform application-data/startup folders (`Library`, `AppData`, …).
///
/// Writes are additionally refused in program and login-startup locations
/// (`~/bin`, `~/.local/bin`, autostart, systemd units, shell rc files, …).
pub fn validate_remote_access(path: &Path, home: &Path, access: RemoteAccess) -> Result<()> {
    RemoteFilePolicy::new(home).check(path, access)
}

/// Resolve a download target and open it in one step.
///
/// The returned size is taken from the open handle's metadata — the same
/// descriptor the caller reads chunks from — so the advertised total and the
/// byte stream cannot diverge due to a TOCTOU gap between a path stat and the
/// later open. A file that changes size after this point is handled by the
/// sender's read-driven eof (see [`crate::file_transfer::FileChunker`]); the
/// advertised total is only used for progress reporting.
pub fn open_download_file(requested_path: &str) -> Result<(fs::File, String, u64)> {
    let home = home_directory().ok_or_else(|| LuminaError::Transport("home unavailable".into()))?;
    let path = resolve_safe_path(requested_path, &home)?;
    let file = open_regular_download(&path)?;
    let metadata = file.metadata().map_err(LuminaError::Io)?;
    let file_name = path
        .file_name()
        .and_then(|name| name.to_str())
        .unwrap_or("download.bin")
        .to_string();
    Ok((file, file_name, metadata.len()))
}

/// Open the already policy-checked canonical target without following a
/// replacement symlink. NONBLOCK makes a racing FIFO harmless; the descriptor
/// must still be a regular file before it can enter the transfer worker.
fn open_regular_download(path: &Path) -> Result<fs::File> {
    #[cfg(unix)]
    let file = {
        use rustix::fs::{Mode, OFlags, openat};
        let parent = path
            .parent()
            .ok_or_else(|| LuminaError::Transport("download target has no parent".into()))?;
        let parent = crate::folder_transfer::open_anchor(parent)?;
        let name = path
            .file_name()
            .ok_or_else(|| LuminaError::Transport("download target has no filename".into()))?;
        fs::File::from(
            openat(
                &parent,
                name,
                OFlags::RDONLY | OFlags::NOFOLLOW | OFlags::NONBLOCK | OFlags::CLOEXEC,
                Mode::empty(),
            )
            .map_err(std::io::Error::from)?,
        )
    };
    #[cfg(windows)]
    let file = open_windows_download(path)?;
    #[cfg(not(any(unix, windows)))]
    let file = fs::File::open(path)?;
    if !file.metadata()?.is_file() {
        return Err(LuminaError::Transport(
            "only regular files can be downloaded".into(),
        ));
    }
    Ok(file)
}

/// Open the leaf itself rather than whatever a symlink, junction or other
/// reparse point names (`FILE_FLAG_OPEN_REPARSE_POINT`), then refuse the handle
/// if it is one: Windows' equivalent of `O_NOFOLLOW` on the final component.
#[cfg(windows)]
fn open_windows_download(path: &Path) -> Result<fs::File> {
    use std::os::windows::fs::{MetadataExt, OpenOptionsExt};
    const FILE_FLAG_OPEN_REPARSE_POINT: u32 = 0x0020_0000;
    const FILE_ATTRIBUTE_REPARSE_POINT: u32 = 0x0000_0400;
    let file = fs::OpenOptions::new()
        .read(true)
        .custom_flags(FILE_FLAG_OPEN_REPARSE_POINT)
        .open(path)?;
    let metadata = file.metadata()?;
    if metadata.file_type().is_symlink()
        || metadata.file_attributes() & FILE_ATTRIBUTE_REPARSE_POINT != 0
    {
        return Err(LuminaError::Transport(
            "only regular files can be downloaded".into(),
        ));
    }
    Ok(file)
}

/// Apply the remote document policy to the exact basename the receiver will
/// create. The private folder receiver uses its separate capability namespace.
pub fn validate_upload_destination(directory: &Path, file_name: &str) -> Result<()> {
    let home = home_directory().ok_or_else(|| LuminaError::Transport("home unavailable".into()))?;
    let destination = directory.join(crate::file_transfer::sanitize_file_name(file_name));
    validate_remote_file_path(&destination, &home)
}

pub fn resolve_upload_directory(requested_path: Option<&str>) -> Result<PathBuf> {
    let home = home_directory().ok_or_else(|| LuminaError::Transport("home unavailable".into()))?;
    let dest = match requested_path {
        Some(path) if !path.trim().is_empty() => path.to_owned(),
        _ => home
            .join("Downloads")
            .to_str()
            .ok_or_else(|| LuminaError::Transport("Invalid upload directory".into()))?
            .to_owned(),
    };
    let dest = resolve_safe_path_for(&dest, &home, RemoteAccess::Write)?;
    if !dest.is_dir() {
        return Err(LuminaError::Transport(
            "upload destination is not a directory".into(),
        ));
    }
    Ok(dest)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Read as _;
    use std::sync::atomic::{AtomicU32, Ordering};

    static TEMP_COUNTER: AtomicU32 = AtomicU32::new(0);

    /// Unique scratch directory under the system temp dir (the crate keeps a
    /// zero-dev-dependency policy, so there is no tempfile helper).
    fn scratch_dir(label: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "lumina-file-browser-{label}-{}-{}",
            std::process::id(),
            TEMP_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        fs::create_dir_all(&dir).expect("create scratch dir");
        dir
    }

    /// Best-effort recursive cleanup, even when an assertion fails.
    struct RemoveOnDrop(PathBuf);

    impl Drop for RemoveOnDrop {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    fn assert_transport_error<T: std::fmt::Debug>(result: Result<T>, needle: &str) {
        match result {
            Err(LuminaError::Transport(message)) => assert!(
                message.contains(needle),
                "expected {needle:?} in transport error, got {message:?}"
            ),
            other => panic!("expected transport error {needle:?}, got {other:?}"),
        }
    }

    #[test]
    fn remote_files_cannot_read_secrets_or_write_startup_locations() {
        let root = scratch_dir("protected");
        let _guard = RemoveOnDrop(root.clone());
        let home = root.canonicalize().unwrap();
        for relative in [
            ".lumina/identity/host-key.der",
            ".ssh/id_ed25519",
            ".config/autostart/start.desktop",
            "Library/LaunchAgents/start.plist",
            "AppData/Roaming/startup/run.exe",
        ] {
            let path = home.join(relative);
            fs::create_dir_all(path.parent().unwrap()).unwrap();
            fs::write(&path, b"private").unwrap();
            assert!(
                resolve_safe_path(path.to_str().unwrap(), &home).is_err(),
                "{relative} must be protected"
            );
        }
        fs::create_dir_all(home.join("Downloads")).unwrap();
        fs::write(home.join("Downloads/photo.txt"), b"share").unwrap();
        assert!(resolve_safe_path("Downloads/photo.txt", &home).is_ok());
    }

    fn touch(home: &Path, relative: &str) -> PathBuf {
        let path = home.join(relative);
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        fs::write(&path, b"private").unwrap();
        path
    }

    #[test]
    fn lumina_state_and_secret_stores_are_denied_for_every_access() {
        let root = scratch_dir("deny-classes");
        let _guard = RemoveOnDrop(root.clone());
        let home = root.canonicalize().unwrap();
        for relative in [
            // Lumina's own identity, trust store, credential key, state.
            ".config/lumina/sharing/identity/host-key.der",
            ".config/lumina/sharing/identity/device-trust.json",
            ".lumina/credential.key",
            ".local/share/lumina/trust-keys/store.key",
            ".local/state/lumina/state.json",
            // Well-known secret stores.
            ".ssh/authorized_keys",
            ".gnupg/private-keys-v1.d/key",
            ".local/share/keyrings/login.keyring",
            ".password-store/bank.gpg",
            ".aws/credentials",
            ".kube/config",
            ".docker/config.json",
            ".netrc",
            // Browser profiles, including the visible snap sandbox.
            ".mozilla/firefox/profile/logins.json",
            ".config/google-chrome/Default/Cookies",
            "snap/chromium/common/chromium/Default/Login Data",
            "Library/Keychains/login.keychain-db",
        ] {
            let path = touch(&home, relative);
            for access in [RemoteAccess::Read, RemoteAccess::Write] {
                assert!(
                    resolve_safe_path_for(path.to_str().unwrap(), &home, access).is_err(),
                    "{relative} must be denied for {access:?}"
                );
                assert!(
                    validate_remote_access(&path, &home, access).is_err(),
                    "{relative} must be denied for {access:?} without resolution"
                );
            }
        }
    }

    #[test]
    fn writes_are_denied_in_code_execution_locations() {
        let root = scratch_dir("deny-exec");
        let _guard = RemoveOnDrop(root.clone());
        let home = root.canonicalize().unwrap();
        for relative in [
            "bin/ls",
            ".local/bin/tool",
            ".config/autostart/run.desktop",
            ".config/systemd/user/evil.service",
            ".config/hypr/hyprland.conf",
            ".bashrc",
            ".zshrc",
            ".profile",
        ] {
            let path = touch(&home, relative);
            assert!(
                validate_remote_access(&path, &home, RemoteAccess::Write).is_err(),
                "{relative} must not be writable"
            );
            let directory = path.parent().unwrap();
            assert!(
                resolve_safe_path_for(directory.to_str().unwrap(), &home, RemoteAccess::Write)
                    .is_err()
                    || directory == home,
                "{relative}'s directory must not accept uploads"
            );
        }
        // ~/bin is visible: it may be browsed and read, never written.
        let tool = home.join("bin/ls");
        assert!(resolve_safe_path_for(tool.to_str().unwrap(), &home, RemoteAccess::Read).is_ok());
        assert!(resolve_safe_path_for("bin", &home, RemoteAccess::Write).is_err());
    }

    #[test]
    fn visible_documents_and_downloads_remain_readable_and_writable() {
        let root = scratch_dir("allow");
        let _guard = RemoveOnDrop(root.clone());
        let home = root.canonicalize().unwrap();
        for relative in ["Documents/report.pdf", "Downloads/photo.jpg", "notes.txt"] {
            let path = touch(&home, relative);
            for access in [RemoteAccess::Read, RemoteAccess::Write] {
                assert_eq!(
                    resolve_safe_path_for(relative, &home, access).unwrap(),
                    path,
                    "{relative} {access:?}"
                );
            }
        }
        assert!(resolve_safe_path_for("Documents", &home, RemoteAccess::Write).is_ok());
        assert!(
            validate_remote_access(&home.join("Downloads/new.txt"), &home, RemoteAccess::Write)
                .is_ok()
        );
    }

    #[test]
    fn host_configured_private_paths_are_denied_even_when_visible() {
        let root = scratch_dir("registered");
        let _guard = RemoveOnDrop(root.clone());
        let home = root.canonicalize().unwrap();
        let key = touch(&home, "lumina-identity/host-key.der");
        touch(&home, "lumina-identity-public/readme.txt");
        assert!(resolve_safe_path(key.to_str().unwrap(), &home).is_ok());
        protect_host_path(home.join("lumina-identity"));
        assert!(resolve_safe_path(key.to_str().unwrap(), &home).is_err());
        assert!(resolve_safe_path("lumina-identity", &home).is_err());
        // Prefix matching is per component, not per character.
        assert!(resolve_safe_path("lumina-identity-public/readme.txt", &home).is_ok());
    }

    #[cfg(unix)]
    #[test]
    fn visible_symlinks_into_protected_locations_are_refused() {
        use std::os::unix::fs::symlink;

        let root = scratch_dir("symlink-protected");
        let _guard = RemoveOnDrop(root.clone());
        let home = root.canonicalize().unwrap();
        let secret = touch(&home, ".ssh/id_ed25519");
        let state = touch(&home, ".config/lumina/sharing/identity/device-trust.json");
        fs::create_dir_all(home.join("Documents")).unwrap();
        symlink(&secret, home.join("Documents/key.txt")).unwrap();
        symlink(home.join(".config/lumina"), home.join("Documents/lumina")).unwrap();
        symlink(
            home.join(".config/autostart"),
            home.join("Documents/autostart"),
        )
        .unwrap();
        fs::create_dir_all(home.join(".config/autostart")).unwrap();
        for (link, access) in [
            ("Documents/key.txt", RemoteAccess::Read),
            ("Documents/lumina", RemoteAccess::Read),
            ("Documents/autostart", RemoteAccess::Write),
        ] {
            assert!(
                resolve_safe_path_for(link, &home, access).is_err(),
                "{link} must be refused for {access:?}"
            );
        }
        assert!(
            resolve_safe_path_for(
                home.join("Documents/lumina/sharing/identity/device-trust.json")
                    .to_str()
                    .unwrap(),
                &home,
                RemoteAccess::Read
            )
            .is_err(),
            "{state:?} must not be reachable through a visible link"
        );
    }

    #[cfg(unix)]
    #[test]
    fn listings_omit_hidden_and_protected_entries() {
        use std::os::unix::fs::symlink;

        let Some((dir, _guard)) = home_scratch("listing") else {
            return;
        };
        fs::write(dir.join("visible.txt"), b"ok").unwrap();
        fs::write(dir.join(".hidden"), b"no").unwrap();
        fs::create_dir_all(dir.join(".config")).unwrap();
        fs::create_dir_all(dir.join("Pictures")).unwrap();
        let home = home_directory().unwrap();
        // A visible name that leads into a hidden secret store.
        fs::create_dir_all(dir.join(".ssh")).unwrap();
        symlink(dir.join(".ssh"), dir.join("keys")).unwrap();
        let listing = list_directory(dir.to_str().unwrap());
        assert!(listing.error.is_none(), "{:?}", listing.error);
        let names: Vec<_> = listing
            .entries
            .iter()
            .map(|entry| entry.name.as_str())
            .collect();
        assert_eq!(names, ["Pictures", "visible.txt"], "home={home:?}");
        // The home listing never contains dot entries either.
        let home_listing = list_directory("");
        assert!(
            home_listing
                .entries
                .iter()
                .all(|entry| !entry.name.starts_with('.'))
        );
    }

    #[test]
    fn listing_errors_never_reveal_whether_a_path_exists() {
        let root = scratch_dir("listing-errors");
        let _guard = RemoveOnDrop(root.clone());
        let outside = scratch_dir("listing-outside");
        let _outside_guard = RemoveOnDrop(outside.clone());
        let home = root.canonicalize().unwrap();
        touch(&home, ".ssh/id_ed25519");
        touch(&home, "Documents/report.pdf");
        let list = |path: &str| list_directory_in(path, &home, Vec::new(), ListingCaps::DEFAULT);
        let existing_outside = outside.canonicalize().unwrap();
        let missing_outside = existing_outside.join("missing");
        for path in [
            existing_outside.to_str().unwrap(),
            missing_outside.to_str().unwrap(),
            "/",
            "missing-inside-home",
            ".ssh",
            "Documents/../.ssh",
        ] {
            let listing = list(path);
            assert_eq!(
                listing.error.as_deref(),
                Some(LISTING_NOT_AVAILABLE),
                "{path}"
            );
            assert!(listing.entries.is_empty());
            assert_eq!(
                listing.current_path, path,
                "only the request is echoed back"
            );
        }
        assert_eq!(
            list("Documents/report.pdf").error.as_deref(),
            Some(LISTING_NOT_A_FOLDER)
        );
        let documents = list("Documents");
        assert_eq!(documents.error, None);
        assert!(!documents.truncated);
    }

    #[test]
    fn listings_are_capped_and_flag_truncation() {
        let root = scratch_dir("listing-cap");
        let _guard = RemoveOnDrop(root.clone());
        let home = root.canonicalize().unwrap();
        for index in 0..12 {
            touch(&home, &format!("big/file-{index:02}.txt"));
        }
        let caps = |entries, scan, bytes| ListingCaps {
            entries,
            scan,
            bytes,
        };
        let by_entries = list_directory_in("big", &home, Vec::new(), caps(5, 100, usize::MAX));
        assert_eq!(by_entries.entries.len(), 5);
        assert!(by_entries.truncated);
        let by_scan = list_directory_in("big", &home, Vec::new(), caps(100, 3, usize::MAX));
        assert_eq!(by_scan.entries.len(), 3);
        assert!(by_scan.truncated);
        let by_bytes = list_directory_in("big", &home, Vec::new(), caps(100, 100, 1));
        assert!(by_bytes.entries.is_empty());
        assert!(by_bytes.truncated);
        let complete = list_directory_in("big", &home, Vec::new(), caps(12, 12, usize::MAX));
        assert_eq!(complete.entries.len(), 12);
        assert!(!complete.truncated);
        // The flag is optional on the wire: absent when false, readable by old parsers.
        let wire = serde_json::to_value(&complete).unwrap();
        assert!(wire.get("truncated").is_none());
        let wire = serde_json::to_value(&by_entries).unwrap();
        assert_eq!(wire["truncated"], true);
        let mut old = wire.clone();
        old.as_object_mut().unwrap().remove("truncated");
        let parsed: DirListPayload = serde_json::from_value(old).unwrap();
        assert!(!parsed.truncated);
        assert_eq!(MAX_DIR_ENTRIES, 10_000);
    }

    #[test]
    fn directory_control_accepts_the_full_listing_limit() {
        let entry = DirEntry {
            name: "sample".into(),
            path: "/Users/example/sample".into(),
            is_dir: false,
            size_bytes: 42,
        };
        let mut listing = DirListPayload {
            request_id: None,
            folder_transfer: None,
            current_path: "/Users/example".into(),
            parent_path: None,
            entries: vec![entry.clone(); MAX_DIR_ENTRIES],
            shortcuts: Vec::new(),
            error: None,
            truncated: false,
        };
        let encode = crate::control::ControlMessage::dir_list;
        let message = encode(&listing);
        assert_eq!(message.parse_dir_list().unwrap(), listing);
        let mut parts = directory_parts(&message.payload);
        let first = parts.next().unwrap();
        let second = parts.next().unwrap();
        let mut receiver = DirectoryParts::default();
        assert!(receiver.receive(&second.payload).is_err());
        assert!(receiver.receive(&first.payload).unwrap().is_none());
        assert!(receiver.receive(&second.payload).unwrap().is_none());
        let mut assembled = None;
        for part in parts {
            assembled = receiver.receive(&part.payload).unwrap();
        }
        assert_eq!(assembled.unwrap(), message.payload);
        listing.entries.push(entry);
        assert!(encode(&listing).parse_dir_list().is_err());
    }

    #[test]
    fn writes_are_denied_for_powershell_profiles_and_desktop_launchers() {
        let root = scratch_dir("deny-launchers");
        let _guard = RemoveOnDrop(root.clone());
        let home = root.canonicalize().unwrap();
        for relative in [
            "Documents/WindowsPowerShell/Microsoft.PowerShell_profile.ps1",
            "Documents/PowerShell/profile.ps1",
            "Documents/PowerShell/Modules/Evil/Evil.psm1",
            "OneDrive/Documents/WindowsPowerShell/profile.ps1",
            "OneDrive - Contoso/Documents/PowerShell/profile.ps1",
            "Desktop/launcher.desktop",
            "Desktop/LAUNCHER.DESKTOP",
            ".local/share/applications/evil.desktop",
            ".config/autostart/evil.desktop",
        ] {
            let path = touch(&home, relative);
            assert!(
                validate_remote_access(&path, &home, RemoteAccess::Write).is_err(),
                "{relative} must not be writable"
            );
        }
        assert!(
            resolve_safe_path_for("Documents/PowerShell", &home, RemoteAccess::Write).is_err(),
            "the profile folder must not accept uploads"
        );
        // Reading them stays allowed, and ordinary neighbours stay writable.
        assert!(
            resolve_safe_path_for(
                "Documents/PowerShell/profile.ps1",
                &home,
                RemoteAccess::Read
            )
            .is_ok()
        );
        for relative in [
            "Documents/report.ps1",
            "Documents/PowerShell notes.txt",
            "Desktop/notes.txt",
            "Desktop/project/app.desktop",
            "Downloads/app.desktop",
        ] {
            let path = touch(&home, relative);
            assert!(
                validate_remote_access(&path, &home, RemoteAccess::Write).is_ok(),
                "{relative} must stay writable"
            );
        }
    }

    #[cfg(windows)]
    #[test]
    fn windows_downloads_refuse_a_symlinked_leaf() {
        let root = scratch_dir("windows-reparse");
        let _guard = RemoveOnDrop(root.clone());
        let target = root.join("target.txt");
        fs::write(&target, b"secret").unwrap();
        assert!(open_regular_download(&target).is_ok());
        let link = root.join("link.txt");
        if std::os::windows::fs::symlink_file(&target, &link).is_err() {
            eprintln!("symlink creation needs Developer Mode or elevation; skipping");
            return;
        }
        assert!(open_regular_download(&link).is_err());
    }

    #[test]
    fn resolve_safe_path_accepts_relative_and_absolute_paths_inside_home() {
        let scratch = scratch_dir("resolve");
        let _guard = RemoveOnDrop(scratch.clone());
        let home = scratch.canonicalize().expect("canonical home");
        fs::create_dir_all(home.join("sub")).unwrap();
        fs::write(home.join("sub/file.txt"), b"data").unwrap();

        // Relative paths resolve against home.
        assert_eq!(
            resolve_safe_path("sub/file.txt", &home).unwrap(),
            home.join("sub/file.txt")
        );
        assert_eq!(resolve_safe_path("sub", &home).unwrap(), home.join("sub"));
        // The empty path is home itself (list_directory's default target).
        assert_eq!(resolve_safe_path("", &home).unwrap(), home);
        // Dot components are harmless.
        assert_eq!(
            resolve_safe_path("sub/./file.txt", &home).unwrap(),
            home.join("sub/file.txt")
        );
        // Absolute paths inside home are canonicalized and accepted.
        assert_eq!(
            resolve_safe_path(home.join("sub/file.txt").to_str().unwrap(), &home).unwrap(),
            home.join("sub/file.txt")
        );
    }

    #[test]
    fn resolve_safe_path_rejects_parent_components_even_when_they_stay_inside_home() {
        let scratch = scratch_dir("traversal");
        let _guard = RemoveOnDrop(scratch.clone());
        let home = scratch.canonicalize().unwrap();
        fs::create_dir_all(home.join("a/b")).unwrap();

        // "a/../b" would land inside home, but any `..` is denied outright.
        assert_transport_error(resolve_safe_path("a/../b", &home), "path traversal denied");
        assert_transport_error(
            resolve_safe_path("../../etc", &home),
            "path traversal denied",
        );
    }

    #[test]
    fn resolve_safe_path_rejects_absolute_paths_outside_home() {
        let home_scratch = scratch_dir("inside");
        let _home_guard = RemoveOnDrop(home_scratch.clone());
        let outside_scratch = scratch_dir("outside");
        let _outside_guard = RemoveOnDrop(outside_scratch.clone());
        let home = home_scratch.canonicalize().unwrap();
        fs::write(outside_scratch.join("secret.txt"), b"x").unwrap();
        let outside = outside_scratch.join("secret.txt").canonicalize().unwrap();

        assert_transport_error(
            resolve_safe_path(outside.to_str().unwrap(), &home),
            "path outside home directory",
        );
    }

    #[test]
    fn resolve_safe_path_errors_on_missing_targets() {
        let scratch = scratch_dir("missing");
        let _guard = RemoveOnDrop(scratch.clone());
        let home = scratch.canonicalize().unwrap();

        // canonicalize() fails on nonexistent paths (relative or absolute).
        assert!(matches!(
            resolve_safe_path("missing/file.txt", &home),
            Err(LuminaError::Io(_))
        ));
        assert!(matches!(
            resolve_safe_path(home.join("missing.txt").to_str().unwrap(), &home),
            Err(LuminaError::Io(_))
        ));
    }

    #[cfg(unix)]
    #[test]
    fn resolve_safe_path_judges_symlinks_by_canonical_target() {
        use std::os::unix::fs::symlink;

        let home_scratch = scratch_dir("symlink-home");
        let _home_guard = RemoveOnDrop(home_scratch.clone());
        let outside_scratch = scratch_dir("symlink-outside");
        let _outside_guard = RemoveOnDrop(outside_scratch.clone());
        let home = home_scratch.canonicalize().unwrap();
        let outside = outside_scratch.canonicalize().unwrap();

        fs::write(home.join("target.txt"), b"inside").unwrap();
        fs::write(outside.join("secret.txt"), b"outside").unwrap();
        symlink("target.txt", home.join("link.txt")).unwrap();
        symlink(outside.join("secret.txt"), home.join("escape.txt")).unwrap();

        // A symlink whose target lives under home resolves to that target.
        assert_eq!(
            resolve_safe_path("link.txt", &home).unwrap(),
            home.join("target.txt")
        );
        // A symlink escaping home is rejected after canonicalization.
        assert_transport_error(
            resolve_safe_path("escape.txt", &home),
            "path outside home directory",
        );
    }

    /// `open_download_file` resolves against the *real* user home, so scratch
    /// files live in a hidden directory there and are removed on drop.
    fn home_scratch(label: &str) -> Option<(PathBuf, RemoveOnDrop)> {
        home_directory().map(|home| {
            let dir = home.join(format!(
                "Lumina-file-browser-test-{label}-{}",
                std::process::id()
            ));
            fs::create_dir_all(&dir).expect("create home scratch dir");
            let guard = RemoveOnDrop(dir.clone());
            (dir, guard)
        })
    }

    #[test]
    fn open_download_file_returns_readable_handle_name_and_size() {
        let Some((dir, _guard)) = home_scratch("open") else {
            eprintln!("no home directory; skipping");
            return;
        };
        fs::write(dir.join("notes.txt"), b"hello download").unwrap();

        // Absolute path under the real home.
        let (mut file, name, size) =
            open_download_file(dir.join("notes.txt").to_str().unwrap()).expect("open download");
        assert_eq!(name, "notes.txt");
        assert_eq!(size, b"hello download".len() as u64);
        let mut contents = String::new();
        file.read_to_string(&mut contents).unwrap();
        assert_eq!(contents, "hello download");

        // Relative paths resolve against the real home too.
        let relative = dir
            .strip_prefix(home_directory().unwrap())
            .unwrap()
            .join("notes.txt");
        let (_, name, _) = open_download_file(relative.to_str().unwrap()).expect("relative open");
        assert_eq!(name, "notes.txt");
    }

    #[test]
    fn open_download_file_rejects_directories() {
        let Some((dir, _guard)) = home_scratch("dir") else {
            eprintln!("no home directory; skipping");
            return;
        };
        assert_transport_error(
            open_download_file(dir.to_str().unwrap()),
            "only regular files",
        );
    }

    #[test]
    fn open_download_file_rejects_traversal_and_missing_paths() {
        let Some((_dir, _guard)) = home_scratch("reject") else {
            eprintln!("no home directory; skipping");
            return;
        };
        assert_transport_error(
            open_download_file("../../../etc/passwd"),
            "path traversal denied",
        );
        assert!(matches!(
            open_download_file("no/such/file.txt"),
            Err(LuminaError::Io(_))
        ));
    }

    #[cfg(unix)]
    #[test]
    fn open_download_file_follows_home_symlinks_and_rejects_escapes() {
        use std::os::unix::fs::symlink;

        let Some((dir, _guard)) = home_scratch("symlink") else {
            eprintln!("no home directory; skipping");
            return;
        };
        let outside_dir = scratch_dir("symlink-open-outside");
        let _outside_guard = RemoveOnDrop(outside_dir.clone());
        fs::write(dir.join("target.txt"), b"via link").unwrap();
        fs::write(outside_dir.join("secret.txt"), b"outside").unwrap();
        symlink("target.txt", dir.join("link.txt")).unwrap();
        symlink(outside_dir.join("secret.txt"), dir.join("escape.txt")).unwrap();

        // Downloading through an in-home symlink yields the target's name,
        // size, and readable contents.
        let (mut file, name, size) = open_download_file(dir.join("link.txt").to_str().unwrap())
            .expect("symlink under home downloads");
        assert_eq!(name, "target.txt");
        assert_eq!(size, b"via link".len() as u64);
        let mut contents = String::new();
        file.read_to_string(&mut contents).unwrap();
        assert_eq!(contents, "via link");

        // A symlink pointing out of home is refused.
        assert_transport_error(
            open_download_file(dir.join("escape.txt").to_str().unwrap()),
            "path outside home directory",
        );
    }
    #[test]
    fn upload_policy_checks_the_final_sanitized_leaf() {
        let Some((dir, _guard)) = home_scratch("upload-policy") else {
            return;
        };
        for name in [".bashrc", ".profile", "../.ssh", "Startup", "Library"] {
            assert!(validate_upload_destination(&dir, name).is_err(), "{name}");
            assert!(
                !dir.join(crate::file_transfer::sanitize_file_name(name))
                    .exists()
            );
        }
        assert!(validate_upload_destination(&dir, "ação 😀.txt").is_ok());
    }

    #[cfg(unix)]
    #[test]
    fn download_special_files_do_not_block_or_follow_replaced_links() {
        use std::os::unix::fs::symlink;
        let Some((dir, _guard)) = home_scratch("special") else {
            return;
        };
        let fifo = dir.join("pipe");
        assert!(
            std::process::Command::new("mkfifo")
                .arg(&fifo)
                .status()
                .unwrap()
                .success()
        );
        // There is deliberately no writer: a blocking open would hang this test.
        assert!(open_download_file(fifo.to_str().unwrap()).is_err());
        let canonical_leaf = dir.join("formerly-regular.txt");
        fs::write(&canonical_leaf, "old").unwrap();
        let checked =
            resolve_safe_path(canonical_leaf.to_str().unwrap(), &home_directory().unwrap())
                .unwrap();
        fs::remove_file(&canonical_leaf).unwrap();
        symlink("pipe", &canonical_leaf).unwrap();
        assert!(open_regular_download(&checked).is_err());
        // A replaced ancestor cannot redirect the descriptor walk either.
        let original = dir.join("original");
        fs::create_dir(&original).unwrap();
        fs::write(original.join("data.txt"), "data").unwrap();
        let checked = original.join("data.txt");
        fs::rename(&original, dir.join("moved")).unwrap();
        symlink("moved", &original).unwrap();
        assert!(open_regular_download(&checked).is_err());
    }
}
