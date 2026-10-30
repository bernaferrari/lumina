//! Canonical native output identity and frame/input coordinate mapping.
//!
//! The capture path and native input path must agree about the same output
//! geometry. This module keeps the compositor identity, desktop origin,
//! scale, rotation, encoded stream size, letterbox rectangle, inverse map,
//! and generation in one immutable snapshot. Array positions are used only
//! to select a legacy display entry; they are never persisted as identity.

use std::fmt;
use std::sync::{Mutex, OnceLock};

use lumina_core::companion::DesktopCompanionViewport;
use serde_json::Value;

const MAX_OUTPUT_DIMENSION: f64 = 65_536.0;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum Rotation {
    Deg0,
    Deg90,
    Deg180,
    Deg270,
}

impl Rotation {
    fn from_hyprland(value: u64) -> Self {
        match value % 4 {
            1 => Self::Deg90,
            2 => Self::Deg180,
            3 => Self::Deg270,
            _ => Self::Deg0,
        }
    }

    fn swaps_axes(self) -> bool {
        matches!(self, Self::Deg90 | Self::Deg270)
    }
}

#[derive(Clone, Copy, Debug, PartialEq)]
struct Rect {
    x: f64,
    y: f64,
    width: f64,
    height: f64,
}

impl Rect {
    fn contains(self, x: f64, y: f64) -> bool {
        x.is_finite()
            && y.is_finite()
            && x >= self.x
            && y >= self.y
            && x <= self.x + self.width
            && y <= self.y + self.height
    }
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub(crate) struct OutputIdentity(String);

impl OutputIdentity {
    fn from_monitor(monitor: &Value) -> Option<Self> {
        // Hyprland's connector name is the preferred identity. Serial and
        // numeric ids are accepted for payloads that omit name, but no array
        // index is ever used as an identity.
        for key in ["name", "serial", "id"] {
            let value = monitor.get(key).and_then(|value| {
                value
                    .as_str()
                    .map(str::to_owned)
                    .or_else(|| value.as_i64().map(|number| number.to_string()))
            });
            if let Some(value) = value.filter(|value| {
                !value.is_empty() && value.len() <= 128 && !value.chars().any(char::is_control)
            }) {
                return Some(Self(format!("{key}:{value}")));
            }
        }
        None
    }

    fn from_display_name(name: &str) -> Option<Self> {
        (!name.is_empty() && name.len() <= 128 && !name.chars().any(char::is_control))
            .then(|| Self(format!("name:{name}")))
    }

    pub(crate) fn as_str(&self) -> &str {
        &self.0
    }
}

#[derive(Clone, Copy, Debug, PartialEq)]
struct OutputGeometry {
    origin_x: f64,
    origin_y: f64,
    scale: f64,
    rotation: Rotation,
    source_width: f64,
    source_height: f64,
    display_width: f64,
    display_height: f64,
}

impl OutputGeometry {
    fn new(
        origin_x: f64,
        origin_y: f64,
        physical_width: f64,
        physical_height: f64,
        scale: f64,
        rotation: Rotation,
    ) -> Option<Self> {
        if !origin_x.is_finite()
            || !origin_y.is_finite()
            || origin_x < f64::from(i32::MIN)
            || origin_y < f64::from(i32::MIN)
            || origin_x + physical_width > f64::from(i32::MAX)
            || origin_y + physical_height > f64::from(i32::MAX)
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
            || !(1.0..=MAX_OUTPUT_DIMENSION).contains(&source_width)
            || !(1.0..=MAX_OUTPUT_DIMENSION).contains(&source_height)
        {
            return None;
        }
        let (display_width, display_height) = if rotation.swaps_axes() {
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

    fn display_size(self) -> (i32, i32) {
        (
            self.display_width.ceil() as i32,
            self.display_height.ceil() as i32,
        )
    }

    // The compositor metadata describes the unrotated source rectangle while
    // the native capture frame is normalized to displayed orientation. These
    // paired functions keep one rotation convention for both directions.
    fn display_to_source(self, x: f64, y: f64) -> (f64, f64) {
        match self.rotation {
            Rotation::Deg0 => (x, y),
            Rotation::Deg90 => (y, self.source_height - x),
            Rotation::Deg180 => (self.source_width - x, self.source_height - y),
            Rotation::Deg270 => (self.source_width - y, x),
        }
    }

    fn source_to_display(self, x: f64, y: f64) -> (f64, f64) {
        match self.rotation {
            Rotation::Deg0 => (x, y),
            Rotation::Deg90 => (self.source_height - y, x),
            Rotation::Deg180 => (self.source_width - x, self.source_height - y),
            Rotation::Deg270 => (y, self.source_width - x),
        }
    }
}

#[derive(Clone, Debug, PartialEq)]
pub(crate) struct OutputDescriptor {
    pub(crate) identity: OutputIdentity,
    geometry: OutputGeometry,
    compositor_geometry: bool,
}

impl OutputDescriptor {
    fn from_monitor(monitor: &Value) -> Option<Self> {
        let identity = OutputIdentity::from_monitor(monitor)?;
        let x = number(monitor, "x")?;
        let y = number(monitor, "y")?;
        let width = number(monitor, "width")?;
        let height = number(monitor, "height")?;
        let scale = monitor.get("scale").and_then(number_value).unwrap_or(1.0);
        let rotation = Rotation::from_hyprland(
            monitor
                .get("transform")
                .and_then(Value::as_u64)
                .unwrap_or(0),
        );
        Some(Self {
            identity,
            geometry: OutputGeometry::new(x, y, width, height, scale, rotation)?,
            compositor_geometry: true,
        })
    }

    fn from_native(display: &lumina_capture::native_geometry::NativeDisplay) -> Option<Self> {
        Some(Self {
            identity: OutputIdentity::from_display_name(&display.identity)?,
            compositor_geometry: false,
            geometry: OutputGeometry::new(
                display.x,
                display.y,
                display.input_width,
                display.input_height,
                1.0,
                Rotation::Deg0,
            )?,
        })
    }

    fn fallback(identity: OutputIdentity, width: u32, height: u32) -> Option<Self> {
        Some(Self {
            identity,
            compositor_geometry: false,
            geometry: OutputGeometry::new(
                0.0,
                0.0,
                f64::from(width),
                f64::from(height),
                1.0,
                Rotation::Deg0,
            )?,
        })
    }
}

/// The queued point must still refer to the same compositor geometry when it
/// reaches the native owner. A removed/reconfigured monitor cannot turn a
/// motion followed by a click into an action on an unrelated output.
#[cfg_attr(not(target_os = "linux"), allow(dead_code))] // Only the Linux uinput path validates targets.
pub(crate) fn validates_desktop_target(
    monitors: &Value,
    identity: &str,
    point: &InputPoint,
) -> bool {
    monitors.as_array().is_some_and(|outputs| {
        outputs.iter().any(|value| {
            let Some(output) = OutputDescriptor::from_monitor(value) else {
                return false;
            };
            if output.identity.as_str() != identity {
                return false;
            }
            let (width, height) = output.geometry.display_size();
            width as u32 == point.width
                && height as u32 == point.height
                && (output.geometry.origin_x + f64::from(point.x)).round() as i32 == point.desktop_x
                && (output.geometry.origin_y + f64::from(point.y)).round() as i32 == point.desktop_y
        })
    })
}

fn number(object: &Value, key: &str) -> Option<f64> {
    object.get(key).and_then(number_value)
}

fn number_value(value: &Value) -> Option<f64> {
    value.as_f64().filter(|number| number.is_finite())
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub(crate) struct InputPoint {
    pub(crate) x: i32,
    pub(crate) y: i32,
    pub(crate) width: u32,
    pub(crate) height: u32,
    pub(crate) desktop_x: i32,
    pub(crate) desktop_y: i32,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum MappingError {
    InvalidPoint,
    OutsideContent,
    StaleGeneration,
}

impl fmt::Display for MappingError {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter.write_str(match self {
            Self::InvalidPoint => "invalid coordinate",
            Self::OutsideContent => "coordinate is outside the letterboxed stream content",
            Self::StaleGeneration => "frame geometry is stale",
        })
    }
}

#[derive(Clone, Debug, PartialEq)]
pub(crate) struct OutputMapping {
    pub(crate) identity: OutputIdentity,
    pub(crate) generation: u64,
    pub(crate) compositor_geometry: bool,
    geometry: OutputGeometry,
    stream_width: u32,
    stream_height: u32,
    surface_width: u32,
    surface_height: u32,
    content: Rect,
}

impl OutputMapping {
    fn new(
        descriptor: OutputDescriptor,
        generation: u64,
        stream_width: u32,
        stream_height: u32,
        surface_width: u32,
        surface_height: u32,
    ) -> Option<Self> {
        if stream_width == 0 || stream_height == 0 || surface_width == 0 || surface_height == 0 {
            return None;
        }
        let stream_aspect = f64::from(stream_width) / f64::from(stream_height);
        let surface_width_f = f64::from(surface_width);
        let surface_height_f = f64::from(surface_height);
        let surface_aspect = surface_width_f / surface_height_f;
        let (content_width, content_height) = if surface_aspect > stream_aspect {
            (surface_height_f * stream_aspect, surface_height_f)
        } else {
            (surface_width_f, surface_width_f / stream_aspect)
        };
        let content = Rect {
            x: (surface_width_f - content_width) / 2.0,
            y: (surface_height_f - content_height) / 2.0,
            width: content_width,
            height: content_height,
        };
        Some(Self {
            identity: descriptor.identity,
            generation,
            geometry: descriptor.geometry,
            compositor_geometry: descriptor.compositor_geometry,
            stream_width,
            stream_height,
            surface_width,
            surface_height,
            content,
        })
    }

    pub(crate) fn stream_dimensions(&self) -> (u32, u32) {
        (self.stream_width, self.stream_height)
    }

    pub(crate) fn surface_dimensions(&self) -> (u32, u32) {
        (self.surface_width, self.surface_height)
    }

    pub(crate) fn display_size(&self) -> (i32, i32) {
        self.geometry.display_size()
    }

    pub(crate) fn stream_to_desktop(
        &self,
        x: f64,
        y: f64,
        expected_generation: Option<u64>,
    ) -> Result<(f64, f64), MappingError> {
        self.check_generation(expected_generation)?;
        if !self.content.contains(x, y) {
            return Err(MappingError::OutsideContent);
        }
        let display_x = (x - self.content.x) / self.content.width * self.geometry.display_width;
        let display_y = (y - self.content.y) / self.content.height * self.geometry.display_height;
        let (source_x, source_y) = self.geometry.display_to_source(display_x, display_y);
        let (display_x, display_y) = self.geometry.source_to_display(source_x, source_y);
        let desktop_x = self.geometry.origin_x + display_x;
        let desktop_y = self.geometry.origin_y + display_y;
        if desktop_x.is_finite() && desktop_y.is_finite() {
            Ok((desktop_x, desktop_y))
        } else {
            Err(MappingError::InvalidPoint)
        }
    }

    #[cfg(test)]
    pub(crate) fn desktop_to_stream(
        &self,
        x: f64,
        y: f64,
        expected_generation: Option<u64>,
    ) -> Result<(f64, f64), MappingError> {
        self.check_generation(expected_generation)?;
        let display_x = x - self.geometry.origin_x;
        let display_y = y - self.geometry.origin_y;
        if !display_x.is_finite()
            || !display_y.is_finite()
            || display_x < 0.0
            || display_y < 0.0
            || display_x > self.geometry.display_width
            || display_y > self.geometry.display_height
        {
            return Err(MappingError::OutsideContent);
        }
        let (source_x, source_y) = self.geometry.display_to_source(display_x, display_y);
        let (display_x, display_y) = self.geometry.source_to_display(source_x, source_y);
        Ok((
            self.content.x + display_x / self.geometry.display_width * self.content.width,
            self.content.y + display_y / self.geometry.display_height * self.content.height,
        ))
    }

    pub(crate) fn stream_to_input(
        &self,
        x: f64,
        y: f64,
        expected_generation: Option<u64>,
    ) -> Result<InputPoint, MappingError> {
        self.surface_to_input(x, y, expected_generation)
    }

    /// Map an absolute point carried with an EXPLICIT client reference frame
    /// (the `ref_width`×`ref_height` rectangle the viewer resolved its
    /// pointer in) into native input coordinates. The carried reference maps
    /// proportionally onto the content rectangle, so the CLIENT's frame — not
    /// this mapping's stream configuration — defines the coordinate space.
    /// Points outside the reference fall outside the content and are
    /// rejected, exactly like out-of-stream points on the legacy path.
    pub(crate) fn reference_to_input(
        &self,
        x: f64,
        y: f64,
        reference_width: f64,
        reference_height: f64,
        expected_generation: Option<u64>,
    ) -> Result<InputPoint, MappingError> {
        if !reference_width.is_finite()
            || !reference_height.is_finite()
            || reference_width <= 0.0
            || reference_height <= 0.0
        {
            return Err(MappingError::InvalidPoint);
        }
        let surface_x = self.content.x + (x / reference_width) * self.content.width;
        let surface_y = self.content.y + (y / reference_height) * self.content.height;
        self.surface_to_input(surface_x, surface_y, expected_generation)
    }

    /// Map a point already expressed in this mapping's input surface into
    /// native input coordinates (generation-checked, content-clamped).
    fn surface_to_input(
        &self,
        x: f64,
        y: f64,
        expected_generation: Option<u64>,
    ) -> Result<InputPoint, MappingError> {
        let (desktop_x, desktop_y) = self.stream_to_desktop(x, y, expected_generation)?;
        let local_x = (desktop_x - self.geometry.origin_x).round();
        let local_y = (desktop_y - self.geometry.origin_y).round();
        let (width, height) = self.display_size();
        if !local_x.is_finite()
            || !local_y.is_finite()
            || local_x < 0.0
            || local_y < 0.0
            || width <= 0
            || height <= 0
        {
            return Err(MappingError::InvalidPoint);
        }
        Ok(InputPoint {
            x: local_x.min(f64::from(width - 1)) as i32,
            y: local_y.min(f64::from(height - 1)) as i32,
            width: width as u32,
            height: height as u32,
            desktop_x: (self.geometry.origin_x + local_x.min(f64::from(width - 1))).round() as i32,
            desktop_y: (self.geometry.origin_y + local_y.min(f64::from(height - 1))).round() as i32,
        })
    }

    fn check_generation(&self, expected_generation: Option<u64>) -> Result<(), MappingError> {
        if expected_generation.is_some_and(|expected| expected != self.generation) {
            return Err(MappingError::StaleGeneration);
        }
        Ok(())
    }

    fn same_geometry(&self, other: &Self) -> bool {
        self.identity == other.identity
            && self.geometry == other.geometry
            && self.compositor_geometry == other.compositor_geometry
            && self.stream_dimensions() == other.stream_dimensions()
            && self.surface_dimensions() == other.surface_dimensions()
            && self.content == other.content
    }
}

#[derive(Default)]
pub(crate) struct MappingState {
    current: Option<OutputMapping>,
}

impl MappingState {
    pub(crate) fn publish(
        &mut self,
        descriptor: OutputDescriptor,
        stream_width: u32,
        stream_height: u32,
        surface_width: u32,
        surface_height: u32,
    ) -> Option<OutputMapping> {
        let generation = self.current.as_ref().map_or(1, |current| {
            if current.identity == descriptor.identity
                && current.geometry == descriptor.geometry
                && current.stream_dimensions() == (stream_width, stream_height)
                && current.surface_dimensions() == (surface_width, surface_height)
            {
                current.generation
            } else {
                current.generation.saturating_add(1).max(1)
            }
        });
        let next = OutputMapping::new(
            descriptor,
            generation,
            stream_width,
            stream_height,
            surface_width,
            surface_height,
        )?;
        if self
            .current
            .as_ref()
            .is_none_or(|current| !current.same_geometry(&next))
        {
            self.current = Some(next);
        }
        self.current.clone()
    }
}

fn global_state() -> &'static Mutex<MappingState> {
    static STATE: OnceLock<Mutex<MappingState>> = OnceLock::new();
    STATE.get_or_init(|| Mutex::new(MappingState::default()))
}

/// Bind frame geometry to the capture backend's stable output identity. A
/// refreshed catalog index may already refer to a different plugged-in output.
pub(crate) fn publish_capture_output_frame(
    name: Option<&str>,
    display_index: usize,
    stream_width: u32,
    stream_height: u32,
) -> Option<OutputMapping> {
    publish_capture_frame_from(
        global_state(),
        &crate::output_metadata::snapshot(),
        name,
        display_index,
        stream_width,
        stream_height,
    )
}

pub(crate) fn publish_capture_frame_from(
    state: &Mutex<MappingState>,
    catalog: &crate::output_metadata::Snapshot,
    name: Option<&str>,
    display_index: usize,
    stream_width: u32,
    stream_height: u32,
) -> Option<OutputMapping> {
    let descriptor = match name {
        Some(name) => discover_descriptor(catalog, name),
        None => {
            let display = catalog
                .displays
                .iter()
                .find(|display| display.index == display_index)?;
            // Native index selection is resolved once by the capture backend;
            // the stable token is carried on every subsequent frame.
            catalog
                .native
                .iter()
                .find(|native| native.info.index == display_index)
                .and_then(OutputDescriptor::from_native)
                .or_else(|| discover_descriptor(catalog, &display.name))
        }
    }?;
    state.lock().ok()?.publish(
        descriptor,
        stream_width,
        stream_height,
        stream_width,
        stream_height,
    )
}

/// Resolve input against a stable compositor output name. The display index
/// is intentionally absent here: selection is converted to identity before
/// the transform is used.
pub(crate) fn mapping_for_identity(
    identity: &str,
    fallback_width: u32,
    fallback_height: u32,
    stream_width: u32,
    stream_height: u32,
    surface_width: u32,
    surface_height: u32,
) -> Option<OutputMapping> {
    let _ = (fallback_width, fallback_height);
    let catalog = crate::output_metadata::snapshot();
    let descriptor =
        discover_descriptor(&catalog, identity.strip_prefix("name:").unwrap_or(identity))?;
    let mut state = global_state().lock().ok()?;
    state.publish(
        descriptor,
        stream_width,
        stream_height,
        surface_width,
        surface_height,
    )
}

/// Build a deterministic legacy mapping for non-Hyprland callers and tests.
pub(crate) fn legacy_mapping(
    stream_width: u32,
    stream_height: u32,
    display_width: u32,
    display_height: u32,
) -> Option<OutputMapping> {
    let descriptor = OutputDescriptor::fallback(
        OutputIdentity::from_display_name("legacy")?,
        display_width,
        display_height,
    )?;
    OutputMapping::new(
        descriptor,
        0,
        stream_width,
        stream_height,
        stream_width,
        stream_height,
    )
}

fn discover_descriptor(
    catalog: &crate::output_metadata::Snapshot,
    name: &str,
) -> Option<OutputDescriptor> {
    if catalog.displays.is_empty() {
        return None;
    }
    let requested = OutputIdentity::from_display_name(name)?;
    if let Some(output) = catalog
        .monitors
        .as_ref()
        .and_then(Value::as_array)
        .and_then(|monitors| {
            monitors.iter().find_map(|monitor| {
                let output = OutputDescriptor::from_monitor(monitor)?;
                (output.identity == requested
                    && catalog.displays.iter().any(|display| display.name == name))
                .then_some(output)
            })
        })
    {
        return Some(output);
    }
    // Prefer the opaque native token. Friendly names are accepted only when
    // unique, for older callers that have not yet resolved their selection.
    if let Some(display) = catalog
        .native
        .iter()
        .find(|display| display.identity == name)
    {
        return OutputDescriptor::from_native(display);
    }
    let mut matching = catalog
        .native
        .iter()
        .filter(|display| display.info.name == name);
    let display = matching.next();
    if matching.next().is_some() {
        return None;
    }
    if let Some(display) = display {
        return OutputDescriptor::from_native(display);
    }
    #[cfg(feature = "e2e-test-hooks")]
    if let Some(display) =
        crate::e2e_hooks::synthetic_display().filter(|display| display.name == name)
    {
        return OutputDescriptor::fallback(requested, display.width, display.height);
    }
    None
}

pub(crate) fn from_monitors(
    monitors: &Value,
    workspace: Option<i32>,
) -> Option<DesktopCompanionViewport> {
    let workspace = workspace?;
    let descriptor = monitors.as_array()?.iter().find_map(|monitor| {
        let active = monitor
            .get("activeWorkspace")
            .and_then(|value| value.get("id"))
            .and_then(Value::as_i64)
            == Some(i64::from(workspace));
        let enabled = monitor.get("disabled").and_then(Value::as_bool) != Some(true);
        (active && enabled).then(|| OutputDescriptor::from_monitor(monitor))?
    })?;
    let (width, height) = descriptor.geometry.display_size();
    Some(DesktopCompanionViewport {
        x: rounded_i32(descriptor.geometry.origin_x)?,
        y: rounded_i32(descriptor.geometry.origin_y)?,
        width,
        height,
    })
}

fn rounded_i32(value: f64) -> Option<i32> {
    let rounded = value.round();
    (rounded.is_finite() && rounded >= f64::from(i32::MIN) && rounded <= f64::from(i32::MAX))
        .then_some(rounded as i32)
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn descriptor(
        identity: &str,
        x: i32,
        y: i32,
        width: u32,
        height: u32,
        scale: f64,
        rotation: u64,
    ) -> OutputDescriptor {
        OutputDescriptor::from_monitor(&json!({
            "name": identity,
            "x": x,
            "y": y,
            "width": width,
            "height": height,
            "scale": scale,
            "transform": rotation
        }))
        .expect("valid output metadata")
    }

    fn assert_round_trip(mapping: &OutputMapping, stream: (f64, f64)) {
        let desktop = mapping
            .stream_to_desktop(stream.0, stream.1, Some(mapping.generation))
            .expect("stream point is in content");
        let restored = mapping
            .desktop_to_stream(desktop.0, desktop.1, Some(mapping.generation))
            .expect("desktop point is in output");
        assert!((restored.0 - stream.0).abs() < 0.0001);
        assert!((restored.1 - stream.1).abs() < 0.0001);
    }

    #[test]
    fn stable_identity_survives_reordering_without_array_index() {
        let first = descriptor("DP-1", -1920, 0, 1920, 1080, 1.0, 0);
        let reordered = descriptor("DP-1", 0, 0, 1920, 1080, 1.0, 0);
        assert_eq!(first.identity, reordered.identity);
        assert_eq!(first.identity.as_str(), "name:DP-1");
        assert!(OutputIdentity::from_monitor(&json!({"x": 0, "y": 0})).is_none());
    }

    #[test]
    fn negative_origin_and_mixed_scale_round_trip_to_local_input_space() {
        let mut state = MappingState::default();
        let mapping = state
            .publish(
                descriptor("HDMI-A-1", -1920, 48, 2560, 1440, 1.25, 0),
                2048,
                1152,
                2048,
                1152,
            )
            .unwrap();
        assert_eq!(mapping.display_size(), (2048, 1152));
        let point = mapping
            .stream_to_input(1024.0, 576.0, Some(mapping.generation))
            .unwrap();
        assert_eq!(point.x, 1024);
        assert_eq!(point.y, 576);
        assert_eq!((point.desktop_x, point.desktop_y), (-896, 624));
        let desktop = mapping
            .stream_to_desktop(0.0, 0.0, Some(mapping.generation))
            .unwrap();
        assert_eq!(desktop, (-1920.0, 48.0));
    }

    #[test]
    fn rotations_are_included_in_one_inverse_mapping() {
        for rotation in 0..4 {
            let mut state = MappingState::default();
            let mapping = state
                .publish(
                    descriptor("eDP-1", -10, 20, 1000, 500, 1.0, rotation),
                    if rotation % 2 == 1 { 500 } else { 1000 },
                    if rotation % 2 == 1 { 1000 } else { 500 },
                    if rotation % 2 == 1 { 500 } else { 1000 },
                    if rotation % 2 == 1 { 1000 } else { 500 },
                )
                .unwrap();
            if rotation % 2 == 1 {
                assert_eq!(mapping.display_size(), (500, 1000));
            }
            assert_round_trip(
                &mapping,
                (
                    f64::from(mapping.stream_width) / 2.0,
                    f64::from(mapping.stream_height) / 2.0,
                ),
            );
        }
    }

    #[test]
    fn portrait_surface_letterboxes_landscape_stream_and_rejects_bars() {
        let mut state = MappingState::default();
        let mapping = state
            .publish(
                descriptor("DP-2", 0, 0, 1920, 1080, 1.0, 0),
                1920,
                1080,
                1080,
                1920,
            )
            .unwrap();
        assert!(matches!(
            mapping.stream_to_desktop(10.0, 100.0, Some(mapping.generation)),
            Err(MappingError::OutsideContent)
        ));
        let stream = mapping.desktop_to_stream(960.0, 540.0, Some(mapping.generation));
        assert_eq!(stream.unwrap(), (540.0, 960.0));
        assert_round_trip(&mapping, (540.0, 960.0));
    }

    #[test]
    fn stale_generation_is_rejected_before_mapping_can_cross_outputs() {
        let mut state = MappingState::default();
        let first = state
            .publish(
                descriptor("DP-1", -1920, 0, 1920, 1080, 1.0, 0),
                1920,
                1080,
                1920,
                1080,
            )
            .unwrap();
        let second = state
            .publish(
                descriptor("DP-2", 0, 0, 2560, 1440, 1.5, 1),
                1706,
                960,
                1706,
                960,
            )
            .unwrap();
        assert_ne!(first.generation, second.generation);
        assert_eq!(
            second.stream_to_desktop(0.0, 0.0, Some(first.generation)),
            Err(MappingError::StaleGeneration)
        );
        assert_eq!(
            second.desktop_to_stream(0.0, 0.0, Some(first.generation)),
            Err(MappingError::StaleGeneration)
        );
    }

    #[test]
    fn invalid_geometry_never_creates_a_mapping() {
        assert!(
            OutputDescriptor::from_monitor(&json!({
                "name": "DP-1", "x": 0, "y": 0, "width": 1920, "height": 1080, "scale": 0
            }))
            .is_none()
        );
        assert!(
            OutputDescriptor::from_monitor(&json!({
                "name": "DP-1", "x": 0, "y": 0, "width": 1920, "height": 1080, "scale": 1
            }))
            .is_some()
        );
    }

    #[test]
    fn carried_reference_maps_onto_the_content_rectangle_not_the_raw_surface() {
        // A 2560×1600 display (16:10) carrying a 1920×1080 (16:9) stream in a
        // 2560×1600 surface letterboxes the stream into content rect
        // (0, 80, 2560, 1440). The client's reference is the DISPLAY, so a
        // carried reference must map onto that content rectangle — the
        // stream's picture — not the raw surface.
        let mut state = MappingState::default();
        let mapping = state
            .publish(
                descriptor("DP-3", 0, 0, 2560, 1600, 1.0, 0),
                1920,
                1080,
                2560,
                1600,
            )
            .unwrap();

        let point = mapping
            .reference_to_input(960.0, 540.0, 1920.0, 1080.0, None)
            .unwrap();
        assert_eq!(point.x, 1280);
        assert_eq!(point.y, 800);
        assert_eq!(point.width, 2560);
        assert_eq!(point.height, 1600);

        // Degenerate references are rejected before they can poison the math.
        assert_eq!(
            mapping.reference_to_input(960.0, 540.0, 0.0, 1080.0, None),
            Err(MappingError::InvalidPoint)
        );
        assert_eq!(
            mapping.reference_to_input(960.0, 540.0, f64::NAN, 1080.0, None),
            Err(MappingError::InvalidPoint)
        );
    }

    #[test]
    fn carried_reference_rejects_points_outside_the_reference_frame() {
        let mut state = MappingState::default();
        let mapping = state
            .publish(
                descriptor("DP-1", 0, 0, 3840, 2160, 1.0, 0),
                1920,
                1080,
                1920,
                1080,
            )
            .unwrap();
        // x=2880 in a 1920-wide reference is outside the frame the client
        // declared; it lands outside the content rectangle and is ignored —
        // exactly like an out-of-stream point on the legacy path.
        assert!(matches!(
            mapping.reference_to_input(2880.0, 540.0, 1920.0, 1080.0, None),
            Err(MappingError::OutsideContent)
        ));
        assert!(
            mapping
                .reference_to_input(1919.0, 1079.0, 1920.0, 1080.0, None)
                .is_ok()
        );
    }
    #[test]
    fn queued_absolute_target_retains_output_origin_and_rejects_hotplug_changes() {
        let monitors = json!([
            {"name":"DP-1", "x":-1920, "y":40, "width":1920, "height":1080, "scale":1, "transform":0},
            {"name":"DP-2", "x":0, "y":0, "width":1920, "height":1080, "scale":1, "transform":0}
        ]);
        let mapping = OutputMapping::new(
            OutputDescriptor::from_monitor(&monitors[0]).unwrap(),
            1,
            1920,
            1080,
            1920,
            1080,
        )
        .unwrap();
        let point = mapping.stream_to_input(960.0, 540.0, Some(1)).unwrap();
        assert_eq!((point.desktop_x, point.desktop_y), (-960, 580));
        assert!(validates_desktop_target(&monitors, "name:DP-1", &point));
        assert!(!validates_desktop_target(&monitors, "name:DP-2", &point));
        assert!(!validates_desktop_target(
            &json!([monitors[1].clone()]),
            "name:DP-1",
            &point
        ));
        let mut moved = monitors.clone();
        moved[0]["x"] = json!(-1900);
        assert!(!validates_desktop_target(&moved, "name:DP-1", &point));
    }
}
