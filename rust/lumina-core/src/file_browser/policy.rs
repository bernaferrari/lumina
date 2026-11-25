use std::path::{Component, Path, PathBuf};

use crate::error::{LuminaError, Result};

use super::listing::home_directory;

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
pub(super) struct RemoteFilePolicy {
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
    pub(super) fn new(home: &Path) -> Self {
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

    pub(super) fn resolve(&self, requested_path: &str, access: RemoteAccess) -> Result<PathBuf> {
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
