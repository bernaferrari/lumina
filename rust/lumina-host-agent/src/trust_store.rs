//! Per-device host trust records.
//!
//! Old `host-password` records remain inspectable and revocable, but cannot
//! authenticate. New pairing exports create independent credentials. The store is replaced
//! atomically and binds records to the existing host certificate so a damaged
//! or unexpectedly replaced identity fails closed.
//!
//! At rest the store is ChaCha20-Poly1305 sealed (format v3, see
//! [`V3_PREFIX`]) under a wrapping key held by the OS secret store or, as a
//! logged fallback, a 0600 key file in a separate directory
//! ([`crate::trust_key`]). Plaintext and v2 stores migrate on first read. A
//! store whose key is unavailable or wrong is reported and left untouched;
//! it is never reset.
//!
//! [`LiveTrustState`] shares the current store state with admission and
//! authenticated sessions so revocations applied by the CLI (a separate
//! process editing this file) take effect on a running host.

use std::collections::BTreeMap;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use anyhow::{anyhow, bail, Result};
use base64::Engine;
use parking_lot::{Mutex, RwLock};
use serde::{Deserialize, Serialize};

use crate::trust_key::{KeySource, KeyStores, WrappingKey};

pub const LEGACY_DEVICE_ID: &str = "legacy";
const CURRENT_SCHEMA: u32 = 1;
const MAX_RECORDS: usize = 256;
const MAX_ID_LEN: usize = 128;
const MAX_NAME_LEN: usize = 128;
const MAX_CREDENTIAL_LEN: usize = 4_096;
/// view, input, clipboard, file_transfer, app_launch, theme, system, admin,
/// tunnels — with headroom for future scopes.
const MAX_SCOPES: usize = 16;
/// How long an authenticated session may keep running on the last good
/// store snapshot once the configured store stops reading successfully:
/// within the window the snapshot stays in effect (a transient filesystem
/// error does not disconnect every viewer); past it every device counts as
/// revoked-equivalent. Admission gets NO grace at all — see
/// [`LiveTrustState::refresh`].
const TRUST_FRESHNESS_GRACE: Duration = Duration::from_secs(5);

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

#[derive(Clone)]
pub struct TrustedCredential {
    pub device_id: String,
    pub credential: Vec<u8>,
    pub scopes: Vec<String>,
}

/// Device scope required (with the host's `--allow-tunnels`) to open TCP
/// tunnels. Never part of a default pairing; see `--pairing-allow-tunnels`.
pub const TUNNELS_SCOPE: &str = "tunnels";

impl TrustedCredential {
    pub fn has_scope(&self, scope: &str) -> bool {
        self.scopes.iter().any(|granted| granted == scope)
    }
}

/// Per-stream tunnel authorization: the admitted grant must still be the
/// device's current, unrevoked grant and must still carry `tunnels`.
pub fn tunnel_open_permitted(live: &LiveTrustState, admitted: &TrustedCredential) -> bool {
    admitted.has_scope(TUNNELS_SCOPE) && live.grant_current(admitted)
}

impl std::fmt::Debug for TrustedCredential {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter
            .debug_struct("TrustedCredential")
            .field("device_id", &self.device_id)
            .field("credential", &"<redacted>")
            .field("scopes", &self.scopes)
            .finish()
    }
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
        // The lock belongs to this short load/migrate transaction, not to the
        // returned store. A caller may launch another CLI process afterwards.
        let _transaction = lock_store(&path)?;
        let state = match read_state_with_recovery_locked(&path, &identity, true)? {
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

    #[cfg(test)]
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
        if matches!(device_id, LEGACY_DEVICE_ID | "anonymous") {
            bail!("reserved device identity cannot be enrolled; create a new pairing")
        }
        validate_fields(device_id, display_name, credential)?;
        if scopes.is_empty() || scopes.len() > MAX_SCOPES {
            bail!("device trust scopes are invalid")
        }
        self.transaction(|state| {
            if state
                .devices
                .get(device_id)
                .is_some_and(|device| device.status == TrustStatus::Revoked)
            {
                bail!("device trust is revoked; explicit re-trust is required")
            }
            let now = now_ms();
            let previous = state.devices.get(device_id);
            let next_version = previous
                .map(|device| {
                    if device.credential == credential {
                        device.credential_version
                    } else {
                        device.credential_version.saturating_add(1)
                    }
                })
                .unwrap_or(1);
            let record = TrustedDevice {
                device_id: device_id.to_owned(),
                display_name: display_name.to_owned(),
                credential: credential.to_owned(),
                scopes: scopes.to_vec(),
                credential_version: next_version,
                status: TrustStatus::Active,
                created_at_ms: previous.map_or(now, |device| device.created_at_ms),
                updated_at_ms: now,
                revoked_at_ms: None,
            };
            state.devices.insert(device_id.to_owned(), record.clone());
            Ok((record, true))
        })
    }

    pub fn revoke(&mut self, device_id: &str) -> Result<TrustedDevice> {
        self.transaction(|state| {
            let previous = state
                .devices
                .get(device_id)
                .cloned()
                .ok_or_else(|| anyhow!("device trust not found"))?;
            if previous.status == TrustStatus::Revoked {
                return Ok((previous, false));
            }
            let now = now_ms();
            let revoked = TrustedDevice {
                status: TrustStatus::Revoked,
                updated_at_ms: now,
                revoked_at_ms: Some(now),
                ..previous
            };
            state.devices.insert(device_id.to_owned(), revoked.clone());
            Ok((revoked, true))
        })
    }

    pub fn delete(&mut self, device_id: &str) -> Result<bool> {
        self.transaction(|state| {
            let existed = state.devices.remove(device_id).is_some();
            Ok((existed, existed))
        })
    }

    pub fn rotate(&mut self, device_id: &str, new_credential: &str) -> Result<TrustedDevice> {
        validate_fields(device_id, "device", new_credential)?;
        self.transaction(|state| {
            let previous = state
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
            state.devices.insert(device_id.to_owned(), rotated.clone());
            Ok((rotated, true))
        })
    }

    /// Serialize read/modify/replace across both store instances and processes.
    /// Never derive a write from `self.state`: a separate CLI may have revoked
    /// a device or enrolled another grant since this instance was opened.
    fn transaction<T>(
        &mut self,
        operation: impl FnOnce(&mut TrustState) -> Result<(T, bool)>,
    ) -> Result<T> {
        let _transaction = lock_store(&self.path)?;
        let fresh =
            read_state_with_recovery_locked(&self.path, &self.state.host_certificate_b64, false)?
                .ok_or_else(|| anyhow!("device trust store is unavailable"))?;
        validate_state(&fresh)?;
        if fresh.host_certificate_b64 != self.state.host_certificate_b64 {
            bail!("device trust store is bound to a different host identity")
        }
        self.state = fresh;
        let mut next = self.state.clone();
        let (result, changed) = operation(&mut next)?;
        if changed {
            next.revision = next.revision.saturating_add(1);
            validate_state(&next)?;
            write_state_atomic(&self.path, &next)?;
            self.state = next;
        }
        Ok(result)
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
/// Split fail-closed policy for a store that cannot be read:
///
/// - **Admission** requires a CURRENT successful read. Any read failure of
///   a configured store — unreadable, unparseable, foreign host identity,
///   deleted, or not even stat'able — makes
///   [`LiveTrustState::refresh`] fail immediately ("device trust store is
///   unreadable", or the underlying cause): no session is ever admitted on
///   credentials of unknown freshness.
/// - **Existing sessions** keep a bounded, monotonic grace instead:
///   [`LiveTrustState::refresh`] stamps `last_successful_read` on every
///   successful read and nothing on failure, and a session survives only
///   while `now - last_successful_read <= TRUST_FRESHNESS_GRACE`. Past the
///   deadline every device counts as revoked-equivalent, so a store that
///   stays unreadable terminates its sessions within one grace window —
///   and a single recovered read re-stamps the deadline from scratch.
///   Unlike a consecutive-failure counter, the deadline cannot be held
///   open by unrelated sessions' reads and it keeps running down between
///   checks.
/// - A store that was never configured (anonymous development mode) keeps
///   the permissive behavior: there is no snapshot whose loss could weaken
///   admission.
///
/// Documented residual window: a session can outlive a revocation by at
/// most one check interval. Revocation, deletion, credential rotation and
/// permission changes retire sessions admitted with the previous grant.
pub struct LiveTrustState {
    path: PathBuf,
    host_certificate_b64: String,
    /// Synthetic development credential for anonymous (loopback-only,
    /// unconfigured store) mode. Dropped permanently once the store holds a
    /// real device so a later emptied store fails closed instead of
    /// re-enabling anonymous admission.
    anonymous_seed: Option<TrustedCredential>,
    snapshot: RwLock<LiveSnapshot>,
    /// Wall clock of the last successful store read. Failures stamp
    /// nothing; successes re-stamp. A configured store's sessions stay
    /// trusted only while this stays within `freshness_grace` of `now`.
    last_successful_read: Mutex<Option<Instant>>,
    freshness_grace: Duration,
}

#[derive(Clone)]
struct LiveSnapshot {
    active: Vec<TrustedCredential>,
    /// Current status of every known device; a missing id counts as revoked.
    statuses: BTreeMap<String, TrustStatus>,
    /// Whether the store has ever held a device since startup.
    ever_configured: bool,
}

impl LiveTrustState {
    /// Build the live view from the store loaded at startup. When the host
    /// runs in anonymous development mode, `anonymous_seed` carries the
    /// synthetic credential admitted by that mode.
    ///
    /// The startup load counts as a successful read: the freshness clock
    /// starts stamped, so sessions of a freshly started host are within
    /// grace by construction.
    pub fn new(store: DeviceTrustStore, anonymous_seed: Option<TrustedCredential>) -> Self {
        Self::with_freshness_grace(store, anonymous_seed, TRUST_FRESHNESS_GRACE)
    }

    /// Test seam for [`Self::new`]: same view, but with an explicit session
    /// freshness grace so deadline behavior is testable in milliseconds.
    pub(crate) fn with_freshness_grace(
        store: DeviceTrustStore,
        anonymous_seed: Option<TrustedCredential>,
        grace: Duration,
    ) -> Self {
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
            }),
            last_successful_read: Mutex::new(Some(Instant::now())),
            freshness_grace: grace,
        }
    }

    /// Re-read the store file if it changed.
    ///
    /// Returns `Ok(())` when the file is unchanged or (for a store that was
    /// never configured) absent, and `Err` on ANY failed read of a
    /// configured store. Admission calls this immediately before accepting
    /// a connection and treats the error as fail-closed: no grace, ever —
    /// credentials of unknown freshness never admit a session. Sessions get
    /// the monotonic grace instead: a failure stamps nothing, so
    /// [`Self::session_revoked`] keeps the last good snapshot in effect
    /// only until `TRUST_FRESHNESS_GRACE` has elapsed since the last
    /// successful read.
    pub fn refresh(&self) -> Result<()> {
        let configured = self.snapshot.read().ever_configured;
        if fs::metadata(&self.path).is_err() {
            // A store that was never configured (anonymous development
            // mode) has nothing to fail closed on: stay permissive.
            if !configured {
                return Ok(());
            }
            // A configured store that cannot even be stat'ed (deleted, or a
            // parent directory denying search): admission denies
            // immediately; the session deadline keeps running from the
            // last good read.
            bail!("device trust store is unreadable");
        };
        // Keep publication of the live snapshot inside the read transaction,
        // too: simultaneous refreshes cannot publish an older grant after a
        // newer refresh has observed its revocation.
        let _transaction = lock_store(&self.path)?;
        let configured = self.snapshot.read().ever_configured;
        // No stat shortcut: mtime+length cannot prove readability (mode changes
        // do not update mtime), so every refresh opens and reads the store.
        // Parse/validate below is cheap for this small file. The observed
        // (mtime, length) pair is still recorded for diagnostics.
        let fresh = read_state_with_recovery_locked(&self.path, &self.host_certificate_b64, false)
            .and_then(|state| {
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
                // closed immediately; the freshness clock is left to run
                // out so the snapshot is not retained forever.
                return Err(error);
            }
        };
        let Some(state) = state else {
            // Stat'ed but gone at read time (removed mid-refresh): same
            // split policy as an unstat'able configured store.
            if configured {
                bail!("device trust store is unreadable");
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
        };
        self.stamp_successful_read();
        Ok(())
    }

    fn stamp_successful_read(&self) {
        *self.last_successful_read.lock() = Some(Instant::now());
    }

    /// Active credentials offered as E2EE handshake candidates.
    pub fn active_credentials(&self) -> Vec<TrustedCredential> {
        self.snapshot.read().active.clone()
    }

    /// Existing sessions retain the exact grant they proved. Read failures
    /// preserve that snapshot only for the same bounded freshness grace;
    /// successful rotation or scope changes never inherit an old session.
    pub fn grant_current(&self, admitted: &TrustedCredential) -> bool {
        !self.session_revoked(&admitted.device_id)
            && self.snapshot.read().active.iter().any(|current| {
                current.device_id == admitted.device_id
                    && current.credential == admitted.credential
                    && current.scopes == admitted.scopes
            })
    }

    /// Whether an authenticated session's device is still trusted. Deleted
    /// or unknown device ids count as revoked, as does a configured store
    /// whose last successful read is older than the freshness grace: deny
    /// rather than keep a snapshot of unknown freshness. A store that was
    /// never configured has no snapshot to doubt and stays permissive.
    pub fn session_revoked(&self, device_id: &str) -> bool {
        if self.snapshot.read().ever_configured {
            let within_grace = self
                .last_successful_read
                .lock()
                .is_some_and(|last| last.elapsed() <= self.freshness_grace);
            if !within_grace {
                return true;
            }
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
        let retired = devices
            .get(LEGACY_DEVICE_ID)
            .map(|device| device.credential.as_str());
        devices
            .values()
            .filter(|device| {
                let endpoint_owned = device.device_id != LEGACY_DEVICE_ID
                    && device.device_id != "anonymous"
                    && retired != Some(device.credential.as_str());
                if !endpoint_owned {
                    // Retained migration metadata does not grant a running
                    // session, even after revocation or a renamed record.
                    statuses.insert(device.device_id.clone(), TrustStatus::Revoked);
                }
                device.status == TrustStatus::Active && endpoint_owned
            })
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

/// Minimum random key material in an operator-supplied credential. Matches
/// the 32 bytes [`crate::pairing_cli::generate_device_credential`] produces.
pub(crate) const MIN_SUPPLIED_CREDENTIAL_BYTES: usize = 32;

/// Reject operator-supplied credentials (`--rotation-credential-file`) that
/// are not at least 32 bytes of encoded random key material. Passphrases and
/// short or repetitive strings are refused: the credential is the only
/// secret mixed into the E2EE key schedule.
pub(crate) fn validate_supplied_credential(credential: &str) -> Result<()> {
    const GUIDANCE: &str = "supply at least 32 random bytes encoded as base64 or hex \
         (for example `openssl rand -base64 32`), or omit the file to generate one";
    let material = decode_key_material(credential).ok_or_else(|| {
        anyhow!("rotation credential is not base64 or hex key material; {GUIDANCE}")
    })?;
    if material.len() < MIN_SUPPLIED_CREDENTIAL_BYTES {
        bail!(
            "rotation credential has {} bytes of key material; {GUIDANCE}",
            material.len()
        );
    }
    // 32 uniformly random bytes have ~30 distinct values; fewer than half of
    // that means a pattern ("AAAA…", "0101…"), not randomness.
    let distinct = material
        .iter()
        .collect::<std::collections::BTreeSet<_>>()
        .len();
    if distinct < MIN_SUPPLIED_CREDENTIAL_BYTES / 2 {
        bail!("rotation credential is low-entropy; {GUIDANCE}");
    }
    Ok(())
}

fn decode_key_material(credential: &str) -> Option<Vec<u8>> {
    use base64::engine::general_purpose::{STANDARD, STANDARD_NO_PAD, URL_SAFE, URL_SAFE_NO_PAD};
    let credential = credential.trim();
    if credential.len().is_multiple_of(2) && credential.bytes().all(|byte| byte.is_ascii_hexdigit())
    {
        return (0..credential.len() / 2)
            .map(|index| u8::from_str_radix(&credential[index * 2..index * 2 + 2], 16).ok())
            .collect();
    }
    [STANDARD, STANDARD_NO_PAD, URL_SAFE, URL_SAFE_NO_PAD]
        .iter()
        .find_map(|engine| engine.decode(credential).ok())
}

/// The line `--rotate-device` prints. A credential the operator supplied from
/// a private file is never echoed (it would leak into terminal scrollback and
/// logs); only a freshly generated one is shown, once.
pub(crate) fn rotation_report(
    device_id: &str,
    credential: &str,
    supplied_from: Option<&PathBuf>,
) -> String {
    match supplied_from {
        Some(path) => format!(
            "Rotated device trust for {device_id} using the credential in {}.",
            path.display()
        ),
        None => format!("Rotated device trust for {device_id}. New credential: {credential}"),
    }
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
        if record.scopes.is_empty()
            || record.scopes.len() > MAX_SCOPES
            || record.credential_version == 0
        {
            bail!("device trust record is invalid")
        }
    }
    Ok(())
}

/// Every reader capable of migrating or recovering the file must participate
/// in the same transaction as writers. Lock a stable sibling inode: locking the
/// primary file would stop protecting it as soon as atomic rename replaces it.
fn lock_store(path: &Path) -> Result<File> {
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
fn read_state_with_recovery_locked(
    path: &Path,
    expected_identity: &str,
    allow_unbound: bool,
) -> Result<Option<TrustState>> {
    let primary = read_json(path);
    let primary_error = match primary {
        Ok(Some((state, legacy))) => {
            // A structurally complete primary is the committed authority.
            // Identity disagreement is never repaired by an older temp file.
            validate_state(&state)?;
            validate_candidate_identity(&state, expected_identity, allow_unbound)?;
            if legacy {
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
        Some((state, legacy)) => {
            validate_state(&state)?;
            validate_candidate_identity(&state, expected_identity, allow_unbound)?;
            write_state_atomic(path, &state)?;
            if legacy {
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

fn validate_candidate_identity(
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
const V3_PREFIX: &str = "lumina-trust:v3:";

struct V3Header<'a> {
    source: KeySource,
    id: &'a str,
    aad: &'a [u8],
    payload: &'a [u8],
}

fn parse_v3(bytes: &[u8]) -> Option<Result<V3Header<'_>>> {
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

/// Decode only. Migration and recovery writes occur after validating the
/// complete candidate and expected host identity under the transaction lock.
/// The flag is true for formats that must be rewritten (v2, plaintext).
fn read_json(path: &Path) -> Result<Option<(TrustState, bool)>> {
    if !path.exists() {
        return Ok(None);
    }
    let mut bytes = Vec::new();
    File::open(path)?.read_to_end(&mut bytes)?;
    if let Some(header) = parse_v3(&bytes) {
        let header = header?;
        let ciphertext = base64::engine::general_purpose::STANDARD.decode(header.payload)?;
        let key = KeyStores::for_store(&primary_path(path)).load(header.source, header.id)?;
        let plaintext = lumina_crypto::vault::open_with_aad(key.bytes(), header.aad, &ciphertext)
            .map_err(|_| {
            anyhow!(
                "device trust store {} could not be decrypted with its key {} from {} \
                     (wrong key or damaged file). Nothing was changed: restore that key, or \
                     move the file aside and pair your devices again.",
                path.display(),
                header.id,
                header.source.describe()
            )
        })?;
        Ok(serde_json::from_slice(&plaintext)
            .ok()
            .map(|state| (state, false)))
    } else if let Some(record) = bytes.strip_prefix(b"lumina-trust:v2:") {
        let ciphertext = base64::engine::general_purpose::STANDARD.decode(record)?;
        let key = legacy_trust_key(path)?;
        let plaintext = lumina_crypto::vault::open(&key, &ciphertext)?;
        Ok(serde_json::from_slice(&plaintext)
            .ok()
            .map(|state| (state, true)))
    } else {
        Ok(serde_json::from_slice(&bytes)
            .ok()
            .map(|state| (state, true)))
    }
}

/// Keep the key of the committed store (or of an interrupted write being
/// recovered); create one only for a new or migrating store.
fn store_key(path: &Path) -> Result<WrappingKey> {
    let stores = KeyStores::for_store(path);
    for candidate in [path.to_owned(), recovery_path(path)] {
        let Ok(bytes) = fs::read(&candidate) else {
            continue;
        };
        if let Some(Ok(header)) = parse_v3(&bytes) {
            if let Ok(key) = stores.load(header.source, header.id) {
                return Ok(key);
            }
        }
    }
    stores.create()
}

fn primary_path(path: &Path) -> PathBuf {
    if path.extension().is_some_and(|extension| extension == "tmp") {
        path.with_extension("")
    } else {
        path.to_owned()
    }
}

fn write_state_atomic(path: &Path, state: &TrustState) -> Result<()> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
        set_private_dir(parent)?;
    }
    let recovery = recovery_path(path);
    let key = store_key(path)?;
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
    fs::rename(&recovery, path)?;
    set_private_file(path)?;
    Ok(())
}

/// The v2 key file kept beside the store (same directory, so it protected
/// little). Read-only: v2 stores are migrated to v3 and the file retired.
fn legacy_key_path(path: &Path) -> PathBuf {
    primary_path(path).with_extension("key")
}

fn legacy_trust_key(path: &Path) -> Result<Vec<u8>> {
    let key = fs::read(legacy_key_path(path))?;
    if key.len() != 32 {
        bail!("device trust encryption key is unavailable or corrupt")
    }
    Ok(key)
}

/// After a v2 store was rewritten as v3, its sibling key has no reader.
fn retire_legacy_key(path: &Path) {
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
    fn valid_primary_ignores_and_removes_interrupted_temporary_writes() {
        let root =
            std::env::temp_dir().join(format!("lumina-trust-partial-temp-{}", std::process::id()));
        let path = root.join("device-trust.json");
        let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        store
            .enroll("phone", "Phone", "fixture-secret", &scopes())
            .unwrap();
        let live = LiveTrustState::new(
            DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap(),
            None,
        );
        let committed = fs::read(&path).unwrap();
        for interrupted in [
            b"lumina-trust:v2:!".as_slice(),
            b"lumina-trust:v2:",
            b"{truncated",
        ] {
            fs::write(recovery_path(&path), interrupted).unwrap();
            let reopened = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
            assert_eq!(reopened.list().count(), 1);
            assert_eq!(fs::read(&path).unwrap(), committed);
            assert!(!recovery_path(&path).exists());
            fs::write(recovery_path(&path), interrupted).unwrap();
            live.refresh().unwrap();
            assert!(!live.session_revoked("phone"));
            assert!(!recovery_path(&path).exists());
        }
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn encrypted_primary_corruption_recovers_only_a_valid_same_host_candidate() {
        let root = std::env::temp_dir().join(format!(
            "lumina-trust-corrupt-primary-{}",
            std::process::id()
        ));
        let path = root.join("device-trust.json");
        let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        store
            .enroll("phone", "Phone", "fixture-secret", &scopes())
            .unwrap();
        let committed = fs::read(&path).unwrap();
        let mut tampered = committed.clone();
        let last = tampered.len() - 1;
        tampered[last] = if tampered[last] == b'A' { b'B' } else { b'A' };
        for damaged in [
            b"lumina-trust:v2:!".to_vec(),
            b"lumina-trust:v2:".to_vec(),
            tampered,
        ] {
            fs::write(&path, &damaged).unwrap();
            fs::write(recovery_path(&path), &committed).unwrap();
            let recovered = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
            assert_eq!(
                recovered.state.devices["phone"].credential,
                "fixture-secret"
            );
            assert!(!recovery_path(&path).exists());
        }
        let mut foreign = store.state.clone();
        foreign.host_certificate_b64 =
            base64::engine::general_purpose::STANDARD.encode(b"foreign-host");
        write_state_atomic(&path, &foreign).unwrap();
        let foreign_bytes = fs::read(&path).unwrap();
        fs::write(recovery_path(&path), &committed).unwrap();
        assert!(DeviceTrustStore::load_or_migrate(&path, &identity(), None).is_err());
        assert_eq!(fs::read(&path).unwrap(), foreign_bytes);
        // A foreign recovery cannot replace a damaged primary either.
        fs::write(&path, b"lumina-trust:v2:!").unwrap();
        fs::write(recovery_path(&path), &foreign_bytes).unwrap();
        assert!(DeviceTrustStore::load_or_migrate(&path, &identity(), None).is_err());
        assert_eq!(fs::read(&path).unwrap(), b"lumina-trust:v2:!");
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn independent_instances_preserve_grants_and_observe_revocation() {
        let root =
            std::env::temp_dir().join(format!("lumina-trust-transactions-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        let path = root.join("device-trust.json");
        let mut first = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        let mut stale = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        first.enroll("phone-a", "A", "secret-a", &scopes()).unwrap();
        stale.enroll("phone-b", "B", "secret-b", &scopes()).unwrap();
        assert_eq!(stale.list().count(), 2);

        // A store opened before enrollment must still be able to revoke it.
        first.revoke("phone-b").unwrap();
        assert!(stale.enroll("phone-b", "B", "new-b", &scopes()).is_err());
        assert!(stale.rotate("phone-b", "rotated-b").is_err());
        stale.rotate("phone-a", "rotated-a").unwrap();
        let final_store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        assert_eq!(final_store.list().count(), 2);
        assert_eq!(
            final_store.state.devices["phone-b"].status,
            TrustStatus::Revoked
        );
        assert_eq!(final_store.state.devices["phone-a"].credential, "rotated-a");
        assert_eq!(final_store.state.devices["phone-a"].credential_version, 2);
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn stale_writers_do_not_restore_deleted_or_replaced_stores() {
        let root = std::env::temp_dir().join(format!(
            "lumina-trust-transaction-identity-{}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&root);
        let path = root.join("device-trust.json");
        let mut first = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        first.enroll("phone", "Phone", "secret", &scopes()).unwrap();
        let mut stale = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        first.delete("phone").unwrap();
        assert!(stale.rotate("phone", "new-secret").is_err());
        assert!(!stale.delete("phone").unwrap());
        fs::remove_file(&path).unwrap();
        assert!(stale.enroll("phone", "Phone", "secret", &scopes()).is_err());
        assert!(!path.exists());

        let replacement =
            DeviceTrustStore::load_or_migrate(&path, b"replacement-host", None).unwrap();
        assert!(stale.enroll("phone", "Phone", "secret", &scopes()).is_err());
        let fresh = DeviceTrustStore::load_or_migrate(&path, b"replacement-host", None).unwrap();
        assert_eq!(
            fresh.state.host_certificate_b64,
            replacement.state.host_certificate_b64
        );
        assert_eq!(fresh.list().count(), 0);
        fs::remove_dir_all(root).unwrap();
    }

    // Invoked by the process regression below. Environment belongs only to
    // spawned children, never to the parallel test runner's global state.
    #[test]
    fn cross_process_transaction_worker() {
        let Some(root) = std::env::var_os("LUMINA_TRUST_TRANSACTION_FIXTURE") else {
            return;
        };
        let root = PathBuf::from(root);
        let operation = std::env::var("LUMINA_TRUST_TRANSACTION_OPERATION").unwrap();
        let mut store =
            DeviceTrustStore::load_or_migrate(root.join("device-trust.json"), &identity(), None)
                .unwrap();
        fs::write(root.join(format!("ready-{operation}")), []).unwrap();
        let started = Instant::now();
        while !root.join("go").exists() {
            assert!(
                started.elapsed() < Duration::from_secs(10),
                "parent never released transaction barrier"
            );
            std::thread::sleep(Duration::from_millis(5));
        }
        match operation.as_str() {
            "enroll-a" | "enroll-b" => {
                store
                    .enroll(&operation, &operation, "new-fixture-secret", &scopes())
                    .unwrap();
            }
            "revoke" => {
                store.revoke("revoked").unwrap();
            }
            "rotate" => {
                store.rotate("rotated", "rotated-fixture-secret").unwrap();
            }
            "delete" => {
                assert!(store.delete("deleted").unwrap());
            }
            _ => panic!("unknown fixture operation"),
        }
    }

    #[test]
    fn cross_process_transactions_preserve_enrollment_revocation_rotation_and_deletion() {
        let root = std::env::temp_dir().join(format!(
            "lumina-trust-process-transactions-{}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&root);
        let path = root.join("device-trust.json");
        let mut initial = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        for device in ["revoked", "rotated", "deleted"] {
            initial
                .enroll(device, device, "old-fixture-secret", &scopes())
                .unwrap();
        }
        let operations = ["enroll-a", "enroll-b", "revoke", "rotate", "delete"];
        let children: Vec<_> = operations
            .iter()
            .map(|operation| {
                std::process::Command::new(std::env::current_exe().unwrap())
                    .args([
                        "--exact",
                        "trust_store::tests::cross_process_transaction_worker",
                        "--nocapture",
                    ])
                    .env("LUMINA_TRUST_TRANSACTION_FIXTURE", &root)
                    .env("LUMINA_TRUST_TRANSACTION_OPERATION", operation)
                    .stdout(std::process::Stdio::piped())
                    .stderr(std::process::Stdio::piped())
                    .spawn()
                    .unwrap()
            })
            .collect();
        let started = Instant::now();
        // All stores must hold the same old snapshot before any writes start.
        while operations
            .iter()
            .any(|operation| !root.join(format!("ready-{operation}")).exists())
        {
            assert!(
                started.elapsed() < Duration::from_secs(10),
                "child failed to open fixture store"
            );
            std::thread::sleep(Duration::from_millis(5));
        }
        fs::write(root.join("go"), []).unwrap();
        for mut child in children {
            let started = Instant::now();
            while child.try_wait().unwrap().is_none() {
                if started.elapsed() >= Duration::from_secs(10) {
                    let _ = child.kill();
                    let _ = child.wait();
                    panic!("fixture worker deadlocked during a trust transaction");
                }
                std::thread::sleep(Duration::from_millis(5));
            }
            let output = child.wait_with_output().unwrap();
            assert!(
                output.status.success(),
                "fixture worker failed: {} {}",
                String::from_utf8_lossy(&output.stdout),
                String::from_utf8_lossy(&output.stderr)
            );
        }
        let final_store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        assert_eq!(final_store.list().count(), 4);
        assert_eq!(
            final_store.state.devices["revoked"].status,
            TrustStatus::Revoked
        );
        assert_eq!(
            final_store.state.devices["rotated"].credential,
            "rotated-fixture-secret"
        );
        assert_eq!(final_store.state.devices["rotated"].credential_version, 2);
        assert!(!final_store.state.devices.contains_key("deleted"));
        assert!(final_store.state.devices.contains_key("enroll-a"));
        assert!(final_store.state.devices.contains_key("enroll-b"));
        assert_eq!(
            final_store.state.revision,
            initial.state.revision + operations.len() as u64
        );
        assert!(!recovery_path(&path).exists());
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn concurrent_first_open_and_recovery_share_the_store_transaction() {
        let root = std::env::temp_dir().join(format!(
            "lumina-trust-open-transactions-{}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&root);
        let path = root.join("device-trust.json");
        for recover in [false, true] {
            if recover {
                let mut store =
                    DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
                store
                    .enroll("phone", "Phone", "fixture-secret", &scopes())
                    .unwrap();
                let committed = fs::read(&path).unwrap();
                fs::write(&path, b"{bad").unwrap();
                fs::write(recovery_path(&path), committed).unwrap();
            }
            let barrier = std::sync::Arc::new(std::sync::Barrier::new(4));
            let handles: Vec<_> = (0..4)
                .map(|_| {
                    let path = path.clone();
                    let barrier = barrier.clone();
                    std::thread::spawn(move || {
                        barrier.wait();
                        DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap()
                    })
                })
                .collect();
            for handle in handles {
                let store = handle.join().unwrap();
                assert_eq!(store.list().count(), usize::from(recover));
            }
            assert!(!recovery_path(&path).exists());
        }
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn durable_trust_seals_credentials_and_migrates_without_repairing() {
        let root = std::env::temp_dir().join(format!("lumina-trust-sealed-{}", std::process::id()));
        let path = root.join("device-trust.json");
        let _ = fs::remove_dir_all(&root);
        let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        store
            .enroll("phone", "Phone", "must-not-appear-on-disk", &scopes())
            .unwrap();
        let raw = fs::read(&path).unwrap();
        assert!(!String::from_utf8_lossy(&raw).contains("must-not-appear-on-disk"));
        let recovered = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        assert_eq!(
            recovered.active_credentials()[0].credential,
            b"must-not-appear-on-disk"
        );
        // An old unsealed store is migrated before it is admitted again.
        fs::write(&path, serde_json::to_vec(&store.state).unwrap()).unwrap();
        let migrated = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        assert_eq!(
            migrated.active_credentials()[0].credential,
            b"must-not-appear-on-disk"
        );
        let sealed = fs::read(&path).unwrap();
        assert!(sealed.starts_with(V3_PREFIX.as_bytes()));
        assert!(!String::from_utf8_lossy(&sealed).contains("must-not-appear-on-disk"));
        // Losing the wrapping key fails closed and leaves the store intact.
        let header = parse_v3(&sealed).unwrap().unwrap();
        let key_file = KeyStores::for_store(&path).file_path(header.id);
        fs::remove_file(&key_file).unwrap();
        crate::trust_key::forget_cached_keys();
        assert!(DeviceTrustStore::load_or_migrate(&path, &identity(), None).is_err());
        assert_eq!(fs::read(&path).unwrap(), sealed);
        let _ = fs::remove_dir_all(root);
    }

    fn v3_header_of(path: &Path) -> (KeySource, String) {
        let bytes = fs::read(path).unwrap();
        let header = parse_v3(&bytes).unwrap().unwrap();
        (header.source, header.id.to_owned())
    }

    #[test]
    fn v2_stores_migrate_to_v3_and_retire_the_sibling_key() {
        let root = std::env::temp_dir().join(format!("lumina-trust-v2-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir_all(&root).unwrap();
        let path = root.join("device-trust.json");
        let mut devices = BTreeMap::new();
        let mut device = legacy_device("v2-secret".into());
        device.device_id = "phone".into();
        devices.insert("phone".to_owned(), device);
        let state = TrustState {
            schema: CURRENT_SCHEMA,
            revision: 3,
            host_certificate_b64: base64::engine::general_purpose::STANDARD.encode(identity()),
            devices,
        };
        let v2_key = [9u8; 32];
        fs::write(path.with_extension("key"), v2_key).unwrap();
        let sealed =
            lumina_crypto::vault::seal(&v2_key, &serde_json::to_vec(&state).unwrap()).unwrap();
        fs::write(
            &path,
            format!(
                "lumina-trust:v2:{}",
                base64::engine::general_purpose::STANDARD.encode(sealed)
            ),
        )
        .unwrap();

        let store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        assert_eq!(store.active_credentials()[0].credential, b"v2-secret");
        let (source, id) = v3_header_of(&path);
        assert_eq!(source, KeySource::File);
        // The wrapping key lives in its own key directory, the v2 sibling is gone.
        assert!(KeyStores::for_store(&path).file_path(&id).exists());
        assert!(!path.with_extension("key").exists());
        // And the migrated store keeps working across reloads and writes.
        let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        store
            .enroll("laptop", "Laptop", "laptop-secret", &scopes())
            .unwrap();
        assert_eq!(v3_header_of(&path), (source, id));
        let _ = fs::remove_dir_all(root);
    }

    #[test]
    fn decrypt_failures_are_explained_and_never_reset_trust() {
        let root =
            std::env::temp_dir().join(format!("lumina-trust-wrongkey-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        let path = root.join("device-trust.json");
        let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        store
            .enroll("phone", "Phone", "kept-secret", &scopes())
            .unwrap();
        let committed = fs::read(&path).unwrap();
        let (_, id) = v3_header_of(&path);

        // A different key under the same id (e.g. a restored backup of the
        // wrong machine): fresh process state, so bypass the key cache by
        // re-labelling the record to a second, real key instead.
        let other = KeyStores::for_store(&path).create().unwrap();
        let relabelled = String::from_utf8(committed.clone())
            .unwrap()
            .replacen(&id, &other.id, 1);
        fs::write(&path, &relabelled).unwrap();
        let error = match DeviceTrustStore::load_or_migrate(&path, &identity(), None) {
            Ok(_) => panic!("a store sealed under another key must not open"),
            Err(error) => error.to_string(),
        };
        assert!(error.contains("could not be decrypted"), "{error}");
        assert!(error.contains("Nothing was changed"), "{error}");
        assert_eq!(
            fs::read_to_string(&path).unwrap(),
            relabelled,
            "store untouched"
        );

        // Restoring the original record recovers every device.
        fs::write(&path, &committed).unwrap();
        let store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        assert_eq!(store.active_credentials()[0].credential, b"kept-secret");
        let _ = fs::remove_dir_all(root);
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
    fn exact_admitted_grant_keeps_only_the_bounded_read_failure_grace() {
        let root =
            std::env::temp_dir().join(format!("lumina-exact-grant-grace-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        let path = root.join("trust.json");
        let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        store
            .enroll("viewer", "Viewer", "fixture-secret", &scopes())
            .unwrap();
        let live = LiveTrustState::with_freshness_grace(store, None, Duration::from_millis(40));
        let admitted = live.active_credentials().pop().unwrap();
        assert!(live.grant_current(&admitted));
        fs::write(&path, b"{bad").unwrap();
        assert!(
            live.refresh().is_err(),
            "fresh admission must fail immediately"
        );
        assert!(
            live.grant_current(&admitted),
            "an admitted exact grant survives a transient read failure"
        );
        std::thread::sleep(Duration::from_millis(60));
        assert!(
            !live.grant_current(&admitted),
            "read failures cannot retain an admitted grant indefinitely"
        );
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn admission_denies_on_the_first_unreadable_configured_store() {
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

        // The store file disappears. Admission (refresh's error) must deny
        // on the FIRST failed read — no grace — while the already admitted
        // session survives on the freshness deadline (still warm here).
        fs::remove_file(&path).unwrap();
        let first = live.refresh().unwrap_err();
        assert!(
            first.to_string().contains("unreadable"),
            "admission error must name the unreadable store: {first}"
        );
        assert!(!live.session_revoked("phone-a"));
        // Repeated failures keep denying admission...
        assert!(live.refresh().is_err());

        let _ = fs::remove_dir_all(root);
    }

    #[cfg(unix)]
    #[test]
    fn permission_error_denies_admission_immediately() {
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
        // stat'ed. The first refresh already denies admission; the session
        // deadline is what keeps the existing session alive.
        fs::set_permissions(&root, fs::Permissions::from_mode(0o000)).unwrap();
        assert!(live.refresh().is_err());
        assert!(!live.session_revoked("phone-a"));

        fs::set_permissions(&root, fs::Permissions::from_mode(0o700)).unwrap();
        let _ = fs::remove_dir_all(root);
    }

    #[test]
    fn chmod_denying_reads_on_an_unchanged_file_expires_freshness() {
        use std::os::unix::fs::PermissionsExt;

        // The reviewer's scenario: mode changes do not update mtime, so the
        // old stat fast-path kept re-stamping freshness on an unreadable
        // store. With the fast path removed, a warm cache + chmod 000 must
        // deny admission on the very next refresh.
        let root = std::env::temp_dir().join(format!(
            "lumina-trust-chmod-{}-{:?}",
            std::process::id(),
            std::thread::current().id()
        ));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir_all(&root).unwrap();
        let path = root.join("device-trust.json");
        let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        store.enroll("phone-a", "A", "secret-a", &scopes()).unwrap();
        let live = LiveTrustState::new(store, None);
        live.refresh().unwrap();
        assert!(!live.session_revoked("phone-a"));

        // File itself denies reads while mtime/length stay identical.
        fs::set_permissions(&path, fs::Permissions::from_mode(0o000)).unwrap();
        assert!(
            live.refresh().is_err(),
            "unchanged stat must not prove readability"
        );

        fs::set_permissions(&path, fs::Permissions::from_mode(0o600)).unwrap();
        let _ = fs::remove_dir_all(root);
    }

    #[test]
    fn session_survives_within_grace_and_terminates_past_it() {
        let root = std::env::temp_dir().join(format!(
            "lumina-trust-live-deadline-{}-{:?}",
            std::process::id(),
            std::thread::current().id()
        ));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir_all(&root).unwrap();
        let path = root.join("device-trust.json");
        let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        store.enroll("phone-a", "A", "secret-a", &scopes()).unwrap();
        // A millisecond-scale grace makes the monotonic deadline observable
        // without sleeping for the production constant.
        let live = LiveTrustState::with_freshness_grace(store, None, Duration::from_millis(40));
        live.refresh().unwrap();
        assert!(!live.session_revoked("phone-a"));

        // The store becomes unreadable: within the deadline the last good
        // snapshot keeps the session (transient filesystem error).
        let committed = fs::read(&path).unwrap();
        fs::remove_file(&path).unwrap();
        assert!(live.refresh().is_err());
        assert!(!live.session_revoked("phone-a"));

        // Past the deadline with no successful read, every device counts
        // as revoked-equivalent: the session terminates honestly.
        std::thread::sleep(Duration::from_millis(60));
        assert!(live.session_revoked("phone-a"));

        let _ = fs::remove_dir_all(root);
        drop(committed);
    }
    #[test]
    fn unconfigured_dev_store_stays_permissive_when_file_is_missing() {
        let root = std::env::temp_dir().join(format!(
            "lumina-trust-live-anon-missing-{}",
            std::process::id()
        ));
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

        fs::remove_file(&path).unwrap();

        // Never configured: even repeated failed reads stay permissive —
        // there is no snapshot whose loss could weaken admission, and no
        // freshness deadline to run out.
        for _ in 0..5 {
            assert!(live.refresh().is_ok());
        }
        assert!(!live.session_revoked("anonymous"));
        assert_eq!(live.active_credentials().len(), 1);

        let _ = fs::remove_dir_all(root);
    }

    #[test]
    fn fresh_read_resets_the_freshness_deadline() {
        let root = std::env::temp_dir().join(format!(
            "lumina-trust-live-recover-{}-{:?}",
            std::process::id(),
            std::thread::current().id()
        ));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir_all(&root).unwrap();
        let path = root.join("device-trust.json");
        let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        store.enroll("phone-a", "A", "secret-a", &scopes()).unwrap();
        let live = LiveTrustState::with_freshness_grace(store, None, Duration::from_millis(40));
        live.refresh().unwrap();

        // Burn the deadline with an unreadable store...
        let committed = fs::read(&path).unwrap();
        fs::remove_file(&path).unwrap();
        std::thread::sleep(Duration::from_millis(60));
        assert!(live.refresh().is_err());
        assert!(live.session_revoked("phone-a"));

        // ...then the store comes back readable: a single successful read
        // re-stamps the clock and trust decisions resume from content.
        fs::write(&path, committed).unwrap();
        live.refresh().unwrap();
        assert!(!live.session_revoked("phone-a"));
        assert_eq!(live.active_credentials().len(), 1);
        // The deadline also starts over after recovery: a fresh failure is
        // again within grace immediately after the successful read.
        fs::remove_file(&path).unwrap();
        assert!(live.refresh().is_err());
        assert!(!live.session_revoked("phone-a"));

        let _ = fs::remove_dir_all(root);
    }

    #[test]
    fn supplied_rotation_credentials_need_32_bytes_of_key_material() {
        // What the host itself generates always qualifies.
        let generated = crate::pairing_cli::generate_device_credential().unwrap();
        validate_supplied_credential(&generated).unwrap();
        // 32 random bytes as hex, url-safe base64 and padded base64.
        let bytes: Vec<u8> = (0u8..32)
            .map(|byte| byte.wrapping_mul(37).wrapping_add(11))
            .collect();
        let hex: String = bytes.iter().map(|byte| format!("{byte:02x}")).collect();
        validate_supplied_credential(&hex).unwrap();
        validate_supplied_credential(
            &base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(&bytes),
        )
        .unwrap();
        validate_supplied_credential(&base64::engine::general_purpose::STANDARD.encode(&bytes))
            .unwrap();
        for weak in [
            "hunter2",
            "correct horse battery staple, but a passphrase",
            // 16 bytes of real randomness is still too short.
            &base64::engine::general_purpose::STANDARD.encode(&bytes[..16]),
            // Long but repetitive.
            &"A".repeat(64),
            &"01".repeat(40),
        ] {
            assert!(
                validate_supplied_credential(weak).is_err(),
                "{weak} must be rejected"
            );
        }
    }

    #[test]
    fn rotation_never_prints_a_credential_read_from_a_file() {
        let path = PathBuf::from("/private/rotation.key");
        let supplied = rotation_report("phone", "from-file-secret", Some(&path));
        assert!(!supplied.contains("from-file-secret"));
        assert!(supplied.contains("/private/rotation.key"));
        let generated = rotation_report("phone", "fresh-secret", None);
        assert!(generated.contains("fresh-secret"));
    }

    #[test]
    fn tunnel_opens_require_the_current_device_grant_to_carry_tunnels() {
        let root =
            std::env::temp_dir().join(format!("lumina-trust-tunnels-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        let path = root.join("device-trust.json");
        let mut store = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        let mut with_tunnels = scopes();
        with_tunnels.push(TUNNELS_SCOPE.to_owned());
        store
            .enroll("viewer", "Viewer", "viewer-secret", &scopes())
            .unwrap();
        store
            .enroll("tunneler", "Tunneler", "tunnel-secret", &with_tunnels)
            .unwrap();
        let mut cli = DeviceTrustStore::load_or_migrate(&path, &identity(), None).unwrap();
        let live = LiveTrustState::new(store, None);
        live.refresh().unwrap();
        let grant = |id: &str| {
            live.active_credentials()
                .into_iter()
                .find(|credential| credential.device_id == id)
                .unwrap()
        };
        // A device paired without the scope never gets tunnels.
        assert!(!tunnel_open_permitted(&live, &grant("viewer")));
        let admitted = grant("tunneler");
        assert!(tunnel_open_permitted(&live, &admitted));
        // Dropping the scope from the record denies the next open on the
        // already-admitted session...
        cli.enroll("tunneler", "Tunneler", "tunnel-secret", &scopes())
            .unwrap();
        live.refresh().unwrap();
        assert!(!tunnel_open_permitted(&live, &admitted));
        // ...and so does revocation.
        cli.enroll("tunneler", "Tunneler", "tunnel-secret", &with_tunnels)
            .unwrap();
        live.refresh().unwrap();
        assert!(tunnel_open_permitted(&live, &grant("tunneler")));
        cli.revoke("tunneler").unwrap();
        live.refresh().unwrap();
        assert!(!tunnel_open_permitted(&live, &admitted));
        let _ = fs::remove_dir_all(root);
    }
}
