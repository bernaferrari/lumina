use std::collections::BTreeMap;
use std::fs;
use std::path::PathBuf;
use std::time::{Duration, Instant};

use anyhow::{Result, anyhow, bail};
use base64::Engine;
use parking_lot::{Mutex, RwLock};

use super::*;

/// Per-stream tunnel authorization: the admitted grant must still be the
/// device's current, unrevoked grant and must still carry `tunnels`.
pub fn tunnel_open_permitted(live: &LiveTrustState, admitted: &TrustedCredential) -> bool {
    admitted.has_scope(TUNNELS_SCOPE) && live.grant_current(admitted)
}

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

    /// Refresh the trust store on Tokio's blocking pool so async connection
    /// admission never stalls worker threads on disk I/O.
    pub async fn refresh_async(self: &std::sync::Arc<Self>) -> Result<()> {
        let state = self.clone();
        tokio::task::spawn_blocking(move || state.refresh())
            .await
            .map_err(|error| anyhow!("trust refresh worker failed: {error}"))?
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
pub(super) fn resolve_active(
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

pub(super) fn legacy_device(credential: String) -> TrustedDevice {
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

pub(super) fn validate_fields(device_id: &str, display_name: &str, credential: &str) -> Result<()> {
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

pub(super) fn decode_key_material(credential: &str) -> Option<Vec<u8>> {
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

pub(super) fn validate_state(state: &TrustState) -> Result<()> {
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
