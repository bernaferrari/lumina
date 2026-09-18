//! Fixed navigation keys sent to the focused native Wayland application.
use serde_json::Value;

pub(super) fn key_name(target: Option<&str>) -> Result<&'static str, String> {
    match target {
        Some("up") => Ok("Up"),
        Some("down") => Ok("Down"),
        Some("left") => Ok("Left"),
        Some("right") => Ok("Right"),
        Some("enter") => Ok("Return"),
        Some("escape") => Ok("Escape"),
        Some("tab") => Ok("Tab"),
        Some("backspace") => Ok("BackSpace"),
        _ => Err("unsupported remote navigation key".to_owned()),
    }
}

/// Restrict this adapter to the documented dispatcher generations. Hyprland
/// 0.55 had a send_shortcut release-event regression; conservatively exclude
/// that transitional release family.
/// https://github.com/hyprwm/Hyprland/discussions/14099
pub(super) fn uses_lua(version: &Value) -> Option<bool> {
    let raw = version.get("version")?.as_str()?.trim_start_matches('v');
    let mut parts = raw.split('.');
    let major = parts.next()?.parse::<u32>().ok()?;
    let minor = parts.next()?.parse::<u32>().ok()?;
    let _patch = parts.next()?.split('-').next()?.parse::<u32>().ok()?;
    if major > 0 || minor > 55 {
        Some(true)
    } else if minor == 54 {
        Some(false)
    } else {
        None
    }
}

pub(super) fn available(version: &Value, active: Option<&Value>, clients: &Value) -> bool {
    if uses_lua(version).is_none() {
        return false;
    }
    let Some(address) = active
        .and_then(|a| a.get("address"))
        .and_then(Value::as_str)
    else {
        return false;
    };
    if address.is_empty() || address == "0x0" {
        return false;
    }
    clients.as_array().into_iter().flatten().any(|client| {
        client.get("address").and_then(Value::as_str) == Some(address)
            && client.get("mapped").and_then(Value::as_bool) == Some(true)
            && client.get("xwayland").and_then(Value::as_bool) == Some(false)
    })
}

pub(super) fn advertised(
    version: &Value,
    active: Option<&Value>,
    clients: &Value,
    uinput_ready: bool,
) -> bool {
    available(version, active, clients) || uinput_ready
}

pub(super) fn command(target: Option<&str>, lua: bool) -> Result<String, String> {
    let key = key_name(target)?;
    // Explicit activewindow avoids legacy versions treating an omitted target
    // differently. These dispatchers emit the press and release, without mods.
    // https://wiki.hypr.land/configuring/core/dispatchers/#general
    Ok(if lua {
        format!(
            r#"dispatch hl.dsp.send_shortcut({{ mods = "", key = "{key}", window = "activewindow" }})"#
        )
    } else {
        format!("dispatch sendshortcut ,{key},activewindow")
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn only_eight_navigation_keys_are_accepted() {
        for (target, key) in [
            ("up", "Up"),
            ("down", "Down"),
            ("left", "Left"),
            ("right", "Right"),
            ("enter", "Return"),
            ("escape", "Escape"),
            ("tab", "Tab"),
            ("backspace", "BackSpace"),
        ] {
            assert_eq!(key_name(Some(target)).unwrap(), key);
        }
        for target in [
            None,
            Some(""),
            Some("Up"),
            Some("escape;exec"),
            Some("CTRL+A"),
            Some("tab,all"),
            Some("power"),
            Some("enter\n"),
        ] {
            assert!(key_name(target).is_err());
        }
    }

    #[test]
    fn commands_send_keys_without_changing_window_focus() {
        assert_eq!(
            command(Some("enter"), true).unwrap(),
            r#"dispatch hl.dsp.send_shortcut({ mods = "", key = "Return", window = "activewindow" })"#
        );
        assert_eq!(
            command(Some("left"), false).unwrap(),
            "dispatch sendshortcut ,Left,activewindow"
        );
    }

    #[test]
    fn unsupported_or_broken_dispatcher_versions_are_not_advertised() {
        for version in ["0.53.0", "0.55.0", "0.55.1", "0.55.2", "0.56", "unknown"] {
            assert!(uses_lua(&json!({"version":version})).is_none());
        }
        assert_eq!(uses_lua(&json!({"version":"v0.54.3"})), Some(false));
        assert_eq!(uses_lua(&json!({"version":"0.56.0"})), Some(true));
        assert_eq!(uses_lua(&json!({"version":"0.56.2-dev"})), Some(true));
    }

    #[test]
    fn capability_requires_a_live_mapped_native_wayland_window() {
        let version = json!({"version":"0.56.2"});
        let active = json!({"address":"0xabc"});
        let native = json!([{"address":"0xabc","mapped":true,"xwayland":false}]);
        assert!(available(&version, Some(&active), &native));
        assert!(!available(&version, None, &native));
        assert!(!available(&version, Some(&active), &json!([])));
        assert!(!available(
            &version,
            Some(&active),
            &json!([{"address":"0xabc","mapped":true,"xwayland":true}])
        ));
        assert!(!available(
            &version,
            Some(&active),
            &json!([{"address":"0xabc","mapped":false,"xwayland":false}])
        ));
        assert!(!available(&Value::Null, Some(&active), &native));
    }

    #[test]
    fn uinput_advertisement_is_an_explicit_alternative_not_a_fake_compositor_match() {
        let version = json!({"version":"0.56.2"});
        let xwayland = json!([{"address":"0xabc","mapped":true,"xwayland":true}]);
        assert!(!advertised(
            &version,
            Some(&json!({"address":"0xabc"})),
            &xwayland,
            false
        ));
        assert!(advertised(
            &version,
            Some(&json!({"address":"0xabc"})),
            &xwayland,
            true
        ));
    }
}
