//! Wrapping key for the encrypted device trust store.
//!
//! The key lives in the OS secret store when one is reachable (macOS login
//! Keychain; Linux Secret Service, i.e. the login keyring). Otherwise it is a
//! 0600 file in a 0700 directory *separate from the trust store*
//! (`$XDG_DATA_HOME/lumina/trust-keys` by default), and the host says so in
//! its log. The store header names which source holds the key, so a reader
//! never guesses and an unavailable keyring is reported instead of silently
//! replaced.
//!
//! `LUMINA_TRUST_KEY_STORE=file` forces the file store (headless hosts, CI,
//! or development builds whose changing code signature would make the
//! Keychain prompt on every rebuild). `LUMINA_TRUST_KEY_DIR` overrides the
//! file directory.

use std::collections::HashMap;
use std::fs::{self, OpenOptions};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::OnceLock;
use std::time::Duration;

use anyhow::{Result, anyhow, bail};
use parking_lot::Mutex;

pub(crate) const KEY_LEN: usize = 32;
/// OS secret stores can block on a desktop unlock prompt; never wait forever.
const OS_STORE_TIMEOUT: Duration = Duration::from_secs(20);

#[derive(Debug)]
struct OsAnchorUnavailable(anyhow::Error);

impl std::fmt::Display for OsAnchorUnavailable {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(
            formatter,
            "device trust revision is unavailable ({}); unlock it and retry",
            self.0
        )
    }
}

impl std::error::Error for OsAnchorUnavailable {}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub(crate) enum KeySource {
    Keychain,
    SecretService,
    File,
}

impl KeySource {
    pub(crate) fn tag(self) -> &'static str {
        match self {
            Self::Keychain => "keychain",
            Self::SecretService => "secret-service",
            Self::File => "file",
        }
    }

    pub(crate) fn from_tag(tag: &str) -> Option<Self> {
        match tag {
            "keychain" => Some(Self::Keychain),
            "secret-service" => Some(Self::SecretService),
            "file" => Some(Self::File),
            _ => None,
        }
    }

    pub(crate) fn describe(self) -> &'static str {
        match self {
            Self::Keychain => "the macOS login Keychain",
            Self::SecretService => "the Secret Service login keyring",
            Self::File => "a private key file",
        }
    }
}

#[derive(Clone)]
pub(crate) struct WrappingKey {
    pub(crate) source: KeySource,
    pub(crate) id: String,
    bytes: [u8; KEY_LEN],
}

impl WrappingKey {
    pub(crate) fn bytes(&self) -> &[u8; KEY_LEN] {
        &self.bytes
    }
}

impl std::fmt::Debug for WrappingKey {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter
            .debug_struct("WrappingKey")
            .field("source", &self.source)
            .field("id", &self.id)
            .field("bytes", &"<redacted>")
            .finish()
    }
}

/// Where wrapping keys are created and looked up.
#[derive(Debug, Clone)]
pub(crate) struct KeyStores {
    /// Try the OS secret store before the file fallback.
    pub(crate) prefer_os: bool,
    /// Directory for file-held keys (never the trust store's own directory
    /// in production).
    pub(crate) file_dir: PathBuf,
}

/// The default directory for file-held keys: platform data dir, not the
/// config dir that holds the trust store and identity.
pub(crate) fn default_key_dir() -> PathBuf {
    dirs::data_local_dir()
        .or_else(dirs::home_dir)
        .unwrap_or_else(std::env::temp_dir)
        .join("lumina")
        .join("trust-keys")
}

impl KeyStores {
    /// The production configuration for a store at `store_path`. Unit tests
    /// stay off the real OS keyring and out of the user's data directory by
    /// keeping file keys next to their scratch store.
    pub(crate) fn for_store(_store_path: &Path) -> Self {
        #[cfg(test)]
        if cfg!(test) {
            return Self {
                prefer_os: OS_ANCHOR_FAULT.with(|fault| fault.get().is_some()),
                file_dir: _store_path
                    .parent()
                    .unwrap_or_else(|| Path::new("."))
                    .join("trust-keys"),
            };
        }
        let forced_file = std::env::var("LUMINA_TRUST_KEY_STORE")
            .is_ok_and(|value| value.eq_ignore_ascii_case("file"));
        Self {
            prefer_os: !forced_file,
            file_dir: std::env::var_os("LUMINA_TRUST_KEY_DIR")
                .map(PathBuf::from)
                .unwrap_or_else(default_key_dir),
        }
    }

    /// Create and persist a new wrapping key.
    pub(crate) fn create(&self) -> Result<WrappingKey> {
        let bytes = lumina_crypto::vault::generate_key()?;
        let id: String = lumina_crypto::vault::generate_key()?[..16]
            .iter()
            .map(|byte| format!("{byte:02x}"))
            .collect();
        match (self.prefer_os, os::SOURCE) {
            (true, Some(source)) => match store_in_os(&id, &bytes) {
                Ok(()) => {
                    tracing::info!("device trust key stored in {}", source.describe());
                    return Ok(self.remember(source, id, bytes));
                }
                Err(error) => tracing::warn!(
                    "{} is unavailable ({error:#}); storing the device trust key in a private \
                     0600 file in {} instead",
                    source.describe(),
                    self.file_dir.display()
                ),
            },
            (false, _) => tracing::info!(
                "device trust key stored in a private 0600 file in {}",
                self.file_dir.display()
            ),
            (true, None) => tracing::warn!(
                "no OS secret store on this platform; storing the device trust key in a \
                 private 0600 file in {}",
                self.file_dir.display()
            ),
        }
        self.store_file(&id, &bytes)?;
        Ok(self.remember(KeySource::File, id, bytes))
    }

    /// Only for an absent primary and recovery candidate, under the store lock.
    /// An unavailable OS anchor does not prove this path has never held grants.
    /// Bind a fresh key in the independent private directory before writing the
    /// new store, so an old OS-backed copy stays refused after the OS recovers.
    pub(crate) fn prepare_fresh_store(&self, path: &Path) -> Result<(WrappingKey, Option<u64>)> {
        let mut revision = self.load_anchor(KeySource::File, path)?;
        let mut creation = self.clone();
        if let (true, Some(source)) = (self.prefer_os, os::SOURCE) {
            match self.load_anchor(source, path) {
                Ok(anchor) => revision = revision.max(anchor),
                Err(error) if error.is::<OsAnchorUnavailable>() => {
                    tracing::warn!(
                        "{} is unavailable ({error:#}); initializing the absent device trust \
                         store with a fresh private file key in {}",
                        source.describe(),
                        self.file_dir.display()
                    );
                    creation.prefer_os = false;
                }
                Err(error) => return Err(error),
            }
        }
        let key = creation.create()?;
        self.bind_store_key(path, &key)?;
        Ok((key, revision))
    }

    /// Older installations have no binding. Once an absent store is initialized,
    /// only its new key may authenticate a primary or recovery file at this path.
    pub(crate) fn check_store_binding(
        &self,
        path: &Path,
        key: Option<(KeySource, &str)>,
    ) -> Result<()> {
        let binding = match fs::read(self.binding_path(path)) {
            Ok(binding) => binding,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(()),
            Err(error) => return Err(error.into()),
        };
        if key.is_some_and(|(source, id)| binding == Self::binding_bytes(source, id)) {
            return Ok(());
        }
        bail!(
            "device trust store belongs to an older or different wrapping key. Nothing was changed: restore the current store or move it aside and pair again"
        )
    }

    pub(crate) fn bound_store_key(&self, path: &Path) -> Result<Option<WrappingKey>> {
        let bytes = match fs::read(self.binding_path(path)) {
            Ok(bytes) => bytes,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(None),
            Err(error) => return Err(error.into()),
        };
        let binding = std::str::from_utf8(&bytes)?;
        let (source, id) = binding
            .strip_prefix("lumina-trust-key:v1:")
            .and_then(|binding| binding.split_once(':'))
            .ok_or_else(|| anyhow!("device trust key binding is corrupt"))?;
        let source = KeySource::from_tag(source)
            .ok_or_else(|| anyhow!("device trust key binding names an unknown source"))?;
        self.load(source, id).map(Some)
    }

    fn binding_path(&self, path: &Path) -> PathBuf {
        self.file_dir.join(format!("{}.binding", anchor_id(path)))
    }

    fn binding_bytes(source: KeySource, id: &str) -> Vec<u8> {
        format!("lumina-trust-key:v1:{}:{id}", source.tag()).into_bytes()
    }

    fn bind_store_key(&self, path: &Path, key: &WrappingKey) -> Result<()> {
        fs::create_dir_all(&self.file_dir)?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            fs::set_permissions(&self.file_dir, fs::Permissions::from_mode(0o700))?;
        }
        let binding = self.binding_path(path);
        let staging = binding.with_extension("binding.tmp");
        let _ = fs::remove_file(&staging);
        let mut options = OpenOptions::new();
        options.write(true).create_new(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            options.mode(0o600);
        }
        let mut file = options.open(&staging)?;
        file.write_all(&Self::binding_bytes(key.source, &key.id))?;
        file.sync_all()?;
        drop(file);
        fs::rename(staging, &binding)?;
        crate::trust_store::sync_parent(&binding)?;
        Ok(())
    }

    /// Load the key a store header names. Errors explain where the key was
    /// expected; callers must fail closed and leave the store untouched.
    pub(crate) fn load(&self, source: KeySource, id: &str) -> Result<WrappingKey> {
        if !valid_id(id) {
            bail!("device trust key id is malformed");
        }
        if let Some(bytes) = cache().lock().get(&self.cache_key(source, id)) {
            return Ok(WrappingKey {
                source,
                id: id.to_owned(),
                bytes: *bytes,
            });
        }
        let bytes = match source {
            KeySource::File => {
                let path = self.file_path(id);
                fs::read(&path).map_err(|error| {
                    std::io::Error::new(
                        error.kind(),
                        format!(
                            "device trust key file {} is unavailable: {error}",
                            path.display()
                        ),
                    )
                })?
            }
            os_source if os::SOURCE == Some(os_source) => load_from_os(id)
                .map_err(|error| {
                    // An io::Error makes the store reader fail closed rather
                    // than "recovering" over a store it merely cannot unlock.
                    std::io::Error::other(format!(
                        "{} could not provide the device trust key ({error:#}); unlock it and retry",
                        os_source.describe()
                    ))
                })?
                .ok_or_else(|| {
                    std::io::Error::new(
                        std::io::ErrorKind::NotFound,
                        format!(
                            "the device trust key {id} is missing from {}",
                            os_source.describe()
                        ),
                    )
                })?,
            other => {
                return Err(std::io::Error::other(format!(
                    "the device trust key is held by {}, which this platform does not provide",
                    other.describe()
                ))
                .into())
            }
        };
        let bytes: [u8; KEY_LEN] = bytes
            .as_slice()
            .try_into()
            .map_err(|_| anyhow!("device trust key in {} is corrupt", source.describe()))?;
        Ok(self.remember(source, id.to_owned(), bytes))
    }

    pub(crate) fn file_path(&self, id: &str) -> PathBuf {
        self.file_dir.join(format!("{id}.key"))
    }

    /// The revision anchor of the store at `store_path` in `source`, if any.
    ///
    /// The anchor is the highest revision ever committed for that store. It
    /// lives with the store's wrapping key, not beside the store, so whoever
    /// can replace the store file cannot also lower it.
    pub(crate) fn load_anchor(&self, source: KeySource, store_path: &Path) -> Result<Option<u64>> {
        let id = anchor_id(store_path);
        let bytes = match source {
            KeySource::File => match fs::read(self.anchor_path(&id)) {
                Ok(bytes) => Some(bytes),
                Err(error) if error.kind() == std::io::ErrorKind::NotFound => None,
                Err(error) => return Err(error.into()),
            },
            os_source if os::SOURCE == Some(os_source) => {
                // A timed-out writer may still be committing. Do not admit the
                // old primary or discard its recovery candidate in that window.
                let _writer = lock_os_anchor_writer(&self.file_dir, &id)?;
                load_from_os(&id).map_err(OsAnchorUnavailable)?
            }
            _ => None,
        };
        bytes.map(|bytes| decode_anchor(&bytes)).transpose()
    }

    /// The anchor in any store this host could have written it to: the OS
    /// secret store (when preferred) and the file directory. Used to decide
    /// whether a store in a pre-v3 format may still be migrated.
    pub(crate) fn find_anchor(&self, store_path: &Path) -> Result<Option<u64>> {
        let mut found = self.load_anchor(KeySource::File, store_path)?;
        if let (true, Some(source)) = (self.prefer_os, os::SOURCE)
            && let Some(revision) = self.load_anchor(source, store_path)?
        {
            found = Some(found.map_or(revision, |known| known.max(revision)));
        }
        Ok(found)
    }

    /// Record `revision` as the store's anchor in `source`.
    pub(crate) fn store_anchor(
        &self,
        source: KeySource,
        store_path: &Path,
        revision: u64,
    ) -> Result<()> {
        let id = anchor_id(store_path);
        let bytes = encode_anchor(revision);
        match source {
            KeySource::File => {
                fs::create_dir_all(&self.file_dir)?;
                #[cfg(unix)]
                {
                    use std::os::unix::fs::PermissionsExt;
                    fs::set_permissions(&self.file_dir, fs::Permissions::from_mode(0o700))?;
                }
                let path = self.anchor_path(&id);
                let staging = path.with_extension("anchor.tmp");
                let _ = fs::remove_file(&staging);
                let mut options = OpenOptions::new();
                options.write(true).create_new(true);
                #[cfg(unix)]
                {
                    use std::os::unix::fs::OpenOptionsExt;
                    options.mode(0o600);
                }
                let mut file = options.open(&staging)?;
                file.write_all(&bytes)?;
                file.sync_all()?;
                drop(file);
                fs::rename(&staging, &path)?;
                crate::trust_store::sync_parent(&path)?;
                Ok(())
            }
            os_source if os::SOURCE == Some(os_source) => {
                let writer = lock_os_anchor_writer(&self.file_dir, &id)?;
                // The lock lives in the worker, so even an OS call completing
                // after our timeout cannot race a later writer and lower the
                // revision. Keep this separate from the store transaction lock.
                bounded(move || {
                    let _writer = writer;
                    write_monotonic_os_anchor(
                        revision,
                        || os::load(&id),
                        |bytes| os::store(&id, bytes),
                    )
                })
            }
            other => bail!(
                "the device trust revision cannot be kept in {}",
                other.describe()
            ),
        }
    }

    fn anchor_path(&self, id: &str) -> PathBuf {
        self.file_dir.join(format!("{id}.anchor"))
    }

    fn store_file(&self, id: &str, bytes: &[u8; KEY_LEN]) -> Result<()> {
        fs::create_dir_all(&self.file_dir)?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            fs::set_permissions(&self.file_dir, fs::Permissions::from_mode(0o700))?;
        }
        let mut options = OpenOptions::new();
        options.write(true).create_new(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            options.mode(0o600);
        }
        let path = self.file_path(id);
        let mut file = options.open(&path)?;
        file.write_all(bytes)?;
        file.sync_all()?;
        crate::trust_store::sync_parent(&path)?;
        Ok(())
    }

    fn cache_key(&self, source: KeySource, id: &str) -> (KeySource, String, Option<PathBuf>) {
        let dir = (source == KeySource::File).then(|| self.file_dir.clone());
        (source, id.to_owned(), dir)
    }

    fn remember(&self, source: KeySource, id: String, bytes: [u8; KEY_LEN]) -> WrappingKey {
        cache().lock().insert(self.cache_key(source, &id), bytes);
        WrappingKey { source, id, bytes }
    }
}

/// Serialize OS writes beyond a caller's timeout and never lower an anchor.
/// The stable lock inode is private alongside fallback keys, not in the
/// replaceable trust-store directory. Closures keep OS storage injectable.
fn lock_os_anchor_writer(directory: &Path, id: &str) -> Result<fs::File> {
    fs::create_dir_all(directory)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(directory, fs::Permissions::from_mode(0o700))?;
    }
    let mut options = OpenOptions::new();
    options.read(true).write(true).create(true).truncate(false);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let lock = options.open(directory.join(format!("{id}.writer.lock")))?;
    lock.try_lock().map_err(|error| {
        std::io::Error::other(format!(
            "device trust revision writer is unavailable: {error}"
        ))
    })?;
    Ok(lock)
}

fn write_monotonic_os_anchor(
    revision: u64,
    load: impl Fn() -> Result<Option<Vec<u8>>>,
    store: impl Fn(&[u8; KEY_LEN]) -> Result<()>,
) -> Result<()> {
    let previous = load()?.map(|bytes| decode_anchor(&bytes)).transpose()?;
    let bytes = encode_anchor(previous.unwrap_or(0).max(revision));
    store(&bytes)?;
    match load()? {
        Some(stored) if stored == bytes => Ok(()),
        _ => bail!("the stored device trust revision could not be read back"),
    }
}

type Cache = Mutex<HashMap<(KeySource, String, Option<PathBuf>), [u8; KEY_LEN]>>;

/// Wrapping keys are looked up once per process. Revision anchors remain
/// uncached so reads observe other writers and unavailable anchor storage.
fn cache() -> &'static Cache {
    static CACHE: OnceLock<Cache> = OnceLock::new();
    CACHE.get_or_init(|| Mutex::new(HashMap::new()))
}

/// Simulate a fresh process (the key must be looked up again).
#[cfg(test)]
pub(crate) fn forget_cached_keys() {
    cache().lock().clear();
}

#[cfg(test)]
#[derive(Clone, Copy)]
enum OsAnchorFault {
    Unavailable,
    #[cfg(any(target_os = "macos", target_os = "linux"))]
    Malformed,
}

#[cfg(test)]
thread_local! {
    static OS_ANCHOR_FAULT: std::cell::Cell<Option<OsAnchorFault>> = const { std::cell::Cell::new(None) };
}

/// Scoped fault at the OS-storage boundary; never touches the real keyring.
#[cfg(test)]
pub(crate) fn with_failed_os_anchor_reads<T>(operation: impl FnOnce() -> T) -> T {
    with_os_anchor_fault(OsAnchorFault::Unavailable, operation)
}

#[cfg(all(test, any(target_os = "macos", target_os = "linux")))]
pub(crate) fn with_malformed_os_anchor<T>(operation: impl FnOnce() -> T) -> T {
    with_os_anchor_fault(OsAnchorFault::Malformed, operation)
}

#[cfg(test)]
fn with_os_anchor_fault<T>(fault: OsAnchorFault, operation: impl FnOnce() -> T) -> T {
    struct Reset;
    impl Drop for Reset {
        fn drop(&mut self) {
            OS_ANCHOR_FAULT.with(|fault| fault.set(None));
        }
    }
    OS_ANCHOR_FAULT.with(|slot| slot.set(Some(fault)));
    let _reset = Reset;
    operation()
}

/// Synthetic OS key for store/anchor fault tests; never writes to the keyring.
#[cfg(all(test, any(target_os = "macos", target_os = "linux")))]
pub(crate) fn remember_test_os_key(path: &Path, id: &str, bytes: [u8; KEY_LEN]) -> KeySource {
    let source = os::SOURCE.unwrap();
    KeyStores::for_store(path).remember(source, id.to_owned(), bytes);
    source
}

const ANCHOR_MAGIC: &[u8; 4] = b"LTA1";

/// The secret-store name of a store's revision anchor: derived from the
/// store's absolute path, and distinct from every 32-hex key id.
fn anchor_id(store_path: &Path) -> String {
    let absolute = store_path
        .parent()
        .and_then(|parent| fs::canonicalize(parent).ok())
        .and_then(|parent| store_path.file_name().map(|name| parent.join(name)))
        .unwrap_or_else(|| store_path.to_owned());
    let digest = lumina_crypto::sha256(absolute.to_string_lossy().as_bytes());
    let hex: String = digest[..16]
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect();
    format!("anchor-{hex}")
}

fn encode_anchor(revision: u64) -> [u8; KEY_LEN] {
    let mut bytes = [0u8; KEY_LEN];
    bytes[..4].copy_from_slice(ANCHOR_MAGIC);
    bytes[4..12].copy_from_slice(&revision.to_le_bytes());
    bytes
}

fn decode_anchor(bytes: &[u8]) -> Result<u64> {
    if bytes.len() != KEY_LEN || &bytes[..4] != ANCHOR_MAGIC {
        bail!("the device trust revision record is corrupt");
    }
    Ok(u64::from_le_bytes(
        bytes[4..12].try_into().expect("8 bytes"),
    ))
}

pub(crate) fn valid_id(id: &str) -> bool {
    id.len() == 32 && id.bytes().all(|byte| byte.is_ascii_hexdigit())
}

fn bounded<T: Send + 'static>(operation: impl FnOnce() -> Result<T> + Send + 'static) -> Result<T> {
    let (sender, receiver) = std::sync::mpsc::channel();
    std::thread::Builder::new()
        .name("lumina-trust-key".into())
        .spawn(move || {
            let _ = sender.send(operation());
        })?;
    receiver
        .recv_timeout(OS_STORE_TIMEOUT)
        .map_err(|_| anyhow!("no answer within {} s", OS_STORE_TIMEOUT.as_secs()))?
}

fn store_in_os(id: &str, bytes: &[u8; KEY_LEN]) -> Result<()> {
    let (id, key) = (id.to_owned(), *bytes);
    bounded(move || {
        os::store(&id, &key)?;
        // Read back: some keyrings accept writes they cannot return.
        match os::load(&id)? {
            Some(stored) if stored == key => Ok(()),
            _ => bail!("the stored key could not be read back"),
        }
    })
}

fn load_from_os(id: &str) -> Result<Option<Vec<u8>>> {
    #[cfg(test)]
    if !id.starts_with("anchor-") && OS_ANCHOR_FAULT.with(|fault| fault.get().is_some()) {
        return Err(std::io::Error::other("injected OS key read failure").into());
    }
    #[cfg(test)]
    if id.starts_with("anchor-") {
        match OS_ANCHOR_FAULT.with(std::cell::Cell::get) {
            Some(OsAnchorFault::Unavailable) => {
                return Err(std::io::Error::other("injected OS anchor read failure").into());
            }
            #[cfg(any(target_os = "macos", target_os = "linux"))]
            Some(OsAnchorFault::Malformed) => return Ok(Some(b"malformed anchor".to_vec())),
            None => {}
        }
    }
    let id = id.to_owned();
    bounded(move || os::load(&id))
}

#[cfg(target_os = "macos")]
mod os {
    use super::KeySource;
    use anyhow::{Result, anyhow};
    use security_framework::passwords::{get_generic_password, set_generic_password};

    pub(super) const SOURCE: Option<KeySource> = Some(KeySource::Keychain);
    const SERVICE: &str = "dev.lumina.host.device-trust";
    /// errSecItemNotFound
    const ITEM_NOT_FOUND: i32 = -25300;

    pub(super) fn load(id: &str) -> Result<Option<Vec<u8>>> {
        match get_generic_password(SERVICE, id) {
            Ok(bytes) => Ok(Some(bytes)),
            Err(error) if error.code() == ITEM_NOT_FOUND => Ok(None),
            Err(error) => Err(anyhow!("Keychain read failed: {error}")),
        }
    }

    pub(super) fn store(id: &str, key: &[u8]) -> Result<()> {
        set_generic_password(SERVICE, id, key)
            .map_err(|error| anyhow!("Keychain write failed: {error}"))
    }
}

#[cfg(target_os = "linux")]
mod os {
    use super::KeySource;
    use anyhow::{Result, anyhow, bail};
    use secret_service::EncryptionType;
    use secret_service::blocking::SecretService;
    use std::collections::HashMap;
    use std::sync::atomic::{AtomicBool, Ordering};

    pub(super) const SOURCE: Option<KeySource> = Some(KeySource::SecretService);
    static UNLOCK_ASKED: AtomicBool = AtomicBool::new(false);

    fn attributes(id: &str) -> HashMap<&str, &str> {
        HashMap::from([
            ("application", "lumina"),
            ("purpose", "device-trust-key"),
            ("key-id", id),
        ])
    }

    fn connect() -> Result<SecretService<'static>> {
        SecretService::connect(EncryptionType::Dh)
            .map_err(|error| anyhow!("Secret Service unavailable: {error}"))
    }

    pub(super) fn load(id: &str) -> Result<Option<Vec<u8>>> {
        let service = connect()?;
        let found = service
            .search_items(attributes(id))
            .map_err(|error| anyhow!("Secret Service search failed: {error}"))?;
        let Some(item) = found.unlocked.first().or(found.locked.first()) else {
            return Ok(None);
        };
        // A locked login keyring (automatic login leaves it locked) is unlocked
        // through the desktop's own password prompt, shown once per run so a
        // caller polling for the unlock does not stack prompts; the caller bounds
        // how long the prompt may take.
        if item.is_locked().unwrap_or(false) && !UNLOCK_ASKED.swap(true, Ordering::Relaxed) {
            let _ = item.unlock();
        }
        item.ensure_unlocked()
            .map_err(|error| anyhow!("keyring is locked: {error}"))?;
        item.get_secret()
            .map(Some)
            .map_err(|error| anyhow!("Secret Service read failed: {error}"))
    }

    pub(super) fn store(id: &str, key: &[u8]) -> Result<()> {
        let service = connect()?;
        let collection = service
            .get_default_collection()
            .map_err(|error| anyhow!("no default keyring: {error}"))?;
        // Creating a new key never waits on an unlock prompt; a locked
        // keyring means the explicit file fallback.
        if collection
            .is_locked()
            .map_err(|error| anyhow!("keyring state unknown: {error}"))?
        {
            bail!("the default keyring is locked");
        }
        collection
            .create_item(
                "Lumina device trust key",
                attributes(id),
                key,
                true,
                "application/octet-stream",
            )
            .map_err(|error| anyhow!("Secret Service write failed: {error}"))?;
        Ok(())
    }
}

#[cfg(not(any(target_os = "macos", target_os = "linux")))]
mod os {
    use super::KeySource;
    use anyhow::{Result, bail};

    pub(super) const SOURCE: Option<KeySource> = None;

    pub(super) fn load(_id: &str) -> Result<Option<Vec<u8>>> {
        bail!("no OS secret store")
    }

    pub(super) fn store(_id: &str, _key: &[u8]) -> Result<()> {
        bail!("no OS secret store")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn stores(label: &str) -> (KeyStores, PathBuf) {
        let root =
            std::env::temp_dir().join(format!("lumina-trust-key-{label}-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        (
            KeyStores {
                prefer_os: false,
                file_dir: root.join("keys"),
            },
            root,
        )
    }

    #[test]
    fn file_keys_are_private_and_reloadable() {
        let (stores, root) = stores("file");
        let key = stores.create().unwrap();
        assert_eq!(key.source, KeySource::File);
        assert!(valid_id(&key.id));
        let path = stores.file_path(&key.id);
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            assert_eq!(
                fs::metadata(&path).unwrap().permissions().mode() & 0o777,
                0o600
            );
            assert_eq!(
                fs::metadata(&stores.file_dir).unwrap().permissions().mode() & 0o777,
                0o700
            );
        }
        let reloaded = stores.load(KeySource::File, &key.id).unwrap();
        assert_eq!(reloaded.bytes(), key.bytes());
        let _ = fs::remove_dir_all(root);
    }

    #[test]
    fn missing_or_foreign_keys_fail_with_their_location() {
        let (stores, root) = stores("missing");
        let id = "0123456789abcdef0123456789abcdef";
        let error = stores.load(KeySource::File, id).unwrap_err().to_string();
        assert!(
            error.contains(&stores.file_path(id).display().to_string()),
            "{error}"
        );
        assert!(stores.load(KeySource::File, "../../etc/passwd").is_err());
        if os::SOURCE != Some(KeySource::SecretService) {
            let error = stores
                .load(KeySource::SecretService, id)
                .unwrap_err()
                .to_string();
            assert!(error.contains("Secret Service"), "{error}");
        }
        let _ = fs::remove_dir_all(root);
    }

    #[test]
    fn default_file_keys_live_outside_the_config_directory() {
        let keys = default_key_dir();
        assert!(keys.ends_with("lumina/trust-keys"));
        if let Some(config) = dirs::config_dir()
            && dirs::data_local_dir() != Some(config.clone())
        {
            assert!(!keys.starts_with(config.join("lumina")));
        }
    }
}

#[cfg(test)]
mod anchor_writer_tests {
    use super::*;

    #[test]
    fn an_in_flight_os_writer_denies_reads_until_it_completes() {
        let root =
            std::env::temp_dir().join(format!("lumina-anchor-os-busy-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        let writer = lock_os_anchor_writer(&root, "anchor-fixture").unwrap();
        assert!(lock_os_anchor_writer(&root, "anchor-fixture").is_err());
        drop(writer);
        assert!(lock_os_anchor_writer(&root, "anchor-fixture").is_ok());
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn a_delayed_os_worker_cannot_lower_a_later_anchor() {
        let root =
            std::env::temp_dir().join(format!("lumina-anchor-os-order-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        let storage = root.join("fake-os-record");
        let (ready, started) = std::sync::mpsc::channel();
        let (resume, released) = std::sync::mpsc::channel();
        let worker_root = root.clone();
        let worker_storage = storage.clone();
        // Model a timed-out worker whose OS operation starts late. Its
        // eventual request is older than the independently committed record.
        let worker = std::thread::spawn(move || {
            ready.send(()).unwrap();
            released.recv().unwrap();
            let _writer = lock_os_anchor_writer(&worker_root, "anchor-fixture").unwrap();
            write_monotonic_os_anchor(
                3,
                || fs::read(&worker_storage).map(Some).map_err(Into::into),
                |bytes| fs::write(&worker_storage, bytes).map_err(Into::into),
            )
            .unwrap();
        });
        started.recv().unwrap();
        fs::create_dir_all(&root).unwrap();
        fs::write(&storage, encode_anchor(5)).unwrap();
        resume.send(()).unwrap();
        worker.join().unwrap();
        assert_eq!(decode_anchor(&fs::read(&storage).unwrap()).unwrap(), 5);
        fs::remove_dir_all(root).unwrap();
    }
}
