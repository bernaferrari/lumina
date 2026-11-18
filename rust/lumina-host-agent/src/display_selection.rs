//! A selected compositor output is an identity, never a reusable catalog slot.
use std::sync::{Mutex, RwLock};

use lumina_core::control::DisplayInfo;

#[derive(Clone, Debug, Eq, PartialEq)]
pub(crate) struct DisplayRequest {
    pub index: usize,
    pub name: Option<String>,
    pub generation: u64,
    pub available: bool,
}

pub(crate) struct DisplaySelection {
    selected: RwLock<DisplayRequest>,
    frames: Mutex<PublishedFrames>,
}
#[derive(Default)]
struct PublishedFrames {
    previous_max: u64,
    first: Option<u64>,
    latest: u64,
    pointer_positioned: bool,
}

impl DisplaySelection {
    pub fn new(index: usize) -> Self {
        Self::unresolved(index)
    }
    fn unresolved(index: usize) -> Self {
        Self {
            frames: Mutex::default(),
            selected: RwLock::new(DisplayRequest {
                index,
                name: None,
                generation: 0,
                available: true,
            }),
        }
    }
    pub fn fork(&self) -> Self {
        let mut selected = self.request();
        selected.generation = 0;
        Self {
            selected: RwLock::new(selected),
            frames: Mutex::default(),
        }
    }

    pub fn fixed_output(request: &DisplayRequest) -> Self {
        Self {
            selected: RwLock::new(DisplayRequest {
                generation: 0,
                available: true,
                ..request.clone()
            }),
            frames: Mutex::default(),
        }
    }

    // Called under with_current, so publishing cannot cross a selection change.
    pub fn record_frame(&self, timestamp: u64, keyframe: bool) {
        let mut frames = self.frames.lock().unwrap_or_else(|e| e.into_inner());
        if timestamp <= frames.previous_max {
            return;
        }
        if frames.first.is_none() && keyframe {
            frames.first = Some(timestamp);
        }
        frames.latest = frames.latest.max(timestamp);
    }

    pub fn first_frame_for(&self, generation: u64) -> Option<u64> {
        let selected = self.selected.read().unwrap_or_else(|e| e.into_inner());
        if selected.generation != generation || !selected.available {
            return None;
        }
        self.frames.lock().unwrap_or_else(|e| e.into_inner()).first
    }

    pub fn permits_input(&self, presented: Option<u64>) -> bool {
        let selected = self.selected.read().unwrap_or_else(|e| e.into_inner());
        if selected.generation == 0 && presented.is_none() {
            return true;
        }
        let frames = self.frames.lock().unwrap_or_else(|e| e.into_inner());
        matches!((frames.first, presented), (Some(first), Some(timestamp)) if timestamp >= first && timestamp <= frames.latest)
    }

    pub fn note_pointer_move(&self, accepted: bool) {
        self.frames
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .pointer_positioned = accepted;
    }

    pub fn permits_pointer_action(&self) -> bool {
        let selected = self.selected.read().unwrap_or_else(|e| e.into_inner());
        if selected.generation == 0 {
            return true;
        }
        self.frames
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .pointer_positioned
    }

    pub fn request(&self) -> DisplayRequest {
        let _ = self.current_output();
        self.selected
            .read()
            .unwrap_or_else(|e| e.into_inner())
            .clone()
    }
    pub fn index(&self) -> usize {
        self.request().index
    }
    pub fn current_output(&self) -> Option<DisplayInfo> {
        self.resolve_catalog(&crate::output_metadata::snapshot())
    }
    fn resolve_catalog(&self, catalog: &crate::output_metadata::Snapshot) -> Option<DisplayInfo> {
        self.resolve_from(&catalog.displays, &catalog.native)
    }
    #[cfg(test)]
    fn resolve(&self, displays: &[DisplayInfo]) -> Option<DisplayInfo> {
        self.resolve_from(displays, &[])
    }
    fn resolve_from(
        &self,
        displays: &[DisplayInfo],
        native: &[lumina_capture::native_geometry::NativeDisplay],
    ) -> Option<DisplayInfo> {
        let mut selected = self.selected.write().unwrap_or_else(|e| e.into_inner());
        if !selected.available {
            return None;
        }
        let output = displays
            .iter()
            .map(|output| canonical_output(output, native))
            .find(|output| match selected.name.as_deref() {
                Some(name) => output.name == name,
                None => output.index == selected.index,
            })?;
        if output.name.is_empty() {
            return None;
        }
        selected.name = Some(output.name.clone());
        selected.index = output.index;
        Some(output)
    }
    /// Only an explicit viewer selection may replace the bound output name.
    #[cfg(test)]
    pub fn select(&self, index: usize, displays: &[DisplayInfo]) -> bool {
        self.select_from(index, displays, &[])
    }
    pub fn select_from_catalog(
        &self,
        index: usize,
        catalog: &crate::output_metadata::Snapshot,
    ) -> bool {
        self.select_from(index, &catalog.displays, &catalog.native)
    }
    fn select_from(
        &self,
        index: usize,
        displays: &[DisplayInfo],
        native: &[lumina_capture::native_geometry::NativeDisplay],
    ) -> bool {
        let Some(output) = displays
            .iter()
            .find(|output| output.index == index && !output.name.is_empty())
        else {
            return false;
        };
        let output = canonical_output(output, native);
        let mut selected = self.selected.write().unwrap_or_else(|e| e.into_inner());
        if selected.name.as_deref() != Some(output.name.as_str()) || !selected.available {
            selected.generation = selected.generation.wrapping_add(1);
            let mut frames = self.frames.lock().unwrap_or_else(|e| e.into_inner());
            frames.previous_max = frames.previous_max.max(frames.latest);
            frames.first = None;
            frames.latest = 0;
            frames.pointer_positioned = false;
        }
        selected.name = Some(output.name.clone());
        selected.available = true;
        selected.index = index;
        true
    }
    /// A capture can report a new enumeration index for the SAME named output,
    /// but an old worker cannot override a newer explicit selection.
    pub fn observed_capture(
        &self,
        request: &DisplayRequest,
        index: usize,
        name: Option<&str>,
    ) -> bool {
        let mut selected = self.selected.write().unwrap_or_else(|e| e.into_inner());
        if selected.generation != request.generation {
            return false;
        }
        if let (Some(bound), Some(actual)) = (selected.name.as_deref(), name)
            && bound != actual
        {
            return false;
        }
        if selected.name.is_none() {
            selected.name = name.map(str::to_owned);
        }
        selected.index = index;
        selected.available = true;
        true
    }

    /// Linearize publication against explicit selection changes. Work may run
    /// outside the lock, but old pixels/packets cannot be published afterwards.
    pub fn with_current<T>(
        &self,
        request: &DisplayRequest,
        publish: impl FnOnce() -> T,
    ) -> Option<T> {
        let selected = self.selected.read().unwrap_or_else(|e| e.into_inner());
        if selected.generation != request.generation
            || !selected.available
            || request
                .name
                .as_ref()
                .is_some_and(|name| selected.name.as_ref() != Some(name))
        {
            return None;
        }
        Some(publish())
    }

    pub fn capture_unavailable(&self, request: &DisplayRequest) {
        let mut selected = self.selected.write().unwrap_or_else(|e| e.into_inner());
        if selected.generation == request.generation {
            selected.available = false;
        }
    }
}

// Internal selection and input paths carry a native token; the public catalog
// keeps its human label. Never compare a native token with a friendly name.
fn canonical_output(
    output: &DisplayInfo,
    native: &[lumina_capture::native_geometry::NativeDisplay],
) -> DisplayInfo {
    let mut resolved = output.clone();
    if let Some(display) = native
        .iter()
        .find(|display| display.info.index == output.index && display.info.name == output.name)
    {
        resolved.name = display.identity.clone();
    }
    resolved
}

#[cfg(test)]
mod tests {
    use super::*;
    fn output(index: usize, name: &str) -> DisplayInfo {
        DisplayInfo {
            index,
            name: name.into(),
            width: 1920,
            height: 1080,
            primary: index == 0,
        }
    }
    #[test]
    fn selection_and_presented_frames_are_owned_by_each_viewer() {
        let catalog = [output(0, "DP-1"), output(1, "HDMI-A-1")];
        let default = DisplaySelection::unresolved(0);
        default.resolve(&catalog).unwrap();
        let viewer = default.fork();
        let other = default.fork();
        viewer.record_frame(100, true);
        other.record_frame(105, true);
        assert!(viewer.permits_input(Some(100)));
        assert!(viewer.select(1, &catalog));
        let new_generation = viewer.selected.read().unwrap().generation;
        assert_eq!(viewer.first_frame_for(new_generation), None);
        assert_eq!(other.resolve(&catalog).unwrap().name, "DP-1");
        assert!(other.permits_input(Some(105)));
        viewer.record_frame(110, false);
        assert!(!viewer.permits_input(Some(110)));
        assert_eq!(viewer.first_frame_for(new_generation), None);
        viewer.record_frame(120, true);
        assert_eq!(viewer.first_frame_for(new_generation), Some(120));
        assert_eq!(viewer.first_frame_for(0), None);
        assert!(!viewer.permits_input(None));
        assert!(!viewer.permits_input(Some(100)));
        assert!(!viewer.permits_input(Some(121)));
        assert!(viewer.permits_input(Some(120)));
        assert!(!viewer.permits_pointer_action());
        viewer.note_pointer_move(true);
        assert!(viewer.permits_pointer_action());
        assert!(viewer.select(0, &catalog));
        assert!(!viewer.permits_input(Some(120)));
        assert!(!viewer.permits_pointer_action());
    }

    #[test]
    fn unplug_never_retargets_another_monitor_that_reuses_its_index() {
        let selection = DisplaySelection::unresolved(0);
        assert_eq!(
            selection
                .resolve(&[output(0, "DP-1"), output(1, "HDMI-A-1")])
                .unwrap()
                .name,
            "DP-1"
        );
        assert!(selection.resolve(&[output(0, "HDMI-A-1")]).is_none());
        assert_eq!(
            selection.selected.read().unwrap().name.as_deref(),
            Some("DP-1")
        );
        // Reattach/reorder resolves the original identity at its new index.
        let restored = selection
            .resolve(&[output(0, "HDMI-A-1"), output(1, "DP-1")])
            .unwrap();
        assert_eq!((restored.index, restored.name.as_str()), (1, "DP-1"));
    }
    #[test]
    fn explicit_same_index_selection_invalidates_the_old_capture_generation() {
        let selection = DisplaySelection::unresolved(0);
        selection.resolve(&[output(0, "DP-1")]).unwrap();
        let old = selection.selected.read().unwrap().clone();
        assert!(selection.select(0, &[output(0, "HDMI-A-1")]));
        assert!(!selection.observed_capture(&old, 1, Some("DP-1")));
        assert!(
            selection
                .with_current(&old, || panic!("old frame/packet was published"))
                .is_none()
        );
        assert_eq!(
            selection.selected.read().unwrap().name.as_deref(),
            Some("HDMI-A-1")
        );
    }
    #[test]
    fn capture_cannot_report_a_different_named_output() {
        let selection = DisplaySelection::unresolved(0);
        selection.resolve(&[output(0, "DP-1")]).unwrap();
        let request = selection.selected.read().unwrap().clone();
        assert!(!selection.observed_capture(&request, 0, Some("HDMI-A-1")));
        assert!(selection.observed_capture(&request, 1, Some("DP-1")));
    }
    #[test]
    fn missing_capture_blocks_input_even_before_the_catalog_refreshes() {
        let selection = DisplaySelection::unresolved(0);
        let catalog = [output(0, "DP-1")];
        selection.resolve(&catalog).unwrap();
        let request = selection.selected.read().unwrap().clone();
        selection.capture_unavailable(&request);
        assert!(selection.resolve(&catalog).is_none());
        assert!(selection.observed_capture(&request, 0, Some("DP-1")));
        assert_eq!(selection.resolve(&catalog).unwrap().name, "DP-1");
    }
    #[test]
    fn prewarmed_native_catalog_binds_capture_token_and_publishes_after_reorder() {
        use crate::output_mapping::{MappingState, publish_capture_frame_from};
        use crate::output_metadata::Snapshot;
        use lumina_capture::native_geometry::NativeDisplay;
        use std::sync::Mutex;
        let make = |index, identity: &str, x| NativeDisplay {
            info: DisplayInfo {
                index,
                name: "Retina Display".into(),
                width: 2880,
                height: 1800,
                primary: index == 0,
            },
            identity: identity.into(),
            x,
            y: 0.0,
            input_width: 1440.0,
            input_height: 900.0,
        };
        let first = make(0, "cgdisplay:41", -1440.0);
        let second = make(1, "cgdisplay:42", 0.0);
        let initial = Snapshot {
            displays: vec![first.info.clone(), second.info.clone()],
            native: vec![first.clone(), second.clone()],
            monitors: None,
        };
        let selected = DisplaySelection::unresolved(0);
        // Mirrors startup's prewarm before the capture worker opens a backend.
        let resolved = selected.resolve_catalog(&initial).unwrap();
        let request = selected.selected.read().unwrap().clone();
        assert!(
            selected.observed_capture(&request, 0, Some("cgdisplay:41")),
            "native frame was rejected after prewarming a human-label catalog"
        );
        assert_eq!(resolved.name, "cgdisplay:41");
        assert_eq!(initial.displays[0].name, "Retina Display");
        let state = Mutex::new(MappingState::default());
        let mapping = selected
            .with_current(&request, || {
                publish_capture_frame_from(&state, &initial, Some("cgdisplay:41"), 0, 2880, 1800)
            })
            .flatten()
            .unwrap();
        assert_eq!(
            mapping
                .stream_to_input(1440.0, 900.0, None)
                .unwrap()
                .desktop_x,
            -720
        );
        let reordered = Snapshot {
            displays: vec![
                DisplayInfo {
                    index: 0,
                    ..second.info.clone()
                },
                DisplayInfo {
                    index: 1,
                    ..first.info.clone()
                },
            ],
            native: vec![
                NativeDisplay {
                    info: DisplayInfo {
                        index: 0,
                        ..second.info
                    },
                    ..second
                },
                NativeDisplay {
                    info: DisplayInfo {
                        index: 1,
                        ..first.info
                    },
                    ..first
                },
            ],
            monitors: None,
        };
        assert_eq!(selected.resolve_catalog(&reordered).unwrap().index, 1);
        assert!(selected.observed_capture(&request, 1, Some("cgdisplay:41")));
        let restored = selected
            .with_current(&request, || {
                publish_capture_frame_from(&state, &reordered, Some("cgdisplay:41"), 1, 2880, 1800)
            })
            .flatten()
            .unwrap();
        assert_eq!(mapping.identity, restored.identity);
        assert_eq!(mapping.generation, restored.generation);
        assert!(!selected.observed_capture(&request, 0, Some("cgdisplay:42")));
        // Explicit selection at the reused index binds the OTHER native ID,
        // even though both outputs have the same human label.
        assert!(selected.select_from_catalog(0, &reordered));
        assert_eq!(
            selected.selected.read().unwrap().name.as_deref(),
            Some("cgdisplay:42")
        );
        assert!(selected.with_current(&request, || ()).is_none());
    }
}
