//! Persistent SQLite-backed registry for the relay: devices, sessions, support
//! codes, and the append-only session-history log.
//!
//! Replaces the former in-memory `HashMap` device registry plus the JSON file
//! that was periodically flushed. The store writes through on every mutation,
//! so the debounce/dirty machinery is obsolete. Ephemeral state (session auth
//! tokens, WebRTC signaling rooms, rate-limit buckets, session-activity timing)
//! remains in memory — only durable registry data lives here.

use std::collections::HashMap;
use std::fs::OpenOptions;
use std::io::Write;
use std::path::Path;

use anyhow::{Context, Result};
use base64::Engine as _;
use chacha20poly1305::{
    aead::{Aead, Generate, KeyInit},
    ChaCha20Poly1305, Key, Nonce,
};
use r2d2::{Pool, PooledConnection};
use r2d2_sqlite::SqliteConnectionManager;
use rusqlite::{params, types::Type, Connection, OptionalExtension, Row};

use crate::state::{DeviceRecord, SessionLogEntry, MAX_SESSION_HISTORY};
use crate::util::constant_time_eq;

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
            .max_size(8)
            .connection_timeout(std::time::Duration::from_millis(250))
            .build(manager)?;
        Ok(Self(pool))
    }

    fn memory() -> Result<Self> {
        // A normal `:memory:` database belongs to one connection, so tests use
        // a single pooled connection while production file stores use eight.
        let manager = SqliteConnectionManager::memory().with_init(configure_connection);
        Ok(Self(Pool::builder().max_size(1).build(manager)?))
    }

    fn lock(&self) -> Result<PooledConnection<SqliteConnectionManager>> {
        self.0
            .get()
            .context("relay database is busy or unavailable")
    }
}

fn configure_connection(connection: &mut Connection) -> rusqlite::Result<()> {
    connection.execute_batch(
        "PRAGMA journal_mode = WAL;
         PRAGMA synchronous = NORMAL;
         PRAGMA busy_timeout = 250;",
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
    /// Database unavailable; never treat this as a missing device.
    Unavailable,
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
            if self.upsert_device(&record) {
                count += 1;
            }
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

    /// Insert or fully replace a device record. Returns `true` on success.
    pub fn upsert_device(&self, device: &DeviceRecord) -> bool {
        let Ok(token) = self.secrets.seal(&device.token) else {
            return false;
        };
        let totp_secret = match device
            .totp_secret
            .as_deref()
            .map(|secret| self.secrets.seal(secret))
            .transpose()
        {
            Ok(secret) => secret,
            Err(_) => return false,
        };
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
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
        )
        .is_ok()
    }

    pub fn get_device(&self, id: &str) -> Option<DeviceRecord> {
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        conn.query_row(
            "SELECT id, name, platform, public_key, password_hash, token,
                    agreed_transport, host_cert_b64, totp_secret, pinned, last_seen
             FROM devices WHERE id = ?1",
            params![id],
            |row| row_to_device(row, &self.secrets),
        )
        .optional()
        .ok()
        .flatten()
    }

    pub fn device_exists(&self, id: &str) -> bool {
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        conn.query_row("SELECT 1 FROM devices WHERE id = ?1", params![id], |_| {
            Ok(())
        })
        .optional()
        .is_ok_and(|o| o.is_some())
    }

    pub fn list_devices(&self) -> Vec<DeviceRecord> {
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        let Ok(mut stmt) = conn.prepare(
            "SELECT id, name, platform, public_key, password_hash, token,
                    agreed_transport, host_cert_b64, totp_secret, pinned, last_seen
             FROM devices",
        ) else {
            return Vec::new();
        };
        stmt.query_map([], |row| row_to_device(row, &self.secrets))
            .map(|rows| rows.filter_map(|item| item.ok()).collect())
            .unwrap_or_default()
    }

    pub fn device_last_seen(&self, id: &str) -> Option<f64> {
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        conn.query_row(
            "SELECT last_seen FROM devices WHERE id = ?1",
            params![id],
            |row| row.get(0),
        )
        .optional()
        .ok()
        .flatten()
    }

    /// Returns `true` if a row was updated.
    pub fn set_device_last_seen(&self, id: &str, last_seen: f64) -> bool {
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        conn.execute(
            "UPDATE devices SET last_seen = ?2 WHERE id = ?1",
            params![id, last_seen],
        )
        .is_ok_and(|n| n == 1)
    }

    pub fn set_device_pinned(&self, id: &str, pinned: bool) -> bool {
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        conn.execute(
            "UPDATE devices SET pinned = ?2 WHERE id = ?1",
            params![id, pinned as i64],
        )
        .is_ok_and(|n| n == 1)
    }

    /// `secret = None` clears 2FA. Returns `true` if a row was updated.
    pub fn set_device_totp(&self, id: &str, secret: Option<&str>) -> bool {
        let sealed = match secret.map(|value| self.secrets.seal(value)).transpose() {
            Ok(value) => value,
            Err(_) => return false,
        };
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        conn.execute(
            "UPDATE devices SET totp_secret = ?2 WHERE id = ?1",
            params![id, sealed],
        )
        .is_ok_and(|n| n == 1)
    }

    /// Atomically replace a device's password hash (per-session password
    /// rotation). The previous password is invalidated immediately. Returns
    /// `true` if a row was updated.
    pub fn set_device_password_hash(&self, id: &str, password_hash: &str) -> bool {
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        conn.execute(
            "UPDATE devices SET password_hash = ?2 WHERE id = ?1",
            params![id, password_hash],
        )
        .is_ok_and(|n| n == 1)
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
    ) -> ReregisterResult {
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return ReregisterResult::Unavailable;
            }
        };
        let stored: Option<String> = conn
            .query_row(
                "SELECT token FROM devices WHERE id = ?1",
                params![id],
                |row| row.get(0),
            )
            .optional()
            .ok()
            .flatten();
        let Some(stored) = stored else {
            return ReregisterResult::NotFound;
        };
        let Ok(opened) = self.secrets.open(&stored) else {
            return ReregisterResult::InvalidToken;
        };
        let supplied = expected_token.trim();
        if supplied.is_empty() || !constant_time_eq(opened.as_bytes(), supplied.as_bytes()) {
            return ReregisterResult::InvalidToken;
        }
        let updated = conn.execute(
            "UPDATE devices
                SET name = ?2, platform = ?3, last_seen = ?4,
                    host_cert_b64 = COALESCE(?5, host_cert_b64)
             WHERE id = ?1 AND token = ?6",
            params![id, name, platform, last_seen, host_cert_b64, stored],
        );
        match updated {
            Ok(1) => ReregisterResult::Ok,
            Ok(_) => ReregisterResult::InvalidToken,
            Err(error) => {
                tracing::warn!("Device refresh failed: {error}");
                ReregisterResult::Unavailable
            }
        }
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
    ) {
        let Ok(token) = self.secrets.seal(token) else {
            tracing::error!(session_id, "failed to seal durable session token");
            return;
        };
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        let _ = conn.execute(
            "INSERT INTO sessions (session_id, device_id, token, transport, started_at, ended_at)
             VALUES (?1, ?2, ?3, ?4, ?5, NULL)
             ON CONFLICT(session_id) DO UPDATE SET
                 token = excluded.token,
                 ended_at = NULL",
            params![session_id, device_id, token, transport, started_at],
        );
    }

    pub fn get_session(&self, session_id: &str) -> Option<SessionRecord> {
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        conn.query_row(
            "SELECT session_id, device_id, token, transport, started_at, ended_at
             FROM sessions WHERE session_id = ?1",
            params![session_id],
            |row| {
                Ok(SessionRecord {
                    session_id: row.get(0)?,
                    device_id: row.get(1)?,
                    token: decode_secret(row, 2, &self.secrets)?,
                    transport: row.get(3)?,
                    started_at: row.get(4)?,
                    ended_at: row.get(5)?,
                })
            },
        )
        .optional()
        .ok()
        .flatten()
    }

    /// All sessions that have not been stamped `ended_at` — used to rehydrate
    /// the in-memory auth cache after a relay process restart.
    pub fn list_open_sessions(&self) -> Vec<SessionRecord> {
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        let mut stmt = match conn.prepare(
            "SELECT session_id, device_id, token, transport, started_at, ended_at
             FROM sessions WHERE ended_at IS NULL",
        ) {
            Ok(s) => s,
            Err(_) => return Vec::new(),
        };
        stmt.query_map([], |row| {
            Ok(SessionRecord {
                session_id: row.get(0)?,
                device_id: row.get(1)?,
                token: decode_secret(row, 2, &self.secrets)?,
                transport: row.get(3)?,
                started_at: row.get(4)?,
                ended_at: row.get(5)?,
            })
        })
        .ok()
        .map(|rows| rows.filter_map(|r| r.ok()).collect())
        .unwrap_or_default()
    }

    /// Stamp `ended_at` on a still-open session row (idempotent).
    pub fn end_session(&self, session_id: &str, ended_at: f64) {
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        let _ = conn.execute(
            "UPDATE sessions SET ended_at = ?2
             WHERE session_id = ?1 AND ended_at IS NULL",
            params![session_id, ended_at],
        );
    }

    // --- support codes -----------------------------------------------------

    pub fn insert_support_code(
        &self,
        code: &str,
        device_id: &str,
        password_hash: &str,
        expires: f64,
    ) {
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        let _ = conn.execute(
            "INSERT OR REPLACE INTO support_codes (code, device_id, password_hash, expires)
             VALUES (?1, ?2, ?3, ?4)",
            params![code, device_id, password_hash, expires],
        );
    }

    pub fn support_code_exists(&self, code: &str) -> bool {
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        conn.query_row(
            "SELECT 1 FROM support_codes WHERE code = ?1",
            params![code],
            |_| Ok(()),
        )
        .optional()
        .is_ok_and(|o| o.is_some())
    }

    /// Atomically consume a support code: return its payload and delete it.
    pub fn take_support_code(&self, code: &str) -> Option<(String, String, f64)> {
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        conn.query_row(
            "DELETE FROM support_codes WHERE code = ?1 RETURNING device_id, password_hash, expires",
            params![code],
            |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, f64>(2)?,
                ))
            },
        )
        .optional()
        .ok()
        .flatten()
    }

    pub fn prune_expired_support_codes(&self, now: f64) {
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        let _ = conn.execute(
            "DELETE FROM support_codes WHERE expires <= ?1",
            params![now],
        );
    }

    // --- session history ---------------------------------------------------

    pub fn insert_session_log(&self, entry: &SessionLogEntry) {
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        let inserted = conn
            .execute(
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
                    serde_json::to_string(&entry.tags).unwrap_or_else(|_| "[]".into()),
                ],
            )
            .is_ok();
        if inserted {
            // Keep only the newest MAX_SESSION_HISTORY rows.
            let _ = conn.execute(
                "DELETE FROM session_history
                 WHERE id NOT IN (
                     SELECT id FROM session_history ORDER BY id DESC LIMIT ?1
                 )",
                params![MAX_SESSION_HISTORY as i64],
            );
        }
    }

    /// Newest-first history rows (capped at `limit`).
    pub fn recent_session_logs(&self, limit: usize) -> Vec<SessionLogEntry> {
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        let Ok(mut stmt) = conn.prepare(
            "SELECT timestamp, device_id, viewer_ip_hash, session_id, transport, started_at, ended_at, notes, tags
             FROM session_history ORDER BY id DESC LIMIT ?1",
        ) else {
            return Vec::new();
        };
        stmt.query_map(params![limit as i64], row_to_log)
            .map(|rows| rows.filter_map(|item| item.ok()).collect())
            .unwrap_or_default()
    }

    /// Newest-first history rows belonging to one authenticated device.
    pub fn recent_session_logs_for_device(
        &self,
        device_id: &str,
        limit: usize,
    ) -> Vec<SessionLogEntry> {
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        let Ok(mut stmt) = conn.prepare(
            "SELECT timestamp, device_id, viewer_ip_hash, session_id, transport, started_at, ended_at, notes, tags
             FROM session_history WHERE device_id = ?1 ORDER BY id DESC LIMIT ?2",
        ) else {
            return Vec::new();
        };
        stmt.query_map(params![device_id, limit as i64], row_to_log)
            .map(|rows| rows.filter_map(|item| item.ok()).collect())
            .unwrap_or_default()
    }

    /// Newest matching row for a session id.
    pub fn find_session_log(&self, session_id: &str) -> Option<SessionLogEntry> {
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        conn.query_row(
            "SELECT timestamp, device_id, viewer_ip_hash, session_id, transport, started_at, ended_at, notes, tags
             FROM session_history WHERE session_id = ?1 ORDER BY id DESC LIMIT 1",
            params![session_id],
            row_to_log,
        )
        .optional()
        .ok()
        .flatten()
    }

    /// Finalize `ended_at` for every still-open row whose session was pruned.
    pub fn finalize_session_logs(&self, session_ids: &[String], ended_at: f64) {
        if session_ids.is_empty() {
            return;
        }
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        for id in session_ids {
            let _ = conn.execute(
                "UPDATE session_history SET ended_at = ?2
                 WHERE session_id = ?1 AND ended_at IS NULL",
                params![id, ended_at],
            );
        }
    }
    /// Update notes and/or tags on the newest history row for a session. Only
    /// the supplied fields are written; the other is left untouched. Returns
    /// `true` when a row was updated.
    pub fn update_session_notes(
        &self,
        session_id: &str,
        notes: Option<&str>,
        tags: Option<&[String]>,
    ) -> bool {
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        let tags_json =
            tags.map(|list| serde_json::to_string(list).unwrap_or_else(|_| "[]".into()));
        let newest = "id = (SELECT id FROM session_history
                       WHERE session_id = ?1 ORDER BY id DESC LIMIT 1)";
        match (notes, tags_json) {
            (Some(n), Some(t)) => conn
                .execute(
                    &format!("UPDATE session_history SET notes = ?2, tags = ?3 WHERE {newest}"),
                    params![session_id, n, t],
                )
                .is_ok_and(|n| n == 1),
            (Some(n), None) => conn
                .execute(
                    &format!("UPDATE session_history SET notes = ?2 WHERE {newest}"),
                    params![session_id, n],
                )
                .is_ok_and(|n| n == 1),
            (None, Some(t)) => conn
                .execute(
                    &format!("UPDATE session_history SET tags = ?2 WHERE {newest}"),
                    params![session_id, t],
                )
                .is_ok_and(|n| n == 1),
            (None, None) => false,
        }
    }

    // --- session transfers (handoff ledger) -------------------------------

    /// Record a new session transfer as `pending`. Idempotent per `transfer_id`
    /// (a re-insert replaces the row). Returns the persisted record's id.
    pub fn record_transfer(&self, record: &TransferRecord) {
        let Ok(new_session_token) = self.secrets.seal(&record.new_session_token) else {
            tracing::error!(
                transfer_id = record.transfer_id,
                "failed to seal transfer token"
            );
            return;
        };
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        let _ = conn.execute(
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
        );
    }

    /// Fetch a transfer by id.
    pub fn get_transfer(&self, transfer_id: &str) -> Option<TransferRecord> {
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        conn.query_row(
            "SELECT transfer_id, session_id, from_device, to_device, message, status, created_at,
                    new_session_id, new_session_token
             FROM session_transfers WHERE transfer_id = ?1",
            params![transfer_id],
            |row| row_to_transfer(row, &self.secrets),
        )
        .optional()
        .ok()
        .flatten()
    }

    /// Every pending transfer targeting `to_device` (newest-first), so a viewer
    /// can poll for incoming handoffs.
    pub fn pending_transfers_for(&self, to_device: &str) -> Vec<TransferRecord> {
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        let Ok(mut stmt) = conn.prepare(
            "SELECT transfer_id, session_id, from_device, to_device, message, status, created_at,
                    new_session_id, new_session_token
             FROM session_transfers WHERE to_device = ?1 AND status = 'pending'
             ORDER BY created_at DESC",
        ) else {
            return Vec::new();
        };
        stmt.query_map(params![to_device], |row| {
            row_to_transfer(row, &self.secrets)
        })
        .map(|rows| rows.filter_map(|item| item.ok()).collect())
        .unwrap_or_default()
    }

    /// Advance a transfer's status. Only the first caller wins (the row must
    /// still be `pending`), preventing a double-accept/double-decline. Returns
    /// `true` when a row was updated.
    pub fn update_transfer_status(&self, transfer_id: &str, status: &str) -> bool {
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        conn.execute(
            "UPDATE session_transfers SET status = ?2
             WHERE transfer_id = ?1 AND status = 'pending'",
            params![transfer_id, status],
        )
        .is_ok_and(|n| n == 1)
    }

    /// Mark every still-pending transfer for a session as superseded (e.g. when
    /// the session ends). Returns the count of rows updated.
    pub fn supersede_transfers_for_session(&self, session_id: &str) -> usize {
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        conn.execute(
            "UPDATE session_transfers SET status = 'superseded'
             WHERE session_id = ?1 AND status = 'pending'",
            params![session_id],
        )
        .unwrap_or(0)
    }

    /// Recent transfers for a session (newest-first), used to surface handoffs
    /// alongside the session-history log.
    pub fn transfers_for_session(&self, session_id: &str) -> Vec<TransferRecord> {
        let conn = match self.conn.lock() {
            Ok(conn) => conn,
            Err(error) => {
                tracing::warn!("{error}");
                return Default::default();
            }
        };
        let Ok(mut stmt) = conn.prepare(
            "SELECT transfer_id, session_id, from_device, to_device, message, status, created_at,
                    new_session_id, new_session_token
             FROM session_transfers WHERE session_id = ?1
             ORDER BY created_at DESC",
        ) else {
            return Vec::new();
        };
        stmt.query_map(params![session_id], |row| {
            row_to_transfer(row, &self.secrets)
        })
        .map(|rows| rows.filter_map(|item| item.ok()).collect())
        .unwrap_or_default()
    }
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

    #[test]
    fn durable_credentials_are_aead_sealed_and_open_transparently() {
        let store = RelayStore::in_memory().unwrap();
        let device = rec("123456789", "sealed", false, Some("JBSWY3DPEHPK3PXP"));
        assert!(store.upsert_device(&device));
        store.insert_session("session-1", &device.id, "session-token", "quic", 1.0);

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
        assert_eq!(store.get_device(&device.id).unwrap().token, device.token);
        assert_eq!(
            store.get_device(&device.id).unwrap().totp_secret,
            device.totp_secret
        );
        assert_eq!(
            store.get_session("session-1").unwrap().token,
            "session-token"
        );
    }

    #[test]
    fn device_roundtrip_preserves_all_fields() {
        let store = RelayStore::in_memory().unwrap();
        assert!(store.upsert_device(&rec("111111111", "host", true, Some("SECRET"))));
        let got = store.get_device("111111111").unwrap();
        assert_eq!(got.name, "host");
        assert!(got.pinned);
        assert_eq!(got.totp_secret.as_deref(), Some("SECRET"));
        assert_eq!(got.host_cert_b64.as_deref(), Some("cert"));
        assert_eq!(got.last_seen, 42.0);
        assert!(store.device_exists("111111111"));
        assert!(!store.device_exists("nope"));
        assert!(store.device_last_seen("111111111").is_some());

        // Mutations write through.
        assert!(store.set_device_pinned("111111111", false));
        assert!(store.set_device_totp("111111111", None));
        assert!(store.set_device_last_seen("111111111", 99.0));
        let got = store.get_device("111111111").unwrap();
        assert!(!got.pinned);
        assert!(got.totp_secret.is_none());
        assert_eq!(got.last_seen, 99.0);
        // Non-existent target -> no row touched.
        assert!(!store.set_device_pinned("zzz", true));
    }

    #[test]
    fn password_rotation_overwrites_hash() {
        let store = RelayStore::in_memory().unwrap();
        store.upsert_device(&rec("333333333", "host", false, None));
        let original = store.get_device("333333333").unwrap();
        assert_eq!(original.password_hash, "hash");

        // Rotate to a real scrypt hash; the previous value is gone immediately.
        let new_hash = crate::auth::hash_password("new-secret");
        assert!(store.set_device_password_hash("333333333", &new_hash));
        let rotated = store.get_device("333333333").unwrap();
        assert_eq!(rotated.password_hash, new_hash);
        assert_ne!(rotated.password_hash, original.password_hash);
        assert!(crate::auth::verify_password(
            "new-secret",
            &rotated.password_hash
        ));
        assert!(!crate::auth::verify_password(
            "stale-secret",
            &rotated.password_hash
        ));

        // Unknown device -> no row touched.
        assert!(!store.set_device_password_hash("missing", &new_hash));
    }

    #[test]
    fn reregister_is_atomic_and_token_gated() {
        let store = RelayStore::in_memory().unwrap();
        store.upsert_device(&rec("777777777", "owner", false, None));
        // Wrong token -> rejected, no mutation.
        assert_eq!(
            store.reregister_device("777777777", "evil", "linux", None, "wrong", 1.0),
            ReregisterResult::InvalidToken
        );
        assert_eq!(store.get_device("777777777").unwrap().name, "owner");
        // Correct token -> updated; host_cert kept when None supplied.
        assert_eq!(
            store.reregister_device("777777777", "owner2", "ios", None, "tok", 2.0),
            ReregisterResult::Ok
        );
        let got = store.get_device("777777777").unwrap();
        assert_eq!(got.name, "owner2");
        assert_eq!(got.platform, "ios");
        assert_eq!(got.last_seen, 2.0);
        assert_eq!(got.host_cert_b64.as_deref(), Some("cert"));
        // Unknown id -> NotFound (caller creates fresh).
        assert_eq!(
            store.reregister_device("000000000", "x", "y", None, "tok", 0.0),
            ReregisterResult::NotFound
        );
    }

    #[test]
    fn failed_delete_does_not_redeem_a_support_code() {
        let store = RelayStore::in_memory().unwrap();
        store.insert_support_code("ONE", "dev", "hash", 10.0);
        store.conn.lock().unwrap().execute_batch("CREATE TRIGGER prevent_delete BEFORE DELETE ON support_codes BEGIN SELECT RAISE(ABORT, 'unavailable'); END;").unwrap();
        assert!(store.take_support_code("ONE").is_none());
        assert!(store.support_code_exists("ONE"));
    }

    #[test]
    fn pooled_concurrent_redeemers_have_exactly_one_winner() {
        let path =
            std::env::temp_dir().join(format!("lumina-support-race-{}.sqlite", std::process::id()));
        let store = std::sync::Arc::new(RelayStore::open(&path).unwrap());
        for round in 0..16 {
            let code = format!("ONCE-{round}");
            store.insert_support_code(&code, "dev", "hash", 10.0);
            let barrier = std::sync::Arc::new(std::sync::Barrier::new(8));
            let winners = std::thread::scope(|scope| {
                let handles: Vec<_> = (0..8)
                    .map(|_| {
                        let store = store.clone();
                        let code = code.clone();
                        let barrier = barrier.clone();
                        scope.spawn(move || {
                            barrier.wait();
                            store.take_support_code(&code).is_some()
                        })
                    })
                    .collect();
                handles
                    .into_iter()
                    .map(|handle| handle.join().unwrap())
                    .filter(|won| *won)
                    .count()
            });
            assert_eq!(winners, 1, "support code redeemed more than once");
        }
        drop(store);
        let _ = std::fs::remove_file(path);
    }

    #[test]
    fn support_codes_are_consumed_atomically() {
        let store = RelayStore::in_memory().unwrap();
        store.insert_support_code("ABC123", "dev", "hash", 10.0);
        assert!(store.support_code_exists("ABC123"));
        let taken = store.take_support_code("ABC123").unwrap();
        assert_eq!(taken, ("dev".into(), "hash".into(), 10.0));
        // Consumed -> gone.
        assert!(!store.support_code_exists("ABC123"));
        assert!(store.take_support_code("ABC123").is_none());
        // Expiry pruning.
        store.insert_support_code("OLD", "d", "h", 1.0);
        store.insert_support_code("NEW", "d", "h", 100.0);
        store.prune_expired_support_codes(50.0);
        assert!(!store.support_code_exists("OLD"));
        assert!(store.support_code_exists("NEW"));
    }

    #[test]
    fn session_history_is_newest_first_and_bounded() {
        let store = RelayStore::in_memory().unwrap();
        for i in 0..(MAX_SESSION_HISTORY + 50) {
            store.insert_session_log(&SessionLogEntry {
                timestamp: i as f64,
                device_id: "dev".into(),
                viewer_ip_hash: "h".into(),
                session_id: format!("s{i}"),
                transport: "WEBRTC".into(),
                started_at: i as f64,
                ended_at: None,
                notes: String::new(),
                tags: Vec::new(),
            });
        }
        let recent = store.recent_session_logs(5);
        assert_eq!(recent.len(), 5);
        // Newest first.
        assert_eq!(
            recent[0].session_id,
            format!("s{}", MAX_SESSION_HISTORY + 49)
        );
        // The cap trimmed the oldest; only MAX_SESSION_HISTORY rows survive.
        assert!(store.find_session_log("s0").is_none());
        assert!(store
            .find_session_log(&format!("s{}", MAX_SESSION_HISTORY + 49))
            .is_some());
        // Finalize stamps ended_at once.
        store.finalize_session_logs(&[format!("s{}", MAX_SESSION_HISTORY + 49)], 999.0);
        assert_eq!(
            store
                .find_session_log(&format!("s{}", MAX_SESSION_HISTORY + 49))
                .unwrap()
                .ended_at,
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
            store.insert_session_log(&SessionLogEntry {
                timestamp,
                device_id: device_id.into(),
                viewer_ip_hash: "hash".into(),
                session_id: session_id.into(),
                transport: "WEBRTC".into(),
                started_at: timestamp,
                ended_at: None,
                notes: String::new(),
                tags: Vec::new(),
            });
        }

        let device_a = store.recent_session_logs_for_device("device-a", 10);

        assert_eq!(device_a.len(), 2);
        assert_eq!(device_a[0].session_id, "a-2");
        assert!(device_a.iter().all(|entry| entry.device_id == "device-a"));
    }

    #[test]
    fn sessions_ledger_insert_get_end() {
        let store = RelayStore::in_memory().unwrap();
        store.insert_session("sess", "dev", "tok", "MOQ", 10.0);
        let row = store.get_session("sess").unwrap();
        assert_eq!(row.device_id, "dev");
        assert_eq!(row.transport, "MOQ");
        assert_eq!(row.started_at, 10.0);
        assert!(row.ended_at.is_none());
        store.end_session("sess", 20.0);
        assert_eq!(store.get_session("sess").unwrap().ended_at, Some(20.0));
        // Re-insert clears ended_at (session revived).
        store.insert_session("sess", "dev", "tok2", "MOQ", 10.0);
        assert!(store.get_session("sess").unwrap().ended_at.is_none());
    }

    #[test]
    fn list_open_sessions_skips_ended_and_returns_token() {
        let store = RelayStore::in_memory().unwrap();
        store.insert_session("live", "dev", "tok-live", "WEBRTC", 1.0);
        store.insert_session("done", "dev", "tok-done", "WEBRTC", 2.0);
        store.end_session("done", 3.0);
        let open = store.list_open_sessions();
        assert_eq!(open.len(), 1);
        assert_eq!(open[0].session_id, "live");
        assert_eq!(open[0].token, "tok-live");
        assert_eq!(open[0].device_id, "dev");
        assert_eq!(open[0].transport, "WEBRTC");
    }

    #[test]
    fn migrate_from_json_imports_then_renames_to_bak() {
        let dir = std::env::temp_dir().join(format!("lumina-relay-mig-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let db_path = dir.join("relay.db");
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
        let a = store.get_device("111111111").unwrap();
        assert_eq!(a.name, "host-a");
        assert!(a.pinned);
        assert_eq!(a.totp_secret.as_deref(), Some("SECRET"));
        let b = store.get_device("222222222").unwrap();
        assert_eq!(b.name, "host-b");

        // The legacy file was renamed aside (.bak), original path gone.
        assert!(!json_path.exists());
        assert!(dir.join("devices.bak").exists());

        // Re-running migration is a no-op (no legacy file present).
        store.migrate_from_json(&json_path).unwrap();

        std::fs::remove_dir_all(&dir).ok();
    }
}
