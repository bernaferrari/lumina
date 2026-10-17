//! Device registration, lookup and per-device settings.

use super::*;

/// Outcome of an atomic re-register: the owner-token check and the profile
/// update run under a single connection hold, preserving the TOCTOU guarantee
/// the old HashMap lock gave (check-then-mutuate as one step).
#[derive(Debug, PartialEq, Eq)]
pub enum ReregisterResult {
    /// Existing device updated; owner token matched.
    Ok,
    /// No device with that id — caller should create a fresh one instead.
    NotFound,
    /// Device exists but the supplied owner token did not match.
    InvalidToken,
}

/// Admission caps applied atomically when a brand-new device row is minted.
#[derive(Clone, Debug)]
pub struct RegistrationLimits {
    /// Hard ceiling on the total number of device rows.
    pub max_devices: u64,
    /// Maximum live devices minted from one network source (an IPv4 /32 or an
    /// IPv6 /64, hashed) within `source_window_secs`.
    pub max_per_source: u64,
    pub source_window_secs: f64,
}

impl Default for RegistrationLimits {
    fn default() -> Self {
        Self {
            max_devices: 50_000,
            max_per_source: 20,
            source_window_secs: 24.0 * 3600.0,
        }
    }
}

/// Outcome of [`RelayStore::create_device`].
#[derive(Debug, PartialEq, Eq)]
pub enum NewDeviceOutcome {
    /// Row inserted under this fresh id.
    Created(String),
    /// [`RegistrationLimits::max_devices`] reached.
    TotalCapReached,
    /// [`RegistrationLimits::max_per_source`] reached for this source.
    SourceCapReached,
}

pub(super) const DEVICE_COLUMNS: &str = "id, name, platform, public_key, password_hash, token,
                    agreed_transport, host_cert_b64, totp_secret, pinned, last_seen";

/// `true` when the error is a PRIMARY KEY / UNIQUE violation (id collision).
pub(super) fn is_constraint_violation(error: &rusqlite::Error) -> bool {
    error.sqlite_error_code() == Some(ErrorCode::ConstraintViolation)
}

pub(super) fn row_to_device(
    row: &Row<'_>,
    secrets: &SecretCipher,
) -> rusqlite::Result<DeviceRecord> {
    Ok(DeviceRecord {
        id: row.get(0)?,
        name: row.get(1)?,
        platform: row.get(2)?,
        public_key: row.get(3)?,
        password_hash: row.get(4)?,
        token: decode_secret(row, 5, secrets)?,
        agreed_transport: row.get(6)?,
        host_cert_b64: row.get(7)?,
        totp_secret: decode_optional_secret(row, 8, secrets)?,
        pinned: row.get::<_, i64>(9)? != 0,
        last_seen: row.get(10)?,
    })
}

impl RelayStore {
    // --- devices ------------------------------------------------------------

    /// Insert or fully replace a device record (legacy import and tests).
    /// Registration of new devices goes through [`Self::create_device`].
    pub fn upsert_device(&self, device: &DeviceRecord) -> StoreResult<()> {
        let token = self.secrets.seal(&device.token)?;
        let totp_secret = device
            .totp_secret
            .as_deref()
            .map(|secret| self.secrets.seal(secret))
            .transpose()?;
        let conn = self.conn.lock()?;
        conn.execute(
            "INSERT OR REPLACE INTO devices
                (id, name, platform, public_key, password_hash, token,
                 agreed_transport, host_cert_b64, totp_secret, pinned, last_seen)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)",
            params![
                device.id,
                device.name,
                device.platform,
                device.public_key,
                device.password_hash,
                token,
                device.agreed_transport,
                device.host_cert_b64,
                totp_secret,
                device.pinned as i64,
                device.last_seen,
            ],
        )?;
        Ok(())
    }

    /// Mint a brand-new device row. The total cap, the per-source cap, and the
    /// insert run in one `BEGIN IMMEDIATE` transaction so concurrent
    /// registrations can neither overshoot a cap nor overwrite each other: the
    /// row is inserted with a plain `INSERT` and a colliding random id is
    /// retried with a fresh one from `next_id` (never `INSERT OR REPLACE`).
    /// `device.id` is ignored; `device.last_seen` doubles as the creation time.
    pub fn create_device(
        &self,
        device: &DeviceRecord,
        source: &str,
        limits: &RegistrationLimits,
        mut next_id: impl FnMut() -> String,
    ) -> StoreResult<NewDeviceOutcome> {
        let token = self.secrets.seal(&device.token)?;
        let totp_secret = device
            .totp_secret
            .as_deref()
            .map(|secret| self.secrets.seal(secret))
            .transpose()?;
        let created_at = device.last_seen;
        let mut conn = self.conn.lock()?;
        let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
        let total: i64 = tx.query_row("SELECT COUNT(*) FROM devices", [], |row| row.get(0))?;
        if u64::try_from(total).unwrap_or(u64::MAX) >= limits.max_devices {
            return Ok(NewDeviceOutcome::TotalCapReached);
        }
        let from_source: i64 = tx.query_row(
            "SELECT COUNT(*) FROM devices WHERE registered_from = ?1 AND created_at > ?2",
            params![source, created_at - limits.source_window_secs],
            |row| row.get(0),
        )?;
        if u64::try_from(from_source).unwrap_or(u64::MAX) >= limits.max_per_source {
            return Ok(NewDeviceOutcome::SourceCapReached);
        }
        for _ in 0..32 {
            let id = next_id();
            let inserted = tx.execute(
                "INSERT INTO devices
                    (id, name, platform, public_key, password_hash, token,
                     agreed_transport, host_cert_b64, totp_secret, pinned, last_seen,
                     created_at, registered_from)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13)",
                params![
                    id,
                    device.name,
                    device.platform,
                    device.public_key,
                    device.password_hash,
                    token,
                    device.agreed_transport,
                    device.host_cert_b64,
                    totp_secret,
                    device.pinned as i64,
                    device.last_seen,
                    created_at,
                    source,
                ],
            );
            match inserted {
                Ok(_) => {
                    tx.commit()?;
                    return Ok(NewDeviceOutcome::Created(id));
                }
                Err(error) if is_constraint_violation(&error) => continue,
                Err(error) => return Err(error.into()),
            }
        }
        Err(StoreError::internal(anyhow::anyhow!(
            "could not allocate a free device id"
        )))
    }

    /// Delete devices that were registered but never used: not pinned, never
    /// refreshed (`last_seen` still equals the creation time — no heartbeat,
    /// re-register, or connect-time refresh ever happened), and created more
    /// than `ttl_secs` ago. Rows imported from before the `created_at` column
    /// existed (`created_at = 0`) are never pruned. Returns the number removed.
    pub fn prune_unused_devices(&self, now: f64, ttl_secs: f64) -> StoreResult<usize> {
        let conn = self.conn.lock()?;
        Ok(conn.execute(
            "DELETE FROM devices
             WHERE pinned = 0
               AND created_at > 0
               AND last_seen <= created_at
               AND created_at < ?1",
            params![now - ttl_secs],
        )?)
    }

    pub fn get_device(&self, id: &str) -> StoreResult<Option<DeviceRecord>> {
        let conn = self.conn.lock()?;
        Ok(conn
            .query_row(
                &format!("SELECT {DEVICE_COLUMNS} FROM devices WHERE id = ?1"),
                params![id],
                |row| row_to_device(row, &self.secrets),
            )
            .optional()?)
    }

    pub fn device_exists(&self, id: &str) -> StoreResult<bool> {
        let conn = self.conn.lock()?;
        Ok(conn
            .query_row("SELECT 1 FROM devices WHERE id = ?1", params![id], |_| {
                Ok(())
            })
            .optional()?
            .is_some())
    }

    pub fn list_devices(&self) -> StoreResult<Vec<DeviceRecord>> {
        let conn = self.conn.lock()?;
        let mut stmt = conn.prepare(&format!("SELECT {DEVICE_COLUMNS} FROM devices"))?;
        let rows = stmt.query_map([], |row| row_to_device(row, &self.secrets))?;
        collect_decodable(rows, "device")
    }

    pub fn device_last_seen(&self, id: &str) -> StoreResult<Option<f64>> {
        let conn = self.conn.lock()?;
        Ok(conn
            .query_row(
                "SELECT last_seen FROM devices WHERE id = ?1",
                params![id],
                |row| row.get(0),
            )
            .optional()?)
    }

    /// Returns `true` if a row was updated.
    pub fn set_device_last_seen(&self, id: &str, last_seen: f64) -> StoreResult<bool> {
        let conn = self.conn.lock()?;
        Ok(conn.execute(
            "UPDATE devices SET last_seen = ?2 WHERE id = ?1",
            params![id, last_seen],
        )? == 1)
    }

    pub fn set_device_pinned(&self, id: &str, pinned: bool) -> StoreResult<bool> {
        let conn = self.conn.lock()?;
        Ok(conn.execute(
            "UPDATE devices SET pinned = ?2 WHERE id = ?1",
            params![id, pinned as i64],
        )? == 1)
    }

    /// `secret = None` clears 2FA. Returns `true` if a row was updated.
    pub fn set_device_totp(&self, id: &str, secret: Option<&str>) -> StoreResult<bool> {
        let sealed = secret.map(|value| self.secrets.seal(value)).transpose()?;
        let conn = self.conn.lock()?;
        Ok(conn.execute(
            "UPDATE devices SET totp_secret = ?2 WHERE id = ?1",
            params![id, sealed],
        )? == 1)
    }

    /// Atomically replace a device's password hash (per-session password
    /// rotation). The previous password is invalidated immediately. Returns
    /// `true` if a row was updated.
    pub fn set_device_password_hash(&self, id: &str, password_hash: &str) -> StoreResult<bool> {
        let conn = self.conn.lock()?;
        Ok(conn.execute(
            "UPDATE devices SET password_hash = ?2 WHERE id = ?1",
            params![id, password_hash],
        )? == 1)
    }

    /// Atomic re-register: load the stored owner token, verify it in constant
    /// time, and update the mutable profile fields — all under one connection
    /// hold so a concurrent request cannot race the check against the update.
    /// `host_cert_b64 = None` keeps the existing certificate (no overwrite).
    pub fn reregister_device(
        &self,
        id: &str,
        name: &str,
        platform: &str,
        host_cert_b64: Option<&str>,
        expected_token: &str,
        last_seen: f64,
    ) -> StoreResult<ReregisterResult> {
        let conn = self.conn.lock()?;
        let stored: Option<String> = conn
            .query_row(
                "SELECT token FROM devices WHERE id = ?1",
                params![id],
                |row| row.get(0),
            )
            .optional()?;
        let Some(stored) = stored else {
            return Ok(ReregisterResult::NotFound);
        };
        // A token sealed under a different key can never match.
        let Ok(opened) = self.secrets.open(&stored) else {
            return Ok(ReregisterResult::InvalidToken);
        };
        let supplied = expected_token.trim();
        if supplied.is_empty() || !constant_time_eq(opened.as_bytes(), supplied.as_bytes()) {
            return Ok(ReregisterResult::InvalidToken);
        }
        let updated = conn.execute(
            "UPDATE devices
                SET name = ?2, platform = ?3, last_seen = ?4,
                    host_cert_b64 = COALESCE(?5, host_cert_b64)
             WHERE id = ?1 AND token = ?6",
            params![id, name, platform, last_seen, host_cert_b64, stored],
        )?;
        Ok(if updated == 1 {
            ReregisterResult::Ok
        } else {
            ReregisterResult::InvalidToken
        })
    }
}
