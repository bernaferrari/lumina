//! SSO state persistence — durable mapping between relay devices and the
//! verified OIDC identities that own them.
//!
//! Backed by the same SQLite file as the device registry ([`crate::store`]),
//! but via its own small connection pool so SSO ownership is decoupled from the
//! core registry (SQLite WAL handles the concurrency). The single table is:
//!
//! ```sql
//! CREATE TABLE sso_subjects (
//!     device_id  TEXT PRIMARY KEY,
//!     subject    TEXT NOT NULL,
//!     email      TEXT,
//!     groups     TEXT NOT NULL,   -- comma-separated
//!     created_at REAL NOT NULL
//! );
//! ```
//!
//! A device with a row here is "enterprise-managed": its connections are gated
//! by the relay's group-based ACL ([`crate::sso`]).

use std::path::Path;

use anyhow::{Context, Result};
use r2d2::{Pool, PooledConnection};
use r2d2_sqlite::SqliteConnectionManager;
use rusqlite::{params, Connection, OptionalExtension, Row};

use crate::sso::OidcClaims;
use crate::store::{configure_connection, StoreResult};
use crate::util::now_epoch;

/// One bound device↔identity row.
#[derive(Clone, Debug)]
pub struct SsoSubject {
    pub device_id: String,
    pub subject: String,
    pub email: Option<String>,
    pub groups: Vec<String>,
    pub created_at: f64,
}

/// SQLite-backed SSO ownership store.
pub struct SsoStore {
    conn: SsoPool,
}

struct SsoPool(Pool<SqliteConnectionManager>);

impl SsoPool {
    fn file(path: &Path) -> Result<Self> {
        let manager = SqliteConnectionManager::file(path).with_init(configure_connection);
        Ok(Self(
            Pool::builder()
                .max_size(4)
                .connection_timeout(std::time::Duration::from_millis(500))
                .build(manager)?,
        ))
    }

    fn memory() -> Result<Self> {
        let manager = SqliteConnectionManager::memory().with_init(configure_connection);
        Ok(Self(
            Pool::builder()
                .max_size(1)
                .connection_timeout(std::time::Duration::from_secs(5))
                .build(manager)?,
        ))
    }

    /// Pool exhaustion is a typed [`crate::store::StoreError::Busy`] (503),
    /// never a panic.
    fn lock(&self) -> StoreResult<PooledConnection<SqliteConnectionManager>> {
        Ok(self.0.get()?)
    }
}

impl SsoStore {
    /// Open (or create) the store file and ensure the schema.
    pub fn open(path: &Path) -> Result<Self> {
        if let Some(parent) = path.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        let conn = SsoPool::file(path)
            .with_context(|| format!("opening SSO store at {}", path.display()))?;
        let initial = conn.lock()?;
        Self::init(&initial)?;
        drop(initial);
        Ok(Self { conn })
    }

    /// Isolated in-memory store for tests.
    pub fn in_memory() -> Result<Self> {
        let conn = SsoPool::memory()?;
        let initial = conn.lock()?;
        Self::init(&initial)?;
        drop(initial);
        Ok(Self { conn })
    }

    fn init(conn: &Connection) -> Result<()> {
        conn.execute_batch(
            "CREATE TABLE IF NOT EXISTS sso_subjects (
                 device_id  TEXT PRIMARY KEY,
                 subject    TEXT NOT NULL,
                 email      TEXT,
                 groups     TEXT NOT NULL,
                 created_at REAL NOT NULL
             );
             CREATE INDEX IF NOT EXISTS idx_sso_subjects_subject
                 ON sso_subjects(subject);",
        )?;
        Ok(())
    }

    /// Bind (or rebind) a device to a verified identity. Idempotent upsert.
    pub fn link_device(&self, device_id: &str, claims: &OidcClaims) -> StoreResult<()> {
        let conn = self.conn.lock()?;
        conn.execute(
            "INSERT OR REPLACE INTO sso_subjects
                (device_id, subject, email, groups, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5)",
            params![
                device_id,
                claims.subject,
                claims.email,
                claims.groups.join(","),
                now_epoch(),
            ],
        )?;
        Ok(())
    }

    /// The identity that owns `device_id`, if it is enterprise-managed.
    pub fn get_device_mapping(&self, device_id: &str) -> StoreResult<Option<SsoSubject>> {
        let conn = self.conn.lock()?;
        Ok(conn
            .query_row(
                "SELECT device_id, subject, email, groups, created_at
                 FROM sso_subjects WHERE device_id = ?1",
                params![device_id],
                row_to_subject,
            )
            .optional()?)
    }

    /// Does `subject` own `device_id`?
    pub fn subject_owns_device(&self, subject: &str, device_id: &str) -> StoreResult<bool> {
        let conn = self.conn.lock()?;
        Ok(conn
            .query_row(
                "SELECT 1 FROM sso_subjects WHERE subject = ?1 AND device_id = ?2",
                params![subject, device_id],
                |_| Ok(()),
            )
            .optional()?
            .is_some())
    }

    /// Every device bound to `subject` (for listing "my devices" by identity).
    pub fn devices_for_subject(&self, subject: &str) -> StoreResult<Vec<SsoSubject>> {
        let conn = self.conn.lock()?;
        let mut stmt = conn.prepare(
            "SELECT device_id, subject, email, groups, created_at
             FROM sso_subjects WHERE subject = ?1",
        )?;
        let rows = stmt
            .query_map(params![subject], row_to_subject)?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        Ok(rows)
    }

    /// Remove the ownership binding for `device_id` (called when a device is
    /// re-registered without an OIDC token, returning it to legacy mode).
    pub fn unlink_device(&self, device_id: &str) -> StoreResult<bool> {
        let conn = self.conn.lock()?;
        Ok(conn.execute(
            "DELETE FROM sso_subjects WHERE device_id = ?1",
            params![device_id],
        )? > 0)
    }
}

fn row_to_subject(row: &Row<'_>) -> rusqlite::Result<SsoSubject> {
    let groups_raw: String = row.get(3)?;
    let groups = groups_raw
        .split(',')
        .map(|g| g.trim().to_string())
        .filter(|g| !g.is_empty())
        .collect();
    Ok(SsoSubject {
        device_id: row.get(0)?,
        subject: row.get(1)?,
        email: row.get(2)?,
        groups,
        created_at: row.get(4)?,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn claims(sub: &str, groups: &[&str]) -> OidcClaims {
        OidcClaims {
            subject: sub.into(),
            email: Some("u@x.com".into()),
            groups: groups.iter().map(|g| g.to_string()).collect(),
        }
    }

    #[test]
    fn link_and_lookup() {
        let store = SsoStore::in_memory().unwrap();
        let c = claims("sub1", &["devs", "admins"]);
        store.link_device("123456789", &c).unwrap();
        let m = store.get_device_mapping("123456789").unwrap().unwrap();
        assert_eq!(m.subject, "sub1");
        assert_eq!(m.groups, vec!["devs", "admins"]);
        assert!(store.subject_owns_device("sub1", "123456789").unwrap());
        assert!(!store.subject_owns_device("sub2", "123456789").unwrap());
        assert!(store.get_device_mapping("missing").unwrap().is_none());
    }

    #[test]
    fn unlink_returns_to_legacy() {
        let store = SsoStore::in_memory().unwrap();
        store.link_device("999", &claims("s", &[])).unwrap();
        assert!(store.get_device_mapping("999").unwrap().is_some());
        assert!(store.unlink_device("999").unwrap());
        assert!(store.get_device_mapping("999").unwrap().is_none());
    }

    #[test]
    fn devices_for_subject_lists_all() {
        let store = SsoStore::in_memory().unwrap();
        store.link_device("1", &claims("s", &[])).unwrap();
        store.link_device("2", &claims("s", &[])).unwrap();
        store.link_device("3", &claims("other", &[])).unwrap();
        let devs = store.devices_for_subject("s").unwrap();
        assert_eq!(devs.len(), 2);
    }
}
