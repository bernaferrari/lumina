use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use anyhow::{Result, anyhow, bail};
use base64::Engine;

use crate::trust_key::{KeySource, KeyStores, WrappingKey};

use super::*;

/// Every reader capable of migrating or recovering the file must participate
/// in the same transaction as writers. Lock a stable sibling inode: locking the
/// primary file would stop protecting it as soon as atomic rename replaces it.
pub(super) fn lock_store(path: &Path) -> Result<File> {
    if let Some(parent) = path
        .parent()
        .filter(|parent| !parent.as_os_str().is_empty())
    {
        fs::create_dir_all(parent)?;
        set_private_dir(parent)?;
    }
    let mut name = path.as_os_str().to_os_string();
    name.push(".lock");
    let lock_path = PathBuf::from(name);
    let mut options = OpenOptions::new();
    options.read(true).write(true).create(true).truncate(false);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let lock = options.open(&lock_path)?;
    set_private_file(&lock_path)?;
    lock.lock()?;
    Ok(lock)
}

/// Caller holds the sibling lock for the entire read/recovery/write sequence.
pub(super) fn read_state_with_recovery_locked(
    path: &Path,
    expected_identity: &str,
    allow_unbound: bool,
) -> Result<Option<TrustState>> {
    let primary = read_json(path);
    let primary_error = match primary {
        Ok(Some((state, format))) => {
            // A structurally complete primary is the committed authority.
            // Identity disagreement is never repaired by an older temp file.
            validate_state(&state)?;
            validate_candidate_identity(&state, expected_identity, allow_unbound)?;
            if let Err(error) = enforce_revision_anchor(path, &state, format) {
                // Only a sealed, rollback-rejected primary can be superseded by
                // an already anchored staging file. Other validation/read errors
                // must remain errors, including unavailable anchor storage.
                if let StoreFormat::Sealed(source) = format {
                    let anchor = KeyStores::for_store(path).load_anchor(source, path)?;
                    if anchor.is_some_and(|revision| state.revision < revision)
                        && let Some((pending, pending_format)) = read_json(&recovery_path(path))?
                    {
                        validate_state(&pending)?;
                        validate_candidate_identity(&pending, expected_identity, allow_unbound)?;
                        if pending_format == format && Some(pending.revision) == anchor {
                            enforce_revision_anchor(path, &pending, pending_format)?;
                            fs::rename(recovery_path(path), path)?;
                            sync_parent(path)?;
                            return Ok(Some(pending));
                        }
                    }
                }
                return Err(error);
            }
            if format == StoreFormat::Legacy {
                write_state_atomic(path, &state)?;
                retire_legacy_key(path);
            }
            let _ = fs::remove_file(recovery_path(path));
            return Ok(Some(state));
        }
        Ok(None) => None,
        Err(error) => {
            // Deliberate read restrictions and storage failures must deny
            // admission rather than route around permissions via another file.
            if error
                .downcast_ref::<std::io::Error>()
                .is_some_and(|error| error.kind() != std::io::ErrorKind::NotFound)
            {
                return Err(error);
            }
            Some(error)
        }
    };
    match read_json(&recovery_path(path))? {
        Some((state, format)) => {
            validate_state(&state)?;
            validate_candidate_identity(&state, expected_identity, allow_unbound)?;
            enforce_revision_anchor(path, &state, format)?;
            write_state_atomic(path, &state)?;
            if format == StoreFormat::Legacy {
                retire_legacy_key(path);
            }
            Ok(Some(state))
        }
        None => {
            if let Some(error) = primary_error {
                return Err(error);
            }
            if path.exists() {
                bail!("device trust store is corrupt");
            }
            Ok(None)
        }
    }
}

pub(super) fn validate_candidate_identity(
    state: &TrustState,
    identity: &str,
    allow_unbound: bool,
) -> Result<()> {
    if state.host_certificate_b64 != identity
        && !(allow_unbound && state.host_certificate_b64.is_empty())
    {
        bail!("device trust store is bound to a different host identity");
    }
    Ok(())
}

/// Current on-disk format:
/// `lumina-trust:v3:<key source>:<key id>:<base64(nonce || ChaCha20-Poly1305)>`.
/// The header (everything before the payload) is the AEAD associated data,
/// so a record cannot be re-labelled to point at another key.
/// v2 (`lumina-trust:v2:` with a `.key` file beside the store) and plaintext
/// JSON are read once and transparently rewritten as v3.
pub(super) const V3_PREFIX: &str = "lumina-trust:v3:";

pub(super) struct V3Header<'a> {
    pub(super) source: KeySource,
    pub(super) id: &'a str,
    aad: &'a [u8],
    payload: &'a [u8],
}

pub(super) fn parse_v3(bytes: &[u8]) -> Option<Result<V3Header<'_>>> {
    let rest = bytes.strip_prefix(V3_PREFIX.as_bytes())?;
    let parse = || {
        let mut fields = rest.splitn(3, |byte| *byte == b':');
        let (Some(tag), Some(id), Some(payload)) = (fields.next(), fields.next(), fields.next())
        else {
            bail!("device trust store header is malformed");
        };
        let source = std::str::from_utf8(tag)
            .ok()
            .and_then(KeySource::from_tag)
            .ok_or_else(|| anyhow!("device trust store names an unknown key source"))?;
        let id = std::str::from_utf8(id)
            .ok()
            .filter(|id| crate::trust_key::valid_id(id))
            .ok_or_else(|| anyhow!("device trust store names a malformed key id"))?;
        let header_len = bytes.len() - payload.len();
        Ok(V3Header {
            source,
            id,
            aad: &bytes[..header_len],
            payload,
        })
    };
    Some(parse())
}

/// How a store file was encoded.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum StoreFormat {
    /// v3, sealed under a key held by this source.
    Sealed(KeySource),
    /// v2 or plaintext JSON: must be rewritten as v3.
    Legacy,
}

/// The highest revision each store has been seen at in this process. Seeded
/// from the anchor kept with the store's key the first time a store is read.
pub(super) fn revision_anchors()
-> &'static parking_lot::Mutex<std::collections::HashMap<PathBuf, u64>> {
    static ANCHORS: std::sync::OnceLock<
        parking_lot::Mutex<std::collections::HashMap<PathBuf, u64>>,
    > = std::sync::OnceLock::new();
    ANCHORS.get_or_init(Default::default)
}

/// Simulate a fresh process (the anchor must be looked up again).
#[cfg(test)]
pub(crate) fn forget_revision_anchors() {
    revision_anchors().lock().clear();
}

/// Rollback protection.
///
/// Every committed write records its revision as the store's anchor next to
/// the store's wrapping key (OS secret store or the separate key directory).
/// A store older than its anchor, or a v2 or plaintext store once an anchor
/// exists, is refused: replacing the file with an earlier copy, sealed under
/// the same key or not, cannot bring back a revoked device. A store without
/// any anchor (written before anchors existed, or never written) is accepted
/// once and anchored from then on.
pub(super) fn enforce_revision_anchor(
    path: &Path,
    state: &TrustState,
    format: StoreFormat,
) -> Result<()> {
    let primary = primary_path(path);
    let mut anchors = revision_anchors().lock();
    // Another process may have raised the durable anchor since our last read.
    // Never let the process cache hide an unavailable keyring or a newer write.
    let stores = KeyStores::for_store(&primary);
    let stored = match format {
        StoreFormat::Sealed(source) => stores.load_anchor(source, &primary)?,
        StoreFormat::Legacy => stores.find_anchor(&primary)?,
    };
    let known = anchors.get(&primary).copied().max(stored);
    if let Some(anchor) = known {
        if format == StoreFormat::Legacy {
            bail!(
                "device trust store {} is in an older format than the store this host last \
                 wrote; refusing it. Restore the current store, or move the file aside and pair \
                 your devices again.",
                path.display()
            );
        }
        if state.revision < anchor {
            bail!(
                "device trust store {} is older (revision {}) than the last one this host \
                 wrote (revision {anchor}); refusing a rolled-back store. Restore the current \
                 store, or move the file aside and pair your devices again.",
                path.display(),
                state.revision
            );
        }
    }
    if let StoreFormat::Sealed(source) = format {
        // Repair older releases' interrupted anchor writes as well as stores
        // from before anchors existed. A process cache is never durability.
        if stored.is_none_or(|revision| revision < state.revision) {
            stores.store_anchor(source, &primary, state.revision)?;
        }
    }
    anchors.insert(primary, known.unwrap_or(0).max(state.revision));
    Ok(())
}

/// Prepare a fresh bound key and a revision above all readable prior anchors.
pub(super) fn prepare_fresh_store(path: &Path) -> Result<(u64, WrappingKey)> {
    let primary = primary_path(path);
    let seen = revision_anchors().lock().get(&primary).copied();
    let (key, stored) = KeyStores::for_store(&primary).prepare_fresh_store(&primary)?;
    Ok((seen.max(stored).unwrap_or(0).saturating_add(1), key))
}

/// Decode only. Migration and recovery writes occur after validating the
/// complete candidate and expected host identity under the transaction lock.
pub(super) fn read_json(path: &Path) -> Result<Option<(TrustState, StoreFormat)>> {
    if !path.exists() {
        return Ok(None);
    }
    let mut bytes = Vec::new();
    File::open(path)?.read_to_end(&mut bytes)?;
    match parse_v3(&bytes) {
        Some(header) => {
            let header = header?;
            let ciphertext = base64::engine::general_purpose::STANDARD.decode(header.payload)?;
            let stores = KeyStores::for_store(&primary_path(path));
            stores.check_store_binding(&primary_path(path), Some((header.source, header.id)))?;
            let key = stores.load(header.source, header.id)?;
            let plaintext =
                lumina_crypto::vault::open_with_aad(key.bytes(), header.aad, &ciphertext).map_err(
                    |_| {
                        anyhow!(
                            "device trust store {} could not be decrypted with its key {} from {} \
                     (wrong key or damaged file). Nothing was changed: restore that key, or \
                     move the file aside and pair your devices again.",
                            path.display(),
                            header.id,
                            header.source.describe()
                        )
                    },
                )?;
            Ok(serde_json::from_slice(&plaintext)
                .ok()
                .map(|state| (state, StoreFormat::Sealed(header.source))))
        }
        _ => {
            if let Some(record) = bytes.strip_prefix(b"lumina-trust:v2:") {
                KeyStores::for_store(&primary_path(path))
                    .check_store_binding(&primary_path(path), None)?;
                let ciphertext = base64::engine::general_purpose::STANDARD.decode(record)?;
                let key = legacy_trust_key(path)?;
                let plaintext = lumina_crypto::vault::open(&key, &ciphertext)?;
                Ok(serde_json::from_slice(&plaintext)
                    .ok()
                    .map(|state| (state, StoreFormat::Legacy)))
            } else {
                KeyStores::for_store(&primary_path(path))
                    .check_store_binding(&primary_path(path), None)?;
                Ok(serde_json::from_slice(&bytes)
                    .ok()
                    .map(|state| (state, StoreFormat::Legacy)))
            }
        }
    }
}

/// Keep the key of the committed store (or of an interrupted write being
/// recovered); create one only for a new or migrating store.
pub(super) fn store_key(path: &Path) -> Result<WrappingKey> {
    let stores = KeyStores::for_store(path);
    if let Some(key) = stores.bound_store_key(path)? {
        return Ok(key);
    }
    for candidate in [path.to_owned(), recovery_path(path)] {
        let Ok(bytes) = fs::read(&candidate) else {
            continue;
        };
        if let Some(Ok(header)) = parse_v3(&bytes)
            && let Ok(key) = stores.load(header.source, header.id)
        {
            return Ok(key);
        }
    }
    stores.create()
}

pub(super) fn primary_path(path: &Path) -> PathBuf {
    if path.extension().is_some_and(|extension| extension == "tmp") {
        path.with_extension("")
    } else {
        path.to_owned()
    }
}

pub(super) fn write_state_atomic(path: &Path, state: &TrustState) -> Result<()> {
    write_state_atomic_with_key(path, state, store_key(path)?)
}

pub(super) fn write_state_atomic_with_key(
    path: &Path,
    state: &TrustState,
    key: WrappingKey,
) -> Result<()> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
        set_private_dir(parent)?;
    }
    let recovery = recovery_path(path);
    let header = format!("{V3_PREFIX}{}:{}:", key.source.tag(), key.id);
    let sealed = lumina_crypto::vault::seal_with_aad(
        key.bytes(),
        header.as_bytes(),
        &serde_json::to_vec(state)?,
    )?;
    let bytes = format!(
        "{header}{}",
        base64::engine::general_purpose::STANDARD.encode(sealed)
    )
    .into_bytes();
    let _ = fs::remove_file(&recovery);
    let mut options = OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let mut file = options.open(&recovery)?;
    file.write_all(&bytes)?;
    file.sync_all()?;
    drop(file);
    // Persist the recovery name before advancing the independent anchor. If
    // replacement then fails (or the process exits), a reader can finish this
    // exact transaction without discarding a legitimate revocation.
    sync_parent(&recovery)?;
    let primary = primary_path(path);
    KeyStores::for_store(&primary).store_anchor(key.source, &primary, state.revision)?;
    {
        let mut anchors = revision_anchors().lock();
        let entry = anchors.entry(primary).or_insert(0);
        *entry = (*entry).max(state.revision);
    }
    fs::rename(&recovery, path)?;
    set_private_file(path)?;
    sync_parent(path)?;
    Ok(())
}

/// The v2 key file kept beside the store (same directory, so it protected
/// little). Read-only: v2 stores are migrated to v3 and the file retired.
pub(super) fn legacy_key_path(path: &Path) -> PathBuf {
    primary_path(path).with_extension("key")
}

pub(super) fn legacy_trust_key(path: &Path) -> Result<Vec<u8>> {
    let key = fs::read(legacy_key_path(path))?;
    if key.len() != 32 {
        bail!("device trust encryption key is unavailable or corrupt")
    }
    Ok(key)
}

/// After a v2 store was rewritten as v3, its sibling key has no reader.
pub(super) fn retire_legacy_key(path: &Path) {
    let legacy = legacy_key_path(path);
    if legacy.exists() {
        match fs::remove_file(&legacy) {
            Ok(()) => tracing::info!(
                "device trust store migrated to the v3 format; removed {}",
                legacy.display()
            ),
            Err(error) => tracing::warn!(
                "device trust store migrated, but the old key {} could not be removed: {error}",
                legacy.display()
            ),
        }
    }
}

pub(super) fn recovery_path(path: &Path) -> PathBuf {
    PathBuf::from(format!("{}.tmp", path.display()))
}

/// Make directory-entry changes durable as well as the file contents.
/// Windows does not permit opening directories through std::fs::File.
pub(crate) fn sync_parent(path: &Path) -> Result<()> {
    #[cfg(unix)]
    if let Some(parent) = path
        .parent()
        .filter(|parent| !parent.as_os_str().is_empty())
    {
        File::open(parent)?.sync_all()?;
    }
    Ok(())
}

pub(super) fn set_private_file(path: &Path) -> Result<()> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(path, fs::Permissions::from_mode(0o600))?;
    }
    Ok(())
}

pub(super) fn set_private_dir(path: &Path) -> Result<()> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(path, fs::Permissions::from_mode(0o700))?;
    }
    Ok(())
}

pub(super) fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_millis() as u64)
        .unwrap_or(0)
}
