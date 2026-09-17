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
        assert!(target
            .validate_current(&json!([]), &workspaces)
            .unwrap_err()
            .contains("window"));
        assert!(target
            .validate_current(&clients, &json!([{"id":2}]))
            .unwrap_err()
            .contains("workspace"));
        assert!(target.validate_current(&Value::Null, &workspaces).is_err());
    }

    #[test]
    fn conditional_move_requires_the_window_to_still_be_on_expected_workspace() {
        let target = MoveWindowTarget::parse(Some("0xabc@3@2")).unwrap();
        let workspaces = json!([{"id": 2}, {"id": 3}]);
        assert!(target
            .validate_current(
                &json!([{"address":"0xabc", "workspace":{"id":2}}]),
                &workspaces
            )
            .is_ok());
        assert!(target
            .validate_current(
                &json!([{"address":"0xabc", "workspace":{"id":1}}]),
                &workspaces
            )
            .unwrap_err()
            .contains("moved"));
    }
}
