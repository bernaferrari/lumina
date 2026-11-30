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
use std::path::PathBuf;
use std::time::Duration;

use anyhow::{Result, anyhow, bail};
use base64::Engine;
use serde::{Deserialize, Serialize};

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
mod live;
mod storage;

pub use live::{LiveTrustState, tunnel_open_permitted};
use live::{legacy_device, validate_fields, validate_state};
pub(crate) use live::{rotation_report, validate_supplied_credential};
pub(crate) use storage::sync_parent;
#[cfg(test)]
use storage::{forget_revision_anchors, parse_v3, recovery_path};
use storage::{
    lock_store, now_ms, prepare_fresh_store, read_state_with_recovery_locked, write_state_atomic,
    write_state_atomic_with_key,
};
#[cfg(test)]
mod tests;
