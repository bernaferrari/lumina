//! When each paired device last connected, from where, and what it calls itself.
//!
//! Kept beside the trust store, never inside it: this is display metadata for the
//! paired-devices list, so writing it can never change who is allowed in.
use serde::{Deserialize, Serialize};
use std::{
    collections::{BTreeMap, HashMap},
    net::SocketAddr,
    path::{Path, PathBuf},
    sync::OnceLock,
};

use parking_lot::Mutex;

const MAX_NAME_CHARS: usize = 64;
/// Companion action a viewer sends once connected, with its name as the target.
pub const VIEWER_NAME_ACTION: &str = "viewer_name";

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(default)]
pub struct DeviceActivity {
    /// What the device calls itself ("Galaxy S25"), reported once it connects.
    pub name: Option<String>,
    pub last_used_ms: Option<u64>,
    /// The network address it last connected from, without the port.
    pub last_address: Option<String>,
    /// Set when a pairing code is made; a code nobody scans expires (see [`expired_codes`]).
    pub code_made_ms: Option<u64>,
}

/// An unscanned pairing code stays valid this long.
pub const CODE_LIFETIME_MS: u64 = 10 * 60 * 1000;

/// A pairing code was just made for this device id.
pub fn code_made(trust_store: &Path, device_id: &str) {
    update(device_id, &activity_path(trust_store), |activity| {
        activity.code_made_ms = Some(crate::now_millis());
    });
}

/// True while this record is only a code nobody has used yet.
pub fn is_unscanned_code(activity: &DeviceActivity) -> bool {
    activity.code_made_ms.is_some() && activity.last_used_ms.is_none()
}

/// Codes made more than [`CODE_LIFETIME_MS`] ago that never connected: they are not devices.
pub fn expired_codes(all: &BTreeMap<String, DeviceActivity>, now_ms: u64) -> Vec<String> {
    all.iter()
        .filter(|(_, activity)| {
            is_unscanned_code(activity)
                && activity
                    .code_made_ms
                    .is_some_and(|made| now_ms.saturating_sub(made) > CODE_LIFETIME_MS)
        })
        .map(|(id, _)| id.clone())
        .collect()
}

/// A device let in by "Ask to connect" says its name up front.
pub fn name_device(trust_store: &Path, device_id: &str, name: &str) {
    if let Some(name) = clean_name(name) {
        update(device_id, &activity_path(trust_store), |activity| {
            activity.name = Some(name)
        });
    }
}

/// Drop the records of devices that no longer exist.
pub fn forget_records(trust_store: &Path, device_ids: &[String]) {
    let path = activity_path(trust_store);
    let mut all = load(&path);
    let before = all.len();
    for id in device_ids {
        all.remove(id);
    }
    if all.len() != before {
        let _ = write_private(&path, &all);
    }
}

struct Recorder {
    path: PathBuf,
    sessions: HashMap<String, String>,
}

static RECORDER: OnceLock<Mutex<Recorder>> = OnceLock::new();

pub fn activity_path(trust_store: &Path) -> PathBuf {
    trust_store.with_file_name("device-activity.json")
}

/// Record next to this trust store from now on.
pub fn configure(trust_store: &Path) {
    let _ = RECORDER.set(Mutex::new(Recorder {
        path: activity_path(trust_store),
        sessions: HashMap::new(),
    }));
}

pub fn load(path: &Path) -> BTreeMap<String, DeviceActivity> {
    std::fs::read(path)
        .ok()
        .and_then(|bytes| serde_json::from_slice(&bytes).ok())
        .unwrap_or_default()
}

fn update(device_id: &str, path: &Path, change: impl FnOnce(&mut DeviceActivity)) {
    let mut all = load(path);
    change(all.entry(device_id.to_owned()).or_default());
    if let Err(error) = write_private(path, &all) {
        tracing::debug!("cannot record device activity: {error}");
    }
}

fn write_private(path: &Path, all: &BTreeMap<String, DeviceActivity>) -> std::io::Result<()> {
    let bytes = serde_json::to_vec_pretty(all)?;
    let tmp = path.with_extension(format!("{}.tmp", std::process::id()));
    let mut options = std::fs::OpenOptions::new();
    options.write(true).create(true).truncate(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    use std::io::Write as _;
    let mut file = options.open(&tmp)?;
    file.write_all(&bytes)?;
    file.sync_all()?;
    std::fs::rename(tmp, path)
}

/// A paired device proved its credential and opened a session.
pub fn admitted(session_id: &str, device_id: &str, remote: SocketAddr) {
    let Some(recorder) = RECORDER.get() else {
        return;
    };
    let mut recorder = recorder.lock();
    recorder
        .sessions
        .insert(session_id.to_owned(), device_id.to_owned());
    let path = recorder.path.clone();
    update(device_id, &path, |activity| {
        activity.last_used_ms = Some(crate::now_millis());
        activity.last_address = Some(remote.ip().to_string());
    });
}

/// The device behind this session says what it is called.
pub fn named(session_id: &str, name: &str) -> bool {
    let Some(name) = clean_name(name) else {
        return false;
    };
    let Some(recorder) = RECORDER.get() else {
        return false;
    };
    let recorder = recorder.lock();
    let Some(device_id) = recorder.sessions.get(session_id).cloned() else {
        return false;
    };
    let path = recorder.path.clone();
    update(&device_id, &path, |activity| activity.name = Some(name));
    true
}

pub fn ended(session_id: &str) {
    if let Some(recorder) = RECORDER.get() {
        recorder.lock().sessions.remove(session_id);
    }
}

/// Printable, single-line and bounded: it is shown in panels and terminals.
fn clean_name(raw: &str) -> Option<String> {
    let name: String = raw
        .chars()
        .filter(|c| !c.is_control())
        .take(MAX_NAME_CHARS)
        .collect::<String>()
        .trim()
        .to_owned();
    (!name.is_empty()).then_some(name)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn names_are_single_line_and_bounded() {
        assert_eq!(clean_name("  Galaxy\nS25 \u{7}"), Some("GalaxyS25".into()));
        assert_eq!(clean_name("\n\t "), None);
        assert_eq!(
            clean_name(&"x".repeat(200)).unwrap().chars().count(),
            MAX_NAME_CHARS
        );
    }

    #[test]
    fn only_old_unscanned_codes_expire() {
        let now = 100 * CODE_LIFETIME_MS;
        let mut all = BTreeMap::new();
        all.insert(
            "old-code".into(),
            DeviceActivity {
                code_made_ms: Some(now - CODE_LIFETIME_MS - 1),
                ..Default::default()
            },
        );
        all.insert(
            "fresh-code".into(),
            DeviceActivity {
                code_made_ms: Some(now - 1_000),
                ..Default::default()
            },
        );
        all.insert(
            "scanned".into(),
            DeviceActivity {
                code_made_ms: Some(1),
                last_used_ms: Some(2),
                ..Default::default()
            },
        );
        all.insert("legacy".into(), DeviceActivity::default());
        assert_eq!(expired_codes(&all, now), vec!["old-code".to_owned()]);
    }

    #[test]
    fn activity_round_trips_privately() {
        let dir = std::env::temp_dir().join(format!("lumina-activity-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("device-activity.json");
        update("phone", &path, |a| a.name = Some("Galaxy S25".into()));
        update("phone", &path, |a| a.last_used_ms = Some(5));
        let all = load(&path);
        assert_eq!(all["phone"].name.as_deref(), Some("Galaxy S25"));
        assert_eq!(all["phone"].last_used_ms, Some(5));
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            assert_eq!(
                std::fs::metadata(&path).unwrap().permissions().mode() & 0o777,
                0o600
            );
        }
        let _ = std::fs::remove_dir_all(dir);
    }
}
