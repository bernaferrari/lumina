//! Validated, compositor-specific window moves. No arbitrary dispatcher text.
use serde_json::Value;

pub(super) fn window_geometry(window: &Value) -> Option<(i32, i32, i32, i32)> {
    let at = window.get("at")?.as_array()?;
    let size = window.get("size")?.as_array()?;
    let integer = |value: &Value| i32::try_from(value.as_i64()?).ok();
    let x = integer(at.first()?)?;
    let y = integer(at.get(1)?)?;
    let width = integer(size.first()?)?;
    let height = integer(size.get(1)?)?;
    (width > 0 && height > 0).then_some((x, y, width, height))
}

pub(super) struct MoveWindowTarget {
    address: String,
    workspace: i32,
    expected_current: Option<i32>,
}

const MAX_RESIZE_DIMENSION: i32 = 16_384;

pub(super) struct ReorderWindowTarget {
    source: String,
    target: String,
    placement: ReorderPlacement,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum ReorderPlacement {
    Before,
    After,
}

pub(super) struct ResizeWindowTarget {
    address: String,
    width: i32,
    height: i32,
}

fn address(raw: &str) -> Option<String> {
    let hex = raw.strip_prefix("0x")?;
    if hex.is_empty() || hex.len() > 16 || !hex.bytes().all(|b| b.is_ascii_hexdigit()) {
        return None;
    }
    let value = u64::from_str_radix(hex, 16).ok()?;
    (value != 0).then(|| format!("0x{value:x}"))
}

impl MoveWindowTarget {
    pub(super) fn parse(target: Option<&str>) -> Result<Self, String> {
        let invalid =
            || "move target must be a window address and positive workspace ID".to_owned();
        let parts = target.ok_or_else(invalid)?.split('@').collect::<Vec<_>>();
        if parts.len() != 2 && parts.len() != 3 {
            return Err(invalid());
        }
        let window = parts[0];
        let workspace = parts[1];
        let address = address(window).ok_or_else(invalid)?;
        if workspace.is_empty()
            || workspace.len() > 10
            || !workspace.bytes().all(|b| b.is_ascii_digit())
        {
            return Err(invalid());
        }
        let workspace = workspace.parse::<i32>().map_err(|_| invalid())?;
        if workspace <= 0 {
            return Err(invalid());
        }
        let expected_current = parts
            .get(2)
            .map(|value| {
                if value.is_empty()
                    || value.len() > 10
                    || !value.bytes().all(|b| b.is_ascii_digit())
                {
                    return Err(invalid());
                }
                let current = value.parse::<i32>().map_err(|_| invalid())?;
                (current > 0).then_some(current).ok_or_else(invalid)
            })
            .transpose()?;
        Ok(Self {
            address,
            workspace,
            expected_current,
        })
    }

    pub(super) fn validate_current(
        &self,
        clients: &Value,
        workspaces: &Value,
    ) -> Result<(), String> {
        let window = clients
            .as_array()
            .into_iter()
            .flatten()
            .find(|window| {
                window
                    .get("address")
                    .and_then(Value::as_str)
                    .and_then(address)
                    .as_deref()
                    == Some(self.address.as_str())
            })
            .ok_or_else(|| "window target is stale or unavailable".to_owned())?;
        if let Some(expected) = self.expected_current {
            let current = window
                .get("workspace")
                .and_then(|value| value.get("id"))
                .and_then(Value::as_i64);
            if current != Some(i64::from(expected)) {
                return Err("window moved since the overview was captured".to_owned());
            }
        }
        let workspace_exists = workspaces
            .as_array()
            .into_iter()
            .flatten()
            .any(|workspace| {
                workspace.get("id").and_then(Value::as_i64) == Some(i64::from(self.workspace))
            });
        if !workspace_exists {
            return Err("workspace target is stale or unavailable".to_owned());
        }
        Ok(())
    }

    pub(super) fn commands(&self) -> (String, String) {
        // Hyprland's official dispatcher schema: window.move({window, workspace, follow?}).
        // https://wiki.hypr.land/configuring/core/dispatchers/#window
        (
            format!(
                "dispatch movetoworkspacesilent {},address:{}",
                self.workspace, self.address
            ),
            format!(
                r#"dispatch hl.dsp.window.move({{ window = "address:{}", workspace = "{}", follow = false }})"#,
                self.address, self.workspace
            ),
        )
    }
}

fn live_window<'a>(clients: &'a Value, expected: &str) -> Option<&'a Value> {
    clients.as_array()?.iter().find(|window| {
        window
            .get("address")
            .and_then(Value::as_str)
            .and_then(address)
            .as_deref()
            == Some(expected)
    })
}

fn workspace_id(window: &Value) -> Option<i32> {
    window
        .get("workspace")
        .and_then(|workspace| workspace.get("id"))
        .and_then(Value::as_i64)
        .and_then(|id| i32::try_from(id).ok())
        .filter(|id| *id > 0)
}

fn mapped(window: &Value) -> bool {
    window
        .get("mapped")
        .and_then(Value::as_bool)
        .unwrap_or(true)
}

pub(super) fn validate_current_window(
    raw: Option<&str>,
    clients: &Value,
    active_workspace: &Value,
) -> Result<String, String> {
    let invalid = || "window state target must be a current window address".to_owned();
    let address = address(raw.ok_or_else(invalid)?).ok_or_else(invalid)?;
    let window = live_window(clients, &address).ok_or_else(invalid)?;
    if !mapped(window) {
        return Err(invalid());
    }
    let window_workspace = workspace_id(window).ok_or_else(invalid)?;
    let active_workspace = active_workspace
        .get("id")
        .and_then(Value::as_i64)
        .and_then(|id| i32::try_from(id).ok())
        .filter(|id| *id > 0)
        .ok_or_else(invalid)?;
    if window_workspace != active_workspace {
        return Err(invalid());
    }
    Ok(address)
}

impl ReorderWindowTarget {
    pub(super) fn parse(target: Option<&str>) -> Result<Self, String> {
        let invalid = || "reorder target must be source@target@before|after".to_owned();
        let parts = target.ok_or_else(invalid)?.split('@').collect::<Vec<_>>();
        if parts.len() != 3 {
            return Err(invalid());
        }
        let source = address(parts[0]).ok_or_else(invalid)?;
        let target = address(parts[1]).ok_or_else(invalid)?;
        if source == target {
            return Err(invalid());
        }
        let placement = match parts[2] {
            "before" => ReorderPlacement::Before,
            "after" => ReorderPlacement::After,
            _ => return Err(invalid()),
        };
        Ok(Self {
            source,
            target,
            placement,
        })
    }

    pub(super) fn validate_current(
        &self,
        clients: &Value,
        active_workspace: &Value,
    ) -> Result<(), String> {
        let source = live_window(clients, &self.source)
            .ok_or_else(|| "reorder source window is stale or unavailable".to_owned())?;
        let target = live_window(clients, &self.target)
            .ok_or_else(|| "reorder target window is stale or unavailable".to_owned())?;
        if !mapped(source) || !mapped(target) {
            return Err("reorder target window is stale or unavailable".to_owned());
        }
        let source_workspace = workspace_id(source)
            .ok_or_else(|| "reorder source workspace is unavailable".to_owned())?;
        let target_workspace = workspace_id(target)
            .ok_or_else(|| "reorder target workspace is unavailable".to_owned())?;
        // Any workspace will do: the dispatch focuses the source first, which
        // brings its workspace forward, so a swap from another workspace's map
        // lands where the person is looking. Both windows must share it.
        let _ = active_workspace;
        if source_workspace != target_workspace {
            return Err("reorder windows must share a workspace".to_owned());
        }
        Ok(())
    }

    pub(super) fn source(&self) -> &str {
        &self.source
    }

    pub(super) fn commands(&self) -> (String, String) {
        let _placement = self.placement;
        // Hyprland's stable pairwise arrangement primitive is swapwindow. The
        // placement is validated as part of the semantic gesture contract;
        // pairwise swapping is the deterministic compositor operation for a
        // source/target drop and avoids inventing a layout-specific chord.
        (
            format!("dispatch swapwindow address:{}", self.target),
            format!(
                r##"dispatch hl.dsp.window.swap({{ target = "address:{}" }})"##,
                self.target
            ),
        )
    }
}

impl ResizeWindowTarget {
    pub(super) fn parse(target: Option<&str>) -> Result<Self, String> {
        let invalid = || "resize target must be address@bottom_right@width@height".to_owned();
        let parts = target.ok_or_else(invalid)?.split('@').collect::<Vec<_>>();
        if parts.len() != 4 || parts[1] != "bottom_right" {
            return Err(invalid());
        }
        let address = address(parts[0]).ok_or_else(invalid)?;
        let parse_dimension = |raw: &str| {
            if raw.is_empty() || raw.len() > 5 || !raw.bytes().all(|byte| byte.is_ascii_digit()) {
                return Err(invalid());
            }
            let value = raw.parse::<i32>().map_err(|_| invalid())?;
            (value > 0 && value <= MAX_RESIZE_DIMENSION)
                .then_some(value)
                .ok_or_else(invalid)
        };
        Ok(Self {
            address,
            width: parse_dimension(parts[2])?,
            height: parse_dimension(parts[3])?,
        })
    }

    pub(super) fn validate_current(
        &self,
        clients: &Value,
        active_workspace: &Value,
    ) -> Result<(), String> {
        let window = live_window(clients, &self.address)
            .ok_or_else(|| "resize target window is stale or unavailable".to_owned())?;
        if !mapped(window) {
            return Err("resize target window is stale or unavailable".to_owned());
        }
        let window_workspace = workspace_id(window)
            .ok_or_else(|| "resize target workspace is unavailable".to_owned())?;
        let active_workspace = active_workspace
            .get("id")
            .and_then(Value::as_i64)
            .and_then(|id| i32::try_from(id).ok())
            .filter(|id| *id > 0)
            .ok_or_else(|| "active workspace is unavailable".to_owned())?;
        if window_workspace != active_workspace {
            return Err("resize target must be on the current workspace".to_owned());
        }
        if window_geometry(window).is_none() {
            return Err("resize target geometry is unavailable".to_owned());
        }
        Ok(())
    }

    pub(super) fn commands(&self) -> (String, String) {
        (
            format!(
                "dispatch resizewindowpixel exact {} {},address:{}",
                self.width, self.height, self.address
            ),
            format!(
                r##"dispatch hl.dsp.window.resize({{ window = "address:{}", x = {}, y = {}, relative = false }})"##,
                self.address, self.width, self.height
            ),
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn geometry_keeps_negative_monitor_coordinates_and_rejects_invalid_sizes() {
        assert_eq!(
            window_geometry(&json!({"at":[-1920,48],"size":[1920,1080]})),
            Some((-1920, 48, 1920, 1080))
        );
        for value in [
            json!({}),
            json!({"at":[0,0],"size":[0,1080]}),
            json!({"at":[0,0],"size":[-1,1080]}),
            json!({"at":[0.5,0],"size":[10,10]}),
            json!({"at":[2147483648i64,0],"size":[10,10]}),
        ] {
            assert_eq!(window_geometry(&value), None);
        }
    }

    #[test]
    fn move_target_rejects_injection_special_workspaces_and_invalid_addresses() {
        for raw in [
            "",
            "0xabc",
            "0xabc@0",
            "0xabc@-1",
            "0xabc@special:scratch",
            "0xabc@1;exec",
            "0xabc@+2",
            "0xabc@2@3@4",
            "0xabc@2@",
            "0xabc@2147483648",
            "address:0xabc@1",
            "0xabc,all@1",
            "0x0@1",
            "0x@1",
            "0xgg@1",
            "0x10000000000000000@1",
        ] {
            assert!(
                MoveWindowTarget::parse(Some(raw)).is_err(),
                "accepted {raw}"
            );
        }
        assert!(MoveWindowTarget::parse(None).is_err());
    }

    #[test]
    fn commands_select_exact_window_and_do_not_follow_it() {
        let target = MoveWindowTarget::parse(Some("0xAbC@3")).unwrap();
        assert_eq!(target.commands(), (
            "dispatch movetoworkspacesilent 3,address:0xabc".to_owned(),
            r#"dispatch hl.dsp.window.move({ window = "address:0xabc", workspace = "3", follow = false })"#.to_owned(),
        ));
    }

    #[test]
    fn move_rechecks_both_live_targets() {
        let target = MoveWindowTarget::parse(Some("0xabc@3")).unwrap();
        let clients = json!([{"address":"0xabc"}]);
        let workspaces = json!([{"id":3}]);
        assert!(target.validate_current(&clients, &workspaces).is_ok());
        assert!(
            target
                .validate_current(&json!([]), &workspaces)
                .unwrap_err()
                .contains("window")
        );
        assert!(
            target
                .validate_current(&clients, &json!([{"id":2}]))
                .unwrap_err()
                .contains("workspace")
        );
        assert!(target.validate_current(&Value::Null, &workspaces).is_err());
    }

    #[test]
    fn conditional_move_requires_the_window_to_still_be_on_expected_workspace() {
        let target = MoveWindowTarget::parse(Some("0xabc@3@2")).unwrap();
        let workspaces = json!([{"id": 2}, {"id": 3}]);
        assert!(
            target
                .validate_current(
                    &json!([{"address":"0xabc", "workspace":{"id":2}}]),
                    &workspaces
                )
                .is_ok()
        );
        assert!(
            target
                .validate_current(
                    &json!([{"address":"0xabc", "workspace":{"id":1}}]),
                    &workspaces
                )
                .unwrap_err()
                .contains("moved")
        );
    }

    #[test]
    fn reorder_target_requires_two_mapped_windows_sharing_a_workspace_and_a_drop_side() {
        for raw in [
            "",
            "0xabc@0xdef",
            "0xabc@0xdef@middle",
            "0xabc@0xabc@before",
            "0xabc@0xdef@before;exec",
            "0xabc@0xdef@before@extra",
        ] {
            assert!(
                ReorderWindowTarget::parse(Some(raw)).is_err(),
                "accepted {raw}"
            );
        }
        let target = ReorderWindowTarget::parse(Some("0xAbC@0xDeF@before")).unwrap();
        let clients = json!([
            {"address":"0xabc", "workspace":{"id":2}, "mapped":true},
            {"address":"0xdef", "workspace":{"id":2}, "mapped":true}
        ]);
        assert!(target.validate_current(&clients, &json!({"id":2})).is_ok());
        // Another workspace is fine: the dispatch focuses the source first.
        assert!(target.validate_current(&clients, &json!({"id":3})).is_ok());
        assert!(
            target
                .validate_current(
                    &json!([
                        {"address":"0xabc", "workspace":{"id":2}, "mapped":true},
                        {"address":"0xdef", "workspace":{"id":3}, "mapped":true}
                    ]),
                    &json!({"id":2})
                )
                .is_err()
        );
        assert!(
            target
                .validate_current(&json!([]), &json!({"id":2}))
                .is_err()
        );
        assert!(
            target
                .validate_current(
                    &json!([
                        {"address":"0xabc", "workspace":{"id":2}, "mapped":false},
                        {"address":"0xdef", "workspace":{"id":2}, "mapped":true}
                    ]),
                    &json!({"id":2})
                )
                .is_err()
        );
        assert_eq!(target.source(), "0xabc");
        assert_eq!(
            target.commands(),
            (
                "dispatch swapwindow address:0xdef".to_owned(),
                r##"dispatch hl.dsp.window.swap({ target = "address:0xdef" })"##.to_owned(),
            )
        );
    }

    #[test]
    fn resize_target_bounds_dimensions_and_rechecks_current_geometry() {
        for raw in [
            "0xabc@bottom_right@0@500",
            "0xabc@bottom_right@500@20000",
            "0xabc@top_left@500@500",
            "0xabc@bottom_right@500;exec@500",
            "0xabc@bottom_right@500",
        ] {
            assert!(
                ResizeWindowTarget::parse(Some(raw)).is_err(),
                "accepted {raw}"
            );
        }
        let target = ResizeWindowTarget::parse(Some("0xAbC@bottom_right@800@600")).unwrap();
        let clients = json!([{
            "address":"0xabc", "workspace":{"id":2}, "mapped":true,
            "at":[0,0], "size":[400,300]
        }]);
        assert!(target.validate_current(&clients, &json!({"id":2})).is_ok());
        assert!(target.validate_current(&clients, &json!({"id":3})).is_err());
        assert!(
            target
                .validate_current(
                    &json!([{"address":"0xabc", "workspace":{"id":2}}]),
                    &json!({"id":2})
                )
                .is_err()
        );
        assert_eq!(
            target.commands(),
            (
                "dispatch resizewindowpixel exact 800 600,address:0xabc".to_owned(),
                r##"dispatch hl.dsp.window.resize({ window = "address:0xabc", x = 800, y = 600, relative = false })"##.to_owned(),
            )
        );
    }

    #[test]
    fn window_state_target_is_current_and_mapped() {
        let clients = json!([{
            "address":"0xabc", "workspace":{"id":2}, "mapped":true,
            "at":[0,0], "size":[400,300]
        }]);
        assert_eq!(
            validate_current_window(Some("0xAbC"), &clients, &json!({"id":2})),
            Ok("0xabc".to_owned())
        );
        for target in [None, Some("0xdef"), Some("0xabc;exec")] {
            assert!(validate_current_window(target, &clients, &json!({"id":2})).is_err());
        }
        assert!(validate_current_window(Some("0xabc"), &clients, &json!({"id":3})).is_err());
        assert!(
            validate_current_window(
                Some("0xabc"),
                &json!([{"address":"0xabc", "workspace":{"id":2}, "mapped":false}]),
                &json!({"id":2})
            )
            .is_err()
        );
    }
}
