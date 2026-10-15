//! A selected compositor output is an identity, never a reusable catalog slot.
use std::sync::RwLock;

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
}
impl DisplaySelection {
    pub fn new(index: usize) -> Self {
        Self::unresolved(index)
    }
    fn unresolved(index: usize) -> Self {
        Self {
            selected: RwLock::new(DisplayRequest {
                index,
                name: None,
                generation: 0,
                available: true,
            }),
        }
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
        self.resolve(&crate::output_metadata::snapshot().displays)
    }
    fn resolve(&self, displays: &[DisplayInfo]) -> Option<DisplayInfo> {
        let mut selected = self.selected.write().unwrap_or_else(|e| e.into_inner());
        if !selected.available {
            return None;
        }
        let output = match selected.name.as_deref() {
            Some(name) => displays.iter().find(|output| output.name == name),
            None => displays
                .iter()
                .find(|output| output.index == selected.index),
        }?;
        if output.name.is_empty() {
            return None;
        }
        selected.name = Some(output.name.clone());
        selected.index = output.index;
        Some(output.clone())
    }
    /// Only an explicit viewer selection may replace the bound output name.
    pub fn select(&self, index: usize, displays: &[DisplayInfo]) -> bool {
        let Some(output) = displays
            .iter()
            .find(|output| output.index == index && !output.name.is_empty())
        else {
            return false;
        };
        let mut selected = self.selected.write().unwrap_or_else(|e| e.into_inner());
        if selected.name.as_deref() != Some(output.name.as_str()) || !selected.available {
            selected.generation = selected.generation.wrapping_add(1);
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
        if let (Some(bound), Some(actual)) = (selected.name.as_deref(), name) {
            if bound != actual {
                return false;
            }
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
        assert!(selection
            .with_current(&old, || panic!("old frame/packet was published"))
            .is_none());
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
}
