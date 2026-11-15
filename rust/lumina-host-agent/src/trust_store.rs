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

use anyhow::{Result, anyhow, bail};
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
                if state.devices.is_empty()
                    && let Some(credential) = legacy_credential.filter(|value| !value.is_empty())
                {
                    state.devices.insert(
                        LEGACY_DEVICE_ID.to_owned(),
                        legacy_device(credential.to_owned()),
                    );
                    changed = true;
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
                // A fresh key binding retires moved-aside stores, including
                // ones whose OS revision is temporarily unavailable.
                let (revision, key) = prepare_fresh_store(&path)?;
                let state = TrustState {
                    schema: CURRENT_SCHEMA,
                    revision,
                    host_certificate_b64: identity,
                    devices,
                };
                validate_state(&state)?;
                write_state_atomic_with_key(&path, &state, key)?;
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
    periodic_refresh: std::sync::Arc<tokio::sync::Mutex<Option<Instant>>>,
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
            periodic_refresh: Default::default(),
        }
    }

    /// Share one periodic read across all sessions. The blocking worker owns
    /// the guard, so cancellation cannot allow another read to pile up.
    pub fn schedule_refresh(
        self: &std::sync::Arc<Self>,
        interval: Duration,
    ) -> Option<tokio::task::JoinHandle<()>> {
        let mut gate = self.periodic_refresh.clone().try_lock_owned().ok()?;
        if gate.is_some_and(|last| last.elapsed() < interval / 2) {
            return None;
        }
        let state = self.clone();
        Some(tokio::task::spawn_blocking(move || {
            if let Err(error) = state.refresh() {
                tracing::debug!("cannot refresh device trust: {error}");
            }
            *gate = Some(Instant::now());
        }))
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

/// How a store file was encoded.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum StoreFormat {
    /// v3, sealed under a key held by this source.
    Sealed(KeySource),
    /// v2 or plaintext JSON: must be rewritten as v3.
    Legacy,
}

/// The highest revision each store has been seen at in this process. Seeded
/// from the anchor kept with the store's key the first time a store is read.
fn revision_anchors() -> &'static parking_lot::Mutex<std::collections::HashMap<PathBuf, u64>> {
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
fn enforce_revision_anchor(path: &Path, state: &TrustState, format: StoreFormat) -> Result<()> {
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
fn prepare_fresh_store(path: &Path) -> Result<(u64, WrappingKey)> {
    let primary = primary_path(path);
    let seen = revision_anchors().lock().get(&primary).copied();
    let (key, stored) = KeyStores::for_store(&primary).prepare_fresh_store(&primary)?;
    Ok((seen.max(stored).unwrap_or(0).saturating_add(1), key))
}

/// Decode only. Migration and recovery writes occur after validating the
/// complete candidate and expected host identity under the transaction lock.
fn read_json(path: &Path) -> Result<Option<(TrustState, StoreFormat)>> {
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
fn store_key(path: &Path) -> Result<WrappingKey> {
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

fn primary_path(path: &Path) -> PathBuf {
    if path.extension().is_some_and(|extension| extension == "tmp") {
        path.with_extension("")
    } else {
        path.to_owned()
    }
}

fn write_state_atomic(path: &Path, state: &TrustState) -> Result<()> {
    write_state_atomic_with_key(path, state, store_key(path)?)
}

fn write_state_atomic_with_key(path: &Path, state: &TrustState, key: WrappingKey) -> Result<()> {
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
mod tests;
