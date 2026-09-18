//! Output identity and coordinate transforms for the companion viewport.
//!
//! The wire-level viewport intentionally remains the small legacy rectangle.
//! Internally, however, the host keeps the output identity, scale, rotation,
//! and inverse mapping together so rendering and input cannot silently drift
//! apart when the compositor changes outputs.

use lumina_core::companion::DesktopCompanionViewport;
use serde_json::Value;

#[derive(Clone, Copy, Debug, PartialEq)]
pub(super) struct CoordinateTransform {
    origin_x: f64,
    origin_y: f64,
    scale: f64,
    rotation: u8,
    source_width: f64,
    source_height: f64,
    display_width: f64,
    display_height: f64,
}

impl CoordinateTransform {
    fn new(
        origin_x: f64,
        origin_y: f64,
        physical_width: f64,
        physical_height: f64,
        scale: f64,
        transform: u64,
    ) -> Option<Self> {
        if !origin_x.is_finite()
            || !origin_y.is_finite()
            || !physical_width.is_finite()
            || !physical_height.is_finite()
            || physical_width <= 0.0
            || physical_height <= 0.0
            || !scale.is_finite()
            || scale <= 0.0
        {
            return None;
        }
        let source_width = physical_width / scale;
        let source_height = physical_height / scale;
        if !source_width.is_finite()
            || !source_height.is_finite()
            || source_width < 1.0
            || source_height < 1.0
            || source_width > 65_536.0
            || source_height > 65_536.0
        {
            return None;
        }
        let rotation = (transform % 4) as u8;
        let (display_width, display_height) = if rotation % 2 == 1 {
            (source_height, source_width)
        } else {
            (source_width, source_height)
        };
        Some(Self {
            origin_x,
            origin_y,
            scale,
            rotation,
            source_width,
            source_height,
            display_width,
            display_height,
        })
    }

    pub(super) fn display_size(&self) -> (i32, i32) {
        (
            self.display_width.ceil() as i32,
            self.display_height.ceil() as i32,
        )
    }

    /// Convert an absolute logical desktop point to source-stream pixels.
    /// Points on the far edge are accepted so a target exactly at a border can
    /// still be clamped by the caller without selecting a neighboring output.
    pub(super) fn desktop_to_stream(&self, x: f64, y: f64) -> Option<(f64, f64)> {
        let local_x = x - self.origin_x;
        let local_y = y - self.origin_y;
        if !self.contains_display(local_x, local_y) {
            return None;
        }
        let (source_x, source_y) = match self.rotation {
            0 => (local_x, local_y),
            1 => (local_y, self.source_height - local_x),
            2 => (self.source_width - local_x, self.source_height - local_y),
            3 => (self.source_width - local_y, local_x),
            _ => unreachable!(),
        };
        Some((source_x * self.scale, source_y * self.scale))
    }

    /// Convert source-stream pixels back to an absolute logical desktop point.
    pub(super) fn stream_to_desktop(&self, x: f64, y: f64) -> Option<(f64, f64)> {
        let source_x = x / self.scale;
        let source_y = y / self.scale;
        if !self.contains_source(source_x, source_y) {
            return None;
        }
        let (local_x, local_y) = match self.rotation {
            0 => (source_x, source_y),
            1 => (self.source_height - source_y, source_x),
            2 => (self.source_width - source_x, self.source_height - source_y),
            3 => (source_y, self.source_width - source_x),
            _ => unreachable!(),
        };
        Some((self.origin_x + local_x, self.origin_y + local_y))
    }

    fn contains_display(&self, x: f64, y: f64) -> bool {
        x.is_finite()
            && y.is_finite()
            && x >= 0.0
            && y >= 0.0
            && x <= self.display_width
            && y <= self.display_height
    }

    fn contains_source(&self, x: f64, y: f64) -> bool {
        x.is_finite()
            && y.is_finite()
            && x >= 0.0
            && y >= 0.0
            && x <= self.source_width
            && y <= self.source_height
    }
}

#[derive(Clone, Debug, PartialEq)]
pub(super) struct OutputDescriptor {
    pub identity: String,
    pub transform: CoordinateTransform,
}

impl OutputDescriptor {
    fn from_monitor(monitor: &Value) -> Option<Self> {
        let x = monitor.get("x")?.as_f64()?;
        let y = monitor.get("y")?.as_f64()?;
        let width = monitor.get("width")?.as_f64()?;
        let height = monitor.get("height")?.as_f64()?;
        let scale = monitor.get("scale").and_then(Value::as_f64).unwrap_or(1.0);
        let transform = monitor
            .get("transform")
            .and_then(Value::as_u64)
            .unwrap_or(0);
        Some(Self {
            identity: output_identity(monitor),
            transform: CoordinateTransform::new(x, y, width, height, scale, transform)?,
        })
    }
}

/// Prefer compositor-provided names/serials. Never use an array position as
/// identity: Hyprland reorders monitors during hotplug and reconnect.
pub(super) fn output_identity(monitor: &Value) -> String {
    for key in ["name", "serial", "id"] {
        let value = monitor
            .get(key)
            .and_then(|value| {
                value
                    .as_str()
                    .map(str::to_owned)
                    .or_else(|| value.as_i64().map(|n| n.to_string()))
            })
            .filter(|value| {
                !value.is_empty() && value.len() <= 128 && !value.chars().any(char::is_control)
            });
        if let Some(value) = value {
            return format!("{key}:{value}");
        }
    }
    // Older compositor payloads may omit name/serial. The fallback is still
    // deterministic for the same monitor metadata and is explicitly marked
    // unstable rather than pretending it is a durable hardware identity.
    let metadata = ["make", "model", "description"]
        .into_iter()
        .filter_map(|key| {
            monitor
                .get(key)
                .and_then(Value::as_str)
                .map(|value| (key, value))
        })
        .map(|(key, value)| format!("{key}={value}"))
        .collect::<Vec<_>>()
        .join("|");
    format!("fallback:{:016x}", stable_hash(metadata.as_bytes()))
}

fn stable_hash(bytes: &[u8]) -> u64 {
    let mut hash = 0xcbf29ce484222325u64;
    for byte in bytes {
        hash ^= u64::from(*byte);
        hash = hash.wrapping_mul(0x100000001b3);
    }
    hash
}

fn rounded_i32(value: f64) -> Option<i32> {
    let rounded = value.round();
    (rounded.is_finite() && rounded >= f64::from(i32::MIN) && rounded <= f64::from(i32::MAX))
        .then_some(rounded as i32)
}

pub(super) fn descriptor_for_workspace(
    monitors: &Value,
    workspace: Option<i32>,
) -> Option<OutputDescriptor> {
    let workspace = workspace?;
    monitors.as_array()?.iter().find_map(|monitor| {
        let active = monitor
            .get("activeWorkspace")
            .and_then(|value| value.get("id"))
            .and_then(Value::as_i64)
            == Some(i64::from(workspace));
        let enabled = monitor.get("disabled").and_then(Value::as_bool) != Some(true);
        (active && enabled).then(|| OutputDescriptor::from_monitor(monitor))?
    })
}

pub(super) fn from_monitors(
    monitors: &Value,
    workspace: Option<i32>,
) -> Option<DesktopCompanionViewport> {
    let descriptor = descriptor_for_workspace(monitors, workspace)?;
    let (width, height) = descriptor.transform.display_size();
    Some(DesktopCompanionViewport {
        x: rounded_i32(descriptor.transform.origin_x)?,
        y: rounded_i32(descriptor.transform.origin_y)?,
        width,
        height,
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
        assert_eq!(
            from_monitors(&monitors, Some(2)),
            Some(DesktopCompanionViewport {
                x: -1440,
                y: 80,
                width: 720,
                height: 1280
            })
        );
        assert_eq!(from_monitors(&monitors, Some(3)), None);
    }

    #[test]
    fn invalid_or_disabled_monitor_does_not_invent_a_viewport() {
        let mut monitors =
            json!([{"activeWorkspace":{"id":1},"x":0,"y":0,"width":1920,"height":1080,"scale":0}]);
        assert_eq!(from_monitors(&monitors, Some(1)), None);
        monitors[0]["scale"] = json!(1);
        monitors[0]["disabled"] = json!(true);
        assert_eq!(from_monitors(&monitors, Some(1)), None);
    }

    #[test]
    fn identity_survives_monitor_reordering_and_does_not_use_array_index() {
        let first = json!({"name":"DP-1","x":-1920,"y":0,"width":1920,"height":1080,"scale":1});
        let reordered = json!({"name":"DP-1","x":0,"y":0,"width":1920,"height":1080,"scale":1});
        assert_eq!(output_identity(&first), "name:DP-1");
        assert_eq!(output_identity(&first), output_identity(&reordered));
    }

    #[test]
    fn mixed_scale_negative_origin_and_rotation_round_trip() {
        let monitor = json!({
            "name":"HDMI-A-1", "x":-1920, "y":48, "width":2560,
            "height":1440, "scale":1.25, "transform":1
        });
        let descriptor = OutputDescriptor::from_monitor(&monitor).unwrap();
        assert_eq!(descriptor.identity, "name:HDMI-A-1");
        assert_eq!(descriptor.transform.display_size(), (1152, 2048));

        let desktop = (-1820.0, 248.0);
        let stream = descriptor
            .transform
            .desktop_to_stream(desktop.0, desktop.1)
            .unwrap();
        let round_trip = descriptor
            .transform
            .stream_to_desktop(stream.0, stream.1)
            .unwrap();
        assert!((round_trip.0 - desktop.0).abs() < 0.0001);
        assert!((round_trip.1 - desktop.1).abs() < 0.0001);
        assert!(descriptor
            .transform
            .desktop_to_stream(-1921.0, 248.0)
            .is_none());
    }

    #[test]
    fn portrait_inverse_mapping_handles_all_right_angle_rotations() {
        for rotation in 0..4 {
            let monitor = json!({
                "name":"eDP-1", "x":-10, "y":20, "width":1000,
                "height":500, "scale":1.0, "transform":rotation
            });
            let transform = OutputDescriptor::from_monitor(&monitor).unwrap().transform;
            let (width, height) = transform.display_size();
            let desktop = (
                -10.0 + f64::from(width) * 0.37,
                20.0 + f64::from(height) * 0.61,
            );
            let stream = transform.desktop_to_stream(desktop.0, desktop.1).unwrap();
            let restored = transform.stream_to_desktop(stream.0, stream.1).unwrap();
            assert!(
                (restored.0 - desktop.0).abs() < 0.0001,
                "rotation {rotation}"
            );
            assert!(
                (restored.1 - desktop.1).abs() < 0.0001,
                "rotation {rotation}"
            );
        }
    }
}
