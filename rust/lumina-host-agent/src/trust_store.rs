//! Per-device host trust records.
//!
//! The legacy `host-password` remains accepted as a migration source, but new
//! pairing exports can create independent credentials. The store is replaced
//! atomically and binds records to the existing host certificate so a damaged
//! or unexpectedly replaced identity fails closed.

use std::collections::BTreeMap;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use anyhow::{anyhow, bail, Result};
use base64::Engine;
use serde::{Deserialize, Serialize};

pub const LEGACY_DEVICE_ID: &str = "legacy";
const CURRENT_SCHEMA: u32 = 1;
const MAX_RECORDS: usize = 256;
const MAX_ID_LEN: usize = 128;
const MAX_NAME_LEN: usize = 128;
const MAX_CREDENTIAL_LEN: usize = 4_096;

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
    pub credential_version: u64,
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
                credential_version: device.credential_version,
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
}
