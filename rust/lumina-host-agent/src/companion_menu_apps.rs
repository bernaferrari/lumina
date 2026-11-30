//! Desktop-entry discovery for the same XDG application roots and hide list as
//! Quickshell's AppLibrary. Installed apps are catalog metadata, not running
//! windows, and are launched by a host-owned desktop ID rather than an `Exec`
//! string supplied by the phone.
use std::{
    collections::{HashMap, HashSet},
    fmt::Write,
    io::Read,
    path::{Path, PathBuf},
};

const MAX_ENTRY_BYTES: usize = 256 * 1024;
const MAX_ENTRIES: usize = 512;
const MAX_DISCOVERED_FILES: usize = 2_048;
const MAX_DESKTOP_ID_BYTES: usize = 256;
const MAX_LAUNCH_ID_BYTES: usize = 36;
const MAX_LABEL_CHARS: usize = 128;
const MAX_ICON_CHARS: usize = 256;

#[derive(Clone, Debug, PartialEq, Eq)]
pub(super) struct AppEntry {
    pub launch_id: String,
    pub desktop_id: String,
    pub label: String,
    pub icon: String,
}

pub(super) fn entries(omarchy: &Path) -> Vec<AppEntry> {
    let roots = data_roots();
    let hides =
        std::fs::read_to_string(omarchy.join("default/omarchy/launcher.hides")).unwrap_or_default();
    let desktop = std::env::var("XDG_CURRENT_DESKTOP")
        .ok()
        .filter(|value| !value.trim().is_empty())
        .unwrap_or_else(|| "Hyprland".into());
    let locale = std::env::var("LC_MESSAGES")
        .or_else(|_| std::env::var("LANG"))
        .unwrap_or_default();
    discover(&roots, &hides, &desktop, &locale, executable_available)
}

/// Resolve a phone-provided opaque ID against a fresh host catalog. The
/// desktop file is reread and all visibility/eligibility rules are reapplied
/// at use time, so a stale or hidden row cannot be launched.
pub(super) fn resolve_launch_target(omarchy: &Path, launch_id: &str) -> Option<String> {
    if !valid_launch_id(launch_id) {
        return None;
    }
    let matches: Vec<_> = entries(omarchy)
        .into_iter()
        .filter(|entry| entry.launch_id == launch_id)
        .map(|entry| entry.desktop_id)
        .collect();
    match matches.as_slice() {
        [desktop_id] => Some(desktop_id.clone()),
        _ => None,
    }
}

fn data_roots() -> Vec<PathBuf> {
    let mut roots = Vec::new();
    if let Some(home) = std::env::var_os("XDG_DATA_HOME")
        .filter(|value| !value.is_empty())
        .map(PathBuf::from)
        .or_else(|| std::env::var_os("HOME").map(|home| PathBuf::from(home).join(".local/share")))
    {
        roots.push(home);
    }
    let data_dirs = std::env::var_os("XDG_DATA_DIRS")
        .filter(|value| !value.is_empty())
        .unwrap_or_else(|| "/usr/local/share:/usr/share".into());
    roots.extend(std::env::split_paths(&data_dirs));
    roots
}

fn read_entry_bounded(path: &Path, max_bytes: usize) -> Option<String> {
    let file = std::fs::File::open(path).ok()?;
    let mut bytes = Vec::new();
    file.take((max_bytes as u64).saturating_add(1))
        .read_to_end(&mut bytes)
        .ok()?;
    if bytes.len() > max_bytes {
        return None;
    }
    String::from_utf8(bytes).ok()
}

fn discover<F>(
    roots: &[PathBuf],
    hides: &str,
    desktop: &str,
    locale: &str,
    try_exec_available: F,
) -> Vec<AppEntry>
where
    F: Fn(&str) -> bool + Copy,
{
    let hidden: HashSet<_> = hides
        .lines()
        .map(str::trim)
        .filter(|line| !line.is_empty() && !line.starts_with('#'))
        .map(normalize_desktop_id)
        .collect();
    let mut seen = HashSet::new();
    let mut rows = Vec::new();

    for root in roots {
        let base = root.join("applications");
        let mut files = Vec::new();
        collect(&base, &base, 0, &mut files);
        files.sort_by(|left, right| left.0.cmp(&right.0).then(left.1.cmp(&right.1)));
        for (desktop_id, path) in files {
            // XDG's user directory wins over later system directories, even
            // when the user entry is hidden or otherwise ineligible.
            if !seen.insert(desktop_id.clone()) || hidden.contains(&desktop_id) {
                continue;
            }
            let Some(raw) = read_entry_bounded(&path, MAX_ENTRY_BYTES) else {
                continue;
            };
            let Some((label, icon)) = entry_fields_with(&raw, desktop, locale, try_exec_available)
            else {
                continue;
            };
            let Some(launch_id) = launch_id(&desktop_id) else {
                continue;
            };
            rows.push(AppEntry {
                launch_id,
                desktop_id,
                label,
                icon,
            });
            if rows.len() >= MAX_ENTRIES {
                break;
            }
        }
        if rows.len() >= MAX_ENTRIES {
            break;
        }
    }

    // A fixed digest keeps the client target short and independent of labels
    // or enumeration order. A collision is not launch-safe, so omit every
    // colliding row rather than guessing at use time.
    let mut counts = HashMap::new();
    for row in &rows {
        *counts.entry(row.launch_id.clone()).or_insert(0usize) += 1;
    }
    rows.retain(|row| counts.get(&row.launch_id) == Some(&1));
    rows.sort_by(|left, right| {
        left.label
            .to_lowercase()
            .cmp(&right.label.to_lowercase())
            .then(left.launch_id.cmp(&right.launch_id))
    });
    rows
}

fn collect(base: &Path, dir: &Path, depth: usize, out: &mut Vec<(String, PathBuf)>) {
    if depth > 5 || out.len() >= MAX_DISCOVERED_FILES {
        return;
    }
    let Ok(entries) = std::fs::read_dir(dir) else {
        return;
    };
    for entry in entries.flatten() {
        if out.len() >= MAX_DISCOVERED_FILES {
            return;
        }
        let Ok(file_type) = entry.file_type() else {
            continue;
        };
        let path = entry.path();
        if file_type.is_dir() {
            collect(base, &path, depth + 1, out);
        } else if file_type.is_file() && path.extension().is_some_and(|ext| ext == "desktop") {
            let Some(relative) = path.strip_prefix(base).ok() else {
                continue;
            };
            let Some(desktop_id) = relative
                .to_str()
                .and_then(|value| value.strip_suffix(".desktop"))
                .map(|value| value.replace('/', "-"))
                .filter(|value| valid_desktop_id(value))
            else {
                continue;
            };
            out.push((desktop_id, path));
        }
    }
}

#[cfg(test)]
fn entry_fields(raw: &str, desktop: &str) -> Option<(String, String)> {
    let locale = std::env::var("LC_MESSAGES")
        .or_else(|_| std::env::var("LANG"))
        .unwrap_or_default();
    entry_fields_with(raw, desktop, &locale, executable_available)
}

fn entry_fields_with<F>(
    raw: &str,
    desktop: &str,
    locale: &str,
    try_exec_available: F,
) -> Option<(String, String)>
where
    F: Fn(&str) -> bool,
{
    let mut active = false;
    let mut fields = HashMap::new();
    for line in raw.lines().map(str::trim) {
        if line.starts_with('[') {
            active = line == "[Desktop Entry]";
            continue;
        }
        if active
            && !line.starts_with('#')
            && let Some((key, value)) = line.split_once('=')
        {
            fields.insert(key.trim(), value.trim());
        }
    }
    if fields.get("Type").copied() != Some("Application")
        || is_true(fields.get("Hidden").copied())
        || is_true(fields.get("NoDisplay").copied())
    {
        return None;
    }
    let desktops: Vec<_> = desktop
        .split(':')
        .map(str::trim)
        .filter(|value| !value.is_empty())
        .collect();
    if let Some(only) = fields.get("OnlyShowIn")
        && !desktop_list_matches(only, &desktops)
    {
        return None;
    }
    if let Some(excluded) = fields.get("NotShowIn")
        && desktop_list_matches(excluded, &desktops)
    {
        return None;
    }
    if let Some(program) = fields.get("TryExec")
        && (program.is_empty() || !try_exec_available(program))
    {
        return None;
    }
    let locale = locale.split(['.', '@']).next().unwrap_or("");
    let key = format!("Name[{locale}]");
    let language = format!("Name[{}]", locale.split('_').next().unwrap_or(""));
    let label = fields
        .get(key.as_str())
        .or_else(|| fields.get(language.as_str()))
        .or_else(|| fields.get("Name"))
        .filter(|value| !value.is_empty())
        .map(|value| bounded_label(value))?;
    let icon = fields
        .get("Icon")
        .copied()
        .unwrap_or_default()
        .chars()
        .take(MAX_ICON_CHARS)
        .collect();
    Some((label, icon))
}

fn is_true(value: Option<&str>) -> bool {
    value.is_some_and(|value| value.eq_ignore_ascii_case("true"))
}

fn desktop_list_matches(list: &str, desktops: &[&str]) -> bool {
    list.split(';')
        .map(str::trim)
        .filter(|value| !value.is_empty())
        .any(|value| desktops.iter().any(|desktop| desktop == &value))
}

fn bounded_label(value: &str) -> String {
    value
        .replace("\\s", " ")
        .replace("\\n", " ")
        .replace("\\t", " ")
        .replace("\\r", " ")
        .replace("\\\\", "\\")
        .chars()
        .take(MAX_LABEL_CHARS)
        .collect()
}

fn normalize_desktop_id(value: &str) -> String {
    value.trim().trim_end_matches(".desktop").replace('/', "-")
}

fn valid_desktop_id(value: &str) -> bool {
    !value.is_empty() && value.len() <= MAX_DESKTOP_ID_BYTES && !value.chars().any(char::is_control)
}

fn launch_id(desktop_id: &str) -> Option<String> {
    if !valid_desktop_id(desktop_id) {
        return None;
    }
    let mut first = 0xcbf29ce484222325u64;
    let mut second = 0x84222325cbf29ce4u64;
    for byte in desktop_id.as_bytes() {
        first ^= u64::from(*byte);
        first = first.wrapping_mul(0x100000001b3);
        second ^= u64::from(*byte).rotate_left(13);
        second = second.wrapping_mul(0x100000001b3 ^ 0x9e3779b97f4a7c15);
    }
    let mut id = String::with_capacity(MAX_LAUNCH_ID_BYTES);
    write!(&mut id, "app:{first:016x}{second:016x}").ok()?;
    (id.len() == MAX_LAUNCH_ID_BYTES).then_some(id)
}

fn valid_launch_id(value: &str) -> bool {
    value.len() == MAX_LAUNCH_ID_BYTES
        && value.starts_with("app:")
        && value[4..].bytes().all(|byte| byte.is_ascii_hexdigit())
}

pub(super) fn executable_available(program: &str) -> bool {
    if program.starts_with('/') {
        return executable_file(Path::new(program));
    }
    std::env::var_os("PATH")
        .into_iter()
        .flat_map(|value| std::env::split_paths(&value).collect::<Vec<_>>())
        .any(|dir| executable_file(&dir.join(program)))
}

fn executable_file(path: &Path) -> bool {
    let Ok(metadata) = std::fs::metadata(path) else {
        return false;
    };
    if !metadata.is_file() {
        return false;
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        metadata.permissions().mode() & 0o111 != 0
    }
    #[cfg(not(unix))]
    {
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    struct Fixture {
        root: PathBuf,
    }

    impl Fixture {
        fn new(name: &str) -> Self {
            let root = std::env::temp_dir().join(format!(
                "lumina-companion-menu-apps-{}-{}",
                std::process::id(),
                name
            ));
            let _ = fs::remove_dir_all(&root);
            fs::create_dir_all(root.join("applications")).unwrap();
            Self { root }
        }

        fn write(&self, name: &str, contents: &str) {
            let path = self.root.join("applications").join(name);
            if let Some(parent) = path.parent() {
                fs::create_dir_all(parent).unwrap();
            }
            fs::write(path, contents).unwrap();
        }
    }

    impl Drop for Fixture {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.root);
        }
    }

    fn application(name: &str, extra: &str) -> String {
        format!(
            "[Desktop Entry]\nType=Application\nName={name}\nIcon=icon-{name}\nExec=ignored --no-shell\n{extra}"
        )
    }

    #[test]
    fn fixture_catalog_is_sorted_and_filters_desktop_entries() {
        let fixture = Fixture::new("catalog");
        fixture.write("zulu.desktop", &application("Zulu", ""));
        fixture.write("hidden.desktop", &application("Hidden", "Hidden=TrUe\n"));
        fixture.write(
            "nodisplay.desktop",
            &application("No display", "NoDisplay=true\n"),
        );
        fixture.write(
            "gnome.desktop",
            &application("GNOME", "OnlyShowIn=GNOME;\n"),
        );
        fixture.write(
            "hypr.desktop",
            &application("Not Hyprland", "NotShowIn=Hyprland;\n"),
        );
        fixture.write("link.desktop", "[Desktop Entry]\nType=Link\nName=Link\n");
        fixture.write("nested/alpha.desktop", &application("Alpha", ""));

        let rows = discover(
            std::slice::from_ref(&fixture.root),
            "# comments are ignored\n",
            "Hyprland",
            "en_US.UTF-8",
            |_| true,
        );
        assert_eq!(
            rows.iter()
                .map(|row| row.label.as_str())
                .collect::<Vec<_>>(),
            ["Alpha", "Zulu"]
        );
        assert_eq!(rows[0].desktop_id, "nested-alpha");
        assert_eq!(rows[0].icon, "icon-Alpha");
        assert!(rows.iter().all(|row| row.launch_id.starts_with("app:")));
    }

    #[test]
    fn fixture_user_entry_masks_system_entry_and_launcher_hide_list() {
        let user = Fixture::new("user");
        let system = Fixture::new("system");
        user.write(
            "masked.desktop",
            &application("User hidden", "Hidden=true\n"),
        );
        user.write("listed.desktop", &application("Listed hidden", ""));
        system.write("masked.desktop", &application("System copy", ""));
        system.write("listed.desktop", &application("System listed", ""));
        system.write("visible.desktop", &application("Visible", ""));

        let rows = discover(
            &[user.root.clone(), system.root.clone()],
            "listed.desktop\n",
            "Hyprland",
            "",
            |_| true,
        );
        assert_eq!(
            rows.iter()
                .map(|row| row.label.as_str())
                .collect::<Vec<_>>(),
            ["Visible"]
        );
    }

    #[test]
    fn fixture_launch_id_is_stable_and_revalidated_at_use_time() {
        let fixture = Fixture::new("revalidation");
        fixture.write("example.desktop", &application("Original", ""));
        let first = discover(
            std::slice::from_ref(&fixture.root),
            "",
            "Hyprland",
            "",
            |_| true,
        );
        let expected_launch_id = first[0].launch_id.clone();
        assert_eq!(expected_launch_id, launch_id("example").unwrap());
        assert_eq!(expected_launch_id.len(), MAX_LAUNCH_ID_BYTES);
        assert!(valid_launch_id(&expected_launch_id));
        assert!(!valid_launch_id("uwsm-app -- gtk-launch example.desktop"));

        fixture.write("example.desktop", &application("Renamed", ""));
        let renamed = discover(
            std::slice::from_ref(&fixture.root),
            "",
            "Hyprland",
            "",
            |_| true,
        );
        assert_eq!(renamed[0].launch_id, expected_launch_id);
        assert_eq!(renamed[0].desktop_id, "example");

        fixture.write(
            "example.desktop",
            &application("Hidden now", "Hidden=true\n"),
        );
        assert!(
            discover(
                std::slice::from_ref(&fixture.root),
                "",
                "Hyprland",
                "",
                |_| true,
            )
            .is_empty()
        );
    }

    #[test]
    fn oversized_desktop_entry_is_rejected_by_bounded_read() {
        let fixture = Fixture::new("oversized");
        let oversized = application(
            "Oversized",
            &"X-padding=abcdefghijklmnopqrstuvwxyz
"
            .repeat(MAX_ENTRY_BYTES / 32),
        );
        assert!(oversized.len() > MAX_ENTRY_BYTES);
        fixture.write("oversized.desktop", &oversized);
        let path = fixture.root.join("applications/oversized.desktop");
        assert!(read_entry_bounded(&path, MAX_ENTRY_BYTES).is_none());
        assert!(
            discover(
                std::slice::from_ref(&fixture.root),
                "",
                "Hyprland",
                "",
                |_| true,
            )
            .is_empty()
        );
    }

    #[test]
    fn localized_labels_and_try_exec_are_host_resolved() {
        let raw = "[Desktop Entry]\nType=Application\nName=Default\nName[pt_BR]=Brasil\nTryExec=fixture\n";
        assert_eq!(
            entry_fields_with(raw, "Hyprland", "pt_BR.UTF-8", |program| program
                == "fixture"),
            Some(("Brasil".into(), "".into()))
        );
        assert!(entry_fields_with(raw, "Hyprland", "pt_BR.UTF-8", |_| false).is_none());
    }

    #[test]
    fn raw_exec_is_not_part_of_the_catalog_entry() {
        let fixture = Fixture::new("exec");
        fixture.write(
            "untrusted.desktop",
            &application("Safe label", "Exec=sh -c 'touch /tmp/pwned'\n"),
        );
        let rows = discover(
            std::slice::from_ref(&fixture.root),
            "",
            "Hyprland",
            "",
            |_| true,
        );
        assert_eq!(rows.len(), 1);
        assert!(!format!("{:?}", rows[0]).contains("touch /tmp/pwned"));
    }

    #[test]
    fn hides_overrides_and_other_desktops() {
        let base = "[Desktop Entry]\nType=Application\nName=Terminal\n";
        assert_eq!(
            entry_fields(base, "Hyprland"),
            Some(("Terminal".into(), "".into()))
        );
        for tail in [
            "Hidden=true",
            "NoDisplay=true",
            "OnlyShowIn=GNOME;",
            "NotShowIn=Hyprland;",
        ] {
            assert!(entry_fields(&format!("{base}{tail}"), "Hyprland").is_none());
        }
    }
}
