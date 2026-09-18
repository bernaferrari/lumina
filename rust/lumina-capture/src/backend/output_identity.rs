//! Native output identity and bounded re-enumeration policy.

/// Stable identity supplied by the compositor's xdg-output name. A display
/// index is only a position in the current enumeration and can change after
/// hotplug or compositor reconfiguration.
#[derive(Clone, Debug, Eq, Hash, PartialEq)]
pub(crate) struct LinuxOutputIdentity(String);

impl LinuxOutputIdentity {
    pub(crate) fn new(name: impl Into<String>) -> Option<Self> {
        let name = name.into();
        (!name.is_empty() && name.len() <= 128 && !name.chars().any(char::is_control))
            .then_some(Self(name))
    }

    #[cfg_attr(not(target_os = "linux"), allow(dead_code))]
    pub(crate) fn name(&self) -> &str {
        &self.0
    }
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub(crate) struct OutputCandidate {
    pub(crate) identity: LinuxOutputIdentity,
    pub(crate) index: usize,
}

pub(crate) fn matching_output_index(
    candidates: &[OutputCandidate],
    identity: &LinuxOutputIdentity,
) -> Option<usize> {
    candidates
        .iter()
        .find(|candidate| candidate.identity == *identity)
        .map(|candidate| candidate.index)
}

pub(crate) fn fallback_output_index(candidates: &[OutputCandidate]) -> Option<usize> {
    candidates.first().map(|candidate| candidate.index)
}

#[cfg(test)]
mod tests {
    use super::{
        fallback_output_index, matching_output_index, LinuxOutputIdentity, OutputCandidate,
    };

    fn candidate(name: &str, index: usize) -> OutputCandidate {
        OutputCandidate {
            identity: LinuxOutputIdentity::new(name).expect("valid output name"),
            index,
        }
    }

    #[test]
    fn identity_rebinds_after_output_reordering() {
        let requested = LinuxOutputIdentity::new("DP-1").unwrap();
        let reordered = vec![candidate("HDMI-A-1", 0), candidate("DP-1", 1)];
        assert_eq!(matching_output_index(&reordered, &requested), Some(1));

        let moved = vec![candidate("DP-1", 0), candidate("HDMI-A-1", 1)];
        assert_eq!(matching_output_index(&moved, &requested), Some(0));
    }

    #[test]
    fn missing_identity_falls_back_to_first_reenumerated_output() {
        let requested = LinuxOutputIdentity::new("DP-1").unwrap();
        let outputs = vec![candidate("HDMI-A-1", 0), candidate("DP-2", 1)];
        assert_eq!(matching_output_index(&outputs, &requested), None);
        assert_eq!(fallback_output_index(&outputs), Some(0));
    }

    #[test]
    fn unsafe_output_names_are_not_used_as_identity() {
        assert!(LinuxOutputIdentity::new("").is_none());
        assert!(LinuxOutputIdentity::new("DP-\n1").is_none());
        assert!(LinuxOutputIdentity::new("x".repeat(129)).is_none());
    }
}
