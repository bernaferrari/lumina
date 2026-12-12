//! Mirror Omarchy's local menu definition. Clients send stable IDs only; the host
//! resolves commands from its own current, user-owned menu configuration.
use lumina_core::companion::{CompanionAction, CompanionMenuItem};
use serde_json::{Map, Value};
use std::{
    collections::HashSet,
    io::Read,
    path::PathBuf,
    sync::{Arc, Mutex, OnceLock},
    time::{Duration, Instant},
};

#[path = "companion_menu_agent.rs"]
mod agent;
#[path = "companion_menu_apps.rs"]
mod apps;
#[path = "companion_menu_jsonc.rs"]
mod jsonc;
#[path = "companion_menu_providers.rs"]
mod providers;
#[path = "companion_menu_themes.rs"]
mod themes;

#[cfg(test)]
#[path = "companion_menu_tests.rs"]
mod tests;

#[cfg(test)]
use jsonc::parse_jsonc;
use jsonc::read_jsonc;
use providers::add_providers;
#[cfg(any(target_os = "linux", test))]
pub(crate) use themes::validate_theme_target;
#[cfg(target_os = "linux")]
pub(crate) use themes::{theme_is_installed, theme_menu_route};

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
