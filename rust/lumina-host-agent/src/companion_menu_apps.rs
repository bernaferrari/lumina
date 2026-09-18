//! Desktop-entry discovery for the same XDG application roots and hide list as
//! Quickshell's AppLibrary. Launch by desktop ID, never parse/execute Exec here.
use std::{
    collections::{HashMap, HashSet},
    path::{Path, PathBuf},
};

pub(super) fn entries(omarchy: &Path) -> Vec<(String, String, String)> {
    let mut roots = Vec::new();
    if let Some(home) = std::env::var_os("XDG_DATA_HOME")
        .map(PathBuf::from)
        .or_else(|| std::env::var_os("HOME").map(|h| PathBuf::from(h).join(".local/share")))
    {
        roots.push(home);
    }
    roots.extend(
        std::env::var("XDG_DATA_DIRS")
            .unwrap_or_else(|_| "/usr/local/share:/usr/share".into())
            .split(':')
            .map(PathBuf::from),
    );
    let hides =
        std::fs::read_to_string(omarchy.join("default/omarchy/launcher.hides")).unwrap_or_default();
    let hidden: HashSet<_> = hides
        .lines()
        .map(|s| s.trim().trim_end_matches(".desktop").to_owned())
        .collect();
    let mut seen = HashSet::new();
    let mut rows = Vec::new();
    let desktop = std::env::var("XDG_CURRENT_DESKTOP").unwrap_or_else(|_| "Hyprland".into());
    for root in roots {
        let base = root.join("applications");
        let mut files = Vec::new();
        collect(&base, &base, 0, &mut files);
        files.sort();
        for (id, path) in files {
            // A hidden user override masks the system file too.
            if !seen.insert(id.clone()) || hidden.contains(&id) {
                continue;
            }
            let Ok(raw) = std::fs::read_to_string(path) else {
                continue;
            };
            if raw.len() > 256 * 1024 {
                continue;
            }
            let Some((label, icon)) = entry_fields(&raw, &desktop) else {
                continue;
            };
            rows.push((
                label,
                format!(
                    "uwsm-app -- gtk-launch {}",
                    super::shell_quote(&(id + ".desktop"))
                ),
                icon,
            ));
        }
    }
    rows.sort_by(|a, b| {
        a.0.to_lowercase()
            .cmp(&b.0.to_lowercase())
            .then(a.1.cmp(&b.1))
    });
    rows
}
fn collect(base: &Path, dir: &Path, depth: usize, out: &mut Vec<(String, PathBuf)>) {
    if depth > 5 || out.len() >= 2048 {
        return;
    }
    let Ok(entries) = std::fs::read_dir(dir) else {
        return;
    };
    for entry in entries.take(2048).flatten() {
        let path = entry.path();
        if path.is_dir() {
            collect(base, &path, depth + 1, out);
        } else if path.extension().is_some_and(|x| x == "desktop") {
            if let Ok(relative) = path.strip_prefix(base) {
                out.push((
                    relative
                        .to_string_lossy()
                        .trim_end_matches(".desktop")
                        .replace('/', "-"),
                    path,
                ));
            }
        }
    }
}
fn entry_fields(raw: &str, desktop: &str) -> Option<(String, String)> {
    let mut active = false;
    let mut fields = HashMap::new();
    for line in raw.lines().map(str::trim) {
        if line.starts_with('[') {
            active = line == "[Desktop Entry]";
            continue;
        }
        if active && !line.starts_with('#') {
            if let Some((key, value)) = line.split_once('=') {
                fields.insert(key.trim(), value.trim());
            }
        }
    }
    if fields.get("Type") != Some(&"Application")
        || fields.get("Hidden") == Some(&"true")
        || fields.get("NoDisplay") == Some(&"true")
    {
        return None;
    }
    let desktops: Vec<_> = desktop.split(':').collect();
    if let Some(only) = fields.get("OnlyShowIn") {
        if !only.split(';').any(|x| desktops.contains(&x)) {
            return None;
        }
    }
    if let Some(excluded) = fields.get("NotShowIn") {
        if excluded.split(';').any(|x| desktops.contains(&x)) {
            return None;
        }
    }
    if let Some(program) = fields.get("TryExec") {
        let available = if program.starts_with('/') {
            Path::new(program).is_file()
        } else {
            std::env::var("PATH")
                .unwrap_or_default()
                .split(':')
                .any(|dir| Path::new(dir).join(program).is_file())
        };
        if !available {
            return None;
        }
    }
    let locale = std::env::var("LC_MESSAGES")
        .or_else(|_| std::env::var("LANG"))
        .unwrap_or_default();
    let locale = locale.split('.').next().unwrap_or("");
    let key = format!("Name[{locale}]");
    let language = format!("Name[{}]", locale.split('_').next().unwrap_or(""));
    let label = fields
        .get(key.as_str())
        .or_else(|| fields.get(language.as_str()))
        .or_else(|| fields.get("Name"))
        .filter(|s| !s.is_empty())
        .map(|s| {
            s.replace("\\s", " ")
                .replace("\\n", " ")
                .replace("\\\\", "\\")
        })?;
    let icon = fields.get("Icon").copied().unwrap_or_default().to_owned();
    Some((label, icon))
}
#[cfg(test)]
mod tests {
    use super::*;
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
