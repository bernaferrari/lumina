//! Persistent SQLite-backed registry for the relay: devices, sessions, support
//! codes, and the append-only session-history log.
//!
//! Replaces the former in-memory `HashMap` device registry plus the JSON file
//! that was periodically flushed. The store writes through on every mutation,
//! so the debounce/dirty machinery is obsolete. Ephemeral state (session auth
//! tokens, WebRTC signaling rooms, rate-limit buckets, session-activity timing)
//! remains in memory — only durable registry data lives here.
//!
//! Every method is synchronous and may block on SQLite I/O, so request
//! handlers never call it directly: they go through [`crate::state::AppState::db`],
//! which runs the closure on Tokio's blocking pool behind a bounded admission
//! semaphore. Every method returns a [`StoreResult`]: a saturated database is
//! a typed [`StoreError::Busy`] (HTTP 503) and any other failure is
//! [`StoreError::Internal`] (HTTP 500 with the cause logged). Nothing here
//! panics on pool exhaustion and no write failure is silently dropped.

use std::collections::HashMap;
use std::fmt;
use std::fs::OpenOptions;
use std::io::Write;
use std::path::Path;
use std::time::Duration;

use anyhow::{Context, Result};
use base64::Engine as _;
use chacha20poly1305::{
    aead::{Aead, Generate, KeyInit},
    ChaCha20Poly1305, Key, Nonce,
};
use r2d2::{Pool, PooledConnection};
use r2d2_sqlite::SqliteConnectionManager;
use rusqlite::{
    params, types::Type, Connection, ErrorCode, OptionalExtension, Row, TransactionBehavior,
};

use crate::state::{DeviceRecord, SessionLogEntry, MAX_SESSION_HISTORY};
use crate::util::constant_time_eq;

/// Failure of a durable-store operation.
#[derive(Debug)]
pub enum StoreError {
    /// The database is saturated: the connection pool or the bounded worker
    /// queue is exhausted, or SQLite reported `SQLITE_BUSY`/`SQLITE_LOCKED`.
    /// Transient — handlers answer `503 Service Unavailable`.
    Busy(String),
    /// Any other failure (I/O, corruption, constraint, AEAD). Handlers log the
    /// cause and answer `500 Internal Server Error`.
    Internal(anyhow::Error),
}

/// Result alias for every [`RelayStore`] / [`crate::sso_store::SsoStore`] call.
pub type StoreResult<T> = std::result::Result<T, StoreError>;

impl StoreError {
    pub fn busy(reason: impl Into<String>) -> Self {
        Self::Busy(reason.into())
    }

    pub fn internal(error: impl Into<anyhow::Error>) -> Self {
        Self::Internal(error.into())
    }

    pub fn is_busy(&self) -> bool {
        matches!(self, Self::Busy(_))
    }
}

impl fmt::Display for StoreError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Busy(reason) => write!(f, "relay database busy: {reason}"),
            Self::Internal(error) => write!(f, "relay database error: {error:#}"),
        }
    }
}

impl std::error::Error for StoreError {}

impl From<rusqlite::Error> for StoreError {
    fn from(error: rusqlite::Error) -> Self {
        match error.sqlite_error_code() {
            Some(ErrorCode::DatabaseBusy | ErrorCode::DatabaseLocked) => {
                Self::Busy(error.to_string())
            }
            _ => Self::Internal(error.into()),
        }
    }
}

impl From<r2d2::Error> for StoreError {
    fn from(error: r2d2::Error) -> Self {
        Self::Busy(format!("no database connection available: {error}"))
    }
}

impl From<anyhow::Error> for StoreError {
    fn from(error: anyhow::Error) -> Self {
        Self::Internal(error)
    }
}

/// Production connection-pool size. The async admission semaphore in
/// [`crate::state::AppState`] is sized to match, so a blocking worker almost
/// never waits on the pool itself.
pub const FILE_POOL_SIZE: u32 = 8;
/// How long a blocking worker may wait for a pooled connection before the
/// operation fails as [`StoreError::Busy`].
const POOL_CHECKOUT_TIMEOUT: Duration = Duration::from_millis(500);

/// Durable relay registry backed by a bounded SQLite connection pool.
pub struct RelayStore {
    conn: SqlitePool,
    secrets: SecretCipher,
}

/// Bounded SQLite pool. WAL allows concurrent readers while SQLite itself
/// serializes the short write transactions; unlike the old process-wide mutex,
/// an idle/read request does not block every other relay handler.
struct SqlitePool(Pool<SqliteConnectionManager>);

impl SqlitePool {
    fn file(path: &Path) -> Result<Self> {
        let manager = SqliteConnectionManager::file(path).with_init(configure_connection);
        let pool = Pool::builder()
            .max_size(FILE_POOL_SIZE)
            .connection_timeout(POOL_CHECKOUT_TIMEOUT)
            .build(manager)?;
        Ok(Self(pool))
    }

    fn memory() -> Result<Self> {
        // A normal `:memory:` database belongs to one connection, so tests use
        // a single pooled connection while production file stores use eight.
        let manager = SqliteConnectionManager::memory().with_init(configure_connection);
        Ok(Self(
            Pool::builder()
                .max_size(1)
                .connection_timeout(Duration::from_secs(5))
                .build(manager)?,
        ))
    }

    fn lock(&self) -> StoreResult<PooledConnection<SqliteConnectionManager>> {
        Ok(self.0.get()?)
    }

    fn max_size(&self) -> u32 {
        self.0.max_size()
    }
}

/// Shared by the registry and the SSO store (same database file).
pub(crate) fn configure_connection(connection: &mut Connection) -> rusqlite::Result<()> {
    connection.execute_batch(
        "PRAGMA journal_mode = WAL;
         PRAGMA synchronous = NORMAL;
         PRAGMA busy_timeout = 1000;",
    )
}

const SEALED_PREFIX: &str = "lfsec:v1:";
const SECRET_KEY_LEN: usize = 32;
const SECRET_NONCE_LEN: usize = 12;

/// AEAD wrapper for credentials that must survive relay restarts. The key is
/// deliberately kept outside SQLite, supplied by `RELAY_STATE_KEY` or stored in
/// an owner-only sidecar file.
struct SecretCipher {
    cipher: ChaCha20Poly1305,
}

impl SecretCipher {
    fn random() -> Self {
        let key = Key::generate();
        Self {
            cipher: ChaCha20Poly1305::new(&key),
        }
    }

    fn for_store(path: &Path) -> Result<Self> {
        if let Ok(encoded) = std::env::var("RELAY_STATE_KEY") {
            return Self::from_encoded(encoded.trim())
                .context("RELAY_STATE_KEY must be base64-encoded 32-byte key material");
        }

        let key_path = std::env::var_os("RELAY_STATE_KEY_FILE")
            .map(std::path::PathBuf::from)
            .unwrap_or_else(|| path.with_extension("key"));
        match std::fs::read_to_string(&key_path) {
            Ok(encoded) => Self::from_encoded(encoded.trim())
                .with_context(|| format!("reading relay state key at {}", key_path.display())),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
                let key = Key::generate();
                let encoded = base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(key);
                let mut options = OpenOptions::new();
                options.write(true).create_new(true);
                #[cfg(unix)]
                {
                    use std::os::unix::fs::OpenOptionsExt;
                    options.mode(0o600);
                }
                match options.open(&key_path) {
                    Ok(mut file) => {
                        file.write_all(encoded.as_bytes()).with_context(|| {
                            format!("writing relay state key at {}", key_path.display())
                        })?;
                        file.sync_all()?;
                        Self::from_encoded(&encoded)
                    }
                    Err(race) if race.kind() == std::io::ErrorKind::AlreadyExists => {
                        let encoded = std::fs::read_to_string(&key_path)?;
                        Self::from_encoded(encoded.trim())
                    }
                    Err(error) => Err(error).with_context(|| {
                        format!("creating relay state key at {}", key_path.display())
                    }),
                }
            }
            Err(error) => Err(error)
                .with_context(|| format!("reading relay state key at {}", key_path.display())),
        }
    }

    fn from_encoded(encoded: &str) -> Result<Self> {
        let key = base64::engine::general_purpose::URL_SAFE_NO_PAD
            .decode(encoded)
            .or_else(|_| base64::engine::general_purpose::STANDARD.decode(encoded))?;
        anyhow::ensure!(
            key.len() == SECRET_KEY_LEN,
            "relay state key decoded to {} bytes, expected {SECRET_KEY_LEN}",
            key.len()
        );
        Ok(Self {
            cipher: ChaCha20Poly1305::new(&Key::try_from(&key[..])?),
        })
    }

    fn seal(&self, plaintext: &str) -> Result<String> {
        let nonce = Nonce::generate();
        let ciphertext = self
            .cipher
            .encrypt(&nonce, plaintext.as_bytes())
            .map_err(|_| anyhow::anyhow!("failed to seal relay secret"))?;
        let mut record = Vec::with_capacity(SECRET_NONCE_LEN + ciphertext.len());
        record.extend_from_slice(&nonce);
        record.extend_from_slice(&ciphertext);
        Ok(format!(
            "{SEALED_PREFIX}{}",
            base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(record)
        ))
    }

    fn open(&self, value: &str) -> Result<String> {
        let Some(encoded) = value.strip_prefix(SEALED_PREFIX) else {
            // Legacy plaintext is accepted only long enough for the startup
            // migration to rewrite it under AEAD.
            return Ok(value.to_string());
        };
        let record = base64::engine::general_purpose::URL_SAFE_NO_PAD.decode(encoded)?;
        anyhow::ensure!(
            record.len() > SECRET_NONCE_LEN,
            "sealed relay secret is truncated"
        );
        let plaintext = self
            .cipher
            .decrypt(
                &Nonce::try_from(&record[..SECRET_NONCE_LEN])?,
                &record[SECRET_NONCE_LEN..],
            )
            .map_err(|_| anyhow::anyhow!("relay secret authentication failed"))?;
        String::from_utf8(plaintext).context("relay secret is not UTF-8")
    }
}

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

/// Live metadata for a session row (status reporting + post-restart hydrate).
pub struct SessionRecord {
    pub session_id: String,
    pub device_id: String,
    pub token: String,
    pub transport: String,
    pub started_at: f64,
    pub ended_at: Option<f64>,
}

/// A persisted session-transfer (handoff) request. `status` is one of
/// `"pending"`, `"accepted"`, `"declined"`, or `"superseded"`.
pub struct TransferRecord {
    pub transfer_id: String,
    pub session_id: String,
    pub from_device: String,
    pub to_device: String,
    pub message: String,
    pub status: String,
    pub created_at: f64,
    pub new_session_id: String,
    pub new_session_token: String,
}

const DEVICE_COLUMNS: &str = "id, name, platform, public_key, password_hash, token,
                    agreed_transport, host_cert_b64, totp_secret, pinned, last_seen";

/// `true` when the error is a PRIMARY KEY / UNIQUE violation (id collision).
fn is_constraint_violation(error: &rusqlite::Error) -> bool {
    error.sqlite_error_code() == Some(ErrorCode::ConstraintViolation)
}

impl RelayStore {
    /// Open (or create) the registry file and ensure the schema.
    pub fn open(path: &Path) -> Result<Self> {
        if let Some(parent) = path.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        let secrets = SecretCipher::for_store(path)?;
        let conn = SqlitePool::file(path)
            .with_context(|| format!("opening relay store at {}", path.display()))?;
        let initial = conn.lock()?;
        Self::init(&initial)?;
        drop(initial);
        let store = Self { conn, secrets };
        store.migrate_plaintext_secrets()?;
        Ok(store)
    }

    /// Isolated in-memory store for tests (also used by the integration tests in
    /// `tests/relay_unit.rs`, so it is not gated to `cfg(test)`).
    pub fn in_memory() -> Result<Self> {
        let conn = SqlitePool::memory()?;
        let initial = conn.lock()?;
        Self::init(&initial)?;
        drop(initial);
        Ok(Self {
            conn,
            secrets: SecretCipher::random(),
        })
    }

    /// Number of pooled connections; the async admission gate is sized to it.
    pub fn max_connections(&self) -> u32 {
        self.conn.max_size()
    }

    /// Test hook for the integration tests (e.g. installing failure-injection
    /// triggers). Not used by the relay itself.
    #[doc(hidden)]
    pub fn execute_batch_for_tests(&self, sql: &str) -> StoreResult<()> {
        self.conn.lock()?.execute_batch(sql)?;
        Ok(())
    }

    /// Encrypt secret columns created by relay versions that predate the AEAD
    /// store. The transaction is idempotent and runs before the store is made
    /// available to request handlers.
    fn migrate_plaintext_secrets(&self) -> Result<()> {
        let mut conn = self.conn.lock()?;
        let transaction = conn.transaction()?;

        {
            let mut statement =
                transaction.prepare("SELECT id, token, totp_secret FROM devices")?;
            let rows = statement
                .query_map([], |row| {
                    Ok((
                        row.get::<_, String>(0)?,
                        row.get::<_, String>(1)?,
                        row.get::<_, Option<String>>(2)?,
                    ))
                })?
                .collect::<rusqlite::Result<Vec<_>>>()?;
            drop(statement);
            for (id, token, totp) in rows {
                let sealed_token = if token.starts_with(SEALED_PREFIX) {
                    token
                } else {
                    self.secrets.seal(&token)?
                };
                let sealed_totp = match totp {
                    Some(value) if !value.starts_with(SEALED_PREFIX) => {
                        Some(self.secrets.seal(&value)?)
                    }
                    value => value,
                };
                transaction.execute(
                    "UPDATE devices SET token = ?2, totp_secret = ?3 WHERE id = ?1",
                    params![id, sealed_token, sealed_totp],
                )?;
            }
        }

        migrate_column(
            &transaction,
            &self.secrets,
            "sessions",
            "session_id",
            "token",
        )?;
        migrate_column(
            &transaction,
            &self.secrets,
            "session_transfers",
            "transfer_id",
            "new_session_token",
        )?;
        transaction.commit()?;
        Ok(())
    }

    fn init(conn: &Connection) -> Result<()> {
        conn.execute_batch(
            "CREATE TABLE IF NOT EXISTS devices (
                 id               TEXT PRIMARY KEY,
                 name             TEXT NOT NULL,
                 platform         TEXT NOT NULL,
                 public_key       TEXT NOT NULL,
                 password_hash    TEXT NOT NULL,
                 token            TEXT NOT NULL,
                 agreed_transport TEXT NOT NULL,
                 host_cert_b64    TEXT,
                 totp_secret      TEXT,
                 pinned           INTEGER NOT NULL,
                 last_seen        REAL NOT NULL
             );
             CREATE TABLE IF NOT EXISTS sessions (
                 session_id TEXT PRIMARY KEY,
                 device_id  TEXT NOT NULL,
                 token      TEXT NOT NULL,
                 transport  TEXT NOT NULL,
                 started_at REAL NOT NULL,
                 ended_at   REAL
             );
             CREATE TABLE IF NOT EXISTS support_codes (
                 code          TEXT PRIMARY KEY,
                 device_id     TEXT NOT NULL,
                 password_hash TEXT NOT NULL,
                 expires       REAL NOT NULL
             );
            CREATE TABLE IF NOT EXISTS session_history (
                id             INTEGER PRIMARY KEY AUTOINCREMENT,
                timestamp      REAL NOT NULL,
                device_id      TEXT NOT NULL,
                viewer_ip_hash TEXT NOT NULL,
                session_id     TEXT NOT NULL,
                transport      TEXT NOT NULL,
                started_at     REAL NOT NULL,
                ended_at       REAL,
                notes          TEXT NOT NULL DEFAULT '',
                tags           TEXT NOT NULL DEFAULT ''
            );
             CREATE INDEX IF NOT EXISTS idx_session_history_session_id
                 ON session_history(session_id);
             CREATE TABLE IF NOT EXISTS session_transfers (
                 transfer_id TEXT PRIMARY KEY,
                 session_id  TEXT NOT NULL,
                 from_device TEXT NOT NULL,
                 to_device   TEXT NOT NULL,
                 message     TEXT NOT NULL DEFAULT '',
                 status      TEXT NOT NULL,
                 created_at  REAL NOT NULL,
                 new_session_id    TEXT NOT NULL DEFAULT '',
                 new_session_token TEXT NOT NULL DEFAULT ''
             );
             CREATE INDEX IF NOT EXISTS idx_session_transfers_session_id
                 ON session_transfers(session_id);",
        )?;
        // Idempotent column migration for pre-existing databases.
        ensure_column(conn, "session_history", "notes", "TEXT NOT NULL DEFAULT ''")?;
        ensure_column(conn, "session_history", "tags", "TEXT NOT NULL DEFAULT ''")?;
        ensure_column(
            conn,
            "session_transfers",
            "new_session_id",
            "TEXT NOT NULL DEFAULT ''",
        )?;
        ensure_column(
            conn,
            "session_transfers",
            "new_session_token",
            "TEXT NOT NULL DEFAULT ''",
        )?;
        // Registration provenance. `created_at = 0` marks rows that predate
        // this column (or were imported): they are never treated as
        // never-used and pruned. `registered_from` is a hash of the
        // registering network (IPv4 /32 or IPv6 /64), never a raw address.
        ensure_column(conn, "devices", "created_at", "REAL NOT NULL DEFAULT 0")?;
        ensure_column(
            conn,
            "devices",
            "registered_from",
            "TEXT NOT NULL DEFAULT ''",
        )?;
        conn.execute_batch(
            "CREATE INDEX IF NOT EXISTS idx_devices_registered_from
                 ON devices(registered_from, created_at);",
        )?;
        Ok(())
    }

    /// One-shot import of a legacy `devices.json` into the SQLite registry,
    /// then rename the file aside so it is never re-imported. No-op when the
    /// legacy file is absent.
    pub fn migrate_from_json(&self, json_path: &Path) -> Result<()> {
        if !json_path.exists() {
            return Ok(());
        }
        let raw = std::fs::read_to_string(json_path)
            .with_context(|| format!("reading legacy {}", json_path.display()))?;
        let devices: HashMap<String, DeviceRecord> = serde_json::from_str(&raw)
            .with_context(|| format!("parsing legacy {}", json_path.display()))?;
        let mut count = 0usize;
        for (id, mut record) in devices {
            if record.id.is_empty() {
                record.id.clone_from(&id);
            }
            self.upsert_device(&record)
                .with_context(|| format!("importing legacy device {}", record.id))?;
            count += 1;
        }
        let bak = json_path.with_extension("bak");
        std::fs::rename(json_path, &bak)
            .with_context(|| format!("renaming {} to {}", json_path.display(), bak.display()))?;
        tracing::info!(
            "migrated {count} device(s) from {} into SQLite",
            json_path.display()
        );
        Ok(())
    }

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

    // --- sessions (durable ledger) -----------------------------------------

    /// Insert (or refresh) a session row. On conflict the token is updated and
    /// any prior `ended_at` is cleared, but `started_at`/`device_id` are kept.
    pub fn insert_session(
        &self,
        session_id: &str,
        device_id: &str,
        token: &str,
        transport: &str,
        started_at: f64,
    ) -> StoreResult<()> {
        let token = self.secrets.seal(token)?;
        let conn = self.conn.lock()?;
        conn.execute(
            "INSERT INTO sessions (session_id, device_id, token, transport, started_at, ended_at)
             VALUES (?1, ?2, ?3, ?4, ?5, NULL)
             ON CONFLICT(session_id) DO UPDATE SET
                 token = excluded.token,
                 ended_at = NULL",
            params![session_id, device_id, token, transport, started_at],
        )?;
        Ok(())
    }

    /// Open a session durably: the ledger row and its session-history entry
    /// are written in one transaction, so either both exist or neither does.
    pub fn insert_session_with_log(
        &self,
        session_id: &str,
        device_id: &str,
        token: &str,
        transport: &str,
        started_at: f64,
        entry: &SessionLogEntry,
    ) -> StoreResult<()> {
        let token = self.secrets.seal(token)?;
        let tags = serde_json::to_string(&entry.tags).map_err(anyhow::Error::from)?;
        let mut conn = self.conn.lock()?;
        let tx = conn.transaction()?;
        tx.execute(
            "INSERT INTO sessions (session_id, device_id, token, transport, started_at, ended_at)
             VALUES (?1, ?2, ?3, ?4, ?5, NULL)
             ON CONFLICT(session_id) DO UPDATE SET
                 token = excluded.token,
                 ended_at = NULL",
            params![session_id, device_id, token, transport, started_at],
        )?;
        insert_log_row(&tx, entry, &tags)?;
        tx.commit()?;
        Ok(())
    }

    pub fn get_session(&self, session_id: &str) -> StoreResult<Option<SessionRecord>> {
        let conn = self.conn.lock()?;
        Ok(conn
            .query_row(
                "SELECT session_id, device_id, token, transport, started_at, ended_at
                 FROM sessions WHERE session_id = ?1",
                params![session_id],
                |row| row_to_session(row, &self.secrets),
            )
            .optional()?)
    }

    /// All sessions that have not been stamped `ended_at` — used to rehydrate
    /// the in-memory auth cache after a relay process restart.
    pub fn list_open_sessions(&self) -> StoreResult<Vec<SessionRecord>> {
        let conn = self.conn.lock()?;
        let mut stmt = conn.prepare(
            "SELECT session_id, device_id, token, transport, started_at, ended_at
             FROM sessions WHERE ended_at IS NULL",
        )?;
        let rows = stmt.query_map([], |row| row_to_session(row, &self.secrets))?;
        collect_decodable(rows, "session")
    }

    /// Stamp `ended_at` on a still-open session row (idempotent).
    pub fn end_session(&self, session_id: &str, ended_at: f64) -> StoreResult<()> {
        let conn = self.conn.lock()?;
        conn.execute(
            "UPDATE sessions SET ended_at = ?2
             WHERE session_id = ?1 AND ended_at IS NULL",
            params![session_id, ended_at],
        )?;
        Ok(())
    }

    // --- support codes -----------------------------------------------------

    /// Store a support code. Uses a plain `INSERT`, so a code that is already
    /// taken is never overwritten (which would silently re-point another
    /// device's live code). Returns `false` on a code collision so the caller
    /// can retry with a fresh code.
    pub fn insert_support_code(
        &self,
        code: &str,
        device_id: &str,
        password_hash: &str,
        expires: f64,
    ) -> StoreResult<bool> {
        let conn = self.conn.lock()?;
        match conn.execute(
            "INSERT INTO support_codes (code, device_id, password_hash, expires)
             VALUES (?1, ?2, ?3, ?4)",
            params![code, device_id, password_hash, expires],
        ) {
            Ok(_) => Ok(true),
            Err(error) if is_constraint_violation(&error) => Ok(false),
            Err(error) => Err(error.into()),
        }
    }

    pub fn support_code_exists(&self, code: &str) -> StoreResult<bool> {
        let conn = self.conn.lock()?;
        Ok(conn
            .query_row(
                "SELECT 1 FROM support_codes WHERE code = ?1",
                params![code],
                |_| Ok(()),
            )
            .optional()?
            .is_some())
    }

    /// Atomically redeem a single-use support code that is still valid at
    /// `now`. One `DELETE … RETURNING` statement both checks the expiry and
    /// consumes the row, so two concurrent redeemers on different pooled
    /// connections can never both win: SQLite serializes the writes and the
    /// loser's DELETE matches no row. An expired code is never returned (it is
    /// left for the eviction sweep). Returns `(device_id, password_hash,
    /// expires)`.
    pub fn take_support_code(
        &self,
        code: &str,
        now: f64,
    ) -> StoreResult<Option<(String, String, f64)>> {
        let conn = self.conn.lock()?;
        Ok(conn
            .query_row(
                "DELETE FROM support_codes WHERE code = ?1 AND expires > ?2
                 RETURNING device_id, password_hash, expires",
                params![code, now],
                |row| {
                    Ok((
                        row.get::<_, String>(0)?,
                        row.get::<_, String>(1)?,
                        row.get::<_, f64>(2)?,
                    ))
                },
            )
            .optional()?)
    }

    pub fn prune_expired_support_codes(&self, now: f64) -> StoreResult<usize> {
        let conn = self.conn.lock()?;
        Ok(conn.execute(
            "DELETE FROM support_codes WHERE expires <= ?1",
            params![now],
        )?)
    }

    // --- session history ---------------------------------------------------

    pub fn insert_session_log(&self, entry: &SessionLogEntry) -> StoreResult<()> {
        let tags = serde_json::to_string(&entry.tags).map_err(anyhow::Error::from)?;
        let mut conn = self.conn.lock()?;
        let tx = conn.transaction()?;
        insert_log_row(&tx, entry, &tags)?;
        tx.commit()?;
        Ok(())
    }

    /// Newest-first history rows (capped at `limit`).
    pub fn recent_session_logs(&self, limit: usize) -> StoreResult<Vec<SessionLogEntry>> {
        let conn = self.conn.lock()?;
        let mut stmt = conn.prepare(
            "SELECT timestamp, device_id, viewer_ip_hash, session_id, transport, started_at, ended_at, notes, tags
             FROM session_history ORDER BY id DESC LIMIT ?1",
        )?;
        let rows = stmt
            .query_map(params![limit as i64], row_to_log)?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        Ok(rows)
    }

    /// Newest-first history rows belonging to one authenticated device.
    pub fn recent_session_logs_for_device(
        &self,
        device_id: &str,
        limit: usize,
    ) -> StoreResult<Vec<SessionLogEntry>> {
        let conn = self.conn.lock()?;
        let mut stmt = conn.prepare(
            "SELECT timestamp, device_id, viewer_ip_hash, session_id, transport, started_at, ended_at, notes, tags
             FROM session_history WHERE device_id = ?1 ORDER BY id DESC LIMIT ?2",
        )?;
        let rows = stmt
            .query_map(params![device_id, limit as i64], row_to_log)?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        Ok(rows)
    }

    /// Newest matching row for a session id.
    pub fn find_session_log(&self, session_id: &str) -> StoreResult<Option<SessionLogEntry>> {
        let conn = self.conn.lock()?;
        Ok(conn
            .query_row(
                "SELECT timestamp, device_id, viewer_ip_hash, session_id, transport, started_at, ended_at, notes, tags
                 FROM session_history WHERE session_id = ?1 ORDER BY id DESC LIMIT 1",
                params![session_id],
                row_to_log,
            )
            .optional()?)
    }

    /// Finalize `ended_at` for every still-open row whose session was pruned.
    pub fn finalize_session_logs(&self, session_ids: &[String], ended_at: f64) -> StoreResult<()> {
        if session_ids.is_empty() {
            return Ok(());
        }
        let mut conn = self.conn.lock()?;
        let tx = conn.transaction()?;
        for id in session_ids {
            tx.execute(
                "UPDATE session_history SET ended_at = ?2
                 WHERE session_id = ?1 AND ended_at IS NULL",
                params![id, ended_at],
            )?;
        }
        tx.commit()?;
        Ok(())
    }

    /// Update notes and/or tags on the newest history row for a session. Only
    /// the supplied fields are written; the other is left untouched. Returns
    /// `true` when a row was updated.
    pub fn update_session_notes(
        &self,
        session_id: &str,
        notes: Option<&str>,
        tags: Option<&[String]>,
    ) -> StoreResult<bool> {
        let tags_json = tags
            .map(serde_json::to_string)
            .transpose()
            .map_err(anyhow::Error::from)?;
        let conn = self.conn.lock()?;
        let newest = "id = (SELECT id FROM session_history
                       WHERE session_id = ?1 ORDER BY id DESC LIMIT 1)";
        let updated = match (notes, tags_json) {
            (Some(n), Some(t)) => conn.execute(
                &format!("UPDATE session_history SET notes = ?2, tags = ?3 WHERE {newest}"),
                params![session_id, n, t],
            )?,
            (Some(n), None) => conn.execute(
                &format!("UPDATE session_history SET notes = ?2 WHERE {newest}"),
                params![session_id, n],
            )?,
            (None, Some(t)) => conn.execute(
                &format!("UPDATE session_history SET tags = ?2 WHERE {newest}"),
                params![session_id, t],
            )?,
            (None, None) => 0,
        };
        Ok(updated == 1)
    }

    // --- session transfers (handoff ledger) -------------------------------

    /// Record a new session transfer as `pending`. Idempotent per `transfer_id`
    /// (a re-insert replaces the row).
    pub fn record_transfer(&self, record: &TransferRecord) -> StoreResult<()> {
        let new_session_token = self.secrets.seal(&record.new_session_token)?;
        let conn = self.conn.lock()?;
        conn.execute(
            "INSERT OR REPLACE INTO session_transfers
                (transfer_id, session_id, from_device, to_device, message, status, created_at,
                 new_session_id, new_session_token)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)",
            params![
                record.transfer_id,
                record.session_id,
                record.from_device,
                record.to_device,
                record.message,
                record.status,
                record.created_at,
                record.new_session_id,
                new_session_token
            ],
        )?;
        Ok(())
    }

    /// Fetch a transfer by id.
    pub fn get_transfer(&self, transfer_id: &str) -> StoreResult<Option<TransferRecord>> {
        let conn = self.conn.lock()?;
        Ok(conn
            .query_row(
                "SELECT transfer_id, session_id, from_device, to_device, message, status, created_at,
                        new_session_id, new_session_token
                 FROM session_transfers WHERE transfer_id = ?1",
                params![transfer_id],
                |row| row_to_transfer(row, &self.secrets),
            )
            .optional()?)
    }

    /// Every pending transfer targeting `to_device` (newest-first), so a viewer
    /// can poll for incoming handoffs.
    pub fn pending_transfers_for(&self, to_device: &str) -> StoreResult<Vec<TransferRecord>> {
        let conn = self.conn.lock()?;
        let mut stmt = conn.prepare(
            "SELECT transfer_id, session_id, from_device, to_device, message, status, created_at,
                    new_session_id, new_session_token
             FROM session_transfers WHERE to_device = ?1 AND status = 'pending'
             ORDER BY created_at DESC",
        )?;
        let rows = stmt.query_map(params![to_device], |row| {
            row_to_transfer(row, &self.secrets)
        })?;
        collect_decodable(rows, "transfer")
    }

    /// Advance a transfer's status. Only the first caller wins (the row must
    /// still be `pending`), preventing a double-accept/double-decline. Returns
    /// `true` when a row was updated.
    pub fn update_transfer_status(&self, transfer_id: &str, status: &str) -> StoreResult<bool> {
        let conn = self.conn.lock()?;
        Ok(conn.execute(
            "UPDATE session_transfers SET status = ?2
             WHERE transfer_id = ?1 AND status = 'pending'",
            params![transfer_id, status],
        )? == 1)
    }

    /// Mark every still-pending transfer for a session as superseded (e.g. when
    /// the session ends). Returns the count of rows updated.
    pub fn supersede_transfers_for_session(&self, session_id: &str) -> StoreResult<usize> {
        let conn = self.conn.lock()?;
        Ok(conn.execute(
            "UPDATE session_transfers SET status = 'superseded'
             WHERE session_id = ?1 AND status = 'pending'",
            params![session_id],
        )?)
    }

    /// Recent transfers for a session (newest-first), used to surface handoffs
    /// alongside the session-history log.
    pub fn transfers_for_session(&self, session_id: &str) -> StoreResult<Vec<TransferRecord>> {
        let conn = self.conn.lock()?;
        let mut stmt = conn.prepare(
            "SELECT transfer_id, session_id, from_device, to_device, message, status, created_at,
                    new_session_id, new_session_token
             FROM session_transfers WHERE session_id = ?1
             ORDER BY created_at DESC",
        )?;
        let rows = stmt.query_map(params![session_id], |row| {
            row_to_transfer(row, &self.secrets)
        })?;
        collect_decodable(rows, "transfer")
    }
}

/// Append one session-history row and trim the log to the newest
/// [`MAX_SESSION_HISTORY`] rows, inside the caller's transaction.
fn insert_log_row(
    tx: &rusqlite::Transaction<'_>,
    entry: &SessionLogEntry,
    tags_json: &str,
) -> rusqlite::Result<()> {
    tx.execute(
        "INSERT INTO session_history
            (timestamp, device_id, viewer_ip_hash, session_id, transport, started_at, ended_at, notes, tags)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)",
        params![
            entry.timestamp,
            entry.device_id,
            entry.viewer_ip_hash,
            entry.session_id,
            entry.transport,
            entry.started_at,
            entry.ended_at,
            entry.notes,
            tags_json,
        ],
    )?;
    tx.execute(
        "DELETE FROM session_history
         WHERE id NOT IN (
             SELECT id FROM session_history ORDER BY id DESC LIMIT ?1
         )",
        params![MAX_SESSION_HISTORY as i64],
    )?;
    Ok(())
}

/// Collect query rows, skipping (with a warning) individual rows whose sealed
/// secret cannot be opened — e.g. rows written under a rotated state key — so
/// one undecryptable row cannot take a whole listing down. Genuine SQLite
/// failures still propagate.
fn collect_decodable<T>(
    rows: impl Iterator<Item = rusqlite::Result<T>>,
    kind: &str,
) -> StoreResult<Vec<T>> {
    let mut out = Vec::new();
    for row in rows {
        match row {
            Ok(value) => out.push(value),
            Err(rusqlite::Error::FromSqlConversionFailure(column, _, error)) => {
                tracing::warn!("skipping undecodable {kind} row (column {column}): {error}");
            }
            Err(error) => return Err(error.into()),
        }
    }
    Ok(out)
}

fn row_to_session(row: &Row<'_>, secrets: &SecretCipher) -> rusqlite::Result<SessionRecord> {
    Ok(SessionRecord {
        session_id: row.get(0)?,
        device_id: row.get(1)?,
        token: decode_secret(row, 2, secrets)?,
        transport: row.get(3)?,
        started_at: row.get(4)?,
        ended_at: row.get(5)?,
    })
}

fn row_to_device(row: &Row<'_>, secrets: &SecretCipher) -> rusqlite::Result<DeviceRecord> {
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

fn row_to_log(row: &Row<'_>) -> rusqlite::Result<SessionLogEntry> {
    let tags_json: String = row.get(8)?;
    let tags: Vec<String> = serde_json::from_str(&tags_json).unwrap_or_default();
    Ok(SessionLogEntry {
        timestamp: row.get(0)?,
        device_id: row.get(1)?,
        viewer_ip_hash: row.get(2)?,
        session_id: row.get(3)?,
        transport: row.get(4)?,
        started_at: row.get(5)?,
        ended_at: row.get(6)?,
        notes: row.get(7)?,
        tags,
    })
}

fn row_to_transfer(row: &Row<'_>, secrets: &SecretCipher) -> rusqlite::Result<TransferRecord> {
    Ok(TransferRecord {
        transfer_id: row.get(0)?,
        session_id: row.get(1)?,
        from_device: row.get(2)?,
        to_device: row.get(3)?,
        message: row.get(4)?,
        status: row.get(5)?,
        created_at: row.get(6)?,
        new_session_id: row.get(7)?,
        new_session_token: decode_secret(row, 8, secrets)?,
    })
}

fn decode_secret(row: &Row<'_>, column: usize, secrets: &SecretCipher) -> rusqlite::Result<String> {
    let value: String = row.get(column)?;
    secrets.open(&value).map_err(|error| {
        rusqlite::Error::FromSqlConversionFailure(column, Type::Text, error.into())
    })
}

fn decode_optional_secret(
    row: &Row<'_>,
    column: usize,
    secrets: &SecretCipher,
) -> rusqlite::Result<Option<String>> {
    let value: Option<String> = row.get(column)?;
    value
        .map(|secret| {
            secrets.open(&secret).map_err(|error| {
                rusqlite::Error::FromSqlConversionFailure(column, Type::Text, error.into())
            })
        })
        .transpose()
}

fn migrate_column(
    transaction: &rusqlite::Transaction<'_>,
    secrets: &SecretCipher,
    table: &str,
    id_column: &str,
    secret_column: &str,
) -> Result<()> {
    let sql = format!("SELECT {id_column}, {secret_column} FROM {table}");
    let mut statement = transaction.prepare(&sql)?;
    let rows = statement
        .query_map([], |row| {
            Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    drop(statement);
    let update = format!("UPDATE {table} SET {secret_column} = ?2 WHERE {id_column} = ?1");
    for (id, value) in rows {
        if !value.is_empty() && !value.starts_with(SEALED_PREFIX) {
            transaction.execute(&update, params![id, secrets.seal(&value)?])?;
        }
    }
    Ok(())
}

/// Add a column to an existing table if it is absent (idempotent migration so a
/// pre-existing database gains the new `session_history` columns in place).
fn ensure_column(conn: &Connection, table: &str, column: &str, definition: &str) -> Result<()> {
    let present = conn
        .prepare(&format!("PRAGMA table_info({table})"))?
        .query_map([], |row| row.get::<_, String>(1))?
        .filter_map(Result::ok)
        .any(|name| name == column);
    if !present {
        conn.execute_batch(&format!(
            "ALTER TABLE {table} ADD COLUMN {column} {definition};"
        ))?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::state::DeviceRecord;

    fn rec(id: &str, name: &str, pinned: bool, totp: Option<&str>) -> DeviceRecord {
        DeviceRecord {
            id: id.into(),
            name: name.into(),
            platform: "macos".into(),
            public_key: "pk".into(),
            password_hash: "hash".into(),
            token: "tok".into(),
            agreed_transport: "WEBRTC".into(),
            host_cert_b64: Some("cert".into()),
            last_seen: 42.0,
            pinned,
            totp_secret: totp.map(str::to_string),
        }
    }

    fn log(session_id: &str, device_id: &str, timestamp: f64) -> SessionLogEntry {
        SessionLogEntry {
            timestamp,
            device_id: device_id.into(),
            viewer_ip_hash: "hash".into(),
            session_id: session_id.into(),
            transport: "WEBRTC".into(),
            started_at: timestamp,
            ended_at: None,
            notes: String::new(),
            tags: Vec::new(),
        }
    }

    fn temp_db(tag: &str) -> std::path::PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "lumina-store-{tag}-{}-{}",
            std::process::id(),
            uuid::Uuid::new_v4()
        ));
        std::fs::create_dir_all(&dir).unwrap();
        dir.join("relay.db")
    }

    #[test]
    fn durable_credentials_are_aead_sealed_and_open_transparently() {
        let store = RelayStore::in_memory().unwrap();
        let device = rec("123456789", "sealed", false, Some("JBSWY3DPEHPK3PXP"));
        store.upsert_device(&device).unwrap();
        store
            .insert_session("session-1", &device.id, "session-token", "quic", 1.0)
            .unwrap();

        let conn = store.conn.lock().unwrap();
        let (raw_token, raw_totp): (String, String) = conn
            .query_row(
                "SELECT token, totp_secret FROM devices WHERE id = ?1",
                params![device.id],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .unwrap();
        let raw_session: String = conn
            .query_row(
                "SELECT token FROM sessions WHERE session_id = 'session-1'",
                [],
                |row| row.get(0),
            )
            .unwrap();
        drop(conn);

        assert!(raw_token.starts_with(SEALED_PREFIX));
        assert!(raw_totp.starts_with(SEALED_PREFIX));
        assert!(raw_session.starts_with(SEALED_PREFIX));
        assert!(!raw_token.contains(&device.token));
        let stored = store.get_device(&device.id).unwrap().unwrap();
        assert_eq!(stored.token, device.token);
        assert_eq!(stored.totp_secret, device.totp_secret);
        assert_eq!(
            store.get_session("session-1").unwrap().unwrap().token,
            "session-token"
        );
    }

    #[test]
    fn device_roundtrip_preserves_all_fields() {
        let store = RelayStore::in_memory().unwrap();
        store
            .upsert_device(&rec("111111111", "host", true, Some("SECRET")))
            .unwrap();
        let got = store.get_device("111111111").unwrap().unwrap();
        assert_eq!(got.name, "host");
        assert!(got.pinned);
        assert_eq!(got.totp_secret.as_deref(), Some("SECRET"));
        assert_eq!(got.host_cert_b64.as_deref(), Some("cert"));
        assert_eq!(got.last_seen, 42.0);
        assert!(store.device_exists("111111111").unwrap());
        assert!(!store.device_exists("nope").unwrap());
        assert!(store.device_last_seen("111111111").unwrap().is_some());

        // Mutations write through.
        assert!(store.set_device_pinned("111111111", false).unwrap());
        assert!(store.set_device_totp("111111111", None).unwrap());
        assert!(store.set_device_last_seen("111111111", 99.0).unwrap());
        let got = store.get_device("111111111").unwrap().unwrap();
        assert!(!got.pinned);
        assert!(got.totp_secret.is_none());
        assert_eq!(got.last_seen, 99.0);
        // Non-existent target -> no row touched.
        assert!(!store.set_device_pinned("zzz", true).unwrap());
    }

    #[test]
    fn password_rotation_overwrites_hash() {
        let store = RelayStore::in_memory().unwrap();
        store
            .upsert_device(&rec("333333333", "host", false, None))
            .unwrap();
        let original = store.get_device("333333333").unwrap().unwrap();
        assert_eq!(original.password_hash, "hash");

        // Rotate to a real scrypt hash; the previous value is gone immediately.
        let new_hash = crate::auth::hash_password("new-secret");
        assert!(store
            .set_device_password_hash("333333333", &new_hash)
            .unwrap());
        let rotated = store.get_device("333333333").unwrap().unwrap();
        assert_eq!(rotated.password_hash, new_hash);
        assert!(crate::auth::verify_password(
            "new-secret",
            &rotated.password_hash
        ));
        assert!(!crate::auth::verify_password(
            "stale-secret",
            &rotated.password_hash
        ));

        // Unknown device -> no row touched.
        assert!(!store
            .set_device_password_hash("missing", &new_hash)
            .unwrap());
    }

    #[test]
    fn reregister_is_atomic_and_token_gated() {
        let store = RelayStore::in_memory().unwrap();
        store
            .upsert_device(&rec("777777777", "owner", false, None))
            .unwrap();
        // Wrong token -> rejected, no mutation.
        assert_eq!(
            store
                .reregister_device("777777777", "evil", "linux", None, "wrong", 1.0)
                .unwrap(),
            ReregisterResult::InvalidToken
        );
        assert_eq!(
            store.get_device("777777777").unwrap().unwrap().name,
            "owner"
        );
        // Correct token -> updated; host_cert kept when None supplied.
        assert_eq!(
            store
                .reregister_device("777777777", "owner2", "ios", None, "tok", 2.0)
                .unwrap(),
            ReregisterResult::Ok
        );
        let got = store.get_device("777777777").unwrap().unwrap();
        assert_eq!(got.name, "owner2");
        assert_eq!(got.platform, "ios");
        assert_eq!(got.last_seen, 2.0);
        assert_eq!(got.host_cert_b64.as_deref(), Some("cert"));
        // Unknown id -> NotFound (caller creates fresh).
        assert_eq!(
            store
                .reregister_device("000000000", "x", "y", None, "tok", 0.0)
                .unwrap(),
            ReregisterResult::NotFound
        );
    }

    #[test]
    fn write_failures_are_reported_not_swallowed() {
        let store = RelayStore::in_memory().unwrap();
        store
            .conn
            .lock()
            .unwrap()
            .execute_batch(
                "CREATE TRIGGER no_sessions BEFORE INSERT ON sessions
                 BEGIN SELECT RAISE(ABORT, 'disk full'); END;
                 CREATE TRIGGER no_history BEFORE INSERT ON session_history
                 BEGIN SELECT RAISE(ABORT, 'disk full'); END;",
            )
            .unwrap();
        let error = store
            .insert_session("s", "d", "t", "WEBRTC", 1.0)
            .unwrap_err();
        assert!(!error.is_busy(), "{error}");
        assert!(store.insert_session_log(&log("s", "d", 1.0)).is_err());
        assert!(store
            .insert_session_with_log("s", "d", "t", "WEBRTC", 1.0, &log("s", "d", 1.0))
            .is_err());
        assert!(store.get_session("s").unwrap().is_none());
    }

    #[test]
    fn session_and_history_rows_are_written_atomically() {
        let store = RelayStore::in_memory().unwrap();
        store
            .conn
            .lock()
            .unwrap()
            .execute_batch(
                "CREATE TRIGGER no_history BEFORE INSERT ON session_history
                 BEGIN SELECT RAISE(ABORT, 'disk full'); END;",
            )
            .unwrap();
        assert!(store
            .insert_session_with_log("s", "d", "t", "WEBRTC", 1.0, &log("s", "d", 1.0))
            .is_err());
        // The ledger row must not survive the failed history insert.
        assert!(store.get_session("s").unwrap().is_none());
    }

    #[test]
    fn exhausted_pool_is_a_typed_busy_error_not_a_panic() {
        let path = temp_db("busy");
        let store = RelayStore::open(&path).unwrap();
        let held: Vec<_> = (0..store.max_connections())
            .map(|_| store.conn.lock().unwrap())
            .collect();
        let Err(error) = store.get_device("123") else {
            panic!("an exhausted pool must not yield a connection");
        };
        assert!(error.is_busy(), "{error}");
        drop(held);
        assert!(store.get_device("123").unwrap().is_none());
        let _ = std::fs::remove_dir_all(path.parent().unwrap());
    }

    #[test]
    fn failed_delete_does_not_redeem_a_support_code() {
        let store = RelayStore::in_memory().unwrap();
        assert!(store
            .insert_support_code("ONE", "dev", "hash", 10.0)
            .unwrap());
        store.conn.lock().unwrap().execute_batch("CREATE TRIGGER prevent_delete BEFORE DELETE ON support_codes BEGIN SELECT RAISE(ABORT, 'unavailable'); END;").unwrap();
        assert!(store.take_support_code("ONE", 1.0).is_err());
        assert!(store.support_code_exists("ONE").unwrap());
    }

    #[test]
    fn support_codes_are_never_overwritten() {
        let store = RelayStore::in_memory().unwrap();
        assert!(store.insert_support_code("C", "dev-a", "ha", 10.0).unwrap());
        assert!(!store.insert_support_code("C", "dev-b", "hb", 10.0).unwrap());
        assert_eq!(
            store.take_support_code("C", 1.0).unwrap().unwrap().0,
            "dev-a"
        );
    }

    #[test]
    fn expired_support_codes_cannot_be_redeemed() {
        let store = RelayStore::in_memory().unwrap();
        assert!(store
            .insert_support_code("OLD", "dev", "hash", 10.0)
            .unwrap());
        // At/after expiry the atomic redeem matches nothing...
        assert!(store.take_support_code("OLD", 10.0).unwrap().is_none());
        assert!(store.take_support_code("OLD", 11.0).unwrap().is_none());
        // ...and leaves the row for the eviction sweep.
        assert!(store.support_code_exists("OLD").unwrap());
        assert_eq!(store.prune_expired_support_codes(11.0).unwrap(), 1);
    }

    #[test]
    fn pooled_concurrent_redeemers_have_exactly_one_winner() {
        let path = temp_db("support-race");
        let store = std::sync::Arc::new(RelayStore::open(&path).unwrap());
        let racers = store.max_connections() as usize;
        for round in 0..24 {
            let code = format!("ONCE-{round}");
            assert!(store
                .insert_support_code(&code, "dev", "hash", 1e12)
                .unwrap());
            let barrier = std::sync::Arc::new(std::sync::Barrier::new(racers));
            let outcomes: Vec<_> = std::thread::scope(|scope| {
                let handles: Vec<_> = (0..racers)
                    .map(|_| {
                        let store = store.clone();
                        let code = code.clone();
                        let barrier = barrier.clone();
                        scope.spawn(move || {
                            barrier.wait();
                            store.take_support_code(&code, 1.0)
                        })
                    })
                    .collect();
                handles
                    .into_iter()
                    .map(|handle| handle.join().unwrap())
                    .collect()
            });
            let winners = outcomes
                .iter()
                .filter(|outcome| matches!(outcome, Ok(Some(_))))
                .count();
            // A loser may see Busy under contention, never a second success.
            assert!(
                outcomes
                    .iter()
                    .all(|outcome| outcome.is_ok()
                        || matches!(outcome, Err(error) if error.is_busy())),
                "unexpected redeem error"
            );
            assert_eq!(winners, 1, "support code redeemed more than once");
            assert!(!store.support_code_exists(&code).unwrap());
        }
        drop(store);
        let _ = std::fs::remove_dir_all(path.parent().unwrap());
    }

    #[test]
    fn support_codes_are_consumed_atomically() {
        let store = RelayStore::in_memory().unwrap();
        assert!(store
            .insert_support_code("ABC123", "dev", "hash", 10.0)
            .unwrap());
        assert!(store.support_code_exists("ABC123").unwrap());
        let taken = store.take_support_code("ABC123", 1.0).unwrap().unwrap();
        assert_eq!(taken, ("dev".into(), "hash".into(), 10.0));
        // Consumed -> gone.
        assert!(!store.support_code_exists("ABC123").unwrap());
        assert!(store.take_support_code("ABC123", 1.0).unwrap().is_none());
        // Expiry pruning.
        store.insert_support_code("OLD", "d", "h", 1.0).unwrap();
        store.insert_support_code("NEW", "d", "h", 100.0).unwrap();
        store.prune_expired_support_codes(50.0).unwrap();
        assert!(!store.support_code_exists("OLD").unwrap());
        assert!(store.support_code_exists("NEW").unwrap());
    }

    fn template(now: f64) -> DeviceRecord {
        DeviceRecord {
            last_seen: now,
            ..rec("", "web", false, None)
        }
    }

    fn sequential_ids() -> impl FnMut() -> String {
        let mut next = 100_000_000u64;
        move || {
            next += 1;
            next.to_string()
        }
    }

    #[test]
    fn create_device_enforces_total_and_per_source_caps() {
        let store = RelayStore::in_memory().unwrap();
        let limits = RegistrationLimits {
            max_devices: 4,
            max_per_source: 2,
            source_window_secs: 100.0,
        };
        let mut ids = sequential_ids();
        let now = 1_000.0;
        for _ in 0..2 {
            assert!(matches!(
                store
                    .create_device(&template(now), "net-a", &limits, &mut ids)
                    .unwrap(),
                NewDeviceOutcome::Created(_)
            ));
        }
        assert_eq!(
            store
                .create_device(&template(now), "net-a", &limits, &mut ids)
                .unwrap(),
            NewDeviceOutcome::SourceCapReached
        );
        // The per-source window slides: registrations older than the window
        // no longer count against the source.
        assert!(matches!(
            store
                .create_device(&template(now + 101.0), "net-a", &limits, &mut ids)
                .unwrap(),
            NewDeviceOutcome::Created(_)
        ));
        assert!(matches!(
            store
                .create_device(&template(now), "net-b", &limits, &mut ids)
                .unwrap(),
            NewDeviceOutcome::Created(_)
        ));
        assert_eq!(
            store
                .create_device(&template(now), "net-c", &limits, &mut ids)
                .unwrap(),
            NewDeviceOutcome::TotalCapReached
        );
        assert_eq!(store.list_devices().unwrap().len(), 4);
    }

    #[test]
    fn create_device_retries_id_collisions_instead_of_overwriting() {
        let store = RelayStore::in_memory().unwrap();
        store
            .upsert_device(&rec("555555555", "existing", false, None))
            .unwrap();
        let mut candidates = vec!["555555555".to_string(), "666666666".to_string()].into_iter();
        let outcome = store
            .create_device(
                &template(5.0),
                "net",
                &RegistrationLimits::default(),
                || candidates.next().unwrap(),
            )
            .unwrap();
        assert_eq!(outcome, NewDeviceOutcome::Created("666666666".into()));
        assert_eq!(
            store.get_device("555555555").unwrap().unwrap().name,
            "existing"
        );
    }

    #[test]
    fn only_never_used_devices_are_pruned() {
        let store = RelayStore::in_memory().unwrap();
        let limits = RegistrationLimits::default();
        let created = |store: &RelayStore, id: &str, at: f64| {
            let mut once = Some(id.to_string());
            store
                .create_device(&template(at), "net", &limits, || once.take().unwrap())
                .unwrap()
        };
        created(&store, "100000001", 1_000.0); // never used, old
        created(&store, "100000002", 1_000.0); // used (heartbeat), old
        created(&store, "100000003", 1_000.0); // pinned, old
        created(&store, "100000004", 9_000.0); // never used, recent
        store.set_device_last_seen("100000002", 1_500.0).unwrap();
        store.set_device_pinned("100000003", true).unwrap();
        // A legacy/imported row (created_at = 0) is never pruned.
        store
            .upsert_device(&rec("100000005", "legacy", false, None))
            .unwrap();

        assert_eq!(store.prune_unused_devices(10_000.0, 3_600.0).unwrap(), 1);
        assert!(!store.device_exists("100000001").unwrap());
        for kept in ["100000002", "100000003", "100000004", "100000005"] {
            assert!(store.device_exists(kept).unwrap(), "{kept}");
        }
    }

    #[test]
    fn session_history_is_newest_first_and_bounded() {
        let store = RelayStore::in_memory().unwrap();
        for i in 0..(MAX_SESSION_HISTORY + 50) {
            store
                .insert_session_log(&log(&format!("s{i}"), "dev", i as f64))
                .unwrap();
        }
        let recent = store.recent_session_logs(5).unwrap();
        assert_eq!(recent.len(), 5);
        // Newest first.
        assert_eq!(
            recent[0].session_id,
            format!("s{}", MAX_SESSION_HISTORY + 49)
        );
        // The cap trimmed the oldest; only MAX_SESSION_HISTORY rows survive.
        assert!(store.find_session_log("s0").unwrap().is_none());
        let newest = format!("s{}", MAX_SESSION_HISTORY + 49);
        assert!(store.find_session_log(&newest).unwrap().is_some());
        // Finalize stamps ended_at once.
        store
            .finalize_session_logs(std::slice::from_ref(&newest), 999.0)
            .unwrap();
        assert_eq!(
            store.find_session_log(&newest).unwrap().unwrap().ended_at,
            Some(999.0)
        );
    }

    #[test]
    fn session_history_is_scoped_to_authenticated_device() {
        let store = RelayStore::in_memory().unwrap();
        for (session_id, device_id, timestamp) in [
            ("a-1", "device-a", 1.0),
            ("b-1", "device-b", 2.0),
            ("a-2", "device-a", 3.0),
        ] {
            store
                .insert_session_log(&log(session_id, device_id, timestamp))
                .unwrap();
        }

        let device_a = store
            .recent_session_logs_for_device("device-a", 10)
            .unwrap();

        assert_eq!(device_a.len(), 2);
        assert_eq!(device_a[0].session_id, "a-2");
        assert!(device_a.iter().all(|entry| entry.device_id == "device-a"));
    }

    #[test]
    fn sessions_ledger_insert_get_end() {
        let store = RelayStore::in_memory().unwrap();
        store
            .insert_session("sess", "dev", "tok", "MOQ", 10.0)
            .unwrap();
        let row = store.get_session("sess").unwrap().unwrap();
        assert_eq!(row.device_id, "dev");
        assert_eq!(row.transport, "MOQ");
        assert_eq!(row.started_at, 10.0);
        assert!(row.ended_at.is_none());
        store.end_session("sess", 20.0).unwrap();
        assert_eq!(
            store.get_session("sess").unwrap().unwrap().ended_at,
            Some(20.0)
        );
        // Re-insert clears ended_at (session revived).
        store
            .insert_session("sess", "dev", "tok2", "MOQ", 10.0)
            .unwrap();
        assert!(store
            .get_session("sess")
            .unwrap()
            .unwrap()
            .ended_at
            .is_none());
    }

    #[test]
    fn list_open_sessions_skips_ended_and_returns_token() {
        let store = RelayStore::in_memory().unwrap();
        store
            .insert_session("live", "dev", "tok-live", "WEBRTC", 1.0)
            .unwrap();
        store
            .insert_session("done", "dev", "tok-done", "WEBRTC", 2.0)
            .unwrap();
        store.end_session("done", 3.0).unwrap();
        let open = store.list_open_sessions().unwrap();
        assert_eq!(open.len(), 1);
        assert_eq!(open[0].session_id, "live");
        assert_eq!(open[0].token, "tok-live");
        assert_eq!(open[0].device_id, "dev");
        assert_eq!(open[0].transport, "WEBRTC");
    }

    #[test]
    fn migrate_from_json_imports_then_renames_to_bak() {
        let db_path = temp_db("mig");
        let dir = db_path.parent().unwrap().to_path_buf();
        let json_path = dir.join("devices.json");

        // A legacy registry exactly as the old code serialized it (camelCase serde
        // renames + an entry whose `id` field is empty and must be backfilled).
        let legacy = serde_json::json!({
            "111111111": {
                "id": "111111111", "name": "host-a", "platform": "macos",
                "public_key": "pk", "password_hash": "h", "token": "tok-a",
                "agreedTransport": "WEBRTC", "hostCertB64": "CERT", "lastSeen": 7.0,
                "pinned": true, "totp_secret": "SECRET"
            },
            "222222222": {
                "id": "", "name": "host-b", "platform": "linux",
                "password_hash": "h2", "token": "tok-b", "lastSeen": 8.0, "pinned": false
            }
        });
        std::fs::write(&json_path, legacy.to_string()).unwrap();

        let store = RelayStore::open(&db_path).unwrap();
        store.migrate_from_json(&json_path).unwrap();

        // Both rows imported; the empty `id` was backfilled from the map key.
        let a = store.get_device("111111111").unwrap().unwrap();
        assert_eq!(a.name, "host-a");
        assert!(a.pinned);
        assert_eq!(a.totp_secret.as_deref(), Some("SECRET"));
        let b = store.get_device("222222222").unwrap().unwrap();
        assert_eq!(b.name, "host-b");

        // The legacy file was renamed aside (.bak), original path gone.
        assert!(!json_path.exists());
        assert!(dir.join("devices.bak").exists());

        // Re-running migration is a no-op (no legacy file present).
        store.migrate_from_json(&json_path).unwrap();

        std::fs::remove_dir_all(&dir).ok();
    }
}
