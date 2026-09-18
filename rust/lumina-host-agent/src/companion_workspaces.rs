//! Workspace slots declared by the installed Omarchy bar.

use lumina_core::companion::CompanionWorkspace;

const MAX_SOURCE_BYTES: u64 = 1024 * 1024;
const MAX_DECLARED_WORKSPACE_ID: i32 = 10;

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
        .filter(|id| (1..=MAX_DECLARED_WORKSPACE_ID).contains(id))
        .collect::<Vec<_>>();
    ids.sort_unstable();
    ids.dedup();
    ids
}

pub(super) fn declared_ids() -> Vec<i32> {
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
    parse_declared_ids(&source)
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
