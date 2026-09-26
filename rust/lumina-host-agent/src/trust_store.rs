//! Per-device host trust records.
//!
//! The legacy `host-password` remains accepted as a migration source, but new
//! pairing exports can create independent credentials. The store is replaced
//! atomically and binds records to the existing host certificate so a damaged
//! or unexpectedly replaced identity fails closed.
//!
//! [`LiveTrustState`] shares the current store state with admission and
//! authenticated sessions so revocations applied by the CLI (a separate
//! process editing this file) take effect on a running host.

use std::collections::BTreeMap;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU32, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use anyhow::{anyhow, bail, Result};
use base64::Engine;
use parking_lot::RwLock;
use serde::{Deserialize, Serialize};

pub const LEGACY_DEVICE_ID: &str = "legacy";
const CURRENT_SCHEMA: u32 = 1;
const MAX_RECORDS: usize = 256;
const MAX_ID_LEN: usize = 128;
const MAX_NAME_LEN: usize = 128;
const MAX_CREDENTIAL_LEN: usize = 4_096;
/// Consecutive failed reads of a CONFIGURED store tolerated before the last
/// good snapshot is treated as revoked-equivalent (deny admission and
/// sessions) instead of being retained indefinitely.
const STALE_GRACE_FAILURES: u32 = 3;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum TrustStatus {
    Active,
    Revoked,
}

#[derive(Clone, Serialize, Deserialize)]
pub struct TrustedDevice {
    pub device_id: String,
    pub display_name: String,
    /// This is a local 0600 file, like the migrated host-password file. It is
    /// never included in logs or diagnostic metadata.
    pub credential: String,
    pub scopes: Vec<String>,
    pub credential_version: u64,
    pub status: TrustStatus,
    pub created_at_ms: u64,
    pub updated_at_ms: u64,
    pub revoked_at_ms: Option<u64>,
}

impl std::fmt::Debug for TrustedDevice {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter
            .debug_struct("TrustedDevice")
            .field("device_id", &self.device_id)
            .field("display_name", &self.display_name)
            .field("credential", &"<redacted>")
            .field("scopes", &self.scopes)
            .field("credential_version", &self.credential_version)
            .field("status", &self.status)
            .field("created_at_ms", &self.created_at_ms)
            .field("updated_at_ms", &self.updated_at_ms)
            .field("revoked_at_ms", &self.revoked_at_ms)
            .finish()
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct TrustState {
    schema: u32,
    revision: u64,
    host_certificate_b64: String,
    devices: BTreeMap<String, TrustedDevice>,
}

#[derive(Debug, Clone)]
pub struct TrustedCredential {
    pub device_id: String,
    pub credential: Vec<u8>,
    pub scopes: Vec<String>,
}

pub struct DeviceTrustStore {
    path: PathBuf,
    state: TrustState,
}

impl DeviceTrustStore {
    pub fn load_or_migrate(
        path: impl Into<PathBuf>,
        host_certificate: &[u8],
        legacy_credential: Option<&str>,
    ) -> Result<Self> {
        let path = path.into();
        let identity = base64::engine::general_purpose::STANDARD.encode(host_certificate);
        let state = match read_state_with_recovery(&path)? {
            Some(mut state) => {
                validate_state(&state)?;
                if !state.host_certificate_b64.is_empty() && state.host_certificate_b64 != identity
                {
                    bail!("device trust store is bound to a different host identity")
                }
                let mut changed = state.host_certificate_b64.is_empty();
                state.host_certificate_b64 = identity;
                if state.devices.is_empty() {
                    if let Some(credential) = legacy_credential.filter(|value| !value.is_empty()) {
                        state.devices.insert(
                            LEGACY_DEVICE_ID.to_owned(),
                            legacy_device(credential.to_owned()),
                        );
                        changed = true;
                    }
                }
                if changed {
                    state.revision = state.revision.saturating_add(1);
                    write_state_atomic(&path, &state)?;
                }
                state
            }
            None => {
                let mut devices = BTreeMap::new();
                if let Some(credential) = legacy_credential.filter(|value| !value.is_empty()) {
                    devices.insert(
                        LEGACY_DEVICE_ID.to_owned(),
                        legacy_device(credential.to_owned()),
                    );
                }
                let state = TrustState {
                    schema: CURRENT_SCHEMA,
                    revision: 1,
                    host_certificate_b64: identity,
                    devices,
                };
                validate_state(&state)?;
                write_state_atomic(&path, &state)?;
                state
            }
        };
        Ok(Self { path, state })
    }

    pub fn list(&self) -> impl Iterator<Item = &TrustedDevice> {
        self.state.devices.values()
    }

    pub fn active_credentials(&self) -> Vec<TrustedCredential> {
        self.state
            .devices
            .values()
            .filter(|device| device.status == TrustStatus::Active)
            .map(|device| TrustedCredential {
                device_id: device.device_id.clone(),
                credential: device.credential.as_bytes().to_vec(),
                scopes: device.scopes.clone(),
            })
            .collect()
    }

    pub fn enroll(
        &mut self,
        device_id: &str,
        display_name: &str,
        credential: &str,
        scopes: &[String],
    ) -> Result<TrustedDevice> {
        validate_fields(device_id, display_name, credential)?;
        if scopes.is_empty() || scopes.len() > 8 {
            bail!("device trust scopes are invalid")
        }
        if self
            .state
            .devices
            .get(device_id)
            .is_some_and(|device| device.status == TrustStatus::Revoked)
        {
            bail!("device trust is revoked; explicit re-trust is required")
        }
        let now = now_ms();
        let next_version = self
            .state
            .devices
            .get(device_id)
            .map(|device| {
                if device.credential == credential {
                    device.credential_version
                } else {
                    device.credential_version.saturating_add(1)
                }
            })
            .unwrap_or(1);
        let record = self.state.devices.get(device_id).map_or_else(
            || TrustedDevice {
                device_id: device_id.to_owned(),
                display_name: display_name.to_owned(),
                credential: credential.to_owned(),
                scopes: scopes.to_vec(),
                credential_version: next_version,
                status: TrustStatus::Active,
                created_at_ms: now,
                updated_at_ms: now,
                revoked_at_ms: None,
            },
            |previous| TrustedDevice {
                device_id: device_id.to_owned(),
                display_name: display_name.to_owned(),
                credential: credential.to_owned(),
                scopes: scopes.to_vec(),
                credential_version: next_version,
                status: TrustStatus::Active,
                created_at_ms: previous.created_at_ms,
                updated_at_ms: now,
                revoked_at_ms: None,
            },
        );
        self.commit(device_id.to_owned(), Some(record.clone()))?;
        Ok(record)
    }

    pub fn revoke(&mut self, device_id: &str) -> Result<TrustedDevice> {
        let previous = self
            .state
            .devices
            .get(device_id)
            .cloned()
            .ok_or_else(|| anyhow!("device trust not found"))?;
        if previous.status == TrustStatus::Revoked {
            return Ok(previous);
        }
        let now = now_ms();
        let revoked = TrustedDevice {
            status: TrustStatus::Revoked,
            updated_at_ms: now,
            revoked_at_ms: Some(now),
            ..previous
        };
        self.commit(device_id.to_owned(), Some(revoked.clone()))?;
        Ok(revoked)
    }

    pub fn delete(&mut self, device_id: &str) -> Result<bool> {
        let existed = self.state.devices.contains_key(device_id);
        if existed {
            self.commit(device_id.to_owned(), None)?;
        }
        Ok(existed)
    }

    pub fn rotate(&mut self, device_id: &str, new_credential: &str) -> Result<TrustedDevice> {
        validate_fields(device_id, "device", new_credential)?;
        let previous = self
            .state
            .devices
            .get(device_id)
            .cloned()
            .ok_or_else(|| anyhow!("device trust not found"))?;
        if previous.status != TrustStatus::Active {
            bail!("cannot rotate revoked device trust")
        }
        let rotated = TrustedDevice {
            credential: new_credential.to_owned(),
            credential_version: previous.credential_version.saturating_add(1),
            updated_at_ms: now_ms(),
            ..previous
        };
        self.commit(device_id.to_owned(), Some(rotated.clone()))?;
        Ok(rotated)
    }

    fn commit(&mut self, device_id: String, replacement: Option<TrustedDevice>) -> Result<()> {
        let mut next = self.state.clone();
        match replacement {
            Some(record) => {
                next.devices.insert(device_id, record);
            }
            None => {
                next.devices.remove(&device_id);
            }
        }
        next.revision = next.revision.saturating_add(1);
        validate_state(&next)?;
        write_state_atomic(&self.path, &next)?;
        self.state = next;
        Ok(())
    }
}

/// Live, refreshable view of the device trust store.
///
/// The revoke/delete/rotate CLI runs as a separate process and only edits
/// the store file; this view re-reads it (skipping unchanged files by
/// modification time and size) so that:
///
/// - new connections consult the CURRENT store — handshakes from revoked
///   devices fail immediately at admission;
/// - authenticated sessions re-check [`LiveTrustState::session_revoked`] on
///   their control tick and are torn down on the next check.
///
/// Fail-closed policy for unreadable stores: admission never trusts a store
/// it cannot honor — a file that exists but cannot be read, parsed, or
/// validated fails the refresh immediately. A store that cannot even be
/// stat'ed (deleted, or a parent directory that denies search) gets a
/// bounded stale-grace instead: for the first `STALE_GRACE_FAILURES - 1`
/// consecutive failures the last good snapshot stays in effect (a transient
/// filesystem error does not disconnect every viewer), and from
/// `STALE_GRACE_FAILURES` consecutive failures on, the snapshot is treated
/// as revoked-equivalent — refresh fails AND
/// [`LiveTrustState::session_revoked`] reports every device as revoked.
/// Any successful read resets the failure count. A store that was never
/// configured (anonymous development mode) keeps the permissive behavior:
/// there is no snapshot whose loss could weaken admission.
///
/// Documented residual window: a session can outlive a revocation by at
/// most one check interval. Rotating a credential does not terminate
/// sessions authenticated with the previous credential; revoke or delete do.
pub struct LiveTrustState {
    path: PathBuf,
    host_certificate_b64: String,
    /// Synthetic development credential for anonymous (loopback-only,
    /// unconfigured store) mode. Dropped permanently once the store holds a
    /// real device so a later emptied store fails closed instead of
    /// re-enabling anonymous admission.
    anonymous_seed: Option<TrustedCredential>,
    snapshot: RwLock<LiveSnapshot>,
    /// Consecutive failed reads of a configured store; reset by any
    /// successful read. At [`STALE_GRACE_FAILURES`] the retained snapshot
    /// is treated as revoked-equivalent.
    consecutive_read_failures: AtomicU32,
}

#[derive(Clone)]
struct LiveSnapshot {
    active: Vec<TrustedCredential>,
    /// Current status of every known device; a missing id counts as revoked.
    statuses: BTreeMap<String, TrustStatus>,
    /// Whether the store has ever held a device since startup.
    ever_configured: bool,
    /// (mtime, len) of the file the snapshot was read from, to skip
    /// unchanged re-reads on the session tick.
    observed: Option<(SystemTime, u64)>,
}

impl LiveTrustState {
    /// Build the live view from the store loaded at startup. When the host
    /// runs in anonymous development mode, `anonymous_seed` carries the
    /// synthetic credential admitted by that mode.
    pub fn new(store: DeviceTrustStore, anonymous_seed: Option<TrustedCredential>) -> Self {
        let ever_configured = !store.state.devices.is_empty();
        let (active, statuses) = resolve_active(
            &store.state.devices,
            anonymous_seed.as_ref(),
            ever_configured,
        );
        Self {
            path: store.path,
            host_certificate_b64: store.state.host_certificate_b64,
            anonymous_seed,
            snapshot: RwLock::new(LiveSnapshot {
                active,
                statuses,
                ever_configured,
                observed: None,
            }),
            consecutive_read_failures: AtomicU32::new(0),
        }
    }

    /// Re-read the store file if it changed.
    ///
    /// Returns `Ok(())` when the file is unchanged or (for a store that was
    /// never configured) absent, and `Err` when the file exists but cannot
    /// be honored — admission treats that error as fail-closed — or when a
    /// configured store has been unreadable for the whole stale-grace
    /// window (see [`STALE_GRACE_FAILURES`]); sessions then treat the
    /// retained snapshot as revoked-equivalent.
    pub fn refresh(&self) -> Result<()> {
        let configured = self.snapshot.read().ever_configured;
        let Ok(metadata) = fs::metadata(&self.path) else {
            // A store that was never configured (anonymous development
            // mode) has nothing to fail closed on: stay permissive.
            if !configured {
                return Ok(());
            }
            // A configured store that cannot even be stat'ed (deleted, or a
            // parent directory denying search) gets the bounded grace
            // window before its snapshot counts as revoked-equivalent.
            return self.record_read_failure("device trust store is unreadable");
        };
        let modified = metadata.modified().unwrap_or(UNIX_EPOCH);
        let length = metadata.len();
        {
            let snapshot = self.snapshot.read();
            if let Some(observed) = snapshot.observed {
                if observed == (modified, length) {
                    self.consecutive_read_failures.store(0, Ordering::Relaxed);
                    return Ok(());
                }
            }
        }
        let fresh = read_state_with_recovery(&self.path).and_then(|state| {
            let Some(state) = state else {
                return Ok(None);
            };
            validate_state(&state)?;
            if !state.host_certificate_b64.is_empty()
                && state.host_certificate_b64 != self.host_certificate_b64
            {
                bail!("device trust store is bound to a different host identity");
            }
            Ok(Some(state))
        });
        let state = match fresh {
            Ok(state) => state,
            Err(error) => {
                // Present but unreadable/corrupt/foreign: admission fails
                // closed immediately; the counter also drives the bounded
                // session grace so the snapshot is not retained forever.
                self.consecutive_read_failures
                    .fetch_add(1, Ordering::Relaxed);
                return Err(error);
            }
        };
        let Some(state) = state else {
            // Stat'ed but gone at read time (removed mid-refresh).
            if configured {
                return self.record_read_failure("device trust store disappeared");
            }
            return Ok(());
        };
        let ever_configured = configured || !state.devices.is_empty();
        let (active, statuses) = resolve_active(
            &state.devices,
            self.anonymous_seed.as_ref(),
            ever_configured,
        );
        *self.snapshot.write() = LiveSnapshot {
            active,
            statuses,
            ever_configured,
            observed: Some((modified, length)),
        };
        self.consecutive_read_failures.store(0, Ordering::Relaxed);
        Ok(())
    }

    /// Count one failed read of a configured store. Within the grace window
    /// the last good snapshot stays in effect (`Ok`); from
    /// [`STALE_GRACE_FAILURES`] consecutive failures on, refresh fails —
    /// admission denies — and [`LiveTrustState::session_revoked`] reports
    /// every device as revoked.
    fn record_read_failure(&self, context: &str) -> Result<()> {
        let failures = self
            .consecutive_read_failures
            .fetch_add(1, Ordering::Relaxed)
            + 1;
        if failures >= STALE_GRACE_FAILURES {
            bail!("{context} for {failures} consecutive reads; treating the retained snapshot as revoked");
        }
        Ok(())
    }

    /// Active credentials offered as E2EE handshake candidates.
    pub fn active_credentials(&self) -> Vec<TrustedCredential> {
        self.snapshot.read().active.clone()
    }

    /// Whether an authenticated session's device is still trusted. Deleted
    /// or unknown device ids count as revoked, as does a configured store
    /// that stayed unreadable past the stale-grace window: deny rather than
    /// keep a snapshot of unknown freshness.
    pub fn session_revoked(&self, device_id: &str) -> bool {
        if self.consecutive_read_failures.load(Ordering::Relaxed) >= STALE_GRACE_FAILURES {
            return true;
        }
        self.snapshot
            .read()
            .statuses
            .get(device_id)
            .is_none_or(|status| *status != TrustStatus::Active)
    }
}

/// Resolve the active credential list and per-device statuses for a store
/// state. The anonymous seed applies only while the store has never been
/// configured, so a later emptied store fails closed instead of re-enabling
/// anonymous admission.
fn resolve_active(
    devices: &BTreeMap<String, TrustedDevice>,
    anonymous_seed: Option<&TrustedCredential>,
    ever_configured: bool,
) -> (Vec<TrustedCredential>, BTreeMap<String, TrustStatus>) {
    let mut statuses: BTreeMap<String, TrustStatus> = devices
        .values()
        .map(|device| (device.device_id.clone(), device.status))
        .collect();
    let active = if ever_configured {
        devices
            .values()
            .filter(|device| device.status == TrustStatus::Active)
            .map(|device| TrustedCredential {
                device_id: device.device_id.clone(),
                credential: device.credential.as_bytes().to_vec(),
                scopes: device.scopes.clone(),
            })
            .collect()
    } else if let Some(seed) = anonymous_seed {
        statuses.insert(seed.device_id.clone(), TrustStatus::Active);
        vec![seed.clone()]
    } else {
        Vec::new()
    };
    (active, statuses)
}

fn legacy_device(credential: String) -> TrustedDevice {
    let now = now_ms();
    TrustedDevice {
        device_id: LEGACY_DEVICE_ID.to_owned(),
        display_name: "Legacy pairing".to_owned(),
        credential,
        scopes: vec![
            "view".into(),
            "input".into(),
            "clipboard".into(),
            "file_transfer".into(),
        ],
        credential_version: 1,
        status: TrustStatus::Active,
        created_at_ms: now,
        updated_at_ms: now,
        revoked_at_ms: None,
    }
}

fn validate_fields(device_id: &str, display_name: &str, credential: &str) -> Result<()> {
    if device_id.is_empty()
        || device_id.len() > MAX_ID_LEN
        || device_id.chars().any(char::is_control)
    {
        bail!("device id is invalid")
    }
    if display_name.is_empty()
        || display_name.len() > MAX_NAME_LEN
        || display_name.chars().any(char::is_control)
    {
        bail!("device display name is invalid")
    }
    if credential.is_empty()
        || credential.len() > MAX_CREDENTIAL_LEN
        || credential.chars().any(char::is_control)
    {
        bail!("device credential is invalid")
    }
    Ok(())
}

fn validate_state(state: &TrustState) -> Result<()> {
    if state.schema != CURRENT_SCHEMA || state.devices.len() > MAX_RECORDS {
        bail!("device trust store schema or capacity is invalid")
    }
    for (key, record) in &state.devices {
        if key != &record.device_id {
            bail!("device trust key does not match record")
        }
        validate_fields(&record.device_id, &record.display_name, &record.credential)?;
        if record.scopes.is_empty() || record.scopes.len() > 8 || record.credential_version == 0 {
            bail!("device trust record is invalid")
        }
    }
    Ok(())
}

fn read_state_with_recovery(path: &Path) -> Result<Option<TrustState>> {
    let primary = read_json(path)?;
    let recovery_path = recovery_path(path);
    let recovery = read_json(&recovery_path)?;
    match (primary, recovery) {
        (Some(state), _) => Ok(Some(state)),
        (None, Some(state)) => {
            write_state_atomic(path, &state)?;
            Ok(Some(state))
        }
        (None, None) if path.exists() => bail!("device trust store is corrupt"),
        (None, None) => Ok(None),
    }
}

fn read_json(path: &Path) -> Result<Option<TrustState>> {
    if !path.exists() {
        return Ok(None);
    }
    let mut bytes = Vec::new();
    File::open(path)?.read_to_end(&mut bytes)?;
    Ok(serde_json::from_slice(&bytes).ok())
}

fn write_state_atomic(path: &Path, state: &TrustState) -> Result<()> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
        set_private_dir(parent)?;
    }
    let recovery = recovery_path(path);
    let bytes = serde_json::to_vec_pretty(state)?;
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
    fs::rename(&recovery, path)?;
    set_private_file(path)?;
    Ok(())
}

fn recovery_path(path: &Path) -> PathBuf {
    PathBuf::from(format!("{}.tmp", path.display()))
}

fn set_private_file(path: &Path) -> Result<()> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(path, fs::Permissions::from_mode(0o600))?;
    }
    Ok(())
}

fn set_private_dir(path: &Path) -> Result<()> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(path, fs::Permissions::from_mode(0o700))?;
    }
    Ok(())
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_millis() as u64)
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn identity() -> Vec<u8> {
        b"host-certificate".to_vec()
    }

    fn scopes() -> Vec<String> {
        vec!["view".into(), "input".into()]
    }

    #[test]
    fn legacy_password_is_migrated_without_replacing_host_identity() {
        let root = std::env::temp_dir().join(format!("lumina-trust-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        let path = root.join("device-trust.json");
        let store =
            DeviceTrustStore::load_or_migrate(&path, &identity(), Some("legacy-secret")).unwrap();
        assert_eq!(store.list().count(), 1);
        assert_eq!(store.active_credentials()[0].device_id, LEGACY_DEVICE_ID);
        let other = DeviceTrustStore::load_or_migrate(&path, b"different-host", Some("new-secret"));
        assert!(other.is_err());
        let _ = fs::remove_dir_all(root);
    }

    #[test]
    fn revocation_and_rotation_are_scoped_to_one_device() {
        let root = std::env::temp_dir().join(format!("lumina-trust-scope-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        let path = root.join("device-trust.json");
        let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        store.enroll("phone-a", "A", "old-a", &scopes()).unwrap();
        store.enroll("phone-b", "B", "old-b", &scopes()).unwrap();
        store.revoke("phone-a").unwrap();
        store.rotate("phone-b", "new-b").unwrap();

        let active = store.active_credentials();
        assert_eq!(active.len(), 1);
        assert_eq!(active[0].device_id, "phone-b");
        assert_eq!(active[0].credential, b"new-b");
        assert_eq!(
            store
                .list()
                .find(|record| record.device_id == "phone-a")
                .unwrap()
                .status,
            TrustStatus::Revoked
        );
        let _ = fs::remove_dir_all(root);
    }

    #[test]
    fn valid_recovery_file_wins_when_primary_is_interrupted() {
        let root =
            std::env::temp_dir().join(format!("lumina-trust-recovery-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir_all(&root).unwrap();
        let path = root.join("device-trust.json");
        let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        store.enroll("phone-a", "A", "secret-a", &scopes()).unwrap();
        let committed = fs::read(&path).unwrap();
        fs::write(&path, b"{bad").unwrap();
        fs::write(recovery_path(&path), committed).unwrap();
        let recovered = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        assert_eq!(recovered.active_credentials()[0].credential, b"secret-a");
        assert!(!recovery_path(&path).exists());
        let _ = fs::remove_dir_all(root);
    }

    #[test]
    fn live_view_sees_revocation_between_auth_and_next_tick() {
        let root = std::env::temp_dir().join(format!("lumina-trust-live-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir_all(&root).unwrap();
        let path = root.join("device-trust.json");
        let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        store.enroll("phone-a", "A", "secret-a", &scopes()).unwrap();
        let live = LiveTrustState::new(store, None);

        // Admission snapshot: the device is trusted.
        live.refresh().unwrap();
        assert!(!live.session_revoked("phone-a"));
        assert_eq!(live.active_credentials().len(), 1);

        // A separate CLI process revokes the device; the session's next
        // tick refreshes and must observe the revocation.
        let mut cli = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        cli.revoke("phone-a").unwrap();
        live.refresh().unwrap();
        assert!(live.session_revoked("phone-a"));
        assert!(live.active_credentials().is_empty());

        let _ = fs::remove_dir_all(root);
    }

    #[test]
    fn live_view_treats_deleted_devices_as_revoked() {
        let root =
            std::env::temp_dir().join(format!("lumina-trust-live-delete-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir_all(&root).unwrap();
        let path = root.join("device-trust.json");
        let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        store.enroll("phone-a", "A", "secret-a", &scopes()).unwrap();
        let live = LiveTrustState::new(store, None);
        live.refresh().unwrap();
        assert!(!live.session_revoked("phone-a"));

        let mut cli = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        assert!(cli.delete("phone-a").unwrap());
        live.refresh().unwrap();
        assert!(live.session_revoked("phone-a"));

        let _ = fs::remove_dir_all(root);
    }

    #[test]
    fn anonymous_seed_survives_while_store_stays_unconfigured() {
        let root =
            std::env::temp_dir().join(format!("lumina-trust-live-anon-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir_all(&root).unwrap();
        // Anonymous mode: the store file was never written (no password,
        // no devices), so refresh keeps the synthetic credential.
        let path = root.join("device-trust.json");
        let store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        let seed = TrustedCredential {
            device_id: "anonymous".to_owned(),
            credential: Vec::new(),
            scopes: scopes(),
        };
        let live = LiveTrustState::new(store, Some(seed));
        live.refresh().unwrap();
        assert!(!live.session_revoked("anonymous"));
        assert_eq!(live.active_credentials().len(), 1);

        let _ = fs::remove_dir_all(root);
    }

    #[test]
    fn configuring_the_store_retires_the_anonymous_seed_permanently() {
        let root =
            std::env::temp_dir().join(format!("lumina-trust-live-config-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir_all(&root).unwrap();
        let path = root.join("device-trust.json");
        let store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        let seed = TrustedCredential {
            device_id: "anonymous".to_owned(),
            credential: Vec::new(),
            scopes: scopes(),
        };
        let live = LiveTrustState::new(store, Some(seed));

        // Enroll a real device from a separate CLI process.
        let mut cli = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        cli.enroll("phone-a", "A", "secret-a", &scopes()).unwrap();
        live.refresh().unwrap();
        assert!(live.session_revoked("anonymous"));
        assert_eq!(live.active_credentials()[0].device_id, "phone-a");

        // Deleting the last device must NOT re-enable anonymous admission.
        let mut cli = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        assert!(cli.delete("phone-a").unwrap());
        live.refresh().unwrap();
        assert!(live.session_revoked("anonymous"));
        assert!(live.active_credentials().is_empty());

        let _ = fs::remove_dir_all(root);
    }

    #[test]
    fn unreadable_store_keeps_last_good_snapshot_for_sessions() {
        let root =
            std::env::temp_dir().join(format!("lumina-trust-live-corrupt-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir_all(&root).unwrap();
        let path = root.join("device-trust.json");
        let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        store.enroll("phone-a", "A", "secret-a", &scopes()).unwrap();
        let live = LiveTrustState::new(store, None);
        live.refresh().unwrap();
        assert!(!live.session_revoked("phone-a"));

        // A corrupt store (no recovery copy) delays revocation decisions
        // instead of disconnecting every session on a transient error.
        fs::write(&path, b"{bad").unwrap();
        assert!(live.refresh().is_err());
        assert!(!live.session_revoked("phone-a"));

        let _ = fs::remove_dir_all(root);
    }

    #[test]
    fn configured_store_missing_file_denies_after_grace() {
        let root =
            std::env::temp_dir().join(format!("lumina-trust-live-missing-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir_all(&root).unwrap();
        let path = root.join("device-trust.json");
        let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        store.enroll("phone-a", "A", "secret-a", &scopes()).unwrap();
        let live = LiveTrustState::new(store, None);
        live.refresh().unwrap();
        assert!(!live.session_revoked("phone-a"));

        // The store file disappears. The first failures keep the last good
        // snapshot (bounded grace for transient filesystem errors)...
        fs::remove_file(&path).unwrap();
        assert!(live.refresh().is_ok());
        assert!(!live.session_revoked("phone-a"));
        assert!(live.refresh().is_ok());
        assert!(!live.session_revoked("phone-a"));
        // ...and from STALE_GRACE_FAILURES consecutive failures on, the
        // snapshot counts as revoked-equivalent: refresh fails (admission
        // denies) and sessions are torn down.
        assert!(live.refresh().is_err());
        assert!(live.session_revoked("phone-a"));
        assert!(live.refresh().is_err());
        assert!(live.session_revoked("phone-a"));

        let _ = fs::remove_dir_all(root);
    }

    #[cfg(unix)]
    #[test]
    fn permission_error_denies_after_grace() {
        use std::os::unix::fs::PermissionsExt;

        let root =
            std::env::temp_dir().join(format!("lumina-trust-live-perm-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir_all(&root).unwrap();
        let path = root.join("device-trust.json");
        let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        store.enroll("phone-a", "A", "secret-a", &scopes()).unwrap();
        let live = LiveTrustState::new(store, None);
        live.refresh().unwrap();
        assert!(!live.session_revoked("phone-a"));

        // The store directory denies search: the file cannot even be
        // stat'ed. Grace applies first, then the deny.
        fs::set_permissions(&root, fs::Permissions::from_mode(0o000)).unwrap();
        assert!(live.refresh().is_ok());
        assert!(!live.session_revoked("phone-a"));
        assert!(live.refresh().is_ok());
        assert!(!live.session_revoked("phone-a"));
        assert!(live.refresh().is_err());
        assert!(live.session_revoked("phone-a"));

        fs::set_permissions(&root, fs::Permissions::from_mode(0o700)).unwrap();
        let _ = fs::remove_dir_all(root);
    }

    #[test]
    fn fresh_unconfigured_store_stays_permissive_when_file_is_missing() {
        let root = std::env::temp_dir().join(format!(
            "lumina-trust-live-anon-missing-{}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir_all(&root).unwrap();
        let path = root.join("device-trust.json");
        let store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        let seed = TrustedCredential {
            device_id: "anonymous".to_owned(),
            credential: Vec::new(),
            scopes: scopes(),
        };
        let live = LiveTrustState::new(store, Some(seed));
        live.refresh().unwrap();
        assert!(!live.session_revoked("anonymous"));

        // Never configured: even repeated failed reads stay permissive —
        // there is no snapshot whose loss could weaken admission.
        fs::remove_file(&path).unwrap();
        for _ in 0..(STALE_GRACE_FAILURES + 2) {
            assert!(live.refresh().is_ok());
        }
        assert!(!live.session_revoked("anonymous"));
        assert_eq!(live.active_credentials().len(), 1);

        let _ = fs::remove_dir_all(root);
    }

    #[test]
    fn successful_reread_recovers_after_grace_failures() {
        let root =
            std::env::temp_dir().join(format!("lumina-trust-live-recover-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir_all(&root).unwrap();
        let path = root.join("device-trust.json");
        let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        store.enroll("phone-a", "A", "secret-a", &scopes()).unwrap();
        let live = LiveTrustState::new(store, None);
        live.refresh().unwrap();

        // Burn through the grace window into deny territory...
        let committed = fs::read(&path).unwrap();
        fs::remove_file(&path).unwrap();
        for _ in 0..STALE_GRACE_FAILURES {
            let _ = live.refresh();
        }
        assert!(live.session_revoked("phone-a"));

        // ...then the store comes back readable: a single successful read
        // clears the failure count and trust decisions resume from content.
        fs::write(&path, committed).unwrap();
        live.refresh().unwrap();
        assert!(!live.session_revoked("phone-a"));
        assert_eq!(live.active_credentials().len(), 1);
        // The grace window also starts over after recovery.
        fs::remove_file(&path).unwrap();
        assert!(live.refresh().is_ok());
        assert!(!live.session_revoked("phone-a"));

        let _ = fs::remove_dir_all(root);
    }
}
