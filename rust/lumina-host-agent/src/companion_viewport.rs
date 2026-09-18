//! The active workspace's monitor in Hyprland logical coordinates.
use lumina_core::companion::DesktopCompanionViewport;
use serde_json::Value;

pub(super) fn from_monitors(monitors: &Value, workspace: Option<i32>) -> Option<DesktopCompanionViewport> {
    let workspace = workspace?;
    let monitor = monitors.as_array()?.iter().find(|monitor| {
        monitor.get("activeWorkspace").and_then(|v| v.get("id")).and_then(Value::as_i64) == Some(i64::from(workspace))
            && monitor.get("disabled").and_then(Value::as_bool) != Some(true)
    })?;
    let scale = monitor.get("scale").and_then(Value::as_f64).unwrap_or(1.0);
    if !scale.is_finite() || scale <= 0.0 { return None; }
    let mut width = monitor.get("width")?.as_f64()?;
    let mut height = monitor.get("height")?.as_f64()?;
    if monitor.get("transform").and_then(Value::as_u64).unwrap_or(0) % 2 == 1 {
        std::mem::swap(&mut width, &mut height);
    }
    let width = (width / scale).ceil();
    let height = (height / scale).ceil();
    if !(1.0..=65536.0).contains(&width) || !(1.0..=65536.0).contains(&height) { return None; }
    Some(DesktopCompanionViewport {
        x: monitor.get("x")?.as_i64()?.try_into().ok()?,
        y: monitor.get("y")?.as_i64()?.try_into().ok()?,
        width: width as i32,
        height: height as i32,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    #[test]
    fn selects_workspace_monitor_and_applies_scale_and_rotation() {
        let monitors = json!([
            {"activeWorkspace":{"id":1},"x":0,"y":0,"width":1920,"height":1080,"scale":1},
            {"activeWorkspace":{"id":2},"x":-1440,"y":80,"width":2560,"height":1440,"scale":2,"transform":1}
        ]);
        assert_eq!(from_monitors(&monitors, Some(2)), Some(DesktopCompanionViewport { x:-1440, y:80, width:720, height:1280 }));
        assert_eq!(from_monitors(&monitors, Some(3)), None);
    }
    #[test]
    fn invalid_or_disabled_monitor_does_not_invent_a_viewport() {
        let mut monitors = json!([{"activeWorkspace":{"id":1},"x":0,"y":0,"width":1920,"height":1080,"scale":0}]);
        assert_eq!(from_monitors(&monitors, Some(1)), None);
        monitors[0]["scale"] = json!(1);
        monitors[0]["disabled"] = json!(true);
        assert_eq!(from_monitors(&monitors, Some(1)), None);
    }
}
