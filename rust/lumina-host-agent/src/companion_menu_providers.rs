//! Provider row expansion (apps, fonts, power profiles, and exported providers)
//! for Omarchy's companion menu.

use std::collections::BTreeMap;
use std::io::Read;
use std::path::PathBuf;

use serde::Deserialize;
use serde_json::{Map, Value};

use super::{
    MAX_ITEMS, MAX_PROVIDER_ACTION_CHARS, MAX_PROVIDER_BYTES, MAX_PROVIDER_COUNT,
    MAX_PROVIDER_ICON_CHARS, MAX_PROVIDER_LABEL_CHARS, MAX_PROVIDER_ROWS, MAX_PROVIDER_VALUE_CHARS,
    agent, apps, local_output, omarchy_root, shell_quote, text, valid_menu_id,
};

#[derive(Clone, Debug, Deserialize)]
pub(super) struct ProviderExportRow {
    pub(super) label: String,
    #[serde(default)]
    pub(super) value: Option<String>,
    #[serde(default)]
    pub(super) icon: String,
    pub(super) action: String,
}

#[derive(Debug, Deserialize)]
struct ProviderExport {
    providers: BTreeMap<String, Vec<ProviderExportRow>>,
}

pub(super) struct ProviderRow {
    pub(super) row_id: String,
    pub(super) label: String,
    pub(super) action: Option<String>,
    pub(super) app_launch_id: Option<String>,
    pub(super) icon: String,
}

pub(super) fn app_provider_rows(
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

pub(super) fn add_providers(data: &mut Map<String, Value>, only: Option<&str>) {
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
            "fonts" => hex_command_rows(&id, "omarchy-font-list", |value| {
                format!("omarchy-font-set {}", shell_quote(value))
            }),
            "power-profiles" => hex_command_rows(&id, "omarchy-powerprofiles-list", |value| {
                format!(
                    "omarchy-powerprofiles-set autodetect {}",
                    shell_quote(value)
                )
            }),
            _ => exported
                .get(&provider)
                .cloned()
                .unwrap_or_default()
                .into_iter()
                .map(|row| {
                    let value = row.value.unwrap_or_else(|| row.label.clone());
                    ProviderRow {
                        row_id: format!("{id}.entry:{}", hex_encode(value.as_bytes())),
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

fn hex_command_rows(
    id: &str,
    list_program: &str,
    build_action: impl Fn(&str) -> String,
) -> Vec<ProviderRow> {
    local_output(list_program, &[])
        .unwrap_or_default()
        .lines()
        .filter(|s| !s.trim().is_empty())
        .map(|value| {
            let label = value.to_owned();
            ProviderRow {
                row_id: format!("{id}.entry:{}", hex_encode(label.as_bytes())),
                label,
                action: Some(build_action(value)),
                app_launch_id: None,
                icon: String::new(),
            }
        })
        .collect()
}

fn hex_encode(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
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

pub(super) fn parse_provider_export(
    raw: &str,
) -> Result<BTreeMap<String, Vec<ProviderExportRow>>, String> {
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
