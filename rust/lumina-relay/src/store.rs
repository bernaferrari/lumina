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
    ChaCha20Poly1305, Key, Nonce,
    aead::{Aead, Generate, KeyInit},
};
use r2d2::{Pool, PooledConnection};
use r2d2_sqlite::SqliteConnectionManager;
use rusqlite::{
    Connection, ErrorCode, OptionalExtension, Row, TransactionBehavior, params, types::Type,
};

use crate::state::{DeviceRecord, MAX_SESSION_HISTORY, SessionLogEntry};
use crate::util::constant_time_eq;

mod devices;
mod schema;
mod secrets;
mod sessions;
mod transfers;
use devices::*;
pub use devices::{NewDeviceOutcome, RegistrationLimits, ReregisterResult};
use secrets::*;
pub use sessions::SessionRecord;
use sessions::*;
pub use transfers::TransferRecord;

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
        let manager = file_connection_manager(path)?;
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
pub(crate) fn file_connection_manager(path: &Path) -> rusqlite::Result<SqliteConnectionManager> {
    // Changing journal mode needs an exclusive lock. Do it once before the
    // pool starts opening connections concurrently on a fresh database.
    let connection = Connection::open(path)?;
    connection.pragma_update(None, "journal_mode", "WAL")?;
    Ok(SqliteConnectionManager::file(path).with_init(configure_connection))
}

pub(crate) fn configure_connection(connection: &mut Connection) -> rusqlite::Result<()> {
    connection.execute_batch(
        "PRAGMA synchronous = NORMAL;
         PRAGMA busy_timeout = 1000;",
    )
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
}

#[cfg(test)]
mod tests;
