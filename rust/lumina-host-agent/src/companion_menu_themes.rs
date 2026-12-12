//! Omarchy theme target validation and lookup.

use std::path::PathBuf;

use super::{config_root, load_metadata};

pub(crate) fn validate_theme_target(target: Option<&str>) -> Result<String, String> {
    target
        .filter(|t| valid_theme_slug(t))
        .map(str::to_owned)
        .ok_or_else(|| "invalid theme target".into())
}

pub(crate) fn theme_is_installed(theme: &str) -> bool {
    valid_theme_slug(theme)
        && theme_roots()
            .iter()
            .any(|root| root.join(theme).join("colors.toml").is_file())
}

fn theme_roots() -> Vec<PathBuf> {
    let mut roots = vec![PathBuf::from("/usr/share/omarchy/themes")];
    if let Some(config) = config_root() {
        roots.push(config.join("omarchy/themes"));
    }
    roots
}

fn valid_theme_slug(theme: &str) -> bool {
    !theme.is_empty()
        && theme.len() <= 96
        && theme.as_bytes()[0].is_ascii_alphanumeric()
        && theme
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-'))
}

/// Prefer the installed catalog's route; older Omarchy releases called this Style.
pub(crate) fn theme_menu_route() -> &'static str {
    if load_metadata().is_some_and(|m| m.contains_key("appearance.theme")) {
        "appearance.theme"
    } else {
        "style.theme"
    }
}
