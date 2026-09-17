//! Import Omarchy menu metadata as data. No guards, providers or shell actions
//! from the document are executed; supported semantic actions have fixed argv.
use lumina_core::companion::{CompanionAction, CompanionMenuItem};
use serde_json::{Map, Value};
use std::{
    collections::{BTreeSet, HashSet},
    io::Read,
    path::{Path, PathBuf},
};

const MAX_BYTES: u64 = 1024 * 1024;
const MAX_ITEMS: usize = 256;
const THEME_ACTION: &str =
    "theme=$(omarchy-theme-switcher); [[ -n $theme ]] && omarchy-theme-set \"$theme\"";
const MENU_ACTIONS: &[(&str, &str)] = &[
    (
        "trigger.toggle.notifications",
        "/usr/bin/omarchy-toggle-notification-silencing",
    ),
    (
        "trigger.toggle.nightlight",
        "/usr/bin/omarchy-toggle-nightlight",
    ),
    ("trigger.toggle.top-bar", "/usr/bin/omarchy-toggle-bar"),
    (
        "trigger.toggle.window-gaps",
        "/usr/bin/omarchy-hyprland-window-gaps-toggle",
    ),
];

pub(crate) fn build() -> Vec<CompanionMenuItem> {
    let Some(metadata) = load_metadata() else {
        return Vec::new();
    };
    catalog(&metadata, installed_themes(), executable)
}

pub(crate) fn menu_action_command(id: &str) -> Option<(&'static str, &'static [&'static str])> {
    // Re-read the document: a removed or reassigned entry must stop being callable.
    let metadata = load_metadata()?;
    let program = supported_command(id, metadata.get(id)?)?;
    let catalog = catalog(&metadata, Vec::new(), executable);
    catalog
        .iter()
        .any(|item| {
            item.action
                .as_ref()
                .is_some_and(|a| a.action_type == "menu_action" && a.target.as_deref() == Some(id))
        })
        .then_some((program, &[]))
}

fn executable(program: &str) -> bool {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        std::fs::metadata(program).is_ok_and(|m| m.is_file() && m.permissions().mode() & 0o111 != 0)
    }
    #[cfg(not(unix))]
    {
        Path::new(program).is_file()
    }
}

fn supported_command(id: &str, node: &Value) -> Option<&'static str> {
    if !text(node, "when").is_empty() {
        return None;
    }
    MENU_ACTIONS.iter().find_map(|(candidate, program)| {
        (*candidate == id && text(node, "action") == program.trim_start_matches("/usr/bin/"))
            .then_some(*program)
    })
}

fn catalog(
    metadata: &Map<String, Value>,
    themes: Vec<String>,
    available: impl Fn(&str) -> bool,
) -> Vec<CompanionMenuItem> {
    let mut leaves = Vec::new();
    for (id, node) in metadata {
        if supported_command(id, node).is_some_and(|p| available(p)) {
            leaves.push((
                id.clone(),
                item(
                    id,
                    node,
                    Some(CompanionAction {
                        action_type: "menu_action".into(),
                        target: Some(id.clone()),
                    }),
                ),
            ));
        }
    }
    let theme_node = metadata
        .get("style.theme")
        .filter(|n| text(n, "when").is_empty() && text(n, "action") == THEME_ACTION);
    if theme_node.is_some() && available("/usr/bin/omarchy-theme-set") {
        for theme in themes.into_iter().take(MAX_ITEMS - 12) {
            leaves.push((
                "style.theme".into(),
                CompanionMenuItem {
                    id: format!("omarchy:style.theme:{theme}"),
                    parent_id: Some("omarchy:style.theme".into()),
                    label: theme
                        .split('-')
                        .map(|part| {
                            let mut c = part.chars();
                            c.next()
                                .map(|f| f.to_uppercase().collect::<String>() + c.as_str())
                                .unwrap_or_default()
                        })
                        .collect::<Vec<_>>()
                        .join(" "),
                    description: None,
                    action: Some(CompanionAction {
                        action_type: "theme".into(),
                        target: Some(theme),
                    }),
                },
            ));
        }
    }
    let mut keep = HashSet::new();
    let mut accepted = Vec::new();
    for (source_id, leaf) in leaves {
        let mut cursor = if leaf
            .action
            .as_ref()
            .is_some_and(|a| a.action_type == "theme")
        {
            Some(source_id)
        } else {
            parent(&source_id, &metadata[&source_id])
        };
        let mut ancestors = Vec::new();
        let mut seen = HashSet::new();
        let mut valid = true;
        while let Some(id) = cursor {
            let Some(node) = metadata.get(&id) else {
                valid = false;
                break;
            };
            if ancestors.len() >= 12
                || !seen.insert(id.clone())
                || !text(node, "when").is_empty()
                || (id != "style.theme"
                    && (!text(node, "action").is_empty()
                        || !text(node, "target").is_empty()
                        || !text(node, "provider").is_empty()))
            {
                valid = false;
                break;
            }
            cursor = parent(&id, node);
            ancestors.push(id);
        }
        if valid {
            keep.extend(ancestors);
            accepted.push(leaf);
        }
    }
    let mut result: Vec<_> = metadata
        .iter()
        .filter(|(id, _)| keep.contains(*id))
        .map(|(id, node)| item(id, node, None))
        .collect();
    result.extend(accepted);
    result.truncate(MAX_ITEMS);
    result
}

fn item(id: &str, node: &Value, action: Option<CompanionAction>) -> CompanionMenuItem {
    CompanionMenuItem {
        id: format!("omarchy:{id}"),
        parent_id: parent(id, node).map(|p| format!("omarchy:{p}")),
        label: text(node, "label")
            .chars()
            .take(128)
            .collect::<String>()
            .trim()
            .to_owned(),
        description: Some(text(node, "description").chars().take(256).collect())
            .filter(|s: &String| !s.is_empty()),
        action,
    }
}
fn text<'a>(node: &'a Value, key: &str) -> &'a str {
    node.get(key).and_then(Value::as_str).unwrap_or("")
}
fn parent(id: &str, node: &Value) -> Option<String> {
    let p = node
        .get("parent")
        .and_then(Value::as_str)
        .or_else(|| id.rsplit_once('.').map(|(p, _)| p))?;
    (!p.is_empty() && p != "root").then(|| p.to_owned())
}

fn config_root() -> Option<PathBuf> {
    std::env::var_os("XDG_CONFIG_HOME")
        .map(PathBuf::from)
        .or_else(|| std::env::var_os("HOME").map(|h| PathBuf::from(h).join(".config")))
}
fn load_metadata() -> Option<Map<String, Value>> {
    let mut defaults = read_jsonc(Path::new(
        "/usr/share/omarchy/default/omarchy/omarchy-menu.jsonc",
    ))?;
    if let Some(path) = config_root()
        .map(|p| p.join("omarchy/extensions/omarchy-menu.jsonc"))
        .filter(|p| p.exists())
    {
        // Omarchy normalizes each extension entry before replacing its prior entry.
        for (id, value) in read_jsonc(&path)? {
            defaults.insert(id, value);
        }
    }
    Some(defaults)
}
fn read_jsonc(path: &Path) -> Option<Map<String, Value>> {
    let mut bytes = Vec::new();
    std::fs::File::open(path)
        .ok()?
        .take(MAX_BYTES + 1)
        .read_to_end(&mut bytes)
        .ok()?;
    if bytes.len() as u64 > MAX_BYTES {
        return None;
    }
    parse_jsonc(std::str::from_utf8(&bytes).ok()?).ok()
}
fn parse_jsonc(raw: &str) -> Result<Map<String, Value>, String> {
    let bytes = raw.as_bytes();
    let mut clean = Vec::with_capacity(bytes.len());
    let (mut i, mut quoted, mut escaped) = (0, false, false);
    while i < bytes.len() {
        let b = bytes[i];
        if quoted {
            clean.push(b);
            if escaped {
                escaped = false;
            } else if b == b'\\' {
                escaped = true;
            } else if b == b'"' {
                quoted = false;
            }
            i += 1;
            continue;
        }
        if b == b'"' {
            quoted = true;
            clean.push(b);
            i += 1;
        } else if bytes.get(i..i + 2) == Some(b"//") {
            clean.push(b' ');
            i += 2;
            while i < bytes.len() && bytes[i] != b'\n' {
                i += 1;
            }
        } else if bytes.get(i..i + 2) == Some(b"/*") {
            clean.push(b' ');
            i += 2;
            while i + 1 < bytes.len() && &bytes[i..i + 2] != b"*/" {
                i += 1;
            }
            if i + 1 >= bytes.len() {
                return Err("unterminated JSONC comment".into());
            }
            i += 2;
        } else {
            clean.push(b);
            i += 1;
        }
    }
    let mut json = Vec::with_capacity(clean.len());
    quoted = false;
    escaped = false;
    for (i, &b) in clean.iter().enumerate() {
        if quoted {
            json.push(b);
            if escaped {
                escaped = false;
            } else if b == b'\\' {
                escaped = true;
            } else if b == b'"' {
                quoted = false;
            }
        } else if b == b'"' {
            quoted = true;
            json.push(b);
        } else if b == b','
            && clean[i + 1..]
                .iter()
                .find(|b| !b.is_ascii_whitespace())
                .is_some_and(|b| matches!(b, b'}' | b']'))
        {
        } else {
            json.push(b);
        }
    }
    let value: Value = serde_json::from_slice(&json).map_err(|e| e.to_string())?;
    let map = value
        .get("items")
        .filter(|v| v.is_object())
        .unwrap_or(&value)
        .as_object()
        .ok_or("menu must be an object")?;
    if map.len() > 1024 {
        return Err("menu has too many entries".into());
    }
    Ok(map
        .iter()
        .filter(|(id, n)| n.is_object() && id.len() <= 128 && !id.is_empty())
        .map(|(id, n)| (id.clone(), n.clone()))
        .collect())
}

pub(crate) fn validate_theme_target(target: Option<&str>) -> Result<String, String> {
    target
        .filter(|t| valid_theme_slug(t))
        .map(str::to_owned)
        .ok_or_else(|| "invalid theme target".into())
}
pub(crate) fn theme_is_installed(theme: &str) -> bool {
    valid_theme_slug(theme)
        && theme_roots()
            .iter()
            .any(|root| root.join(theme).join("colors.toml").is_file())
}
fn installed_themes() -> Vec<String> {
    let mut names = BTreeSet::new();
    for root in theme_roots() {
        if let Ok(entries) = std::fs::read_dir(root) {
            for entry in entries.take(1024).flatten() {
                if let Some(name) = entry
                    .file_name()
                    .to_str()
                    .filter(|name| valid_theme_slug(name))
                {
                    if entry.path().join("colors.toml").is_file() {
                        names.insert(name.to_owned());
                    }
                }
            }
        }
    }
    names.into_iter().take(MAX_ITEMS - 12).collect()
}
fn theme_roots() -> Vec<PathBuf> {
    let mut roots = vec![PathBuf::from("/usr/share/omarchy/themes")];
    if let Some(config) = config_root() {
        roots.push(config.join("omarchy/themes"));
    }
    roots
}
fn valid_theme_slug(theme: &str) -> bool {
    !theme.is_empty()
        && theme.len() <= 96
        && theme.as_bytes()[0].is_ascii_alphanumeric()
        && theme
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-'))
}

#[cfg(test)]
mod tests {
    use super::*;
    fn metadata() -> Map<String, Value> {
        parse_jsonc(r#"{ // header
            "trigger":{"label":"Trigger"},
            "trigger.toggle":{"label":"Toggle"},
            "trigger.toggle.nightlight":{"label":"Night light","action":"omarchy-toggle-nightlight"},
            "system":{"label":"System"},
            "system.shutdown":{"label":"Shutdown","action":"shutdown now"},
        }"#).unwrap()
    }
    #[test]
    fn imports_only_supported_branches_and_current_labels() {
        let mut data = metadata();
        let menu = catalog(&data, Vec::new(), |_| true);
        assert_eq!(
            menu.iter().map(|i| i.label.as_str()).collect::<Vec<_>>(),
            ["Trigger", "Toggle", "Night light"]
        );
        data["trigger.toggle.nightlight"]["action"] = Value::String("echo changed".into());
        assert!(catalog(&data, Vec::new(), |_| true).is_empty());
        assert!(catalog(&metadata(), Vec::new(), |_| false).is_empty());
    }
    #[test]
    fn guards_and_cycles_do_not_execute_or_create_empty_folders() {
        let mut data = metadata();
        data["trigger"]["when"] = Value::String("echo dangerous".into());
        assert!(catalog(&data, Vec::new(), |_| true).is_empty());
        data["trigger"].as_object_mut().unwrap().remove("when");
        data["trigger"]["parent"] = Value::String("trigger.toggle".into());
        assert!(catalog(&data, Vec::new(), |_| true).is_empty());
    }
    #[test]
    fn jsonc_preserves_strings_and_rejects_unterminated_comments() {
        let parsed =
            parse_jsonc(r#"{/*comment*/"items":{"link":{"label":"https://host/,}/*x*/",},},}"#)
                .unwrap();
        assert_eq!(parsed["link"]["label"], "https://host/,}/*x*/");
        assert!(parse_jsonc("{/*").is_err());
    }
    #[test]
    fn theme_targets_cannot_escape_roots_or_become_options() {
        for invalid in ["", ".", "..", ".hidden", "-x", "a/b", "a b", "a;reboot"] {
            assert!(validate_theme_target(Some(invalid)).is_err());
        }
        assert_eq!(
            validate_theme_target(Some("tokyo-night")).unwrap(),
            "tokyo-night"
        );
    }
}
