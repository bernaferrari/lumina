//! Current Omarchy popup snapshots, without history, assets or executable hints.
//! Installed Quickshell has no list/exact-ID dismissal IPC. Its active files are
//! the read contract; display IDs below must never be used to dismiss a popup.

use lumina_core::companion::CompanionNotification;
use serde_json::Value;

const MAX_POPUP_BYTES: usize = 64 * 1024;
#[cfg(target_os = "linux")]
const MAX_ENTRIES: usize = 128;
#[cfg(target_os = "linux")]
const MAX_VISIBLE: usize = 16;

#[cfg(target_os = "linux")]
pub(super) enum Provider {
    Mako,
    Quickshell(u32),
}

#[cfg(target_os = "linux")]
pub(super) fn current_provider(deadline: Option<std::time::Instant>) -> Option<Provider> {
    use std::io::Read;
    use std::os::unix::fs::MetadataExt;
    use std::process::{Command, Stdio};
    let timeout = notification_wait(deadline)?;
    let child = Command::new("busctl")
        .args([
            "--user",
            "--timeout=1",
            "--json=short",
            "call",
            "org.freedesktop.DBus",
            "/org/freedesktop/DBus",
            "org.freedesktop.DBus",
            "GetConnectionUnixProcessID",
            "s",
            "org.freedesktop.Notifications",
        ])
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()
        .ok()?;
    let bytes = super::read_bounded_notification_output(child, timeout)?;
    let value: Value = serde_json::from_slice(&bytes).ok()?;
    if value.get("type")?.as_str()? != "u" {
        return None;
    }
    let [pid] = value.get("data")?.as_array()?.as_slice() else {
        return None;
    };
    let pid = u32::try_from(pid.as_u64()?).ok().filter(|pid| *pid > 0)?;
    let file = std::fs::File::open(format!("/proc/{pid}/comm")).ok()?;
    // SAFETY: geteuid has no pointer arguments or caller preconditions.
    if file.metadata().ok()?.uid() != unsafe { libc::geteuid() } {
        return None;
    }
    let mut name = String::new();
    file.take(65).read_to_string(&mut name).ok()?;
    match name.trim() {
        "mako" => Some(Provider::Mako),
        "quickshell" => Some(Provider::Quickshell(pid)),
        _ => None,
    }
}

#[cfg(target_os = "linux")]
pub(super) fn notification_wait(
    deadline: Option<std::time::Instant>,
) -> Option<std::time::Duration> {
    let limit = std::time::Duration::from_secs(2);
    let remaining = deadline.map_or(limit, |end| {
        end.saturating_duration_since(std::time::Instant::now())
    });
    (!remaining.is_zero()).then_some(remaining.min(limit))
}

#[cfg(target_os = "linux")]
pub(super) fn read_quickshell(
    pid: u32,
    deadline: Option<std::time::Instant>,
) -> Option<Vec<CompanionNotification>> {
    let rows = read_active_directory(&dirs::home_dir()?)?;
    // Do not publish a previous owner's snapshot during a daemon handoff.
    match current_provider(deadline)? {
        Provider::Quickshell(current) if current == pid => Some(rows),
        _ => None,
    }
}

/// File name and provider-assigned identity must agree. Notification IDs restart
/// across server generations, so timestamp participates in the stable display
/// key. A detected 32-bit collision fails the list rather than aliasing rows.
fn parse_popup(name: &str, bytes: &[u8]) -> Option<(u64, CompanionNotification)> {
    if bytes.len() > MAX_POPUP_BYTES {
        return None;
    }
    let (timestamp, original_id) = name.strip_suffix(".json")?.split_once('-')?;
    let timestamp: u64 = timestamp.parse().ok()?;
    let original_id: u32 = original_id.parse().ok()?;
    if timestamp == 0
        || timestamp > (1_u64 << 53) - 1
        || original_id == 0
        || name != format!("{timestamp}-{original_id}.json")
    {
        return None;
    }
    let value: Value = serde_json::from_slice(bytes).ok()?;
    if value.get("timestamp")?.as_u64()? != timestamp
        || value.get("originalId")?.as_u64()? != u64::from(original_id)
        || value.get("id")?.as_u64()? != u64::from(original_id)
    {
        return None;
    }
    fn text(value: &Value, field: &str) -> Option<String> {
        Some(
            value
                .get(field)?
                .as_str()?
                .chars()
                .filter(|c| !c.is_control() || matches!(c, '\n' | '\t'))
                .take(super::MAX_TEXT_CHARS)
                .collect(),
        )
    }
    // FNV display key, not a capability or provider action identifier.
    let id = b"omarchy-popup/"
        .iter()
        .chain(name.as_bytes())
        .fold(2_166_136_261_u32, |hash, byte| {
            (hash ^ u32::from(*byte)).wrapping_mul(16_777_619)
        })
        .max(1);
    Some((
        timestamp,
        CompanionNotification {
            id,
            app: text(&value, "app")?,
            summary: text(&value, "summary")?,
            body: text(&value, "body")?,
        },
    ))
}

#[cfg(target_os = "linux")]
fn read_active_directory(home: &std::path::Path) -> Option<Vec<CompanionNotification>> {
    use std::collections::HashSet;
    use std::ffi::CString;
    use std::io::Read;
    use std::os::fd::{AsRawFd, FromRawFd};
    use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
    use std::time::{Duration, Instant};
    let deadline = Instant::now() + Duration::from_millis(250);
    // SAFETY: geteuid has no pointer arguments or caller preconditions.
    let uid = unsafe { libc::geteuid() };
    fn owned_directory(file: &std::fs::File, uid: u32) -> Option<()> {
        let meta = file.metadata().ok()?;
        (meta.is_dir() && meta.uid() == uid && meta.mode() & 0o022 == 0).then_some(())
    }
    let mut dir = std::fs::OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(home)
        .ok()?;
    owned_directory(&dir, uid)?;
    // Open each component relative to a held directory; no child symlink can
    // redirect the reader into history or arbitrary user files.
    for component in [".local", "state", "omarchy", "notifications"] {
        let name = CString::new(component).ok()?;
        // SAFETY: live directory FD and NUL-terminated fixed component; returned
        // descriptor is transferred exactly once into File on success.
        let fd = unsafe {
            libc::openat(
                dir.as_raw_fd(),
                name.as_ptr(),
                libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC,
            )
        };
        if fd < 0 {
            return None;
        }
        dir = unsafe { std::fs::File::from_raw_fd(fd) };
        owned_directory(&dir, uid)?;
    }
    let entries = std::fs::read_dir(format!("/proc/self/fd/{}", dir.as_raw_fd())).ok()?;
    let mut rows = Vec::new();
    let mut identities = HashSet::new();
    let mut bytes_read = 0;
    for (index, entry) in entries.enumerate() {
        if index >= MAX_ENTRIES || Instant::now() >= deadline {
            return None;
        }
        let entry = entry.ok()?;
        let name = entry.file_name();
        let name = name.to_str()?;
        if !name.ends_with(".json") {
            continue;
        }
        let c_name = CString::new(name.as_bytes()).ok()?;
        // SAFETY: directory FD is held, name has no NUL. O_NONBLOCK prevents a
        // FIFO masquerading as a JSON file from blocking before fstat rejects it.
        let fd = unsafe {
            libc::openat(
                dir.as_raw_fd(),
                c_name.as_ptr(),
                libc::O_RDONLY | libc::O_NOFOLLOW | libc::O_NONBLOCK | libc::O_CLOEXEC,
            )
        };
        if fd < 0 {
            // An active popup can be archived while enumerating. Only ENOENT is
            // an ordinary disappearance; permission/symlink failures stay errors.
            if std::io::Error::last_os_error().kind() == std::io::ErrorKind::NotFound {
                continue;
            }
            return None;
        }
        let file = unsafe { std::fs::File::from_raw_fd(fd) };
        let meta = file.metadata().ok()?;
        if !meta.is_file()
            || meta.uid() != uid
            || meta.nlink() != 1
            || meta.mode() & 0o022 != 0
            || meta.len() > MAX_POPUP_BYTES as u64
        {
            return None;
        }
        let mut bytes = Vec::new();
        file.take((MAX_POPUP_BYTES + 1) as u64)
            .read_to_end(&mut bytes)
            .ok()?;
        bytes_read += bytes.len();
        if bytes_read > super::MAX_NOTIFICATION_LIST_BYTES || Instant::now() >= deadline {
            return None;
        }
        let row = parse_popup(name, &bytes)?;
        if !identities.insert(row.1.id) {
            return None;
        }
        rows.push(row);
    }
    if Instant::now() >= deadline {
        return None;
    }
    rows.sort_unstable_by(|a, b| b.0.cmp(&a.0).then(a.1.id.cmp(&b.1.id)));
    Some(
        rows.into_iter()
            .take(MAX_VISIBLE)
            .map(|(_, row)| row)
            .collect(),
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    fn popup(timestamp: u64, id: u32, body: &str) -> Vec<u8> {
        serde_json::to_vec(&serde_json::json!({"id":id,"originalId":id,
            "timestamp":timestamp,"app":"Mail","summary":"Synthetic fixture",
            "body":body,"appIcon":"/private/asset","image":"file:///private/image",
            "execArgv":["never-execute"],"glyph":"unused"}))
        .unwrap()
    }
    #[test]
    fn quickshell_identity_survives_updates_and_distinguishes_reused_server_ids() {
        let first = parse_popup("100-7.json", &popup(100, 7, "First"))
            .unwrap()
            .1;
        let updated = parse_popup("100-7.json", &popup(100, 7, "Updated"))
            .unwrap()
            .1;
        let next = parse_popup("101-7.json", &popup(101, 7, "Next server"))
            .unwrap()
            .1;
        assert_eq!(first.id, updated.id);
        assert_ne!(first.id, next.id);
        let wire = serde_json::to_string(&updated).unwrap();
        assert!(!wire.contains("private"));
        assert!(!wire.contains("execArgv"));
        assert!(!wire.contains("100-7.json"));
        assert_eq!(updated.body, "Updated");
    }
    #[test]
    fn quickshell_invalid_shape_identity_size_and_control_text_are_bounded() {
        for name in [
            "../100-7.json",
            "0100-7.json",
            "101-7.json",
            "100-8.json",
            "100-7.json/extra",
        ] {
            assert!(parse_popup(name, &popup(100, 7, "fixture")).is_none());
        }
        assert!(parse_popup("100-7.json", b"{\"app\":1}").is_none());
        assert!(parse_popup("100-7.json", &vec![b' '; MAX_POPUP_BYTES + 1]).is_none());
        let row = parse_popup("100-7.json", &popup(100, 7, &("a\u{1b}".repeat(1000))))
            .unwrap()
            .1;
        assert_eq!(row.body, "a".repeat(super::super::MAX_TEXT_CHARS));
    }
    #[cfg(target_os = "linux")]
    #[test]
    fn quickshell_actual_files_are_bounded_and_never_follow_symlinks_or_read_history() {
        use std::os::unix::fs::{PermissionsExt, symlink};
        let home = std::env::temp_dir().join(format!(
            "lumina-notifications-{}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        std::fs::create_dir(&home).unwrap();
        std::fs::set_permissions(&home, std::fs::Permissions::from_mode(0o700)).unwrap();
        let active = home.join(".local/state/omarchy/notifications");
        std::fs::create_dir_all(active.join("history")).unwrap();
        assert_eq!(read_active_directory(&home), Some(Vec::new()));
        std::fs::write(active.join("history/99-7.json"), popup(99, 7, "Past")).unwrap();
        std::fs::write(active.join("100-7.json"), popup(100, 7, "First")).unwrap();
        std::fs::write(active.join("101-7.json"), popup(101, 7, "Latest")).unwrap();
        let rows = read_active_directory(&home).unwrap();
        assert_eq!(
            rows.iter().map(|r| r.body.as_str()).collect::<Vec<_>>(),
            ["Latest", "First"]
        );
        symlink("history/99-7.json", active.join("99-7.json")).unwrap();
        assert!(read_active_directory(&home).is_none());
        std::fs::remove_file(active.join("99-7.json")).unwrap();
        std::fs::write(active.join("102-7.json"), vec![b'x'; MAX_POPUP_BYTES + 1]).unwrap();
        assert!(read_active_directory(&home).is_none());
        std::fs::remove_file(active.join("102-7.json")).unwrap();
        for index in 0..MAX_ENTRIES {
            std::fs::write(active.join(format!("unused-{index}")), b"").unwrap();
        }
        assert!(read_active_directory(&home).is_none());
        std::fs::remove_dir_all(&home).unwrap();
        assert!(read_active_directory(&home).is_none());
    }
}
