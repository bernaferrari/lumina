//! Workspace slots declared by the installed Omarchy bar.

use lumina_core::companion::CompanionWorkspace;

const MAX_SOURCE_BYTES: u64 = 1024 * 1024;
const MAX_DECLARED_WORKSPACE_ID: i32 = 1280;

/// Parse the literal `var ids = [1, 2, ...]` declaration used by Omarchy's
/// workspace bar. Only positive, bounded integer IDs are accepted.
pub(super) fn parse_declared_ids(source: &str) -> Vec<i32> {
    let Some(start) = source
        .find("var ids")
        .filter(|&start| !source[..start].trim_end().ends_with("property"))
    else {
        return Vec::new();
    };
    let Some(open) = source[start..].find('[').map(|offset| start + offset) else {
        return Vec::new();
    };
    let Some(close) = source[open + 1..].find(']').map(|offset| open + 1 + offset) else {
        return Vec::new();
    };

    let values = source[open + 1..close]
        .split(',')
        .map(str::trim)
        .filter(|value| !value.is_empty())
        .collect::<Vec<_>>();
    let Ok(parsed) = values
        .iter()
        .map(|value| value.parse::<i32>())
        .collect::<Result<Vec<_>, _>>()
    else {
        return Vec::new();
    };
    let mut ids = parsed
        .into_iter()
        .filter(|id| (1..=10).contains(id))
        .collect::<Vec<_>>();
    ids.sort_unstable();
    ids.dedup();
    ids
}

pub(super) fn declared_ids() -> Vec<i32> {
    if let Some(source) = state_root().and_then(|p| bounded_file(&p.join("monitor-workspaces"))) {
        let slots = monitor_slots(&source);
        if !slots.is_empty() {
            return slots;
        }
    }
    use std::io::Read;
    let root = std::env::var_os("OMARCHY_PATH")
        .map(std::path::PathBuf::from)
        .unwrap_or_else(|| "/usr/share/omarchy".into());
    let mut source = String::new();
    let Ok(file) = std::fs::File::open(root.join("shell/plugins/bar/widgets/Workspaces.qml"))
    else {
        return Vec::new();
    };
    if file
        .take(MAX_SOURCE_BYTES + 1)
        .read_to_string(&mut source)
        .is_err()
        || source.len() as u64 > MAX_SOURCE_BYTES
    {
        return Vec::new();
    }
    let legacy = parse_declared_ids(&source);
    if !legacy.is_empty() {
        return legacy;
    }
    #[cfg(target_os = "linux")]
    if let Ok(monitors) = super::ipc_json("monitors") {
        return monitors
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(|m| m.get("activeWorkspace")?.get("id")?.as_i64())
            .filter(|id| *id > 0 && *id <= 1280)
            .flat_map(|id| {
                let base = ((id as i32 - 1) / 10) * 10;
                (1..=10).map(move |slot| base + slot)
            })
            .collect();
    }
    Vec::new()
}

pub(super) fn merge_declared_slots(
    mut workspaces: Vec<CompanionWorkspace>,
    declared_ids: &[i32],
    active_id: Option<i32>,
) -> Vec<CompanionWorkspace> {
    for &id in declared_ids {
        if !(1..=MAX_DECLARED_WORKSPACE_ID).contains(&id)
            || workspaces.iter().any(|workspace| workspace.id == id)
        {
            continue;
        }
        workspaces.push(CompanionWorkspace {
            id,
            name: id.to_string(),
            active: active_id == Some(id),
            windows: 0,
            monitor: None,
            layout: None,
            visible: false,
        });
    }
    workspaces.sort_by_key(|workspace| workspace.id);
    workspaces
}

pub(super) fn is_declared_or_live(target: i32, live_workspaces: &serde_json::Value) -> bool {
    live_workspaces
        .as_array()
        .into_iter()
        .flatten()
        .any(|workspace| workspace.get("id").and_then(|id| id.as_i64()) == Some(i64::from(target)))
        || declared_ids().contains(&target)
}

/// Omarchy 4.5 stores a monitor block followed by connector and identity fields.
pub(super) fn monitor_slots(source: &str) -> Vec<i32> {
    let mut ids = Vec::new();
    for line in source.lines().take(128) {
        let fields: Vec<_> = line.split('\t').collect();
        if fields.len() < 3 || fields[1].is_empty() {
            continue;
        }
        if let Ok(block) = fields[0].parse::<i32>()
            && (0..128).contains(&block)
        {
            ids.extend((1..=10).map(|slot| block * 10 + slot));
        }
    }
    ids.sort_unstable();
    ids.dedup();
    ids
}

fn state_root() -> Option<std::path::PathBuf> {
    std::env::var_os("XDG_STATE_HOME")
        .map(std::path::PathBuf::from)
        .or_else(|| {
            std::env::var_os("HOME").map(|h| std::path::PathBuf::from(h).join(".local/state"))
        })
        .map(|p| p.join("omarchy"))
}
fn bounded_file(path: &std::path::Path) -> Option<String> {
    use std::io::Read;
    let mut text = String::new();
    std::fs::File::open(path)
        .ok()?
        .take(MAX_SOURCE_BYTES + 1)
        .read_to_string(&mut text)
        .ok()?;
    (text.len() as u64 <= MAX_SOURCE_BYTES).then_some(text)
}
pub(super) fn layout(id: i32, workspace: &serde_json::Value) -> Option<String> {
    let root = state_root()?;
    let mode = bounded_file(&root.join(format!("workspace-layouts/{id}.lua")))
        .or_else(|| bounded_file(&root.join("workspace-layouts/default.lua")));
    let mode = mode
        .as_deref()
        .and_then(|text| text.split("mode = \"").nth(1)?.split('"').next())
        .or_else(|| {
            workspace
                .get("tiledLayout")
                .and_then(serde_json::Value::as_str)
        });
    mode.filter(|m| matches!(*m, "dwindle" | "scrolling" | "floating"))
        .map(str::to_owned)
}
pub(super) fn restore_workspace(window: &serde_json::Value) -> Option<i32> {
    window
        .get("tags")?
        .as_array()?
        .iter()
        .filter_map(|v| v.as_str())
        .find_map(|tag| {
            tag.strip_prefix("omarchy-minimized-from-")?
                .parse::<i32>()
                .ok()
                .filter(|id| *id > 0)
        })
}

/// Associate declared-but-empty slots with their owning connector as well as live ones.
pub(super) fn monitor_for(id: i32) -> Option<String> {
    let source = bounded_file(&state_root()?.join("monitor-workspaces"))?;
    source.lines().find_map(|line| {
        let fields: Vec<_> = line.split('\t').collect();
        if fields.len() < 3 {
            return None;
        }
        let block = fields[0].parse::<i32>().ok()?;
        (id > 0 && (id - 1) / 10 == block).then(|| fields[1].to_owned())
    })
}

/// Persist only a validated, ID-targeted Omarchy mode, using atomic replacement.
#[cfg(target_os = "linux")]
pub(super) fn save_layout(id: i32, mode: &str) -> Result<(), String> {
    use std::io::Write;
    use std::sync::atomic::{AtomicU64, Ordering};
    static WRITE_ID: AtomicU64 = AtomicU64::new(0);
    if id <= 0 || !matches!(mode, "dwindle" | "scrolling" | "floating") {
        return Err("invalid layout".into());
    }
    let directory = state_root()
        .ok_or("Omarchy state directory unavailable")?
        .join("workspace-layouts");
    std::fs::create_dir_all(&directory).map_err(|e| e.to_string())?;
    let temporary = directory.join(format!(
        ".{id}.{}.{}.tmp",
        std::process::id(),
        WRITE_ID.fetch_add(1, Ordering::Relaxed)
    ));
    let result = (|| {
        let mut file = std::fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&temporary)
            .map_err(|e| e.to_string())?;
        writeln!(
            file,
            r#"o.workspace_mode({{ workspace = "{id}", mode = "{mode}" }})"#
        )
        .map_err(|e| e.to_string())?;
        file.sync_all().map_err(|e| e.to_string())?;
        std::fs::rename(&temporary, directory.join(format!("{id}.lua"))).map_err(|e| e.to_string())
    })();
    if result.is_err() {
        let _ = std::fs::remove_file(temporary);
    }
    result
}

/// Validate before interpolation into a compositor expression. Negative IDs are
/// relative selectors in Omarchy, not stable named-workspace identities.
pub(super) fn parse_layout_target(raw: &str) -> Result<(i32, &str), String> {
    let (id, mode) = raw
        .split_once('@')
        .ok_or("layout target must be workspace@mode")?;
    let id = id
        .parse::<i32>()
        .map_err(|_| "workspace target must be an integer")?;
    if id <= 0 {
        return Err("layout selection requires a numbered workspace".into());
    }
    if !matches!(mode, "dwindle" | "scrolling" | "floating") {
        return Err("unsupported workspace layout".into());
    }
    Ok((id, mode))
}

#[cfg(test)]
mod omarchy45_tests {
    use super::*;
    #[test]
    fn layout_targets_never_use_relative_or_unrecognized_selectors() {
        assert_eq!(parse_layout_target("12@floating"), Ok((12, "floating")));
        for raw in [
            "-1@floating",
            "0@dwindle",
            "name:work@scrolling",
            "1@exec",
            "1@floating@x",
        ] {
            assert!(parse_layout_target(raw).is_err(), "{raw}");
        }
    }
    #[test]
    fn monitor_blocks_include_empty_slots_without_clamping_to_first_monitor() {
        let slots = monitor_slots("0\tDP-1\tDell\n1\teDP-1\tLaptop\n-1\tbad\tid\n99999\tbad\tid\n");
        assert_eq!(slots, (1..=20).collect::<Vec<_>>());
        assert!(monitor_slots("bad\tDP-1\tid").is_empty());
    }
    #[test]
    fn minimized_origin_is_validated() {
        assert_eq!(
            restore_workspace(&serde_json::json!({"tags":["other", "omarchy-minimized-from-12"]})),
            Some(12)
        );
        assert_eq!(
            restore_workspace(&serde_json::json!({"tags":["omarchy-minimized-from--1"]})),
            None
        );
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_bounded_literal_ids_and_deduplicates() {
        assert_eq!(
            parse_declared_ids("property var ignored = [99]\nvar ids = [5, 1, 2, 2, 11, -1]"),
            vec![1, 2, 5]
        );
    }

    #[test]
    fn requires_the_workspace_ids_literal() {
        assert!(parse_declared_ids("var ids = [1, nope, 3").is_empty());
        assert!(parse_declared_ids("property var ids = [1, 2]").is_empty());
    }

    #[test]
    fn merges_empty_declared_slots_without_replacing_live_metadata() {
        let live = vec![CompanionWorkspace {
            id: 3,
            name: "dev".into(),
            active: true,
            windows: 2,
            monitor: None,
            layout: None,
            visible: false,
        }];
        let merged = merge_declared_slots(live, &[1, 2, 3, 4], Some(3));
        assert_eq!(
            merged
                .iter()
                .map(|workspace| workspace.id)
                .collect::<Vec<_>>(),
            vec![1, 2, 3, 4]
        );
        assert_eq!(merged[0].name, "1");
        assert_eq!(merged[2].name, "dev");
        assert!(merged[2].active);
        assert_eq!(merged[3].windows, 0);
    }
}
