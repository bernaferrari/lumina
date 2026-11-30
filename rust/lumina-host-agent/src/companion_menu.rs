//! Mirror Omarchy's local menu definition. Clients send stable IDs only; the host
//! resolves commands from its own current, user-owned menu configuration.
use lumina_core::companion::{CompanionAction, CompanionMenuItem};
use serde::Deserialize;
use serde_json::{Map, Value};
use std::{
    collections::{BTreeMap, HashSet},
    io::Read,
    path::{Path, PathBuf},
    sync::{Arc, Mutex, OnceLock},
    time::{Duration, Instant},
};

#[path = "companion_menu_agent.rs"]
mod agent;
#[path = "companion_menu_apps.rs"]
mod apps;

pub(crate) enum AppLaunchTarget {
    Desktop(String),
    DefaultAgent,
}

pub(crate) const AGENT_LAUNCHER: &str = agent::LAUNCHER;
const MAX_BYTES: u64 = 1024 * 1024;
const MAX_ITEMS: usize = 1024;
const MAX_MENU_ICON_BYTES: usize = 512 * 1024;
const MAX_PROVIDER_BYTES: u64 = 256 * 1024;
const MAX_PROVIDER_ROWS: usize = 512;
const MAX_PROVIDER_COUNT: usize = 32;
const MAX_PROVIDER_LABEL_CHARS: usize = 128;
const MAX_PROVIDER_VALUE_CHARS: usize = 256;
const MAX_PROVIDER_ACTION_CHARS: usize = 1024;
const MAX_PROVIDER_ICON_CHARS: usize = 256;

pub(crate) struct MenuSnapshot {
    pub rows: Vec<CompanionMenuItem>,
    pub loading: bool,
}

pub(crate) fn build() -> MenuSnapshot {
    // Display metadata is independent of authoritative focus/workspace state.
    // Guard processes and icon rasterization may take seconds. Never run them
    // under the snapshot/revision lock. Invocation still revalidates the host
    // catalog synchronously, so a cached visible entry grants no authority.
    static CACHE: OnceLock<Arc<Mutex<MenuCache>>> = OnceLock::new();
    cached_menu(
        CACHE.get_or_init(|| Arc::new(Mutex::new(MenuCache::default()))),
        || {
            load_catalog()
                .map(|data| catalog(&data))
                .unwrap_or_default()
        },
    )
}

#[derive(Default)]
struct MenuCache {
    rows: Vec<CompanionMenuItem>,
    refreshed: Option<Instant>,
    refreshing: bool,
}

struct MenuRefresh(Arc<Mutex<MenuCache>>);

impl Drop for MenuRefresh {
    fn drop(&mut self) {
        let mut cache = self.0.lock().unwrap_or_else(|error| error.into_inner());
        cache.refreshing = false;
        // Back off even after a failed refresh or panic.
        cache.refreshed = Some(Instant::now());
    }
}

fn cached_menu(
    cache: &Arc<Mutex<MenuCache>>,
    load: impl FnOnce() -> Vec<CompanionMenuItem> + Send + 'static,
) -> MenuSnapshot {
    let (rows, loading, refresh) = {
        let mut state = cache.lock().unwrap_or_else(|error| error.into_inner());
        let refresh = !state.refreshing
            && state
                .refreshed
                .is_none_or(|at| at.elapsed() >= Duration::from_secs(5));
        if refresh {
            state.refreshing = true;
        }
        (state.rows.clone(), state.refreshed.is_none(), refresh)
    };
    if refresh {
        let guard = MenuRefresh(Arc::clone(cache));
        let _ = std::thread::Builder::new()
            .name("companion-menu".into())
            .spawn(move || {
                let rows = load();
                guard
                    .0
                    .lock()
                    .unwrap_or_else(|error| error.into_inner())
                    .rows = rows;
                // guard also clears the in-flight flag on unwind or spawn failure.
            });
    }
    MenuSnapshot { rows, loading }
}

/// Re-read the host source at invocation time; never accept a shell command
/// supplied by the phone, or a deleted/hidden/stale entry.
pub(crate) fn menu_action_command(id: &str) -> Option<String> {
    let data = load_catalog()?;
    if !catalog(&data).iter().any(|row| {
        row.action
            .as_ref()
            .is_some_and(|a| a.target.as_deref() == Some(id))
    }) {
        return None;
    }
    let command = text(data.get(id)?, "action");
    (!command.is_empty()).then(|| command.to_owned())
}

/// Resolve an installed-app row from a fresh catalog. The opaque launch ID is
/// host-generated and is mapped back to a currently eligible desktop entry;
/// the phone never supplies a command or desktop filename to the launcher.
pub(crate) fn menu_app_launch_target(id: &str) -> Option<AppLaunchTarget> {
    let mut data = load_metadata()?;
    // Fresh application eligibility does not depend on font, power-profile or
    // other provider commands. Only guards on this row's own path can deny it.
    add_providers(&mut data, Some("apps"));
    expand_target_links(&mut data);
    let launch_id = app_launch_id_in_visible_path(&data, id, evaluate_guards)?;
    if launch_id.starts_with("agent:") {
        return agent::matches(
            agent::current(apps::executable_available).as_ref(),
            &launch_id,
        )
        .then_some(AppLaunchTarget::DefaultAgent);
    }
    apps::resolve_launch_target(&omarchy_root(), &launch_id).map(AppLaunchTarget::Desktop)
}

fn app_launch_id_in_visible_path(
    data: &Map<String, Value>,
    id: &str,
    evaluate: impl FnOnce(&mut Map<String, Value>),
) -> Option<String> {
    let launch_id = data.get(id)?.get("app_launch_id")?.as_str()?.to_owned();
    let mut path = Map::new();
    let mut current = Some(id.to_owned());
    while let Some(id) = current {
        if path.contains_key(&id) || path.len() >= 32 {
            return None;
        }
        let node = data.get(&id)?;
        current = parent(&id, node);
        path.insert(id, node.clone());
    }
    evaluate(&mut path);
    path.values()
        .all(|node| node.get("_visible") != Some(&Value::Bool(false)))
        .then_some(launch_id)
}

fn load_catalog() -> Option<Map<String, Value>> {
    let mut data = load_metadata()?;
    add_providers(&mut data, None);
    evaluate_guards(&mut data);
    expand_target_links(&mut data);
    Some(data)
}

fn catalog(metadata: &Map<String, Value>) -> Vec<CompanionMenuItem> {
    fn visible(id: &str, data: &Map<String, Value>, visited: &mut HashSet<String>) -> bool {
        let Some(node) = data.get(id) else {
            return false;
        };
        if !visited.insert(id.to_owned())
            || visited.len() > 32
            || node.get("_visible") == Some(&Value::Bool(false))
        {
            return false;
        }
        if !text(node, "provider").is_empty() {
            return true;
        }
        if !text(node, "action").is_empty() || !text(node, "app_launch_id").is_empty() {
            return true;
        }
        let target = if text(node, "target").is_empty() {
            id
        } else {
            text(node, "target")
        };
        data.iter().any(|(child_id, child)| {
            parent(child_id, child).as_deref() == Some(target)
                && visible(child_id, data, &mut visited.clone())
        })
    }
    let mut rows: Vec<_> = metadata
        .iter()
        .filter(|(id, _)| id.as_str() != "root")
        .filter_map(|(id, node)| {
            if !visible(id, metadata, &mut HashSet::new()) {
                return None;
            }
            let mut ancestor = parent(id, node);
            let mut seen = HashSet::from([id.clone()]);
            while let Some(current) = ancestor {
                if !seen.insert(current.clone())
                    || seen.len() > 32
                    || !visible(&current, metadata, &mut HashSet::new())
                {
                    return None;
                }
                ancestor = parent(&current, metadata.get(&current)?);
            }
            let action = (is_action_node(node)).then(|| CompanionAction {
                action_type: "menu_action".into(),
                action_id: None,
                target: Some(id.clone()),
                generation: None,
                revision: None,
                notification_content: None,
                expected_target: None,
                expected_target_generation: None,
                known_catalog_revision: None,
            });
            let mut row = item(id, node, action);
            if node.get("_checked") == Some(&Value::Bool(true)) {
                row.label.push_str(" ✓");
            }
            Some(row)
        })
        .take(MAX_ITEMS)
        .collect();
    // Bound the aggregate icon payload as well as each individual asset. This
    // keeps a large host menu from turning a routine snapshot into a multi-MB
    // response while retaining icons in stable metadata order.
    let mut icon_budget = MAX_MENU_ICON_BYTES;
    for row in &mut rows {
        let Some(icon) = row.icon.as_ref() else {
            continue;
        };
        if icon.data_base64.len() > icon_budget {
            row.icon = None;
        } else {
            icon_budget -= icon.data_base64.len();
        }
    }
    rows
}

// Match the shell's visibility/checked expressions, evaluated on the host from
// the same local source. Numbers, not IDs or user input, delimit the output.
fn evaluate_guards(data: &mut Map<String, Value>) {
    let mut checks = Vec::new();
    let mut script = String::new();
    for (id, node) in data.iter() {
        for (field, result) in [("when", "_visible"), ("checked", "_checked")] {
            let expression = text(node, field);
            if expression.is_empty() {
                continue;
            }
            let n = checks.len();
            checks.push((id.clone(), result));
            script.push_str(&format!("if ( {expression} ) >/dev/null 2>&1; then printf '{n}:1\\n'; else printf '{n}:0\\n'; fi\n"));
        }
    }
    if checks.is_empty() {
        return;
    }
    // Fail closed if evaluation times out instead of advertising commands whose
    // prerequisites are unknown. timeout terminates the process group as well.
    for (id, result) in &checks {
        data[id][*result] = Value::Bool(false);
    }
    let Some(output) = local_output("bash", &["-c", &script]) else {
        return;
    };
    for line in output.lines() {
        if let Some((n, value)) = line.split_once(':')
            && let Some((id, result)) = n.parse::<usize>().ok().and_then(|n| checks.get(n))
        {
            data[id][*result] = Value::Bool(value == "1");
        }
    }
}

fn local_output(program: &str, args: &[&str]) -> Option<String> {
    let mut child = std::process::Command::new("timeout")
        .args(["--kill-after=1", "4", program])
        .args(args)
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::null())
        .spawn()
        .ok()?;
    let mut bytes = Vec::new();
    child
        .stdout
        .take()?
        .take(MAX_BYTES + 1)
        .read_to_end(&mut bytes)
        .ok()?;
    let status = child.wait().ok()?;
    (status.success() && bytes.len() <= MAX_BYTES as usize)
        .then(|| String::from_utf8_lossy(&bytes).into_owned())
}

fn shell_quote(s: &str) -> String {
    format!("'{}'", s.replace('\'', "'\\''"))
}

#[derive(Clone, Debug, Deserialize)]
struct ProviderExportRow {
    label: String,
    #[serde(default)]
    value: Option<String>,
    #[serde(default)]
    icon: String,
    action: String,
}
#[derive(Debug, Deserialize)]
struct ProviderExport {
    providers: BTreeMap<String, Vec<ProviderExportRow>>,
}

struct ProviderRow {
    row_id: String,
    label: String,
    action: Option<String>,
    app_launch_id: Option<String>,
    icon: String,
}

fn app_provider_rows(
    id: &str,
    apps: Vec<apps::AppEntry>,
    agent: Option<agent::AgentEntry>,
) -> Vec<ProviderRow> {
    // Keep the configured terminal launcher within a full application catalog.
    agent
        .into_iter()
        .map(|row| ProviderRow {
            row_id: format!("{id}.app.{}", row.launch_id),
            label: row.label,
            action: None,
            app_launch_id: Some(row.launch_id),
            icon: "utilities-terminal".into(),
        })
        .chain(apps.into_iter().map(|row| ProviderRow {
            row_id: format!("{id}.app.{}", row.launch_id),
            label: row.label,
            action: None,
            app_launch_id: Some(row.launch_id),
            icon: row.icon,
        }))
        .take(MAX_PROVIDER_ROWS)
        .collect()
}

fn add_providers(data: &mut Map<String, Value>, only: Option<&str>) {
    let exported = read_provider_export().unwrap_or_default();

    let providers: Vec<_> = data
        .iter()
        .filter(|(_, node)| {
            let provider = text(node, "provider");
            !provider.is_empty() && only.is_none_or(|only| provider == only)
        })
        .map(|(id, node)| (id.clone(), text(node, "provider").to_owned()))
        .collect();
    for (id, provider) in providers {
        let rows: Vec<ProviderRow> = match provider.as_str() {
            "apps" => app_provider_rows(
                &id,
                apps::entries(&omarchy_root()),
                agent::current(apps::executable_available),
            ),
            "fonts" => local_output("omarchy-font-list", &[])
                .unwrap_or_default()
                .lines()
                .filter(|s| !s.trim().is_empty())
                .map(|value| {
                    let label = value.to_owned();
                    ProviderRow {
                        row_id: format!(
                            "{id}.entry:{}",
                            label
                                .as_bytes()
                                .iter()
                                .map(|b| format!("{b:02x}"))
                                .collect::<String>()
                        ),
                        label,
                        action: Some(format!("omarchy-font-set {}", shell_quote(value))),
                        app_launch_id: None,
                        icon: String::new(),
                    }
                })
                .collect(),
            "power-profiles" => local_output("omarchy-powerprofiles-list", &[])
                .unwrap_or_default()
                .lines()
                .filter(|s| !s.trim().is_empty())
                .map(|value| {
                    let label = value.to_owned();
                    ProviderRow {
                        row_id: format!(
                            "{id}.entry:{}",
                            label
                                .as_bytes()
                                .iter()
                                .map(|b| format!("{b:02x}"))
                                .collect::<String>()
                        ),
                        label,
                        action: Some(format!(
                            "omarchy-powerprofiles-set autodetect {}",
                            shell_quote(value)
                        )),
                        app_launch_id: None,
                        icon: String::new(),
                    }
                })
                .collect(),
            _ => exported
                .get(&provider)
                .cloned()
                .unwrap_or_default()
                .into_iter()
                .map(|row| {
                    let value = row.value.unwrap_or_else(|| row.label.clone());
                    ProviderRow {
                        row_id: format!(
                            "{id}.entry:{}",
                            value
                                .as_bytes()
                                .iter()
                                .map(|b| format!("{b:02x}"))
                                .collect::<String>()
                        ),
                        label: row.label,
                        action: Some(row.action),
                        app_launch_id: None,
                        icon: row.icon,
                    }
                })
                .collect(),
        };
        for row in rows.into_iter().take(MAX_PROVIDER_ROWS) {
            // Provider rows remain stable when discovery order changes. App
            // rows use an opaque launch ID; trusted menu providers retain
            // their existing content-based IDs.
            let ProviderRow {
                row_id,
                label,
                action,
                app_launch_id,
                icon,
            } = row;
            if data.contains_key(&row_id) {
                continue;
            }
            let mut node = serde_json::json!({"parent":id,"label":label,"icon":icon});
            if let Some(action) = action {
                node["action"] = Value::String(action);
            }
            if let Some(app_launch_id) = app_launch_id {
                if app_launch_id.starts_with("agent:") {
                    node["description"] = Value::String("Open in terminal".into());
                }
                node["app_launch_id"] = Value::String(app_launch_id);
            }
            data.insert(row_id, node);
        }
    }
}

fn read_provider_export() -> Option<BTreeMap<String, Vec<ProviderExportRow>>> {
    let runtime = std::env::var_os("XDG_RUNTIME_DIR")
        .filter(|v| !v.is_empty())
        .map(PathBuf::from)?;
    let mut bytes = Vec::new();
    std::fs::File::open(runtime.join("omarchy/menu/providers.json"))
        .ok()?
        .take(MAX_PROVIDER_BYTES + 1)
        .read_to_end(&mut bytes)
        .ok()?;
    if bytes.len() as u64 > MAX_PROVIDER_BYTES {
        return None;
    }
    parse_provider_export(std::str::from_utf8(&bytes).ok()?).ok()
}

fn parse_provider_export(raw: &str) -> Result<BTreeMap<String, Vec<ProviderExportRow>>, String> {
    if raw.len() as u64 > MAX_PROVIDER_BYTES {
        return Err("provider export too large".into());
    }
    let export: ProviderExport = serde_json::from_str(raw).map_err(|e| e.to_string())?;
    if export.providers.len() > MAX_PROVIDER_COUNT {
        return Err("too many providers".into());
    }
    let mut total = 0;
    for (provider, rows) in &export.providers {
        if !valid_menu_id(provider) || rows.len() > MAX_PROVIDER_ROWS {
            return Err("invalid provider export".into());
        }
        total += rows.len();
        if total > MAX_ITEMS {
            return Err("too many provider rows".into());
        }
        for row in rows {
            for (value, limit) in [
                (&row.label, MAX_PROVIDER_LABEL_CHARS),
                (&row.action, MAX_PROVIDER_ACTION_CHARS),
                (&row.icon, MAX_PROVIDER_ICON_CHARS),
            ] {
                if (value.is_empty() && !std::ptr::eq(value, &row.icon))
                    || value.chars().count() > limit
                    || value.chars().any(char::is_control)
                {
                    return Err("invalid provider row".into());
                }
            }
            if row.value.as_deref().is_some_and(|v| {
                v.chars().count() > MAX_PROVIDER_VALUE_CHARS || v.chars().any(char::is_control)
            }) {
                return Err("invalid provider value".into());
            }
        }
    }
    Ok(export.providers)
}

fn valid_menu_id(value: &str) -> bool {
    !value.is_empty()
        && value.len() <= 128
        && value
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-'))
}

fn expand_target_links(data: &mut Map<String, Value>) {
    let source = data.clone();
    let mut additions = Map::new();
    let links: Vec<_> = source
        .iter()
        .filter(|(_, n)| {
            text(n, "action").is_empty()
                && text(n, "app_launch_id").is_empty()
                && !text(n, "target").is_empty()
        })
        .map(|(id, n)| (id.clone(), text(n, "target").to_owned()))
        .collect();
    for (link, target) in links {
        if !source.contains_key(&target) || link == target {
            continue;
        }
        let children: Vec<_> = source
            .iter()
            .filter(|(id, n)| parent(id, n).as_deref() == Some(target.as_str()))
            .map(|(id, n)| (id.clone(), n.clone()))
            .collect();
        for (child, mut node) in children {
            let clone_id = format!("{link}.link.{}", child.replace('.', "_"));
            if clone_id.len() > 128 || source.contains_key(&clone_id) {
                continue;
            }
            node["parent"] = Value::String(link.clone());
            additions.insert(clone_id, node);
        }
    }
    for (id, node) in additions {
        if data.len() >= MAX_ITEMS {
            break;
        }
        data.entry(id).or_insert(node);
    }
}

fn omarchy_root() -> PathBuf {
    std::env::var_os("OMARCHY_PATH")
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("/usr/share/omarchy"))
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
        icon: (!text(node, "icon").is_empty())
            .then(|| super::companion_assets::menu_icon(text(node, "icon"), text(node, "iconFont")))
            .flatten(),
        action,
    }
}
fn text<'a>(node: &'a Value, key: &str) -> &'a str {
    node.get(key).and_then(Value::as_str).unwrap_or("")
}
fn is_action_node(node: &Value) -> bool {
    !text(node, "action").is_empty() || !text(node, "app_launch_id").is_empty()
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
    let mut defaults = read_jsonc(&omarchy_root().join("default/omarchy/omarchy-menu.jsonc"))?;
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
        .filter(|(id, n)| n.is_object() && valid_menu_id(id))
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

/// Prefer the installed catalog's route; older Omarchy releases called this Style.
pub(crate) fn theme_menu_route() -> &'static str {
    if load_metadata().is_some_and(|m| m.contains_key("appearance.theme")) {
        "appearance.theme"
    } else {
        "style.theme"
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn slow_menu_refresh_returns_cached_rows_without_blocking_or_duplicating_workers() {
        let stale = catalog(&parse_jsonc(r#"{"old":{"label":"Old","action":"safe"}}"#).unwrap());
        let fresh = catalog(&parse_jsonc(r#"{"new":{"label":"New","action":"safe"}}"#).unwrap());
        let cache = Arc::new(Mutex::new(MenuCache {
            rows: stale,
            refreshed: Some(Instant::now() - Duration::from_secs(6)),
            refreshing: false,
        }));
        let (started_tx, started_rx) = std::sync::mpsc::channel();
        let (release_tx, release_rx) = std::sync::mpsc::channel();
        let first = cached_menu(&cache, move || {
            started_tx.send(()).unwrap();
            release_rx.recv_timeout(Duration::from_secs(2)).unwrap();
            fresh
        });
        assert_eq!(first.rows[0].label, "Old");
        assert!(!first.loading);
        started_rx.recv_timeout(Duration::from_secs(1)).unwrap();
        for _ in 0..8 {
            let during = cached_menu(&cache, || panic!("only one refresh may run"));
            assert_eq!(during.rows[0].label, "Old");
            assert!(!during.loading);
        }
        release_tx.send(()).unwrap();
        let deadline = Instant::now() + Duration::from_secs(1);
        while cache
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .refreshing
        {
            assert!(Instant::now() < deadline);
            std::thread::yield_now();
        }
        assert_eq!(
            cached_menu(&cache, || panic!("fresh menu must be reused")).rows[0].label,
            "New"
        );
    }

    #[test]
    fn initial_menu_is_loading_until_the_first_worker_completes_even_for_an_empty_catalog() {
        let cache = Arc::new(Mutex::new(MenuCache::default()));
        let (started_tx, started_rx) = std::sync::mpsc::channel();
        let (release_tx, release_rx) = std::sync::mpsc::channel();
        let initial = cached_menu(&cache, move || {
            started_tx.send(()).unwrap();
            release_rx.recv_timeout(Duration::from_secs(2)).unwrap();
            Vec::new()
        });
        assert!(initial.rows.is_empty());
        assert!(initial.loading);
        started_rx.recv_timeout(Duration::from_secs(1)).unwrap();
        assert!(cached_menu(&cache, || panic!("no duplicate worker")).loading);
        release_tx.send(()).unwrap();
        let deadline = Instant::now() + Duration::from_secs(1);
        while cache
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .refreshing
        {
            assert!(Instant::now() < deadline);
            std::thread::yield_now();
        }
        let completed = cached_menu(&cache, || panic!("fresh empty catalog is authoritative"));
        assert!(completed.rows.is_empty());
        assert!(!completed.loading);
    }

    #[test]
    fn failed_worker_releases_refresh_and_retains_previous_display_metadata() {
        let cache = Arc::new(Mutex::new(MenuCache::default()));
        let _ = cached_menu(&cache, || panic!("simulated provider panic"));
        let deadline = Instant::now() + Duration::from_secs(1);
        while cache
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .refreshing
        {
            assert!(Instant::now() < deadline);
            std::thread::yield_now();
        }
        assert!(
            cache
                .lock()
                .unwrap_or_else(|error| error.into_inner())
                .refreshed
                .is_some()
        );
        assert!(
            cached_menu(&cache, || panic!("failed provider must back off"))
                .rows
                .is_empty()
        );
    }
    #[test]
    fn complete_root_menu_preserves_source_order_and_actions() {
        let source = parse_jsonc(r#"{"apps":{"label":"Apps"},"apps.a":{"label":"Terminal","action":"gtk-launch foot"},"learn":{"label":"Learn"},"learn.keys":{"label":"Keybindings","action":"omarchy-menu-keybindings"},"system":{"label":"System"},"system.lock":{"label":"Lock","action":"omarchy-system-lock"}}"#).unwrap();
        let menu = catalog(&source);
        assert_eq!(
            menu.iter()
                .filter(|r| r.parent_id.is_none())
                .map(|r| r.label.as_str())
                .collect::<Vec<_>>(),
            ["Apps", "Learn", "System"]
        );
        assert_eq!(
            menu.last()
                .unwrap()
                .action
                .as_ref()
                .unwrap()
                .target
                .as_deref(),
            Some("system.lock")
        );
    }
    #[test]
    fn hidden_ancestors_cycles_and_empty_folders_are_omitted() {
        let source = parse_jsonc(r#"{"hidden":{"label":"Hidden","_visible":false},"hidden.leaf":{"label":"Leaf","action":"x"},"empty":{"label":"Empty"},"cycle":{"parent":"cycle","label":"Cycle","action":"x"},"valid":{"label":"Visible","action":"x","_checked":true}}"#).unwrap();
        assert_eq!(
            catalog(&source)
                .iter()
                .map(|r| r.label.as_str())
                .collect::<Vec<_>>(),
            ["Visible ✓"]
        );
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
    fn provider_arguments_are_shell_quoted() {
        assert_eq!(shell_quote("a'b; echo x"), "'a'\\''b; echo x'");
    }

    #[test]
    fn provider_export_fixture_is_bounded_and_host_action_stays_off_wire() {
        let raw = r#"{"providers":{"weather":[{"label":"Today","value":"today","action":"sh -c 'bad'"}]}}"#;
        let providers = parse_provider_export(raw).unwrap();
        let row = &providers["weather"][0];
        assert_eq!(row.value.as_deref(), Some("today"));
        let mut data =
            parse_jsonc(r#"{"weather":{"label":"Weather","provider":"weather"}}"#).unwrap();
        add_providers(&mut data, None);
        assert!(catalog(&data).iter().all(
            |row| row.action.as_ref().map(|a| a.target.as_deref()) != Some(Some("sh -c 'bad'"))
        ));
    }

    #[test]
    fn target_link_fixture_accepts_only_existing_targets() {
        let mut data = parse_jsonc(r#"{"style":{"label":"Style"},"style.theme":{"label":"Theme","action":"safe"},"setup":{"label":"Setup"},"setup.appearance":{"label":"Appearance","target":"style"},"bad":{"label":"Bad","target":"../../etc"}}"#).unwrap();
        expand_target_links(&mut data);
        let menu = catalog(&data);
        assert!(menu.iter().any(|row| row.label == "Appearance"));
        assert!(
            menu.iter().any(|row| row.label == "Theme"
                && row.parent_id == Some("omarchy:setup.appearance".into()))
        );
        assert!(!menu.iter().any(|row| row.label == "Bad"));
    }

    #[test]
    fn installed_app_metadata_becomes_a_menu_action_without_an_exec_string() {
        let source = parse_jsonc(
            r#"{"apps":{"label":"Apps"},"apps.terminal":{"parent":"apps","label":"Terminal","app_launch_id":"app:0123456789abcdef0123456789abcdef","icon":"utilities-terminal"}}"#,
        )
        .unwrap();
        let menu = catalog(&source);
        let row = menu.iter().find(|row| row.label == "Terminal").unwrap();
        assert_eq!(row.parent_id.as_deref(), Some("omarchy:apps"));
        assert_eq!(
            row.action
                .as_ref()
                .and_then(|action| action.target.as_deref()),
            Some("apps.terminal")
        );
    }

    #[test]
    fn full_application_catalog_preserves_the_configured_terminal_agent() {
        let apps: Vec<_> = (0..MAX_PROVIDER_ROWS)
            .map(|index| apps::AppEntry {
                launch_id: format!("app:{index:032x}"),
                desktop_id: format!("app-{index}.desktop"),
                label: format!("App {index}"),
                icon: String::new(),
            })
            .collect();
        let without_agent = app_provider_rows("apps", apps.clone(), None);
        assert_eq!(without_agent.len(), MAX_PROVIDER_ROWS);
        let rows = app_provider_rows(
            "apps",
            apps,
            Some(agent::AgentEntry {
                launch_id: "agent:grok".into(),
                label: "Grok".into(),
            }),
        );
        assert_eq!(rows.len(), MAX_PROVIDER_ROWS);
        assert_eq!(rows[0].app_launch_id.as_deref(), Some("agent:grok"));
        assert_eq!(rows[1].label, "App 0");
        assert_eq!(
            rows.last().unwrap().label,
            format!("App {}", MAX_PROVIDER_ROWS - 2)
        );
    }

    #[test]
    fn configured_agent_is_a_launch_row_separate_from_the_setup_selector() {
        let mut source = parse_jsonc(
            r#"{
            "apps":{"label":"Apps"},
            "setup":{"label":"Setup"},
            "setup.grok":{"parent":"setup","label":"Grok","action":"omarchy-default-agent grok"}
        }"#,
        )
        .unwrap();
        // Providers append their opaque launch identities after parsing metadata.
        source.insert(
            "apps.app.agent:grok".into(),
            serde_json::json!({
                "parent":"apps", "label":"Grok", "app_launch_id":"agent:grok"
            }),
        );
        let menu = catalog(&source);
        let app = menu
            .iter()
            .find(|row| row.parent_id.as_deref() == Some("omarchy:apps"))
            .unwrap();
        assert_eq!(
            app.action.as_ref().unwrap().target.as_deref(),
            Some("apps.app.agent:grok")
        );
        assert_eq!(
            app_launch_id_in_visible_path(&source, "apps.app.agent:grok", |_| {}),
            Some("agent:grok".into())
        );
        assert!(app_launch_id_in_visible_path(&source, "setup.grok", |_| {}).is_none());
    }

    #[test]
    fn installed_app_validation_evaluates_only_its_own_live_path() {
        let data = parse_jsonc(r#"{
            "apps": {"label":"Apps"},
            "apps.group": {"label":"Group", "parent":"apps"},
            "apps.group.app": {"parent":"apps.group", "app_launch_id":"app:0123456789abcdef0123456789abcdef"},
            "unrelated": {"when":"false", "provider":"fonts"}
        }"#).unwrap();
        let selected = app_launch_id_in_visible_path(&data, "apps.group.app", |path| {
            assert_eq!(path.len(), 3);
            assert!(!path.contains_key("unrelated"));
        });
        assert_eq!(
            selected.as_deref(),
            Some("app:0123456789abcdef0123456789abcdef")
        );
        // Re-evaluating a now-hidden ancestor must reject the same stale row.
        assert!(
            app_launch_id_in_visible_path(&data, "apps.group.app", |path| {
                path["apps"]["_visible"] = Value::Bool(false);
            })
            .is_none()
        );
        assert!(
            app_launch_id_in_visible_path(&data, "unrelated", |_| panic!("not an app row"))
                .is_none()
        );
    }

    #[test]
    fn installed_app_paths_reject_missing_ancestors_cycles_and_excessive_depth() {
        for (data, id) in [
            (
                r#"{"app":{"parent":"missing","app_launch_id":"app:0123456789abcdef0123456789abcdef"}}"#,
                "app",
            ),
            (
                r#"{"app":{"parent":"group","app_launch_id":"app:0123456789abcdef0123456789abcdef"},"group":{"parent":"app"}}"#,
                "app",
            ),
        ] {
            assert!(
                app_launch_id_in_visible_path(&parse_jsonc(data).unwrap(), id, |_| panic!(
                    "invalid path"
                ))
                .is_none()
            );
        }
        let mut data = Map::new();
        for index in 0..33 {
            data.insert(
                format!("node{index}"),
                serde_json::json!({"parent":format!("node{}", index+1)}),
            );
        }
        data["node0"]["app_launch_id"] =
            Value::String("app:0123456789abcdef0123456789abcdef".into());
        assert!(
            app_launch_id_in_visible_path(&data, "node0", |_| panic!("unbounded path")).is_none()
        );
    }
    #[test]
    fn theme_targets_cannot_escape_roots_or_become_options() {
        for invalid in ["", ".", "..", ".hidden", "-x", "a/b", "a b", "a;reboot"] {
            assert!(validate_theme_target(Some(invalid)).is_err());
        }
    }
}
